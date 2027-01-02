package qa.runtime;

import java.util.*;
import static qa.protocol.Json.*;
import static qa.runtime.Intake.valid;

/** Conditional gates live in the same transaction and occurrence as the V3 assignment.
 * An arbitration decision authorizes one new attempt, never a transition token. */
final class HumanFlow {
    static final String ID="[A-Za-z0-9_-]{1,80}";
    static final Map<String,List<String>> ACTIONS=Map.of(
        "ARBITER",List.of("SUPPORT_A","SUPPORT_B","ALTERNATIVE","INSUFFICIENT_DATA","REQUEST_REVIEW","STOP"),
        "REVIEWER",List.of("APPROVE","REWORK","REQUEST_REVIEW","STOP"),
        "EXECUTOR",List.of("SUBMIT","REQUEST_REVIEW","STOP"),
        "COORDINATOR",List.of("ESCALATE","REQUEST_REVIEW","STOP"),
        "VALIDATOR",List.of("VALID","INVALID","STOP"));

    static void validate(Obj graph,Obj config,String remote) {
        if (!graph.containsKey("human_policy")) return;
        check(config.containsKey("humans"),400,"HUMAN_SERVICE_DISABLED");
        Obj policy=graph.child("human_policy").only("version","rules");
        valid(policy.num("version")==1 && !policy.rows("rules").isEmpty());
        Set<String> seen=new HashSet<>();
        for (Obj r:policy.rows("rules")) {
            r.only("role","node_id","mode","agent_id","qualification","case_id","deadline_seconds","reminder_seconds",
                "max_reassignments","blind","threshold","budget","reviewer_index","channels");
            String node=r.str("node_id"),role=r.str("role"),mode=r.str("mode");
            valid(node.matches(ID) && ACTIONS.containsKey(role) && seen.add(node+"/"+role)
                && Set.of("HUMAN","HYBRID","AUTOMATED").contains(mode));
            Obj n=graph.rows("nodes").stream().filter(x->x.is("id",node) && !x.is("type","terminal"))
                .findFirst().orElseThrow(()->new Fault(400,"UNKNOWN_HUMAN_NODE"));
            valid(role.equals("COORDINATOR")==graph.child("coordinator").is("node_id",node));
            if (mode.equals("AUTOMATED")) continue;
            valid(r.str("case_id").matches(ID) && r.str("qualification").matches(ID)
                && (!r.containsKey("agent_id") || r.str("agent_id").matches(ID)));
            Obj cases=config.child("humans").child("cases");
            check(cases.containsKey(r.str("case_id")) && cases.child(r.str("case_id")).is("repository",remote),
                403,"HUMAN_CASE_NOT_AUTHORIZED");
            if (cases.child(r.str("case_id")).containsKey("contract"))
                valid(role.equals("ARBITER") && r.is("blind",true));
            valid(r.num("deadline_seconds")>=1 && r.num("deadline_seconds")<=31536000
                && r.num("reminder_seconds")>=0 && r.num("reminder_seconds")<r.num("deadline_seconds")
                && r.num("max_reassignments")>=0 && r.num("max_reassignments")<=10
                && r.get("blind") instanceof Boolean && Set.of("EMAIL","PUSH").containsAll(r.list("channels"))
                && !r.list("channels").isEmpty() && new HashSet<>(r.list("channels")).size()==r.list("channels").size());
            if (role.equals("REVIEWER")) valid(r.num("reviewer_index")==1 || r.num("reviewer_index")==2);
            if (role.equals("ARBITER") && !r.is("blind",true)) {
                valid(n.child("agent").str("id").matches(ID)
                    && graph.child("execution").rows("reviewers").stream().allMatch(v->v.str("id").matches(ID)));
            }
            if (role.equals("ARBITER")) valid(mode.equals("HUMAN") && r.num("threshold")>=1
                && r.num("threshold")<=graph.child("execution").num("max_rework_cycles")+1
                && r.num("budget")>=1 && r.num("budget")<=10);
            if (role.equals("EXECUTOR") && mode.equals("HUMAN"))
                valid(n.child("workspace").is("access","read") && !n.child("workspace").containsKey("process")
                    && n.child("transitions").containsKey("DONE"));
        }
    }

