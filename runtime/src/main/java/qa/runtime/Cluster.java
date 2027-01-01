package qa.runtime;

import java.util.*;
import static qa.protocol.Json.*;
import java.util.concurrent.locks.LockSupport;
import java.net.*;
import java.io.*;
import static java.nio.charset.StandardCharsets.US_ASCII;

/** Node registration and scheduler lease, serialized by the project's PostgreSQL row.
 * Losing leadership never transfers a running physical process to another host. */
final class Cluster {
    private final String node, boot=UUID.randomUUID().toString();
    private final Policy policy;
    private final Authority db;
    private final Obj cfg;
    private volatile Thread scheduler;
    static final long TTL=20000;
    Cluster(Policy policy, Authority db) {
        this.policy=policy; this.db=db; this.cfg=policy.config().child("cluster");
        node=cfg.opt("node",System.getenv("QA_NODE"));
        check(policy.config().containsKey("jdbc") && node!=null && node.matches("[A-Za-z0-9_.-]{1,96}"),400,"CLUSTER_REQUIRES_DATABASE_AND_NODE");
    }
    static Obj state(Authority.Tx tx) {
        tx.state.putIfAbsent("cluster",obj("members",obj(),"epoch",0L,"expires",0L));
        return tx.state.child("cluster");
    }
    static boolean beat(Obj cluster,String node,String boot,long now,Obj jobs) {
        Obj nodes=cluster.child("members");
        if (nodes.containsKey(node)) {
            Obj prior=nodes.child(node);
            check(prior.is("boot",boot) || prior.num("expires")<=now,409,"NODE_INCARNATION_CONFLICT");
            if (prior.is("retired",true)) return false;
        }
        nodes.put(node,obj("boot",boot,"expires",now+TTL,"jobs",jobs));
        if (cluster.num("expires")<=now) {
            cluster.with("leader",node,"boot",boot,"epoch",cluster.num("epoch")+1);
        }
        boolean leader=cluster.is("leader",node) && cluster.is("boot",boot);
        if (leader) cluster.put("expires",now+TTL);
        return leader;
    }
    boolean live(Authority.Tx tx) {
        Obj members=state(tx).child("members");
        if (!members.containsKey(node)) return false;
        Obj m=members.child(node);
        return m.is("boot",boot) && !m.is("retired",true) && m.num("expires")>tx.now;
    }
    // The database lease fences acceptance of an old physical result. Only
    // explicitly replayable jobs without external effects may be relocated.
    static boolean expire(Obj nodes,Obj task,long now) {
        if (!task.containsKey("attempt")) return false;
        if (!task.containsKey("placement") || task.containsKey("staged")) return false;
        Obj place=task.child("placement"), attempt=task.child("attempt");
        if (!place.is("relocatable",true) || Set.of("stopped","failed","completed").contains(attempt.str("phase"))) return false;
        Obj member=(Obj)nodes.get(place.str("owner"));
        if (member!=null && member.is("boot",place.str("boot")) && member.num("expires")>now && !member.is("retired",true)) return false;
        task.putIfAbsent("fenced_attempts",new ArrayList<>());
        task.list("fenced_attempts").add(obj("placement",place.copy(),"attempt",attempt.copy(),"at",now));
        if (task.list("fenced_attempts").size()>=3) {
            attempt.with("phase","failed","reason","CLUSTER_EXECUTION_LEASE_LOST");
        } else {
            task.remove("attempt");
            task.remove("placement");
            task.put("required_job",place.str("job"));
        }
        return true;
    }
    private void tick(Authority.Tx tx) {
        Obj cluster=state(tx), jobs=obj();
        if (policy.config().containsKey("pool")) {
            Obj available=policy.config().child("pool").child("jobs");
            for (String id:available.keySet()) if (available.child(id).is("auto",true)) jobs.put(id,digest(available.child(id)));
        }
        if (!beat(cluster,node,boot,tx.now,jobs)) return;
        Obj nodes=cluster.child("members");
        for (Obj s:tx.state.child("sprints").records()) if (s.is("status","active")) {
            for (Obj a:s.child("assignments").records()) {
                if (!a.is("kind","assignment") || !a.is("status","active") || a.containsKey("staged")) continue;
                if (expire(nodes,a,tx.now)) new Workflow(tx,s).event("LEASE_FENCED",a.str("assignment_id"));
                if (a.containsKey("attempt")) continue;
                String target=a.str("node_id");
                List<String> eligible=nodes.keySet().stream().filter(id->{
                    Obj m=nodes.child(id);
                    return !m.is("retired",true) && m.num("expires")>tx.now && m.child("jobs").containsKey(target)
                            && (!a.containsKey("required_job") || a.is("required_job",m.child("jobs").str(target)));
                }).sorted().toList();
                if (eligible.isEmpty()) continue;
                String owner=eligible.get(Math.floorMod(a.str("assignment_id").hashCode(),eligible.size()));
                Obj m=nodes.child(owner);
                a.put("placement",obj("owner",owner,"boot",m.str("boot"),"epoch",cluster.num("epoch"),
                        "job",m.child("jobs").str(target),"lease_id",UUID.randomUUID().toString()));
            }
        }
    }
    boolean owns(Authority.Tx tx,Obj a) {
        if (!live(tx) || !a.containsKey("placement")) return false;
        Obj place=a.child("placement");
        return place.is("owner",node) && place.is("boot",boot)
                && place.is("job",digest(policy.config().child("pool").child("jobs").child(a.str("node_id"))));
    }
    Obj adopt(Authority.Tx tx,Obj body) throws Exception {
        body.only("assignment_id","previous_boot","generation");
        check(live(tx) && policy.config().containsKey("pool"),409,"NODE_UNAVAILABLE");
        var binding=new AgentProtocol(policy,tx,"").find(body.str("assignment_id"));
        Obj task=binding.task();
        check(binding.authorized() && task.containsKey("placement") && task.containsKey("attempt")
                && !task.containsKey("staged"),409,"MISSING_PLACEMENT");
        Obj place=task.child("placement"), attempt=task.child("attempt"), pool=policy.config().child("pool");
        check(place.is("owner",node) && place.is("boot",body.str("previous_boot")) && !place.is("boot",boot)
                && place.is("job",digest(pool.child("jobs").child(task.str("node_id"))))
                && attempt.is("generation",body.str("generation")) && !attempt.containsKey("reason"),409,"STALE_PLACEMENT");
        // Verify the original physical job against the local Unix socket before
        // restoring control. A missing pool or a different spec must abort.
        Obj result=new NativePool(pool,tx).operate(binding,"status");
        place.put("boot",boot);
        binding.workflow().event("PLACEMENT_ADOPTED",binding.id());
        return result.select("phase","generation","assignment");
    }
    Obj retire(Authority.Tx tx,Obj body) {
        Obj cluster=state(tx);
        String target=body.str("node");
        Obj member=cluster.child("members").child(target);
        check(member.is("boot",body.str("boot")),409,"STALE_NODE");
        for (Obj s:tx.state.child("sprints").records()) for (Obj a:s.child("assignments").records())
            if (a.containsKey("placement") && a.child("placement").is("owner",target) && a.containsKey("attempt"))
                check(Set.of("stopped","failed","completed").contains(a.child("attempt").str("phase")),409,"LIVE_NATIVE_ATTEMPT");
        member.with("retired",true,"expires",0L);
        if (cluster.is("leader",target)) cluster.put("expires",0L);
        return obj("retired",true);
    }
    void loop() {
        scheduler=Thread.currentThread();
        while (!scheduler.isInterrupted()) {
            try {
                db.run(tx->{tick(tx); return null;});
                if (policy.config().containsKey("pool")) NativePool.reconcile(policy,db,this);
            } catch (InterruptedException e) { return; }
            catch (Exception e) { System.err.println("Cluster poll unavailable"); }
            LockSupport.parkNanos(3_000_000_000L);
        }
    }
    // Redis is an optional latency optimization. Never parse messages as commands.
    void listen() {
        if (!cfg.containsKey("redis_host")) return;
        while (!Thread.currentThread().isInterrupted()) {
            try (var socket=new Socket()) {
                socket.connect(new InetSocketAddress(cfg.str("redis_host"),6379),2000);
                socket.setSoTimeout(10000);
                socket.getOutputStream().write(("SUBSCRIBE qa-v3-"+policy.project()+"\r\n").getBytes(US_ASCII));
                byte[] frame=new byte[2048];
                while (!Thread.currentThread().isInterrupted() && socket.getInputStream().read(frame)>0) {
                    LockSupport.unpark(scheduler);
                    Thread.sleep(500);
                }
            } catch (IOException e) { LockSupport.parkNanos(3_000_000_000L); }
            catch (InterruptedException stop) { return; }
        }
    }
}
