package qa.runtime;

import java.util.*;
import static qa.protocol.Json.*;
import qa.git.Git;

/** Import authored instructions only. Legacy role tokens, dispatches and
 * acknowledgement records are never installed as live capabilities. */
final class LegacyScopes {
    private static void require(boolean condition) { check(condition,409,"CUTOVER_SCOPE_CONFLICT"); }
    private static Obj core(Obj effective) {
        Obj value=effective.select("profile","tasks");
        require(value.size()==2 && (value.get("profile")==null || value.get("profile") instanceof String));
        for (Obj task:value.rows("tasks")) task.str("message");
        Git.screen(encode(value));
        return value;
    }
    static void restore(Workflow flow,Obj control) {
        require(control.num("schema_version")==1 || control.num("schema_version")==2);
        if (control.get("active_amendment_id")==null) {
            require(control.list("amendments").isEmpty() && control.child("assignment_bindings").isEmpty());
            return;
        }
        Obj active=Cutover.single(control,"amendments","amendment_id",control.str("active_amendment_id"));
        require(active.num("effective_revision")==control.num("effective_revision")
                && active.equals(control.rows("amendments").getLast()));
        Obj rules=active.select("amendment_id","effective_revision");
        for (String section:List.of("node_overrides","reviewer_overrides")) {
            Obj permitted=obj();
            if (active.containsKey(section)) for (String key:active.child(section).keySet()) {
                Obj rule=active.child(section).child(key);
                Obj actor=section.equals("node_overrides")?flow.node(key).child("agent"):
                        Cutover.single(flow.execution(),"reviewers","id",key);
                require(rule.is("agent_id",actor.str("id")) && rule.is("agent_phone",actor.str("phone")));
                permitted.put(key,core(rule.child("effective")));
            }
            rules.put(section,permitted);
        }
        flow.s().put("scope_rules",rules);
        Obj bindings=control.child("assignment_bindings");
        for (Obj a:flow.assignments().records()) {
            if (!a.is("status","active") && !a.is("status","reviews_pending")) continue;
            String id=a.str("assignment_id");
            bind(flow,a);
            if (!bindings.containsKey(id)) {
                require(!a.containsKey("scope"));
                continue;
            }
            Obj b=bindings.child(id), ctx=b.child("scope_context"), effective=core(b.child("effective"));
            require(b.is("assignment_id",id) && b.is("agent_phone",a.str("phone"))
                    && b.is("agent_id",new AgentProtocol.Binding(flow,a).actor().str("id"))
                    && b.is("effective_core",effective) && b.is("effective_scope_sha256",digest(effective))
                    && b.is("scope_context_sha256",digest(ctx)) && ctx.is("assignment_id",id)
                    && ctx.is("agent_id",b.str("agent_id")) && ctx.is("amendment_id",b.str("amendment_id"))
                    && ctx.is("effective_scope_sha256",digest(effective)) && ctx.is("ack_required",true)
                    && ctx.num("effective_revision")==b.num("effective_revision"));
            Obj amendment=Cutover.single(control,"amendments","amendment_id",b.str("amendment_id"));
            require(amendment.num("effective_revision")==b.num("effective_revision"));
            if (a.containsKey("scope")) require(a.child("scope").is("effective",effective)
                    && b.is("amendment_id",active.str("amendment_id")));
            Obj scope=b.select("assignment_id","amendment_id","effective_revision","scope_context","effective_core","effective_scope_sha256");
            a.put("scope",scope.with("issued",core(b.child("issued")),"effective",effective,
                    "project_id",flow.s().str("project_id"),"instruction_precedence","effective_scope_supersedes_conflicting_issued_scope"));
        }
        flow.event("SCOPE_RESTORED",active.str("amendment_id"));
    }
    static void bind(Workflow flow,Obj a) {
        if (!flow.s().containsKey("scope_rules")) return;
        Obj rules=flow.s().child("scope_rules");
        boolean reviewer=a.is("kind","review");
        Obj set=rules.child(reviewer?"reviewer_overrides":"node_overrides");
        String target=a.str(reviewer?"reviewer_id":"node_id");
        if (!set.containsKey(target)) return;
        Obj effective=set.child(target).copy(), issued=new AgentProtocol.Binding(flow,a).issued();
        Obj ctx=rules.select("amendment_id","effective_revision").with("assignment_id",a.str("assignment_id"),
                "effective_sha256",digest(effective));
        a.put("scope",ctx.select("amendment_id","effective_revision","assignment_id").with("issued",issued,
                "effective",effective,"scope_context",ctx,"project_id",flow.s().str("project_id"),
                "instruction_precedence","effective_scope_supersedes_conflicting_issued_scope"));
    }
}
