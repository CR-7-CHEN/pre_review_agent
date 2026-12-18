package dev.prreview.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.admin.*;
import dev.prreview.agent.*;
import dev.prreview.finding.*;
import dev.prreview.notify.*;
import dev.prreview.platform.*;
import dev.prreview.storage.JsonStore;
import dev.prreview.tools.ReviewTools;
import dev.prreview.workspace.SafeFiles;
import io.agentscope.core.state.AgentStateStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
import java.util.concurrent.*;

@Service
public class ReviewService {
    @FunctionalInterface public interface SourceFactory { ReviewSource open(Pull pull,String base)throws Exception; }
    @FunctionalInterface public interface Engine {
        Findings review(ModelSettings model,ReviewTools tools,String session,Object previous,Duration timeout,AtomicInteger calls)throws Exception;
    }
    @FunctionalInterface private interface SnapshotEngine {
        Findings review(RuleWorkspace.Snapshot rules,ModelSettings model,ReviewTools tools,String session,Object previous,Duration timeout,AtomicInteger calls)throws Exception;
    }
    private final Policy policy;
    private final PlatformClient platform;
    private final SettingsService settings;
    private final NotificationService notifications;
    private final Archive archive;
    private final SourceFactory sources;
    private final SnapshotEngine engine;
    private final RuleWorkspace rules;
    private final AgentStateStore agentState;
    private final OutcomeLedger ledger;
    private static final ScheduledExecutorService TIMERS=Executors.newSingleThreadScheduledExecutor(r->{
        Thread thread=new Thread(r,"review-deadlines");thread.setDaemon(true);return thread;
    });
    @Autowired
    public ReviewService(Policy policy,PlatformClient platform,SettingsService settings,NotificationService notifications,
                         Archive archive,ObjectMapper mapper,Environment env,RuleWorkspace rules)throws Exception {
        this.policy=policy;this.platform=platform;this.settings=settings;this.notifications=notifications;this.archive=archive;
        sources=(pull,base)->new RepoCheckout(policy,pull,base,settings.githubToken());
        this.rules=rules;
        var cipher=new SecretCipher(env.getProperty("APP_MASTER_KEY"));
        agentState=new EncryptedAgentStateStore(policy.data.resolve("agent-state"),cipher,new JsonStore(mapper));
        ledger=new OutcomeLedger(policy.data,cipher,new JsonStore(mapper),archive,notifications,mapper);
        engine=(snapshot,model,tools,session,previous,timeout,calls)->new ModelReview(mapper).run(
            ModelReview.model(model),tools,policy.data,snapshot.prompt(),session,previous,policy.rounds,timeout,calls,agentState);
    }
    public ReviewService(Policy policy,PlatformClient platform,SettingsService settings,NotificationService notifications,
                         Archive archive,SourceFactory sources,Engine engine)throws Exception {
        this.policy=policy;this.platform=platform;this.settings=settings;this.notifications=notifications;
        this.archive=archive;this.sources=sources;
        this.engine=(snapshot,model,tools,session,previous,timeout,calls)->engine.review(model,tools,session,previous,timeout,calls);
        rules=new RuleWorkspace(policy.data);agentState=null;
        byte[] key=new byte[32];new java.security.SecureRandom().nextBytes(key);var mapper=new ObjectMapper();
        ledger=new OutcomeLedger(policy.data,new SecretCipher(Base64.getEncoder().encodeToString(key)),new JsonStore(mapper),archive,notifications,mapper);
    }
    private boolean eligible(PlatformClient.Info info) {
        return info.open()&&!info.draft()&&(!info.fork()||policy.forks)&&settings.repositories().contains(info.pull().repository());
    }
    public void review(Pull job,BooleanSupplier active) {
        Instant start=Instant.now();
        AtomicInteger calls=new AtomicInteger();
        AtomicBoolean expired=new AtomicBoolean();
        String status="SUCCESS",failure="";
        List<Notice> notices=new ArrayList<>();
        List<String> discarded=new ArrayList<>();
        Pull pull=job;
        Archive.Session session=null;
        boolean prClosed=false;
        NotificationSettings notification=settings.notificationSnapshot();
        Thread current=Thread.currentThread();
        ScheduledFuture<?> timer=TIMERS.schedule(()->{expired.set(true);current.interrupt();},policy.seconds,TimeUnit.SECONDS);
        try {
            check(active,expired);
            PlatformClient.Info info=platform.info(job);
            prClosed=!info.open();
            archive.setPrState(info.pull().repository(),info.pull().number(),prClosed);
            if(!eligible(info))throw new Cancelled();
            pull=info.pull();
            session=archive.load(pull);
            if(pull.head().equals(session.head))throw new Cancelled();
            RuleWorkspace.Snapshot ruleSnapshot=rules.snapshot();
            if(ruleSnapshot.ruleIds().isEmpty())throw new NoRules();
            Map<String,Long> remote=platform.comments(pull);
            session.summaryId=remote.get("summary");
            Set<String> published=new HashSet<>(session.published.keySet());published.addAll(remote.keySet());
            ModelSettings model=settings.modelSnapshot();
            Map<String,String> skipped=new LinkedHashMap<>();
            boolean full;
            FindingFilter.FilterResult result;
            try(ReviewSource source=sources.open(pull,info.base())) {
                check(active,expired);
                String base=source.mergeBase(info.base(),pull.head());
                full=!source.ancestor(session.head,pull.head());
                var all=source.diff(base,pull.head(),policy.chars);
                var delta=full?all:source.diff(session.head,pull.head(),policy.chars);
                var selectedFull=DiffSelection.select(all,policy.files,policy.lines);
                var selectedDelta=DiffSelection.select(delta,policy.files,policy.lines);
                skipped.putAll(selectedFull.skipped());skipped.putAll(selectedDelta.skipped());
                source.export(pull.head());
                Set<String> changedPaths=new HashSet<>();all.forEach(f->changedPaths.add(f.path()));delta.forEach(f->changedPaths.add(f.path()));
                source.skipped().forEach((path,reason)->{if(changedPaths.contains(path))skipped.put(path,reason);});
                ReviewTools tools=new ReviewTools(new SafeFiles(source.root(),policy.chars,policy.grepLimit),
                    info.toolData(),selectedDelta.files(),selectedFull.files(),all,policy.chars);
                check(active,expired);
                Findings output=engine.review(ruleSnapshot,model,tools,pull.key(),
                    Map.of("lastReviewedHead",session.head==null?"":session.head,"published",session.published.values(),"previousPr",session.previousPr),
                    Duration.ofMillis(Math.max(1,policy.seconds*1000L-Duration.between(start,Instant.now()).toMillis())),calls);
                check(active,expired);
                result=new FindingFilter().filter(output,selectedDelta.files(),all,published,policy.comments,ruleSnapshot.ruleIds());
                discarded.addAll(result.discarded());skipped.putAll(tools.skipped());
            }
            for(var accepted:result.lines()) {
                assertOpen(pull,active,expired);
                long id=platform.publishLine(pull,accepted.finding(),accepted.key());
                var issue=issue(accepted.finding());
                session.published.put(accepted.key(),new Archive.Published(pull.head(),id,issue));
                notices.add(new Notice(issue,accepted.finding().suggestion(),accepted.finding().evidence()));archive.save(pull,session);
            }
            for(var finding:result.prFindings())notices.add(new Notice(issue(finding),finding.suggestion(),null));
            assertOpen(pull,active,expired);
            session.summaryId=platform.summary(pull,session.summaryId,summary(pull,full,result,skipped));
            session.head=pull.head();
            session.previousPr=result.prFindings().stream().map(ReviewService::issue).toList();
        } catch(Cancelled | RepoCheckout.StalePull e) {
            status="CANCELLED";failure="PR 已关闭、状态改变或已有更新提交";
        } catch(Exception e) {
            boolean interrupted=Thread.interrupted();
            status="FAILED";failure=safeFailure(e,expired.get(),interrupted);
            if(!active.getAsBoolean()) {status="CANCELLED";failure="PR 已关闭或评审被取消";}
            else {
                try {
                    PlatformClient.Info info=platform.info(pull);
                    prClosed=!info.open();
                    archive.setPrState(pull.repository(),pull.number(),prClosed);
                    if(info.open()) {
                        if(session==null)session=archive.load(pull);
                        Map<String,Long> comments=platform.comments(pull);
                        session.summaryId=comments.get("summary");
                        session.summaryId=platform.summary(pull,session.summaryId,
                            "评审未完成\n\n提交："+pull.head()+"\n\n原因："+failure+"\n\n已成功发布的行内意见保留，下次评审继续去重。");
                        archive.save(pull,session);
                    }
                } catch(Exception ignored) {
                    failure+="；GitHub 失败说明未能写入";
                }
            }
        } finally {
            timer.cancel(false);Thread.interrupted();
            if("CANCELLED".equals(status)) {
                if(session!=null) {
                    try { archive.save(pull,session); }
                    catch(java.io.IOException ignored) {}
                }
            } else {
                long duration=Duration.between(start,Instant.now()).toMillis();
                List<Archive.Issue> issues=notices.stream().map(Notice::issue).toList();
                var record=new Archive.Record(UUID.randomUUID().toString(),pull.repository(),pull.number(),pull.head(),status,
                    start.toString(),duration,calls.get(),issues.size(),failure,List.copyOf(issues),List.copyOf(discarded),
                    prClosed?"CLOSED":"OPEN");
                try { ledger.commit(pull,session,record,notification,statusLabel(status),notificationText(pull,status,failure,notices)); }
                catch(java.io.IOException e){throw new IllegalStateException("评审结果保存失败");}
            }
        }
    }
    private void assertOpen(Pull p,BooleanSupplier active,AtomicBoolean expired)throws Exception {
        check(active,expired);var info=platform.info(p);
        archive.setPrState(p.repository(),p.number(),!info.open());
        if(!eligible(info))throw new Cancelled();
    }
    private static void check(BooleanSupplier active,AtomicBoolean expired) {
        if(!active.getAsBoolean())throw new Cancelled();
        if(expired.get()||Thread.currentThread().isInterrupted())throw new IllegalStateException("评审超时或停止");
    }
    private static String safeFailure(Exception e,boolean expired,boolean interrupted) {
        if(e instanceof NoRules)return "未配置评审规则";
        if(expired||interrupted||e instanceof TimeoutException)return "评审超时或服务正在停止";
        if(e instanceof GitHubClient.PlatformException)return e.getMessage();
        if(e instanceof AdminException)return "模型尚未配置或配置不可用";
        if(e instanceof com.fasterxml.jackson.core.JsonProcessingException)return "模型输出结构无效";
        return "评审失败：模型请求、轮数上限、检出或状态处理未完成";
    }
    public void expire(Pull pull)throws Exception {
        archive.expire(pull);if(agentState!=null)agentState.delete("reviewer",ModelReview.runtimeSession(pull.key()));
    }
    public void recoverDeliveries()throws java.io.IOException{ledger.recover();}
    private static Archive.Issue issue(LineFinding f){return new Archive.Issue(f.path(),f.line(),List.of(),f.rule(),f.severity(),ReviewProblem.line(f));}
    private static Archive.Issue issue(PrFinding f){return new Archive.Issue(null,null,f.files(),f.rule(),f.severity(),ReviewProblem.pr(f));}
    private static String counts(List<Archive.Issue> issues) {
        return String.join("，",List.of("P0","P1","P2").stream()
            .map(level->level+" "+issues.stream().filter(f->level.equals(f.severity())).count()+" 条").toList());
    }
    private static String statusLabel(String status) {
        return switch(status){case "SUCCESS"->"评审完成";case "CANCELLED"->"评审已取消";default->"评审失败";};
    }
    private static String summary(Pull pull,boolean full,FindingFilter.FilterResult result,Map<String,String> skipped) {
        List<Archive.Issue> issues=new ArrayList<>();result.lines().forEach(f->issues.add(issue(f.finding())));result.prFindings().forEach(f->issues.add(issue(f)));
        StringBuilder text=new StringBuilder("评审完成\n\n提交：").append(pull.head()).append("\n\n评审范围：").append(full?"全量评审":"增量行级评审，PR 级意见按全量最新状态判断")
            .append("\n\n本次意见：").append(counts(issues));
        if(issues.isEmpty())text.append("\n\n未发现不符合项");
        for(PrFinding f:result.prFindings())text.append("\n\n- [").append(f.severity()).append("][").append(f.rule()).append("] ")
            .append(f.reason()).append("\n  文件：").append(String.join(", ",f.files())).append("\n  建议：").append(f.suggestion());
        if(!skipped.isEmpty()) {text.append("\n\n跳过或截断（这些文件不代表没有问题）：");skipped.forEach((path,why)->text.append("\n- ").append(path).append("：").append(why));}
        text.append("\n\n证据过滤丢弃：").append(result.discarded().size());
        return text.toString();
    }
    private record Notice(Archive.Issue issue,String suggestion,String evidence) {}
    private static final int MIN_EVIDENCE_LINE=6;
    private static String omitEvidence(String suggestion,String evidence) {
        if(evidence==null)return suggestion;
        String result=suggestion;
        for(String line:evidence.split("\\R")) {
            String code=line.strip();
            if(code.length()>=MIN_EVIDENCE_LINE)result=result.replace(code,"（证据代码已省略）");
        }
        return result;
    }
    private static String notificationText(Pull pull,String status,String failure,List<Notice> notices) {
        List<Archive.Issue> issues=notices.stream().map(Notice::issue).toList();
        StringBuilder text=new StringBuilder(pull.url()).append("\n提交：").append(pull.head()).append("\n").append(statusLabel(status)).append("\n").append(counts(issues));
        if(!failure.isBlank())text.append("\n原因：").append(failure);
        if(issues.isEmpty()&&status.equals("SUCCESS"))text.append("\n未发现不符合项");
        for(var notice:notices) {
            var f=notice.issue();
            text.append("\n[").append(f.severity()).append("][").append(f.rule()).append("] ")
                .append(f.line()==null?String.join(", ",f.files()):f.path()+":"+f.line()).append(" ").append(f.problem());
            if(notice.suggestion()!=null&&!notice.suggestion().isBlank())
                text.append("\n  建议：").append(omitEvidence(notice.suggestion(),notice.evidence()).strip().replace("\n","\n    "));
        }
        return text.toString();
    }
    private static class Cancelled extends RuntimeException {}
    private static class NoRules extends RuntimeException {}
}
