package qa.runtime;

import java.nio.file.*;
import java.util.*;
import java.net.*;
import java.net.http.*;
import static qa.protocol.Json.*;
import static qa.runtime.AgentProtocol.random;

/** Integration driver, test classpath only. One real local V3 sprint per synthetic objection. */
public final class StudyCourse implements AutoCloseable {
    private final HumanCourse t;
    private final String reader=random();
    private String caseId;
    public StudyCourse(Path web) throws Exception {
        t=HumanCourse.isolated();
        if (web!=null) t.config.child("humans").with("web_root",web.toAbsolutePath().toString(),
            "port",Integer.getInteger("study.test.port",0));
        t.config.put("study_sha256",hash(reader));
    }
    public void close() throws java.io.IOException { t.close(); }
    public String ui() { return t.human.replace("/human/v1",""); }
    public int port() { return t.server.port(); }
    public String credential() { return reader; }
    public Obj begin(Obj template,byte[] pdf,Obj trigger) throws Exception {
        t.pdf=pdf;
        caseId=StudyForms.id(template);
        t.config.child("humans").put("cases",obj(caseId,template.copy().with("repository",Policy.canonical(t.address))));
        String node=trigger.str("node");
        Obj graph=t.graph();
        graph.child("execution").put("start_node",node);
        graph.rows("nodes").getFirst().put("id",node);
        graph.rows("nodes").get(1).child("transitions").put("RESUME",node);
        Obj rule=t.arbitration().with("case_id",caseId,"node_id",node,"qualification",trigger.opt("qualification","demo"),"threshold",trigger.num("threshold"),
            "budget",trigger.num("budget"));
        t.start(graph,rule);
        for (int i=0;i<rule.num("threshold");i++) {
            Obj worker=t.claim(t.builder);
            String head=t.candidate(worker.child("assignment").str("initial_head_commit"),"revision.txt",caseId+"-"+i);
            Obj r=t.call(200,t.submitPath(worker),t.builder,t.stage(worker,head).with("result","Study candidate "+caseId));
            t.firstKey=r.str("result_key"); t.firstHead=r.str("result_commit");
            Obj review=t.claim(t.reviewA);
            t.call(200,t.submitPath(review),t.reviewA,obj("assignment_id",t.aid(review),"status","REJECT",
                "feedback","Study discrepancy","objection",obj("kind","CONTENT","id",caseId,"evidence_sha256",sha(pdf))));
        }
        t.call(404,AgentProtocol.DISCOVER,t.builder,t.query);
        return obj("project_id",t.project,"sprint_id",t.sid,"case_id",caseId,"result_key",t.firstKey);
    }
    public void restart() throws Exception { t.boot(false); }
    public void finish(String revisionHash,String receiptId) throws Exception {
        var card=t.claim(t.builder);
        var assignment=card.child("assignment");
        HumanCourse.ok(assignment.child("arbitration").is("receipt_id",receiptId));
        HumanCourse.ok(object(parse(assignment.str("feedback").getBytes())).equals(obj("receipt_id",receiptId)));
        String head=t.candidate(assignment.str("initial_head_commit"),"revision.txt",revisionHash);
        var next=t.call(200,t.submitPath(card),t.builder,t.stage(card,head).with("result","Revision "+revisionHash));
        HumanCourse.ok(!head.equals(t.firstHead) && !next.is("result_key",t.firstKey));
        t.approve(t.reviewA);
        HumanCourse.ok(t.status().equals("active"));
        t.approve(t.reviewB);
        HumanCourse.ok(t.status().equals("completed"));
        t.authority.run(tx->{
            var w=new Workflow(tx,tx.state.child("sprints").child(t.sid));
            HumanCourse.ok(w.peers(t.firstKey).stream().anyMatch(a->a.is("decision","REJECT")));
            HumanCourse.ok(w.peers(next.str("result_key")).stream().filter(a->a.is("decision","APPROVE")).count()==2);
            return null;
        });
    }
    private Obj result(int status,String token) throws Exception {
        String url=t.origin+t.root+"sprints/"+t.sid+"/study/"+t.firstKey;
        var response=t.client.send(HttpRequest.newBuilder(URI.create(url)).header("Authorization","Bearer "+token).build(),
            HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode()!=status) throw new AssertionError("study read "+response.statusCode()+" "+new String(response.body()));
        return object(parse(response.body()));
    }
    static void checks() throws Exception {
        try(var c=new StudyCourse(null)) {
            var t=c.t;
            Obj field=obj("id","x_count","label","Count","component","integer");
            Obj f=obj("schema_version","2.0","version","1.0.0","contract_id","demo","scope","STUDY","role","ARBITER",
                "requested_actions",List.of("SUPPORT_A","SUPPORT_B","STOP"),"ui",obj("version","1.0","fields",List.of(field)));
            Obj template=obj("run_sha256",hash("run"),"document",t.config.child("humans").child("cases")
                .child("document-demo").child("document"),"contract",f);
            for (String invalid:List.of("APPROVE","DEFER")) {
                Obj bad=template.copy();
                bad.child("contract").list("requested_actions").add(invalid);
                HumanCourse.fails(400,()->StudyForms.validate(StudyForms.id(bad),bad));
            }
            Obj unsupported=template.copy();
            unsupported.child("contract").child("ui").rows("fields").getFirst().put("component","script");
            HumanCourse.fails(400,()->StudyForms.validate(StudyForms.id(unsupported),unsupported));
            c.begin(template,t.pdf,obj("node","curate","threshold",2,"budget",1));
            c.result(403,t.operator);
            HumanCourse.ok(c.result(200,c.reader).is("status","WAITING_HUMAN"));
            String token=t.login("arbiter");
            Obj card=t.card(token);
            String path="/assignments/"+card.str("assignment_id");
            Obj binding=card.select("generation","result_key","input_sha256");
            t.api(409,path+"/ack",token,binding,null);
            t.fields=true;
            t.api(409,path+"/case",token,null,null);
            t.api(200,path+"/ack",token,binding,null);
            c.restart();
            var view=object(t.api(200,path+"/case",token,null,null));
            HumanCourse.ok(view.child("contract").equals(f));
            var body=binding.with("action","SUPPORT_B","confirmed",true,"rationale","Synthetic","payload",obj("x_count","4"),
                "evidence",List.of(t.source));
            String key=HumanTasks.uid();
            for (var bad:List.of(obj(),obj("x_count","1.5"),obj("x_count","1","extra","bad")))
                t.api(422,path+"/decisions",token,body.copy().with("payload",bad),key);
            t.api(422,path+"/decisions",token,body.copy().with("action","ALTERNATIVE"),key);
            var receipt=object(t.api(200,path+"/decisions",token,body,key));
            c.restart();
            HumanCourse.ok(receipt.equals(t.api(200,path+"/decisions",token,body,key)));
            var done=c.result(200,c.reader);
            HumanCourse.ok(done.is("status","REWORK") && done.child("receipt").equals(receipt));
            c.finish(hash("revised"),receipt.str("receipt_id"));
        }
        System.out.println("PASS negotiated study contract, two objections, durable resume, private feedback, fresh reviews");
    }
    public static void main(String[] args) throws Exception { checks(); }
}
