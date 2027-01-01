package qa.runtime;

import qa.game.TwinClient;
import java.nio.file.*;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.io.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static qa.protocol.Json.*;
import static qa.runtime.AgentProtocol.*;

public class ContractTest {
    static final AtomicInteger checks=new AtomicInteger();
    final String operator=random(), game=random(), builder=random(), reviewA=random(), reviewB=random(),
            coordinator=random(), publisher=random(), launcher="seq."+random(), verifier=random(), extra=random();
    final Path tmp, git, data;
    final Obj config;
    final String project="9002", root="/api/v1/projects/9002/", address="https://twin-local.invalid/synthetic/evolution.git";
    final String scenario=hash("test-scenario"), ref="refs/heads/twin-evolution/"+scenario;
    final String manifest="orchestration/sprint.json",task="twin-evolution-task.json",result="twin-evolution-result.json",
            report="twin-physiology-result.json";
    final Obj marker=obj("scenario",scenario,"artifact",hash("test")),calculation=obj("fixture",true,"version","v3");
    final HttpClient client=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    final Obj query=obj("project_id",project,"git_address",address,"lease_seconds",300);
    String origin,base,sid;
    byte[] bundle;
    Server server;
    Authority authority;
    Policy policy;
    static void ok(boolean condition) {
        if (!condition) throw new AssertionError();
        checks.incrementAndGet();
    }
    static void fails(int status,Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected "+status); }
        catch (Fault f) { ok(f.status==status); }
    }
    interface Action { void run() throws Exception; }
    ContractTest() throws Exception {
        tmp=Files.createTempDirectory("v3-contract-");
        git=Files.createDirectories(tmp.resolve("git"));
        data=tmp.resolve("data");
        config=obj("authority",UUID.randomUUID().toString(),"project",project,"port",0,
                "operator_sha256",hash(operator),"game_sha256",hash(game),"publisher_sha256",hash(publisher),
                "verifier_sha256",hash(verifier),"roles",obj("2864",hash(builder),"2891",hash(reviewA),
                        "2892",hash(reviewB),"2860",hash(coordinator),"2865",hash(extra)),
                "repositories",obj("evolution",obj("path",git.toString(),"address",address,"game",true,
                        "publish_path",tmp.resolve("published.git").toString(),
                        "proof_files",List.of(task,result,report),"proof_inputs",List.of(task))));
        if (System.getenv("QA_JDBC")!=null) config.with("jdbc",System.getenv("QA_JDBC"),"db_user","postgres");
        git("init","-b","twin-evolution/"+scenario);
        git("init","--bare",tmp.resolve("published.git").toString());
        git("config","user.name","Contract Test");
        git("config","user.email","test@localhost");
        git("config","core.autocrlf","false");
        Files.createDirectories(git.resolve("orchestration"));
        Files.write(git.resolve(task),bytes(marker));
        source(graph());
    }
    String git(String... args) throws Exception {
        List<String> cmd=new ArrayList<>(List.of("git","-C",git.toString())); cmd.addAll(List.of(args));
        Process p=new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out=new String(p.getInputStream().readAllBytes(),UTF_8);
        if (p.waitFor()!=0) throw new AssertionError(out);
        return out.strip();
    }
    Obj node(String id,String phone,String target) {
        return obj("id",id,"agent",obj("id",id,"phone",phone,"name",id),
                "workspace",obj("access","write"),"transitions",obj("DONE",target),
                "tasks",List.of(obj("task_id","task-"+id,"queue","worker-all","message","Проверить "+id)));
    }
    Obj graph() {
        return obj("schema_version",1,"sprint_type","managed_workspace_v1","git_address",address,
                "git",obj("source_ref",ref,"expected_source_commit",null,"assigned_branch","agent/build","existing_branch_policy","create"),
                "execution",obj("mode","sequential","start_node","build","required_approvals",2,"max_rework_cycles",3,
                        "reviewers",List.of(obj("id","reviewer-a","name","Review A","phone","2891","git_branch","review/a"),
                                obj("id","reviewer-b","name","Review B","phone","2892","git_branch","review/b"))),
                "nodes",new ArrayList<>(List.of(node("build","2864","completed"),
                        node("continuity","2860","completed").with("workspace",obj("access","read"),"transitions",obj("RESUME","build")),
                        obj("id","completed","type","terminal","status","DONE","message","Done"))),
                "coordinator",obj("node_id","continuity","routes",obj("STOP","continuity","NEED_DECISION","continuity")),
                "files",List.of(obj("path",task,"sha256",digest(marker))));
    }
    void source(Obj graph) throws Exception {
        Files.write(git.resolve(manifest),bytes(graph));
        git("add","."); git("commit","--allow-empty","-m","source");
        base=git("rev-parse","HEAD");
        sid="msv1-"+digest(List.of(project,"evolution",base,manifest,digest(graph)));
    }
    void boot(boolean init) throws Exception {
        if (server!=null) server.close();
        policy=new Policy(config);
        authority=new Authority(data,config,init);
        server=new Server(policy,authority,0);
        origin="http://127.0.0.1:"+server.port();
    }
    HttpResponse<byte[]> http(String path,String credential,Object data) throws Exception {
        var req=HttpRequest.newBuilder(URI.create(origin+path)).timeout(Duration.ofSeconds(90));
        if (credential!=null) {
            if (List.of(operator,game,verifier,publisher).contains(credential)) req.header("Authorization","Bearer "+credential);
            else req.header("X-Nginx-QA-Scope-Token",credential);
        }
        if (data!=null) req.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(data instanceof byte[] raw?raw:bytes(data)));
        return client.send(req.build(),HttpResponse.BodyHandlers.ofByteArray());
    }
    Obj call(int status,String path,String token,Object data) throws Exception {
        var response=http(path,token,data);
        if (response.statusCode()!=status) throw new AssertionError(path+" expected "+status+" got "+response.statusCode()+" "+new String(response.body(),UTF_8));
        ok(true);
        return object(parse(response.body()));
    }
    Obj descriptor(String key) {
        return obj("repository_id","evolution","ref",ref,"manifest_path",manifest,"idempotency_key",key);
    }
    String submitPath(Obj card) { return root+"agents/"+card.child("agent").str("phone")+"/whoami"; }
    String aid(Obj card) { return card.child("active_task").str("id"); }
    String cap(Obj card,String fallback) { return card.containsKey("sequence")?card.child("sequence").str("capability"):fallback; }
    Obj receipt(Obj card) { return obj("id",aid(card),"receipt",card.child("delivery").str("receipt")); }
    Obj claim(String token) throws Exception {
        Obj c=call(200,DISCOVER,token,query);
        ok(c.is("execution_authorized",false));
        call(200,DELIVERY+"ack",cap(c,token),receipt(c));
        Obj again=call(200,DISCOVER,token,query);
        ok(aid(c).equals(aid(again)) && again.is("execution_authorized",true));
        return again;
    }
    String candidate(String start,String file,String value) throws Exception {
        git("checkout","--detach","-f",start);
        Files.write(git.resolve(result),bytes(marker));
        Files.write(git.resolve(report),bytes(calculation));
        Files.writeString(git.resolve(file),value);
        git("add","."); git("commit","--allow-empty","-m","candidate");
        Path f=tmp.resolve("out-"+UUID.randomUUID()+".bundle");
        git("bundle","create",f.toString(),"HEAD");
        bundle=Files.readAllBytes(f);
        return git("rev-parse","HEAD");
    }
    Obj payload(Obj card,String head) {
        return obj("assignment_id",aid(card),"status","DONE","result","Checked","git_commit",head,
                "from_commit",card.child("assignment").str("initial_head_commit"),"git_branch",card.child("workspace").get("assigned_branch"));
    }
    Obj stage(Obj card,String head) throws Exception {
        Obj r=call(200,root+"assignments/"+aid(card)+"/result-bundle",operator,bundle);
        ok(r.is("head",head));
        return payload(card,head);
    }
    void approve(String role) throws Exception {
        Obj review=claim(role);
        Obj b=obj("assignment_id",aid(review),"status","APPROVE");
        call(200,submitPath(review),cap(review,role),b);
    }
    void course() throws Exception {
        boot(true);
        ok(call(200,"/healthz",null,null).is("virtual_thread",true));
        call(403,root+"sprints",game,null);
        call(400,root+"pending-sprints",operator,"{\"ref\":1,\"ref\":2}".getBytes(UTF_8));
        call(400,root+"pending-sprints",operator,descriptor("bad").with("manifest_path","../x"));
        Obj req=descriptor("twin-"+scenario);
        String pending=root+"pending-sprints";
        Obj first=call(201,pending,operator,req);
        ok(call(200,pending,operator,req).is("deduplicated",true));
        call(409,pending,operator,req.copy().with("ref","refs/heads/changed"));
        call(404,DISCOVER,builder,query);
        String start=pending+"/"+first.str("id")+"/start";
        try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var calls=new ArrayList<Future<Obj>>();
            for (int i=0;i<12;i++) calls.add(pool.submit(()->call(200,start,operator,obj())));
            int created=0;
            for (var future:calls) {
                Obj r=future.get();
                ok(r.is("sprint_id",sid));
                if (r.is("deduplicated",false)) created++;
            }
            ok(created==1);
        }
        try (var twin=new TwinClient(URI.create(origin),project,game)) {
            Obj binding=twin.submit("evolution",scenario,base);
            fails(409,()->twin.verify(binding,marker,calculation));
            fails(409,()->twin.submit("evolution",scenario,hash("wrong")));
        }
        call(403,DISCOVER,random(),query);
        call(422,DISCOVER,builder,query.copy().with("lease_seconds",0));
        Obj c=call(200,DISCOVER,builder,query);
        call(409,DISCOVER,builder,query);
        call(403,DELIVERY+"ack",reviewA,receipt(c));
        call(200,DELIVERY+"renew",builder,receipt(c).with("lease_seconds",600));
        call(200,DELIVERY+"nack",builder,receipt(c));
        Obj redelivered=call(200,DISCOVER,builder,query);
        call(409,DELIVERY+"ack",builder,receipt(c));
        String assignment=root+"assignments/"+aid(c);
        call(403,assignment+"/input-bundle",builder,null);
        call(200,DELIVERY+"ack",builder,receipt(redelivered));
        call(200,DELIVERY+"ack",builder,receipt(redelivered));
        Obj scope=call(200,assignment+"/amend-scope",operator,obj("profile","fixed","tasks",List.of(obj("message","Check")),"expected_revision",0));
        ok(call(200,DISCOVER,builder,query).is("execution_authorized",false));
        String ack=assignment+"/effective-scope/ack";
        call(409,ack,builder,obj("schema_version",1,"scope_context",obj()));
        call(200,ack,builder,obj("schema_version",1,"scope_context",scope.child("scope_context")));
        boot(false);
        Obj identity=call(200,DISCOVER,builder,query);
        ok(identity.is("execution_authorized",true));
        ok(sha(http(assignment+"/input-bundle",builder,null).body()).equals(c.child("workspace").str("artifact")));
        String head=candidate(base,"change","first");
        call(403,assignment+"/result-bundle",null,bundle);
        call(409,assignment+"/result-bundle",operator,new byte[]{1,2,3});
        Obj body=stage(c,head);
        call(409,submitPath(c),builder,body);
        body.put("scope_context",scope.child("scope_context"));
        call(409,submitPath(c),builder,body.copy().with("git_branch","other"));
        call(403,submitPath(c),reviewB,body);
        Obj outcome=call(200,submitPath(c),builder,body);
        ok(outcome.is("result_key","result-"+digest(List.of(aid(c),"DONE",head))));
        ok(call(200,submitPath(c),builder,body).is("deduplicated",true));
        call(409,submitPath(c),builder,body.copy().with("result","changed"));
        Obj a=claim(reviewA), b=claim(reviewB);
        Obj reject=obj("assignment_id",aid(a),"status","REJECT");
        call(400,submitPath(a),reviewA,reject);
        call(200,submitPath(a),reviewA,reject.with("feedback","correct and retry"));
        call(409,submitPath(b),reviewB,obj("assignment_id",aid(b),"status","APPROVE"));
        Obj rework=claim(builder);
        ok(!aid(rework).equals(aid(c)) && rework.child("assignment").is("initial_head_commit",head));
        String improved=candidate(head,"change","fixed");
        Obj second=stage(rework,improved);
        call(200,submitPath(rework),builder,second);
        approve(reviewA);
        String status=root+"sprints/"+sid;
        call(409,status+"/proof",game,null);
        approve(reviewB);
        ok(call(200,status,operator,null).is("status","completed"));
        try (var twin=new TwinClient(URI.create(origin),project,game)) {
            Obj binding=twin.submit("evolution",scenario,base);
            Obj proof=twin.verify(binding,marker,calculation);
            ok(proof.is("commit",improved));
            fails(409,()->twin.verify(binding,marker,obj()));
            Obj publish=obj("result_key",proof.str("result_key"),"expected_head",null);
            call(403,status+"/publish",operator,publish);
            call(200,status+"/publish",publisher,publish);
            call(200,status+"/publish",publisher,publish);
            ok(git("--git-dir="+tmp.resolve("published.git"),"rev-parse","refs/heads/agent/build").equals(improved));
        }
        System.out.println("PASS intake, races, Git, ACK/scope, restart, reject, two reviews, game proof and publication");
    }
    public static void main(String[] args) throws Exception {
        var t=new ContractTest();
        try {
            t.course();
            System.out.println("PASS "+checks.get()+" checks");
        } finally {
            if (t.server!=null) t.server.close();
            t.client.close();
            try (var paths=Files.walk(t.tmp)) {
                for (Path path:paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }
}
