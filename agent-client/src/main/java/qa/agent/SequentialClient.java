package qa.agent;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import static qa.protocol.Json.*;

/** One instance per trusted launcher. Hand only detached public cards to an untrusted worker.
 * The launcher must durably accept the card before calling acknowledge. */
public final class SequentialClient implements AutoCloseable {
    private static final String DISCOVERY="/api/v1/agents/whoami/repository";
    private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY).build();
    private final String origin, key, project, repository;
    private Obj claim;

    public SequentialClient(URI server,String key,String project,String repository) {
        check(server.getHost()!=null && server.getRawUserInfo()==null && server.getRawQuery()==null
                && server.getFragment()==null && server.getRawPath().isEmpty()
                && (server.getScheme().equals("https") || (server.getScheme().equals("http") && "127.0.0.1".equals(server.getHost())))
                && key.matches("seq\\.[A-Za-z0-9_-]{43}") && project.matches("[0-9]{4}"),400,"INVALID_LAUNCHER");
        this.origin=server.toString(); this.key=key; this.project=project; this.repository=repository;
    }
    private Obj request(String path,String token,Obj body) throws Exception {
        var req=HttpRequest.newBuilder(URI.create(origin+path)).timeout(Duration.ofSeconds(150))
                .header("Content-Type","application/json").header("X-Nginx-QA-Scope-Token",token);
        if (body!=null) req.POST(HttpRequest.BodyPublishers.ofByteArray(bytes(body)));
        var res=client.send(req.build(),HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream stream=res.body()) {
            check(res.statusCode()==200,res.statusCode(),"MANAGED_SEQUENCE_HTTP_ERROR");
            byte[] response=stream.readNBytes(4194305);
            check(response.length<=4194304,413,"SEQUENCE_RESPONSE_LIMIT");
            return object(parse(response));
        }
    }
    private Obj card() {
        Obj safe=claim.copy();
        safe.child("sequence").remove("capability");
        if (safe.containsKey("delivery")) safe.child("delivery").remove("receipt");
        return safe;
    }
    public boolean available() throws Exception {
        Obj response=request("/api/v1/agents/available",key,null);
        check(response.is("project_id",project),409,"PROJECT_MISMATCH");
        return response.is("available",true);
    }
    public Obj whoami() throws Exception {
        claim=null;
        Obj prompt=request("/api/v1/agents/whoami",key,null);
        check(prompt.is("project_id",project),409,"PROJECT_MISMATCH");
        Obj response=request(DISCOVERY,key,obj("git_address",repository,"project_id",project,"lease_seconds",300));
        Obj grant=response.child("sequence");
        String phone=grant.str("phone"), id=grant.str("assignment_id");
        check(response.is("project_id",project) && grant.str("capability").matches("v3cap\\.[a-zA-Z0-9_-]{43}")
                && id.matches("[A-Za-z0-9_-]{1,128}") && response.child("active_task").is("id",id)
                && phone.matches("[0-9]{4}") && response.child("agent").is("phone",phone),409,"ASSIGNMENT_MISMATCH");
        claim=response;
        return card();
    }
    private String capability(String id) {
        check(claim!=null && claim.child("active_task").is("id",id),409,"STALE_ASSIGNMENT");
        return claim.child("sequence").str("capability");
    }
    public void heartbeat() throws Exception {
        check(claim!=null,409,"NO_SESSION");
        try {
            Obj response=request("/api/v1/agents/whoami",key,null);
            check(response.is("project_id",project) && response.is("cluster_session",claim.child("sequence").str("session")),
                    409,"HOST_LEASE_LOST");
        } catch (Exception failure) { claim=null; throw failure; }
    }
    public Obj acknowledge(String id) throws Exception {
        String cap=capability(id);
        if (claim.is("delivery_acknowledged",true)) return card();
        request("/api/v1/queue-deliveries/ack",cap,obj("id",id,"receipt",claim.child("delivery").str("receipt")));
        Obj renewed=whoami();
        capability(id);
        return renewed;
    }
    public Obj acknowledgeScope(String id,Obj context) throws Exception {
        String cap=capability(id);
        request("/api/v1/projects/"+project+"/assignments/"+id+"/effective-scope/ack",cap,
                obj("schema_version",1,"scope_context",context));
        Obj renewed=whoami();
        capability(id);
        return renewed;
    }
    public byte[] inputBundle(String id) throws Exception {
        String token=capability(id);
        check(claim.is("execution_authorized",true),409,"EXECUTION_NOT_AUTHORIZED");
        var req=HttpRequest.newBuilder(URI.create(origin+"/api/v1/projects/"+project+"/assignments/"+id+"/input-bundle"))
                .timeout(Duration.ofSeconds(90)).header("X-Nginx-QA-Scope-Token",token).build();
        var response=client.send(req,HttpResponse.BodyHandlers.ofInputStream());
        try (var in=response.body()) {
            check(response.statusCode()==200,response.statusCode(),"INPUT_BUNDLE_UNAVAILABLE");
            byte[] data=in.readNBytes(16777217);
            check(data.length<=16777216 && claim.child("assignment").is("artifact",sha(data)),409,"BUNDLE_MISMATCH");
            return data;
        }
    }
    public Obj submit(Obj body) throws Exception {
        String cap=capability(body.str("assignment_id"));
        check(claim.is("execution_authorized",true),409,"EXECUTION_NOT_AUTHORIZED");
        String phone=claim.child("agent").str("phone");
        claim=null; // In case of a lost response the next action must be rediscovery.
        return request("/api/v1/projects/"+project+"/agents/"+phone+"/whoami",cap,body);
    }
    public void close() { claim=null; client.close(); }
}
