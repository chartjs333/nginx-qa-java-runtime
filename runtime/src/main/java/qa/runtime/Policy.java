package qa.runtime;

import java.util.*;
import static qa.protocol.Json.*;
import java.net.URI;
import java.nio.file.Path;

/** One configured project per service. Repository paths and role hashes come only from the operator. */
record Policy(Obj config) {
    Policy {
        check(config.str("project").matches("[0-9]{4}"),400,"INVALID_PROJECT");
        Set<String> credentials=new HashSet<>();
        for (String key:List.of("study_sha256","operator_sha256","publisher_sha256","verifier_sha256","game_sha256","telegram_sha256"))
            if (config.containsKey(key)) unique(credentials,config.str(key));
        config.str("operator_sha256");
        for (String phone:config.child("roles").keySet()) {
            check(phone.matches("[0-9]{4}"),400,"INVALID_ROLE");
            unique(credentials,config.child("roles").str(phone));
        }
        if (config.containsKey("session")) {
            Obj session=config.child("session");
            if (session.containsKey("workers")) {
                Obj workers=session.child("workers");
                check(!workers.isEmpty() && !session.containsKey("token_sha256"),400,"INVALID_POOL");
                for (String id:workers.keySet()) {
                    check(id.matches("[a-zA-Z0-9_-]{1,64}"),400,"INVALID_WORKER");
                    unique(credentials,workers.str(id));
                }
            } else unique(credentials,session.str("token_sha256"));
            check(session.containsKey("sprint")!=session.containsKey("repository_id"),400,"ONE_SESSION_TARGET_REQUIRED");
            if (session.containsKey("sprint")) check(session.str("sprint").matches("msv1-[a-f0-9]{64}"),400,"INVALID_SESSION");
            else check(session.containsKey("workers") && config.child("repositories").containsKey(session.str("repository_id"))
                    && !config.child("repositories").child(session.str("repository_id")).is("game",true),400,"INVALID_WORKER_TARGET");
            check(!session.list("phones").isEmpty()
                    && config.child("roles").keySet().containsAll(session.list("phones")),400,"INVALID_SESSION");
        }
        for (Obj repo:config.child("repositories").records()) {
            canonical(repo.str("address"));
            if (repo.is("https",true)) check(!repo.is("game",true),400,"PRIVATE_GAME_MIRROR_REQUIRED");
            else check(Path.of(repo.str("path")).isAbsolute(),400,"ABSOLUTE_PATH_REQUIRED");
        }
    }
    private static void unique(Set<String> seen,String key) {
        check(key.matches("[a-f0-9]{64}") && seen.add(key),400,"INVALID_CREDENTIAL_CONFIG");
    }
    String project() { return config.str("project"); }
    Obj repo(String alias) {
        check(config.child("repositories").containsKey(alias),404,"REPOSITORY_NOT_FOUND");
        return config.child("repositories").child(alias);
    }
    static String canonical(String address) {
        try {
            URI u=URI.create(address);
            check("https".equals(u.getScheme()) && u.getHost()!=null && u.getRawUserInfo()==null
                    && u.getQuery()==null && u.getFragment()==null && u.getPort()==-1
                    && u.getRawPath().matches("/[A-Za-z0-9_./-]+") && u.normalize().equals(u),400,"INVALID_ADDRESS");
            return u.getHost().toLowerCase(Locale.ROOT)+u.getRawPath().replaceFirst("\\.git/?$","").replaceFirst("/$","");
        } catch (IllegalArgumentException e) { throw new Fault(400,"INVALID_ADDRESS"); }
    }
    String role(String token) {
        String expected=hash(token);
        for (String phone:config.child("roles").keySet())
            if (config.child("roles").is(phone,expected) && token.length()>=32 && !token.startsWith("seq.") && !token.startsWith("v3cap.")) return phone;
        throw new Fault(403,"SCOPE_CONTROL_FORBIDDEN");
    }
    void authorize(String key,String token) {
        check(token.length()>=32 && config.is(key+"_sha256",hash(token)),403,"FORBIDDEN");
    }
    Obj session(String token) {
        check(token.matches("seq\\.[a-zA-Z0-9_-]{43}") && config.containsKey("session")
                && validLauncher(hash(token)),403,"SEQUENTIAL_LAUNCHER_REQUIRED");
        return config.child("session");
    }
    boolean validLauncher(String digest) {
        Obj cfg=config.child("session");
        return cfg.is("token_sha256",digest) || (cfg.containsKey("workers") && cfg.child("workers").containsValue(digest));
    }
    boolean reserved(Obj sprint,String phone) {
        return config.containsKey("session") && matches(config.child("session"),sprint)
                && config.child("session").list("phones").contains(phone);
    }
    static boolean matches(Obj session,Obj sprint) {
        return session.is("sprint",sprint.str("sprint_id")) || (session.containsKey("repository_id")
                && sprint.child("identity").is("repository_id",session.str("repository_id")));
    }
}
