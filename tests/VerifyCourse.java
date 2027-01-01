import java.util.*;
import java.util.zip.ZipFile;
import static qa.protocol.Json.*;

/** Offline audit of model-receipts.zip. No extraction or access to the running host.
 * This checks internal consistency, not independent provenance of model responses. */
class VerifyCourse {
    static final List<String> STAGES=List.of("division","embryo","organs","fetus","birth","infancy","child","teen","adult");
    static final Set<String> ROLES=Set.of("build","review-a","review-b");
    private static void require(boolean condition,String code) {
        if (!condition) throw new IllegalArgumentException(code);
    }
    private static Obj document(ZipFile archive,String name) throws Exception {
        var entry=archive.getEntry(name);
        require(entry!=null && entry.getSize()>=0 && entry.getSize()<=1048576,"MISSING_OR_OVERSIZE_"+name);
        try (var stream=archive.getInputStream(entry)) {
            byte[] data=stream.readNBytes(1048577);
            require(data.length==entry.getSize(),"INCOMPLETE_DOCUMENT");
            return object(parse(data));
        }
    }
    private static String digestField(Obj record,String field) {
        String value=record.str(field);
        require(value.matches("[0-9a-f]{64}"),"INVALID_"+field);
        return value;
    }
    static Obj verify(Obj report,Obj catalogue) {
        require(report.is("complete",true),"INCOMPLETE_COURSE");
        Obj roles=report.child("model");
        require(roles.keySet().equals(ROLES),"ROLE_MISMATCH");
        Obj loaded=obj();
        for (Obj model:catalogue.rows("models")) {
            String name=model.str("name");
            require(loaded.putIfAbsent(name,digestField(model,"digest"))==null,"DUPLICATE_MODEL");
        }
        require(loaded.keySet().containsAll(roles.values()),"MODEL_NOT_LOADED");
        var stages=report.rows("transitions");
        require(stages.stream().map(s->s.str("stage")).toList().equals(STAGES),"STAGE_ORDER");
        List<Obj> results=new ArrayList<>(stages);
        results.add(report.child("correction"));
        Set<String> snapshots=new HashSet<>(), proofs=new HashSet<>(), branches=new HashSet<>();
        snapshots.add(digestField(report,"actual"));
        for (Obj result:results) {
            digestField(result,"artifact");
            require(snapshots.add(digestField(result,"snapshot")) && proofs.add(digestField(result,"proof"))
                    && result.str("branch").startsWith("scenario-") && branches.add(result.str("branch")),"REPLAYED_RESULT");
        }
        Obj author=report.child("author");
        require(author.is("model",roles.str("build")) && author.is("contract","synthetic-author-v1")
                && author.num("choice")>=0,"AUTHOR_MISMATCH");
        Set<String> assignments=new HashSet<>(), requests=new HashSet<>(), responses=new HashSet<>();
        requests.add(digestField(author,"request_sha256"));
        responses.add(digestField(author,"response_sha256"));
        Map<String,Set<String>> approved=new HashMap<>();
        for (String role:ROLES) approved.put(role,new HashSet<>());
        for (Obj row:report.rows("decisions")) {
            Obj binding=row.child("binding"), receipt=row.child("receipt");
            String role=binding.str("role");
            require(ROLES.contains(role) && binding.is("model",roles.str(role)) && receipt.is("model",roles.str(role))
                    && binding.is("mode","llm") && receipt.is("mode","llm")
                    && receipt.is("contract","synthetic-review-coupled-v1"),"MODEL_RECEIPT_REQUIRED");
            require(assignments.add(digestField(binding,"assignment_sha256")),"DUPLICATE_ASSIGNMENT");
            requests.add(digestField(receipt,"request_sha256"));
            responses.add(digestField(receipt,"response_sha256"));
            String candidate=digestField(binding,"candidate");
            if (receipt.is("decision","APPROVE")) {
                require(receipt.is("reason","CONSISTENT"),"DECISION_REASON");
                approved.get(role).add(candidate);
            } else require(receipt.is("decision","REJECT") && !receipt.is("reason","CONSISTENT"),"INVALID_DECISION");
        }
        Set<String> quorum=new HashSet<>(approved.get("review-a"));
        quorum.retainAll(approved.get("review-b"));
        require(quorum.size()>=results.size() && approved.get("build").size()>=results.size(),"MISSING_QUORUM");
        return obj("stages",stages.size(),"decisions",assignments.size(),"paired_candidates",quorum.size(),
                "author_choices",1,"distinct_requests",requests.size(),"distinct_responses",responses.size(),"loaded",loaded);
    }
    public static void main(String[] args) throws Exception {
        if (args.length!=1) throw new IllegalArgumentException("Expected model-receipts.zip");
        try (var archive=new ZipFile(args[0])) {
            System.out.println(encode(verify(document(archive,"evidence.json"),document(archive,"models.json"))));
        }
    }
}
