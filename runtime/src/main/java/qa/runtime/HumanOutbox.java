package qa.runtime;

import java.util.*;
import java.util.concurrent.*;
import static qa.protocol.Json.*;
import static qa.runtime.HumanTasks.uid;

/** One durable event per channel. A short delivery lease never controls the human deadline. */
record HumanOutbox(Authority authority,HumanGateway gateway) {
    static Obj events(Authority.Tx tx) { return Humans.state(tx).child("outbox"); }
    static void add(Authority.Tx tx,String owner,String task,String channel,String phase,String deadline) {
        String id=hash(task+"/"+channel+"/"+phase);
        events(tx).putIfAbsent(id,obj("event_id",id,"owner",owner,"assignment_id",task,"channel",channel,
            "kind",phase,"deadline",deadline,"attempts",0,"next",tx.now));
    }
    static void invitation(Authority.Tx tx,String id,String email,String code,long expiry) {
        events(tx).put(id,obj("event_id",id,"assignment_id",id,"email",email,"invitation_code",code,
            "kind","INVITATION","channel","EMAIL","expiry",expiry,"attempts",0,"next",tx.now));
    }
    static void cancel(Authority.Tx tx,String task) {
        events(tx).values().removeIf(row->object(row).is("assignment_id",task));
    }
    static List<Obj> claim(Authority.Tx tx) {
        Humans h=new Humans(tx);
        h.tasks.tick();
        h.sessions.values().removeIf(v->object(v).num("refresh_end")<=tx.now);
        h.invites.values().removeIf(v->object(v).num("expiry")<=tx.now);
        List<Obj> batch=new ArrayList<>();
        for(Obj e:events(tx).records()) {
            if (batch.size()>=16) break;
            if (e.num("next")>tx.now) continue;
            Obj message=e.select("event_id","channel","kind","deadline");
            if (e.is("kind","INVITATION")) {
                if(e.num("expiry")<=tx.now){ events(tx).remove(e.str("event_id")); continue; }
                message.with("email",e.str("email"),"invitation_code",e.str("invitation_code"));
            } else {
                Obj m=h.members.child(e.str("owner"));
                Obj t=h.tasks.task(e.str("assignment_id"));
                if (!t.child("card").is("status","ASSIGNED") || !m.is("active",true) || !m.child("settings").list("channels").contains(e.str("channel"))) {
                    events(tx).remove(e.str("event_id"));continue;
                }
                message.put("link","/tasks/"+e.str("assignment_id"));
                if (e.is("channel","PUSH")) {
                    var tokens=h.devices.records().stream().filter(d->d.is("owner",m.str("agent_id")))
                        .map(d->d.select("platform","push_token")).toList();
                    if (tokens.isEmpty()) continue;
                    message.put("devices",tokens);
                } else message.put("email",m.str("email"));
            }
            String lease=uid();
            e.with("lease",lease,"next",tx.now+60000,"attempts",e.num("attempts")+1);
            batch.add(obj("lease",lease,"message",message));
        }
        return batch;
    }
    static void settle(Authority.Tx tx,Obj item,boolean delivered) {
        String id=item.child("message").str("event_id");
        Obj e=(Obj)events(tx).get(id);
        if(e==null || !e.is("lease",item.str("lease")))return;
        if(delivered || e.num("attempts")>=6) {
            Humans.state(tx).list("audit").add(obj("event",delivered?"NOTIFIED":"NOTIFICATION_FAILED",
                "event_id",id,"channel",e.str("channel"),"at",AgentProtocol.iso(tx.now)));
            events(tx).remove(id);
        } else e.put("next",tx.now+(1000L<<e.num("attempts")));
    }
    void drain() throws Exception {
        var batch=authority.run(HumanOutbox::claim);
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            for(Obj item:batch) pool.submit(()->{
                boolean ok=false;
                try { gateway.send(item.child("message")); ok=true; }
                catch(Exception unavailable) { /* retry via persisted lease */ }
                boolean outcome=ok;
                authority.run(tx->{settle(tx,item,outcome);return null;});
                return null;
            });
        }
    }
}
