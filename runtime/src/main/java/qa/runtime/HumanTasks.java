package qa.runtime;

import java.time.*;
import java.util.*;
import static qa.protocol.Json.*;
import static qa.runtime.AgentProtocol.iso;

/** Only Workflow can create a task. Admin routes can choose a person for a waiting task,
 * never invent a sprint or create a detached authority to write a decision. */
final class HumanTasks {
    boolean forms;
    final Authority.Tx tx;
    final Obj state,tasks,members;
    HumanTasks(Authority.Tx tx) {
        this.tx=tx;
        state=Humans.state(tx);
        tasks=state.child("tasks"); members=state.child("members");
    }
    static boolean open(Obj t) {
        return t.child("card").is("status","ASSIGNED") || t.child("card").is("status","ACKED");
    }
    static String id(Obj t) { return t.child("card").str("assignment_id"); }
    static String owner(Obj t) { return t.child("card").str("agent_id"); }
    static String uid() { return UUID.randomUUID().toString(); }
    Obj task(String id) {
        check(tasks.containsKey(id),404,"NOT_FOUND");
        return tasks.child(id);
    }
    boolean eligible(Obj m,Obj rule,Obj link,String prior) {
        String agent=m.str("agent_id");
        if (!m.is("active",true) || m.is("admin",true) || !m.is("project_id",tx.state.str("project"))
                || !m.list("roles").contains(rule.str("role")) || !m.list("qualifications").contains(rule.str("qualification"))
                || !m.child("settings").is("available",true)) return false;
        Obj cfg=tx.humanConfig();
        if (cfg.containsKey("exclusions") && cfg.child("exclusions").containsKey(rule.str("case_id"))
                && cfg.child("exclusions").list(rule.str("case_id")).contains(agent)) return false;
        if (cfg.containsKey("schedules") && cfg.child("schedules").containsKey(agent)) {
            Obj window=cfg.child("schedules").child(agent);
            var now=Instant.ofEpochMilli(tx.now).atZone(ZoneId.of(m.child("settings").str("time_zone")));
            if (!window.list("days").contains(now.getDayOfWeek().name()) || now.getHour()<window.num("from")
                    || now.getHour()>=window.num("until")) return false;
        }
        // Exclude the other roles in this occurrence, including people who already voted.
        return tasks.records().stream().noneMatch(t->owner(t).equals(agent)
            && t.child("link").is("occurrence",link.str("occurrence"))
            && (!t.child("rule").is("role",rule.str("role")) || prior!=null && id(t).equals(prior)));
    }
    Obj issue(Workflow w,Obj link,Obj rule,long generation,String prior,String direct) {
        String wanted=direct!=null?direct:prior==null?rule.opt("agent_id",""):"";
        Obj a=w.assignments().child(link.str("managed_id"));
        var agent=members.records().stream().filter(m->wanted.isEmpty() || m.is("agent_id",wanted))
            .filter(m->eligible(m,rule,link,prior)).min(Comparator.comparingLong((Obj m)->tasks.records().stream()
                .filter(t->owner(t).equals(m.str("agent_id")) && open(t)).count()).thenComparing(m->m.str("agent_id")));
        if (agent.isEmpty()) {
            check(direct==null,422,"INELIGIBLE");
            HumanFlow.stop(w,a,"NO_ELIGIBLE_HUMAN",link.str("node_id"));
            return null;
        }
        Obj person=agent.get();
        Obj template=tx.humanConfig().child("cases").child(rule.str("case_id"));
        check(template.is("repository",w.s().str("remote")),403,"CASE_SCOPE");
        Obj details=template.child("document").copy();
        String id=uid();
        Obj card=link.select("sprint_id","node_id","result_key").with("assignment_id",id,
            "project_id",w.s().str("project_id"),"agent_id",person.str("agent_id"),"generation",generation,
            "role",rule.str("role"),"case_id",rule.str("case_id"),"blind",rule.is("blind",true),
            "deadline",iso(tx.now+1000*rule.num("deadline_seconds")));
        if (prior!=null) card.put("supersedes",prior);
        Obj context=details.child("context");
        context.with("project",card.str("project_id"),"sprint",card.str("sprint_id"),
            "node",card.str("node_id"),"role",card.str("role"),"case",card.str("case_id"));
        context.put("managed_assignment",link.str("managed_id"));
        context.put("occurrence",link.str("occurrence"));
        context.put("scope_revision",Long.toString(link.num("scope_revision")));
        Obj source=w.assignments().child(link.str("source"));
        if (source.is("kind","coordinator")) {
            context.with("reason",source.str("reason_code"),"failed_node",source.str("failed_node"));
            source=w.assignments().child(source.str("failed_assignment_id"));
        }
        if (source.containsKey("initial_head_commit")) context.put("input_commit",source.str("initial_head_commit"));
        if (source.containsKey("result_key") && w.receipts().containsKey(source.str("result_key"))) {
            Obj receipt=w.receipts().child(source.str("result_key"));
            context.with("result_commit",receipt.str("result_commit"),"artifact_sha256",receipt.str("artifact"));
            if (receipt.containsKey("summary") && !link.containsKey("objection")) {
                String text=receipt.str("summary");
                context.put("summary_sha256",hash(text));
                int index=0;
                for (int i=0;i<text.length();) {
                    int end=Math.min(text.length(),i+200);
                    if (Character.isHighSurrogate(text.charAt(end-1))) end--;
                    if (!text.substring(i,end).isBlank()) context.put("result_"+(++index),text.substring(i,end));
                    i=end;
                }
            }
        }
        context.put("graph_revision",Long.toString(link.num("revision")));
        if (link.containsKey("objection")) {
            Obj ob=link.child("objection");
            context.with("objection_id",ob.str("id"),"evidence_sha256",ob.str("evidence_sha256"));
            check(details.rows("materials").stream().anyMatch(m->m.is("sha256",ob.str("evidence_sha256"))),409,"EVIDENCE_MISMATCH");
            Obj reviewer=w.assignments().child(link.str("review_id"));
            Obj result=w.receipts().child(link.str("result_key"));
            Obj left=obj("label","A","argument",result.str("summary")),right=obj("label","B","argument",reviewer.str("feedback"));
            if (!rule.is("blind",true)) {
                left.put("origin",a.str("agent_id"));
                right.put("origin",reviewer.str("reviewer_id"));
            }
            if (template.containsKey("contract")) {
                check(ob.is("id",rule.str("case_id")) && rule.is("role","ARBITER") && rule.is("blind",true)
                    && template.child("document").rows("excerpts").stream().allMatch(e->
                        e.child("source").is("sha256",ob.str("evidence_sha256"))),409,"WRONG_STUDY");
                details.put("contract",template.child("contract").copy());
            } else details.put("positions",List.of(left,right));
        } else details.put("positions",List.of());
        details.with("assignment_id",id,"result_key",card.str("result_key"),"generation",generation);
        String input=digest(details);
        details.put("input_sha256",input);
        card.put("input_sha256",input);
        Obj t=obj("link",link.copy(),"rule",rule.copy(),"card",card,"details",details,"events",new ArrayList<>(),
            "remind_at",tx.now+1000*rule.num("reminder_seconds"));
        tasks.put(id,t);
        a.put("human_task",id);
        transition(t,"ASSIGNED");
        notify(t,person,"INITIAL");
        w.event("HUMAN_ASSIGNED",id);
        return card;
    }

