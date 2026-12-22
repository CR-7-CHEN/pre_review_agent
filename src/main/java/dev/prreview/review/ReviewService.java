package dev.prreview.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.admin.*;
import dev.prreview.agent.*;
import dev.prreview.finding.*;
import dev.prreview.notify.*;
import dev.prreview.platform.*;
import dev.prreview.storage.DatabaseStore;
import dev.prreview.storage.JsonStore;
import dev.prreview.tools.ReviewTools;
import dev.prreview.workspace.SafeFiles;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentStateStore;
import org.springframework.beans.factory.ObjectProvider;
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
    @FunctionalInterface interface SubagentEngine {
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
    private final VerifierAgent verifier;
    private final RuleWorkspace rules;
    private final AgentStateStore agentState;
    private final OutcomeLedger ledger;
    private static final ScheduledExecutorService TIMERS=Executors.newSingleThreadScheduledExecutor(r->{
        Thread thread=new Thread(r,"review-deadlines");thread.setDaemon(true);return thread;
    });
    @Autowired
    public ReviewService(Policy policy,PlatformClient platform,SettingsService settings,NotificationService notifications,
                         Archive archive,ObjectMapper mapper,Environment env,RuleWorkspace rules,ObjectProvider<DatabaseStore> dbProvider)throws Exception {
        this(policy,platform,settings,notifications,archive,mapper,new SecretCipher(env.getProperty("APP_MASTER_KEY")),rules,dbProvider.getIfAvailable());
    }
    /** policy.data 为该空间自己的目录，db 已限定到该空间；模型并发闸门随实例创建，因此按空间计数。 */
    public ReviewService(Policy policy,PlatformClient platform,SettingsService settings,NotificationService notifications,
                         Archive archive,ObjectMapper mapper,SecretCipher cipher,RuleWorkspace rules,DatabaseStore db)throws Exception {
        this.policy=policy;this.platform=platform;this.settings=settings;this.notifications=notifications;this.archive=archive;
        sources=(pull,base,targetBranch)->{
            if(pull.platform()==Platform.GITLAB) {
                var connection=settings.gitlabConnection();
                connection.requireOrigin(pull);
                return new RepoCheckout(policy,pull,base,targetBranch,connection.token(),connection.origin(),settings.outbound());
            }
            return new RepoCheckout(policy,pull,base,targetBranch,settings.githubToken(),null,settings.outbound());
        };
        this.rules=rules;
        agentState=new EncryptedAgentStateStore(policy.data.resolve("agent-state"),cipher,new JsonStore(mapper),db);
        ledger=new OutcomeLedger(policy.data,cipher,new JsonStore(mapper),archive,notifications,mapper,db);
        var gate=new ModelGate(policy.modelConcurrency);
        verifier=new VerifierAgent(mapper,gate);
        var coordinator=new SubagentReview(mapper,gate);
        engine=(snapshot,reviewable,model,tools,session,previous,timeout,calls,expired)->coordinator.run(
            reviewable.isEmpty()?null:createModel(model),tools,policy.data,rules.subagentsDirectory(),snapshot,reviewable,session,previous,policy.rounds,timeout,calls,agentState,expired);
    }
    public ReviewService(Policy policy,PlatformClient platform,SettingsService settings,NotificationService notifications,
                         Archive archive,SourceFactory sources,Engine engine)throws Exception {
        this(policy,platform,settings,notifications,archive,new RuleWorkspace(policy.data),sources,
            (snapshot,model,tools,session,previous,timeout,calls)->engine.review(model,tools,session,previous,timeout,calls));
    }
    public ReviewService(Policy policy,PlatformClient platform,SettingsService settings,NotificationService notifications,
                         Archive archive,RuleWorkspace rules,SourceFactory sources,SnapshotEngine engine)throws Exception {
        this(policy,platform,settings,notifications,archive,rules,sources,
            (SubagentEngine)(snapshot,reviewable,model,tools,session,previous,timeout,calls,expired)->new SubagentReview.Result(
                engine.review(snapshot,model,tools,session,previous,timeout,calls),List.of()));
    }
    ReviewService(Policy policy,PlatformClient platform,SettingsService settings,NotificationService notifications,
                  Archive archive,RuleWorkspace rules,SourceFactory sources,SubagentEngine engine)throws Exception {
        this.policy=policy;this.platform=platform;this.settings=settings;this.notifications=notifications;
        this.archive=archive;this.sources=(pull,base,diffBase)->sources.open(pull,base);this.rules=rules;agentState=null;
        this.engine=engine::review;
        byte[] key=new byte[32];new java.security.SecureRandom().nextBytes(key);var mapper=new ObjectMapper();
        verifier=new VerifierAgent(mapper,new ModelGate(policy.modelConcurrency));
        ledger=new OutcomeLedger(policy.data,new SecretCipher(Base64.getEncoder().encodeToString(key)),new JsonStore(mapper),archive,notifications,mapper);
    }
    protected Model createModel(ModelSettings model) { return ModelReview.model(model,settings.outbound()); }
    protected String baseCommit(PlatformClient.Info info) throws Exception { return platform.targetCommit(info); }
    private boolean eligible(PlatformClient.Info info) {
        return info.open()&&!info.draft()&&(!info.fork()||policy.forks)&&SettingsService.allows(settings.repositories(),info.pull());
    }
    public void review(Pull job,BooleanSupplier active) {
        Instant start=Instant.now();
        AtomicInteger calls=new AtomicInteger();
        String status="SUCCESS",failure="";
        List<Notice> notices=new ArrayList<>();
        List<String> discarded=new ArrayList<>();
        Map<String,FindingFilter.RuleStat> ruleStats=Map.of();
        List<SubagentReview.SubagentMetric> subagentMetrics=List.of();
        VerifierAgent.Result verified=null;
        Pull pull=job;
        Archive.Session session=null;
        String reviewedSource=null,reviewedTarget=null;
        boolean prClosed=false;
        NotificationSettings notification=settings.notificationSnapshot();
        WebhookNotificationSettings webhookNotification=settings.webhookNotificationSnapshot();
        Deadlines deadlines=new Deadlines(Thread.currentThread(),policy.seconds*1000L);
        AtomicBoolean expired=deadlines.model,publishExpired=deadlines.publish;
        try {
            PlatformClient.Info info=awaitDiffInfo(job,active,expired);
            pull=info.pull();
            prClosed=!info.open();
            reviewedSource=info.sourceBranch();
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
            boolean partial=false;
            try(ReviewSource source=sources.open(pull,targetBase,info.targetBranch())) {
                check(active,expired);
                var repoRules=RepoRuleLoader.load(pull.repository(),source.targetRules(targetBase));
                var ruleSnapshot=globalRules.withRepoRules(repoRules);
                if(ruleSnapshot.ruleIds().isEmpty())throw new NoRules();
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
                ModelSettings model=reviewableMap.isEmpty()?null:settings.modelSnapshot();
                SubagentReview.Result subResult=engine.review(ruleSnapshot,List.copyOf(reviewableMap.values()),model,tools,pull.key(),
                    Map.of("lastReviewedHead",session.head==null?"":session.head,"published",session.published.values(),"previousPr",session.previousPr),
                    Duration.ofMillis(Math.max(1,policy.seconds*1000L-Duration.between(start,Instant.now()).toMillis())),calls,expired::get);
                Findings output=subResult.findings();
                subagentMetrics=subResult.metrics();
                var candidates=new FindingFilter().filter(output,selectedDelta.files(),all,published,policy.comments,ruleSnapshot.ruleIds());
                verified=verifier.verify(()->createModel(model),tools,policy.data,ruleSnapshot,subResult,candidates,
                    policy.rounds,start.plusSeconds(policy.seconds),calls,active);
                result=verified.filtered();
                subagentMetrics=verified.metrics();
                discarded.addAll(result.discarded());discarded.addAll(subResult.discarded());
                ruleStats=mergeOutOfScope(result.ruleStats(),subResult.outOfScope(),ruleSnapshot.ruleIds());skipped.putAll(tools.skipped());
                verified.throwIfFatal();
                partial=subResult.isPartial()||!verified.failure().isBlank();
                deadlines.startPublishing((policy.seconds+policy.publishGraceSeconds)*1000L-Duration.between(start,Instant.now()).toMillis());
                if(partial) {
                    status="PARTIAL";
                    failure=String.join("；",List.of(subResult.partialFailure(),verified.failure()).stream().filter(s->!s.isBlank()).toList());
                }
                check(active,publishExpired);
            }
            if(!result.lines().isEmpty()) {
                List<PlatformClient.LineComment> pending=result.lines().stream()
                    .map(accepted->new PlatformClient.LineComment(accepted.finding(),accepted.key(),
                        DiffLines.oldLine(fullPatches.get(accepted.finding().path()),accepted.finding().line())))
                    .toList();
                int batchSize=Math.max(1,platform.linePublishBatchSize(pull));
                final Pull currentPull=pull;
                final Archive.Session currentSession=session;
                final VerifierAgent.Result currentVerification=verified;
                for(int offset=0;offset<pending.size();offset+=batchSize) {
                    List<PlatformClient.LineComment> batch=pending.subList(offset,Math.min(pending.size(),offset+batchSize));
                    assertOpen(currentPull,reviewedTarget,active,publishExpired);
                    platform.publishLines(currentPull,batch,(comment,id)->{
                        currentVerification.linePublished(comment.marker());
                        var issue=issue(comment.finding());
                        currentSession.published.put(comment.marker(),new Archive.Published(currentPull.head(),id,issue));
                        notices.add(new Notice(issue,comment.finding().suggestion(),comment.finding().evidence()));
                        if(batchSize==1)archive.save(currentPull,currentSession);
                    });
                    if(batchSize>1)archive.save(currentPull,currentSession);
                }
            }
            assertOpen(pull,reviewedTarget,active,publishExpired);
            String summaryText=summary(pull,full,result,discarded.size(),skipped,subagentMetrics,session,partial);
            session.summaryId=platform.summary(pull,session.summaryId,summaryText);
            verified.summaryPublished();
            for(var finding:result.prFindings())notices.add(new Notice(issue(finding),finding.suggestion(),null));
            if(!partial) {
                session.head=pull.head();
                session.targetBranch=info.targetBranch();
                session.previousPr=result.prFindings().stream().map(ReviewService::issue).toList();
                session.lastSummary=summaryText;
            }
        } catch(Cancelled | RepoCheckout.StalePull e) {
            status="CANCELLED";failure="PR 已关闭、状态改变或已有更新提交";
        } catch(SettingsService.GitlabInstanceChanged e) {
            status="CANCELLED";failure=e.getMessage();
        } catch(Exception e) {
            boolean interrupted=Thread.interrupted();
            if(e instanceof SubagentReview.Failed failed)subagentMetrics=failed.metrics();
            status="FAILED";failure=safeFailure(e,deadlines.expired(),interrupted);
            if(!active.getAsBoolean()) {status="CANCELLED";failure="PR 已关闭或评审被取消";}
            else {
                try {
                    PlatformClient.Info info=platform.info(pull);
                    prClosed=!info.open();
                    archive.setPrState(info.pull(),prClosed);
                    if(reviewedSource==null)reviewedSource=info.sourceBranch();
                    if(reviewedTarget==null)reviewedTarget=info.targetBranch();
                    if(eligible(info) && info.pull().head().equals(pull.head()) && active.getAsBoolean()
                            && (reviewedTarget==null || Objects.equals(reviewedTarget,info.targetBranch()))) {
                        if(session==null)session=archive.load(pull);
                        Map<String,Long> comments=platform.comments(pull);
                        session.summaryId=comments.get("summary");
                        session.summaryId=platform.summary(pull,session.summaryId,failureSummary(pull,failure,session));
                        archive.save(pull,session);
                    }
                } catch(Exception ignored) {
                    failure+="；"+(pull.platform()==Platform.GITLAB?"GitLab":"GitHub")+" 失败说明未能写入";
                }
            }
        } finally {
            deadlines.finish();
            if("CANCELLED".equals(status)) {
                if(session!=null) {
                    try { archive.save(pull,session); }
                    catch(java.io.IOException e){throw new IllegalStateException("评审状态保存失败");}
                }
                return;
            }
            long duration=Duration.between(start,Instant.now()).toMillis();
            List<Archive.Issue> issues=notices.stream().map(Notice::issue).toList();
            var record=new Archive.Record(UUID.randomUUID().toString(),pull.repository(),pull.number(),pull.head(),status,
                start.toString(),duration,calls.get(),issues.size(),failure,List.copyOf(issues),List.copyOf(discarded),
                ruleStats,subagentMetrics,pull.platform().name(),pull.gitlabOrigin(),reviewedSource,reviewedTarget,
                verified==null?List.of():verified.records(),prClosed?"CLOSED":"OPEN");
            String bodyText=notificationText(pull,status,failure,notices);
            WebhookNotificationPayload webhookPayload=webhookNotification!=null && webhookNotification.enabled()
                ? webhookPayload(pull,record,notices,bodyText,webhookNotification.includeEvidence()) : null;
            try { ledger.commit(pull,session,record,notification,statusLabel(status),bodyText,webhookNotification,webhookPayload); }
            catch(java.io.IOException e){throw new IllegalStateException("评审结果保存失败");}
        }
    }
    private PlatformClient.Info awaitDiffInfo(Pull pull,BooleanSupplier active,AtomicBoolean expired)throws Exception {
        long backoffMs=250;
        long waitDeadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(Math.min(DIFF_READY_TIMEOUT_MS,policy.seconds*1000L));
        while(true) {
            check(active,expired);
            var info=platform.info(pull);
            archive.setPrState(info.pull(),!info.open());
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
        archive.setPrState(info.pull(),!info.open());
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
        return switch(status){case "SUCCESS"->"评审完成";case "PARTIAL"->"评审部分完成";case "CANCELLED"->"评审已取消";default->"评审失败";};
    }
    private static String summary(Pull pull,boolean full,FindingFilter.FilterResult result,int discardedCount,
                                  Map<String,String> skipped,List<SubagentReview.SubagentMetric> subagents,
                                  Archive.Session session,boolean partial) {
        List<Archive.Issue> issues=new ArrayList<>();result.lines().forEach(f->issues.add(issue(f.finding())));result.prFindings().forEach(f->issues.add(issue(f)));
        StringBuilder text=new StringBuilder(partial?"评审部分完成":"评审完成")
            .append("\n\n提交：").append(pull.head())
            .append("\n\n评审范围：").append(full?"全量评审":"增量行级评审，PR 级意见按全量最新状态判断")
            .append("\n\n本次意见：").append(counts(issues));
        if(partial) {
            text.append("\n\n未完成的评审维度（未列出问题不代表该维度无问题）：");
            for(var m:subagents) if("FAILED".equals(m.status())) {
                text.append("\n- ").append(SubagentReview.label(m.name())).append("：").append(m.failure()==null?"未完成":m.failure());
            }
        }
        if(issues.isEmpty())text.append(partial?"\n\n本次没有已确认的意见，部分检查尚未完成":"\n\n未发现不符合项");
        for(PrFinding f:result.prFindings())text.append("\n\n- [").append(f.severity()).append("][").append(f.rule()).append("] ")
            .append(f.reason()).append("\n  文件：").append(String.join(", ",f.files())).append("\n  建议：").append(f.suggestion());
        if(!skipped.isEmpty()) {text.append("\n\n跳过或截断（这些文件不代表没有问题）：");skipped.forEach((path,why)->text.append("\n- ").append(path).append("：").append(why));}
        text.append("\n\n证据过滤丢弃：").append(discardedCount);
        if(partial) appendPreviousSummary(text,session,"因本次部分维度未完成，供对照");
        return text.toString();
    }
    private static String failureSummary(Pull pull,String failure,Archive.Session session) {
        StringBuilder text=new StringBuilder("评审未完成\n\n提交：").append(pull.head())
            .append("\n\n原因：").append(failure)
            .append("\n\n已成功发布的行内意见保留，下次评审继续去重。");
        appendPreviousSummary(text,session,"尚未被本次提交更新");
        return text.toString();
    }
    private static void appendPreviousSummary(StringBuilder text,Archive.Session session,String note) {
        if(session==null)return;
        if(session.lastSummary!=null&&!session.lastSummary.isBlank()) {
            text.append("\n\n---\n\n以下为最近一次已完成评审的总结（").append(note).append("）：\n\n").append(session.lastSummary);
        } else if(session.previousPr!=null&&!session.previousPr.isEmpty()) {
            text.append("\n\n---\n\n以下为最近一次已完成评审的 PR 级意见（")
                .append(session.head==null?"":("提交："+session.head+"，"))
                .append(note).append("）：");
            for(Archive.Issue prev:session.previousPr) {
                text.append("\n\n- [").append(prev.severity()).append("][").append(prev.rule()).append("] ")
                    .append(prev.problem());
                if(prev.files()!=null&&!prev.files().isEmpty())
                    text.append("\n  文件：").append(String.join(", ",prev.files()));
            }
        }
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
        else if(issues.isEmpty()&&status.equals("PARTIAL"))text.append("\n本次没有已确认的意见，部分检查尚未完成");
        for(var notice:notices) {
            var f=notice.issue();
            text.append("\n[").append(f.severity()).append("][").append(f.rule()).append("] ")
                .append(f.line()==null?String.join(", ",f.files()):f.path()+":"+f.line()).append(" ").append(f.problem());
            if(notice.suggestion()!=null&&!notice.suggestion().isBlank())
                text.append("\n  建议：").append(omitEvidence(notice.suggestion(),notice.evidence()).strip().replace("\n","\n    "));
        }
        return text.toString();
    }
    private static WebhookNotificationPayload webhookPayload(Pull pull,Archive.Record record,List<Notice> notices,String summaryText,boolean includeEvidence) {
        List<WebhookNotificationPayload.ResultItem> results=new ArrayList<>(notices.size());
        for(var notice:notices) {
            var issue=notice.issue();
            boolean line=issue.line()!=null;
            String rawSuggestion=notice.suggestion()==null?"":notice.suggestion().strip();
            String suggestion=rawSuggestion.isEmpty()?null:(includeEvidence?rawSuggestion:omitEvidence(rawSuggestion,notice.evidence()));
            String evidence=includeEvidence && notice.evidence()!=null && !notice.evidence().isBlank()?notice.evidence():null;
            results.add(new WebhookNotificationPayload.ResultItem(
                line?"LINE":"PR",issue.severity(),issue.rule(),
                line?issue.path():null,line?issue.line():null,line?null:issue.files(),
                issue.problem(),suggestion,evidence));
        }
        List<WebhookNotificationPayload.SubagentItem> subagents=record.subagents().stream()
            .map(m->new WebhookNotificationPayload.SubagentItem(
                m.name(),SubagentReview.label(m.name()),m.status(),m.findingCount(),
                m.failure()==null||m.failure().isBlank()?null:m.failure()))
            .toList();
        return new WebhookNotificationPayload(
            "pr_review.completed",record.id(),record.platform(),record.repository(),record.number(),pull.url(),
            record.sourceBranch(),record.targetBranch(),record.head(),record.status(),statusLabel(record.status()),
            record.startedAt(),record.durationMs(),WebhookNotificationPayload.severityCounts(results),
            results,subagents,record.failure(),summaryText);
    }
    /** 总时限只约束到拿到模型结果为止；之后统一进入发布阶段，截止于总时限到期后再加发布宽限（SUB-07）。 */
    private static final class Deadlines {
        final AtomicBoolean model=new AtomicBoolean(),publish=new AtomicBoolean();
        private final Thread worker;
        private final ScheduledFuture<?> modelTimer;
        private ScheduledFuture<?> publishTimer;
        private int phase; // 0：取规则到模型评审；1：发布；2：结束
        Deadlines(Thread worker,long modelMs) {
            this.worker=worker;
            modelTimer=TIMERS.schedule(()->fire(0,model),modelMs,TimeUnit.MILLISECONDS);
        }
        private synchronized void fire(int expected,AtomicBoolean flag) {
            if(phase==expected){flag.set(true);worker.interrupt();}
        }
        /** 在评审线程上调用：撤掉模型阶段定时器，清掉它可能留下的中断，再按发布截止时间重新计时。 */
        synchronized void startPublishing(long publishMs) {
            if(phase!=0)return;
            phase=1;modelTimer.cancel(false);
            if(model.get())Thread.interrupted();
            publishTimer=TIMERS.schedule(()->fire(1,publish),Math.max(1,publishMs),TimeUnit.MILLISECONDS);
        }
        synchronized boolean expired(){return phase==0?model.get():publish.get();}
        synchronized void finish() {
            phase=2;modelTimer.cancel(false);
            if(publishTimer!=null)publishTimer.cancel(false);
            Thread.interrupted();
        }
    }
    private static class Cancelled extends RuntimeException {}
    private static class NoRules extends RuntimeException {}
}
