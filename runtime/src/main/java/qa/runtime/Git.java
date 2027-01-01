package qa.runtime;

import java.util.*;
import static qa.protocol.Json.*;
import java.io.*;
import java.nio.file.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.charset.StandardCharsets.ISO_8859_1;

/** Never checks out repository content or runs a manifest command. Each operation
 * gets a fresh object database, no inherited Git config, hooks or credentials. */
final class Git implements AutoCloseable {
    private static final Semaphore SLOTS=new Semaphore(4,true);
    private static final int LIMIT=Authority.BUNDLE_LIMIT;
    private static final Pattern SECRET=Pattern.compile(
            "-----BEGIN [A-Z ]*PRIVATE KEY-----|(?:seq|v3cap)\\.[\\w-]{43}|gh[pousr]_[\\w]{30,}|github_pat_\\w{40,}|AKIA[A-Z0-9]{16}|(?i:https?://[^\\s/]+:[^\\s/]+@|(?:password|api_key|access_token)\\s*[:=]\\s*[\"']?[^\\s\"']{8,})");
    static void screen(String text) {
        check(!SECRET.matcher(text).find(),409,"SECRET_REVIEW_REQUIRED");
    }
    static void path(String value) {
        check(value.length()<=1024 && value.matches("[^<>:\"\\\\|?*\\p{Cntrl}]+"),400,"INVALID_PATH");
        for (String part:value.split("/",-1)) check(!part.isBlank() && !Set.of(".","..",".git").contains(part.toLowerCase(Locale.ROOT)),400,"INVALID_PATH");
    }
    private final Path root;
    private final long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(60);

