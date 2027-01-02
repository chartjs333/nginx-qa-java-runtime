package qa.runtime;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import static qa.protocol.Json.*;

/** Route table and the small schema subset used by this specific OpenAPI document. */
final class HumanWire {
    static final String VERSION="1.0.0-rc.1";
    final Obj spec;
    HumanWire() throws java.io.IOException {
        try(var stream=HumanWire.class.getResourceAsStream("/human-agent-v1.openapi.json")) {
            byte[] data=stream==null?Files.readAllBytes(Path.of("schemas/human-agent-v1.openapi.json")):stream.readAllBytes();
            check(sha(data).equals("13a4b1a2bb9eb18e34028231fc6e49f8b13e70d3a2c92f40c5959f9e7456cc6c"),500,"CONTRACT_MISMATCH");
            spec=object(parse(data));
            // Additive Managed V3 route, same card schema as the personal queue.
            Obj paths=spec.child("paths");
            paths.child("/admin/assignments").put("get",paths.child("/assignments").child("get").copy().with(
                "operationId","pendingAssignments","summary","List open managed assignments","x-required-role","ADMIN"));
        }
    }

    record Route(Obj op, Obj params) {
        String name() { return op.str("operationId"); }
        boolean anonymous() { return op.containsKey("security") && op.list("security").isEmpty(); }
        boolean admin() { return op.is("x-required-role","ADMIN"); }
    }

    Route match(String method, String path) {
        var paths = spec.child("paths");
        var actual = path.split("/",-1);
        outer: for (String template : paths.keySet()) {
            var methods = paths.child(template);
            String[] parts = template.split("/",-1);
            if (!methods.containsKey(method) || actual.length!=parts.length) continue;
            Obj params = obj();
            for (int i=0; i<parts.length; i++) {
                String part=parts[i];
                if (part.startsWith("{")) params.put(part.substring(1,part.length()-1),actual[i]);
                else if (!part.equals(actual[i])) continue outer;
            }
            return new Route(methods.child(method),params);
        }
        throw new Fault(404,"NOT_FOUND");
    }

    void request(Route route, Obj body, String key) {
        Obj op=route.op();
        if (op.containsKey("parameters")) for (Obj param:op.rows("parameters")) {
            validate(param.child("schema"),param.is("in","header")?key:route.params.get(param.str("name")));
        }
        if (op.containsKey("requestBody"))
            validate(jsonSchema(op.child("requestBody")),body);
        else require(body==null);
    }

    void response(Route route, int status, Object result) {
        var response=route.op().child("responses").child(String.valueOf(status));
        if (status==204) require(result==null);
        else if (response.child("content").containsKey("application/pdf")) require(result instanceof byte[]);
        else validate(jsonSchema(response),result);
    }

    private Obj jsonSchema(Obj container) {
        return container.child("content").child("application/json").child("schema");
    }
    private static void require(boolean valid) { check(valid,400,"INVALID_REQUEST"); }

    void example(String name,Object value) {
        validate(spec.child("components").child("schemas").child(name),value);
    }

    private void validate(Obj schema,Object value) {
        if (schema.containsKey("$ref")) {
            String name=schema.str("$ref").substring("#/components/schemas/".length());
            validate(spec.child("components").child("schemas").child(name),value);
            return;
        }
        if (schema.containsKey("enum")) require(schema.list("enum").contains(value));
        if (schema.containsKey("const")) require(schema.is("const",value));
        switch (schema.str("type")) {
            case "object" -> {
                Obj input=object(value);
                if (schema.containsKey("required")) require(input.keySet().containsAll(schema.list("required")));
                for (String key:input.keySet()) {
                    if (schema.containsKey("properties") && schema.child("properties").containsKey(key))
                        validate(schema.child("properties").child(key),input.get(key));
                    else {
                        require(schema.get("additionalProperties") instanceof Obj);
                        validate(schema.child("additionalProperties"),input.get(key));
                    }
                }
            }
            case "array" -> {
                require(value instanceof List<?>);
                var items=(List<?>)value;
                range(schema,items.size(),"minItems","maxItems");
                if (schema.is("uniqueItems",true)) require(new HashSet<>(items).size()==items.size());
                for (var item:items) validate(schema.child("items"),item);
            }
            case "string" -> {
                require(value instanceof String);
                String s=(String)value;
                range(schema,s.codePointCount(0,s.length()),"minLength","maxLength");
                if (schema.containsKey("pattern"))
                    require(java.util.regex.Pattern.compile(schema.str("pattern")).matcher(s).find()
                        && (!schema.str("pattern").startsWith("^") || s.equals(s.strip())));
                if (schema.is("format","date-time")) {
                    try { Instant.parse(s); } catch(DateTimeException e) { require(false); }
                }
                if (schema.is("format","email")) require(s.matches("[^@\\s]+@[^@\\s]+"));
            }
            case "boolean" -> require(value instanceof Boolean);
            case "number","integer" -> {
                require(value instanceof Number);
                if (schema.is("type","integer")) require(value instanceof Integer || value instanceof Long);
                range(schema,((Number)value).doubleValue(),"minimum","maximum");
            }
            default -> throw new IllegalStateException("Unexpected schema type");
        }
    }

    private void range(Obj spec,double n,String low,String high) {
        if (spec.containsKey(low)) require(n>=spec.num(low));
        if (spec.containsKey(high)) require(n<=spec.num(high));
    }
}
