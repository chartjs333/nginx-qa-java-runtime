import javax.tools.ToolProvider;
import java.nio.file.*;
import java.util.*;
import java.util.jar.*;
import java.io.*;

/** Portable JDK-only build. The server and client each embed only the shared codec. */
class Build {
    static Path out=Path.of("build");
    static void compile(String dir,String... roots) throws Exception {
        Path dest=out.resolve(dir);
        if (Files.exists(dest)) try (var all=Files.walk(dest)) {
            for (Path p:all.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
        Files.createDirectories(dest);
        List<String> args=new ArrayList<>(List.of("--release","21","-encoding","UTF-8","-d",dest.toString()));
        if (Runtime.version().feature()==21) args.subList(0,2).clear();
        for (String root:roots) try (var all=Files.walk(Path.of(root))) {
            all.filter(p->p.toString().endsWith(".java")).map(Path::toString).forEach(args::add);
        }
        if (ToolProvider.getSystemJavaCompiler().run(null,null,null,args.toArray(String[]::new))!=0) throw new IOException("compile failed");
    }
    static void jar(String dir,String main) throws Exception {
        Manifest manifest=new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version","1.0");
        if (main!=null) manifest.getMainAttributes().putValue("Main-Class",main);
        Path base=out.resolve(dir);
        try (var target=new JarOutputStream(Files.newOutputStream(out.resolve(dir+".jar")),manifest);
             var files=Files.walk(base)) {
            if (dir.equals("runtime")) {
                target.putNextEntry(new JarEntry("human-agent-v1.openapi.json"));
                Files.copy(Path.of("schemas/human-agent-v1.openapi.json"),target);
                target.closeEntry();
            }
            for (Path f:files.filter(Files::isRegularFile).sorted().toList()) {
                target.putNextEntry(new JarEntry(base.relativize(f).toString().replace('\\','/')));
                Files.copy(f,target);
                target.closeEntry();
            }
        }
    }
    public static void main(String[] args) throws Exception {
        compile("runtime","protocol","git-support","runtime");
        compile("game-client","protocol","git-support","game-client");
        compile("agent-client","protocol","agent-client");
        jar("runtime","qa.runtime.Server");
        jar("game-client",null);
        jar("agent-client",null);
        if (args.length>0 && Set.of("test","course").contains(args[0])) {
            compile("tests","protocol","git-support","runtime","agent-client","game-client","tests");
            if (args[0].equals("course")) return;
            String cp=out.resolve("tests")+File.pathSeparator+System.getenv().getOrDefault("QA_PG_JAR","build/none");
            int code=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                    "-Djava.io.tmpdir="+out.toAbsolutePath(),"-ea","-cp",cp,"qa.runtime.ContractTest").inheritIO().start().waitFor();
            if (code!=0) System.exit(code);
        }
    }
}
