package qa.agent;

import java.util.*;
import java.util.concurrent.*;
import static qa.protocol.Json.*;

/** One trusted worker with independent per-project sessions. Availability probes are
 * read-only. Only one selected project gets a lease and private capability at a time. */
public final class ProjectPool implements AutoCloseable {
    private final List<SequentialClient> projects;
    private final ExecutorService probes=Executors.newVirtualThreadPerTaskExecutor();
    private int cursor;
    private SequentialClient current;
    public ProjectPool(List<SequentialClient> projects) {
        check(!projects.isEmpty() && projects.size()<=64 && new HashSet<>(projects).size()==projects.size(),400,"INVALID_PROJECT_POOL");
        this.projects=List.copyOf(projects);
    }
    public Optional<Obj> acquire() throws Exception {
        if (current!=null) return Optional.of(current.whoami());
        List<Future<Boolean>> responses=new ArrayList<>();
        for (var project:projects) responses.add(probes.submit(project::available));
        Exception unavailable=null;
        for (int j=0;j<projects.size();j++) {
            int i=(cursor+j)%projects.size();
            try {
                if (!responses.get(i).get()) continue;
            } catch (ExecutionException error) { unavailable=error; continue; }
            var candidate=projects.get(i);
            // A network error during acquisition can leave an outstanding lease.
            // Stay with that project until rediscovery resolves the outcome.
            current=candidate;
            try {
                Obj card=candidate.whoami();
                cursor=(i+1)%projects.size();
                return Optional.of(card);
            } catch (Fault failure) {
                if (failure.status!=404 && failure.status!=409) throw failure;
                current=null;
            }
        }
        if (unavailable!=null) throw unavailable;
        return Optional.empty();
    }
    public SequentialClient selected() {
        check(current!=null,409,"NO_SESSION");
        return current;
    }
    public Obj submit(Obj body) throws Exception {
        Obj result=selected().submit(body);
        current=null;
        return result;
    }
    public void close() {
        probes.close();
        projects.forEach(SequentialClient::close);
        current=null;
    }
}
