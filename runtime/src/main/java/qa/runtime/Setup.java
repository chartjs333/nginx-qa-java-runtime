package qa.runtime;

import java.util.*;
import static qa.protocol.Json.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Create a private single-project installation with separate credentials.
 * Never write tokens to stdout, arguments, a public Git tree or the server config. */
final class Setup {
    static void run(String[] args) throws Exception {
        if (args.length!=7) throw new IllegalArgumentException(
                "setup PRIVATE_DIRECTORY PROJECT REPOSITORY_ID HTTPS_ADDRESS LOCAL_MIRROR PHONES_CSV");
        Path path=Path.of(args[1]).toAbsolutePath().normalize(), source=Path.of(args[5]).toRealPath();
        check(Files.isDirectory(source) && !Files.exists(path,LinkOption.NOFOLLOW_LINKS),409,"FRESH_DIRECTORY_REQUIRED");
        String project=args[2], alias=args[3], address=args[4];
        Policy.canonical(address);
        check(project.matches("[0-9]{4}") && alias.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,95}"),400,"INVALID_PROJECT");
        Obj roles=obj();
        Map<String,String> secrets=new TreeMap<>();
        for (String phone:args[6].split(",",-1)) {
            check(phone.matches("[0-9]{4}") && !roles.containsKey(phone),400,"INVALID_PHONE");
            String key=AgentProtocol.random();
            secrets.put(phone,key);
            roles.put(phone,hash(key));
        }
        check(roles.size()>=4,400,"ROLE_SET_INCOMPLETE");
        Obj repo=obj("address",address,"path",source.toString(),"game",false,
                "proof_files",List.of("twin-evolution-task.json","twin-evolution-result.json","twin-physiology-result.json"),
                "proof_inputs",List.of("twin-evolution-task.json"));
        Obj config=obj("authority",UUID.randomUUID().toString(),"project",project,"port",9080,
                "repositories",obj(alias,repo),"roles",roles);
        for (String name:List.of("operator","game","publisher","verifier")) {
            String key=AgentProtocol.random();
            secrets.put(name,key);
            config.put(name+"_sha256",hash(key));
        }
        Policy policy=new Policy(config);
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix"))
            Files.createDirectory(path,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        else Files.createDirectory(path);
        Path dir=Files.createDirectory(path.resolve("credentials"));
        for (var entry:secrets.entrySet()) Files.writeString(dir.resolve(entry.getKey()+".token"),entry.getValue()+"\n",UTF_8,StandardOpenOption.CREATE_NEW);
        Files.write(path.resolve("config.json"),bytes(policy.config()),StandardOpenOption.CREATE_NEW);
        new Authority(path.resolve("data"),config,true);
        System.out.println("Local authority ready. Store the credentials separately before starting the server.");
    }
}
