package dev.prreview.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.storage.JsonStore;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.*;

@Component
public class Archive {
    public record Issue(String path,Integer line,List<String> files,String rule,String severity,String problem) {}
    public record Record(String id,String repository,int number,String head,String status,String startedAt,long durationMs,
                         int modelCalls,int findingCount,String failure,List<Issue> findings,List<String> discarded) {}
    public record Published(String head,long id,Issue issue) {}
    public static class Session {
        public String head,completedAt; public Long summaryId;
        public Map<String,Published> published=new LinkedHashMap<>();
        public List<Issue> previousPr=List.of();
    }
    private final JsonStore store;
    private final Path data;
    public Archive(Policy policy,ObjectMapper mapper){data=policy.data;store=new JsonStore(mapper);}
    private Path session(Pull p){return data.resolve("sessions").resolve(p.repository()).resolve(p.number()+".json");}
    public Session load(Pull p)throws IOException{return store.read(session(p),Session.class).orElseGet(Session::new);}
    public void save(Pull p,Session s)throws IOException{store.write(session(p),s);}
    public void expire(Pull p)throws IOException{Files.deleteIfExists(session(p));}
    public void record(Record r)throws IOException{store.write(data.resolve("reviews").resolve(r.id()+".json"),r);}
    public Optional<Record> record(String id)throws IOException{
        if(!id.matches("[0-9a-f-]{36}"))return Optional.empty();
        return store.read(data.resolve("reviews").resolve(id+".json"),Record.class);
    }
    public List<Record> list()throws IOException{
        Path folder=data.resolve("reviews");if(!Files.isDirectory(folder))return List.of();
        List<Record> all=new ArrayList<>();
        try(var stream=Files.newDirectoryStream(folder,"*.json")){for(Path p:stream)store.read(p,Record.class).ifPresent(all::add);}
        all.sort(Comparator.comparing(Record::startedAt).reversed());return all;
    }
    public void prune(int days)throws IOException{
        Path folder=data.resolve("reviews");if(!Files.isDirectory(folder))return;
        Instant before=Instant.now().minus(Duration.ofDays(days));
        try(var stream=Files.newDirectoryStream(folder,"*.json")){for(Path p:stream)
            if(Files.getLastModifiedTime(p).toInstant().isBefore(before))Files.deleteIfExists(p);}
    }
}