    static void objection(Obj o) {
        o.only("kind","id","evidence_sha256");
        valid(o.is("kind","CONTENT") && o.str("id").matches(ID) && o.str("evidence_sha256").matches("[a-f0-9]{64}"));
    }

    private static Obj rule(Workflow w,String node,String role) {
        if (!w.graph().containsKey("human_policy")) return null;
        return w.graph().child("human_policy").rows("rules").stream()
            .filter(r->r.is("node_id",node) && r.is("role",role) && !r.is("mode","AUTOMATED"))
            .findFirst().orElse(null);
    }
    static boolean gate(Workflow w,Obj managed,String role) {
        if (!w.graph().containsKey("human_policy")) return false;
        Obj source=role.equals("REVIEWER") ? w.assignments().child(managed.str("source_assignment_id")) : managed;
        Obj r=rule(w,source.str("node_id"),role);
        if (r==null || role.equals("REVIEWER") && managed.num("reviewer_index")!=r.num("reviewer_index")) return false;
        issue(w,managed,source,r,null);
        return true;
    }
    static boolean dispute(Workflow w,Obj source,Obj reviewer,Obj body) {
        if (!body.containsKey("objection")) return false;
        Obj r=rule(w,source.str("node_id"),"ARBITER");
        if (r==null) return false;
        Obj objection=body.child("objection");
        reviewer.put("objection",objection);
        String occurrence=source.str("occurrence_id");
        w.s().putIfAbsent("disputes",obj());
        Obj all=w.s().child("disputes");
        all.putIfAbsent(occurrence,obj("used",0,"counts",obj(),"evidence",obj()));
        Obj row=all.child(occurrence),counts=row.child("counts");
        String id=objection.str("id");
        long count=counts.containsKey(id)?counts.num(id)+1:1;
        counts.put(id,count);
        if (count<r.num("threshold")) return false;
        String evidence=objection.str("evidence_sha256");
        String key=hash(id+"/"+evidence);
        Obj template=w.tx().humanConfig().child("cases").child(r.str("case_id")).child("document");
        check(template.rows("materials").stream().anyMatch(m->m.is("sha256",evidence)),422,"EVIDENCE_MISMATCH");
        if (w.receipts().child(source.str("result_key")).str("summary").length()>2000 || body.str("feedback").length()>2000) {
            w.block("HUMAN_POSITION_TOO_LONG",source.str("node_id"),List.of());
            return true;
        }
        if (row.num("used")>=r.num("budget") || row.child("evidence").containsKey(key)) {
            w.block("HUMAN_RECONSIDERATION_DENIED",source.str("node_id"),List.of());
            return true;
        }
        row.put("used",row.num("used")+1);
        row.child("evidence").put(key,source.str("result_key"));
        issue(w,source,source,r,reviewer);
        w.event("NEED_DECISION",source.str("result_key"));
        return true;
    }

    private static void issue(Workflow w,Obj a,Obj source,Obj rule,Obj reviewer) {
        check(!a.containsKey("scope") || a.containsKey("scope_ack"),409,"HUMAN_SCOPE_UNSUPPORTED");
        Obj occurrence=a.is("kind","coordinator")?w.assignments().child(a.str("failed_assignment_id")):source;
        Obj link=obj("sprint_id",w.sid(),"managed_id",a.str("assignment_id"),"node_id",source.str("node_id"),
            "revision",w.s().num("graph_revision"),"source",source.str("assignment_id"),
            "occurrence",occurrence.opt("occurrence_id",occurrence.str("assignment_id")),
            "result_key",a.opt("result_key",a.str("assignment_id")),"scope_revision",Scopes.revision(a));
        if (reviewer!=null) link.with("objection",reviewer.child("objection"),"review_id",reviewer.str("assignment_id"));
        a.put("status","waiting_human");
        new HumanTasks(w.tx()).issue(w,link,rule,1,null,null);
    }

