package qa.runtime;

import java.time.*;
import java.util.*;
import static qa.protocol.Json.*;
import static qa.runtime.AgentProtocol.*;
import static qa.runtime.HumanTasks.*;

/** Project-local registry. No grant, phone or secret from AgentProtocol can log in here. */
final class Humans {
    final Authority.Tx tx;
    final Obj state,members,sessions,devices,invites;
    final HumanTasks tasks;
    static Obj state(Authority.Tx tx) {
        if (!tx.state.containsKey("humans")) tx.state.put("humans",obj("version",1,"members",obj(),"tasks",obj(),
            "sessions",obj(),"devices",obj(),"invitations",obj(),"keys",obj(),"outbox",obj(),"audit",new ArrayList<>()));
        return tx.state.child("humans");
    }
    Humans(Authority.Tx tx) {
        this.tx=tx;
        state=state(tx);
        members=state.child("members");
        sessions=state.child("sessions");
        devices=state.child("devices");
        invites=state.child("invitations");
        tasks=new HumanTasks(tx);
    }
    void audit(String event,String actor,String subject) {
        state.list("audit").add(obj("at",iso(tx.now),"event",event,"actor",actor,"subject",subject));
    }
    void bootstrap(Obj cfg,String environment) {
        if (state.containsKey("environment")) {
            check(state.is("environment",environment) && state.num("version")==1,409,"IDENTITY_ENVIRONMENT_MISMATCH");
            check(members.child("admin").is("email",cfg.str("admin_email")),409,"REGISTRY_ADMIN_MISMATCH");
            return;
        }
        state.put("environment",environment);
        add("admin",obj("email",cfg.str("admin_email"),"display_name","Administrator","roles",List.of("COORDINATOR"),
            "qualifications",List.of("administration"),"project_id",tx.state.str("project")),true);
    }
    Obj add(String id,Obj input,boolean admin) {
        check(!members.containsKey(id) && find(input.str("email"))==null,409,"ALREADY_REGISTERED");
        Obj m=input.select("email","display_name","roles","qualifications","project_id").with("agent_id",id,
            "phone","human-"+id,"active",true,"admin",admin,"settings",obj("language","ru","time_zone","UTC",
            "available",true,"sound",false,"channels",List.of("EMAIL","PUSH")));
        members.put(id,m);
        audit("ENROLLED",id,id);
        return m;
    }
    Obj find(String email) {
        return members.records().stream().filter(m->m.str("email").equalsIgnoreCase(email)).findFirst().orElse(null);
    }
    Obj invite(String admin,Obj body) {
        String email=body.str("email");
        check(body.is("project_id",tx.state.str("project")),403,"PROJECT_SCOPE");
        check(!state.is("environment","SYNTHETIC") || email.matches("[a-z0-9_-]+@example[.]invalid"),422,"DEMO_ONLY");
        check(find(email)==null,409,"ALREADY_REGISTERED");
        String key=hash(email.toLowerCase(Locale.ROOT));
        check(!invites.containsKey(key) || invites.child(key).num("expiry")<=tx.now,409,"ALREADY_INVITED");
        String code=random(),id=uid();
        long expiry=tx.now+900000;
        invites.put(key,obj("member",body,"expiry",expiry,"code_hash",hash(code),"id",id));
        HumanOutbox.invitation(tx,id,email,code,expiry);
        audit("INVITED",admin,id);
        return obj("invitation_id",id,"expires_at",iso(expiry));
    }
    Obj login(Obj input,boolean activate) {
        String email=input.str("email");
        if (activate) {
            String key=hash(email.toLowerCase(Locale.ROOT));
            check(invites.containsKey(key),401,"INVALID_INVITE");
            Obj invite=invites.child(key);
            check(invite.child("member").is("email",email) && invite.is("code_hash",hash(input.str("invitation_code"))),
                401,"INVALID_INVITE");
            check(tx.now<invite.num("expiry"),410,"INVITE_EXPIRED");
            add(uid(),invite.child("member"),false);
            invites.remove(key);
            HumanOutbox.cancel(tx,invite.str("id"));
        }
        Obj m=find(email);
        check(m!=null && m.is("active",true),401,"ACCESS_DENIED");
        return issue(m.str("agent_id"),input.str("installation_id"));
    }
    private Obj issue(String agent,String device) {
        String access=random(),refresh=random();
        long expiry=tx.now+900000;
        sessions.records().stream().filter(s->s.is("agent",agent) && s.is("device",device))
            .forEach(s->sessions.remove(s.str("access")));
        sessions.put(hash(access),obj("access",hash(access),"refresh",hash(refresh),"agent",agent,
            "device",device,"expires",expiry,"refresh_end",tx.now+86400000));
        return obj("access_token",access,"refresh_token",refresh,"agent_id",agent,"expires_at",iso(expiry));
    }
    private Obj refresh(Obj body) {
        String hash=hash(body.str("refresh_token"));
        var s=sessions.records().stream().filter(r->r.is("refresh",hash)).findFirst().orElse(null);
        check(s!=null && s.num("refresh_end")>tx.now && members.child(s.str("agent")).is("active",true),401,"INVALID_REFRESH");
        return issue(s.str("agent"),s.str("device"));
    }
    private void revoke(String id,String device) {
        devices.remove(id+"/"+device);
        sessions.records().stream().filter(s->s.is("agent",id) && s.is("device",device))
            .forEach(s->sessions.remove(s.str("access")));
        audit("DEVICE_REVOKED",id,device);
    }
    void disable(String actor,String id) {
        check(members.containsKey(id) && !members.child(id).is("admin",true),403,"ADMIN_PROTECTED");
        members.child(id).put("active",false);
        devices.keySet().removeIf(k->k.startsWith(id+"/"));
        sessions.records().stream().filter(s->s.is("agent",id)).forEach(s->sessions.remove(s.str("access")));
        for (Obj t:tasks.tasks.records()) if (open(t) && owner(t).equals(id)) tasks.replace(t,"REVOKED",null);
        audit("AGENT_REVOKED",actor,id);
    }
    Obj authenticate(String bearer) {
        Obj s=(Obj)sessions.get(hash(bearer));
        check(s!=null && tx.now<s.num("expires") && members.child(s.str("agent")).is("active",true),401,"INVALID_SESSION");
        return s;
    }
    Object dispatch(HumanWire.Route r,Obj body,String bearer,String key) throws Exception {
        String op=r.name();
        if (r.anonymous()) return switch(op) {
            case "capabilities" -> obj("api_versions",List.of("v1"),"contract_version",HumanWire.VERSION,
                "environment",state.str("environment"),"mfa_required",true);
            case "login","activate" -> login(body,op.equals("activate"));
            case "refresh" -> refresh(body);
            default -> throw new Fault(403,"DENIED");
        };
        Obj s=authenticate(bearer);
        if(op.equals("submitDecision")) check(!encode(body).contains(bearer),400,"CREDENTIAL_IN_DECISION");
        String id=s.str("agent"),device=s.str("device");
        Obj me=members.child(id),p=r.params();
        check(me.is("project_id",tx.state.str("project")) && (!r.admin() || me.is("admin",true)),403,"DENIED");
        if (r.admin() && !op.equals("agents")) audit(op,id,p.opt("assignment_id",p.opt("agent_id",id)));
        return switch(op) {
            case "logout" -> { revoke(id,device); yield null; }
            case "profile" -> me;
            case "settings" -> {
                try { ZoneId.of(body.str("time_zone")); } catch(DateTimeException e) { throw new Fault(422,"TIME_ZONE"); }
                me.put("settings",body);
                audit("SETTINGS",id,id);
                yield body;
            }
            case "devices" -> devices.records().stream().filter(d->d.is("owner",id))
                .map(d->d.select("installation_id","platform","registered_at")).toList();
            case "registerDevice" -> {
                check(p.is("installation_id",device),403,"WRONG_INSTALLATION");
                var d=obj("installation_id",device,"platform",body.str("platform"),"registered_at",iso(tx.now));
                devices.put(id+"/"+device,d.copy().with("owner",id,"push_token",body.str("push_token")));
                audit("DEVICE_REGISTERED",id,device);
                yield d;
            }
            case "revokeDevice" -> { revoke(id,p.str("installation_id")); yield null; }
            case "notifications" -> tasks.notices(me,devices.containsKey(id+"/"+device));
            case "invite" -> invite(id,body);
            case "agents" -> members.records();
            case "pendingAssignments" -> tasks.tasks.records().stream().filter(HumanTasks::open).map(t->t.child("card")).toList();
            case "disableAgent" -> { disable(id,p.str("agent_id")); yield null; }
            case "assign" -> tasks.assign(body);
            case "reassign" -> tasks.reassign(tasks.task(p.str("assignment_id")),body);
            case "cancel" -> {
                Obj t=tasks.task(p.str("assignment_id"));
                tasks.binding(t.child("card"),body);
                tasks.replace(t,"CANCELLED",null);
                yield null;
            }
            case "queue" -> tasks.tasks.records().stream().filter(t->owner(t).equals(id)).map(t->t.child("card")).toList();
            default -> tasks.handle(op,p,body,me,key);
        };
    }
}
