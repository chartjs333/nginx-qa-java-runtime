package qa.runtime;
import qa.git.Git;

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
    String projectNumber() { return "9002"; }
    final String project=projectNumber(), root="/api/v1/projects/"+project+"/", address="https://twin-local.invalid/synthetic/evolution.git";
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
        var req=HttpRequest.newBuilder(URI.create(origin+path)).timeout(Duration.ofSeconds(300));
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
        if (file!=null) Files.writeString(git.resolve(file),value);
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
        String tg=random();
        config.with("coordinated_rework",true,"telegram_sha256",hash(tg),"telegram",obj("chat_id",111,"user_id",222,"repositories",List.of("evolution")));
        boot(true);
        var page=http("/",null,null);
        ok(page.statusCode()==200 && new String(page.body(),UTF_8).contains("Runtime V3") &&
                page.headers().firstValue("Content-Security-Policy").orElse("").contains("frame-ancestors 'none'"));
        ok(http("/console.js",null,null).statusCode()==200);
        Obj message=obj("chat",obj("id",111),"from",obj("id",333,"is_bot",false),"text","/sprint evolution "+ref+" "+manifest);
        Obj update=obj("update_id",1,"message",message);
        call(403,"/internal/v3/telegram",operator,update);
        var webhook=HttpRequest.newBuilder(URI.create(origin+"/internal/v3/telegram"))
                .header("Content-Type","application/json").header("X-Telegram-Bot-Api-Secret-Token",tg);
        ok(client.send(webhook.POST(HttpRequest.BodyPublishers.ofByteArray(bytes(update))).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode()==403);
        message.child("from").put("id",222);
        var delivery=webhook.POST(HttpRequest.BodyPublishers.ofByteArray(bytes(update))).build();
        for (boolean replay:List.of(false,true)) {
            var res=client.send(delivery,HttpResponse.BodyHandlers.ofByteArray());
            ok(res.statusCode()==200 && object(parse(res.body())).is("deduplicated",replay));
        }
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
        try (var replica=config.containsKey("jdbc") ? new Server(policy,new Authority(data,config,false),0) : null;
             var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var calls=new ArrayList<Future<Obj>>();
            for (int i=0;i<12;i++) {
                if (replica==null || i%2==0) calls.add(pool.submit(()->call(200,start,operator,obj())));
                else calls.add(pool.submit(()->{
                    var activationRequest=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+replica.port()+start))
                            .header("Authorization","Bearer "+operator).POST(HttpRequest.BodyPublishers.noBody()).build();
                    var res=client.send(activationRequest,HttpResponse.BodyHandlers.ofByteArray());
                    ok(res.statusCode()==200);
                    return object(parse(res.body()));
                }));
            }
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
        Obj context=call(200,assignment+"/scope-request-context",builder,null);
        String endpoint=context.str("endpoint");
        Obj revisions=context.select("expected_scope_revision","expected_execution_revision");
        Obj change=revisions.copy().with("assignment_id",aid(c),"idempotency_key","scope-1","reason","Review fixture",
                "proposal",obj("node_ids",List.of("build"),"reviewer_ids",List.of(),"retained_restrictions",List.of("Only reports"),
                        "instructions","Check synthetic scope"),"source",obj("repository_key",Policy.canonical(address),"commit",base,"path",task));
        call(403,endpoint,reviewA,change);
        String rid=call(200,endpoint,builder,change).str("request_id");
        ok(call(200,endpoint,builder,change).is("deduplicated",true));
        Obj approve=revisions.copy().with("idempotency_key","decision-1","action","approve");
        String decisions=endpoint+"/"+rid+"/decisions";
        call(403,decisions,builder,approve);
        call(409,decisions,operator,approve);
        String validation=call(200,endpoint+"/"+rid+"/validate",operator,obj()).str("validation_id");
        call(200,decisions,operator,approve.with("validation_id",validation));
        ok(call(200,decisions,operator,approve).is("deduplicated",true));
        Obj scope=call(200,assignment+"/effective-scope",builder,null);
        ok(call(200,DISCOVER,builder,query).is("execution_authorized",false));
        String ack=assignment+"/effective-scope/ack";
        call(409,ack,builder,obj("schema_version",1,"scope_context",obj()));
        call(200,ack,builder,obj("schema_version",1,"scope_context",scope.child("scope_context")));
        boot(false);
        Obj notes=call(200,assignment+"/scope-notifications",builder,null);
        ok(notes.rows("notifications").stream().anyMatch(n->n.is("acknowledged",true)));
        ok(notes.rows("notifications").stream().anyMatch(n->n.is("status","approved")));
        Obj identity=call(200,DISCOVER,builder,query);
        ok(identity.is("execution_authorized",true));
        ok(sha(http(assignment+"/input-bundle",builder,null).body()).equals(c.child("workspace").str("artifact")));
        Obj file=obj("repository_key",Policy.canonical(address),"commit",base,"path",task);
        call(403,assignment+"/source-file",reviewA,file);
        call(403,assignment+"/source-file",builder,file.copy().with("path",manifest));
        ok(call(200,assignment+"/source-file",builder,file).is("base64",Base64.getEncoder().encodeToString(bytes(marker))));
        call(403,root+"storage",builder,null);
        ok(call(200,root+"storage",operator,null).num("used_bytes")>0);
        String head=candidate(base,null,"first");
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
        Obj routing=claim(coordinator);
        Obj retry=obj("assignment_id",aid(routing),"action","ROUTE_REWORK","idempotency_key","route",
                "parameters",obj("rejected_result_key",outcome.str("result_key"),"feedback","correct and retry"));
        call(409,submitPath(routing),coordinator,retry.copy().with("parameters",obj("rejected_result_key","wrong","feedback","retry")));
        call(200,submitPath(routing),coordinator,retry);
        Obj lost=call(200,DISCOVER,builder,query);
        String incident=root+"assignments/"+aid(lost)+"/handoff-failed";
        Obj target=outcome.select("result_key");
        call(409,incident,operator,target);
        call(200,DELIVERY+"nack",builder,receipt(lost));
        call(200,incident,operator,target);
        call(404,DISCOVER,builder,query);
        Obj handoff=claim(coordinator);
        call(200,submitPath(handoff),coordinator,obj("assignment_id",aid(handoff),"action","RETRY_HANDOFF",
                "idempotency_key","redelivery","parameters",target));
        call(409,DELIVERY+"ack",builder,receipt(lost));
        Obj rework=claim(builder);
        ok(aid(rework).equals(aid(lost)));
        ok(!aid(rework).equals(aid(c)) && rework.child("assignment").is("initial_head_commit",head));
        String improved=candidate(head,null,"fixed");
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
    void nextSource(Obj graph) throws Exception {
        git("checkout","-f","twin-evolution/"+scenario);
        source(graph);
    }
    void sequence() throws Exception {
        nextSource(graph());
        config.put("session",obj("sprint",sid,"phones",List.of("2864","2891","2892","2860"),"workers",obj("first",hash(launcher),"other",hash("seq."+extra))));
        boot(false);
        call(200,root+"sprints/start-from-git",operator,descriptor("sequence"));
        call(404,DISCOVER,builder,query);
        call(403,"/api/v1/agents/whoami",builder,null);
        ok(call(200,"/api/v1/agents/whoami",launcher,null).is("project_id",project));
        call(409,"/api/v1/agents/whoami","seq."+extra,null);
        ok(call(200,"/api/v1/agents/available","seq."+extra,null).is("available",false));
        Obj dynamic=config.copy();
        dynamic.child("repositories").child("evolution").put("game",false);
        dynamic.child("session").remove("sprint");
        dynamic.child("session").put("repository_id","evolution");
        Policy next=new Policy(dynamic);
        ok(authority.run(tx->new AgentProtocol(next,tx,launcher).available()).is("available",true));
        Obj pending=call(200,DISCOVER,launcher,query);
        Obj repeated=call(200,DISCOVER,launcher,query);
        ok(receipt(pending).equals(receipt(repeated)));
        String obsolete=cap(pending,null);
        call(403,DELIVERY+"ack",launcher,receipt(pending));
        call(200,DELIVERY+"nack",obsolete,receipt(pending));
        Obj builderCard=claim(launcher);
        call(403,DELIVERY+"ack",obsolete,receipt(pending));
        Obj stop=payload(builderCard,base).with("status","NEED_DECISION");
        call(200,submitPath(builderCard),cap(builderCard,null),stop);
        call(403,submitPath(builderCard),cap(builderCard,null),stop);
        Obj coord=claim(launcher);
        ok(coord.is("assignment_kind","coordinator"));
        Obj parameters=obj("source_commit",base,"node_id","build");
        Obj recovery=obj("assignment_id",aid(coord),"idempotency_key","try-2","action","CONTINUE_NODE","parameters",parameters);
        call(409,submitPath(coord),cap(coord,null),recovery.copy().with("parameters",parameters.copy().with("source_commit","unknown")));
        call(403,submitPath(coord),cap(coord,null),recovery.copy().with("action","APPLY_REPAIR","parameters",obj()));
        call(200,submitPath(coord),cap(coord,null),recovery);
        Obj fresh=claim(launcher);
        ok(!aid(builderCard).equals(aid(fresh)));
        String head=candidate(base,"change","resumed");
        Obj body=stage(fresh,head);
        call(200,submitPath(fresh),cap(fresh,null),body);
        try (var pool=new qa.agent.ProjectPool(List.of(new qa.agent.SequentialClient(URI.create(origin),"seq."+extra,project,address),
                new qa.agent.SequentialClient(URI.create(origin),launcher,project,address)))) {
            Obj card=pool.acquire().orElseThrow();
            var client=pool.selected();
            client.heartbeat();
            ok(!card.child("sequence").containsKey("capability") && !card.child("delivery").containsKey("receipt"));
            String id=aid(card);
            card.child("agent").put("phone","0000");
            fails(409,()->client.submit(obj("assignment_id",id,"status","APPROVE")));
            ok(client.acknowledge(id).is("execution_authorized",true));
            ok(sha(client.inputBundle(id)).equals(card.child("assignment").str("artifact")));
            pool.submit(obj("assignment_id",id,"status","APPROVE"));
            fails(409,()->client.submit(obj("assignment_id",id,"status","APPROVE")));
        }
        Obj pendingReview=claim(launcher);
        var backup=new ByteArrayOutputStream();
        authority.run(tx->{tx.backup(backup);return null;});
        Obj local=config.copy(); local.remove("jdbc");
        Authority restored=new Authority(tmp.resolve("restored"),local,true);
        byte[] corrupt=backup.toByteArray(); corrupt[corrupt.length-1]^=1;
        fails(400,()->restored.run(tx->{tx.restore(new ByteArrayInputStream(corrupt));return null;}));
        restored.run(tx->{tx.restore(new ByteArrayInputStream(backup.toByteArray()));return null;});
        fails(409,()->restored.run(tx->{tx.restore(new ByteArrayInputStream(backup.toByteArray()));return null;}));
        String before=origin;
        try (var replica=new Server(new Policy(local),restored,0)) {
            origin="http://127.0.0.1:"+replica.port();
            call(403,submitPath(pendingReview),cap(pendingReview,null),obj("assignment_id",aid(pendingReview),"status","APPROVE"));
            approve(launcher);
            ok(call(200,root+"sprints/"+sid,operator,null).is("status","completed"));
        } finally { origin=before; }
        call(200,submitPath(pendingReview),cap(pendingReview,null),obj("assignment_id",aid(pendingReview),"status","APPROVE"));
        ok(call(200,root+"sprints/"+sid,operator,null).is("status","completed"));
        System.out.println("PASS sequential rotation, recovery, portable restore, tamper and old grant rejection");
    }
    void parallel() throws Exception {
        Obj g=graph();
        g.child("execution").remove("start_node");
        g.child("execution").with("mode","parallel","start_nodes",List.of("build","second"));
        g.rows("nodes").getFirst().child("transitions").put("DONE","join");
        g.list("nodes").add(node("second","2865","join").with("workspace",obj("access","write","git",
                obj("assigned_branch","agent/second","existing_branch_policy","create"))));
        g.list("nodes").add(node("join","2864","completed").with("agent",obj("phone","2866","id","join","name","join"),
                "workspace",obj("access","read","join_strategy","merge_no_ff")));
        String last=random();
        config.child("roles").put("2866",hash(last));
        config.remove("session");
        nextSource(g);
        boot(false);
        call(200,root+"sprints/start-from-git",operator,descriptor("parallel"));
        String repair="/api/v1/sprints/"+sid+"/repair";
        Obj patch=obj("expected_revision",1,"repair_source_commit",base,"idempotency_key","change-join",
                "patch",obj("prompts",obj("join",obj("task-join","Validate both inputs"))));
        call(409,repair,operator,patch.copy().with("patch",obj("profiles",obj("build","forbidden"))));
        Obj peers=g.child("execution").copy();
        peers.rows("reviewers").getFirst().put("phone","9999");
        call(409,repair,operator,patch.copy().with("patch",obj("reviewer_metadata",peers.list("reviewers"))));
        peers.rows("reviewers").getFirst().with("phone","2891","profile","Check both input reports");
        Obj route=g.child("coordinator").copy();
        route.child("routes").put("REVIEW_REJECTED","continuity");
        patch.child("patch").with("reviewer_metadata",peers.list("reviewers"),"coordinator_routing",route,
                "checksum_metadata",g.list("files"));
        ok(call(200,repair,operator,patch).num("graph_revision")==2);
        ok(call(200,repair,operator,patch).is("deduplicated",true));
        call(409,repair,operator,patch.copy().with("idempotency_key","other"));
        for (String role:List.of(builder,extra)) {
            Obj card=claim(role);
            String head=candidate(base,role.equals(builder)?"left":"right","hello");
            call(200,submitPath(card),role,stage(card,head));
            approve(reviewA);
            approve(reviewB);
        }
        String status=root+"sprints/"+sid;
        Obj gate=call(200,status,operator,null).rows("assignments").stream().filter(a->a.is("kind","integration")).findFirst().orElseThrow();
        String path=status+"/integrations/"+gate.str("assignment_id");
        call(404,DISCOVER,last,query);
        ok(sha(http(path+"/bundle",verifier,null).body()).equals(gate.str("artifact")));
        Obj proof=obj("commit",gate.str("result_commit"),"artifact",gate.str("artifact"),"evidence_sha256",hash("fixture-evidence"));
        call(403,path+"/verify",operator,proof);
        call(409,path+"/verify",verifier,proof.copy().with("commit",base));
        Obj rule=obj("repository_id","evolution","source_commit",base,"files",obj("left",hash("wrong"),"right",hash("hello")));
        var checks=new VerificationJobs(authority,obj("join",rule));
        checks.once();
        call(409,path+"/verify",verifier,proof);
        call(404,DISCOVER,reviewA,query);
        rule.child("files").put("left",hash("hello"));
        checks.once();
        call(409,path+"/verify",verifier,proof);
        approve(reviewA); approve(reviewB);
        Obj finalCard=claim(last);
        ok(finalCard.child("active_task").is("message","Validate both inputs") && finalCard.child("assignment").num("graph_revision")==2);
        bundle=http(root+"assignments/"+aid(finalCard)+"/input-bundle",last,null).body();
        call(200,submitPath(finalCard),last,stage(finalCard,gate.str("result_commit")));
        approve(reviewA); approve(reviewB);
        ok(call(200,status,operator,null).is("status","completed"));
        System.out.println("PASS parallel parents, no-ff integration, isolated verification and read-only join");
    }
    void nativePool(String executable) throws Exception {
        config.child("repositories").child("evolution").put("path",git.toString());
        Path dir=Files.createDirectories(tmp.resolve("pool"));
        Path socket=Path.of("build","ipc-"+UUID.randomUUID());
        var pb=new ProcessBuilder(executable).inheritIO();
        pb.environment().put("POOL_TEST_ROOT",dir.toString());
        pb.environment().put("POOL_TEST_SOCKET",socket.toString());
        pb.environment().put("POOL_TEST_EXECUTORS",dir.resolve("workers").toString());
        var p=pb.start();
        try {
            for (int i=0;i<200 && !Files.exists(socket);i++) Thread.sleep(10);
            ok(p.isAlive() && Files.exists(socket));
            nextSource(graph());
            Obj job=obj("job","check","port",8123,"health_path","/live","cpu_percent",100,
                    "memory_bytes",67108864,"process_count",32,"wall_time_seconds",30,"max_attempts",1,"startup_seconds",10,"backoff_seconds",1);
            config.put("pool",obj("socket",socket.toString(),"artifacts",dir.toString(),"results",dir.toString(),"jobs",obj("build",job)));
            boot(false);
            call(200,root+"sprints/start-from-git",operator,descriptor("pool"));
            Obj card=claim(builder);
            String path=root+"assignments/"+aid(card)+"/native/";
            call(409,path+"launch",operator,obj());
            Obj prepared=call(200,path+"prepare",operator,obj());
            ok(prepared.is("phase","prepared"));
            ok(call(200,path+"prepare",operator,obj()).is("generation",prepared.str("generation")));
            call(409,path+"collect",operator,obj());
            boot(false);
            ok(call(200,path+"status",operator,obj()).is("phase","prepared"));
            ok(call(200,path+"stop",operator,obj()).is("phase","stopped"));
            call(409,path+"launch",operator,obj());
            System.out.println("PASS Java to C++ Unix socket prepare, reconciliation and stop");
        } finally {
            p.destroy();
            if (!p.waitFor(5,TimeUnit.SECONDS)) p.destroyForcibly();
            Files.deleteIfExists(socket);
        }
    }
    void modelConflict() throws Exception {
        Obj g=graph();
        g.child("execution").remove("start_node");
        g.child("execution").with("mode","parallel","start_nodes",List.of("build","second"));
        g.rows("nodes").getFirst().child("transitions").put("DONE","join");
        g.list("nodes").add(node("second","2865","join").with("workspace",obj("access","write","git",
                obj("assigned_branch","agent/second","existing_branch_policy","create"))));
        g.list("nodes").add(node("join","2866","completed").with("workspace",obj("access","read","join_strategy","merge_no_ff")));
        config.child("roles").put("2866",hash(random()));
        config.put("resolver",obj("model","llama3.2:3b","paths",List.of("notes.txt")));
        nextSource(g);
        boot(true);
        call(200,root+"sprints/start-from-git",operator,descriptor("model-conflict"));
        for (String role:List.of(builder,extra)) {
            Obj card=claim(role);
            String head=candidate(base,"notes.txt",role.equals(builder)?"Supported colors: green, blue\n":"Supported colors: blue, red\n");
            call(200,submitPath(card),role,stage(card,head));
            approve(reviewA);
            approve(reviewB);
        }
        String status=root+"sprints/"+sid, path=status+"/integrations/join/propose";
        Obj body=obj("path","notes.txt","idempotency_key","test-proposal");
        call(403,path,game,body);
        call(403,path,operator,body.copy().with("path","unlisted.txt"));
        Obj model=call(200,path,operator,body);
        ok(model.is("model","llama3.2:3b") && model.str("response_sha256").matches("[0-9a-f]{64}"));
        ok(call(200,path,operator,body).equals(model));
        Obj sprint=call(200,status,operator,null);
        ok(sprint.is("status","active"));
        if (model.is("decision","PROPOSE")) {
            ok(sprint.rows("assignments").stream().anyMatch(a->a.is("kind","integration")
                    && a.is("status","verification_pending") && a.is("result_commit",model.str("commit"))));
        } else ok(model.is("decision","DECLINE") && !sprint.list("blockers").isEmpty());
        call(404,DISCOVER,reviewA,query);
        Files.writeString(Path.of("build/resolver-receipt.json"),encode(model));
        System.out.println("PASS Ollama conflict response "+model.str("decision")+" without auto-approval");
    }
    void gitConflict() throws Exception {
        try (var g=new Git()) {
            String start=g.source(git,ref);
            String left=candidate(start,"collision.txt","left\n");
            g.load(bundle,start,false);
            String right=candidate(start,"collision.txt","right\n");
            g.load(bundle,start,false);
            fails(409,()->g.merge(List.of(left,right)));
            fails(409,()->g.conflict(left,right,"wrong.txt"));
            ok(g.conflict(left,right,"collision.txt").str("contents").contains("<<<<<<<"));
            fails(409,()->g.resolveText(left,right,"collision.txt","<<<<<<<"));
            String head=g.resolveText(left,right,"collision.txt","both\n");
            g.ancestor(left,head);
            g.ancestor(right,head);
            ok(new String(g.blob(head,"collision.txt"),UTF_8).equals("both\n"));
        }
        git("checkout","-f","twin-evolution/"+scenario);
        Obj process=obj("command",List.of("approved"),"cwd","src","environment",obj());
        Obj mapped=node("build","2864","completed");
        mapped.child("workspace").put("process",process);
        Obj job=obj("process_sha256",digest(List.of(process,obj())));
        ok(NativePool.mapping(graph(),mapped,job).equals("src"));
        process.put("command",List.of("changed"));
        fails(422,()->NativePool.mapping(graph(),mapped,job));
        Obj c=obj("members",obj(),"expires",0L,"epoch",0L);
        ok(Cluster.beat(c,"one","boot",1,obj()));
        ok(!Cluster.beat(c,"two","standby",2,obj()));
        fails(409,()->Cluster.beat(c,"one","imposter",3,obj()));
        ok(Cluster.beat(c,"two","standby",Cluster.TTL+2,obj()) && c.num("epoch")==2);
        Obj member=c.child("members").child("two");
        Obj place=obj("owner","two","boot","standby","job","check");
        Obj active=obj("attempt",obj("phase","running"),"placement",place);
        long expired=member.num("expires");
        ok(!Cluster.expire(c.child("members"),active,expired));
        place.put("relocatable",true);
        ok(!Cluster.expire(c.child("members"),active,expired-1));
        for (int i=1;i<=3;i++) {
            active.with("attempt",obj("phase","running","generation","g"+i),"placement",place);
            ok(Cluster.expire(c.child("members"),active,expired));
            ok(active.list("fenced_attempts").size()==i);
            if (i<3) ok(!active.containsKey("attempt") && active.is("required_job","check"));
        }
        ok(active.child("attempt").is("phase","failed"));
        System.out.println("PASS conflict boundaries, scheduler epoch, stale worker fence and placement budget");
    }
    static void transitionJournal() throws Exception {
        Obj token=obj("result_key","result-1","status","consumed","consumed_by_occurrence_id","inspect-1");
        Obj tokens=obj("token-1",token);
        Obj journal=obj("disposition","accepted","transition_token_ids",List.of("token-1"),
                "state","NEXT_ASSIGNMENT_ENQUEUED","target_occurrence_ids",List.of("inspect-1"));
        LegacyTransitions.validateAccepted(tokens,"result-1",journal);
        fails(409,()->LegacyTransitions.validateAccepted(tokens,"result-2",journal));
        for (List<?> ids:List.of(List.of(),List.of("unknown"),List.of(1),List.of("token-1","token-1")))
            fails(409,()->LegacyTransitions.validateAccepted(tokens,"result-1",journal.copy().with("transition_token_ids",ids)));
        for (List<?> targets:List.of(List.of(),List.of("inspect-2"),List.of("inspect-1","inspect-2")))
            fails(409,()->LegacyTransitions.validateAccepted(tokens,"result-1",journal.copy().with("target_occurrence_ids",targets)));
        Obj committed=journal.copy().with("state","TRANSITION_COMMITTED","target_occurrence_ids",List.of());
        fails(409,()->LegacyTransitions.validateAccepted(tokens,"result-1",committed));
        token.remove("consumed_by_occurrence_id");
        for (String status:List.of("available","terminal")) {
            token.put("status",status);
            LegacyTransitions.validateAccepted(tokens,"result-1",committed);
            fails(409,()->LegacyTransitions.validateAccepted(tokens,"result-1",journal));
            fails(409,()->LegacyTransitions.validateAccepted(tokens,"result-1",
                    committed.copy().with("target_occurrence_ids",List.of("inspect-1"))));
        }
        System.out.println("PASS legacy journal state, result, token and exact successor occurrence");
    }
    void migration() throws Exception {
        Path pack=Files.createDirectories(tmp.resolve("package"));
        Obj local=config.copy();
        local.remove("jdbc"); local.remove("pool"); local.remove("session");
        Obj s=authority.run(tx->tx.state.child("sprints").child(sid).copy());
        Obj ident=s.child("identity");
        Obj graph=s.child("graph");
        String projectKey=digest(List.of(project,sid));
        Obj a=s.child("assignments").records().stream().filter(x->x.is("node_id","build") && x.num("rework_cycle")==0).findFirst().orElseThrow();
        Obj assignment=a.select("node_id","occurrence_id","assignment_id","workspace_id","initial_head_commit","source_commit","migration_state")
                .with("status","active");
        Obj workspace=a.select("assignment_id","workspace_id","artifact").with("legacy_branch",a.str("branch"),"head",base);
        byte[] source=authority.run(tx->tx.read(a.str("artifact")));
        Files.write(Files.createDirectory(pack.resolve("artifacts")).resolve(a.str("artifact")+".bundle"),source);
        Obj active=obj("sprint_id",sid,"schema_version",2,"identity",ident,"status","active",
                "graph_revision",1,"graph_revisions",List.of(obj("source","activation","artifact_source_commit",base,
                        "definition",graph,"definition_sha256",digest(graph))),"workflow",obj("transition_tokens",List.of()),
                "assignments",List.of(assignment),"workspaces",List.of(workspace),"active_assignment_ids",List.of(a.str("assignment_id")));
        for (String key:List.of("result_receipts","review_assignments","reviews","reworks","integrations","repairs",
                "coordinator_contexts","recovery_records","transition_journal","blocker_observations","processes","port_leases","branch_leases"))
            active.put(key,List.of());
        Obj snapshot=obj("project_id",project,"sprint_id",sid);
        byte[] records=bytes(obj("sequence",1,"snapshot",snapshot,"snapshot_sha256",digest(snapshot),"checkpoint_id","first"));
        Obj state=active.select("sprint_id","assignments","workspaces","branch_leases","active_assignment_ids").with(
                "runtime_kind","native-isolated-pool","schema_version",3,"native_attempts",List.of(),"legacy_status","active",
                "project_id",project,"checkpoint_count",1,"checkpoints_sha256",sha(records),"archive_sha256",digest(active));
        Obj index=obj("format","managed-v3-cutover","sprints",List.of(obj("key",projectKey,"sha256",digest(state))));
        Files.write(pack.resolve(projectKey+".legacy.json"),bytes(active));
        Files.write(pack.resolve(projectKey+".v3.json"),bytes(state));
        Files.write(pack.resolve("manifest.json"),bytes(index));
        Files.write(pack.resolve("READY.json"),bytes(obj("manifest_sha256",digest(index))));
        Authority dest=new Authority(tmp.resolve("imported"),local,true);
        Authority.Mutation<Obj> op=tx->new Cutover(pack,new Intake(new Policy(local),tx)).apply();
        Path checkpoints=pack.resolve(projectKey+".checkpoints.jsonl");
        Files.write(checkpoints,new byte[]{0});
        fails(409,()->dest.run(op));
        Files.write(checkpoints,records);
        ok(dest.run(op).num("imported")==1);
        ok(dest.run(op).is("replay",true));
        Obj card=dest.run(tx->new AgentProtocol(new Policy(local),tx,builder).discover(query));
        ok(aid(card).equals(a.str("assignment_id")) && card.is("execution_authorized",false));
        Obj effective=obj("tasks",List.of(obj("message","Inspect the frozen input")),"profile","Inspector");
        Obj rule=obj("agent_id","build","agent_phone","2864","effective",effective);
        Obj amendment=obj("amendment_id","change","effective_revision",1,"node_overrides",obj("build",rule));
        Obj context=amendment.select("amendment_id","effective_revision").with("assignment_id",a.str("assignment_id"),
                "agent_id","build","effective_scope_sha256",digest(effective),"ack_required",true);
        Obj binding=context.copy().with("effective",effective,"effective_core",effective,"agent_phone","2864",
                "issued",effective,"scope_context",context,"scope_context_sha256",digest(context));
        Obj control=obj("schema_version",1,"active_amendment_id","change","effective_revision",1,
                "amendments",List.of(amendment),"assignment_bindings",obj(a.str("assignment_id"),binding));
        active.put("scope_control",control);
        writePackage(pack,projectKey,state,active);
        Authority governed=new Authority(tmp.resolve("governed"),local,true);
        binding.put("scope_context_sha256",hash("invalid"));
        writePackage(pack,projectKey,state,active);
        fails(409,()->governed.run(op));
        binding.put("scope_context_sha256",digest(context));
        writePackage(pack,projectKey,state,active);
        ok(governed.run(op).num("imported")==1);
        Obj governedCard=governed.run(tx->new AgentProtocol(new Policy(local),tx,builder).discover(query));
        ok(governedCard.child("effective_scope").is("requires_scope_ack",true));
        ok(governedCard.child("active_task").is("message","Inspect the frozen input"));
        active.remove("scope_control");
        Obj r=s.child("receipts").child(a.str("result_key"));
        String key=r.str("result_key"), artifact=r.str("artifact"), commit=r.str("result_commit");
        byte[] priorBundle=authority.run(tx->tx.read(artifact));
        Files.write(pack.resolve("artifacts/"+artifact+".bundle"),priorBundle);
        assignment.put("status","reviews_pending");
        workspace.with("artifact",artifact,"head",commit);
        List<Obj> peers=s.child("assignments").records().stream().filter(t->t.is("kind","review") && t.is("result_key",key))
                .map(t->t.copy().with("status","active","decision",null)).toList();
        Obj first=peers.getFirst().with("status","decided","decision","APPROVE");
        active.with("review_assignments",peers,"reviews",List.of(first),"result_receipts",List.of(r),
                "transition_journal",List.of(r.copy().with("state","REVIEWS_PENDING","transition_token_ids",List.of())));
        state.with("result_artifacts",List.of(r.copy().with("head",commit)));
        writePackage(pack,projectKey,state,active);
        Authority review=new Authority(tmp.resolve("review"),local,true);
        ok(review.run(op).num("imported")==1);
        review.run(tx->{
            Workflow flow=new Workflow(tx,tx.state.child("sprints").child(sid));
            ok(flow.peers(key).stream().filter(t->t.is("decision","APPROVE")).count()==1);
            Obj pending=flow.peers(key).stream().filter(t->t.is("status","active")).findFirst().orElseThrow();
            ok(!pending.containsKey("delivery"));
            flow.submit(pending,obj("assignment_id",pending.str("assignment_id"),"status","APPROVE"));
            ok(flow.receipts().child(key).is("approved",true));
            return null;
        });
        first.put("reviewer_phone","9999");
        writePackage(pack,projectKey,state,active);
        Authority invalid=new Authority(tmp.resolve("invalid-review"),local,true);
        fails(409,()->invalid.run(op));

        for (String field:List.of("assignments","active_assignment_ids","workspaces","reviews","review_assignments","result_receipts","transition_journal")) {
            active.put(field,List.of());
            if (state.containsKey(field)) state.put(field,List.of());
        }
        active.with("workflow",null,"status","failed","workspace_source_commit",base,
                "import_attempts",List.of(obj("attempt_id","old","status","failed","identity",ident)));
        state.with("result_artifacts",List.of(),"legacy_status","failed",
                "source_artifacts",List.of(obj("head",base,"artifact",a.str("artifact"))),
                "import_recovery",List.of(obj("attempt_id","old","generation",0,"source_commit",base,
                        "plans",List.of(obj("node_id","build","initial_head_commit",base)))));
        writePackage(pack,projectKey,state,active);
        Authority recovery=new Authority(tmp.resolve("recovery"),local,true);
        ok(recovery.run(op).num("imported")==1);
        Obj retry=obj("failed_attempt_id","wrong","recovery_idempotency_key","second");
        Authority.Mutation<Obj> repeat=tx->new ImportRecovery(new Intake(new Policy(local),tx),sid).retry(retry);
        fails(409,()->recovery.run(repeat));
        retry.put("failed_attempt_id","old");
        ok(recovery.run(repeat).is("status","active"));
        ok(recovery.run(repeat).is("deduplicated",true));
        retry.put("recovery_idempotency_key","third");
        fails(409,()->recovery.run(repeat));
        Path unused=tmp.resolve("imported/bundles/"+hash("unused"));
        Files.writeString(unused,"unused");
        ok(dest.run(tx->tx.storage(false)).num("orphan_count")==1 && Files.exists(unused));
        ok(dest.run(tx->tx.storage(true)).num("deleted")==1 && !Files.exists(unused));
        ok(Arrays.equals(source,dest.run(tx->tx.read(a.str("artifact")))));
        System.out.println("PASS cutover, tamper, fresh delivery, pending quorum, frozen import retry and GC");
    }
    void writePackage(Path pack,String projectKey,Obj state,Obj archive) throws Exception {
        state.put("archive_sha256",digest(archive));
        Obj index=obj("format","managed-v3-cutover","sprints",List.of(obj("key",projectKey,"sha256",digest(state))));
        Files.write(pack.resolve(projectKey+".legacy.json"),bytes(archive));
        Files.write(pack.resolve(projectKey+".v3.json"),bytes(state));
        Files.write(pack.resolve("manifest.json"),bytes(index));
        Files.write(pack.resolve("READY.json"),bytes(obj("manifest_sha256",digest(index))));
    }
    void publisher() throws Exception {
        git("checkout","-f","twin-evolution/"+scenario);
        git("checkout","-b","evolution-template");
        git("rm",task);
        Files.writeString(git.resolve("contract.txt"),"fixture");
        Obj graph=graph();
        graph.put("files",List.of(obj("path","contract.txt","sha256",hash("fixture"))));
        graph.child("git").put("source_ref","refs/heads/evolution-template");
        source(graph);
        Path remote=tmp.resolve("tasks.git");
        git("clone","--bare",git.toString(),remote.toString());
        config.child("repositories").child("evolution").put("path",remote.toString());
        boot(false);
        try (TwinClient twin=new TwinClient(URI.create(origin),project,game)) {
            Obj first=obj("scenario",hash("stage-1"),"request_sha256",hash("proposal-1"),"graph",obj("stage",1L));
            fails(409,()->twin.publishAndSubmit("evolution",remote,"refs/heads/evolution-template",hash("bad"),first));
            for (int stage=1;stage<=9;stage++) {
                Obj expected=obj("scenario",hash("stage-"+stage),"request_sha256",hash("proposal-"+stage),
                        "graph",obj("stage",(long)stage));
                Obj binding=twin.publishAndSubmit("evolution",remote,"refs/heads/evolution-template",base,expected);
                if (stage==1) ok(twin.publishAndSubmit("evolution",remote,"refs/heads/evolution-template",base,first).equals(binding));
                Obj work=claim(builder);
                String input=root+"assignments/"+aid(work)+"/input-bundle";
                byte[] source=http(input,builder,null).body();
                try (var isolated=new Git()) {
                    String start=isolated.load(source,binding.str("source_commit"),true);
                    ok(expected.equals(parse(isolated.blob(start,task))));
                    String head=isolated.commitFiles(start,Map.of(result,bytes(expected),report,bytes(calculation)));
                    bundle=isolated.export();
                    call(200,submitPath(work),builder,stage(work,head));
                    approve(reviewA);
                    approve(reviewB);
                    ok(twin.verify(binding,expected,calculation).is("commit",head));
                }
            }
        }
        System.out.println("PASS game client publishes and verifies nine synthetic Git task fixtures");
    }
    public static void main(String[] args) throws Exception {
        var t=new ContractTest();
        try {
            if (System.getenv("QA_TEST_RESOLVER")!=null) { t.modelConflict(); return; }
            HumanCourse.checks();
            StudyCourse.checks();
            t.gitConflict();
            t.course();
            transitionJournal();
            t.migration();
            t.sequence();
            t.parallel();
            t.publisher();
            if (System.getenv("QA_POOL_TEST")!=null) t.nativePool(System.getenv("QA_POOL_TEST"));
            System.out.println("PASS "+checks.get()+" checks");
        } finally {
            if (t.server!=null) t.server.close();
            t.client.close();
            Git.cleanup(t.tmp);
        }
    }
}
