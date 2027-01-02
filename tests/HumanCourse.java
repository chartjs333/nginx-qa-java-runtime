package qa.runtime;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import qa.git.Git;
import static qa.protocol.Json.*;
import static qa.runtime.AgentProtocol.*;

/** A synthetic gateway and machine actors. All assignments, HTTP and storage are managed by Server. */
public final class HumanCourse extends ContractTest implements AutoCloseable,HumanGateway {
    byte[] pdf=SamplePdf.render();
    boolean fields;
    final Obj source=obj("material_id","sample","page",1,"sha256",sha(pdf));
    final List<Obj> messages=new CopyOnWriteArrayList<>();
    String human,firstKey,firstHead;
    volatile boolean corrupt;
    String projectNumber() { return "9015"; }
    public String environment() { return "SYNTHETIC"; }
    public void authenticate(Obj input) {
        check(input.str("email").endsWith("@example.invalid") && input.is("proof","MOCK") && input.is("mfa_code","TEST"),401,"MFA_REQUIRED");
    }
    public byte[] material(String digest) { return corrupt?new byte[0]:digest.equals(sha(pdf))?pdf:SamplePdf.render("SECOND SYNTHETIC EXCERPT"); }
    public void send(Obj envelope) { messages.add(envelope); }
    HumanCourse(Path web) throws Exception {
        Obj doc=obj("instructions","Resolve the discrepancy in the synthetic catalogue. Cite the source page.",
            "rules",List.of("Read the label in the document. Do not infer missing labels."),
            "context",obj("field","label","record","sample-01"),
            "positions",List.of(obj("label","A","argument","The label is BLUE"),obj("label","B","argument","The label is RED")),
            "materials",List.of(obj("material_id","sample","media_type","application/pdf","pages",1,"sha256",sha(pdf))),
            "excerpts",List.of(obj("quote",SamplePdf.LABEL,"source",source)));
        Obj cfg=obj("port",web==null?0:8787,"admin_email","admin@example.invalid","cases",obj("document-demo",
            obj("repository",Policy.canonical(address),"document",doc)));
        if (web!=null) {
            config.remove("jdbc");
            cfg.put("web_root",web.resolve("human-agent/web").toAbsolutePath().toString());
        }
        config.put("humans",cfg);
    }
    void boot(boolean init) throws Exception {
        if (server!=null) server.close();
        policy=new Policy(config);
        authority=new Authority(data,config,init);
        server=new Server(policy,authority,0,this);
        origin="http://127.0.0.1:"+server.port();
        human="http://127.0.0.1:"+server.humans.port()+"/human/v1";
    }
    public void close() throws java.io.IOException {
        if (server!=null) server.close();
        client.close();
        Git.cleanup(tmp);
    }
    Obj rule(String role) {
        return obj("role",role,"node_id",role.equals("COORDINATOR")?"continuity":"build","mode","HUMAN",
            "case_id","document-demo","qualification","demo","blind",true,"channels",List.of("EMAIL","PUSH"),
            "deadline_seconds",86400,"reminder_seconds",3600,"max_reassignments",2);
    }
    Obj arbitration() { return rule("ARBITER").with("threshold",1,"budget",1); }
    void start(Obj graph,Obj... rules) throws Exception {
        graph.child("execution").put("max_rework_cycles",rules.length==1 && rules[0].containsKey("threshold") ? rules[0].num("threshold")-1 : 0L);
        graph.put("human_policy",obj("version",1,"rules",List.of(rules)));
        source(graph);
        boot(true);
        authority.run(tx->{
            Humans h=new Humans(tx);
            for(String name:List.of("arbiter","peer")) h.add(name,obj("email",name+"@example.invalid","display_name",name,
                "roles",List.copyOf(HumanFlow.ACTIONS.keySet()),"qualifications",List.of("demo"),"project_id",project),false);
            return null;
        });
        call(200,root+"sprints/start-from-git",operator,descriptor("first"));
    }
    Obj work(String label) throws Exception {
        Obj a=claim(builder);
        String head=candidate(a.child("assignment").str("initial_head_commit"),"catalogue.txt",label);
        return call(200,submitPath(a),builder,stage(a,head).with("result","The label is "+label));
    }
    void reject(String evidence) throws Exception {
        Obj review=claim(reviewA);
        call(200,submitPath(review),reviewA,obj("assignment_id",aid(review),"status","REJECT","feedback","The label is RED",
            "objection",obj("kind","CONTENT","id","label","evidence_sha256",evidence)));
    }
    void dispute() throws Exception {
        start(graph(),arbitration());
        Obj first=work("BLUE");
        firstKey=first.str("result_key"); firstHead=first.str("result_commit");
        reject(sha(pdf));
        call(404,DISCOVER,reviewB,query);
        call(404,DISCOVER,builder,query);
        call(404,DISCOVER,coordinator,query);
        ok(status().equals("active"));
    }
    String status() throws Exception { return call(200,root+"sprints/"+sid,operator,null).str("status"); }
    void resume() throws Exception {
        Obj next=work("BLUE (verified)");
        ok(!next.is("result_commit",firstHead) && !next.is("result_key",firstKey));
        approve(reviewA);
        ok(status().equals("active"));
        approve(reviewB);
        ok(status().equals("completed"));
        authority.run(tx->{
            Workflow w=new Workflow(tx,tx.state.child("sprints").child(sid));
            ok(!w.receipts().child(firstKey).is("approved",true));
            ok(w.peers(firstKey).stream().anyMatch(a->a.is("decision","REJECT")));
            ok(w.peers(next.str("result_key")).stream().filter(a->a.is("decision","APPROVE")).count()==2);
            return null;
        });
    }
    Object api(int expected,String path,String token,Obj body,String key) throws Exception {
        var req=HttpRequest.newBuilder(URI.create(human+path));
        if(fields) req.header("X-Human-UI","fields-1");
        if(token!=null) req.header("Authorization","Bearer "+token);
        if(key!=null) req.header("Idempotency-Key",key);
        if(body!=null) req.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(bytes(body)));
        var r=client.send(req.build(),HttpResponse.BodyHandlers.ofByteArray());
        if (r.statusCode()!=expected) throw new AssertionError(path+" expected "+expected+" got "+r.statusCode()+" "+new String(r.body()));
        ok(r.headers().firstValue("X-Human-Backend").orElseThrow().equals("Managed-V3"));
        if (expected==204) return null;
        return r.headers().firstValue("Content-Type").orElseThrow().equals("application/pdf")?r.body():parse(r.body());
    }
    Obj credentials(String id) { return obj("email",id+"@example.invalid","proof","MOCK","mfa_code","TEST","installation_id","web"); }
    String login(String id) throws Exception {
        return object(api(200,"/auth/login",null,credentials(id),null)).str("access_token");
    }
    Obj card(String token) throws Exception {
        return object(((List<?>)api(200,"/assignments",token,null,null)).getLast());
    }
    void roundtrip() throws Exception {
        dispute();
        api(401,"/auth/login",null,credentials("arbiter").with("mfa_code","wrong"),null);
        api(401,"/me",operator,null,null);
        String token=login("arbiter");
        Obj c=card(token);
        ok(c.is("result_key",firstKey) && c.is("sprint_id",sid) && c.is("status","ASSIGNED"));
        String path="/assignments/"+c.str("assignment_id");
        api(404,path,login("peer"),null,null);
        api(403,"/admin/agents",token,null,null);
        api(403,"/admin/assignments",token,null,null);
        ok(((List<?>)api(200,"/admin/assignments",login("admin"),null,null)).size()==1);
        api(409,path+"/case",token,null,null);
        Obj bind=c.select("generation","input_sha256","result_key");
        api(409,path+"/ack",token,bind.copy().with("generation",2),null);
        api(200,path+"/ack",token,bind,null);
        boot(false);
        Obj d=object(api(200,path+"/case",token,null,null));
        ok(d.rows("positions").size()==2 && d.rows("positions").stream().noneMatch(p->p.containsKey("origin")));
        corrupt=true;
        api(502,path+"/materials/sample",token,null,null);
        corrupt=false;
        ok(Arrays.equals(pdf,(byte[])api(200,path+"/materials/sample",token,null,null)));
        Obj vote=bind.with("action","SUPPORT_A","payload",obj(),"confirmed",true,"rationale","BLUE","evidence",List.of(source));
        String key=HumanTasks.uid(),url=path+"/decisions";
        api(409,url,token,vote.copy().with("input_sha256",hash("stale")),key);
        api(422,url,token,vote.copy().with("evidence",List.of(source.copy().with("page",2))),key);
        api(422,url,token,vote.copy().with("action","APPROVE"),key);
        Obj r=object(api(200,url,token,vote,key));
        ok(r.equals(api(200,url,token,vote,key)));
        api(409,url,token,vote.copy().with("action","STOP"),key);
        api(409,url,token,vote,HumanTasks.uid());
        ok(((List<?>)api(200,path+"/history",token,null,null)).size()==3);
        resume();
        ok(r.equals(api(200,path+"/receipt",token,null,null)));
    }
    static HumanCourse isolated() throws Exception {
        HumanCourse t=new HumanCourse(null);
        t.config.remove("jdbc");
        return t;
    }
    Obj vote(String name,String role,String action) throws Exception {
        String token=login(name);
        Obj c=((List<?>)api(200,"/assignments",token,null,null)).stream().map(qa.protocol.Json::object)
            .filter(a->a.is("status","ASSIGNED") && a.is("role",role)).findFirst().orElseThrow();
        String path="/assignments/"+c.str("assignment_id");
        Obj bind=c.select("generation","input_sha256","result_key");
        api(200,path+"/ack",token,bind,null);
        Obj d=object(api(200,path+"/case",token,null,null));
        ok(d.is("result_key",c.str("result_key")));
        if (role.equals("REVIEWER") || role.equals("VALIDATOR")) ok(d.child("context").containsKey("summary_sha256"));
        Obj v=bind.with("action",action,"payload",obj("value","BLUE"),"confirmed",true,"rationale","Read source","evidence",List.of(source));
        return object(api(200,path+"/decisions",token,v,HumanTasks.uid()));
    }
    void roles() throws Exception {
        Obj g=graph();
        g.rows("nodes").getFirst().child("workspace").put("access","read");
        start(g,rule("EXECUTOR"),rule("REVIEWER").with("reviewer_index",1));
        call(404,DISCOVER,builder,query);
        vote("arbiter","EXECUTOR","SUBMIT");
        call(404,DISCOVER,reviewA,query);
        ok(((List<?>)api(200,"/assignments",login("arbiter"),null,null)).size()==1);
        vote("peer","REVIEWER","APPROVE");
        ok(status().equals("active"));
        approve(reviewB);
        ok(status().equals("completed"));
    }
    void validator() throws Exception {
        start(graph(),rule("EXECUTOR").with("mode","HYBRID"),rule("VALIDATOR"));
        vote("arbiter","EXECUTOR","SUBMIT");
        work("BLUE");
        call(404,DISCOVER,reviewB,query);
        vote("peer","VALIDATOR","VALID");
        approve(reviewB);
        approve(reviewA);
        ok(status().equals("completed"));
    }
    void coordination() throws Exception {
        start(graph(),rule("COORDINATOR"));
        Obj a=claim(builder);
        call(200,submitPath(a),builder,payload(a,base).with("status","NEED_DECISION"));
        call(404,DISCOVER,coordinator,query);
        vote("arbiter","COORDINATOR","ESCALATE");
        Obj c=claim(coordinator);
        ok(c.child("assignment").child("human_verdict").is("action","ESCALATE"));
        call(200,submitPath(c),coordinator,obj("assignment_id",aid(c),"idempotency_key","block","action","BLOCK_EXTERNAL",
            "parameters",obj("operator_action","Investigate","reason_code","MISSING_INPUT")));
        ok(status().equals("blocked"));
    }
    void reconsider(boolean fresh) throws Exception {
        byte[] other=SamplePdf.render("SECOND SYNTHETIC EXCERPT");
        Obj doc=config.child("humans").child("cases").child("document-demo").child("document");
        doc.put("materials",List.of(doc.rows("materials").getFirst(),
            obj("material_id","second","media_type","application/pdf","pages",1,"sha256",sha(other))));
        start(graph(),arbitration().with("budget",2));
        work("BLUE");
        reject(sha(pdf));
        vote("arbiter","ARBITER","SUPPORT_B");
        Obj attempt=claim(builder);
        ok(attempt.child("assignment").child("arbitration").is("action","SUPPORT_B"));
        String red=candidate(attempt.child("assignment").str("initial_head_commit"),"catalogue.txt","RED");
        call(200,submitPath(attempt),builder,stage(attempt,red).with("result","The label is RED"));
        reject(fresh?sha(other):sha(pdf));
        if (fresh) {
            vote("arbiter","ARBITER","ALTERNATIVE");
            work("REVISED");
            reject(sha(other));
        }
        ok(status().equals("blocked"));
        authority.run(tx->{
            var s=tx.state.child("sprints").child(sid);
            ok(s.rows("blockers").getFirst().is("reason","HUMAN_RECONSIDERATION_DENIED"));
            ok(Humans.state(tx).child("tasks").size()==(fresh?2:1));
            return null;
        });
    }
    void lifecycle() throws Exception {
        dispute();
        String token=login("arbiter"),admin=login("admin");
        Obj old=card(token);
        String url="/assignments/"+old.str("assignment_id");
        Obj binding=old.select("generation","input_sha256","result_key");
        api(200,url+"/ack",token,binding,null);
        Obj next=object(api(200,"/admin"+url+"/reassign",admin,
            obj("generation",1,"deadline",old.str("deadline"),"agent_id","peer"),null));
        ok(next.is("supersedes",old.str("assignment_id")) && next.num("generation")==2);
        api(410,url+"/case",token,null,null);
        String peer=login("peer");
        api(409,"/assignments/"+next.str("assignment_id")+"/ack",peer,binding,null);
        authority.run(tx->{
            var h=new Humans(tx);
            h.disable("admin","peer");
            ok(h.tasks.tasks.size()==3);
            var active=h.tasks.tasks.records().stream().filter(HumanTasks::open).findFirst().orElseThrow();
            ok(HumanTasks.owner(active).equals("arbiter"));
            active.child("card").put("deadline",iso(tx.now-1));
            h.tasks.tick();
            ok(h.tasks.tasks.records().stream().noneMatch(t->HumanTasks.open(t) || t.containsKey("decision")));
            return null;
        });
        api(401,"/me",peer,null,null);
        ok(status().equals("blocked"));
        Obj invite=obj("email","new@example.invalid","display_name","New","project_id",project,
            "roles",List.of("ARBITER"),"qualifications",List.of("demo"));
        api(403,"/admin/invitations",admin,invite.copy().with("project_id","9002"),null);
        api(200,"/admin/invitations",admin,invite,null);
        new HumanOutbox(authority,this).drain();
        Obj sent=messages.stream().filter(m->m.is("kind","INVITATION")).findFirst().orElseThrow();
        Obj form=credentials("new").with("invitation_code",sent.str("invitation_code"));
        Obj session=object(api(200,"/auth/activate",null,form,null));
        api(401,"/auth/activate",null,form,null);
        Obj refresh=session.select("refresh_token");
        api(200,"/auth/refresh",null,refresh,null);
        api(401,"/auth/refresh",null,refresh,null);
        api(401,"/me",session.str("access_token"),null,null);
    }
    void delivery() throws Exception {
        dispute();
        authority.run(tx->{
            var h=new Humans(tx);
            var task=h.tasks.tasks.records().getFirst();
            h.devices.put("arbiter/web",obj("owner","arbiter","platform","WEB","push_token","fake"));
            task.put("remind_at",tx.now-1);
            var batch=HumanOutbox.claim(tx);
            var reminder=batch.stream().filter(e->e.child("message").is("kind","REMINDER")).toList();
            ok(reminder.size()==2);
            for(Obj item:batch) {
                var message=item.child("message");
                ok(!message.containsKey("document") && !message.containsKey("instructions") && !message.containsKey("positions"));
                HumanOutbox.settle(tx,item,message.is("channel","PUSH"));
            }
            ok(HumanOutbox.claim(tx).isEmpty());
            for(Obj e:HumanOutbox.events(tx).records()) {
                ok(e.is("channel","EMAIL"));
                e.put("next",tx.now);
            }
            ok(HumanOutbox.claim(tx).stream().anyMatch(i->i.child("message").is("channel","EMAIL")));
            return null;
        });
        vote("arbiter","ARBITER","INSUFFICIENT_DATA");
        ok(status().equals("blocked"));
        ok(authority.run(tx->HumanOutbox.events(tx).isEmpty()));
    }
    void parallelSubmission() throws Exception {
        dispute();
        String token=login("arbiter");
        Obj c=card(token),bind=c.select("generation","input_sha256","result_key");
        String path="/assignments/"+c.str("assignment_id");
        api(200,path+"/ack",token,bind,null);
        Obj v=bind.with("action","STOP","confirmed",true,"rationale","End","payload",obj(),"evidence",List.of());
        String key=HumanTasks.uid();
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Object>> results=new ArrayList<>();
            for(int i=0;i<6;i++)results.add(pool.submit(()->api(200,path+"/decisions",token,v,key)));
            for(var item:results) ok(item.get().equals(results.getFirst().get()));
        }
        ok(((List<?>)api(200,path+"/history",token,null,null)).size()==3);
        ok(status().equals("blocked"));
    }
    void restored() throws Exception {
        dispute();
        String token=login("arbiter");
        var out=new java.io.ByteArrayOutputStream();
        authority.run(tx->{tx.backup(out);return null;});
        server.close();
        authority=new Authority(tmp.resolve("restored"),config,true);
        authority.run(tx->{tx.restore(new java.io.ByteArrayInputStream(out.toByteArray()));return null;});
        server=new Server(policy,authority,0,this);
        origin="http://127.0.0.1:"+server.port();
        human="http://127.0.0.1:"+server.humans.port()+"/human/v1";
        api(401,"/me",token,null,null);
        vote("arbiter","ARBITER","SUPPORT_A");
        resume();
    }
    void priorStage() throws Exception {
        Obj g=graph();
        g.list("nodes").add(node("initial","2865","build").with("workspace",obj("access","read")));
        g.child("execution").put("start_node","initial");
        g.rows("nodes").getFirst().put("activation_policy","any_parent");
        start(g,arbitration());
        Obj a=claim(extra);
        // Use the managed input tree, with no writes to the first node.
        bundle=http(root+"assignments/"+aid(a)+"/input-bundle",extra,null).body();
        Obj completed=call(200,submitPath(a),extra,stage(a,base));
        approve(reviewA);
        approve(reviewB);
        Obj first=work("BLUE");
        firstKey=first.str("result_key"); firstHead=first.str("result_commit");
        reject(sha(pdf));
        vote("arbiter","ARBITER","SUPPORT_A");
        resume();
        authority.run(tx->{
            var w=new Workflow(tx,tx.state.child("sprints").child(sid));
            ok(w.receipts().child(completed.str("result_key")).is("approved",true));
            ok(w.assignments().records().stream().filter(x->x.is("node_id","initial")).count()==1);
            return null;
        });
    }
    static void checks() throws Exception {
        try(var t=isolated()) { t.priorStage(); }
        try(var t=isolated()) { t.restored(); }
        try(var t=new HumanCourse(null)) { t.roundtrip(); }
        try(var t=isolated()) { t.roles(); }
        try(var t=isolated()) { t.validator(); }
        try(var t=isolated()) { t.coordination(); }
        try(var t=isolated()) { t.reconsider(false); }
        try(var t=isolated()) { t.reconsider(true); }
        try(var t=isolated()) { t.lifecycle(); }
        try(var t=isolated()) { t.delivery(); }
        try(var t=isolated()) { t.parallelSubmission(); }
        System.out.println("PASS human roles, binding, arbitration budget, new evidence, revocation, expiry, outbox and concurrent retries");
    }
    public static void main(String[] args) throws Exception {
        if(args.length==0) { checks(); System.out.println("PASS "+checks.get()); return; }
        try(var t=new HumanCourse(Path.of(args[0]))) {
            Runtime.getRuntime().addShutdownHook(new Thread(()->{ try {Git.cleanup(t.tmp);} catch(java.io.IOException ignored) {} }));
            t.dispute();
            System.out.println("HUMAN_READY http://127.0.0.1:8787/");
            while(!t.authority.run(tx->Humans.state(tx).child("tasks").records().getFirst().containsKey("decision"))) Thread.sleep(500);
            if(t.authority.run(tx->Humans.state(tx).child("tasks").records().getFirst().child("decision").is("action","SUPPORT_A"))) {
                t.resume();
                System.out.println("HUMAN_COMPLETED same sprint, fresh commit, two new reviews");
            }
            new CountDownLatch(1).await();
        }
    }
}
