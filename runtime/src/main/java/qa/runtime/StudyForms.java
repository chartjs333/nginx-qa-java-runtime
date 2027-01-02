package qa.runtime;

import java.util.*;
import static qa.protocol.Json.*;

/** Negotiated fields-1 profile. A study template is operator-owned and immutable by case ID.
 * No object in the sprint manifest may provide materials, widgets or capabilities. */
final class StudyForms {
    static final Set<String> TYPES=Set.of("text","integer","boolean","choice");
    static final Set<String> VOTES=Set.of("SUPPORT_A","SUPPORT_B");
    static final Set<String> ACTIONS=Set.of("SUPPORT_A","SUPPORT_B","STOP","REQUEST_REVIEW","INSUFFICIENT_DATA");

    static void validate(String key,Obj template) {
        if (!template.containsKey("contract")) return;
        Obj f=template.child("contract").only("contract_id","version","schema_version","scope","role","ui","requested_actions");
        check(f.is("schema_version","2.0") && f.is("scope","STUDY") && f.is("role","ARBITER")
            && f.str("contract_id").matches("[a-zA-Z0-9._-]{1,96}") && f.str("version").matches("[0-9]+[.][0-9]+[.][0-9]+")
            && template.str("run_sha256").matches("[a-f0-9]{64}") && key.equals(id(template)),400,"STUDY_BINDING");
        var actions=f.list("requested_actions");
        check(ACTIONS.containsAll(actions) && actions.containsAll(VOTES) && new HashSet<>(actions).size()==actions.size()
            && HumanFlow.ACTIONS.get("ARBITER").containsAll(actions),400,"STUDY_ACTIONS");
        Obj ui=f.child("ui").only("version","fields");
        var fields=ui.rows("fields");
        check(ui.is("version","1.0") && !fields.isEmpty() && fields.size()<=16,400,"UI_VERSION");
        var seen=new HashSet<String>();
        for (Obj field:fields) {
            String type=field.str("component");
            field.only("component","id","label","options");
            String name=field.str("id");
            check(TYPES.contains(type) && name.matches("x_[a-z0-9_]{1,32}") && seen.add(name)
                && field.str("label").length()<=120 && type.equals("choice")==field.containsKey("options"),400,"UI_FIELD");
            if (type.equals("choice")) {
                var values=field.list("options");
                check(!values.isEmpty() && values.size()<=32 && new HashSet<>(values).size()==values.size()
                    && values.stream().allMatch(v->v instanceof String s && !s.isBlank() && s.length()<=80),400,"UI_OPTIONS");
            }
        }
        Obj doc=template.child("document");
        var positions=doc.rows("positions");
        check(positions.size()==2 && positions.getFirst().is("label","A") && positions.getLast().is("label","B")
            && positions.stream().noneMatch(p->p.containsKey("origin")) && !doc.rows("excerpts").isEmpty(),400,"STUDY_DOCUMENT");
    }

    static String id(Obj template) { return digest(template.select("run_sha256","contract","document")); }

    static void decision(Obj task,Obj body) {
        Obj payload=body.child("payload"),details=task.child("details");
        var fields=details.child("contract").child("ui").rows("fields");
        if (!VOTES.contains(body.str("action"))) {
            check(payload.isEmpty(),422,"UNEXPECTED_FIELDS");
            return;
        }
        check(payload.size()==fields.size(),422,"FIELD_COUNT");
        for (Obj field:fields) {
            String name=field.str("id");
            check(payload.get(name) instanceof String,422,"FIELD_REQUIRED");
            String v=payload.str(name);
            check(v.length()<=512 && switch(field.str("component")) {
                case "text" -> true;
                case "integer" -> v.matches("0|-?[1-9][0-9]{0,8}");
                case "boolean" -> v.equals("true") || v.equals("false");
                case "choice" -> field.list("options").contains(v);
                default -> false;
            },422,"FIELD_VALUE");
        }
        check(body.rows("evidence").size()==1 && details.rows("excerpts").stream()
            .anyMatch(e->e.child("source").equals(body.rows("evidence").getFirst())),422,"EXCERPT_REQUIRED");
    }

    /** Service token is separate from all machine, human and operator credentials. */
    static Obj outcome(Authority.Tx tx,Obj sprint,String result) {
        var h=new HumanTasks(tx);
        h.tick();
        var rows=h.tasks.records().stream().filter(t->t.child("details").containsKey("contract")
            && t.child("card").is("sprint_id",sprint.str("sprint_id")) && t.child("card").is("result_key",result)
            && (HumanTasks.open(t) || t.containsKey("receipt"))).toList();
        if (rows.isEmpty() && sprint.is("status","blocked")) return obj("status","BLOCKED");
        check(rows.size()==1,404,"STUDY_NOT_FOUND");
        Obj t=rows.getFirst(), c=t.child("card");
        Obj answer=c.select("sprint_id","project_id","case_id","result_key","input_sha256","generation","assignment_id");
        if (HumanTasks.open(t)) {
            HumanFlow.current(tx,t);
            return answer.with("status","WAITING_HUMAN");
        }
        Obj r=t.child("receipt");
        boolean active=sprint.is("status","active") && sprint.child("assignments").records().stream().anyMatch(a->
            a.is("status","active") && a.containsKey("arbitration") && a.child("arbitration").is("receipt_id",r.str("receipt_id")));
        return answer.with("status",active && VOTES.contains(r.str("action"))?"REWORK":"BLOCKED",
            "receipt",r,"decision",t.child("decision"));
    }
}
