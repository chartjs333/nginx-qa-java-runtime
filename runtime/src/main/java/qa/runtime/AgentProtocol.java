package qa.runtime;
import qa.git.Git;

import java.util.*;
import static qa.protocol.Json.*;
import java.security.SecureRandom;
import java.time.Instant;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import static java.nio.charset.StandardCharsets.UTF_8;
import static qa.runtime.Intake.valid;

record AgentProtocol(Policy policy, Authority.Tx tx,String secret) {
    private static final SecureRandom RNG=new SecureRandom();
    static final String DISCOVER="/api/v1/agents/whoami/repository", DELIVERY="/api/v1/queue-deliveries/";
    static String random() {
        byte[] b=new byte[32]; RNG.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }
    private String derive(String prefix,String nonce) throws Exception {
        Mac mac=Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(UTF_8),"HmacSHA256"));
        return prefix+Base64.getUrlEncoder().withoutPadding().encodeToString(
                mac.doFinal(bytes(List.of(tx.state.str("epoch"),prefix,nonce))));
    }
    static String iso(long ms) { return Instant.ofEpochMilli(ms).toString(); }
    record Binding(Workflow workflow,Obj task) {
        Obj sprint() { return workflow.s(); }
        String id() { return task.str("assignment_id"); }
        boolean live() { return sprint().is("status","active") && task.is("status","active"); }
        boolean acked() { return task.containsKey("delivery") && task.child("delivery").is("status","acked"); }
        boolean authorized() { return live() && acked() && (!task.containsKey("scope") || task.containsKey("scope_ack")); }
        Obj actor() {
            if (task.containsKey("issued_reviewer")) return task.child("issued_reviewer");
            return task.is("kind","review") ? workflow.execution().rows("reviewers").get((int)task.num("reviewer_index")-1)
                    : workflow.node(task.str("node_id")).child("agent");
        }
        Obj issued() {
            Obj source=task.is("kind","review")?actor():workflow.node(task.str("node_id"));
            return obj("profile",actor().get("profile"),"tasks",source.getOrDefault("tasks",List.of()));
        }
    }
    private List<Binding> bindings() {
        List<Binding> out=new ArrayList<>();
        for (Obj sprint:tx.state.child("sprints").records()) {
            Workflow w=new Workflow(tx,sprint);
            for (Obj task:w.assignments().records()) if (task.containsKey("phone")) out.add(new Binding(w,task));
        }
        return out;
    }
    Binding find(String id) {
        return bindings().stream().filter(b->b.id().equals(id)).findFirst().orElseThrow(()->new Fault(404,"MANAGED_ASSIGNMENT_NOT_FOUND"));
    }
    void authorize(Binding b) {
        String phone=b.task.str("phone");
        if (policy.reserved(b.sprint(),phone)) {
            check(b.live() && b.task.containsKey("cap") && b.task.child("cap").is("hash",hash(secret))
                    && b.task.child("cap").num("expires")>tx.now
                    && validHost(b),
                    403,"SEQUENTIAL_CAPABILITY_MISMATCH");
        } else check(policy.role(secret).equals(phone),403,"MANAGED_IDENTITY_MISMATCH");
    }
    private boolean validHost(Binding b) {
        Obj cfg=policy.config().child("session"), cap=b.task.child("cap");
        if (!policy.validLauncher(cap.str("launcher"))) return false;
        if (!cfg.containsKey("workers")) return true;
        Obj host=(Obj)b.sprint().get("launcher_lease");
        return host!=null && host.num("expires")>tx.now && host.is("owner",cap.get("launcher"))
                && host.is("generation",cap.get("host_generation"));
    }
    private Obj sessionTarget(Obj cfg) {
        return tx.state.child("sprints").records().stream().filter(s->s.is("status","active") && Policy.matches(cfg,s))
                .findFirst().orElseThrow(()->new Fault(409,"SESSION_INACTIVE"));
    }
    Obj available() {
        Obj cfg=policy.session(secret);
        boolean ready=false;
        for (Binding b:bindings()) {
            if (!b.live() || !policy.reserved(b.sprint(),b.task.str("phone"))) continue;
            Obj host=(Obj)b.sprint().get("launcher_lease");
            if (cfg.containsKey("workers") && host!=null && host.num("expires")>tx.now && !host.is("owner",hash(secret))) continue;
            Obj delivery=(Obj)b.task.get("delivery");
            if (delivery!=null && delivery.is("status","nacked") && delivery.num("available")>tx.now) continue;
            ready=true;
            break;
        }
        return obj("project_id",policy.project(),"available",ready);
    }
    private Obj hostLease(Obj cfg) {
        Obj s=sessionTarget(cfg);
        check(s.is("status","active"),409,"SESSION_INACTIVE");
        Obj current=(Obj)s.get("launcher_lease");
        if (current==null || current.num("expires")<=tx.now) {
            for (Obj task:s.child("assignments").records()) if (task.is("status","active") && task.containsKey("cap")) {
                task.remove("cap");
                task.remove("delivery");
                task.remove("scope_ack");
            }
            current=obj("owner",hash(secret),"generation",random());
            s.put("launcher_lease",current);
        }
        check(current.is("owner",hash(secret)),409,"HOST_LEASE_CONFLICT");
        current.put("expires",tx.now+60000L);
        return current;
    }
    Obj start() {
        Obj cfg=policy.session(secret);
        Obj start=obj("answer","С каким Git-репозиторием ты работаешь?","reply_url",DISCOVER,
                "project_id",policy.project(),"lease_seconds",300);
        if (cfg.containsKey("workers")) {
            Obj lease=hostLease(cfg);
            Obj s=sessionTarget(cfg);
            start.with("git_address","https://"+s.str("remote")+".git","cluster_lease_seconds",60,
                    "cluster_session",lease.str("generation"));
        }
        return start;
    }
    Obj discover(Obj query) throws Exception {
        query.only("git_address","project_id","project_phone","git_context_key","lease_seconds");
        boolean seq=secret.startsWith("seq.");
        Obj session=seq?policy.session(secret):null;
        Obj host=seq && session.containsKey("workers")?hostLease(session):null;
        String phone=seq?"":policy.role(secret), remote=Policy.canonical(query.str("git_address"));
        check(query.opt("project_id",policy.project()).equals(policy.project()) && query.opt("project_phone",policy.project()).equals(policy.project())
                && Set.of(remote,policy.project()).contains(query.opt("git_context_key",remote)),409,"V3_REPOSITORY_REFERENCE_CONFLICT");
        check(query.containsKey("lease_seconds"),428,"DELIVERY_LEASE_REQUIRED");
        long lease=query.num("lease_seconds");
        check(lease>=1 && lease<=3600,422,"INVALID_DELIVERY_LEASE");
        List<Binding> live=bindings().stream().filter(Binding::live).filter(b->b.sprint().is("remote",remote))
                .filter(b->seq==policy.reserved(b.sprint(),b.task.str("phone")) && (seq || b.task.is("phone",phone)))
                .sorted(Comparator.<Binding>comparingInt(b->b.acked() || (seq && b.task.containsKey("cap")) ? 0 :
                        b.task.is("kind","coordinator") ? 1 : b.task.is("kind","review") ? 2 : 3)
                        .thenComparing(Binding::id)).toList();
        check(!live.isEmpty(),404,"MANAGED_ASSIGNMENT_NOT_FOUND");
        Binding b=live.getFirst();
        Obj a=b.task, old=(Obj)a.get("delivery");
        boolean leased=old!=null && old.is("status","leased") && old.num("expires")>tx.now;
        check(!leased || seq,409,"V3_DELIVERY_ALREADY_LEASED");
        check(old==null || !old.is("status","nacked") || old.num("available")<=tx.now,409,"V3_DELIVERY_ALREADY_LEASED");
        String receipt=null;
        if (!b.acked()) {
            if (leased) {
                receipt=derive("v3.",old.str("nonce"));
                check(old.is("hash",hash(receipt)),409,"SEQUENTIAL_DELIVERY_OWNERSHIP_CONFLICT");
            } else {
                String nonce=random();
                receipt=seq?derive("v3.",nonce):"v3."+random();
                a.with("delivery",obj("status","leased","hash",hash(receipt),"nonce",nonce,
                        "attempt",old==null?1L:old.num("attempt")+1,"expires",tx.now+lease*1000));
                a.remove("cap");
            }
        }
        Obj response=identity(b).with("identity_reused",b.acked() || leased,"next_identity_request",
                obj("method","POST","url",DISCOVER,"json",query));
        if (seq) {
            Obj cap=(Obj)a.get("cap");
            if (cap==null || cap.num("expires")<=tx.now || !cap.is("launcher",hash(secret))) {
                cap=obj("nonce",random(),"expires",tx.now+3600000,"launcher",hash(secret));
                if (host!=null) cap.put("host_generation",host.str("generation"));
                a.put("cap",cap);
            }
            String value=derive("v3cap.",cap.str("nonce"));
            cap.put("hash",hash(value));
            response.put("sequence",obj("session",host==null?session.opt("name","launcher"):host.str("generation"),
                    "capability",value,"expires_at",iso(cap.num("expires")),"header","X-Nginx-QA-Scope-Token",
                    "assignment_id",b.id(),"phone",a.str("phone")));
        }
        if (receipt!=null) {
            Obj d=a.child("delivery");
            response.with("delivery_ack_required",true,"delivery",obj("receipt",receipt,"attempt",d.num("attempt"),
                    "lease_seconds",lease,"expires_at",iso(d.num("expires")),"ack_endpoint",DELIVERY+"ack",
                    "renew_endpoint",DELIVERY+"renew","nack_endpoint",DELIVERY+"nack","ack_strategy","durable_identity_before_execution"));
        }
        return response;
    }
    private Obj identity(Binding b) {
        Obj a=b.task, actor=b.actor().select("id","name","phone","profile");
        Obj assignment=a.select("assignment_id","source_assignment_id","node_id","occurrence_id","workspace_id","status",
                "source_commit","initial_head_commit","artifact","agent_id","graph_revision","migration_state","rework_cycle","feedback",
                "result_key","result_commit","reviewer_id","reviewer_phone","reviewer_index","decision","coordinator_id",
                "reason_code","failed_assignment_id","failed_node","source_result_keys","rejected_result_key","human_verdict","arbitration");
        Obj reply=obj("managed",true,"project_id",policy.project(),"sprint_id",b.workflow.sid(),"assignment",assignment,
                "assignment_kind",a.str("kind"),"identity_kind",a.str("kind"),"assignment_mode","sequential",
                "execution_authorized",b.authorized(),"delivery_acknowledged",b.acked());
        if (a.is("kind","assignment")) {
            List<String> outcomes=new ArrayList<>(b.workflow.node(a.str("node_id")).child("transitions").keySet());
            outcomes.addAll(List.of("STOP","NEED_DECISION"));
            assignment.with("agent_phone",a.str("phone"),"allowed_outcomes",outcomes);
            reply.put("workspace",a.select("workspace_id","source_commit","initial_head_commit","artifact")
                    .with("assigned_branch",a.get("branch"),"native_branch",a.get("branch")==null?"native-read-"+hash(b.id()).substring(0,24):a.get("branch"),
                            "runtime_kind","java-isolated-bundle"));
        }
        Obj issued=b.issued();
        if (a.containsKey("scope")) {
            Obj scope=snapshot(b);
            reply.with("effective_scope",scope,"instruction_precedence",scope.str("instruction_precedence"));
            issued=scope.child("effective");
            actor.put("profile",issued.get("profile"));
        }
        String endpoint="/api/v1/projects/"+policy.project()+"/agents/"+a.str("phone")+"/whoami";
        String message=String.join("\n\n",issued.rows("tasks").stream().map(t->t.str("message")).toList());
        reply.with("agent",actor,"profile",actor.get("profile"),"active_task",obj("id",b.id(),"queue","managed-v3",
                "message",message,"tasks",issued.list("tasks"),"metadata",obj("assignment_id",b.id(),
                        "whoami_endpoint",endpoint,"review_endpoint",endpoint,"sprint_id",b.workflow.sid())));
        Git.screen(encode(reply));
        check(!encode(reply).contains(secret),409,"V3_INSTRUCTION_REVIEW_REQUIRED");
        return reply;
    }
    Obj settle(String action,Obj body) {
        long seconds=switch(action) {
            case "ack" -> { body.only("id","receipt"); yield 0; }
            case "nack" -> { body.only("id","receipt","delay_seconds"); yield body.containsKey("delay_seconds")?body.num("delay_seconds"):0; }
            case "renew" -> { body.only("id","receipt","lease_seconds"); yield body.containsKey("lease_seconds")?body.num("lease_seconds"):60; }
            default -> throw new Fault(404,"INVALID_DELIVERY_ACTION");
        };
        valid(seconds>=0 && seconds<=3600 && (!action.equals("renew") || seconds>0));
        Binding b=find(body.str("id"));
        authorize(b);
        Obj a=b.task;
        check(b.live() && a.containsKey("delivery") && a.child("delivery").is("hash",hash(body.str("receipt"))),409,"INVALID_DELIVERY_RECEIPT");
        Obj d=a.child("delivery"), reply=obj("id",b.id(),"queue","managed-v3","attempt",d.num("attempt"));
        String status=action.equals("renew")?"leased":action+"ed";
        if (!status.equals("leased") && d.is("status",status)) return reply.with("status",status);
        check(d.is("status","leased") && d.num("expires")>tx.now,409,"INVALID_DELIVERY_RECEIPT");
        if (action.equals("renew")) {
            d.put("expires",Math.max(d.num("expires"),tx.now+seconds*1000));
            reply.put("expires_at",iso(d.num("expires")));
        } else if (action.equals("nack")) {
            d.put("available",tx.now+seconds*1000);
            a.remove("cap");
        }
        d.put("status",status);
        return reply.with("status",status);
    }
    Obj submit(String phone,Obj body) throws Exception {
        if (!body.containsKey("assignment_id")) {
            body.only("message");
            for (Binding b:bindings()) if (b.live() && b.task.is("phone",phone)) {
                authorize(b);
                return identity(b);
            }
            throw new Fault(404,"MANAGED_ASSIGNMENT_NOT_FOUND");
        }
        Binding b=find(body.str("assignment_id"));
        check(b.task.is("phone",phone),403,"MANAGED_IDENTITY_MISMATCH");
        authorize(b);
        check(b.acked(),409,"DELIVERY_ACK_REQUIRED");
        if (b.task.containsKey("scope")) {
            check(b.task.containsKey("scope_ack") && b.task.child("scope").is("scope_context",body.get("scope_context")),409,"SCOPE_ACK_REQUIRED");
        } else valid(!body.containsKey("scope_context"));
        check(!encode(body).contains(secret),400,"CREDENTIAL_IN_RESULT");
        Git.screen(encode(body));
        return b.workflow.submit(b.task,body,new Intake(policy,tx));
    }
    Obj amend(Binding b,Obj body) {
        body.only("profile","tasks","expected_revision");
        check(b.live() && !b.task.containsKey("staged") && !b.task.containsKey("attempt"),409,"SCOPE_ASSIGNMENT_NOT_ACTIVE");
        long rev=b.task.containsKey("scope")?b.task.child("scope").num("effective_revision"):0;
        check(body.num("expected_revision")==rev,409,"SCOPE_REVISION_CONFLICT");
        body.str("profile");
        for (Obj t:body.rows("tasks")) t.str("message");
        Git.screen(encode(body));
        Obj effective=body.select("profile","tasks");
        String id="amendment-"+digest(List.of(b.id(),rev+1,effective));
        Obj ctx=obj("assignment_id",b.id(),"effective_revision",rev+1,"amendment_id",id,"effective_sha256",digest(effective));
        Obj scope=obj("amendment_id",id,"effective_revision",rev+1,"issued",b.issued(),"effective",effective,
                "scope_context",ctx,"assignment_id",b.id(),"project_id",policy.project(),
                "instruction_precedence","effective_scope_supersedes_conflicting_issued_scope");
        if (b.task.containsKey("scope")) {
            b.task.putIfAbsent("scope_history",new ArrayList<>());
            b.task.list("scope_history").add(snapshot(b));
        }
        b.task.remove("scope_ack");
        b.task.put("scope",scope);
        b.workflow.event("SCOPE_AMENDED",id);
        return snapshot(b);
    }
    Obj notifications(Binding b) {
        authorize(b);
        check(b.live() && b.acked(),409,"DELIVERY_ACK_REQUIRED");
        List<Obj> notes=new ArrayList<>();
        if (b.task.containsKey("scope_history")) for (Obj old:b.task.rows("scope_history"))
            notes.add(old.select("amendment_id","effective_revision","acknowledged"));
        if (b.task.containsKey("scope")) notes.add(snapshot(b).select("amendment_id","effective_revision","acknowledged"));
        if (b.sprint().containsKey("scope_requests")) for (Obj row:b.sprint().child("scope_requests").records())
            if (row.child("request").is("assignment_id",b.id())) notes.add(row.select("request_id","status"));
        return obj("assignment_id",b.id(),"notifications",notes);
    }
    private Obj snapshot(Binding b) {
        check(b.task.containsKey("scope"),404,"SCOPE_BINDING_NOT_FOUND");
        return b.task.child("scope").copy().with("acknowledgement",b.task.get("scope_ack"),
                "acknowledged",b.task.containsKey("scope_ack"),"requires_scope_ack",!b.task.containsKey("scope_ack"));
    }
    Obj scope(Binding b,Obj body) {
        authorize(b);
        Obj snapshot=snapshot(b);
        if (body==null) return snapshot;
        body.only("schema_version","scope_context");
        check(b.live() && b.acked() && body.num("schema_version")==1 && snapshot.is("scope_context",body.child("scope_context")),
                409,"SCOPE_CONTEXT_MISMATCH");
        boolean replay=b.task.containsKey("scope_ack");
        if (!replay) {
            b.task.put("scope_ack",snapshot.select("assignment_id","amendment_id","effective_revision","scope_context")
                    .with("acknowledged_at",iso(tx.now),"ack_id","ack-"+digest(body)));
            b.workflow.event("SCOPE_ACKNOWLEDGED",b.id());
        }
        return obj("acknowledgement",b.task.child("scope_ack"),"deduplicated",replay,"graph_advanced",false,"queue_changed",false);
    }
}
