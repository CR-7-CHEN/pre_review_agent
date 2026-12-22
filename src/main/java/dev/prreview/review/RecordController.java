package dev.prreview.review;

import dev.prreview.agent.Verification;
import dev.prreview.space.SpaceRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;
import java.io.*;
import java.util.*;
import java.util.function.Supplier;

@RestController
public class RecordController {
    private final Supplier<Archive> archive;
    private final JobQueue queue;
    private final Supplier<PrStateSyncService> prStateSync;
    @Autowired
    public RecordController(SpaceRegistry spaces,JobQueue queue){
        this.queue=queue;archive=()->spaces.current().archive();prStateSync=()->spaces.current().prStates();
    }
    public RecordController(Archive archive,JobQueue queue){this(archive,queue,null);}
    public RecordController(Archive archive,JobQueue queue,PrStateSyncService prStateSync){
        this.archive=()->archive;this.queue=queue;this.prStateSync=()->prStateSync;
    }
    @GetMapping("/health") public ResponseEntity<Map<String,String>> health(){
        return queue.healthy()?ResponseEntity.ok(Map.of("status","ok")):ResponseEntity.status(503).body(Map.of("status","unavailable"));
    }
    private static final int MAX_PAGE_SIZE=50;
    private static void validatePage(int page, int size) {
        if (page < 1 || size < 1 || size > MAX_PAGE_SIZE) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }

    public Map<String,Object> list(int page, int size) throws IOException {
        return list(page, size, "ALL", "");
    }

    public Map<String,Object> list(int page, int size, String status, String keyword) throws IOException {
        return list(page, size, status, keyword, false);
    }

    @GetMapping("/api/admin/reviews")
    @SuppressWarnings("unchecked")
    public Map<String,Object> list(@RequestParam(defaultValue="1") int page,
                                   @RequestParam(defaultValue="10") int size,
                                   @RequestParam(defaultValue="ALL") String status,
                                   @RequestParam(defaultValue="") String keyword,
                                   @RequestParam(defaultValue="false") boolean sync) throws IOException {
        validatePage(page, size);
        Map<String,Object> result = archive.get().page(page, size, status, keyword, false, null);
        PrStateSyncService syncer = sync ? prStateSync.get() : null;
        if (syncer != null) {
            syncer.syncPageItems((List<Map<String,Object>>) result.get("items"));
        }
        return result;
    }

    @GetMapping("/api/admin/verifications")
    public Map<String,Object> verifications(@RequestParam(defaultValue="1") int page,
                                            @RequestParam(defaultValue="10") int size,
                                            @RequestParam(defaultValue="ALL") String status,
                                            @RequestParam(defaultValue="") String keyword,
                                            @RequestParam(required=false) String reviewId) throws IOException {
        validatePage(page, size);
        return archive.get().page(page, size, status, keyword, true, reviewId);
    }

    @GetMapping("/api/admin/reviews/{id}")
    public ResponseEntity<Archive.Record> detail(@PathVariable String id) throws IOException {
        Archive archive = this.archive.get();
        var found = archive.record(id);
        if (found.isEmpty()) return ResponseEntity.notFound().build();
        var r = found.get();
        String prState = archive.resolvePrState(r);
        return ResponseEntity.ok(new Archive.Record(r.id(), r.repository(),
            r.number(), r.head(), r.status(), r.startedAt(), r.durationMs(), r.modelCalls(), r.findingCount(),
            r.failure(), r.findings(), r.discarded(), r.ruleStats(), r.subagents(), r.platform(),
            r.gitlabOrigin(), r.sourceBranch(), r.targetBranch(), List.of(), prState));
    }

    @GetMapping("/api/admin/reviews/{id}/verifications/{index}")
    public ResponseEntity<Verification> verification(@PathVariable String id, @PathVariable int index) throws IOException {
        return ResponseEntity.of(archive.get().verification(id, index));
    }
}
