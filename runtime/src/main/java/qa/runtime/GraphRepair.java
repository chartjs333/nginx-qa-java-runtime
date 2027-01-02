package qa.runtime;
import qa.git.Git;

import java.util.*;
import static qa.protocol.Json.*;
import static qa.runtime.Intake.valid;

/** Only future nodes are editable. Keep old definitions for replay and pin
 * existing assignments, emitted transitions and in-flight integrations. */
record GraphRepair(Intake intake,Obj s) {
    Obj apply(Obj body) throws Exception {
        body.only("expected_revision","repair_source_commit","idempotency_key","patch");
        long rev=body.num("expected_revision");
        String head=body.str("repair_source_commit"), key=body.str("idempotency_key");
        Obj patch=body.child("patch").only("future_nodes","remove_future_node_ids","profiles","prompts",
                "reviewer_metadata","coordinator_routing","checksum_metadata");
        valid(!patch.isEmpty() && rev>=1 && key.length()<=200);
        Git.screen(encode(body));
        Obj repairs=s.child("repairs");
        String fingerprint=digest(body.select("expected_revision","repair_source_commit","patch").with("sprint_id",s.str("sprint_id")));
        if (repairs.containsKey(hash(key))) {
            Obj record=repairs.child(hash(key));
            check(record.is("fingerprint",fingerprint),409,"IDEMPOTENCY_KEY_CONFLICT");
            return record.child("response").copy().with("deduplicated",true);
        }
        check(s.is("status","active") && s.num("graph_revision")==rev,409,"GRAPH_REVISION_CONFLICT");
        check(s.child("identity").is("commit",head),409,"REPAIR_SOURCE_UNAVAILABLE");
        check(s.child("assignments").records().stream().noneMatch(a->a.is("status","waiting_human")),409,"HUMAN_DECISION_PENDING");
        Obj original=s.child("graph"), candidate=original.copy();
        Set<String> locked=new HashSet<>();
        locked.add(original.child("coordinator").str("node_id"));
        for (Obj a:s.child("assignments").records()) {
            check(!a.is("kind","integration") || a.is("status","completed"),409,"REPAIR_INTEGRATION_IN_PROGRESS");
            if (a.containsKey("node_id")) locked.add(a.str("node_id"));
        }
        for (Obj token:s.child("tokens").records()) locked.add(token.str("target_node_id"));
        Map<String,Obj> nodes=new LinkedHashMap<>();
        for (Obj node:candidate.rows("nodes")) nodes.put(node.str("id"),node);
        Set<String> changed=new HashSet<>();
        if (patch.containsKey("remove_future_node_ids")) for (Object raw:patch.list("remove_future_node_ids")) {
            valid(raw instanceof String && nodes.remove(raw)!=null);
            changed.add((String)raw);
        }
        if (patch.containsKey("future_nodes")) for (Obj node:patch.rows("future_nodes")) {
            valid(changed.add(node.str("id")));
            nodes.put(node.str("id"),node);
        }
        for (String field:List.of("prompts","profiles")) if (patch.containsKey(field)) {
            Obj map=patch.child(field);
            for (String id:map.keySet()) {
                valid(nodes.containsKey(id) && !nodes.get(id).is("type","terminal") && !changed.contains(id));
                Obj node=nodes.get(id);
                if (field.equals("profiles")) node.child("agent").put("profile",map.str(id));
                else {
                    Obj messages=map.child(id);
                    for (String task:messages.keySet()) {
                        Obj t=node.rows("tasks").stream().filter(x->x.is("task_id",task)).findFirst()
                                .orElseThrow(()->new Fault(400,"INVALID_TASK"));
                        t.put("message",messages.str(task));
                    }
                }
            }
        }
        for (Obj n:original.rows("nodes")) if (locked.contains(n.str("id")))
            check(n.equals(nodes.get(n.str("id"))),409,"REPAIR_IMMUTABLE_NODE");
        candidate.put("nodes",new ArrayList<>(nodes.values()));
        if (patch.containsKey("reviewer_metadata")) {
            List<Obj> originalPeers=original.child("execution").rows("reviewers"), peers=patch.rows("reviewer_metadata");
            valid(peers.size()==2);
            for (int i=0;i<2;i++) {
                Obj old=originalPeers.get(i), changedPeer=peers.get(i);
                for (String field:List.of("id","phone","git_branch"))
                    check(changedPeer.is(field,old.str(field)),409,"REVIEWER_IDENTITY_IMMUTABLE");
            }
            candidate.child("execution").put("reviewers",peers);
        }
        if (patch.containsKey("coordinator_routing")) {
            Obj route=patch.child("coordinator_routing").only("node_id","routes");
            check(route.is("node_id",original.child("coordinator").str("node_id")),409,"COORDINATOR_IMMUTABLE");
            candidate.put("coordinator",route);
        }
        if (patch.containsKey("checksum_metadata")) candidate.put("files",patch.list("checksum_metadata"));
        check(!candidate.equals(original),409,"EMPTY_REPAIR");
        try (var git=new Git()) {
            git.load(intake.tx().read(s.str("artifact")),head,true);
            intake.validate(git,candidate,s.str("remote"),original.child("git").str("source_ref"),head);
        }
        Obj response=obj("sprint_id",s.str("sprint_id"),"from_revision",rev,"graph_revision",rev+1,
                "repair_source_commit",head,"deduplicated",false);
        repairs.put(hash(key),obj("fingerprint",fingerprint,"previous",original,"patch",patch,"response",response));
        s.with("graph",candidate,"graph_revision",rev+1);
        new Workflow(intake.tx(),s).event("GRAPH_REPAIRED",fingerprint);
        return response;
    }
}