    private void notify(Obj t,Obj member,String phase) {
        for (Object channel:t.child("rule").list("channels")) if (member.child("settings").list("channels").contains(channel))
            HumanOutbox.add(tx,owner(t),id(t),(String)channel,phase,t.child("card").str("deadline"));
    }
    void transition(Obj t,String status) {
        Obj card=t.child("card");
        boolean ok=status.equals("ACKED");
        card.with("status",status,"execution_authorized",ok,"allowed_actions",!ok ? List.of() :
            t.child("details").containsKey("contract") ? t.child("details").child("contract").list("requested_actions")
                : HumanFlow.ACTIONS.get(card.str("role")));
        Obj event=card.select("assignment_id","generation").with("at",iso(tx.now),"event",status);
        if(t.containsKey("receipt")) event.put("receipt_id",t.child("receipt").str("receipt_id"));
        t.list("events").add(event);
        if (!status.equals("ASSIGNED")) HumanOutbox.cancel(tx,id(t));
    }
    void retire(String id) {
        Obj t=task(id);
        if (open(t)) transition(t,"CANCELLED");
    }
    void tick() {
        for (Obj t:tasks.records()) if (open(t)) {
            Obj c=t.child("card");
            if (Instant.parse(c.str("deadline")).toEpochMilli()<=tx.now) {
                replace(t,"EXPIRED",null);
            } else if (t.num("remind_at")<=tx.now && t.child("rule").num("reminder_seconds")>0 &&
                    !t.containsKey("reminded") && c.is("status","ASSIGNED")) {
                notify(t,members.child(owner(t)),"REMINDER");
                t.put("reminded",true);
            }
        }
    }
    Obj replace(Obj t,String reason,String direct) {
        Workflow w=HumanFlow.current(tx,t);
        Obj c=t.child("card"),r=t.child("rule"),link=t.child("link");
        check(open(t),410,"RETIRED");
        transition(t,reason.equals("REVOKED")?"CANCELLED":reason);
        w.event("HUMAN_"+reason,id(t));
        if (!reason.equals("CANCELLED") && c.num("generation")<=r.num("max_reassignments")) {
            Obj next=issue(w,link,r,c.num("generation")+1,id(t),direct);
            if (next==null) w.finish();
            return next;
        }
        check(direct==null,409,"REASSIGNMENT_LIMIT");
        HumanFlow.stop(w,w.assignments().child(link.str("managed_id")),"HUMAN_"+reason,link.str("node_id"));
        w.finish();
        return null;
    }
    void binding(Obj c,Obj body) {
        check(c.num("generation")==body.num("generation") && body.is("input_sha256",c.str("input_sha256"))
            && body.is("result_key",c.str("result_key")),409,"STALE_BINDING");
    }

