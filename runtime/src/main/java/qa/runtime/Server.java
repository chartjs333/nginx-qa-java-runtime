package qa.runtime;
import qa.git.Git;

import java.util.*;
import static qa.protocol.Json.*;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.time.Duration;
import java.nio.file.*;
import java.util.concurrent.*;
import static qa.runtime.AgentProtocol.*;

/** No task or credential in diagnostic messages. No legacy fallback for an unknown role/project. */
public final class Server implements AutoCloseable {
    private final ExecutorService executor=Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore requests=new Semaphore(64), uploads=new Semaphore(3);
    private final HttpServer http;
    private final Future<?> reconciler, redis, verifier;
    private final Cluster cluster;
    private final Authority authority;
    private final Policy policy;
    final HumanHttp humans;

    Server(Policy policy,Authority authority,int port) throws IOException {
        this(policy,authority,port,null);
    }
    Server(Policy policy,Authority authority,int port,HumanGateway gateway) throws IOException {
        this.policy=policy; this.authority=authority;
        http=HttpServer.create(new InetSocketAddress("127.0.0.1",port),128);
        http.setExecutor(executor);
        http.createContext("/",this::handle);
        cluster=policy.config().containsKey("cluster")?new Cluster(policy,authority):null;
        try {
            humans=policy.config().containsKey("humans") ? new HumanHttp(authority,policy,gateway) : null;
        } catch (IOException|RuntimeException e) { http.stop(0); executor.close(); throw e; }
        http.start();
        verifier=policy.config().containsKey("verification_jobs")?
                executor.submit(new VerificationJobs(authority,policy.config().child("verification_jobs"))::loop):null;
        redis=cluster==null?null:executor.submit(cluster::listen);
        reconciler=cluster!=null?executor.submit(cluster::loop):policy.config().containsKey("pool") ? executor.submit(this::poll) : null;
    }
    int port() { return http.getAddress().getPort(); }
    public void close() {
        if (verifier!=null) verifier.cancel(true);
        if (redis!=null) redis.cancel(true);
        if (reconciler!=null) reconciler.cancel(true);
        if (humans!=null) humans.close();
        http.stop(1); executor.close();
    }
    private void poll() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(Duration.ofSeconds(3));
                NativePool.reconcile(policy,authority,null);
            } catch (InterruptedException stop) { return; }
            catch (Exception failure) { System.err.println("Native reconcile unavailable"); }
        }
    }
    private static String header(HttpExchange x,String name) {
        var values=x.getRequestHeaders().get(name);
        if (values==null) return "";
        check(values.size()==1,400,"DUPLICATE_HEADER");
        return values.getFirst();
    }
    private static void send(HttpExchange x,int status,Object value) throws IOException {
        boolean binary=value instanceof byte[];
        byte[] data=binary?(byte[])value:bytes(value);
        var h=x.getResponseHeaders();
        h.set("Content-Type",binary?"application/octet-stream":"application/json; charset=utf-8");
        h.set("X-Content-Type-Options","nosniff");
        h.set("Cache-Control","no-store");
        h.set("Content-Security-Policy","default-src 'none'");
        x.sendResponseHeaders(status,data.length);
        x.getResponseBody().write(data);
    }
    private void handle(HttpExchange x) throws IOException {
        boolean admitted=requests.tryAcquire(), upload=false;
        try {
            check(admitted,429,"BUSY");
            String path=x.getRequestURI().getRawPath(), method=x.getRequestMethod();
            check(path.matches("/[a-zA-Z0-9_./-]*") && !path.contains("//") && !path.contains("..")
                    && x.getRequestURI().getRawQuery()==null,400,"INVALID_ROUTE");
            boolean post=method.equals("POST");
            check(post || method.equals("GET"),405,"METHOD_NOT_ALLOWED");
            String auth=header(x,"Authorization"), bearer=auth.startsWith("Bearer ")?auth.substring(7):"";
            String role=header(x,"X-Nginx-QA-Scope-Token");
            boolean binary=post && (path.endsWith("/result-bundle") || path.endsWith("/resolve-bundle"));
            if (binary) {
                policy.authorize("operator",bearer);
                upload=uploads.tryAcquire();
                check(upload,429,"UPLOAD_BUSY");
            }
            int max=binary?Authority.BUNDLE_LIMIT:1048576;
            byte[] raw=x.getRequestBody().readNBytes(max+1);
            check(raw.length<=max,413,"BODY_TOO_LARGE");
            if (!post) check(raw.length==0,400,"GET_BODY_REJECTED");
            if (!binary && raw.length>0) check(header(x,"Content-Type").split(";")[0].equalsIgnoreCase("application/json"),415,"JSON_REQUIRED");
            Obj body=raw.length==0 || binary?obj():object(parse(raw));
            check(bearer.isEmpty() || !encode(body).contains(bearer),400,"CREDENTIAL_IN_REQUEST");
            if (!post && (path.equals("/") || path.equals("/console.js"))) {
                OperatorConsole.send(x,path,policy.project());
                return;
            }
            if (post && path.equals("/internal/v3/telegram")) {
                String key=header(x,"X-Telegram-Bot-Api-Secret-Token");
                policy.authorize("telegram",key);
                check(!encode(body).contains(key),400,"CREDENTIAL_IN_REQUEST");
                Obj result=authority.run(tx->new Intake(policy,tx).telegram(body));
                send(x,200,result);
                return;
            }
            Object response;
            if (post && path.matches("/api/v1/projects/"+policy.project()+"/sprints/msv1-[a-f0-9]{64}/integrations/[A-Za-z0-9_.-]+/propose")) {
                policy.authorize("operator",bearer);
                String[] parts=path.split("/");
                response=ConflictResolver.propose(policy,authority,parts[6],parts[8],body);
            } else response=authority.run(tx->route(tx,path,post,bearer,role,body,raw));
            int code=post && path.endsWith("/pending-sprints") && object(response).is("deduplicated",false)?201:200;
            send(x,code,response);
        } catch (Fault f) {
            send(x,f.status,obj("detail",obj("error",f.getMessage())));
        } catch (Exception e) {
            System.err.println("Request failed ["+e.getClass().getSimpleName()+"]");
            if (x.getResponseCode()<0) send(x,503,obj("detail",obj("error","MANAGED_RUNTIME_UNAVAILABLE")));
        } finally {
            if (upload) uploads.release();
            if (admitted) requests.release();
            x.close();
        }
    }
    private Object route(Authority.Tx tx,String path,boolean post,String bearer,String token,Obj body,byte[] raw) throws Exception {
        Intake intake=new Intake(policy,tx);
        AgentProtocol agents=new AgentProtocol(policy,tx,token);
        if (cluster!=null && path.equals("/internal/v3/ready")) check(cluster.live(tx),503,"NODE_UNAVAILABLE");
        if (cluster!=null && path.startsWith("/internal/v3/cluster")) {
            policy.authorize("operator",bearer);
            if (!post && path.equals("/internal/v3/cluster")) return Cluster.state(tx);
            if (post && path.equals("/internal/v3/cluster/adopt")) return cluster.adopt(tx,body);
            if (post && path.equals("/internal/v3/cluster/retire")) return cluster.retire(tx,body);
            throw new Fault(404,"UNKNOWN_CLUSTER_ACTION");
        }
        if (!post && (path.equals("/healthz") || path.equals("/internal/v3/ready")))
            return health();
        if (!post && path.equals("/api/v1/agents/available")) return agents.available();
        if (path.equals("/api/v1/agents/whoami")) return agents.start();
        if (post && path.equals(DISCOVER)) return agents.discover(body);
        if (post && path.startsWith(DELIVERY)) return agents.settle(path.substring(DELIVERY.length()),body);
        if (post && path.matches("/api/v1/sprints/msv1-[0-9a-f]{64}/repair")) {
            policy.authorize("operator",bearer);
            return new GraphRepair(intake,intake.sprint(path.split("/")[4])).apply(body);
        }
        String prefix="/api/v1/projects/"+policy.project()+"/";
        check(path.startsWith(prefix),404,"PROJECT_NOT_FOUND");
        String suffix=path.substring(prefix.length());
        String[] p=suffix.split("/",-1);
        if (!post && p.length==4 && p[0].equals("sprints") && p[2].equals("study")) {
            policy.authorize("study",bearer);
            return StudyForms.outcome(tx,intake.sprint(p[1]),p[3]);
        }
        if (post && suffix.equals("game/start")) {
            policy.authorize("game",bearer);
            body.only("repository_id","scenario","source_commit");
            String scenario=body.str("scenario");
            check(scenario.matches("[0-9a-f]{64}") && policy.repo(body.str("repository_id")).is("game",true),403,"GAME_SCOPE_REQUIRED");
            Obj r=intake.stage(obj("repository_id",body.str("repository_id"),"ref","refs/heads/twin-evolution/"+scenario,
                    "manifest_path","orchestration/sprint.json","idempotency_key","twin-"+scenario));
            check(r.is("source_commit",body.str("source_commit")),409,"NATIVE_SOURCE_MISMATCH");
            Obj response=intake.activate(r.str("id"));
            return obj("project",policy.project(),"sprint",response.str("sprint_id"),"intake",r.str("id"),"source_commit",r.str("source_commit"));
        }
        if (post && suffix.matches("agents/[0-9]{4}/whoami")) return agents.submit(p[1],body);
        if (suffix.startsWith("assignments/") && p.length>=3) {
            var b=agents.find(p[1]);
            if (!post && p.length==3 && p[2].equals("scope-notifications")) return agents.notifications(b);
            if (!post && p.length==3 && p[2].equals("scope-request-context")) return new Scopes(agents,b.sprint()).context(b);
            if (!post && p.length==3 && p[2].equals("effective-scope")) return agents.scope(b,null);
            if (post && suffix.endsWith("/effective-scope/ack") && p.length==4) return agents.scope(b,body);
            if (post && p.length==3 && p[2].equals("source-file")) {
                agents.authorize(b);
                check(b.authorized(),403,"EXECUTION_NOT_AUTHORIZED");
                Obj s=b.sprint(), source=new Scopes(agents,s).source(b,body);
                try (Git git=new Git()) {
                    String head=git.load(tx.read(s.str("artifact")),source.str("commit"),true);
                    byte[] blob=git.blob(head,source.str("path"));
                    return source.with("base64",Base64.getEncoder().encodeToString(blob));
                }
            }
            if (!post && p.length==3 && p[2].equals("input-bundle")) {
                agents.authorize(b);
                check(b.authorized() && b.task().containsKey("artifact"),403,"EXECUTION_NOT_AUTHORIZED");
                return tx.read(b.task().str("artifact"));
            }
            policy.authorize("operator",bearer);
            if (post && p.length==4 && p[2].equals("native")) {
                check(policy.config().containsKey("pool"),409,"POOL_NOT_CONFIGURED");
                check(cluster==null || cluster.owns(tx,b.task()),409,"PLACEMENT_FENCED");
                return new NativePool(policy.config().child("pool"),tx).operate(b,p[3]);
            }
            if (post && p.length==3 && p[2].equals("handoff-failed")) return b.workflow().handoff(b.task(),body);
            if (post && p.length==3 && p[2].equals("amend-scope")) return agents.amend(b,body);
            if (post && p.length==3 && p[2].equals("result-bundle")) {
                check(!b.task().containsKey("attempt") && !b.task().is("requires_native",true),409,"NATIVE_COLLECT_REQUIRED");
                check(b.authorized(),409,"EXECUTION_NOT_AUTHORIZED");
                return b.workflow().stage(b.task(),raw);
            }
        }
        if (p.length>=3 && p[0].equals("sprints")) {
            Obj s=intake.sprint(p[1]);
            Workflow w=new Workflow(tx,s);
            if (post && p.length==3 && p[2].equals("retry-import")) {
                policy.authorize("operator",bearer);
                return new ImportRecovery(intake,p[1]).retry(body);
            }
            if (p[2].equals("scope-requests")) {
                var scopes=new Scopes(agents,s);
                if (post && p.length==3) return scopes.create(body);
                policy.authorize("operator",bearer);
                if (!post && p.length==3) return obj("requests",scopes.requests().records());
                if (post && p.length==5 && Set.of("validate","decisions").contains(p[4])) return scopes.operator(p[3],p[4],body);
                throw new Fault(404,"UNKNOWN_SCOPE_OPERATION");
            }
            if (!post && p.length==3 && p[2].equals("proof")) {
                policy.authorize("game",bearer);
                check(policy.repo(s.child("identity").str("repository_id")).is("game",true),403,"GAME_SCOPE_REQUIRED");
                return proof(w);
            }
            if (post && p.length==3 && p[2].equals("publish")) {
                policy.authorize("publisher",bearer);
                return publish(w,body);
            }
            if (p.length==5 && p[2].equals("integrations")) {
                if (post && p[4].equals("resolve-bundle")) {
                    policy.authorize("operator",bearer);
                    w.resolve(p[3],raw);
                    return obj("verification_required",true);
                }
                policy.authorize("verifier",bearer);
                Obj gate=w.assignments().child(p[3]);
                check(gate.is("kind","integration"),409,"INTEGRATION_REQUIRED");
                if (!post && p[4].equals("bundle")) return tx.read(gate.str("artifact"));
                if (post && p[4].equals("verify")) {
                    check(!VerificationJobs.configured(policy,s,gate),409,"AUTOMATIC_VERIFICATION_REQUIRED");
                    w.verifyIntegration(gate,body.only("commit","artifact","evidence_sha256"));
                    return obj("status","REVIEWS_PENDING");
                }
            }
        }
        policy.authorize("operator",bearer);
        if (!post && suffix.equals("storage")) return tx.storage(false);
        if (suffix.equals("pending-sprints")) return post?intake.stage(body):
                obj("sprints",intake.requests().records().stream().map(intake::view).toList());
        if (post && Set.of("sprints/start-from-git","agents/import","actors/import").contains(suffix))
            return intake.activate(intake.stage(body).str("id"));
        if (p[0].equals("pending-sprints")) {
            if (!post && p.length==2) return intake.view(intake.request(p[1]));
            if (post && p.length==3 && p[2].equals("start")) return intake.activate(p[1]);
        }
        if (!post && suffix.equals("sprints")) return obj("sprints",intake.sprints().records().stream()
                .map(s->s.select("sprint_id","project_id","status","legacy_status","checkpoint_count","graph_revision","identity","blockers")).toList());
        if (!post && p.length==2 && p[0].equals("sprints")) {
            Obj s=intake.sprint(p[1]);
            return s.select("sprint_id","status","legacy_status","checkpoint_count","graph_revision","identity","blockers","tokens","events","receipts","publications")
                    .with("assignments",s.child("assignments").records().stream().map(a->a.select("assignment_id","kind",
                            "status","phone","node_id","result_key","result_commit","decision","artifact","verification","feedback","attempt","staged","placement","fenced_attempts","human_task","human_verdict")).toList());
        }
        throw new Fault(404,"ROUTE_NOT_FOUND");
    }
    private Obj health() {
        Obj result=obj("ready",true,"virtual_thread",Thread.currentThread().isVirtual());
        String startup=System.getenv("QA_STARTUP_ID");
        if (startup!=null && startup.matches("[0-9a-f]{48}")) result.put("startup_id",startup);
        return result;
    }
    private Obj publish(Workflow w,Obj body) throws Exception {
        body.only("result_key","expected_head");
        Obj s=w.s(), r=w.receipts().child(body.str("result_key")), a=w.assignments().child(r.str("assignment_id"));
        check(s.is("status","completed") && r.is("approved",true) && a.is("kind","assignment")
                && a.get("branch")!=null && s.child("tokens").records().stream().anyMatch(t->t.is("status","terminal")
                && r.is("result_key",t.str("result_key"))),409,"PUBLICATION_NOT_AUTHORIZED");
        String expected=body.get("expected_head")==null?"":body.str("expected_head");
        check(expected.isEmpty() || expected.matches("[0-9a-f]{40}"),400,"INVALID_HEAD");
        Obj target=policy.repo(s.child("identity").str("repository_id"));
        check(s.is("remote",Policy.canonical(target.str("address"))),409,"REMOTE_CHANGED");
        try (Git git=new Git()) {
            git.load(w.tx().read(r.str("artifact")),r.str("result_commit"),true);
            git.publish(Intake.location(git,target,true),a.str("branch"),expected);
        }
        Obj receipt=obj("branch",a.str("branch"),"head",r.str("result_commit"),"status","published");
        s.putIfAbsent("publications",obj());
        s.child("publications").put(r.str("result_key"),receipt);
        return receipt;
    }
    private Obj proof(Workflow w) throws Exception {
        Obj s=w.s();
        check(s.is("status","completed") && s.child("tokens").size()==1,409,"NATIVE_RESULT_UNVERIFIED");
        Obj token=s.child("tokens").records().getFirst(), r=w.receipts().child(token.str("result_key"));
        List<Obj> peers=w.peers(r.str("result_key"));
        check(token.is("status","terminal") && r.is("approved",true) && r.is("outcome","DONE")
                && peers.size()==2 && peers.stream().map(a->a.str("phone")).distinct().count()==2
                && peers.stream().allMatch(a->a.is("decision","APPROVE") && a.is("result_commit",r.str("result_commit"))
                && a.is("source_assignment_id",r.str("assignment_id"))),409,"NATIVE_REVIEW_QUORUM");
        String base=s.child("identity").str("commit"), head=r.str("result_commit");
        Obj repo=policy.repo(s.child("identity").str("repository_id"));
        Obj files=obj();
        try (Git git=new Git()) {
            check(git.load(w.tx().read(r.str("artifact")),base,false).equals(head),409,"NATIVE_SOURCE_MISMATCH");
            var allowed=new HashSet<String>();
            for (Object path:repo.list("proof_files")) if (!repo.list("proof_inputs").contains(path)) allowed.add((String)path);
            git.allowOnly(base,head,allowed);
            for (Object item:repo.list("proof_files")) {
                String path=(String)item;
                byte[] blob=git.blob(head,path);
                check(blob.length<=65536,413,"PROOF_LIMIT");
                files.put(path,object(parse(blob)));
                if (repo.list("proof_inputs").contains(path)) check(object(parse(blob)).equals(object(parse(git.blob(base,path)))),409,"INPUT_CHANGED");
            }
        }
        return obj("source_commit",base,"sprint_id",w.sid(),"commit",head,"bundle",r.str("artifact"),
                "result_key",r.str("result_key"),"reviewers",peers.stream().map(a->a.str("reviewer_id")).sorted().toList(),"files",files);
    }
    public static void main(String[] args) throws Exception {
        if (args.length>0 && args[0].equals("setup")) { Setup.run(args); return; }
        if (args.length<3) throw new IllegalArgumentException("init|serve|backup|restore|import|retry-import|gc CONFIG DATA [FILE|--apply]");
        Obj config=object(parse(Files.readAllBytes(Path.of(args[1]))));
        Policy policy=new Policy(config);
        var authority=new Authority(Path.of(args[2]),config,args[0].equals("init"));
        switch (args[0]) {
            case "init" -> System.out.println("Authority initialized");
            case "gc" -> {
                check(args.length==3 || (args.length==4 && args[3].equals("--apply")),400,"INVALID_GC_OPTIONS");
                Obj report=authority.run(tx->tx.storage(args.length==4));
                System.out.println(encode(report));
            }
            case "retry-import" -> {
                check(args.length==5,400,"EXPECTED_SPRINT_AND_REQUEST_FILE");
                Obj request=object(parse(Files.readAllBytes(Path.of(args[4]))));
                Obj result=authority.run(tx->new ImportRecovery(new Intake(policy,tx),args[3]).retry(request));
                System.out.println(encode(result));
            }
            case "import" -> {
                Obj summary=authority.run(tx->new Cutover(Path.of(args[3]),new Intake(policy,tx)).apply());
                System.out.println(encode(summary));
            }
            case "serve" -> {
                System.setProperty("sun.net.httpserver.maxReqTime","30");
                System.setProperty("sun.net.httpserver.maxRspTime","300");
                Server server=new Server(policy,authority,Math.toIntExact(config.num("port")));
                Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().unstarted(server::close));
                System.out.println("Managed V3 on http://127.0.0.1:"+server.port());
                if (server.humans!=null) System.out.println("Human API upstream "+server.humans.address());
            }
            case "backup" -> { try (var out=Files.newOutputStream(Path.of(args[3]),StandardOpenOption.CREATE_NEW)) {
                authority.run(tx->{ tx.backup(out); return null; });
            } }
            case "restore" -> { try (var in=Files.newInputStream(Path.of(args[3]))) {
                authority.run(tx->{ tx.restore(in); return null; });
            } }
            default -> throw new IllegalArgumentException("unknown operation");
        }
    }
}
