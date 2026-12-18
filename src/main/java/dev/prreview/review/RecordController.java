package dev.prreview.review;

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
    @GetMapping("/api/admin/reviews") public Map<String,Object> list(@RequestParam(defaultValue="1") int page,
                                                                    @RequestParam(defaultValue="10") int size)throws IOException{
        if(page<1||size<1||size>MAX_PAGE_SIZE)throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        List<Archive.Record> all=archive.list().stream().filter(r->!"CANCELLED".equals(r.status())).toList();
        Map<String,String> prStates=archive.prStates();
        long from=(long)(page-1)*size;
        List<Map<String,Object>> items=from>=all.size()?List.of():all.subList((int)from,(int)Math.min(all.size(),from+size)).stream()
            .map(r->{
                Map<String,Object> item=new LinkedHashMap<>();
                item.put("id",r.id());item.put("repository",r.repository());item.put("number",r.number());item.put("head",r.head());
                item.put("status",r.status());item.put("prState",Archive.resolvePrState(r,prStates));
                item.put("startedAt",r.startedAt());item.put("durationMs",r.durationMs());
                item.put("modelCalls",r.modelCalls());item.put("findingCount",r.findingCount());item.put("failure",r.failure());
                return item;
            }).toList();
        return Map.of("items",items,"total",all.size(),"page",page,"size",size);
    }
    @GetMapping("/api/admin/reviews/{id}") public ResponseEntity<Archive.Record> detail(@PathVariable String id)throws IOException{
        var found=archive.record(id);
        if(found.isEmpty())return ResponseEntity.notFound().build();
        var r=found.get();
        String prState=archive.resolvePrState(r);
        return ResponseEntity.ok(new Archive.Record(r.id(),r.repository(),r.number(),r.head(),r.status(),
            r.startedAt(),r.durationMs(),r.modelCalls(),r.findingCount(),r.failure(),r.findings(),r.discarded(),prState));
    }
}
