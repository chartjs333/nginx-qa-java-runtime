package qa.runtime;

import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static qa.protocol.Json.*;

final class HumanHttp implements AutoCloseable {
    static final String BASE="/human/v1";
    final HttpServer http;
    final HumanWire wire=new HumanWire();
    final ExecutorService pool=Executors.newVirtualThreadPerTaskExecutor();
    final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor();
    final Semaphore requests=new Semaphore(48);
    final Authority authority;
    final HumanGateway gateway;
    final String allowedOrigin;
    final Path webRoot,renderer;

    HumanHttp(Authority authority,Policy policy,HumanGateway injected) throws IOException {
        this.authority=authority;
        Obj cfg=policy.config().child("humans");
        gateway=injected==null?new HumanGateway.Https(cfg):injected;
        boolean test=gateway.environment().equals("SYNTHETIC");
        allowedOrigin=test?null:cfg.str("public_origin");
        if (!test) {
            var uri=URI.create(allowedOrigin);
            check("https".equals(uri.getScheme()) && uri.getHost()!=null && uri.getUserInfo()==null
                && allowedOrigin.equals("https://"+uri.getRawAuthority()),400,"HTTPS_ORIGIN_REQUIRED");
        }
        webRoot=test && cfg.containsKey("web_root")?Path.of(cfg.str("web_root")).toAbsolutePath():null;
        renderer=webRoot==null?null:webRoot.resolve("../../build/pdfjs/node_modules/pdfjs-dist/build").normalize();
        for (String id:cfg.child("cases").keySet()) {
            Obj c=cfg.child("cases").child(id);
            StudyForms.validate(id,c);
            Obj d=c.child("document").copy();
            wire.example("Case",d.with("assignment_id","check","generation",1L,"result_key","check","input_sha256",digest(d)));
            var seen=new HashSet<String>();
            for(Obj m:d.rows("materials")) check(seen.add(m.str("material_id")),400,"DUPLICATE_MATERIAL");
            for(Obj e:d.rows("excerpts")) {
                Obj src=e.child("source");
                check(d.rows("materials").stream().anyMatch(m->m.is("material_id",src.str("material_id"))
                    && m.is("sha256",src.str("sha256")) && m.num("pages")>=src.num("page")),400,"BAD_EXCERPT");
            }
        }
        try {
            authority.run(tx->{
                var h=new Humans(tx);
                h.bootstrap(cfg,gateway.environment());
                wire.example("Profile",h.members.child("admin"));
                return null;
            });
        } catch(Exception e) { throw new IOException("Human registry unavailable",e); }
        http=HttpServer.create(new InetSocketAddress("127.0.0.1",Math.toIntExact(cfg.num("port"))),32);
        http.createContext("/",this::handle);
        http.setExecutor(pool);
        http.start();
        var outbox=new HumanOutbox(authority,gateway);
        timer.scheduleWithFixedDelay(()->{
            try { outbox.drain(); }
            catch(Exception e) { if (!timer.isShutdown()) System.err.println("Human delivery cycle deferred"); }
        },1,2,TimeUnit.SECONDS);
    }
    int port() { return http.getAddress().getPort(); }
    String address() { return "127.0.0.1:"+port(); }
    public void close() { timer.shutdownNow(); http.stop(0); pool.shutdownNow(); timer.close(); pool.close(); }

    private Object dispatch(HumanWire.Route route,Obj body,String auth,String key,boolean forms) throws Exception {
        String token=auth!=null && auth.startsWith("Bearer ")?auth.substring(7):"";
        if (Set.of("login","activate").contains(route.name())) gateway.authenticate(body);
        var result=authority.run(tx->{
            var h=new Humans(tx);
            h.tasks.tick();
            h.tasks.forms=forms;
            Object value=h.dispatch(route,body,token,key);
            if (!(value instanceof HumanTasks.Document)) {
                try {
                    Object base=value;
                    if (route.name().equals("readCase") && object(value).containsKey("contract")) {
                        Obj original=object(value).copy();
                        original.remove("contract");
                        base=original;
                    }
                    wire.response(route,value==null?204:200,base);
                }
                catch(Fault mismatch) { throw new IllegalStateException("Response contract mismatch"); }
            }
            return value;
        });
        if (!(result instanceof HumanTasks.Document doc)) return result;
        byte[] file=gateway.material(doc.digest());
        check(file.length>=5 && file.length<=12582912 && sha(file).equals(doc.digest())
            && new String(file,0,5,java.nio.charset.StandardCharsets.US_ASCII).equals("%PDF-"),502,"MATERIAL_INTEGRITY");
        authority.run(tx->{
            var h=new Humans(tx);
            h.tasks.tick();
            h.tasks.forms=forms;
            check(doc.equals(h.dispatch(route,body,token,key)),409,"STALE_BINDING");
            return null;
        });
        return file;
    }

    private static String header(Headers h,String name) {
        check(!h.containsKey(name) || h.get(name).size()==1,400,"DUPLICATE_HEADER");
        return h.getFirst(name);
    }


