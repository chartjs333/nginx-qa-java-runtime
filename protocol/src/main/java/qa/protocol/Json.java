package qa.protocol;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Bounded JSON for the v1 wire contracts. Duplicate keys and malformed Unicode are errors. */
public final class Json {
    public static final class Fault extends RuntimeException {
        public final int status;
        public Fault(int status, String code) { super(code); this.status = status; }
    }

    public static void check(boolean ok, int status, String code) {
        if (!ok) throw new Fault(status, code);
    }
    private static void require(boolean ok) { check(ok, 400, "INVALID_MANAGED_SPRINT_REQUEST"); }

    public static final class Obj extends LinkedHashMap<String,Object> {
        public Obj with(Object... entries) {
            for (int i=0; i<entries.length; i+=2) put((String)entries[i], entries[i+1]);
            return this;
        }
        public Obj only(String... fields) {
            require(Set.of(fields).containsAll(keySet()));
            return this;
        }
        public Obj select(String... fields) {
            Obj out = obj();
            for (String key : fields) if (containsKey(key)) out.put(key,get(key));
            return out;
        }
        public Obj child(String key) { return object(get(key)); }
        public String str(String key) {
            require(get(key) instanceof String s && !s.isBlank());
            return (String)get(key);
        }
        public String opt(String key, String fallback) {
            return containsKey(key) ? str(key) : fallback;
        }
        public long num(String key) {
            require(get(key) instanceof Long || get(key) instanceof Integer);
            return ((Number)get(key)).longValue();
        }
        public boolean is(String key, Object value) { return Objects.equals(value,get(key)); }
        @SuppressWarnings("unchecked")
        public List<Object> list(String key) {
            require(get(key) instanceof List);
            return (List<Object>)get(key);
        }
        public List<Obj> rows(String key) { return list(key).stream().map(Json::object).toList(); }
        public List<Obj> records() { return values().stream().map(Json::object).toList(); }
        public Obj copy() { return object(parse(bytes(this))); }
    }
    public static Obj obj(Object... entries) { return new Obj().with(entries); }
    public static Obj object(Object value) { require(value instanceof Obj); return (Obj)value; }
    public static String sha(byte[] raw) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw)); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    public static String hash(String raw) { return sha(raw.getBytes(UTF_8)); }
    public static String digest(Object value) { return sha(bytes(value)); }
    public static byte[] bytes(Object value) { return encode(value).getBytes(UTF_8); }
    public static String encode(Object value) {
        StringBuilder out = new StringBuilder();
        write(value,out);
        return out.toString();
    }
    // Order by Unicode scalar value as in the source runtime.
    private static int compare(String a, String b) {
        for (int i=0; i<Math.min(a.length(),b.length()); ) {
            int x=a.codePointAt(i), y=b.codePointAt(i);
            if (x!=y) return Integer.compare(x,y);
            i+=Character.charCount(x);
        }
        return a.length()-b.length();
    }
    private static void write(Object v, StringBuilder out) {
        if (v instanceof Obj o) {
            out.append('{');
            boolean comma=false;
            for (String key : o.keySet().stream().sorted(Json::compare).toList()) {
                if (comma) out.append(',');
                write(key,out);
                out.append(':');
                write(o.get(key),out);
                comma=true;
            }
            out.append('}');
        } else if (v instanceof Collection<?> list) {
            out.append('[');
            boolean comma=false;
            for (Object item : list) {
                if (comma) out.append(',');
                write(item,out);
                comma=true;
            }
            out.append(']');
        } else if (v instanceof String s) {
            out.append('"');
            for (int i=0; i<s.length(); i++) {
                char c=s.charAt(i);
                switch (c) {
                    case '"','\\' -> out.append('\\').append(c);
                    case '\b' -> out.append("\\b");
                    case '\f' -> out.append("\\f");
                    case '\n' -> out.append("\\n");
                    case '\r' -> out.append("\\r");
                    case '\t' -> out.append("\\t");
                    default -> {
                        if (c<32) out.append("\\u").append(HexFormat.of().toHexDigits(c));
                        else out.append(c);
                    }
                }
            }
            out.append('"');
        } else {
            require(v==null || v instanceof Boolean || v instanceof Long || v instanceof Integer || v instanceof BigDecimal);
            out.append(v);
        }
    }
    private final String input;
    private int pos;
    private Json(String input) { this.input=input; }
    public static Object parse(byte[] data) {
        try {
            Json p=new Json(UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString());
            Object result=p.value(0);
            p.space();
            require(p.pos==p.input.length());
            return result;
        } catch (CharacterCodingException | NumberFormatException | IndexOutOfBoundsException e) {
            throw new Fault(400,"INVALID_JSON");
        }
    }
    private void space() {
        while (pos<input.length() && " \t\r\n".indexOf(input.charAt(pos))>=0) pos++;
    }
    private boolean take(char c) {
        if (pos==input.length() || input.charAt(pos)!=c) return false;
        pos++;
        return true;
    }
    private String string() {
        require(take('"'));
        StringBuilder out=new StringBuilder();
        while (!take('"')) {
            char c=input.charAt(pos++);
            require(c>=32);
            if (c=='\\') {
                c=input.charAt(pos++);
                if (c=='u') {
                    String hex=input.substring(pos,pos+4);
                    require(hex.matches("[0-9A-Fa-f]{4}"));
                    c=(char)Integer.parseInt(hex,16);
                    pos+=4;
                } else {
                    int i="\"\\/bfnrt".indexOf(c);
                    require(i>=0);
                    c="\"\\/\b\f\n\r\t".charAt(i);
                }
            }
            out.append(c);
        }
        require(UTF_8.newEncoder().canEncode(out));
        return out.toString();
    }
    private static final Pattern NUMBER=Pattern.compile("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?");
    private Object value(int depth) {
        require(depth<=48);
        space();
        if (take('{')) {
            Obj result=obj();
            space();
            if (take('}')) return result;
            do {
                space();
                String key=string();
                space();
                require(!result.containsKey(key) && take(':'));
                result.put(key,value(depth+1));
                space();
            } while (take(','));
            require(take('}'));
            return result;
        }
        if (take('[')) {
            List<Object> result=new ArrayList<>();
            space();
            if (take(']')) return result;
            do { result.add(value(depth+1)); space(); } while (take(','));
            require(take(']'));
            return result;
        }
        if (input.charAt(pos)=='"') return string();
        if (input.startsWith("true",pos)) { pos+=4; return true; }
        if (input.startsWith("false",pos)) { pos+=5; return false; }
        if (input.startsWith("null",pos)) { pos+=4; return null; }
        var match=NUMBER.matcher(input).region(pos,input.length());
        require(match.lookingAt() && match.end()-pos<=128);
        pos=match.end();
        String n=match.group();
        if (n.matches("-?[0-9]+")) return Long.parseLong(n);
        return new BigDecimal(n);
    }
}