    Obj reassign(Obj t,Obj body) {
        check(t.child("card").num("generation")==body.num("generation"),409,"STALE_BINDING");
        long deadline=Instant.parse(body.str("deadline")).toEpochMilli();
        check(deadline>tx.now && deadline<=tx.now+t.child("rule").num("deadline_seconds")*1000,422,"INVALID_DEADLINE");
        Obj c=replace(t,"REASSIGNED",body.str("agent_id"));
        c.put("deadline",iso(deadline));
        for (Obj e:state.child("outbox").records()) if (e.is("assignment_id",c.str("assignment_id"))) e.put("deadline",iso(deadline));
        return c;
    }
    Obj assign(Obj body) {
        List<Obj> found=tasks.records().stream().filter(HumanTasks::open).filter(t->{
            var c=t.child("card");
            return c.select("node_id","project_id","sprint_id","result_key","role","blind","case_id")
                .equals(body.select("node_id","project_id","sprint_id","result_key","role","blind","case_id"))
                && t.child("rule").is("qualification",body.str("qualification"));
        }).toList();
        check(found.size()==1,409,"MANAGED_ASSIGNMENT_REQUIRED");
        Obj t=found.getFirst();
        if (owner(t).equals(body.str("agent_id"))) return t.child("card");
        return reassign(t,body.copy().with("generation",t.child("card").num("generation")));
    }
    List<Obj> notices(Obj me,boolean push) {
        List<Obj> messages=new ArrayList<>();
        for(Obj t:tasks.records()) if(t.child("card").is("status","ASSIGNED") && me.is("agent_id",owner(t)))
            for(Object channel:me.child("settings").list("channels"))
                if(t.child("rule").list("channels").contains(channel) && (push || channel.equals("EMAIL")))
                    messages.add(t.child("card").select("assignment_id","deadline").with("kind","TASK",
                        "link","/tasks/"+id(t),"channel",channel));
        return messages;
    }
    record Document(String digest) {}
    Object handle(String op,Obj params,Obj body,Obj me,String key) throws Exception {
        Obj t=task(params.str("assignment_id")),c=t.child("card");
        check(me.is("agent_id",owner(t)) && me.is("project_id",c.str("project_id"))
            && me.list("roles").contains(c.str("role")) && me.list("qualifications").contains(t.child("rule").str("qualification")),
            404,"NOT_FOUND");
        switch(op) {
            case "assignment": return c;
            case "history": return t.list("events");
            case "receipt": check(t.containsKey("receipt"),404,"NO_RECEIPT"); return t.child("receipt");
        }
        check(forms || !t.child("details").containsKey("contract"),409,"STUDY_CLIENT_REQUIRED");
        String dedup=hash(owner(t)+"/"+key);
        if (op.equals("submitDecision") && state.child("keys").containsKey(dedup)) {
            check(state.child("keys").is(dedup,id(t)) && t.containsKey("receipt") &&
                t.child("receipt").is("decision_sha256",digest(body)),409,"IDEMPOTENCY_CONFLICT");
            return t.child("receipt");
        }
        check(open(t),c.is("status","DECIDED")?409:410,c.str("status"));
        Workflow w=HumanFlow.current(tx,t);
        if (op.equals("ack")) {
            binding(c,body);
            if (c.is("status","ASSIGNED")) {
                transition(t,"ACKED");
                w.event("HUMAN_ACK",id(t));
            }
            return c;
        }
        check(c.is("status","ACKED") && c.is("execution_authorized",true),409,"ACK_REQUIRED");
        Obj details=t.child("details");
        Obj input=details.copy();
        input.remove("input_sha256");
        check(c.is("input_sha256",digest(input)) && details.is("input_sha256",c.str("input_sha256")),409,"INPUT_CHANGED");
        if (op.equals("readCase")) return details;
        if (op.equals("material")) {
            Obj file=details.rows("materials").stream().filter(m->params.is("material_id",m.str("material_id")))
                .findFirst().orElseThrow(()->new Fault(404,"NOT_FOUND"));
            return new Document(file.str("sha256"));
        }
        check(op.equals("submitDecision"),404,"NOT_FOUND");
        binding(c,body);
        String action=body.str("action");
        check(body.is("confirmed",true) && c.list("allowed_actions").contains(action),422,"ACTION_NOT_ALLOWED");
        body.str("rationale");
        if (details.containsKey("contract")) StudyForms.decision(t,body);
        if (Set.of("ALTERNATIVE","SUBMIT").contains(action)) body.child("payload").str("value");
        check(!body.list("evidence").isEmpty() || Set.of("STOP","REQUEST_REVIEW","INSUFFICIENT_DATA","ESCALATE").contains(action),
            422,"SOURCE_REQUIRED");
        for (Obj e:body.rows("evidence")) check(details.rows("materials").stream().anyMatch(m->
            e.is("material_id",m.str("material_id")) && e.is("sha256",m.str("sha256")) && e.num("page")<=m.num("pages")),422,"WRONG_SOURCE");
        Obj receipt=c.select("assignment_id","result_key","generation","input_sha256","agent_id")
            .with("receipt_id",uid(),"recorded_at",iso(tx.now),"action",action,"idempotency_key",key,
                "status","RECORDED","decision_sha256",digest(body));
        state.child("keys").put(dedup,id(t));
        t.with("receipt",receipt,"decision",body);
        transition(t,"DECIDED");
        HumanFlow.resolve(w,t,body,receipt);
        return receipt;
    }
}
