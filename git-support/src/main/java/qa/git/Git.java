package qa.git;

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
public final class Git implements AutoCloseable {
    private static final Semaphore SLOTS=new Semaphore(4,true);
    private static final int LIMIT=16*1024*1024;
    private static final Pattern SECRET=Pattern.compile(
            "-----BEGIN [A-Z ]*PRIVATE KEY-----|(?:seq|v3cap)\\.[\\w-]{43}|gh[pousr]_[\\w]{30,}|github_pat_\\w{40,}|AKIA[A-Z0-9]{16}|(?i:https?://[^\\s/]+:[^\\s/]+@|(?:password|api_key|access_token)\\s*[:=]\\s*[\"']?[^\\s\"']{8,})");
    public static void screen(String text) {
        check(!SECRET.matcher(text).find(),409,"SECRET_REVIEW_REQUIRED");
    }
    public static void path(String value) {
        check(value.length()<=1024 && value.matches("[^<>:\"\\\\|?*\\p{Cntrl}]+"),400,"INVALID_PATH");
        for (String part:value.split("/",-1)) check(!part.isBlank() && !Set.of(".","..",".git").contains(part.toLowerCase(Locale.ROOT)),400,"INVALID_PATH");
    }
    private final Path root;
    private String remoteUrl;
    private Path header;
    public void https(String url,Path credential) {
        check(url.matches("https://[a-zA-Z0-9.-]+/[a-zA-Z0-9_./-]+") && !url.contains(".."),400,"INVALID_REMOTE");
        remoteUrl=url;
        header=credential;
    }
    private String transport(Path local) throws IOException {
        return remoteUrl!=null?remoteUrl:local.toRealPath().toString();
    }
    public String lookup(Path local,String branch) throws Exception {
        branch(branch);
        String ref="refs/heads/"+branch;
        String row=line("ls-remote","--refs",transport(local),ref);
        if (row.isEmpty()) return null;
        check(row.endsWith("\t"+ref) && row.indexOf('\t')==40,409,"INVALID_REMOTE_HEAD");
        return row.substring(0,40);
    }
    private final long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(60);

