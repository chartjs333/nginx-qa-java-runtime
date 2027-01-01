package qa.runtime;

import java.util.*;
import static qa.protocol.Json.*;
import qa.git.Git;
import static qa.runtime.AgentProtocol.Binding;
import static qa.runtime.Intake.valid;

/** Source-bound changes. A request has no authority to change a graph or a grant. */
record Scopes(AgentProtocol protocol,Obj sprint) {
    static long revision(Obj a) {
        return a.containsKey("scope")?a.child("scope").num("effective_revision"):0;
    }
    Obj context(Binding b) {
        protocol.authorize(b);
        check(b.live(),409,"STALE_ASSIGNMENT");
        return sprint.select("sprint_id","project_id").with("schema","scope-change-request-v1.schema.json",
                "identity",b.task().select("assignment_id","phone","node_id","reviewer_id"),
                "expected_execution_revision",sprint.list("events").size(),"expected_scope_revision",revision(b.task()),
                "endpoint","/api/v1/projects/"+protocol.policy().project()+"/sprints/"+sprint.str("sprint_id")+"/scope-requests",
                "mutated",false);
    }
    void fresh(Binding b,Obj body) {
        check(b.live() && b.sprint()==sprint && b.acked() && !b.task().containsKey("staged")
                && !b.task().containsKey("attempt") && revision(b.task())==body.num("expected_scope_revision")
                && sprint.list("events").size()==body.num("expected_execution_revision"),409,"STALE_SCOPE_REQUEST");
    }
    Obj source(Binding b,Obj source) throws Exception {
        source.only("repository_key","commit","path","sha256");
        check(source.is("repository_key",sprint.str("remote")) && source.is("commit",sprint.child("identity").str("commit")),
                409,"SOURCE_CONTEXT_CONFLICT");
        String path=source.str("path");
        check(sprint.child("graph").rows("files").stream().anyMatch(f->f.is("path",path)),403,"SOURCE_NOT_AUTHORIZED");
        try (Git git=new Git()) {
            String head=git.load(protocol.tx().read(sprint.str("artifact")),source.str("commit"),true);
            byte[] raw=git.blob(head,path);
            check(raw.length<=65536 && source.opt("sha256",sha(raw)).equals(sha(raw)),409,"SOURCE_DIGEST_CONFLICT");
            return source.copy().with("sha256",sha(raw));
        }
    }
    Obj requests() {
        sprint.putIfAbsent("scope_requests",obj());
        return sprint.child("scope_requests");
    }
    Obj create(Obj data) throws Exception {
        data.only("assignment_id","expected_execution_revision","expected_scope_revision","idempotency_key",
                "reason","proposal","source","dependencies");
        Binding b=protocol.find(data.str("assignment_id"));
        protocol.authorize(b);
        check(b.sprint()==sprint,403,"SCOPE_MISMATCH");
        valid(data.str("idempotency_key").length()<=200 && data.str("reason").length()<=65536);
        Git.screen(encode(data));
        check(!encode(data).contains(protocol.secret()),400,"CREDENTIAL_IN_REQUEST");
        String key="scope-"+digest(List.of(b.id(),data.str("idempotency_key")));
        if (requests().containsKey(key)) {
            Obj old=requests().child(key);
            check(old.is("fingerprint",digest(data)),409,"IDEMPOTENCY_KEY_CONFLICT");
            return old.select("request_id","status").with("deduplicated",true);
        }
        fresh(b,data);
        if (data.containsKey("dependencies")) valid(data.list("dependencies").size()<=256 &&
                data.list("dependencies").stream().allMatch(item->item instanceof String value && value.length()<=8192));
        Obj proposal=data.child("proposal").only("instructions","retained_restrictions","node_ids","reviewer_ids");
        valid(proposal.str("instructions").length()<=65536 && !proposal.list("node_ids").isEmpty());
        for (String field:List.of("node_ids","reviewer_ids","retained_restrictions")) {
            var list=proposal.list(field);
            valid(list.size()<=256 && new HashSet<>(list).size()==list.size()
                    && list.stream().allMatch(v->v instanceof String s && !s.isBlank() && s.length()<=8192));
        }
        Obj a=b.task();
        String node=a.is("kind","review")?b.workflow().assignments().child(a.str("source_assignment_id")).str("node_id"):a.str("node_id");
        check(proposal.list("node_ids").equals(List.of(node)) && proposal.list("reviewer_ids").equals(
                a.is("kind","review")?List.of(a.str("reviewer_id")):List.of()),409,"SCOPE_TARGET_CONFLICT");
        Obj record=obj("request_id",key,"status","pending","fingerprint",digest(data),"request",data,
                "source",source(b,data.child("source")));
        requests().put(key,record);
        return record.select("request_id","status").with("deduplicated",false);
    }
    Obj operator(String id,String action,Obj body) throws Exception {
        check(requests().containsKey(id),404,"SCOPE_REQUEST_NOT_FOUND");
        Obj row=requests().child(id), request=row.child("request");
        if (row.containsKey("decision")) {
            check(action.equals("decisions") && row.is("decision",body),409,"SCOPE_SETTLED");
            return row.select("status","request_id").with("deduplicated",true);
        }
        Binding b=protocol.find(request.str("assignment_id"));
        fresh(b,request);
        check(source(b,request.child("source")).equals(row.child("source")),409,"SOURCE_CHANGED");
        String validation="validation-"+digest(List.of(request,row.child("source"),b.id()));
        if (action.equals("validate")) {
            row.with("status","validated","validation_id",validation);
            return row.copy();
        }
        body.only("action","expected_execution_revision","expected_scope_revision","idempotency_key","reason","validation_id");
        Git.screen(encode(body));
        valid(body.str("idempotency_key").length()<=200 && Set.of("approve","reject").contains(body.str("action")));
        fresh(b,body);
        if (body.is("action","approve")) {
            check(row.is("validation_id",validation) && body.is("validation_id",validation),409,"VALIDATION_REQUIRED");
            Obj proposal=request.child("proposal");
            Obj effective=b.task().containsKey("scope")?b.task().child("scope").child("effective"):b.issued();
            var tasks=new ArrayList<>(effective.list("tasks"));
            tasks.add(obj("task_id",id,"message",proposal.str("instructions")+"\n"+encode(proposal.list("retained_restrictions"))));
            Object profile=effective.get("profile");
            protocol.amend(b,obj("expected_revision",revision(b.task()),"tasks",tasks,
                    "profile",profile instanceof String s && !s.isBlank()?s:b.actor().str("name")));
        }
        row.with("decision",body,"status",body.is("action","approve")?"approved":"rejected");
        b.workflow().event("SCOPE_"+row.str("status").toUpperCase(Locale.ROOT),id);
        return row.select("status","request_id").with("deduplicated",false);
    }
}
