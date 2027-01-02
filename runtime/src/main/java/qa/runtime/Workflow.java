package qa.runtime;
import qa.git.Git;

import java.util.*;
import static qa.protocol.Json.*;
import java.time.Instant;
import static qa.runtime.Intake.valid;

/** All transitions, rework, token consumption and their receipts share the caller's transaction. */
record Workflow(Authority.Tx tx, Obj s) {
    String sid() { return s.str("sprint_id"); }
    Obj graph() { return s.child("graph"); }
    Obj execution() { return graph().child("execution"); }
    Obj assignments() { return s.child("assignments"); }
    Obj receipts() { return s.child("receipts"); }
    Obj node(String id) {
        return graph().rows("nodes").stream().filter(n->n.is("id",id)).findFirst().orElseThrow();
    }
    static String stable(String prefix,String... values) {
        return prefix+"-"+hash(String.join("\0",values)).substring(0,24);
    }
    void event(String kind,String id) {
        s.list("events").add(obj("kind",kind,"id",id,"at",Instant.ofEpochMilli(tx.now).toString()));
    }
    void start() {
        for (String id:Intake.starts(execution())) {
            Obj entry=(Obj)s.child("entries").get(id);
            create(id,List.of(),entry==null?s.child("identity").str("commit"):entry.str("head"),
                    entry==null?s.str("artifact"):entry.str("artifact"),null,null);
        }
        event("SPRINT_ACTIVATED",sid());
        if (graph().containsKey("human_policy")) finish();
    }
    void create(String id,List<Obj> inputs,String head,String artifact,Obj previous,String feedback) {
        Obj node=node(id), w=node.child("workspace"), actor=node.child("agent");
        String branch=w.is("access","write") ? (w.containsKey("git")?w:graph()).child("git").str("assigned_branch") : null;
        List<String> tokens=inputs.stream().map(t->t.str("token_id")).toList();
        long generation=1+assignments().records().stream().filter(a->a.is("node_id",id) && a.is("kind","assignment")
                && a.num("rework_cycle")==0).count();
        long cycle=previous==null?0:previous.num("rework_cycle")+1;
        long revision=previous==null?s.num("graph_revision"):previous.num("graph_revision");
        String occurrence=previous!=null?previous.str("occurrence_id"):"occ-"+digest(obj("generation",generation,
                "graph_revision",revision,"node_id",id,"sprint_id",sid(),"trigger_token_ids",tokens));
        List<String> keys=previous!=null?List.of(previous.str("result_key")):inputs.stream().map(t->t.str("result_key")).toList();
        String aid=keys.isEmpty()?stable("assignment",sid(),id,"1"):stable("assignment",sid(),occurrence,id,Long.toString(revision),
                previous==null?"accepted_result":"rework_result",Long.toString(cycle),String.join(",",keys));
        check(!assignments().containsKey(aid),409,"ASSIGNMENT_CONFLICT");
        if (branch!=null) for (Obj live:assignments().records()) {
            if (live.is("status","active") || live.is("status","reviews_pending") || live.is("status","waiting_human"))
                check(!branch.equalsIgnoreCase((String)live.get("branch")),409,"BRANCH_LEASE_CONFLICT");
        }
        String wid="workspace-"+hash(String.join("\0",s.str("project_id"),sid(),id,aid));
        Obj a=obj("assignment_id",aid,"kind","assignment","node_id",id,"occurrence_id",occurrence,
                "status","active","workspace_id",wid,"source_commit",head,"initial_head_commit",head,
                "branch",branch,"artifact",artifact,"phone",actor.str("phone"),"agent_id",actor.str("id"),
                "graph_revision",revision,"rework_cycle",cycle,"source_result_keys",keys,"migration_state","awaiting_job");
        if (w.containsKey("process")) a.put("requires_native",true);
        if (feedback!=null) a.put("feedback",feedback);
        if (previous!=null && previous.containsKey("human_verdict") && previous.containsKey("result_key")
                && previous.child("human_verdict").containsKey("objection"))
            a.put("arbitration",previous.child("human_verdict"));
        assignments().put(aid,a);
        LegacyScopes.bind(this,a);
        for (Obj t:inputs) t.with("status","consumed","consumed_by_occurrence_id",occurrence);
        event("ASSIGNMENT_CREATED",aid);
        HumanFlow.gate(this,a,"EXECUTOR");
    }
    Obj stage(Obj a,byte[] bundle) throws Exception {
        check(a.is("kind","assignment") && a.is("status","active") && s.is("status","active"),409,"STALE_ASSIGNMENT");
        if (a.containsKey("staged")) {
            check(a.is("input_sha",sha(bundle)),409,"STAGE_CONFLICT");
            return a.child("staged");
        }
        try (Git git=new Git()) {
            String head=git.load(bundle,a.str("initial_head_commit"),a.get("branch")==null);
            Obj stage=obj("head",head,"artifact",tx.install(git.export()));
            a.with("staged",stage,"input_sha",sha(bundle));
            event("BUNDLE_STAGED",a.str("assignment_id"));
            return stage;
        }
    }
    Obj submit(Obj a,Obj body) throws Exception {
        return submit(a,body,null);
    }
    Obj submit(Obj a,Obj body,Intake intake) throws Exception {
        String fingerprint=digest(body);
        if (a.containsKey("response")) {
            check(a.is("fingerprint",fingerprint),409,a.is("kind","review")?"REVIEW_CONFLICT":"RESULT_CONFLICT");
            Obj reply=a.child("response").copy().with("deduplicated",true);
            if (!a.is("kind","coordinator")) reply.put("status","ALREADY_ACCEPTED");
            return reply;
        }
        check(s.is("status","active") && a.is("status","active"),409,"STALE_ASSIGNMENT");
        Obj response=switch (a.str("kind")) {
            case "assignment" -> result(a,body);
            case "review" -> review(a,body);
            case "coordinator" -> recover(a,body,intake);
            default -> throw new Fault(409,"UNSUPPORTED_ASSIGNMENT");
        };
        a.with("fingerprint",fingerprint,"response",response.copy());
        finish();
        return response;
    }
    private Obj result(Obj a,Obj b) throws Exception {
        b.only("assignment_id","status","result","from_commit","git_commit","git_branch","scope_context");
        String outcome=b.str("status"), head=b.str("git_commit"), aid=a.str("assignment_id");
        b.str("result");
        check(a.is("initial_head_commit",b.str("from_commit")),409,"RESULT_CONFLICT");
        check(b.containsKey("git_branch") && a.is("branch",b.get("git_branch")),409,"RESULT_HEAD_MISMATCH");
        if (Set.of("STOP","NEED_DECISION").contains(outcome)) {
            check(!a.containsKey("attempt") || Set.of("failed","stopped").contains(a.child("attempt").str("phase")),409,"NATIVE_ATTEMPT_UNSETTLED");
            check(a.is("initial_head_commit",head),409,"RESULT_CONFLICT");
            coordinator(a,outcome);
            return obj("assignment_id",aid,"status","RECOVERY_PENDING","deduplicated",false);
        }
        if (a.containsKey("arbitration") && a.get("branch")!=null)
            check(!head.equals(a.str("initial_head_commit")),409,"NEW_REVISION_REQUIRED");
        check(node(a.str("node_id")).child("transitions").containsKey(outcome),409,"RESULT_CONFLICT");
        check(a.containsKey("staged") && a.child("staged").is("head",head),409,"RESULT_COMMIT_NOT_FOUND");
        String key="result-"+digest(List.of(aid,outcome,head)), artifact=a.child("staged").str("artifact");
        tx.read(artifact);
        Obj receipt=obj("assignment_id",aid,"result_key",key,"result_commit",head,"from_commit",b.str("from_commit"),
                "artifact",artifact,"outcome",outcome,"request_fingerprint",digest(b),"accepted_at",tx.now);
        if (graph().containsKey("human_policy")) receipt.put("summary",b.str("result"));
        receipts().put(key,receipt);
        a.with("status","reviews_pending","result_key",key);
        if (!HumanFlow.gate(this,a,"VALIDATOR")) reviewers(receipt);
        event("RESULT_ACCEPTED",key);
        return receipt.select("assignment_id","result_key","outcome","result_commit").with("status","REVIEWS_PENDING","deduplicated",false);
    }
    void reviewers(Obj receipt) {
        int index=0;
        for (Obj r:execution().rows("reviewers")) {
            String id=stable("review",receipt.str("result_key"),Integer.toString(++index));
            Obj task=receipt.select("result_key","result_commit","artifact").with("kind","review","assignment_id",id,
                    "source_assignment_id",receipt.str("assignment_id"),"reviewer_id",r.str("id"),"reviewer_index",index,"issued_reviewer",r.copy(),
                    "phone",r.str("phone"),"reviewer_phone",r.str("phone"),"status","active","decision",null);
            assignments().put(id,task);
            LegacyScopes.bind(this,task);
            if (assignments().child(receipt.str("assignment_id")).is("kind","assignment"))
                HumanFlow.gate(this,task,"REVIEWER");
            if (assignments().child(receipt.str("assignment_id")).is("status","stopped")) break;
        }
    }
    List<Obj> peers(String key) {
        return assignments().records().stream().filter(t->t.is("kind","review") && t.is("result_key",key)).toList();
    }
    Obj review(Obj a,Obj b) throws Exception {
        if (graph().containsKey("human_policy"))
            b.only("assignment_id","status","feedback","scope_context","objection");
        else b.only("assignment_id","status","feedback","scope_context");
        String key=a.str("result_key"), decision=b.str("status");
        boolean reject=decision.equals("REJECT");
        valid(reject || decision.equals("APPROVE"));
        valid(!b.containsKey("feedback") || b.get("feedback") instanceof String);
        if (reject) b.str("feedback");
        if (b.containsKey("objection")) {
            valid(reject);
            HumanFlow.objection(b.child("objection"));
        }
        Obj receipt=receipts().child(key);
        Obj source=assignments().child(a.str("source_assignment_id"));
        check(source.is("status","reviews_pending") && source.is("result_key",key)
                && receipt.is("result_commit",a.str("result_commit")),409,"REVIEW_CONFLICT");
        tx.read(receipt.str("artifact"));
        a.with("status","completed","decision",decision,"feedback",b.getOrDefault("feedback",""));
        event("REVIEW_"+decision,a.str("assignment_id"));
        List<Obj> peers=peers(key);
        if (reject) {
            for (Obj p:peers) if (p.is("status","active") || p.is("status","waiting_human")) {
                HumanFlow.retire(tx,p);
                p.put("status","cancelled");
            }
            source.put("status","rejected");
            if (source.is("kind","integration")) {
                block("INTEGRATION_REJECTED",source.str("node_id"),source.list("tokens"));
            } else if (HumanFlow.dispute(this,source,a,b)) {
                // A durable human task or an explicit blocker owns this occurrence.
            } else if (source.num("rework_cycle")>=execution().num("max_rework_cycles")) {
                block("REWORK_LIMIT_EXCEEDED",source.str("node_id"),List.of());
            } else if (s.is("coordinated_rework",true)) {
                coordinator(source,"REVIEW_REJECTED");
            } else {
                create(source.str("node_id"),List.of(),receipt.str("result_commit"),receipt.str("artifact"),source,b.str("feedback"));
            }
        } else if (peers.size()==2 && peers.stream().allMatch(p->p.is("decision","APPROVE"))) {
            source.put("status","completed");
            receipt.put("approved",true);
            if (source.is("kind","integration")) {
                List<Obj> inputs=source.list("tokens").stream().map(t->s.child("tokens").child((String)t)).toList();
                create(source.str("node_id"),inputs,receipt.str("result_commit"),receipt.str("artifact"),null,null);
            } else transition(source,receipt);
        }
        return a.select("assignment_id","source_assignment_id","result_key","decision").with("deduplicated",false,
                "status",source.is("status","waiting_human")?"NEED_DECISION":source.is("status","suspended")?"RECOVERY_PENDING":reject?"REWORK_ENQUEUED":"REVIEW_ACCEPTED");
    }
    private void transition(Obj a,Obj r) throws Exception {
        String id=a.str("node_id"), target=node(id).child("transitions").str(r.str("outcome"));
        String tid="token-"+digest(List.of(sid(),a.str("occurrence_id"),r.str("result_key"),target));
        boolean terminal=node(target).is("type","terminal");
        Obj token=obj("token_id",tid,"source_node_id",id,"source_occurrence_id",a.str("occurrence_id"),
                "result_key",r.str("result_key"),"target_node_id",target,"status",terminal?"terminal":"available");
        s.child("tokens").put(tid,token);
        event("TRANSITION_APPROVED",tid);
        if (!terminal) join(target);
    }
    void block(String reason,String target,List<?> ids) {
        s.list("blockers").add(obj("reason",reason,"target",target,"tokens",ids));
        event(reason,target);
    }
    private void join(String target) throws Exception {
        Obj n=node(target);
        List<Obj> available=s.child("tokens").records().stream().filter(t->t.is("target_node_id",target) && t.is("status","available"))
                .sorted(Comparator.comparing(t->t.str("token_id"))).toList();
        List<Obj> selected=new ArrayList<>();
        if (n.is("activation_policy","any_parent")) selected.add(available.getFirst());
        else {
            List<String> parents=graph().rows("nodes").stream().filter(x->x.containsKey("transitions")
                    && x.child("transitions").containsValue(target)).map(x->x.str("id")).sorted().toList();
            if (n.containsKey("join_parent_order")) {
                List<Object> order=n.list("join_parent_order");
                valid(order.size()==parents.size() && order.containsAll(parents));
                parents=order.stream().map(String.class::cast).toList();
            }
            for (String parent:parents) {
                var token=available.stream().filter(t->t.is("source_node_id",parent)).findFirst();
                if (token.isEmpty()) return;
                selected.add(token.get());
            }
        }
        List<Obj> results=selected.stream().map(t->receipts().child(t.str("result_key"))).toList();
        List<String> heads=results.stream().map(r->r.str("result_commit")).toList();
        List<String> ids=selected.stream().map(t->t.str("token_id")).toList();
        if (heads.stream().distinct().count()==1) {
            create(target,selected,heads.getFirst(),results.getFirst().str("artifact"),null,null);
        } else if (!n.child("workspace").is("join_strategy","merge_no_ff")) {
            block("JOIN_COMMIT_DIVERGENCE",target,ids);
        } else try (Git git=new Git()) {
            for (Obj r:results) git.load(tx.read(r.str("artifact")),r.str("result_commit"),true);
            String head;
            try { head=git.merge(heads); }
            catch (Fault f) {
                if (!f.getMessage().equals("GIT_REJECTED")) throw f;
                block("INTEGRATION_CONFLICT",target,ids);
                return;
            }
            integration(target,ids,head,tx.install(git.export()));
        }
    }
    void resolve(String target,byte[] bundle) throws Exception {
        Obj blocker=s.rows("blockers").stream().filter(b->b.is("target",target)
                && (b.is("reason","INTEGRATION_CONFLICT") || b.is("reason","INTEGRATION_REJECTED")))
                .findFirst().orElseThrow(()->new Fault(409,"NO_ELIGIBLE_CONFLICT"));
        List<String> ids=blocker.list("tokens").stream().map(String.class::cast).toList();
        try (Git git=new Git()) {
            String head=git.load(bundle,null,false);
            for (String id:ids) {
                Obj token=s.child("tokens").child(id);
                git.ancestor(receipts().child(token.str("result_key")).str("result_commit"),head);
            }
            s.list("blockers").remove(blocker);
            integration(target,ids,head,tx.install(git.export()));
        }
    }
    private void integration(String target,List<String> ids,String head,String artifact) {
        String id="integration-"+digest(List.of(sid(),target,ids,head));
        check(!assignments().containsKey(id),409,"DUPLICATE_INTEGRATION");
        for (String t:ids) s.child("tokens").child(t).put("status","held");
        Obj gate=obj("kind","integration","assignment_id",id,"node_id",target,"tokens",ids,
                "status","verification_pending","result_commit",head,"artifact",artifact);
        assignments().put(id,gate);
        event("INTEGRATION_VERIFICATION_REQUIRED",id);
    }
    void verifyIntegration(Obj gate,Obj proof) throws Exception {
        check(!gate.containsKey("failed_policy") && gate.is("kind","integration") && gate.is("status","verification_pending")
                && gate.is("result_commit",proof.str("commit")) && gate.is("artifact",proof.str("artifact"))
                && proof.str("evidence_sha256").matches("[0-9a-f]{64}"),409,"VERIFICATION_CONFLICT");
        tx.read(gate.str("artifact"));
        String id=gate.str("assignment_id"), key="result-"+digest(List.of(id,"DONE",gate.str("result_commit")));
        gate.with("status","reviews_pending","result_key",key,"verification",proof);
        Obj r=gate.select("assignment_id","result_commit","artifact","result_key").with("outcome","DONE");
        receipts().put(key,r);
        reviewers(r);
        event("INTEGRATION_VERIFIED",id);
    }
    Obj handoff(Obj a,Obj request) {
        request.only("result_key");
        String key=request.str("result_key");
        check(s.is("status","active") && a.is("kind","assignment") && a.is("status","active")
                && !a.containsKey("attempt") && !a.containsKey("staged") && a.containsKey("delivery")
                && a.list("source_result_keys").equals(List.of(key)) && receipts().containsKey(key)
                && receipts().child(key).is("result_commit",a.str("initial_head_commit")),409,"HANDOFF_CONFLICT");
        Obj delivery=a.child("delivery");
        check(delivery.is("status","nacked") || (delivery.is("status","leased") && delivery.num("expires")<=tx.now),
                409,"HANDOFF_STILL_OWNED");
        a.remove("cap");
        return coordinator(a,"HANDOFF_DELIVERY_FAILED").select("assignment_id","reason_code");
    }
    private Obj coordinator(Obj a,String reason) {
        String node=graph().child("coordinator").str("node_id");
        Obj actor=node(node).child("agent");
        String id=stable("context",sid(),a.str("assignment_id"),reason,Integer.toString(s.list("events").size()));
        a.put("status","suspended");
        assignments().put(id,obj("kind","coordinator","assignment_id",id,"phone",actor.str("phone"),"node_id",node,
                "status","active","coordinator_id",actor.str("id"),"reason_code",reason,
                "failed_assignment_id",a.str("assignment_id"),"source_commit",a.str("source_commit"),"failed_node",a.str("node_id")));
        Obj context=assignments().child(id);
        LegacyScopes.bind(this,context);
        if (reason.equals("REVIEW_REJECTED")) context.put("rejected_result_key",a.str("result_key"));
        if (reason.equals("HANDOFF_DELIVERY_FAILED")) context.put("result_key",a.list("source_result_keys").getFirst());
        event("COORDINATOR_REQUIRED",id);
        HumanFlow.gate(this,context,"COORDINATOR");
        return context;
    }
    private Obj recover(Obj a,Obj b,Intake intake) throws Exception {
        b.only("assignment_id","idempotency_key","action","parameters","scope_context");
        String action=b.str("action"), key=b.str("idempotency_key");
        valid(key.length()<=200);
        Obj p=b.child("parameters"), old=assignments().child(a.str("failed_assignment_id"));
        check(old.is("status","suspended"),409,"RECOVERY_CONFLICT");
        old.put("status","stopped");
        a.put("status","completed");
        if (action.equals("BLOCK_EXTERNAL")) {
            p.only("reason_code","operator_action");
            p.str("operator_action");
            block(p.str("reason_code"),old.str("node_id"),List.of());
        } else if (action.equals("RETRY_HANDOFF")) {
            p.only("result_key");
            check(a.is("reason_code","HANDOFF_DELIVERY_FAILED") && a.is("result_key",p.str("result_key"))
                    && old.list("source_result_keys").equals(List.of(p.str("result_key"))),409,"HANDOFF_CONFLICT");
            old.remove("delivery");
            old.remove("scope_ack");
            old.put("status","active");
            event("HANDOFF_REQUEUED",old.str("assignment_id"));
        } else if (action.equals("ROUTE_REWORK")) {
            p.only("rejected_result_key","feedback");
            String rejected=p.str("rejected_result_key");
            check(a.is("reason_code","REVIEW_REJECTED") && a.is("rejected_result_key",rejected)
                    && old.is("result_key",rejected) && old.num("rework_cycle")<execution().num("max_rework_cycles")
                    && peers(rejected).stream().anyMatch(t->t.is("decision","REJECT")),409,"REWORK_CONFLICT");
            Obj r=receipts().child(rejected);
            create(old.str("node_id"),List.of(),r.str("result_commit"),r.str("artifact"),old,p.str("feedback"));
        } else if (action.equals("CONTINUE_NODE") || action.equals("APPLY_REPAIR")) {
            check(Set.of("STOP","NEED_DECISION").contains(a.str("reason_code")),409,"RECOVERY_CONFLICT");
            if (action.equals("APPLY_REPAIR")) {
                check(intake!=null && intake.policy().config().is("coordinator_repairs",true),403,"COORDINATOR_REPAIR_DISABLED");
                p.only("request");
                new GraphRepair(intake,s).apply(p.child("request"));
                p=old.select("node_id","source_commit");
            }
            p.only("node_id","source_commit");
            check(old.is("node_id",p.str("node_id")) && old.is("source_commit",p.str("source_commit"))
                    && old.num("rework_cycle")<execution().num("max_rework_cycles"),409,"RECOVERY_CONFLICT");
            old.put("result_key","recovery-"+digest(b));
            create(old.str("node_id"),List.of(),old.str("initial_head_commit"),old.str("artifact"),old,a.str("reason_code"));
        } else throw new Fault(409,"V3_COORDINATOR_RECOVERY_REQUIRED");
        String rid=stable("recovery",sid(),a.str("coordinator_id"),key,digest(b));
        event("RECOVERY_COMPLETED",rid);
        return obj("recovery_id",rid,"status","RECOVERY_COMPLETED","action",action,"deduplicated",false);
    }
    void finish() {
        if (assignments().records().stream().anyMatch(a->Set.of("active","reviews_pending","verification_pending","waiting_human").contains(a.str("status")))) return;
        if (s.child("tokens").records().stream().anyMatch(t->Set.of("available","held").contains(t.str("status")))) return;
        List<String> finals=s.child("tokens").records().stream().filter(t->t.is("status","terminal"))
                .map(t->node(t.str("target_node_id")).str("status")).toList();
        String status=finals.contains("FAILED")?"failed":finals.contains("BLOCKED_EXTERNAL") || !s.list("blockers").isEmpty()?"blocked":"completed";
        s.put("status",status);
        event("SPRINT_TERMINAL",status);
    }
}
