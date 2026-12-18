package dev.prreview.review;

import dev.prreview.agent.Verification;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;
import java.io.*;
import java.util.*;

@RestController
public class RecordController {
    private final Archive archive;
    private final JobQueue queue;
    public RecordController(Archive archive,JobQueue queue){this.archive=archive;this.queue=queue;}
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

    @GetMapping("/api/admin/reviews")
    public Map<String,Object> list(@RequestParam(defaultValue="1") int page,
                                   @RequestParam(defaultValue="10") int size,
                                   @RequestParam(defaultValue="ALL") String status,
                                   @RequestParam(defaultValue="") String keyword) throws IOException {
        validatePage(page, size);
        return archive.page(page, size, status, keyword, false, null);
    }

    @GetMapping("/api/admin/verifications")
    public Map<String,Object> verifications(@RequestParam(defaultValue="1") int page,
                                            @RequestParam(defaultValue="10") int size,
                                            @RequestParam(defaultValue="ALL") String status,
                                            @RequestParam(defaultValue="") String keyword,
                                            @RequestParam(required=false) String reviewId) throws IOException {
        validatePage(page, size);
        return archive.page(page, size, status, keyword, true, reviewId);
    }

    @GetMapping("/api/admin/reviews/{id}")
    public ResponseEntity<Archive.Record> detail(@PathVariable String id) throws IOException {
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
        return ResponseEntity.of(archive.verification(id, index));
    }
}
