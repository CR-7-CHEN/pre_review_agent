package dev.prreview.review;

import org.springframework.web.bind.annotation.*;
import org.springframework.http.ResponseEntity;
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
    @GetMapping("/api/admin/reviews") public List<Map<String,Object>> list()throws IOException{
        return archive.list().stream().map(r->Map.<String,Object>of("id",r.id(),"repository",r.repository(),"number",r.number(),
            "head",r.head(),"status",r.status(),"startedAt",r.startedAt(),"durationMs",r.durationMs(),"modelCalls",r.modelCalls(),
            "findingCount",r.findingCount(),"failure",r.failure())).toList();
    }
    @GetMapping("/api/admin/reviews/{id}") public ResponseEntity<Archive.Record> detail(@PathVariable String id)throws IOException{
        return ResponseEntity.of(archive.record(id));
    }
}
