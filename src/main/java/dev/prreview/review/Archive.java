package dev.prreview.review;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.agent.SubagentReview;
import dev.prreview.agent.Verification;
import dev.prreview.finding.FindingFilter;
import dev.prreview.platform.Platform;
import dev.prreview.storage.DatabaseStore;
import dev.prreview.storage.JsonStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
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
                         String platform,String gitlabOrigin,String sourceBranch,String targetBranch,List<Verification> verifications,
                         String prState) {
        public Record(String id,String repository,int number,String head,String status,String startedAt,long durationMs,
                      int modelCalls,int findingCount,String failure,List<Issue> findings,List<String> discarded,
                      Map<String,FindingFilter.RuleStat> ruleStats,List<SubagentReview.SubagentMetric> subagents,
                      String platform,String gitlabOrigin,String sourceBranch,String targetBranch,List<Verification> verifications) {
            this(id,repository,number,head,status,startedAt,durationMs,modelCalls,findingCount,failure,findings,discarded,
                ruleStats,subagents,platform,gitlabOrigin,sourceBranch,targetBranch,verifications,"OPEN");
        }
        public Record(String id,String repository,int number,String head,String status,String startedAt,long durationMs,
                      int modelCalls,int findingCount,String failure,List<Issue> findings,List<String> discarded,
                      Map<String,FindingFilter.RuleStat> ruleStats,List<SubagentReview.SubagentMetric> subagents,
                      String platform,String gitlabOrigin,String sourceBranch,String targetBranch) {
            this(id,repository,number,head,status,startedAt,durationMs,modelCalls,findingCount,failure,findings,discarded,
                ruleStats,subagents,platform,gitlabOrigin,sourceBranch,targetBranch,List.of(),"OPEN");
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
            prState = "CLOSED".equals(prState) ? "CLOSED" : "OPEN";
        }
        public Record withPrState(String nextState) {
            String normalized = "CLOSED".equals(nextState) ? "CLOSED" : "OPEN";
            if (normalized.equals(prState)) return this;
            return new Record(id,repository,number,head,status,startedAt,durationMs,modelCalls,findingCount,failure,
                findings,discarded,ruleStats,subagents,platform,gitlabOrigin,sourceBranch,targetBranch,verifications,normalized);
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
    private static final TypeReference<Map<String,String>> PR_STATE_MAP = new TypeReference<>() {};
    private final JsonStore store;
    private final ObjectMapper mapper;
    private final Path data;
    private final DatabaseStore db;
    private RecordIndex index;
    @Autowired
    public Archive(Policy policy,ObjectMapper mapper,ObjectProvider<DatabaseStore> dbProvider){
        this(policy,mapper,dbProvider.getIfAvailable());
    }
    public Archive(Policy policy,ObjectMapper mapper){this(policy,mapper,(DatabaseStore)null);}
    public Archive(Policy policy,ObjectMapper mapper,DatabaseStore db){data=policy.data;this.mapper=mapper;store=new JsonStore(mapper);this.db=db;}

    public static String prKey(Pull pull) {
        return pull.key();
    }

    public static String prKey(Record r) {
        return prKey(r.platform(), r.gitlabOrigin(), r.repository(), r.number());
    }

    public static String prKey(String platform, String gitlabOrigin, String repository, int number) {
        String repo = repository == null ? "" : repository.toLowerCase(Locale.ROOT);
        if (Platform.GITLAB.name().equals(platform)) {
            if (gitlabOrigin != null && !gitlabOrigin.isBlank()) return "gitlab@" + gitlabOrigin + "|" + repo + "!" + number;
            return "gitlab:" + repo + "!" + number;
        }
        return repo + "#" + number;
    }

    private Path prStatesFile() { return data.resolve("pr-states.json"); }

    private Map<String,String> readFilePrStates() throws IOException {
        Path file = prStatesFile();
        if (!Files.exists(file)) return new LinkedHashMap<>();
        return new LinkedHashMap<>(mapper.readValue(file.toFile(), PR_STATE_MAP));
    }

    public synchronized void setPrState(Pull pull, boolean closed) throws IOException {
        setPrState(prKey(pull), closed);
    }

    public synchronized void setPrState(String key, boolean closed) throws IOException {
        String next = closed ? "CLOSED" : "OPEN";
        if (db != null) {
            db.setPrState(key, next);
            return;
        }
        Map<String,String> states = readFilePrStates();
        if (!next.equals(states.get(key))) {
            states.put(key, next);
            store.write(prStatesFile(), states);
        }
        if (index != null) index.setPrState(key, next);
    }

    public synchronized Map<String,String> prStates() throws IOException {
        if (db != null) return Map.copyOf(db.loadPrStates());
        return Map.copyOf(readFilePrStates());
    }

    public synchronized String resolvePrState(Record r) throws IOException {
        if (r == null) return "OPEN";
        String key = prKey(r);
        if (db != null) return db.loadPrState(key).orElse(r.prState());
        String stored = readFilePrStates().get(key);
        return stored != null ? stored : r.prState();
    }
    private Path session(Pull p){
        if (p.gitlabOrigin()!=null)
            return data.resolve("sessions-gitlab-scoped").resolve(p.instanceId()).resolve(p.repository()).resolve(p.number()+".json");
        String root=p.platform()==Platform.GITLAB?"sessions-gitlab":"sessions";
        return data.resolve(root).resolve(p.repository()).resolve(p.number()+".json");
    }
    public Session load(Pull p)throws IOException{
        if(db!=null) return db.loadSession(p).orElseGet(Session::new);
        return store.read(session(p),Session.class).orElseGet(Session::new);
    }
    public void save(Pull p,Session s)throws IOException{
        if(db!=null) { db.saveSession(p,s); return; }
        store.write(session(p),s);
    }
    public void expire(Pull p)throws IOException{
        if(db!=null) { db.deleteSession(p); return; }
        Files.deleteIfExists(session(p));
    }
    public synchronized void record(Record r)throws IOException {
        if(db!=null) { db.upsertReview(r); return; }
        store.write(data.resolve("reviews").resolve(r.id()+".json"),r);
        if(index!=null)index.put(r);
    }
    public Optional<Record> record(String id)throws IOException{
        if(!id.matches("[0-9a-f-]{36}"))return Optional.empty();
        if(db!=null) return db.findReview(id);
        return store.read(data.resolve("reviews").resolve(id+".json"),Record.class);
    }
    public Optional<Verification> verification(String id, int itemIndex) throws IOException {
        if(!id.matches("[0-9a-f-]{36}") || itemIndex < 0) return Optional.empty();
        if(db!=null) return db.findVerification(id, itemIndex);
        return record(id).map(Record::verifications)
            .filter(list -> itemIndex < list.size())
            .map(list -> list.get(itemIndex));
    }
    public List<Record> list()throws IOException{
        if(db!=null) return db.listReviews();
        Path folder=data.resolve("reviews");if(!Files.isDirectory(folder))return List.of();
        List<Record> all=new ArrayList<>();
        try(var stream=Files.newDirectoryStream(folder,"*.json")){for(Path p:stream)store.read(p,Record.class).ifPresent(all::add);}
        all.sort(Comparator.comparing(Record::startedAt).reversed());return all;
    }
    private RecordIndex index() throws IOException {
        if (index != null) return index;
        var loaded = new RecordIndex();
        loaded.setPrStates(readFilePrStates());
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
        if (db != null) {
            return verifications
                ? db.pageVerifications(page, size, status, keyword, reviewId)
                : db.pageReviews(page, size, status, keyword);
        }
        return index().page(page, size, status, keyword, verifications, reviewId);
    }

    public synchronized Map<String,FindingFilter.RuleStat> ruleStats() throws IOException {
        if (db != null) return db.ruleStats();
        return index().ruleStats();
    }

    public synchronized void prune(int days) throws IOException {
        Instant before = Instant.now().minus(Duration.ofDays(days));
        if (db != null) {
            db.pruneReviewsBefore(before.toEpochMilli());
            return;
        }
        Path folder = data.resolve("reviews");
        if (!Files.isDirectory(folder)) return;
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