    public Git() throws Exception {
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
    public static void cleanup(Path root) throws IOException {
        try (var files=Files.walk(root)) {
            for (Path p:files.sorted(Comparator.reverseOrder()).toList()) {
                if (System.getProperty("os.name").startsWith("Windows") && Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS))
                    Files.setAttribute(p,"dos:readonly",false,LinkOption.NOFOLLOW_LINKS);
                Files.deleteIfExists(p);
            }
        }
    }
    private byte[] run(String... args) throws Exception {
        return bounded(LIMIT,args);
    }
    private byte[] bounded(int limit,String... args) throws Exception {
        List<String> cmd=new ArrayList<>(List.of("git","-c","core.hooksPath="+root.resolve("disabled"),
                "-c","protocol.allow=never","-c","protocol.file.allow=always","-c","fetch.fsckObjects=true",
                "-c","gc.auto=0","-c","pack.threads=1","-c","pack.windowMemory=16m","-c","transfer.unpackLimit=1"));
        boolean network=remoteUrl!=null && Arrays.asList(args).contains(remoteUrl)
                && Set.of("fetch","push","ls-remote").contains(args[0]);
        if (network) cmd.addAll(List.of("-c","protocol.https.allow=always","-c","http.followRedirects=false"));
        cmd.addAll(Arrays.asList(args));
        var builder=new ProcessBuilder(cmd).directory(root.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        var env=builder.environment();
        env.keySet().removeIf(k->!Set.of("PATH","SYSTEMROOT","WINDIR","TEMP","TMP").contains(k.toUpperCase(Locale.ROOT)));
        if (network && header!=null) {
            check(header.isAbsolute() && Files.isRegularFile(header,LinkOption.NOFOLLOW_LINKS)
                    && Files.size(header)<=4096,403,"INVALID_CREDENTIAL_FILE");
            String authorization=Files.readString(header).strip();
            check(authorization.matches("(Basic|Bearer) [A-Za-z0-9._=+/-]+"),403,"INVALID_GIT_CREDENTIAL");
            env.put("GIT_CONFIG_COUNT","1");
            env.put("GIT_CONFIG_KEY_0","http.extraHeader");
            env.put("GIT_CONFIG_VALUE_0","Authorization: "+authorization);
        }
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
            try (var in=proc.getInputStream()) { return in.readNBytes(limit+1); }
        });
        Thread.startVirtualThread(output);
        try {
            byte[] data=output.get(deadline-System.nanoTime(),TimeUnit.NANOSECONDS);
            check(data.length<=limit,413,"GIT_OUTPUT_LIMIT");
            check(proc.waitFor(deadline-System.nanoTime(),TimeUnit.NANOSECONDS),503,"GIT_TIMEOUT");
            boolean conflict=args.length>1 && args[0].equals("merge-tree") && Arrays.asList(args).contains("--name-only");
            check(proc.exitValue()==0 || (conflict && proc.exitValue()==1),409,"GIT_REJECTED");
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
    public String source(Path repository,String ref) throws Exception {
        check(ref.matches("refs/(heads|tags)/.+") && ref.length()<=512,400,"INVALID_REF");
        run("check-ref-format",ref);
        run("fetch","--no-tags","--no-recurse-submodules",transport(repository),ref);
        String commit=line("rev-parse","FETCH_HEAD^{commit}");
        head(commit);
        inspect();
        return commit;
    }
    public void branch(String name) throws Exception {
        check(name.length()<=240 && !name.startsWith("-") && !name.startsWith("refs/"),400,"INVALID_BRANCH");
        run("check-ref-format","refs/heads/"+name);
    }
    public String load(byte[] bundle, String base, boolean readOnly) throws Exception {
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
    public byte[] blob(String commit,String file) throws Exception {
        path(file);
        String item=line("ls-tree",commit,"--",":(literal)"+file);
        check(item.matches("100(644|755) blob [0-9a-f]{40}\\t.+"),409,"REGULAR_FILE_REQUIRED");
        return run("cat-file","blob",commit+":"+file);
    }
    private void inspect() throws Exception {
        run("fsck","--strict","--no-reflogs","--no-dangling");
        // One bounded batch for all object contents. Reading individual blobs in
        // separate Git processes is especially expensive on Windows.
        byte[] data=bounded(64*1024*1024,"cat-file","--batch-all-objects","--batch");
        int count=0;
        for (int pos=0;pos<data.length;) {
            check(++count<=4096,413,"OBJECT_LIMIT");
            int end=delimiter(data,pos,data.length,'\n');
            String[] header=new String(data,pos,end-pos,ISO_8859_1).split(" ");
            check(header.length==3 && header[0].matches("[0-9a-f]{40}"),409,"INVALID_OBJECT");
            pos=end+1;
            int size=Integer.parseInt(header[2]);
            check(size>=0 && size<data.length-pos && data[pos+size]=='\n',409,"INVALID_OBJECT_SIZE");
            if (header[1].equals("tree")) {
                int next=pos;
                while (next<pos+size) {
                    int space=delimiter(data,next,pos+size,' ');
                    String mode=new String(data,next,space-next,ISO_8859_1);
                    check(Set.of("40000","100644","100755").contains(mode),409,"UNSAFE_TREE");
                    int nul=delimiter(data,space+1,pos+size,0);
                    next=nul+21; // NUL plus a raw SHA-1 object ID
                }
                check(next==pos+size,409,"INVALID_TREE");
            } else screen(new String(data,pos,size,ISO_8859_1));
            pos+=size+1;
        }
    }
    private static int delimiter(byte[] data,int start,int limit,int target) {
        for (int i=start;i<limit;i++) if (data[i]==target) return i;
        throw new Fault(409,"INVALID_GIT_RECORD");
    }
    public void ancestor(String base,String head) throws Exception { run("merge-base","--is-ancestor",base,head); }
    public String merge(List<String> heads) throws Exception {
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
    public Obj conflict(String left,String right,String allowed) throws Exception {
        path(allowed);
        check(allowed.matches("[A-Za-z0-9_/-][A-Za-z0-9_./-]{0,126}") && !allowed.startsWith("-")
                && !allowed.contains("/."),409,"UNSAFE_CONFLICT_PATH");
        String[] lines=line("merge-tree","--write-tree","--name-only",left,right).split("\n");
        check(lines.length>=3 && lines[0].matches("[a-f0-9]{40}") && lines[1].equals(allowed)
                && lines[2].isEmpty(),409,"UNSUPPORTED_CONFLICT");
        for (String id:List.of(left,right,lines[0])) {
            check(line("ls-tree",id,"--",allowed).startsWith("100644 blob "),409,"UNSAFE_CONFLICT_MODE");
        }
        byte[] data=blob(lines[0],allowed);
        check(data.length<=12288,413,"CONFLICT_LIMIT");
        String contents=UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(data)).toString();
        check(contents.contains("<<<<<<<") && contents.contains(">>>>>>>") && !contents.contains("\0"),409,"NOT_TEXT_CONFLICT");
        screen(contents);
        return obj("tree",lines[0],"path",allowed,"contents",contents);
    }
    public String resolveText(String left,String right,String allowed,String replacement) throws Exception {
        Obj context=conflict(left,right,allowed);
        screen(replacement);
        byte[] data=replacement.getBytes(UTF_8);
        check(!replacement.isBlank() && data.length<=16384 && !replacement.contains("\0")
                && !replacement.matches("(?s).*(<<<<<<<|=======|>>>>>>>).*"),409,"INVALID_RESOLUTION");
        run("read-tree",context.str("tree"));
        Path file=Files.write(root.resolve("resolution"),data);
        String blob=line("hash-object","-w","--",file.toString());
        run("update-index","--cacheinfo","100644,"+blob+","+allowed);
        String tree=line("write-tree");
        String result=line("commit-tree",tree,"-p",left,"-p",right,"-m","Proposed resolution for review");
        head(result);
        inspect();
        return result;
    }
    public byte[] exportAt(String commit,String tip) throws Exception {
        check(commit.matches("[0-9a-f]{40}") && tip.matches("[0-9a-f]{40}"),400,"INVALID_COMMIT");
        ancestor(commit,tip);
        head(commit);
        return export();
    }
    public byte[] export() throws Exception {
        Path out=root.resolve("verified.bundle");
        run("bundle","create",out.toString(),"HEAD");
        check(Files.size(out)<=LIMIT,413,"BUNDLE_LIMIT");
        return Files.readAllBytes(out);
    }
    public void requireAbsent(String commit,String file) throws Exception {
        path(file);
        check(line("ls-tree",commit,"--",":(literal)"+file).isEmpty(),409,"TEMPLATE_PATH_COLLISION");
    }
    public void allowOnly(String source,String commit,Set<String> files) throws Exception {
        byte[] data=run("diff","--no-renames","--name-only","-z",source,commit,"--");
        for (String changed:new String(data,UTF_8).split("\0"))
            check(changed.isEmpty() || files.contains(changed),409,"UNEXPECTED_RESULT_FILES");
    }
    /** Deterministic commit without a working tree. The source is already pinned. */
    public String commitFiles(String source,Map<String,byte[]> files) throws Exception {
        check(line("rev-parse","HEAD").equals(source),409,"SOURCE_MISMATCH");
        run("read-tree",source);
        for (var item:files.entrySet()) {
            String path=item.getKey();
            path(path);
            check(!path.startsWith("-") && !path.contains(","),400,"INVALID_PATH");
            Path file=Files.write(root.resolve("next-blob"),item.getValue());
            String blob=line("hash-object","-w","--",file.toString());
            run("update-index","--add","--cacheinfo","100644,"+blob+","+path);
        }
        String tree=line("write-tree");
        String commit=line("commit-tree",tree,"-p",source,"-m","Managed v3 task");
        head(commit);
        inspect();
        return commit;
    }
    public void publish(Path target, String branch, String expected) throws Exception {
        branch(branch);
        String ref="refs/heads/"+branch;
        String remote=transport(target);
        String before=line("ls-remote","--refs",remote,ref);
        String head=line("rev-parse","HEAD");
        if (before.equals(head+"\t"+ref)) return;
        check(before.isEmpty() ? expected.isEmpty() : before.equals(expected+"\t"+ref),409,"PUBLICATION_CONFLICT");
        if (!expected.isEmpty()) run("merge-base","--is-ancestor",expected,head);
        run("push","--porcelain","--force-with-lease="+ref+":"+expected,remote,"HEAD:"+ref);
    }
}
