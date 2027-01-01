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
    private static Set<String> keys(Obj object,String collection,String key) {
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
        // Supported only at the boundary immediately following fresh intake.
        check(archive.num("graph_revision")==1 && archive.rows("graph_revisions").size()==1
                && archive.child("workflow").list("transition_tokens").isEmpty() && archive.get("scope_control")==null
                && archive.list("processes").isEmpty() && archive.list("port_leases").isEmpty()
                && state.list("native_attempts").isEmpty(),409,"CUTOVER_NEEDS_LEGACY_RECOVERY");
        for (String field:List.of("result_receipts","review_assignments","reviews","reworks","integrations","repairs",
                "coordinator_contexts","recovery_records","transition_journal","blocker_observations"))
            check(archive.list(field).isEmpty(),409,"CUTOVER_NEEDS_LEGACY_RECOVERY");
        Obj identity=archive.child("identity");
        String sid=state.str("sprint_id"), head=identity.str("commit");
        Obj activation=archive.rows("graph_revisions").getFirst();
        require(activation.is("source","activation") && activation.is("artifact_source_commit",head)
                && activation.is("definition_sha256",digest(activation.child("definition"))));
        String ref=activation.child("definition").child("git").str("source_ref");
        Obj request=identity.select("repository_id","manifest_path").with("ref",ref,"idempotency_key","cutover-"+sid);
        Obj row=intake.stage(request);
        require(row.is("source_commit",head) && intake.request(row.str("id")).child("graph").equals(activation.child("definition")));
        Obj response=intake.activate(row.str("id"));
        require(response.is("sprint_id",sid));
        Obj active=intake.sprint(sid).child("assignments");
        require(active.keySet().equals(keys(state,"assignments","assignment_id"))
                && active.keySet().equals(new HashSet<>(state.list("active_assignment_ids")))
                && active.keySet().equals(new HashSet<>(archive.list("active_assignment_ids"))));
        for (Obj a:state.rows("assignments")) {
            String id=a.str("assignment_id");
            Obj current=active.child(id);
            require(a.is("status","active") && a.is("migration_state","awaiting_job")
                    && a.is("node_id",current.str("node_id")) && a.is("occurrence_id",current.str("occurrence_id"))
                    && a.is("initial_head_commit",head) && a.is("source_commit",head));
            Obj workspace=state.rows("workspaces").stream().filter(w->w.is("assignment_id",id)).findFirst().orElseThrow();
            require(workspace.is("head",head) && workspace.is("legacy_branch",current.get("branch"))
                    && workspace.is("workspace_id",a.str("workspace_id")));
            current.with("artifact",workspace.str("artifact"),"workspace_id",a.str("workspace_id"));
        }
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
