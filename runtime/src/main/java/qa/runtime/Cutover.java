package qa.runtime;
import qa.git.Git;

import java.util.*;
import static qa.protocol.Json.*;
import java.nio.file.*;
import java.io.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Offline import of a fenced managed-v3-cutover package. Never infer a new
 * assignment from a partially executed legacy graph. Keep original bytes. */
record Cutover(Path source, Intake intake) {
    private static void require(boolean value) { check(value,409,"CUTOVER_INTEGRITY_FAILURE"); }
    private byte[] read(String name) throws IOException {
        Path file=source.resolve(name);
        require(Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)
                && file.toRealPath().startsWith(source.toRealPath()) && Files.size(file)<=Authority.BUNDLE_LIMIT);
        try (var stream=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) {
            byte[] raw=stream.readNBytes(Authority.BUNDLE_LIMIT+1);
            require(raw.length<=Authority.BUNDLE_LIMIT);
            return raw;
        }
    }
    static Set<String> keys(Obj object,String collection,String key) {
        Set<String> ids=new HashSet<>();
        for (Obj item:object.rows(collection)) require(ids.add(item.str(key)));
        return ids;
    }
    private void artifacts(Obj state,Obj archive) throws Exception {
        for (String group:List.of("workspaces","source_artifacts","result_artifacts")) {
            if (!state.containsKey(group)) continue;
            for (Obj row:state.rows(group)) {
                if (group.equals("workspaces") && row.get("artifact")==null) continue;
                String sha=row.str("artifact");
                require(sha.matches("[0-9a-f]{64}"));
                byte[] bytes=read("artifacts/"+sha+".bundle");
                require(sha(bytes).equals(sha));
                if (group.equals("result_artifacts")) {
                    require(archive.rows("result_receipts").stream().anyMatch(r->r.is("result_key",row.str("result_key"))
                            && r.is("assignment_id",row.str("assignment_id")) && r.is("result_commit",row.str("head"))));
                }
                try (var git=new Git()) { git.load(bytes,row.str("head"),true); }
                intake.tx().install(bytes);
            }
        }
    }
    private void resume(Obj state,Obj archive) throws Exception {
        // Replay settled decisions first. Pending reviews retain their original identities.
        check(archive.num("graph_revision")==1 && archive.rows("graph_revisions").size()==1
                && archive.rows("processes").stream().allMatch(p->Set.of("STOPPED","FAILED").contains(p.str("state")))
                && archive.rows("port_leases").stream().allMatch(p->p.is("status","released")),
                409,"CUTOVER_NEEDS_LEGACY_RECOVERY");
        for (String field:List.of("integrations","repairs",
                "coordinator_contexts","recovery_records","blocker_observations"))
            check(archive.list(field).isEmpty(),409,"CUTOVER_NEEDS_LEGACY_RECOVERY");
        Obj identity=archive.child("identity");
        String sid=state.str("sprint_id"), head=identity.str("commit");
        Obj activation=archive.rows("graph_revisions").getFirst();
        require(activation.is("source","activation") && activation.is("artifact_source_commit",head)
                && activation.is("definition_sha256",digest(activation.child("definition"))));
        Obj response=activateFrozen(archive,state,activation.child("definition"));
        require(response.is("sprint_id",sid));
        Workflow flow=new Workflow(intake.tx(),intake.sprint(sid));
        Obj active=flow.assignments();
        int decisions=new LegacyTransitions(flow,archive,state).replay(), pending=flow.receipts().size();
        Set<String> nativeIds=keys(state,"native_attempts","assignment");
        keys(state,"native_attempts","generation");
        Set<String> all=new HashSet<>(), live=new HashSet<>();
        for (Obj task:active.records()) if (task.is("kind","assignment")) {
            all.add(task.str("assignment_id"));
            if (task.is("status","active")) live.add(task.str("assignment_id"));
        }
        require(all.equals(keys(state,"assignments","assignment_id"))
                && live.equals(new HashSet<>(state.list("active_assignment_ids")))
                && live.equals(new HashSet<>(archive.list("active_assignment_ids"))));
        for (Obj a:state.rows("assignments")) {
            String id=a.str("assignment_id");
            Obj current=active.child(id);
            if (!live.contains(id)) {
                require(a.is("status","completed") && a.is("migration_state","historical")
                        && Set.of("rejected","completed").contains(current.str("status")));
                continue;
            }
            boolean reviewing=a.is("status","reviews_pending");
            require((reviewing || a.is("status","active")) && a.is("migration_state",nativeIds.contains(id)?"native":"awaiting_job")
                    && a.is("node_id",current.str("node_id")) && a.is("occurrence_id",current.str("occurrence_id"))
                    && a.is("initial_head_commit",current.str("initial_head_commit")) && a.is("source_commit",current.str("source_commit")));
            Obj workspace=state.rows("workspaces").stream().filter(w->w.is("assignment_id",id)).findFirst().orElseThrow();
            require(workspace.is("legacy_branch",current.get("branch"))
                    && workspace.is("workspace_id",a.str("workspace_id")));
            current.put("workspace_id",a.str("workspace_id"));
            if (nativeIds.remove(id)) {
                require(!reviewing && intake.policy().config().containsKey("pool"));
                Obj attempt=single(state,"native_attempts","assignment",id);
                Obj job=intake.policy().config().child("pool").child("jobs").child(a.str("node_id"));
                require(attempt.is("project",intake.policy().project()) && attempt.is("sprint",sid)
                        && attempt.is("artifact",workspace.str("artifact")) && attempt.is("git_head",workspace.str("head"))
                        && attempt.is("git_branch",workspace.str("native_branch")) && attempt.is("git_cwd",workspace.str("cwd"))
                        && attempt.is("git_cwd",NativePool.mapping(flow.graph(),flow.node(a.str("node_id")),job))
                        && attempt.is("job",job.str("job")) && attempt.is("health_path",job.str("health_path")));
                for (String limit:List.of("cpu_percent","memory_bytes","process_count","wall_time_seconds","max_attempts",
                        "port","startup_seconds","backoff_seconds")) require(attempt.num(limit)==job.num(limit));
                current.with("requires_native",true,"legacy_generation",attempt.str("generation"),"pinned_native_job",digest(job));
            }
            if (reviewing) {
                pending++;
                decisions+=restoreReviews(state,archive,current,workspace);
            } else {
                String base=current.str("initial_head_commit"), tip=workspace.str("head");
                if (!base.equals(tip)) {
                    require(current.get("branch")!=null);
                    try (Git git=new Git()) {
                        require(git.load(intake.tx().read(workspace.str("artifact")),base,false).equals(tip));
                    }
                    current.with("legacy_initial_head_commit",base,"initial_head_commit",tip);
                }
                current.put("artifact",workspace.str("artifact"));
            }
        }
        require(nativeIds.isEmpty());
        if (archive.get("scope_control")!=null) LegacyScopes.restore(flow,archive.child("scope_control"));
        require(archive.list("result_receipts").size()==pending && archive.list("transition_journal").size()==pending
                && archive.list("review_assignments").size()==2*pending && archive.list("reviews").size()==decisions);
    }
    // Build the source directly from reviewed export data. Never fetch a mutable remote branch.
    private Obj activateFrozen(Obj archive,Obj state,Obj graph) throws Exception {
        Obj identity=archive.child("identity");
        String sid=state.str("sprint_id"), head=identity.str("commit"), path=identity.str("manifest_path");
        String repo=identity.str("repository_id"), remote=Policy.canonical(intake.policy().repo(repo).str("address"));
        String ref=graph.child("git").str("source_ref"), id="cutover-"+sid;
        if (archive.containsKey("repository")) require(archive.child("repository").is("repository_id",repo));
        Obj live=state.rows("workspaces").stream().filter(w->state.list("active_assignment_ids").contains(w.get("assignment_id")))
                .findFirst().orElseThrow(()->new Fault(409,"NO_LIVE_WORKSPACE"));
        String artifact;
        try (Git git=new Git()) {
            String tip=git.load(intake.tx().read(live.str("artifact")),live.str("head"),true);
            byte[] source=git.exportAt(head,tip);
            byte[] raw=git.blob(head,path);
            require(raw.length<=262144 && identity.is("manifest_sha256",sha(raw)) && object(parse(raw)).equals(graph));
            intake.validate(git,graph,remote,ref,head);
            artifact=intake.tx().install(source);
        }
        Obj entries=obj();
        for (String node:Intake.starts(graph.child("execution"))) {
            Obj first=single(state,"assignments","assignment_id",Workflow.stable("assignment",sid,node,"1"));
            String base=first.str("initial_head_commit");
            if (!base.equals(head)) {
                Obj work=single(graph,"nodes","id",node).child("workspace");
                Obj spec=(work.containsKey("git")?work:graph).child("git");
                require(work.is("access","write") && Set.of("resume","require_exact_head").contains(spec.str("existing_branch_policy"))
                        && (spec.get("expected_branch_head")==null || spec.is("expected_branch_head",base)));
                Obj workspace=single(state,"workspaces","workspace_id",first.str("workspace_id"));
                try (Git git=new Git()) {
                    String tip=git.load(intake.tx().read(workspace.str("artifact")),workspace.str("head"),true);
                    git.ancestor(head,base);
                    entries.put(node,obj("head",base,"artifact",intake.tx().install(git.exportAt(base,tip))));
                }
            }
        }
        Obj row=obj("id",id,"project_id",intake.policy().project(),"repository_id",repo,"ref",ref,
                "source_commit",head,"manifest_path",path,"status","pending","mode",graph.child("execution").str("mode"),
                "source","cutover","entries",entries,"artifact",artifact,"identity",identity,"graph",graph,"remote",remote);
        require(intake.requests().putIfAbsent(id,row)==null);
        return intake.activate(id);
    }
    static Obj single(Obj table,String name,String field,String id) {
        var rows=table.rows(name).stream().filter(r->r.is(field,id)).toList();
        require(rows.size()==1);
        return rows.getFirst();
    }
    private int restoreReviews(Obj state,Obj archive,Obj source,Obj workspace) throws Exception {
        var w=new Workflow(intake.tx(),intake.sprint(state.str("sprint_id")));
        String aid=source.str("assignment_id"), base=source.str("initial_head_commit");
        Obj old=single(archive,"result_receipts","assignment_id",aid);
        String key=old.str("result_key"), commit=old.str("result_commit"), outcome=old.str("outcome");
        Obj journal=single(archive,"transition_journal","result_key",key);
        require(key.equals("result-"+digest(List.of(aid,outcome,commit))) && old.is("from_commit",base)
                && w.node(source.str("node_id")).child("transitions").containsKey(outcome)
                && journal.is("state","REVIEWS_PENDING") && journal.is("assignment_id",aid)
                && journal.is("result_commit",commit) && journal.is("outcome",outcome)
                && journal.list("transition_token_ids").isEmpty() && workspace.is("head",commit));
        Obj result=single(state,"result_artifacts","result_key",key);
        require(result.is("assignment_id",aid) && result.is("head",commit));
        String artifact=result.str("artifact");
        try (Git git=new Git()) {
            require(git.load(intake.tx().read(artifact),base,source.get("branch")==null).equals(commit));
        }
        Obj receipt=old.select("result_key","assignment_id","from_commit","result_commit","outcome","accepted_at","request_fingerprint")
                .with("artifact",artifact);
        w.receipts().put(key,receipt);
        source.with("status","reviews_pending","result_key",key,"staged",obj("head",commit,"artifact",artifact));
        w.reviewers(receipt);
        int count=0;
        for (Obj task:w.peers(key)) {
            String id=task.str("assignment_id");
            Obj original=single(archive,"review_assignments","assignment_id",id);
            require(original.is("source_assignment_id",aid) && original.is("result_commit",commit)
                    && original.is("result_key",key) && original.is("reviewer_phone",task.str("phone"))
                    && original.is("reviewer_id",task.str("reviewer_id"))
                    && original.num("reviewer_index")==task.num("reviewer_index"));
            if (original.is("status","active") && original.get("decision")==null) continue;
            Obj decision=single(archive,"reviews","assignment_id",id);
            require(++count==1 && original.is("status","decided") && original.is("decision","APPROVE")
                    && decision.is("decision","APPROVE") && decision.is("result_key",key)
                    && decision.is("result_commit",commit) && decision.is("source_assignment_id",aid)
                    && decision.is("reviewer_id",task.str("reviewer_id")));
            task.with("status","completed","decision","APPROVE","legacy_decision_sha256",digest(decision));
        }
        w.event("REVIEWS_RESTORED",key);
        return count;
    }
    Obj apply() throws Exception {
        Obj root=intake.tx().state;
        byte[] raw=read("manifest.json"), ready=read("READY.json");
        Obj manifest=object(parse(raw));
        String fingerprint=digest(manifest);
        require(manifest.is("format","managed-v3-cutover") && object(parse(ready)).is("manifest_sha256",fingerprint));
        if (root.containsKey("cutover")) {
            require(root.child("cutover").is("manifest_sha256",fingerprint));
            return obj("imported",0,"replay",true);
        }
        check(intake.sprints().isEmpty() && intake.requests().isEmpty(),409,"FRESH_TARGET_REQUIRED");
        Obj files=obj("manifest.json",intake.tx().install(raw),"READY.json",intake.tx().install(ready));
        int count=0;
        for (Obj item:manifest.rows("sprints")) {
            String key=item.str("key");
            require(key.matches("[a-f0-9]{64}"));
            String v=key+".v3.json", a=key+".legacy.json", c=key+".checkpoints.jsonl";
            byte[] projected=read(v), legacy=read(a), records=read(c);
            Obj state=object(parse(projected)), archive=object(parse(legacy));
            String project=intake.policy().project(), sid=state.str("sprint_id");
            require(state.num("schema_version")==3 && state.is("runtime_kind","native-isolated-pool")
                    && state.is("project_id",project) && key.equals(digest(List.of(project,sid)))
                    && item.is("sha256",digest(state)) && state.is("archive_sha256",sha(legacy))
                    && state.is("checkpoints_sha256",sha(records)) && archive.num("schema_version")==2
                    && archive.child("identity").is("project_id",project) && archive.is("sprint_id",sid)
                    && archive.is("status",state.str("legacy_status")) && !intake.sprints().containsKey(sid));
            for (var entry:Map.of("assignments","assignment_id","workspaces","workspace_id","branch_leases","lease_id").entrySet())
                require(keys(state,entry.getKey(),entry.getValue()).equals(keys(archive,entry.getKey(),entry.getValue())));
            int seq=0;
            for (String line:new String(records,UTF_8).lines().toList()) {
                Obj record=object(parse(line.getBytes(UTF_8))), snapshot=record.child("snapshot");
                record.str("checkpoint_id");
                require(record.num("sequence")==++seq && record.is("snapshot_sha256",digest(snapshot))
                        && snapshot.is("project_id",project) && snapshot.is("sprint_id",sid));
            }
            require(seq==state.num("checkpoint_count"));
            artifacts(state,archive);
            if (state.is("legacy_status","active")) resume(state,archive);
            else {
                check(Set.of("completed","blocked","failed").contains(state.str("legacy_status"))
                        && state.list("active_assignment_ids").isEmpty() && state.list("native_attempts").isEmpty()
                        && archive.rows("recovery_records").stream().noneMatch(r->r.is("status","pending"))
                        && archive.rows("import_attempts").stream().noneMatch(r->r.is("status","running")),
                        409,"CUTOVER_NEEDS_LEGACY_RECOVERY");
                intake.sprints().put(sid,obj("sprint_id",sid,"status","archived","legacy_status",state.str("legacy_status"),
                        "identity",archive.child("identity").select("repository_id","project_id","commit","manifest_path","manifest_sha256"),
                        "assignments",obj(),"blockers",List.of(),"checkpoint_count",seq));
            }
            files.with(v,intake.tx().install(projected),a,intake.tx().install(legacy),c,intake.tx().install(records));
            count++;
        }
        root.put("cutover",obj("manifest_sha256",fingerprint,"files",files));
        return obj("imported",count,"replay",false,"manifest_sha256",fingerprint);
    }
}
