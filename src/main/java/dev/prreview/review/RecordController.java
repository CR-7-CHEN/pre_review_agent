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
        List<Archive.Record> all=archive.list();
        long from=(long)(page-1)*size;
        List<Map<String,Object>> items=from>=all.size()?List.of():all.subList((int)from,(int)Math.min(all.size(),from+size)).stream()
            .map(r->{
                Map<String,Object> item=new LinkedHashMap<>();
                item.put("id",r.id());item.put("repository",r.repository());item.put("number",r.number());item.put("head",r.head());
                item.put("platform",r.platform());
                if(r.gitlabOrigin()!=null)item.put("gitlabOrigin",r.gitlabOrigin());
                if(r.sourceBranch()!=null)item.put("sourceBranch",r.sourceBranch());
                if(r.targetBranch()!=null)item.put("targetBranch",r.targetBranch());
                item.put("status",r.status());item.put("startedAt",r.startedAt());item.put("durationMs",r.durationMs());
                item.put("modelCalls",r.modelCalls());item.put("findingCount",r.findingCount());item.put("failure",r.failure());
                return item;
            }).toList();
        return Map.of("items",items,"total",all.size(),"page",page,"size",size);
    }
    @GetMapping("/api/admin/reviews/{id}") public ResponseEntity<Archive.Record> detail(@PathVariable String id)throws IOException{
        return ResponseEntity.of(archive.record(id));
    }
}
