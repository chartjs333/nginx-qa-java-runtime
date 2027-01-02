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
    final byte[] pdf=SamplePdf.render();
    final Obj source=obj("material_id","sample","page",1,"sha256",sha(pdf));
    final List<Obj> messages=new CopyOnWriteArrayList<>();
    String human,firstKey,firstHead;
    volatile boolean corrupt;
    String projectNumber() { return "9015"; }
    public String environment() { return "SYNTHETIC"; }
    public void authenticate(Obj input) {
        check(input.str("email").endsWith("@example.invalid") && input.is("proof","MOCK") && input.is("mfa_code","TEST"),401,"MFA_REQUIRED");
    }
    public byte[] material(String digest) { return corrupt?new byte[0]:pdf; }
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
        graph.child("execution").put("max_rework_cycles",0);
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
    static void checks() throws Exception {
        try(var t=new HumanCourse(null)) { t.roundtrip(); }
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