    Git() throws Exception {
        check(SLOTS.tryAcquire(5,TimeUnit.SECONDS),503,"GIT_BUSY");
        Path dir;
        try { dir=Files.createTempDirectory("v3-").toAbsolutePath(); }
        catch (Exception e) { SLOTS.release(); throw e; }
        root=dir;
        try { run("init","--bare","--quiet","--template=","."); }
        catch (Exception e) { close(); throw e; }
    }
    @Override public void close() throws IOException {
        try { cleanup(root); } finally { SLOTS.release(); }
    }
    static void cleanup(Path root) throws IOException {
        try (var files=Files.walk(root)) {
            for (Path p:files.sorted(Comparator.reverseOrder()).toList()) {
                if (System.getProperty("os.name").startsWith("Windows") && Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS))
                    Files.setAttribute(p,"dos:readonly",false,LinkOption.NOFOLLOW_LINKS);
                Files.deleteIfExists(p);
            }
        }
    }
    private byte[] run(String... args) throws Exception {
        List<String> cmd=new ArrayList<>(List.of("git","-c","core.hooksPath="+root.resolve("disabled"),
                "-c","protocol.allow=never","-c","protocol.file.allow=always","-c","fetch.fsckObjects=true",
                "-c","gc.auto=0","-c","pack.threads=1","-c","pack.windowMemory=16m","-c","transfer.unpackLimit=1"));
        cmd.addAll(Arrays.asList(args));
        var builder=new ProcessBuilder(cmd).directory(root.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        var env=builder.environment();
        env.keySet().removeIf(k->!Set.of("PATH","SYSTEMROOT","WINDIR","TEMP","TMP").contains(k.toUpperCase(Locale.ROOT)));
        env.put("HOME",root.toString());
        env.put("GIT_CONFIG_NOSYSTEM","1");
        env.put("GIT_CONFIG_GLOBAL",root.resolve("no-config").toString());
        env.put("GIT_TERMINAL_PROMPT","0");
        env.put("GIT_NO_REPLACE_OBJECTS","1");
        env.put("GIT_AUTHOR_NAME","Managed Runtime");
        env.put("GIT_COMMITTER_NAME","Managed Runtime");
        env.put("GIT_AUTHOR_EMAIL","runtime@localhost");
        env.put("GIT_COMMITTER_EMAIL","runtime@localhost");
        env.put("GIT_AUTHOR_DATE","2000-01-01T00:00:00Z");
        env.put("GIT_COMMITTER_DATE","2000-01-01T00:00:00Z");
        Process proc=builder.start();
        proc.getOutputStream().close();
        FutureTask<byte[]> output=new FutureTask<>(()->{
            try (var in=proc.getInputStream()) { return in.readNBytes(LIMIT+1); }
        });
        Thread.startVirtualThread(output);
        try {
            byte[] data=output.get(deadline-System.nanoTime(),TimeUnit.NANOSECONDS);
            check(data.length<=LIMIT,413,"GIT_OUTPUT_LIMIT");
            check(proc.waitFor(deadline-System.nanoTime(),TimeUnit.NANOSECONDS),503,"GIT_TIMEOUT");
            check(proc.exitValue()==0,409,"GIT_REJECTED");
            return data;
        } catch (TimeoutException e) { throw new Fault(503,"GIT_TIMEOUT"); }
        finally {
            if (proc.isAlive()) {
                proc.descendants().forEach(ProcessHandle::destroyForcibly);
                proc.destroyForcibly();
            }
        }
    }
    private String line(String... args) throws Exception { return new String(run(args),UTF_8).strip(); }
    private void head(String commit) throws Exception {
        run("update-ref","refs/heads/verified",commit);
        run("symbolic-ref","HEAD","refs/heads/verified");
    }
    String source(Path repository,String ref) throws Exception {
        check(ref.matches("refs/(heads|tags)/.+") && ref.length()<=512,400,"INVALID_REF");
        run("check-ref-format",ref);
        run("fetch","--no-tags","--no-recurse-submodules",repository.toRealPath().toString(),ref);
        String commit=line("rev-parse","FETCH_HEAD^{commit}");
        head(commit);
        inspect();
        return commit;
    }
    void branch(String name) throws Exception {
        check(name.length()<=240 && !name.startsWith("-") && !name.startsWith("refs/"),400,"INVALID_BRANCH");
        run("check-ref-format","refs/heads/"+name);
    }
    String load(byte[] bundle, String base, boolean readOnly) throws Exception {
        check(bundle.length<=LIMIT,413,"BUNDLE_LIMIT");
        Files.write(root.resolve("incoming.bundle"),bundle);
        String refs=line("bundle","list-heads","incoming.bundle");
        check(refs.matches("[a-f0-9]{40} HEAD"),409,"SINGLE_HEAD_REQUIRED");
        run("bundle","verify","incoming.bundle");
        run("fetch","--no-tags","--no-recurse-submodules","./incoming.bundle","HEAD");
        String commit=line("rev-parse","FETCH_HEAD^{commit}");
        check(refs.equals(commit+" HEAD") && (!readOnly || commit.equals(base)),409,"RESULT_HEAD_MISMATCH");
        if (base!=null) run("merge-base","--is-ancestor",base,commit);
        head(commit);
        inspect();
        return commit;
    }
    byte[] blob(String commit,String file) throws Exception {
        path(file);
        String item=line("ls-tree",commit,"--",":(literal)"+file);
        check(item.matches("100(644|755) blob [0-9a-f]{40}\\t.+"),409,"REGULAR_FILE_REQUIRED");
        return run("cat-file","blob",commit+":"+file);
    }
    private void inspect() throws Exception {
        run("fsck","--strict","--no-reflogs","--no-dangling");
        String list=line("cat-file","--batch-all-objects","--batch-check=%(objectname) %(objecttype) %(objectsize)");
        long total=0;
        String[] objects=list.split("\n");
        check(objects.length<=4096,413,"OBJECT_LIMIT");
        for (String object:objects) {
            String[] fields=object.split(" ");
            total+=Long.parseLong(fields[2]);
            check(total<=64L*1024*1024,413,"HISTORY_LIMIT");
            if (fields[1].equals("tree")) {
                for (String entry:line("ls-tree",fields[0]).split("\n"))
                    check(!entry.startsWith("120000") && !entry.startsWith("160000"),409,"UNSAFE_TREE");
            } else screen(new String(run("cat-file",fields[1],fields[0]),ISO_8859_1));
        }
    }
    void ancestor(String base,String head) throws Exception { run("merge-base","--is-ancestor",base,head); }
    String merge(List<String> heads) throws Exception {
        String left=heads.getFirst();
        for (String right:heads.subList(1,heads.size())) {
            if (left.equals(right)) continue;
            String tree=line("merge-tree","--write-tree",left,right).lines().findFirst().orElseThrow();
            left=line("commit-tree",tree,"-p",left,"-p",right,"-m","Managed v3 integration");
        }
        head(left);
        inspect();
        return left;
    }
    byte[] export() throws Exception {
        Path out=root.resolve("verified.bundle");
        run("bundle","create",out.toString(),"HEAD");
        check(Files.size(out)<=LIMIT,413,"BUNDLE_LIMIT");
        return Files.readAllBytes(out);
    }
    void publish(Path target, String branch, String expected) throws Exception {
        branch(branch);
        String ref="refs/heads/"+branch;
        String remote=target.toRealPath().toString();
        String before=line("ls-remote","--refs",remote,ref);
        String head=line("rev-parse","HEAD");
        if (before.equals(head+"\t"+ref)) return;
        check(before.isEmpty() ? expected.isEmpty() : before.equals(expected+"\t"+ref),409,"PUBLICATION_CONFLICT");
        if (!expected.isEmpty()) run("merge-base","--is-ancestor",expected,head);
        run("push","--porcelain","--force-with-lease="+ref+":"+expected,remote,"HEAD:"+ref);
    }
}
