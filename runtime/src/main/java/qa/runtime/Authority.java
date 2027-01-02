package qa.runtime;

import java.util.*;
import static qa.protocol.Json.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.sql.*;
import java.util.concurrent.locks.ReentrantLock;
import static java.nio.file.StandardOpenOption.*;

/** Single transactional boundary per project. Mutations edit a detached document.
 * A failed response after commit is resolved by the request receipt on retry. */
final class Authority {
    static final int STATE_LIMIT=32*1024*1024, BUNDLE_LIMIT=16*1024*1024;
    private final ReentrantLock mutex=new ReentrantLock(true);
    private final Path home;
    private final String project, identity, jdbc;
    private final Properties db=new Properties();
    private final long quota;
    private final Obj humanConfig;

    interface Mutation<T> { T apply(Tx tx) throws Exception; }

    Authority(Path dir, Obj config, boolean initialize) throws Exception {
        humanConfig=(Obj)config.get("humans");
        project=config.str("project");
        identity=UUID.fromString(config.str("authority")).toString();
        quota=config.containsKey("quota_bytes") ? config.num("quota_bytes") : 1L<<30;
        home=dir.toAbsolutePath();
        Files.createDirectories(home);
        jdbc=config.opt("jdbc","");
        if (!jdbc.isEmpty()) {
            check(jdbc.startsWith("jdbc:postgresql:"),400,"POSTGRES_REQUIRED");
            db.setProperty("user",config.str("db_user"));
            db.setProperty("password",Objects.requireNonNull(System.getenv("QA_DB_PASSWORD")));
            db.setProperty("connectTimeout","5");
            db.setProperty("socketTimeout","90");
        }
        if (initialize) initialize();
        run(tx->null);
    }
    private Obj initial() {
        return obj("format","qa-java-v3.1","authority",identity,"project",project,"revision",0L,
                "requests",obj(),"sprints",obj(),"artifacts",obj(),"epoch",UUID.randomUUID().toString());
    }
    private void initialize() throws Exception {
        if (jdbc.isEmpty()) {
            Files.createDirectories(home.resolve("bundles"));
            try (var file=FileChannel.open(home.resolve("lock"),CREATE,WRITE); var ignored=file.lock()) {
                check(!Files.exists(home.resolve("state")),409,"ALREADY_INITIALIZED");
                save(home.resolve("state"),pack(initial()));
            }
        } else try (Connection c=connect(); Statement st=c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS qa_java_v3(project text PRIMARY KEY, document bytea NOT NULL)");
            st.execute("CREATE TABLE IF NOT EXISTS qa_java_v3_blobs(project text REFERENCES qa_java_v3, sha text, data bytea NOT NULL, PRIMARY KEY(project,sha))");
            try (var p=c.prepareStatement("INSERT INTO qa_java_v3 VALUES (?,?)")) {
                p.setString(1,project); p.setBytes(2,pack(initial())); p.executeUpdate();
            }
            c.commit();
        }
    }
    private Connection connect() throws SQLException {
        Connection c=DriverManager.getConnection(jdbc,db);
        c.setAutoCommit(false);
        return c;
    }
    private static byte[] pack(Obj state) {
        byte[] data=bytes(obj("sha256",digest(state),"state",state));
        check(data.length<=STATE_LIMIT,507,"STATE_LIMIT");
        return data;
    }
    private Obj unpack(byte[] bytes) {
        check(bytes.length<=STATE_LIMIT,503,"STATE_LIMIT");
        Obj envelope=object(parse(bytes)), s=envelope.child("state");
        check(s.is("format","qa-java-v3.1") && s.is("project",project) && s.is("authority",identity)
                && envelope.is("sha256",digest(s)),503,"AUTHORITY_MISMATCH");
        return s;
    }
    private static void save(Path dst, byte[] data) throws IOException {
        Path tmp=Files.createTempFile(dst.getParent(),".writing-",null);
        try {
            try (FileChannel f=FileChannel.open(tmp,WRITE)) {
                var buf=ByteBuffer.wrap(data);
                while (buf.hasRemaining()) f.write(buf);
                f.force(true);
            }
            Files.move(tmp,dst,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            if (!System.getProperty("os.name").startsWith("Windows")) {
                try (FileChannel dir=FileChannel.open(dst.getParent(),READ)) { dir.force(true); }
            }
        } finally { Files.deleteIfExists(tmp); }
    }
    <T> T run(Mutation<T> mutation) throws Exception {
        mutex.lockInterruptibly();
        try {
            if (jdbc.isEmpty()) {
                try (var file=FileChannel.open(home.resolve("lock"),WRITE); var ignored=file.lock()) {
                    Path path=home.resolve("state");
                    Tx tx=new Tx(unpack(Files.readAllBytes(path)),null,System.currentTimeMillis());
                    T result=mutation.apply(tx);
                    if (tx.changed()) save(path,pack(tx.state));
                    return result;
                }
            }
            try (var c=connect()) {
                try {
                    Tx tx;
                    try (var p=c.prepareStatement("SELECT document FROM qa_java_v3 WHERE project=? FOR UPDATE")) {
                        p.setString(1,project);
                        try (var r=p.executeQuery()) {
                            check(r.next(),503,"AUTHORITY_MISSING");
                            try (var st=c.createStatement(); var time=st.executeQuery("SELECT clock_timestamp()")) {
                                time.next();
                                tx=new Tx(unpack(r.getBytes(1)),c,time.getTimestamp(1).getTime());
                            }
                        }
                    }
                    T result=mutation.apply(tx);
                    if (tx.changed()) try (var p=c.prepareStatement("UPDATE qa_java_v3 SET document=? WHERE project=?")) {
                        p.setBytes(1,pack(tx.state)); p.setString(2,project);
                        check(p.executeUpdate()==1,503,"AUTHORITY_LOST");
                    }
                    c.commit();
                    return result;
                } catch (Exception e) { c.rollback(); throw e; }
            }
        } finally { mutex.unlock(); }
    }

    final class Tx {
        final Obj state;
        final long now;
        Obj humanConfig() {
            check(humanConfig!=null,409,"HUMAN_SERVICE_DISABLED");
            return humanConfig;
        }
        private final Connection c;
        private final String original;
        Tx(Obj state,Connection c,long now) {
            this.state=state; this.c=c; this.now=now;
            original=digest(state);
        }
        boolean changed() {
            if (original.equals(digest(state))) return false;
            state.put("revision",state.num("revision")+1);
            return true;
        }
        byte[] read(String sha) throws Exception {
            check(sha.matches("[0-9a-f]{64}") && state.child("artifacts").containsKey(sha),404,"BUNDLE_NOT_FOUND");
            byte[] data;
            if (c==null) data=Files.readAllBytes(home.resolve("bundles/"+sha));
            else try (var p=c.prepareStatement("SELECT data FROM qa_java_v3_blobs WHERE project=? AND sha=?")) {
                p.setString(1,project); p.setString(2,sha);
                try (var r=p.executeQuery()) {
                    check(r.next(),503,"BUNDLE_MISSING");
                    data=r.getBytes(1);
                }
            }
            check(data.length<=BUNDLE_LIMIT && sha(data).equals(sha),503,"BUNDLE_INTEGRITY_FAILURE");
            return data;
        }
        String install(byte[] bytes) throws Exception {
            String key=sha(bytes);
            Obj inventory=state.child("artifacts");
            if (inventory.containsKey(key)) { read(key); return key; }
            long used=inventory.values().stream().mapToLong(x->((Number)x).longValue()).sum();
            check(bytes.length<=BUNDLE_LIMIT && used+bytes.length<=quota,507,"BUNDLE_QUOTA");
            if (c==null) save(home.resolve("bundles/"+key),bytes);
            else try (var p=c.prepareStatement("INSERT INTO qa_java_v3_blobs VALUES (?,?,?)")) {
                p.setString(1,project); p.setString(2,key); p.setBytes(3,bytes); p.executeUpdate();
            }
            inventory.put(key,(long)bytes.length);
            return key;
        }
        // Only files absent from the committed inventory can be crash leftovers.
        // PostgreSQL blob inserts share the transaction and roll back automatically.
        Obj storage(boolean sweep) throws IOException {
            Obj inventory=state.child("artifacts");
            long used=inventory.values().stream().mapToLong(v->((Number)v).longValue()).sum();
            long orphanBytes=0, orphans=0, deleted=0;
            if (c==null) try (var entries=Files.newDirectoryStream(home.resolve("bundles"))) {
                for (Path file:entries) {
                    String name=file.getFileName().toString();
                    if (!name.matches("[0-9a-f]{64}|\\.writing-[0-9]+\\.tmp")
                            || inventory.containsKey(name) || !Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)) continue;
                    orphanBytes+=Files.size(file);
                    orphans++;
                    if (sweep) { Files.delete(file); deleted++; }
                }
            }
            return obj("backend",c==null?"local":"postgres","artifacts",inventory.size(),"used_bytes",used,
                    "quota_bytes",quota,"orphan_count",orphans,"orphan_bytes",orphanBytes,"deleted",deleted);
        }
        void backup(OutputStream dest) throws Exception {
            var out=new DataOutputStream(dest);
            byte[] document=pack(state);
            out.writeInt(document.length);
            out.write(document);
            for (String k : new TreeSet<>(state.child("artifacts").keySet())) out.write(read(k));
            out.flush();
        }
        void restore(InputStream source) throws Exception {
            check(state.num("revision")==0,409,"FRESH_TARGET_REQUIRED");
            var in=new DataInputStream(source);
            int size=in.readInt();
            check(size>0 && size<=STATE_LIMIT,400,"INVALID_BACKUP");
            Obj old=unpack(in.readNBytes(size));
            Obj artifacts=old.child("artifacts");
            for (String key : new TreeSet<>(artifacts.keySet())) {
                long n=artifacts.num(key);
                check(n>=0 && n<=BUNDLE_LIMIT,400,"INVALID_BACKUP");
                byte[] b=in.readNBytes((int)n);
                check(b.length==n && sha(b).equals(key),400,"BACKUP_INTEGRITY_FAILURE");
                install(b);
            }
            check(in.read()==-1,400,"BACKUP_TRAILING_DATA");
            state.clear();
            state.putAll(old);
            state.remove("cluster");
            if (state.containsKey("humans")) {
                var h=state.child("humans");
                h.child("sessions").clear();
                h.child("invitations").clear();
                h.child("devices").clear();
                h.child("outbox").clear();
                for (Obj task:h.child("tasks").records()) if (task.child("card").is("status","ASSIGNED")) {
                    for (Object channel:task.child("rule").list("channels"))
                        HumanOutbox.add(this,HumanTasks.owner(task),HumanTasks.id(task),(String)channel,
                            "RESTORED",task.child("card").str("deadline"));
                }
            }
            state.put("epoch",UUID.randomUUID().toString());
            for (Obj sprint : state.child("sprints").records()) {
                sprint.remove("launcher_lease");
                for (Obj a : sprint.child("assignments").records()) {
                    a.remove("placement"); a.remove("cap");
                    if (a.is("status","active")) {
                        if (a.containsKey("attempt")) {
                            check(Set.of("failed","completed","stopped").contains(a.child("attempt").str("phase")),409,"NATIVE_FENCE_REQUIRED");
                            check(!a.child("attempt").is("phase","completed") || a.containsKey("staged"),409,"NATIVE_COLLECT_REQUIRED");
                        }
                        a.remove("delivery");
                        a.remove("scope_ack");
                    }
                }
            }
        }
    }
}
