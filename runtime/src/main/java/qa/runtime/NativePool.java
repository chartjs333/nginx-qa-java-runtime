package qa.runtime;

import java.util.*;
import static qa.protocol.Json.*;
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static qa.runtime.AgentProtocol.Binding;

/** V1 C++ pool IPC. Only operator-authored limits and job names enter a prepare frame.
 * The C++ authority retains ownership of placement, process trees and reconciliation. */
record NativePool(Obj cfg,Authority.Tx tx) {
    private static final Set<String> TERMINAL=Set.of("completed","failed","stopped");
    private static final Set<String> OPS=Set.of("prepare","launch","stop","status","collect");
    // An exact, operator-approved mapping replaces a legacy process definition.
    // No executable, argument or environment value is passed to the C++ worker.
    static String mapping(Obj graph,Obj node,Obj job) {
        Obj workspace=node.child("workspace");
        if (!workspace.containsKey("process")) return ".";
        Obj spec=workspace.child("process");
        String cwd=spec.str("cwd");
        check(job.is("process_sha256",digest(List.of(spec,graph.getOrDefault("process_policy",obj()))))
                && !spec.list("command").isEmpty()
                && spec.list("command").stream().allMatch(v->v instanceof String)
                && spec.child("environment").isEmpty()
                && (cwd.equals(".") || (cwd.matches("[A-Za-z0-9_][A-Za-z0-9_/.-]{0,126}") && !cwd.contains("..")
                        && !cwd.contains("/.") && !cwd.contains("//") && !cwd.endsWith("/"))),
                422,"NATIVE_JOB_MAPPING_CONFLICT");
        return cwd;
    }
    static String spec(Obj job,Binding b,String generation) {
        Obj a=b.task(), s=b.sprint();
        String branch=a.get("branch")==null?"native-read-"+hash(b.id()).substring(0,24):a.str("branch");
        String name=job.str("job"), health=job.str("health_path");
        check(name.matches("[a-zA-Z0-9_-]{1,96}") && health.matches("/(?!/)[a-zA-Z0-9/_.~-]{0,127}")
                && branch.matches("[a-zA-Z0-9_/.-]{1,128}"),400,"INVALID_NATIVE_POLICY");
        List<String> fields=new ArrayList<>(List.of(generation,s.str("project_id"),s.str("sprint_id"),
                b.id(),"native-"+hash(generation).substring(0,40),name));
        for (String key:List.of("cpu_percent","memory_bytes","process_count","wall_time_seconds","max_attempts","port"))
            fields.add(Long.toString(job.num(key)));
        fields.addAll(List.of(health,Long.toString(job.num("startup_seconds")),Long.toString(job.num("backoff_seconds")),
                a.str("artifact"),a.str("initial_head_commit"),branch,mapping(b.workflow().graph(),b.workflow().node(a.str("node_id")),job)));
        return String.join(" ",fields);
    }
    private Obj request(String command) throws Exception {
        try (SocketChannel socket=SocketChannel.open(StandardProtocolFamily.UNIX)) {
            var call=new FutureTask<Obj>(()->{
                socket.connect(UnixDomainSocketAddress.of(cfg.str("socket")));
                ByteBuffer out=US_ASCII.encode(command+"\n");
                while (out.hasRemaining()) socket.write(out);
                ByteBuffer in=ByteBuffer.allocate(65536);
                while (in.hasRemaining()) {
                    int n=socket.read(in);
                    check(n>=0,503,"NATIVE_FRAME_TRUNCATED");
                    if (in.position()>0 && in.get(in.position()-1)=='\n')
                        return object(parse(Arrays.copyOf(in.array(),in.position())));
                }
                throw new Fault(503,"NATIVE_FRAME_LIMIT");
            });
            Thread.startVirtualThread(call);
            Obj reply=call.get(15,TimeUnit.SECONDS);
            check(reply.is("ok",true),409,"NATIVE_POOL_REJECTED");
            return reply;
        } catch (IOException | TimeoutException | ExecutionException e) {
            throw new Fault(503,"NATIVE_OUTCOME_UNKNOWN");
        }
    }
    private void export(Obj a) throws Exception {
        String key=a.str("artifact");
        Path root=Path.of(cfg.str("artifacts")).toRealPath(), target=root.resolve(key+".bundle");
        if (!Files.exists(target,LinkOption.NOFOLLOW_LINKS)) {
            Path temp=Files.createTempFile(root,".stage-",null);
            try {
                Files.write(temp,tx.read(key));
                if (cfg.is("share_group",true)) {
                    check(Files.getAttribute(root,"unix:gid").equals(Files.getAttribute(temp,"unix:gid")),
                            409,"ARTIFACT_GROUP_MISMATCH");
                    Files.setPosixFilePermissions(temp,java.nio.file.attribute.PosixFilePermissions.fromString("rw-r-----"));
                }
                Files.move(temp,target,StandardCopyOption.ATOMIC_MOVE);
            } finally { Files.deleteIfExists(temp); }
        }
        check(Files.isRegularFile(target,LinkOption.NOFOLLOW_LINKS) && Files.size(target)<=Authority.BUNDLE_LIMIT
                && sha(Files.readAllBytes(target)).equals(key),409,"NATIVE_ARTIFACT_MISMATCH");
    }
    /** Each poll commits one phase at a time. After a lost launch response
     * query the pool for the same generation before deciding what to do. */
    static void reconcile(Policy policy,Authority authority,Cluster cluster) throws Exception {
        Obj pool=policy.config().child("pool");
        List<String> due=authority.run(tx->{
            List<String> ids=new ArrayList<>();
            for (Obj s:tx.state.child("sprints").records()) if (s.is("status","active"))
                for (Obj a:s.child("assignments").records()) {
                    if (!a.is("kind","assignment") || !a.is("status","active") || a.containsKey("staged")) continue;
                    if (pool.child("jobs").containsKey(a.str("node_id"))
                            && pool.child("jobs").child(a.str("node_id")).is("auto",true)) ids.add(a.str("assignment_id"));
                }
            return ids;
        });
        for (String id:due) try {
            authority.run(tx->{
                Binding b=new AgentProtocol(policy,tx,"").find(id);
                Obj a=b.task();
                if ((cluster!=null && !cluster.owns(tx,a)) || !b.authorized() || a.containsKey("staged")) return null;
                var poolClient=new NativePool(pool,tx);
                if (!a.containsKey("attempt")) return poolClient.operate(b,"prepare");
                String phase=a.child("attempt").str("phase");
                if (phase.equals("completed")) return poolClient.operate(b,"collect");
                if (TERMINAL.contains(phase)) return null;
                Obj status=poolClient.operate(b,"status");
                if (status.is("phase","prepared")) return poolClient.operate(b,"launch");
                return status;
            });
        } catch (Fault failure) {
            System.err.println("Native reconcile "+id+" "+failure.getMessage());
        }
    }
    Obj operate(Binding b,String op) throws Exception {
        Obj a=b.task();
        check(OPS.contains(op) && a.is("kind","assignment") && b.authorized(),409,"NATIVE_NOT_AUTHORIZED");
        check(cfg.child("jobs").containsKey(a.str("node_id")),409,"NATIVE_JOB_NOT_ALLOWED");
        Obj job=cfg.child("jobs").child(a.str("node_id"));
        check(!a.containsKey("pinned_native_job") || a.is("pinned_native_job",digest(job)),409,"NATIVE_POLICY_CHANGED");
        List<String> identity=new ArrayList<>(List.of(tx.state.str("authority"),tx.state.str("epoch"),
                b.workflow().sid(),b.id(),a.str("artifact")));
        if (a.containsKey("placement") && a.child("placement").containsKey("lease_id"))
            identity.add(a.child("placement").str("lease_id"));
        String gen="v3-"+digest(identity).substring(0,48);
        String wire=spec(job,b,gen);
        if (!a.containsKey("attempt")) {
            check(op.equals("prepare") && !a.containsKey("staged"),409,"NATIVE_PREPARE_REQUIRED");
            export(a);
            if (a.containsKey("placement")) a.child("placement").put("relocatable",job.is("relocatable",true));
            a.put("attempt",obj("generation",gen,"spec_sha256",hash(wire),"phase","ready"));
        }
        Obj attempt=a.child("attempt");
        check(attempt.is("generation",gen) && attempt.is("spec_sha256",hash(wire)),409,"NATIVE_POLICY_CHANGED");
        if (op.equals("launch")) check(attempt.is("phase","prepared"),409,"NATIVE_NOT_PREPARED");
        String command=switch(op) {
            case "prepare" -> "prepare "+wire;
            case "collect" -> "status "+gen;
            default -> op+" "+gen;
        };
        Obj reply=request(command);
        check(reply.is("generation",gen) && reply.is("project",b.sprint().str("project_id"))
                && reply.is("sprint",b.workflow().sid()) && reply.is("assignment",b.id())
                && reply.is("artifact",a.str("artifact")) && reply.is("git_head",a.str("initial_head_commit"))
                && reply.is("job",job.str("job")),409,"NATIVE_RECEIPT_MISMATCH");
        check(!TERMINAL.contains(attempt.str("phase")) || attempt.is("phase",reply.str("phase")),409,"NATIVE_PHASE_CONFLICT");
        attempt.with("phase",reply.str("phase"),"snapshot",reply);
        if (op.equals("collect")) {
            check(attempt.is("phase","completed"),409,"NATIVE_NOT_COMPLETED");
            Path path=Path.of(cfg.str("results")).toRealPath().resolve(gen+".bundle");
            check(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) && Files.size(path)<=Authority.BUNDLE_LIMIT,409,"NATIVE_RESULT_MISSING");
            try (var in=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) {
                return b.workflow().stage(a,in.readNBytes(Authority.BUNDLE_LIMIT+1));
            }
        }
        return reply;
    }
}
