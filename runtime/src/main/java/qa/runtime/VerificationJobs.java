package qa.runtime;

import java.util.*;
import static qa.protocol.Json.*;
import qa.git.Git;

/** Deterministic, operator-defined integration checks. Do not execute repository code.
 * Snapshot under lock, verify independently, then compare with the live gate. */
record VerificationJobs(Authority authority,Obj rules) {
    record Job(String sid,String id,String epoch,String commit,String artifact,Obj files,byte[] input) {}
    static boolean configured(Policy policy,Obj sprint,Obj gate) {
        if (!policy.config().containsKey("verification_jobs")) return false;
        Obj rules=policy.config().child("verification_jobs");
        if (!rules.containsKey(gate.str("node_id"))) return false;
        Obj rule=rules.child(gate.str("node_id"));
        return rule.is("repository_id",sprint.child("identity").str("repository_id"))
                && rule.is("source_commit",sprint.child("identity").str("commit"));
    }
    static Obj evaluate(Job job) throws Exception {
        Obj checked=obj();
        check(!job.files.isEmpty() && job.files.size()<=64,400,"INVALID_VERIFICATION_POLICY");
        try (Git git=new Git()) {
            check(sha(job.input).equals(job.artifact),409,"INTEGRATION_ARTIFACT_MISMATCH");
            git.load(job.input,job.commit,true);
            for (String path:job.files.keySet()) {
                String hash=sha(git.blob(job.commit,path));
                check(job.files.is(path,hash),409,"INTEGRATION_FILE_MISMATCH");
                checked.put(path,hash);
            }
        }
        return obj("commit",job.commit,"artifact",job.artifact,"evidence_sha256",
                digest(List.of("git-files-v1",job.sid,job.id,job.commit,job.artifact,checked)));
    }
    private Job next(Authority.Tx tx) throws Exception {
        for (Obj s:tx.state.child("sprints").records()) if (s.is("status","active")) {
            for (Obj a:s.child("assignments").records()) {
                if (!a.is("kind","integration") || !a.is("status","verification_pending")) continue;
                String target=a.str("node_id");
                if (!rules.containsKey(target)) continue;
                Obj rule=rules.child(target);
                if (!rule.is("repository_id",s.child("identity").str("repository_id"))
                        || !rule.is("source_commit",s.child("identity").str("commit"))
                        || a.is("failed_policy",digest(rule))) continue;
                return new Job(s.str("sprint_id"),a.str("assignment_id"),tx.state.str("epoch"),
                        a.str("result_commit"),a.str("artifact"),rule.child("files"),tx.read(a.str("artifact")));
            }
        }
        return null;
    }
    void once() throws Exception {
        Job job=authority.run(this::next);
        if (job==null) return;
        Obj proof;
        try { proof=evaluate(job); }
        catch (Fault invalid) {
            if (!invalid.getMessage().equals("INTEGRATION_FILE_MISMATCH")) throw invalid;
            proof=null;
        }
        final Obj result=proof;
        authority.run(tx->{
            if (!tx.state.is("epoch",job.epoch)) return null;
            var flow=new Workflow(tx,tx.state.child("sprints").child(job.sid));
            Obj gate=flow.assignments().child(job.id);
            if (!flow.s().is("status","active") || !gate.is("status","verification_pending")
                    || !gate.is("artifact",job.artifact) || !gate.is("result_commit",job.commit)) return null;
            if (result!=null) {
                gate.remove("failed_policy");
                flow.verifyIntegration(gate,result);
            }
            else {
                gate.put("failed_policy",digest(rules.child(gate.str("node_id"))));
                flow.event("INTEGRATION_FILE_MISMATCH",job.id);
            }
            return null;
        });
    }
    void loop() {
        while (!Thread.currentThread().isInterrupted()) {
            try { Thread.sleep(3000); once(); }
            catch (InterruptedException stop) { return; }
            catch (Exception error) { System.err.println("Integration verification unavailable"); }
        }
    }
}
