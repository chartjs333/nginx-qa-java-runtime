package qa.runtime;

import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import static qa.protocol.Json.*;

/** The only external operations. Never called while holding an Authority transaction. */
interface HumanGateway {
    void authenticate(Obj credentials) throws Exception;
    byte[] material(String digest) throws Exception;
    void send(Obj envelope) throws Exception;
    default String environment() { return "LIVE"; }

    final class Https implements HumanGateway {
        private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();
        private final String base,token;
        Https(Obj cfg) {
            base=cfg.str("gateway");
            URI address=URI.create(base);
            check("https".equals(address.getScheme()) && address.getHost()!=null && address.getUserInfo()==null
                && address.getQuery()==null && address.getFragment()==null,400,"HTTPS_GATEWAY_REQUIRED");
            token=System.getenv("QA_HUMAN_GATEWAY_TOKEN");
            check(token!=null && token.length()>=32,400,"GATEWAY_CREDENTIAL_REQUIRED");
        }
        private byte[] call(String path,Obj body,int limit) throws Exception {
            var b=HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(15))
                .header("Authorization","Bearer "+token);
            if(body!=null)b.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(bytes(body)));
            var r=client.send(b.build(),HttpResponse.BodyHandlers.ofInputStream());
            try(var in=r.body()) {
                check(r.statusCode()>=200 && r.statusCode()<300,path.equals("/identity")?401:503,"GATEWAY_REJECTED");
                byte[] raw=in.readNBytes(limit+1);
                check(raw.length<=limit,503,"GATEWAY_LIMIT");
                return raw;
            }
        }
        public void authenticate(Obj input) throws Exception {
            Obj id=object(parse(call("/identity",input.select("email","proof","mfa_code"),8192)));
            check(id.is("email",input.str("email")) && id.is("email_verified",true) && id.is("mfa_verified",true),
                401,"IDENTITY_REQUIRED");
        }
        public byte[] material(String digest) throws Exception { return call("/materials/"+digest,null,12*1024*1024); }
        public void send(Obj envelope) throws Exception { call("/notifications",envelope,4096); }
    }
}