    static void retire(Authority.Tx tx,Obj a) {
        if (a.containsKey("human_task")) new HumanTasks(tx).retire(a.str("human_task"));
    }

    static Workflow current(Authority.Tx tx,Obj task) {
        Obj link=task.child("link"),s=tx.state.child("sprints").child(link.str("sprint_id"));
        Workflow w=new Workflow(tx,s);
        Obj a=w.assignments().child(link.str("managed_id"));
        check(s.is("status","active") && a.is("status","waiting_human")
            && a.is("human_task",task.child("card").str("assignment_id"))
            && s.num("graph_revision")==link.num("revision") && Scopes.revision(a)==link.num("scope_revision")
            && link.is("result_key",a.opt("result_key",a.str("assignment_id"))),409,"STALE_BINDING");
        return w;
    }
    static void stop(Workflow w,Obj a,String reason,String node) {
        a.put("status","stopped");
        if (a.is("kind","review")) {
            w.assignments().child(a.str("source_assignment_id")).put("status","stopped");
            for (Obj peer:w.peers(a.str("result_key"))) if (peer.is("status","active")) peer.put("status","cancelled");
        }
        w.block(reason,node,List.of());
    }

    static void resolve(Workflow w,Obj task,Obj decision,Obj receipt) throws Exception {
        Obj link=task.child("link"),a=w.assignments().child(link.str("managed_id"));
        String action=decision.str("action"),node=link.str("node_id"),role=task.child("card").str("role");
        String id=receipt.str("receipt_id");
        Obj verdict=receipt.select("receipt_id","action","decision_sha256","result_key","input_sha256","recorded_at");
        if (link.containsKey("objection")) verdict.put("objection",link.child("objection"));
        a.put("human_verdict",verdict);
        w.event("HUMAN_VERDICT_RECORDED",id);
        if (Set.of("STOP","INSUFFICIENT_DATA","REQUEST_REVIEW","INVALID").contains(action)) {
            stop(w,a,"HUMAN_"+action,node);
            w.finish();
            return;
        }
        Obj advice=task.child("details").containsKey("contract") ? obj("receipt_id",id) : decision.select("action","payload","rationale","evidence").with("receipt_id",id);
        qa.git.Git.screen(encode(advice));
        String feedback=encode(advice);
        if (role.equals("ARBITER")) {
            String key=a.str("result_key");
            Obj r=w.receipts().child(key),review=w.assignments().child(link.str("review_id"));
            check(review.is("decision","REJECT") && review.is("result_key",key)
                && review.is("objection",link.child("objection")) && r.is("assignment_id",a.str("assignment_id")),
                409,"STALE_OBJECTION");
            w.tx().read(r.str("artifact"));
            a.put("status","rejected");
            w.create(node,List.of(),r.str("result_commit"),r.str("artifact"),a,feedback);
            w.event("HUMAN_REWORK_AUTHORIZED",key);
            w.finish();
        } else if (role.equals("VALIDATOR")) {
            Obj result=w.receipts().child(a.str("result_key"));
            w.tx().read(result.str("artifact"));
            a.put("status","reviews_pending");
            w.reviewers(result);
            w.finish();
        } else if (role.equals("COORDINATOR") || task.child("rule").is("mode","HYBRID") && !action.equals("REWORK")) {
            a.with("status","active","feedback",feedback);
        } else if (role.equals("REVIEWER")) {
            a.put("status","active");
            w.submit(a,obj("assignment_id",a.str("assignment_id"),"status",action.equals("APPROVE")?"APPROVE":"REJECT",
                "feedback",feedback));
        } else {
            // Read-only human executor. No caller-supplied commit and no synthetic write capability.
            String head=a.str("initial_head_commit");
            a.with("status","active","staged",obj("head",head,"artifact",a.str("artifact")));
            w.submit(a,obj("assignment_id",a.str("assignment_id"),"status","DONE","git_branch",null,
                "result",feedback,"from_commit",head,"git_commit",head));
        }
    }
}