    static final Map<String,String> PDFJS_HASHES=Map.of(
        "pdf.min.mjs","2221020ea508479dcc1221f36f2731656339230097c69ba1f78802832c0ad685",
        "pdf.worker.min.mjs","51a2fd1ea47f1a9b0814e65e0c336c739c54957795ee774e8f93cb81e8028dd1");

    // Explicit allow-list. The fixtures, private files and other applications are never served.
    private boolean web(HttpExchange x,String path) throws IOException {
        if (!x.getRequestMethod().equals("GET") || x.getRequestURI().getRawQuery()!=null) return false;
        String file=switch(path) {
            case "/", "/index.html" -> "index.html";
            case "/pdf.min.mjs", "/pdf.worker.min.mjs" -> path.substring(1);
            case "/desk.css" -> "desk.css";
            case "/desk.js" -> "desk.js";
            case "/paper.svg" -> "paper.svg";
            default -> path.matches("/tasks/[A-Za-z0-9_-]{1,80}") ? "index.html" : null;
        };
        if (file==null) return false;
        var headers=x.getResponseHeaders();
        headers.set("Content-Type",switch(file) {
            case "desk.css" -> "text/css";
            case "desk.js","pdf.min.mjs","pdf.worker.min.mjs" -> "text/javascript";
            case "paper.svg" -> "image/svg+xml";
            default -> "text/html; charset=utf-8";
        });
        headers.set("Content-Security-Policy","default-src 'self'; frame-src blob:; frame-ancestors 'none'; "
            +"form-action 'none'; object-src 'none'; base-uri 'none'; connect-src 'self'");
        headers.set("Cache-Control","no-store");
        headers.set("X-Content-Type-Options","nosniff");
        headers.set("Referrer-Policy","no-referrer");
        byte[] data;
        if (PDFJS_HASHES.containsKey(file)) {
            check(Files.isRegularFile(renderer.resolve(file)),404,"MISSING_RENDERER");
            data=Files.readAllBytes(renderer.resolve(file));
            check(sha(data).equals(PDFJS_HASHES.get(file)),409,"INCORRECT_RENDERER_VERSION");
        } else {
            data=Files.readAllBytes(webRoot.resolve(file));
            if (file.equals("index.html") && PDFJS_HASHES.keySet().stream().allMatch(f->Files.isRegularFile(renderer.resolve(f)))) {
                var utf8=java.nio.charset.StandardCharsets.UTF_8;
                data=new String(data,utf8).replace("<body>","<body data-renderer='pdfjs'>").getBytes(utf8);
            }
        }
        x.sendResponseHeaders(200,data.length);
        x.getResponseBody().write(data);
        return true;
    }

    private void handle(HttpExchange x) throws IOException {
        boolean accepted=requests.tryAcquire();
        try (x) {
            var h=x.getRequestHeaders();
            x.getResponseHeaders().set("X-Human-Backend","Managed-V3");
            x.getResponseHeaders().set("X-Human-Environment",gateway.environment());
            int status;
            Object result;
            try {
                check(accepted,429,"BUSY");
                check(address().equals(header(h,"Host")),403,"LOCAL_ONLY");
                String origin=header(h,"Origin");
                check(origin==null || origin.equals(allowedOrigin==null?"http://"+address():allowedOrigin),403,"ORIGIN_DENIED");
                String path=x.getRequestURI().getRawPath();
                if (webRoot!=null && web(x,path)) return;
                check(path.startsWith(BASE+"/") && x.getRequestURI().getRawQuery()==null,404,"NOT_FOUND");
                var route=wire.match(x.getRequestMethod().toLowerCase(Locale.ROOT),path.substring(BASE.length()));
                var raw=x.getRequestBody().readNBytes(65537);
                check(raw.length<=65536,413,"TOO_LARGE");
                if (raw.length!=0) check("application/json".equalsIgnoreCase(
                    Objects.toString(header(h,"Content-Type"),"").split(";")[0].trim()),415,"JSON_REQUIRED");
                Obj body=raw.length==0?null:object(parse(raw));
                String key=header(h,"Idempotency-Key");
                wire.request(route,body,key);
                result=dispatch(route,body,header(h,"Authorization"),key,"fields-1".equals(header(h,"X-Human-UI")));
                status=result==null?204:200;
            } catch (Fault e) {
                status=e.status;
                result=obj("code",e.getMessage().matches("[A-Z_]{1,60}")?e.getMessage():"INVALID_REQUEST");
            } catch (Exception e) {
                status=500;
                result=obj("code","RUNTIME_ERROR");
            }
            var headers=x.getResponseHeaders();
            headers.set("Cache-Control","no-store");
            headers.set("X-Content-Type-Options","nosniff");

            boolean pdf=result instanceof byte[];
            byte[] data=pdf?(byte[])result:bytes(result);
            if (status!=204) headers.set("Content-Type",pdf?"application/pdf":"application/json");
            x.sendResponseHeaders(status,status==204?-1:data.length);
            if (status!=204) x.getResponseBody().write(data);
        } finally { if (accepted) requests.release(); }
    }
}
