package qa.runtime;

import java.util.*;
import static qa.protocol.Json.*;
import qa.git.Git;

/** Rebuild only from the fenced export. A mutable ref is never a substitute
 * for a missing source or a missing historical resume head. */
record ImportRecovery(Intake intake,String sid) {
    private static void require(boolean ok) { check(ok,409,"IMPORT_RECOVERY_CONFLICT"); }
    private static Obj one(List<Obj> rows,String key,String value) {
        List<Obj> matches=rows.stream().filter(r->r.is(key,value)).toList();
        require(matches.size()==1);
        return matches.getFirst();
    }
    private Obj read(Obj files,String suffix) throws Exception {
        String k=digest(List.of(intake.policy().project(),sid));
        return object(parse(intake.tx().read(files.str(k+suffix))));
    }
    Obj retry(Obj request) throws Exception {
        request.only("failed_attempt_id","recovery_idempotency_key");
        String parent=request.str("failed_attempt_id"), key=request.str("recovery_idempotency_key");
        require(key.length()<=200);
        Obj prior=intake.sprint(sid);
        if (prior.containsKey("retry_import")) {
            Obj saved=prior.child("retry_import");
            require(saved.is("request_sha256",digest(request)));
            return saved.copy().with("deduplicated",true);
        }
        require(prior.is("status","archived") && prior.is("legacy_status","failed"));
        Obj files=intake.tx().state.child("cutover").child("files");
        Obj archive=read(files,".legacy.json"), state=read(files,".v3.json");
        require(archive.get("workflow")==null && archive.num("graph_revision")==1
                && state.list("assignments").isEmpty() && archive.list("branch_leases").isEmpty()
                && archive.list("processes").isEmpty() && archive.list("port_leases").isEmpty()
                && archive.get("scope_control")==null && archive.list("result_receipts").isEmpty());
        Obj identity=archive.child("identity");
        Obj attempt=one(archive.rows("import_attempts"),"attempt_id",parent);
        require(attempt.is("status","failed") && attempt.child("identity").equals(identity)
                && archive.rows("import_attempts").stream().noneMatch(a->a.is("idempotency_key",key)
                || a.is("recovery_of_attempt_id",parent) || a.is("status","running")));
        check(state.containsKey("import_recovery") && state.containsKey("source_artifacts"),409,"IMPORT_RECOVERY_PLAN_REQUIRED");
        Obj plan=one(state.rows("import_recovery"),"attempt_id",parent);
        String source=plan.str("source_commit"), commit=identity.str("commit"), path=identity.str("manifest_path");
        require(archive.is("workspace_source_commit",source) && plan.num("generation")>=0 && plan.num("generation")<100);
        List<Obj> sources=state.rows("source_artifacts");
        String artifact=one(sources,"head",source).str("artifact");
        String repo=identity.str("repository_id"), remote=Policy.canonical(intake.policy().repo(repo).str("address"));
        require(sid.equals("msv1-"+digest(List.of(intake.policy().project(),repo,commit,path,identity.str("manifest_sha256")))));
        Obj graph;
        try (Git git=new Git()) {
            git.load(intake.tx().read(one(sources,"head",commit).str("artifact")),commit,true);
            byte[] raw=git.blob(commit,path);
            require(raw.length<=262144 && identity.is("manifest_sha256",sha(raw)));
            graph=object(parse(raw));
            intake.validate(git,graph,remote,graph.child("git").str("source_ref"),commit);
        }
        List<String> entries=Intake.starts(graph.child("execution"));
        require(entries.size()==plan.list("plans").size());
        Obj heads=obj();
        for (String entry:entries) {
            Obj work=one(graph.rows("nodes"),"id",entry).child("workspace");
            Obj spec=(work.containsKey("git")?work:graph).child("git");
            String head=one(plan.rows("plans"),"node_id",entry).str("initial_head_commit");
            if (work.is("access","read") || Set.of("create","reject_if_exists").contains(spec.str("existing_branch_policy")))
                require(head.equals(source));
            else if (spec.get("expected_branch_head")!=null) require(spec.is("expected_branch_head",head));
            String pinned=one(sources,"head",head).str("artifact");
            try (Git git=new Git()) {
                git.load(intake.tx().read(pinned),head,true);
                if (!spec.is("existing_branch_policy","require_exact_head")) git.ancestor(source,head);
                for (Obj f:graph.rows("files")) require(f.is("sha256",sha(git.blob(head,f.str("path")))));
            }
            heads.put(entry,obj("artifact",pinned,"head",head));
        }
        String attemptId=Workflow.stable("attempt",sid,parent,key), id="retry-"+attemptId;
        Obj row=obj("id",id,"project_id",intake.policy().project(),"repository_id",repo,"ref",graph.child("git").str("source_ref"),
                "source_commit",commit,"manifest_path",path,"status","pending","mode",graph.child("execution").str("mode"),
                "source","RETRY_IMPORT","entries",heads,"artifact",artifact,"identity",identity,"graph",graph,"remote",remote);
        require(intake.requests().putIfAbsent(id,row)==null);
        intake.sprints().remove(sid);
        require(intake.activate(id).is("sprint_id",sid));
        Obj s=intake.sprint(sid);
        Obj receipt=obj("attempt_id",attemptId,"recovery_of_attempt_id",parent,"generation",plan.num("generation")+1,
                "request_sha256",digest(request),"workspace_source_commit",source,"sprint_id",sid,"status","active","deduplicated",false);
        s.with("retry_import",receipt,"checkpoint_count",prior.num("checkpoint_count"));
        new Workflow(intake.tx(),s).event("RETRY_IMPORT",attemptId);
        return receipt;
    }
}
