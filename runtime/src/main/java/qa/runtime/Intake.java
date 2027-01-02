package qa.runtime;
import qa.git.Git;

import java.util.*;
import static qa.protocol.Json.*;
import java.nio.file.Path;

record Intake(Policy policy, Authority.Tx tx) {
    private static final String ID="[A-Za-z0-9](?:[A-Za-z0-9._-]{0,94}[A-Za-z0-9_-])?";
    static void valid(boolean ok) { check(ok,400,"INVALID_MANAGED_SPRINT_REQUEST"); }
    Obj requests() { return tx.state.child("requests"); }
    Obj sprints() { return tx.state.child("sprints"); }
    Obj request(String id) {
        check(requests().containsKey(id),404,"INTAKE_NOT_FOUND");
        return requests().child(id);
    }
    Obj sprint(String id) {
        check(sprints().containsKey(id),404,"SPRINT_NOT_FOUND");
        return sprints().child(id);
    }
    Obj view(Obj r) {
        return r.select("id","project_id","status","sprint_id","mode","repository_id","ref","manifest_path","source","error","source_commit");
    }
    Obj telegram(Obj update) throws Exception {
        Obj cfg=policy.config().child("telegram"), message=update.child("message");
        check(message.child("chat").num("id")==cfg.num("chat_id") && message.child("from").num("id")==cfg.num("user_id")
                && message.child("from").is("is_bot",false) && !message.containsKey("sender_chat")
                && !message.containsKey("forward_origin") && !message.containsKey("forward_date"),403,"CHAT_FORBIDDEN");
        long id=update.num("update_id");
        String[] fields=message.str("text").strip().split("\\s+");
        check(id>=0 && fields.length==4 && fields[0].equals("/sprint") && cfg.list("repositories").contains(fields[1]),
                400,"EXPECTED_SPRINT_COMMAND");
        Obj result=stage(obj("repository_id",fields[1],"ref",fields[2],"manifest_path",fields[3],
                "idempotency_key","telegram-"+digest(List.of(cfg.num("chat_id"),cfg.num("user_id"),id))));
        if (result.is("deduplicated",false)) request(result.str("id")).put("source","telegram");
        return result.select("id","deduplicated","status");
    }
    Obj stage(Obj body) throws Exception {
        body.only("repository_id","ref","manifest_path","idempotency_key");
        String repo=body.str("repository_id"), ref=body.str("ref"), path=body.str("manifest_path"), key=body.str("idempotency_key");
        valid(repo.matches(ID) && key.length()<=200 && !key.matches("(?s).*\\p{Cntrl}.*"));
        Git.screen(encode(body));
        Git.path(path);
        Obj source=policy.repo(repo);
        String id="intake-"+digest(List.of(policy.project(),key));
        if (requests().containsKey(id)) {
            Obj r=request(id);
            check(r.is("fingerprint",digest(body)),409,"IDEMPOTENCY_KEY_CONFLICT");
            return view(r).with("deduplicated",true);
        }
        check(requests().records().stream().filter(r->r.is("status","pending")).count()<128,429,"CLUSTER_INTAKE_QUEUE_FULL");
        try (Git git=new Git()) {
            Path location=location(git,source,false);
            String commit=git.source(location,ref);
            byte[] raw=git.blob(commit,path);
            check(raw.length<=262144,413,"MANIFEST_LIMIT");
            Obj graph=object(parse(raw));
            String remote=Policy.canonical(source.str("address"));
            validate(git,graph,remote,ref,commit);
            Obj identity=obj("project_id",policy.project(),"repository_id",repo,
                    "commit",commit,"manifest_path",path,"manifest_sha256",sha(raw));
            String artifact=tx.install(git.export());
            Obj entries=obj();
            for (String entry:starts(graph.child("execution"))) {
                Obj w=graph.rows("nodes").stream().filter(n->n.is("id",entry)).findFirst().orElseThrow().child("workspace");
                if (w.is("access","read")) continue;
                Obj spec=(w.containsKey("git")?w:graph).child("git");
                String name=spec.str("assigned_branch"), mode=spec.str("existing_branch_policy");
                String prior=git.lookup(location,name);
                if (mode.equals("create") || mode.equals("reject_if_exists")) {
                    check(prior==null,409,"BRANCH_ALREADY_EXISTS");
                } else {
                    check(prior!=null && (spec.get("expected_branch_head")==null || spec.is("expected_branch_head",prior)),
                            409,"BRANCH_HEAD_CONFLICT");
                    try (Git resumed=new Git()) {
                        String head=resumed.source(location(resumed,source,false),"refs/heads/"+name);
                        check(head.equals(prior),409,"BRANCH_MOVED");
                        resumed.ancestor(commit,head);
                        check(sha(resumed.blob(head,path)).equals(sha(raw)),409,"RESUME_MANIFEST_CHANGED");
                        for (Obj f:graph.rows("files")) check(f.is("sha256",sha(resumed.blob(head,f.str("path")))),409,"RESUME_INPUT_CHANGED");
                        entries.put(entry,obj("head",head,"artifact",tx.install(resumed.export())));
                    }
                }
            }
            Obj row=body.select("repository_id","ref","manifest_path").with("id",id,"project_id",policy.project(),
                    "status","pending","source","api","fingerprint",digest(body),"source_commit",commit,
                    "mode",graph.child("execution").str("mode"),"sprint_id",null,"error",null,"identity",identity,
                    "remote",remote,"artifact",artifact,"entries",entries,"graph",graph);
            requests().put(id,row);
            return view(row).with("deduplicated",false);
        }
    }
    Obj activate(String id) throws Exception {
        Obj r=request(id);
        if (r.is("status","activated")) return r.child("response").copy().with("deduplicated",true);
        Obj ident=r.child("identity");
        String sid="msv1-"+digest(List.of(policy.project(),r.str("repository_id"),r.str("source_commit"),
                r.str("manifest_path"),ident.str("manifest_sha256")));
        boolean replay=sprints().containsKey(sid);
        if (!replay) {
            check(sprints().records().stream().noneMatch(s->s.is("status","active")),409,"PROJECT_ALREADY_ACTIVE");
            check(Policy.canonical(policy.repo(r.str("repository_id")).str("address")).equals(r.str("remote")),409,"REMOTE_CHANGED");
            tx.read(r.str("artifact"));
            HumanFlow.validate(r.child("graph"),policy.config(),r.str("remote"));
            Obj s=obj("project_id",policy.project(),"sprint_id",sid,"identity",ident,"remote",r.str("remote"),
                    "coordinated_rework",policy.config().is("coordinated_rework",true),"graph",r.child("graph"),"entries",r.child("entries"),"graph_revision",1L,"repairs",obj(),"artifact",r.str("artifact"),"status","active","assignments",obj(),
                    "tokens",obj(),"receipts",obj(),"events",new ArrayList<>(),"blockers",new ArrayList<>());
            sprints().put(sid,s);
            new Workflow(tx,s).start();
            s.put("initial_assignment_ids",List.copyOf(s.child("assignments").keySet()));
        }
        check(!sprint(sid).is("status","archived"),409,"ARCHIVED_SPRINT");
        String status=!replay && sprint(sid).is("status","blocked")?"blocked":"active";
        Obj response=obj("initial_assignment_ids",sprint(sid).list("initial_assignment_ids"),"sprint_id",sid,"status",status,"phase","ACTIVATE","deduplicated",replay,
                "execution_mode",r.str("mode"),"identity",ident,"workspace_source_commit",r.str("source_commit"));
        r.with("status","activated","response",response.copy(),"sprint_id",sid);
        r.remove("graph");
        return response;
    }

