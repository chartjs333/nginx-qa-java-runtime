package qa.runtime;

import java.util.*;
import static qa.protocol.Json.*;
import qa.git.Git;
import static qa.runtime.Cutover.single;

/** Reconstruct settled transitions in decision order, including rejected
 * candidates. A missing bundle or non-reproducible token aborts the import. */
record LegacyTransitions(Workflow flow,Obj archive,Obj state) {
    private static void require(boolean ok) { check(ok,409,"LEGACY_TRANSITION_CONFLICT"); }
    private String artifact(String commit,String base,boolean readOnly) throws Exception {
        List<Obj> available=new ArrayList<>(state.rows("workspaces"));
        if (state.containsKey("result_artifacts")) available.addAll(state.rows("result_artifacts"));
        available.removeIf(row->row.get("artifact")==null);
        available.sort(Comparator.comparing(row->!row.is("head",commit)));
        for (Obj entry:available) {
            String hash=entry.str("artifact"), tip=entry.str("head");
            try (Git git=new Git()) {
                git.load(flow.tx().read(hash),tip,true);
                if (!commit.equals(tip)) {
                    try { git.ancestor(commit,tip); }
                    catch (Fault missing) {
                        if (!"GIT_REJECTED".equals(missing.getMessage())) throw missing;
                        continue;
                    }
                }
                require(!readOnly || base.equals(commit));
                git.ancestor(base,commit);
                return tip.equals(commit)?hash:flow.tx().install(git.exportAt(commit,tip));
            }
        }
        throw new Fault(409,"LEGACY_HISTORY_BUNDLE_REQUIRED");
    }
    private void prepare(Obj old,Obj assignment) throws Exception {
        String aid=old.str("assignment_id"), key=old.str("result_key"), commit=old.str("result_commit"), outcome=old.str("outcome");
        Obj source=flow.assignments().child(aid);
        String base=source.str("initial_head_commit");
        require(source.is("status","active") && source.is("occurrence_id",assignment.str("occurrence_id"))
                && source.is("node_id",assignment.str("node_id")) && assignment.is("initial_head_commit",base)
                && assignment.is("workspace_id",source.str("workspace_id")) && old.is("from_commit",base)
                && commit.matches("[a-f0-9]{40}") && flow.node(source.str("node_id")).child("transitions").containsKey(outcome)
                && key.equals("result-"+digest(List.of(aid,outcome,commit))));
        String hash=artifact(commit,base,source.get("branch")==null);
        Obj receipt=old.select("result_key","assignment_id","from_commit","result_commit","outcome","accepted_at","request_fingerprint")
                .with("artifact",hash);
        flow.receipts().put(key,receipt);
        source.with("status","reviews_pending","result_key",key);
        flow.reviewers(receipt);
    }
    static void validateAccepted(Obj tokens,String key,Obj journal) {
        List<Object> ids=journal.list("transition_token_ids");
        require(journal.is("disposition","accepted") && ids.size()==1 && ids.getFirst() instanceof String
                && tokens.containsKey(ids.getFirst()));
        Obj token=tokens.child((String)ids.getFirst());
        require(token.is("result_key",key));
        List<Object> targets=journal.list("target_occurrence_ids");
        if (token.is("status","consumed")) {
            require(journal.is("state","NEXT_ASSIGNMENT_ENQUEUED")
                    && targets.equals(List.of(token.str("consumed_by_occurrence_id"))));
        } else {
            require((token.is("status","available") || token.is("status","terminal"))
                    && journal.is("state","TRANSITION_COMMITTED") && targets.isEmpty());
        }
    }
    int replay() throws Exception {
        Obj sprint=flow.s();
        boolean routed=sprint.is("coordinated_rework",true);
        sprint.put("coordinated_rework",false);
        int count=0, rejected=0;
        Set<String> keys=new HashSet<>();
        for (Obj decision:archive.rows("reviews")) {
            String id=decision.str("assignment_id"), key=decision.str("result_key");
            Obj receipt=single(archive,"result_receipts","result_key",key);
            String aid=receipt.str("assignment_id");
            Obj assignment=single(state,"assignments","assignment_id",aid);
            if (assignment.is("status","reviews_pending")) continue;
            require(assignment.is("status","completed") && assignment.is("migration_state","historical"));
            if (keys.add(key)) prepare(receipt,assignment);
            Obj original=single(archive,"review_assignments","assignment_id",id);
            Obj task=flow.assignments().child(id);
            String vote=decision.str("decision");
            require(task.is("kind","review") && task.is("status","active") && task.is("result_key",key)
                    && original.is("status","decided") && original.is("decision",vote)
                    && original.is("reviewer_phone",task.str("phone")) && original.is("reviewer_id",task.str("reviewer_id"))
                    && original.is("source_assignment_id",aid) && original.is("result_key",key)
                    && original.is("result_commit",receipt.str("result_commit"))
                    && decision.is("source_assignment_id",aid) && decision.is("reviewer_id",task.str("reviewer_id"))
                    && decision.is("result_commit",receipt.str("result_commit")));
            flow.review(task,obj("assignment_id",id,"status",vote,"feedback",decision.getOrDefault("feedback","")));
            task.put("legacy_decision_sha256",digest(decision));
            if (vote.equals("REJECT")) rejected++;
            count++;
        }
        sprint.put("coordinated_rework",routed);
        require(archive.list("reworks").size()==rejected);
        for (String key:keys) {
            Obj receipt=flow.receipts().child(key), journal=single(archive,"transition_journal","result_key",key);
            require(journal.is("assignment_id",receipt.str("assignment_id")) && journal.is("result_commit",receipt.str("result_commit")));
            if (receipt.is("approved",true)) {
                validateAccepted(sprint.child("tokens"),key,journal);
            } else {
                require(journal.is("disposition","reworked") && flow.peers(key).stream().anyMatch(t->t.is("decision","REJECT")));
                Obj work=single(archive,"reworks","rework_id",journal.str("rework_id"));
                Obj successor=flow.assignments().child(work.str("new_assignment_id"));
                require(work.is("rejected_result_key",key) && successor.list("source_result_keys").equals(List.of(key))
                        && successor.num("rework_cycle")==work.num("rework_cycle"));
            }
        }
        Obj tokens=sprint.child("tokens");
        require(tokens.keySet().equals(Cutover.keys(archive.child("workflow"),"transition_tokens","token_id")));
        for (Obj old:archive.child("workflow").rows("transition_tokens")) {
            Obj token=tokens.child(old.str("token_id"));
            for (String field:List.of("status","source_node_id","source_occurrence_id","target_node_id","result_key","consumed_by_occurrence_id"))
                require(token.is(field,old.get(field)));
        }
        require(sprint.list("blockers").isEmpty());
        if (count>0) flow.event("TRANSITIONS_RESTORED",digest(archive.list("reviews")));
        return count;
    }
}
