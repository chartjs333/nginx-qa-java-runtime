package qa.game;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import qa.git.Git;
import static qa.protocol.Json.*;

/** Private stdin/stdout transport for the existing local game. No browser reaches this service. */
public final class GameBridge {
    private static final String TASK="twin-evolution-task.json", RESULT="twin-evolution-result.json",
            REPORT="twin-physiology-result.json", PROJECT="/api/v1/projects/9002";
    private static final Map<String,String> PHONES=Map.of("build","2864","review-a","2891","review-b","2892");
    private final Path home;
    private final URI origin;
    private final HttpClient http;
    private final TwinClient twin;
    private final String template;
    private GameBridge(Path home, URI origin,HttpClient http,TwinClient twin) throws IOException {
        this.home=home; this.origin=origin; this.http=http; this.twin=twin;
        template=Files.readString(home.resolve("template-commit")).strip();
    }
    private static String secret(Path home,String who) throws IOException {
        return Files.readString(home.resolve("java/credentials/"+who+".token")).strip();
    }
    private byte[] send(String path,String who,Object body) throws Exception {
        var req=HttpRequest.newBuilder(origin.resolve(path)).timeout(Duration.ofSeconds(120));
        if (who.equals("operator")) req.header("Authorization","Bearer "+secret(home,who));
        else req.header("X-Nginx-QA-Scope-Token",secret(home,who));
        if (body!=null) req.header("Content-Type",body instanceof byte[]?"application/octet-stream":"application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body instanceof byte[] data?data:bytes(body)));
        var res=http.send(req.build(),HttpResponse.BodyHandlers.ofInputStream());
        try (var in=res.body()) {
            check(res.statusCode()==200,res.statusCode(),"AGENT_HTTP_"+res.statusCode());
            byte[] data=in.readNBytes(16777217);
            check(data.length<=16777216,413,"BUNDLE_LIMIT");
            return data;
        }
    }
    private Obj json(String path,String who,Obj body) throws Exception {
        return object(parse(send(path,who,body)));
    }
    private Obj claim(String phone,String sid) throws Exception {
        String discovery="/api/v1/agents/whoami/repository";
        Obj query=obj("git_address","https://twin-local.invalid/synthetic/evolution.git","project_id","9002","lease_seconds",30);
        Obj card=json(discovery,phone,query);
        String id=card.child("active_task").str("id");
        check(card.is("sprint_id",sid) && card.child("agent").is("phone",phone),409,"SPRINT_MISMATCH");
        if (!card.is("delivery_acknowledged",true)) {
            json("/api/v1/queue-deliveries/ack",phone,obj("id",id,"receipt",card.child("delivery").str("receipt")));
            card=json(discovery,phone,query);
        }
        check(card.is("sprint_id",sid) && card.child("active_task").is("id",id)
                && card.is("execution_authorized",true) && !card.containsKey("effective_scope"),409,"NOT_AUTHORIZED");
        return card;
    }
    /** A rejected build must release the single active project slot. Only settle
     * our own recorded STOP, including after a restart between the two calls. */
    private void settleDecline(String sid,String failed) throws Exception {
        String coordinator="2860";
        Obj card=claim(coordinator,sid), task=card.child("assignment");
        check(card.is("assignment_kind","coordinator") && task.is("reason_code","STOP")
                && task.is("failed_assignment_id",failed),409,"UNRELATED_RECOVERY");
        Obj response=json(PROJECT+"/agents/"+coordinator+"/whoami",coordinator,
                obj("assignment_id",task.str("assignment_id"),"action","BLOCK_EXTERNAL",
                        "idempotency_key","decline-"+sid,"parameters",obj("reason_code","BUILDER_DECLINED",
                                "operator_action","Inspect the rejected synthetic scenario before retrying")));
        check(response.is("status","RECOVERY_COMPLETED"),409,"UNSETTLED_DECLINE");
        throw new Fault(409,"BUILDER_DECLINED");
    }
    private Obj run(Obj request) throws Exception {
        String op=request.str("op");
        if (op.equals("submit")) return twin.publishAndSubmit("evolution",home.resolve("tasks.git"),
                "refs/heads/evolution-template",template,request.child("marker"));
        Obj binding=request.child("binding");
        String sid=binding.str("sprint");
        check(sid.matches("msv1-[a-f0-9]{64}"),400,"INVALID_BINDING");
        if (op.equals("verify")) return twin.verify(binding,request.child("marker"),request.child("report"));
        Obj sprint=json(PROJECT+"/sprints/"+sid,"operator",null);
        check(sprint.child("identity").is("commit",binding.str("source_commit")),409,"SOURCE_CHANGED");
        Path decline=home.resolve("decline-"+sid);
        if (op.equals("next")) {
            if (sprint.is("status","completed")) return obj("role","done");
            for (Obj a:sprint.rows("assignments")) if (a.is("status","active"))
                for (var role:PHONES.entrySet()) if (a.is("phone",role.getValue())) return obj("role",role.getKey());
            if (sprint.is("status","active") && Files.isRegularFile(decline,LinkOption.NOFOLLOW_LINKS))
                settleDecline(sid,Files.readString(decline));
            throw new Fault(409,"SPRINT_BLOCKED");
        }
        String role=request.str("role"), phone=PHONES.get(role);
        check(phone!=null,400,"INVALID_ROLE");
        Obj card=claim(phone,sid), a=card.child("assignment");
        String aid=a.str("assignment_id"), route=PROJECT+"/assignments/"+aid;
        boolean build=role.equals("build");
        check(card.is("assignment_kind",build?"assignment":"review"),409,"ROLE_MISMATCH");
        if (op.equals("inspect")) {
            try (Git git=new Git()) {
                byte[] bundle=send(route+"/input-bundle",phone,null);
                String head=git.load(bundle,binding.str("source_commit"),false);
                check(head.equals(a.str(build?"initial_head_commit":"result_commit")),409,"STALE_HEAD");
                Obj marker=object(parse(git.blob(head,TASK)));
                check(marker.equals(parse(git.blob(binding.str("source_commit"),TASK))),409,"TASK_CHANGED");
                Obj out=obj("aid",aid,"marker",marker,"candidate",sha(bundle),"head",head);
                if (!build) {
                    git.allowOnly(binding.str("source_commit"),head,Set.of(RESULT,REPORT));
                    check(marker.equals(parse(git.blob(head,RESULT))),409,"RESULT_CHANGED");
                    out.put("report",parse(git.blob(head,REPORT)));
                }
                return out;
            }
        }
        check(op.equals("decide") && request.is("aid",aid),409,"ASSIGNMENT_MISMATCH");
        String decision=request.str("decision");
        Obj body=obj("assignment_id",aid);
        if (build) {
            if (decision.equals("REJECT")) {
                check(request.is("candidate",sha(send(route+"/input-bundle",phone,null))),409,"INPUT_CHANGED");
                String head=a.str("initial_head_commit");
                Files.writeString(decline,aid,StandardOpenOption.CREATE,StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.WRITE,StandardOpenOption.SYNC,LinkOption.NOFOLLOW_LINKS);
                Obj response=json(PROJECT+"/agents/"+phone+"/whoami",phone,body.with("status","STOP",
                        "from_commit",head,"git_commit",head,"git_branch",card.child("workspace").str("assigned_branch"),
                        "result","Synthetic builder declined the scenario"));
                check(response.is("status","RECOVERY_PENDING"),409,"DECLINE_FAILED");
                settleDecline(sid,aid);
            }
            check(decision.equals("APPROVE"),409,"INVALID_DECISION");
            try (Git git=new Git()) {
                byte[] input=send(route+"/input-bundle",phone,null);
                check(request.is("candidate",sha(input)),409,"INPUT_CHANGED");
                String base=git.load(input,a.str("initial_head_commit"),true);
                String head=git.commitFiles(base,Map.of(RESULT,git.blob(base,TASK),REPORT,bytes(request.child("report"))));
                Obj staged=object(parse(send(route+"/result-bundle","operator",git.export())));
                check(staged.is("head",head),409,"STAGE_MISMATCH");
                body.with("status","DONE","git_commit",head,"from_commit",base,
                        "git_branch",card.child("workspace").str("assigned_branch"),"result","Synthetic coupled report");
            }
        } else {
            check(request.is("candidate",sha(send(route+"/input-bundle",phone,null))),409,"REVIEW_INPUT_CHANGED");
            body.put("status",decision);
            if (decision.equals("REJECT")) body.put("feedback","Local model rejected candidate: "+request.str("reason"));
        }
        return json(PROJECT+"/agents/"+phone+"/whoami",phone,body);
    }
    public static void main(String[] args) throws Exception {
        Path root=Path.of(args[0]).toRealPath();
        URI origin=URI.create("http://127.0.0.1:"+Integer.parseInt(args[1]));
        try (var http=HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
             var client=new TwinClient(origin,"9002",secret(root,"game"));
             var input=new BufferedReader(new InputStreamReader(System.in,java.nio.charset.StandardCharsets.UTF_8))) {
            var bridge=new GameBridge(root,origin,http,client);
            for (String line;(line=input.readLine())!=null;) {
                try {
                    var req=object(parse(line.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                    System.out.println(encode(obj("ok",bridge.run(req))));
                } catch (Fault f) { System.out.println(encode(obj("error",f.getMessage(),"status",f.status))); }
            }
        }
    }
}