    private void actor(Obj actor,Set<String> ids,Set<String> phones) {
        valid(actor.str("id").matches(ID) && ids.add(actor.str("id")) && phones.add(actor.str("phone"))
                && policy.config().child("roles").containsKey(actor.str("phone")));
        actor.str("name");
    }
    static Path location(Git git,Obj repo,boolean publish) {
        if (repo.is("https",true)) {
            check(!publish || repo.is("publish",true),403,"PUBLISH_DISABLED");
            String key=publish?"write_credential":"read_credential";
            git.https(repo.str("address"),repo.containsKey(key)?Path.of(repo.str(key)):null);
            return null;
        }
        return Path.of(repo.str(publish?"publish_path":"path"));
    }
    private void branch(Git git,Obj config) throws Exception {
        git.branch(config.str("assigned_branch"));
        String mode=config.str("existing_branch_policy");
        valid(Set.of("create","reject_if_exists","resume","require_exact_head").contains(mode));
        if (mode.equals("require_exact_head") || config.get("expected_branch_head")!=null)
            valid(config.str("expected_branch_head").matches("[0-9a-f]{40}") && Set.of("resume","require_exact_head").contains(mode));
    }
    void validate(Git git,Obj graph,String remote,String ref,String commit) throws Exception {
        valid(graph.num("schema_version")==1 && graph.is("sprint_type","managed_workspace_v1"));
        valid(!graph.containsKey("git_address") || Policy.canonical(graph.str("git_address")).equals(remote));
        Obj origin=graph.child("git"), execution=graph.child("execution");
        valid(origin.is("source_ref",ref) && origin.containsKey("expected_source_commit")
                && (origin.get("expected_source_commit")==null || origin.is("expected_source_commit",commit)));
        branch(git,origin);
        valid(execution.num("required_approvals")==2 && execution.rows("reviewers").size()==2
                && execution.num("max_rework_cycles")>=0 && execution.num("max_rework_cycles")<=100);
        Set<String> actors=new HashSet<>(), phones=new HashSet<>(), ids=new HashSet<>(), targets=new HashSet<>();
        Set<String> branches=new HashSet<>(), tasks=new HashSet<>(), terminals=new HashSet<>();
        branches.add(origin.str("assigned_branch").toLowerCase(Locale.ROOT));
        for (Obj reviewer:execution.rows("reviewers")) {
            actor(reviewer,actors,phones);
            git.branch(reviewer.str("git_branch"));
            valid(branches.add(reviewer.str("git_branch").toLowerCase(Locale.ROOT)));
        }
        for (Obj node:graph.rows("nodes")) {
            String id=node.str("id");
            valid(id.matches(ID) && ids.add(id));
            if (node.is("type","terminal")) {
                valid(Set.of("DONE","FAILED","BLOCKED_EXTERNAL").contains(node.str("status")));
                node.str("message"); terminals.add(id); continue;
            }
            valid(Set.of("task","agent").contains(node.opt("type","task")));
            actor(node.child("agent"),actors,phones);
            Obj w=node.child("workspace");
            valid(Set.of("read","write").contains(w.str("access")));
            if (w.containsKey("process")) {
                check(policy.config().containsKey("pool") && policy.config().child("pool").child("jobs").containsKey(id),
                        422,"NATIVE_JOB_POLICY_REQUIRED");
                NativePool.mapping(graph,node,policy.config().child("pool").child("jobs").child(id));
            }
            if (w.containsKey("git")) branch(git,w.child("git"));
            valid(Set.of("any_parent","all_parents").contains(node.opt("activation_policy","all_parents")));
            valid(Set.of("merge_no_ff","require_same_commit").contains(w.opt("join_strategy","require_same_commit")));
            valid(!node.list("tasks").isEmpty() && !node.child("transitions").isEmpty());
            for (Obj task:node.rows("tasks")) {
                valid(task.str("task_id").length()<=160 && tasks.add(task.str("task_id"))
                        && Set.of("worker-all","tester-all","consultant-all").contains(task.str("queue")));
                task.str("message");
            }
            for (String outcome:node.child("transitions").keySet()) {
                valid(outcome.matches("[A-Z][A-Z0-9_-]{0,31}") && !Set.of("STOP","NEED_DECISION").contains(outcome));
                targets.add(node.child("transitions").str(outcome));
            }
        }
        Obj coordinator=graph.child("coordinator");
        String c=coordinator.str("node_id");
        valid(ids.contains(c) && !terminals.contains(c) && coordinator.child("routes").is("STOP",c)
                && coordinator.child("routes").is("NEED_DECISION",c));
        for (String reason:coordinator.child("routes").keySet()) {
            valid(reason.matches("[A-Z][A-Z0-9_-]{0,31}") && ids.contains(coordinator.child("routes").str(reason)));
        }
        valid(!terminals.isEmpty() && ids.containsAll(targets));
        for (String start:starts(execution)) valid(ids.contains(start) && !terminals.contains(start) && !start.equals(c));
        HumanFlow.validate(graph,policy.config(),remote);
        Set<String> paths=new HashSet<>();
        valid(!graph.list("files").isEmpty());
        for (Obj file:graph.rows("files")) {
            String path=file.str("path");
            valid(paths.add(path));
            check(file.is("sha256",sha(git.blob(commit,path))),409,"FILE_CHECKSUM_MISMATCH");
        }
    }
    static List<String> starts(Obj execution) {
        if (execution.is("mode","sequential")) {
            valid(!execution.containsKey("start_nodes"));
            return List.of(execution.str("start_node"));
        }
        valid(execution.is("mode","parallel") && !execution.containsKey("start_node"));
        List<Object> starts=execution.list("start_nodes");
        valid(!starts.isEmpty() && new HashSet<>(starts).size()==starts.size() && starts.stream().allMatch(String.class::isInstance));
        return starts.stream().map(String.class::cast).toList();
    }
}
