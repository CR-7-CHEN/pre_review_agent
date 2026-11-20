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
    @FunctionalInterface private interface FullSourceFactory { ReviewSource open(Pull pull,String base,String targetBranch)throws Exception; }
    @FunctionalInterface public interface Engine {
        Findings review(ModelSettings model,ReviewTools tools,String session,Object previous,Duration timeout,AtomicInteger calls)throws Exception;
    }
    @FunctionalInterface public interface SnapshotEngine {
        Findings review(RuleWorkspace.Snapshot rules,ModelSettings model,ReviewTools tools,String session,Object previous,Duration timeout,AtomicInteger calls)throws Exception;
    }
    @FunctionalInterface private interface FullEngine {
        SubagentReview.Result review(RuleWorkspace.Snapshot rules,List<ChangedFile> reviewable,ModelSettings model,ReviewTools tools,String session,Object previous,Duration timeout,AtomicInteger calls,BooleanSupplier expired)throws Exception;
    }
    private static final long DIFF_READY_TIMEOUT_MS=30_000L;
    private final Policy policy;
    private final PlatformClient platform;
    private final SettingsService settings;
    private final NotificationService notifications;
    private final Archive archive;
    private final FullSourceFactory sources;
    private final FullEngine engine;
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
        sources=(pull,base,targetBranch)->{
            if(pull.platform()==Platform.GITLAB) {
                var connection=settings.gitlabConnection();
                connection.requireOrigin(pull);
                return new RepoCheckout(policy,pull,base,targetBranch,connection.token(),connection.origin());
            }
            return new RepoCheckout(policy,pull,base,targetBranch,settings.githubToken(),null);
        };
        this.rules=rules;
        var cipher=new SecretCipher(env.getProperty("APP_MASTER_KEY"));
        agentState=new EncryptedAgentStateStore(policy.data.resolve("agent-state"),cipher,new JsonStore(mapper));
        ledger=new OutcomeLedger(policy.data,cipher,new JsonStore(mapper),archive,notifications,mapper);
        var coordinator=new SubagentReview(mapper,new ModelGate(policy.modelConcurrency));
        engine=(snapshot,reviewable,model,tools,session,previous,timeout,calls,expired)->coordinator.run(
            ModelReview.model(model),tools,policy.data,rules.subagentsDirectory(),snapshot,reviewable,session,previous,policy.rounds,timeout,calls,agentState,expired);
    }
    public ReviewService(Policy policy,PlatformClient platform,SettingsService settings,NotificationService notifications,
                         Archive archive,SourceFactory sources,Engine engine)throws Exception {
        this(policy,platform,settings,notifications,archive,new RuleWorkspace(policy.data),sources,
            (snapshot,model,tools,session,previous,timeout,calls)->engine.review(model,tools,session,previous,timeout,calls));
    }
    public ReviewService(Policy policy,PlatformClient platform,SettingsService settings,NotificationService notifications,
                         Archive archive,RuleWorkspace rules,SourceFactory sources,SnapshotEngine engine)throws Exception {
        this.policy=policy;this.platform=platform;this.settings=settings;this.notifications=notifications;
        this.archive=archive;this.sources=(pull,base,diffBase)->sources.open(pull,base);this.rules=rules;agentState=null;
        this.engine=(snapshot,reviewable,model,tools,session,previous,timeout,calls,expired)->new SubagentReview.Result(
            engine.review(snapshot,model,tools,session,previous,timeout,calls),List.of());
        byte[] key=new byte[32];new java.security.SecureRandom().nextBytes(key);var mapper=new ObjectMapper();
        ledger=new OutcomeLedger(policy.data,new SecretCipher(Base64.getEncoder().encodeToString(key)),new JsonStore(mapper),archive,notifications,mapper);
    }
    protected String baseCommit(PlatformClient.Info info) throws Exception { return platform.targetCommit(info); }
    private boolean eligible(PlatformClient.Info info) {
        return info.open()&&!info.draft()&&(!info.fork()||policy.forks)&&SettingsService.allows(settings.repositories(),info.pull());
    }
    public void review(Pull job,BooleanSupplier active) {
        Instant start=Instant.now();
        AtomicInteger calls=new AtomicInteger();
        AtomicBoolean expired=new AtomicBoolean();
        String status="SUCCESS",failure="";
        List<Notice> notices=new ArrayList<>();
        List<String> discarded=new ArrayList<>();
        Map<String,FindingFilter.RuleStat> ruleStats=Map.of();
        List<SubagentReview.SubagentMetric> subagentMetrics=List.of();
        Pull pull=job;
        Archive.Session session=null;
        String reviewedTarget=null;
        NotificationSettings notification=settings.notificationSnapshot();
        Thread current=Thread.currentThread();
        ScheduledFuture<?> timer=TIMERS.schedule(()->{expired.set(true);current.interrupt();},policy.seconds,TimeUnit.SECONDS);
        try {
            PlatformClient.Info info=awaitDiffInfo(job,active,expired);
            pull=info.pull();
            reviewedTarget=info.targetBranch();
            session=archive.load(pull);
            boolean retargeted=session.head!=null && (session.targetBranch==null || !session.targetBranch.equals(reviewedTarget));
            if(pull.head().equals(session.head)&&!retargeted)throw new Cancelled();
            RuleWorkspace.Snapshot globalRules=rules.snapshot();
            Map<String,String> skipped=new LinkedHashMap<>();
            boolean full;
            FindingFilter.FilterResult result;
            Map<String,String> fullPatches=new HashMap<>();
            String targetBase=baseCommit(info);
            try(ReviewSource source=sources.open(pull,targetBase,info.targetBranch())) {
                check(active,expired);
                var repoRules=RepoRuleLoader.load(pull.repository(),source.targetRules(targetBase));
                var ruleSnapshot=globalRules.withRepoRules(repoRules);
                if(ruleSnapshot.ruleIds().isEmpty())throw new NoRules();
                ModelSettings model=settings.modelSnapshot();
                Map<String,Long> remote=platform.comments(pull);
                session.summaryId=remote.get("summary");
                Set<String> published=new HashSet<>(session.published.keySet());published.addAll(remote.keySet());
                String base=pull.platform()==Platform.GITLAB?info.base():source.mergeBase(targetBase,pull.head());
                full=retargeted||!source.ancestor(session.head,pull.head());
                var all=source.diff(base,pull.head(),policy.chars);
                all.forEach(f->{if(f.patch()!=null)fullPatches.put(f.path(),f.patch());});
                var delta=full?all:source.diff(session.head,pull.head(),policy.chars);
                var selectedFull=DiffSelection.select(all,policy.files,policy.lines);
                var selectedDelta=DiffSelection.select(delta,policy.files,policy.lines);
                skipped.putAll(selectedFull.skipped());skipped.putAll(selectedDelta.skipped());
                source.export(pull.head());
                Set<String> changedPaths=new HashSet<>();all.forEach(f->changedPaths.add(f.path()));delta.forEach(f->changedPaths.add(f.path()));
                source.skipped().forEach((path,reason)->{if(changedPaths.contains(path))skipped.put(path,reason);});
                ReviewTools tools=new ReviewTools(new SafeFiles(source.root(),policy.chars,policy.grepLimit),
                    info.toolData(),selectedDelta.files(),selectedFull.files(),all,policy.chars);
                Map<String,ChangedFile> reviewableMap=new LinkedHashMap<>();
                selectedFull.files().forEach(f->reviewableMap.put(f.path(),f));
                selectedDelta.files().forEach(f->reviewableMap.put(f.path(),f));
                check(active,expired);
                SubagentReview.Result subResult=engine.review(ruleSnapshot,List.copyOf(reviewableMap.values()),model,tools,pull.key(),
                    Map.of("lastReviewedHead",session.head==null?"":session.head,"published",session.published.values(),"previousPr",session.previousPr),
                    Duration.ofMillis(Math.max(1,policy.seconds*1000L-Duration.between(start,Instant.now()).toMillis())),calls,expired::get);
                Findings output=subResult.findings();
                subagentMetrics=subResult.metrics();
                check(active,expired);
                result=new FindingFilter().filter(output,selectedDelta.files(),all,published,policy.comments,ruleSnapshot.ruleIds());
                discarded.addAll(result.discarded());discarded.addAll(subResult.discarded());
                ruleStats=mergeOutOfScope(result.ruleStats(),subResult.outOfScope(),ruleSnapshot.ruleIds());skipped.putAll(tools.skipped());
            }
            for(var accepted:result.lines()) {
                assertOpen(pull,reviewedTarget,active,expired);
                var finding=accepted.finding();
                long id=platform.publishLine(pull,finding,accepted.key(),DiffLines.oldLine(fullPatches.get(finding.path()),finding.line()));
                var issue=issue(accepted.finding());
                session.published.put(accepted.key(),new Archive.Published(pull.head(),id,issue));
                notices.add(new Notice(issue,accepted.finding().suggestion(),accepted.finding().evidence()));archive.save(pull,session);
            }
            for(var finding:result.prFindings())notices.add(new Notice(issue(finding),finding.suggestion(),null));
            assertOpen(pull,reviewedTarget,active,expired);
            session.summaryId=platform.summary(pull,session.summaryId,summary(pull,full,result,discarded.size(),skipped));
            session.head=pull.head();
            session.targetBranch=info.targetBranch();
            session.previousPr=result.prFindings().stream().map(ReviewService::issue).toList();
        } catch(Cancelled | RepoCheckout.StalePull e) {
            status="CANCELLED";failure="PR 已关闭、状态改变或已有更新提交";
        } catch(SettingsService.GitlabInstanceChanged e) {
            status="CANCELLED";failure=e.getMessage();
        } catch(Exception e) {
            boolean interrupted=Thread.interrupted();
            if(e instanceof SubagentReview.Failed failed)subagentMetrics=failed.metrics();
            status="FAILED";failure=safeFailure(e,expired.get(),interrupted);
            if(!active.getAsBoolean()) {status="CANCELLED";failure="PR 已关闭或评审被取消";}
            else {
                try {
                    PlatformClient.Info info=platform.info(pull);
                    if(eligible(info) && info.pull().head().equals(pull.head()) && active.getAsBoolean()
                            && (reviewedTarget==null || Objects.equals(reviewedTarget,info.targetBranch()))) {
                        if(session==null)session=archive.load(pull);
                        Map<String,Long> comments=platform.comments(pull);
                        session.summaryId=comments.get("summary");
                        session.summaryId=platform.summary(pull,session.summaryId,
                            "评审未完成\n\n提交："+pull.head()+"\n\n原因："+failure+"\n\n已成功发布的行内意见保留，下次评审继续去重。");
                        archive.save(pull,session);
                    }
                } catch(Exception ignored) {
                    failure+="；"+(pull.platform()==Platform.GITLAB?"GitLab":"GitHub")+" 失败说明未能写入";
                }
            }
        } finally {
            timer.cancel(false);Thread.interrupted();
            long duration=Duration.between(start,Instant.now()).toMillis();
            List<Archive.Issue> issues=notices.stream().map(Notice::issue).toList();
            var record=new Archive.Record(UUID.randomUUID().toString(),pull.repository(),pull.number(),pull.head(),status,
                start.toString(),duration,calls.get(),issues.size(),failure,List.copyOf(issues),List.copyOf(discarded),
                ruleStats,subagentMetrics,pull.platform().name(),pull.gitlabOrigin());
            try { ledger.commit(pull,session,record,notification,statusLabel(status),notificationText(pull,status,failure,notices)); }
            catch(java.io.IOException e){throw new IllegalStateException("评审结果保存失败");}
        }
    }
    private PlatformClient.Info awaitDiffInfo(Pull pull,BooleanSupplier active,AtomicBoolean expired)throws Exception {
        long backoffMs=250;
        long waitDeadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(Math.min(DIFF_READY_TIMEOUT_MS,policy.seconds*1000L));
        while(true) {
            check(active,expired);
            var info=platform.info(pull);
            if(!eligible(info))throw new Cancelled();
            if(info.base()!=null)return info;
            long remainingMs=TimeUnit.NANOSECONDS.toMillis(waitDeadline-System.nanoTime());
            if(remainingMs<=0)throw new PlatformClient.PlatformException("等待 GitLab Diff 就绪超时，请稍后重试");
            TimeUnit.MILLISECONDS.sleep(Math.min(backoffMs,remainingMs));
            backoffMs=Math.min(backoffMs*2,2000);
        }
    }
    private void assertOpen(Pull p,String targetBranch,BooleanSupplier active,AtomicBoolean expired)throws Exception {
        check(active,expired);var info=platform.info(p);
        check(active,expired);
        if(!eligible(info)||!info.pull().head().equals(p.head())||!Objects.equals(targetBranch,info.targetBranch()))throw new Cancelled();
    }
    private static void check(BooleanSupplier active,AtomicBoolean expired) {
        if(!active.getAsBoolean())throw new Cancelled();
        if(expired.get()||Thread.currentThread().isInterrupted())throw new IllegalStateException("评审超时或停止");
    }
    private static String safeFailure(Exception e,boolean expired,boolean interrupted) {
        if(e instanceof NoRules)return "未配置评审规则";
        if(e instanceof SubagentReview.Failed)return e.getMessage();
        if(expired||interrupted||e instanceof TimeoutException)return "评审超时或服务正在停止";
        if(e instanceof PlatformClient.PlatformException)return e.getMessage();
        if(e instanceof AdminException)return "模型尚未配置或配置不可用";
        if(e instanceof com.fasterxml.jackson.core.JsonProcessingException)return "模型输出结构无效";
        return "评审失败：模型请求、轮数上限、检出或状态处理未完成";
    }
    public void expire(Pull pull)throws Exception {
        archive.expire(pull);
        if(agentState!=null) {
            agentState.delete("reviewer",ModelReview.runtimeSession(pull.key()));
            for(String sub:SubagentReview.ORDER)agentState.delete("reviewer",ModelReview.runtimeSession(pull.key()+"#"+sub));
        }
    }
    public void recoverDeliveries()throws java.io.IOException{ledger.recover();}
    private static Archive.Issue issue(LineFinding f){return new Archive.Issue(f.path(),f.line(),List.of(),f.rule(),f.severity(),ReviewProblem.line(f),f.evidence());}
    private static Archive.Issue issue(PrFinding f){return new Archive.Issue(null,null,f.files(),f.rule(),f.severity(),ReviewProblem.pr(f));}
    private static String counts(List<Archive.Issue> issues) {
        return String.join("，",List.of("P0","P1","P2").stream()
            .map(level->level+" "+issues.stream().filter(f->level.equals(f.severity())).count()+" 条").toList());
    }
    private static String statusLabel(String status) {
        return switch(status){case "SUCCESS"->"评审完成";case "CANCELLED"->"评审已取消";default->"评审失败";};
    }
    private static String summary(Pull pull,boolean full,FindingFilter.FilterResult result,int discardedCount,Map<String,String> skipped) {
        List<Archive.Issue> issues=new ArrayList<>();result.lines().forEach(f->issues.add(issue(f.finding())));result.prFindings().forEach(f->issues.add(issue(f)));
        StringBuilder text=new StringBuilder("评审完成\n\n提交：").append(pull.head()).append("\n\n评审范围：").append(full?"全量评审":"增量行级评审，PR 级意见按全量最新状态判断")
            .append("\n\n本次意见：").append(counts(issues));
        if(issues.isEmpty())text.append("\n\n未发现不符合项");
        for(PrFinding f:result.prFindings())text.append("\n\n- [").append(f.severity()).append("][").append(f.rule()).append("] ")
            .append(f.reason()).append("\n  文件：").append(String.join(", ",f.files())).append("\n  建议：").append(f.suggestion());
        if(!skipped.isEmpty()) {text.append("\n\n跳过或截断（这些文件不代表没有问题）：");skipped.forEach((path,why)->text.append("\n- ").append(path).append("：").append(why));}
        text.append("\n\n证据过滤丢弃：").append(discardedCount);
        return text.toString();
    }
    static Map<String,FindingFilter.RuleStat> mergeOutOfScope(Map<String,FindingFilter.RuleStat> stats,Map<String,Integer> outOfScope,Set<String> activeRules) {
        return FindingFilter.mergeOutOfScope(stats,outOfScope,activeRules);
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
