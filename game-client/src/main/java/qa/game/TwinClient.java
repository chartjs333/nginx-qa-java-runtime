package qa.game;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import static qa.protocol.Json.*;

/** Trusted game backend only. No player or reviewer credentials cross this boundary.
 * The caller owns the private task repo, recomputation, consent and immutable game history. */
public final class TwinClient implements AutoCloseable {
    private final HttpClient transport=HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(5)).build();
    private final String base,project,token;

    public TwinClient(URI origin,String project,String token) {
        check(origin.getHost()!=null && origin.getRawUserInfo()==null && origin.getRawQuery()==null
                && origin.getFragment()==null && origin.getRawPath().isEmpty() && project.matches("[0-9]{4}")
                && ("https".equals(origin.getScheme()) || ("http".equals(origin.getScheme()) && "127.0.0.1".equals(origin.getHost()))),
                400,"INVALID_RUNTIME_ORIGIN");
        this.token=token;
        this.project=project;
        base=origin+"/api/v1/projects/"+project;
    }
    private Obj call(String path,Obj body) throws Exception {
        var request=HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(90))
                .header("Authorization","Bearer "+token).header("Content-Type","application/json");
        if (body!=null) request.POST(HttpRequest.BodyPublishers.ofByteArray(bytes(body)));
        var response=transport.send(request.build(),HttpResponse.BodyHandlers.ofInputStream());
        try (var stream=response.body()) {
            check(response.statusCode()==200,response.statusCode(),"NATIVE_REQUEST_FAILED");
            byte[] raw=stream.readNBytes(1048577);
            check(raw.length<=1048576,413,"NATIVE_PROOF_LIMIT");
            return object(parse(raw));
        }
    }
    /** Use a dedicated, trusted bare task repository. No player input is interpreted as a branch or command. */
    public Obj publishAndSubmit(String repository,java.nio.file.Path bare,String templateRef,
                                String templateCommit,Obj marker) throws Exception {
        String scenario=marker.str("scenario");
        check(scenario.matches("[a-f0-9]{64}") && marker.str("request_sha256").matches("[a-f0-9]{64}"),
                400,"INVALID_SCENARIO");
        marker.only("scenario","request_sha256","graph","development","physiology_challenge");
        marker.child("graph");
        String branch="twin-evolution/"+scenario;
        String spec="orchestration/sprint.json", task="twin-evolution-task.json";
        byte[] body=bytes(marker);
        check(body.length<=65536,413,"MARKER_LIMIT");
        String commit;
        try (var git=new qa.git.Git()) {
            String base=git.source(bare,templateRef);
            check(templateCommit.equals(base),409,"TEMPLATE_CHANGED");
            for (String file:java.util.List.of(task,"twin-evolution-result.json","twin-physiology-result.json"))
                git.requireAbsent(base,file);
            Obj graph=object(parse(git.blob(base,spec)));
            graph.child("git").with("source_ref","refs/heads/"+branch,"expected_source_commit",null,
                    "assigned_branch","agent/twin-"+scenario,"existing_branch_policy","create");
            var reviewers=graph.child("execution").rows("reviewers");
            check(reviewers.size()==2 && !reviewers.getFirst().is("phone",reviewers.getLast().str("phone"))
                    && !reviewers.getFirst().is("id",reviewers.getLast().str("id")),409,"TEMPLATE_REVIEW_QUORUM");
            for (int i=0;i<2;i++) reviewers.get(i).put("git_branch","review/twin-"+scenario+"-"+i);
            graph.list("files").add(obj("path",task,"sha256",sha(body)));
            check(bytes(graph).length<=262144,413,"MANIFEST_LIMIT");
            commit=git.commitFiles(base,java.util.Map.of(spec,bytes(graph),task,body));
            git.publish(bare,branch,"");
        }
        return submit(repository,scenario,commit);
    }
    public Obj submit(String repository,String scenario,String commit) throws Exception {
        Obj binding=call("/game/start",obj("repository_id",repository,"scenario",scenario,"source_commit",commit));
        check(binding.is("project",project) && binding.is("source_commit",commit),409,"NATIVE_SOURCE_MISMATCH");
        return binding;
    }
    public Obj verify(Obj binding,Obj expectedMarker,Obj recomputedReport) throws Exception {
        String sid=binding.str("sprint");
        check(sid.matches("msv1-[0-9a-f]{64}") && binding.is("project",project),409,"INVALID_BINDING");
        Obj proof=call("/sprints/"+sid+"/proof",null);
        check(proof.is("sprint_id",sid) && proof.is("source_commit",binding.str("source_commit"))
                && proof.list("reviewers").size()==2 && proof.list("reviewers").stream().distinct().count()==2,
                409,"NATIVE_REVIEW_QUORUM");
        Obj files=proof.child("files");
        check(digest(files.child("twin-evolution-task.json")).equals(digest(expectedMarker)) && digest(files.child("twin-evolution-result.json")).equals(digest(expectedMarker))
                && digest(files.child("twin-physiology-result.json")).equals(digest(recomputedReport)),409,"NATIVE_RESULT_MISMATCH");
        return proof.select("result_key","commit","bundle","reviewers").with("marker",expectedMarker,"binding",binding);
    }
    @Override public void close() { transport.close(); }
}
