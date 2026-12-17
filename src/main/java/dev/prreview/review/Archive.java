package dev.prreview.review;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.agent.SubagentReview;
import dev.prreview.agent.Verification;
import dev.prreview.finding.FindingFilter;
import dev.prreview.platform.Platform;
import dev.prreview.storage.JsonStore;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.*;

@Component
public class Archive {
    public record Issue(String path,Integer line,List<String> files,String rule,String severity,String problem,String evidence) {
        public Issue(String path,Integer line,List<String> files,String rule,String severity,String problem) {
            this(path,line,files,rule,severity,problem,null);
        }
    }
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Record(String id,String repository,int number,String head,String status,String startedAt,long durationMs,
                         int modelCalls,int findingCount,String failure,List<Issue> findings,List<String> discarded,
                         Map<String,FindingFilter.RuleStat> ruleStats,List<SubagentReview.SubagentMetric> subagents,
                         String platform,String gitlabOrigin,String sourceBranch,String targetBranch,List<Verification> verifications) {
        public Record(String id,String repository,int number,String head,String status,String startedAt,long durationMs,
                      int modelCalls,int findingCount,String failure,List<Issue> findings,List<String> discarded,
                      Map<String,FindingFilter.RuleStat> ruleStats,List<SubagentReview.SubagentMetric> subagents,
                      String platform,String gitlabOrigin,String sourceBranch,String targetBranch) {
            this(id,repository,number,head,status,startedAt,durationMs,modelCalls,findingCount,failure,findings,discarded,
                ruleStats,subagents,platform,gitlabOrigin,sourceBranch,targetBranch,List.of());
        }
        public Record {
            verifications = verifications == null ? List.of() : List.copyOf(verifications);
            findings = findings == null ? List.of() : List.copyOf(findings);
            discarded = discarded == null ? List.of() : List.copyOf(discarded);
            ruleStats = ruleStats == null ? Map.of() : Map.copyOf(ruleStats);
            subagents = subagents == null ? List.of() : List.copyOf(subagents);
            platform = Platform.GITLAB.name().equals(platform) ? Platform.GITLAB.name() : Platform.GITHUB.name();
            sourceBranch = sourceBranch == null || sourceBranch.isBlank() ? null : sourceBranch;
            targetBranch = targetBranch == null || targetBranch.isBlank() ? null : targetBranch;
        }
        public Record(String id,String repository,int number,String head,String status,String startedAt,long durationMs,
                      int modelCalls,int findingCount,String failure,List<Issue> findings,List<String> discarded,
                      Map<String,FindingFilter.RuleStat> ruleStats,List<SubagentReview.SubagentMetric> subagents,String platform,String gitlabOrigin) {
            this(id,repository,number,head,status,startedAt,durationMs,modelCalls,findingCount,failure,findings,discarded,ruleStats,subagents,platform,gitlabOrigin,null,null);
        }
        public Record(String id,String repository,int number,String head,String status,String startedAt,long durationMs,
                      int modelCalls,int findingCount,String failure,List<Issue> findings,List<String> discarded,
                      Map<String,FindingFilter.RuleStat> ruleStats,List<SubagentReview.SubagentMetric> subagents) {
            this(id,repository,number,head,status,startedAt,durationMs,modelCalls,findingCount,failure,findings,discarded,ruleStats,subagents,null,null);
        }
        public Record(String id,String repository,int number,String head,String status,String startedAt,long durationMs,
                      int modelCalls,int findingCount,String failure,List<Issue> findings,List<String> discarded,
                      Map<String,FindingFilter.RuleStat> ruleStats) {
            this(id,repository,number,head,status,startedAt,durationMs,modelCalls,findingCount,failure,findings,discarded,ruleStats,List.of());
        }
        public Record(String id,String repository,int number,String head,String status,String startedAt,long durationMs,
                      int modelCalls,int findingCount,String failure,List<Issue> findings,List<String> discarded) {
            this(id,repository,number,head,status,startedAt,durationMs,modelCalls,findingCount,failure,findings,discarded,Map.of(),List.of());
        }
    }
    public record Published(String head,long id,Issue issue) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Session {
        public String head,completedAt,targetBranch,lastSummary; public Long summaryId;
        public Map<String,Published> published=new LinkedHashMap<>();
        public List<Issue> previousPr=List.of();
    }
    private final JsonStore store;
    private final Path data;
    private RecordIndex index;
    public Archive(Policy policy,ObjectMapper mapper){data=policy.data;store=new JsonStore(mapper);}
    private Path session(Pull p){
        if (p.gitlabOrigin()!=null)
            return data.resolve("sessions-gitlab-scoped").resolve(p.instanceId()).resolve(p.repository()).resolve(p.number()+".json");
        String root=p.platform()==Platform.GITLAB?"sessions-gitlab":"sessions";
        return data.resolve(root).resolve(p.repository()).resolve(p.number()+".json");
    }
    public Session load(Pull p)throws IOException{return store.read(session(p),Session.class).orElseGet(Session::new);}
    public void save(Pull p,Session s)throws IOException{store.write(session(p),s);}
    public void expire(Pull p)throws IOException{Files.deleteIfExists(session(p));}
    public synchronized void record(Record r)throws IOException {
        store.write(data.resolve("reviews").resolve(r.id()+".json"),r);
        if(index!=null)index.put(r);
    }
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
    private RecordIndex index() throws IOException {
        if (index != null) return index;
        var loaded = new RecordIndex();
        Path folder = data.resolve("reviews");
        if (Files.isDirectory(folder)) {
            try (var stream = Files.newDirectoryStream(folder, "*.json")) {
                for (Path path : stream) store.read(path, Record.class).ifPresent(loaded::put);
            }
        }
        index = loaded;
        return index;
    }

    synchronized Map<String,Object> page(int page, int size, String status, String keyword,
                                         boolean verifications, String reviewId) throws IOException {
        return index().page(page, size, status, keyword, verifications, reviewId);
    }

    public synchronized Map<String,FindingFilter.RuleStat> ruleStats() throws IOException {
        return index().ruleStats();
    }

    public synchronized void prune(int days) throws IOException {
        Path folder = data.resolve("reviews");
        if (!Files.isDirectory(folder)) return;
        Instant before = Instant.now().minus(Duration.ofDays(days));
        try (var stream = Files.newDirectoryStream(folder, "*.json")) {
            for (Path path : stream) {
                if (Files.getLastModifiedTime(path).toInstant().isBefore(before)) {
                    Files.deleteIfExists(path);
                    if (index != null) index.remove(path.getFileName().toString().replace(".json", ""));
                }
            }
        }
    }
}
