package dev.prreview.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.notify.NotificationException;
import dev.prreview.notify.NotificationService;
import dev.prreview.platform.Platform;
import dev.prreview.space.SpaceRegistry;
import dev.prreview.storage.DatabaseStore;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.time.*;
import java.util.*;
import java.util.function.Supplier;

@RestController
@RequestMapping("/api/admin")
public class SettingsController {
    private final ModelProbe probe;
    private final Supplier<SettingsService> settings;
    private final Supplier<NotificationService> notifications;
    private final Supplier<PlatformOnboarding> onboarding;
    private final Supplier<String> webhookKey;
    private final Supplier<Integer> space;
    private final Supplier<DatabaseStore> db;
    private final Map<Integer,Object> switchLocks=new java.util.concurrent.ConcurrentHashMap<>();
    private final AttemptWindow probes=new AttemptWindow(20,Duration.ofMinutes(1),Clock.systemUTC());
    @Autowired
    public SettingsController(SpaceRegistry spaces,ModelProbe probe) {
        this.probe=probe;
        settings=()->spaces.current().settings(); notifications=()->spaces.current().notifications(); onboarding=()->spaces.current().onboarding();
        webhookKey=()->spaces.webhookKey(spaces.current()); space=()->spaces.current().id(); db=()->spaces.current().db();
    }
    public SettingsController(SettingsService settings,ModelProbe probe,NotificationService notifications,PlatformOnboarding onboarding) {
        this.probe=probe; this.settings=()->settings; this.notifications=()->notifications; this.onboarding=()->onboarding; webhookKey=()->null; space=()->1; db=()->null;
    }
    public SettingsController(SettingsService settings,ModelProbe probe,NotificationService notifications) {
        this(settings,probe,notifications,new PlatformOnboarding(settings,new ObjectMapper()));
    }
    @GetMapping("/model") public SettingsService.ModelView model() {
        var view=settings.get().modelView();
        return member()?new SettingsService.ModelView("",view.modelId(),"",view.configured()):view;
    }
    @PutMapping("/model") public SettingsService.ModelView model(@RequestBody ModelInput input) { return settings.get().saveModel(input); }
    @PostMapping("/model/test") public ProbeResult testModel(@RequestBody ModelInput input) {
        limitProbes();
        return probe.test(settings.get().resolveModel(input),settings.get().outbound());
    }
    @GetMapping("/notification") public SettingsService.NotificationView notification() {
        var view=settings.get().notificationView();
        return member()?new SettingsService.NotificationView(view.method(),"",
            new SettingsService.SmtpView("",0,"","",view.smtp().security(),false,view.smtp().configured())):view;
    }
    @PutMapping("/notification") public SettingsService.NotificationView notification(@RequestBody NotificationInput input) { return settings.get().saveNotification(input); }
    @GetMapping("/notification/webhook") public SettingsService.WebhookNotificationView webhookNotification() {
        var view=settings.get().webhookNotificationView();
        return member()?new SettingsService.WebhookNotificationView(view.enabled(),"",view.authType(),false,"",false,view.configured()):view;
    }
    @PutMapping("/notification/webhook") public SettingsService.WebhookNotificationView webhookNotification(@RequestBody WebhookNotificationInput input) {
        return settings.get().saveWebhookNotification(input);
    }
    @PostMapping("/notification/webhook/test") public ProbeResult testWebhookNotification(@RequestBody WebhookNotificationInput input) {
        limitProbes();
        var snapshot=settings.get().resolveWebhookNotification(input,true);
        try { notifications.get().sendWebhookTest(snapshot); return ProbeResult.success("测试 Webhook 已发送"); }
        catch(NotificationException e) { return ProbeResult.failure("NOTIFICATION_FAILED",e.getMessage()); }
    }
    @GetMapping("/github") public SettingsService.GithubView github() {
        var view=settings.get().githubView();
        return member()?new SettingsService.GithubView(view.tokenConfigured(),"",false):view;
    }
    @PutMapping("/github") public SettingsService.GithubView github(@RequestBody GithubInput input) {
        return onboarding.get().saveGithub(input);
    }
    @PostMapping("/github/test") public ProbeResult testGithub(@RequestBody(required=false) GithubInput input) {
        limitProbes();
        return onboarding.get().testGithub(input);
    }
    @PostMapping("/github/connect") public PlatformOnboarding.ConnectionView<SettingsService.GithubView> connectGithub(@RequestBody GithubInput input, HttpServletRequest request) {
        limitProbes();
        return onboarding.get().connectGithub(input, webhookUrl(request, Platform.GITHUB));
    }
    @GetMapping("/gitlab") public SettingsService.GitlabView gitlab() {
        var view=settings.get().gitlabView();
        return member()?new SettingsService.GitlabView("",view.tokenConfigured(),"",false):view;
    }
    @PutMapping("/gitlab") public SettingsService.GitlabView gitlab(@RequestBody GitlabInput input) {
        return logged(()->onboarding.get().saveGitlab(input));
    }
    @PostMapping("/gitlab/test") public ProbeResult testGitlab(@RequestBody(required=false) GitlabInput input) {
        limitProbes();
        return onboarding.get().testGitlab(input);
    }
    @PostMapping("/gitlab/connect") public PlatformOnboarding.ConnectionView<SettingsService.GitlabView> connectGitlab(
            @RequestBody GitlabInput input, @RequestParam(required=false) String connectionId, HttpServletRequest request) {
        limitProbes();
        return logged(()->onboarding.get().connectGitlab(input, connectionId, webhookUrl(request, Platform.GITLAB)));
    }
    @GetMapping("/{platform:github|gitlab}/repositories")
    public PlatformOnboarding.RepositoryListView platformRepositories(@PathVariable String platform,
            @RequestParam(defaultValue="1") int page, @RequestParam(defaultValue="false") boolean local,
            @RequestParam(required=false) String connectionId, HttpServletRequest request) {
        Platform target = platform.equals("gitlab") ? Platform.GITLAB : Platform.GITHUB;
        return onboarding.get().listRepositories(target, page, local, connectionId, member()?null:webhookUrl(request, target));
    }
    @PostMapping("/{platform:github|gitlab}/repositories/connect")
    public PlatformOnboarding.ConnectResult toggle(@PathVariable String platform, @RequestBody RepoToggleInput input,
                                                    HttpServletRequest request) {
        if (input == null || input.enabled() == null) throw new AdminException("INVALID_CONFIGURATION","请指定仓库开关状态");
        Platform target = platform.equals("gitlab") ? Platform.GITLAB : Platform.GITHUB;
        return logged(()->onboarding.get().toggleRepository(target, input, webhookUrl(request, target), member()));
    }
    @PostMapping("/{platform:github|gitlab}/webhook-secret")
    public ResponseEntity<java.util.Map<String,String>> copySecret(@PathVariable String platform, @RequestBody RepoToggleInput input) {
        Platform target = platform.equals("gitlab") ? Platform.GITLAB : Platform.GITHUB;
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(java.util.Map.of("secret", onboarding.get().secretForEnabledRepository(target, input)));
    }
    /** 每个仓库最近一次由谁、在什么时间打开或关闭；未启用数据库时没有记录。 */
    @GetMapping("/repositories/changes") public Map<String,DatabaseStore.RepositoryChange> repositoryChanges() {
        var store=db.get();
        return store==null?Map.of():store.latestRepositoryChanges();
    }
    @GetMapping("/repositories") public SettingsService.RepositoriesView repositories() { return settings.get().repositoriesView(); }
    @PutMapping("/repositories") public SettingsService.RepositoriesView repositories(@RequestBody RepositoriesInput input) { return logged(()->onboarding.get().saveRepositories(input)); }
    @PostMapping("/notification/test") public ProbeResult testNotification(@RequestBody NotificationInput input) {
        limitProbes();
        var snapshot=settings.get().resolveNotification(input);
        try { notifications.get().send(snapshot,"PR 评审助手","通知通道测试成功"); return ProbeResult.success("测试通知已发送"); }
        catch(NotificationException e) { return ProbeResult.failure("NOTIFICATION_FAILED",e.getMessage()); }
    }
    private static boolean member() {
        var authentication=SecurityContextHolder.getContext().getAuthentication();
        return authentication!=null && authentication.getAuthorities().stream().anyMatch(role->role.getAuthority().equals("ROLE_MEMBER"));
    }
    /** 执行会改变评审仓库的操作，并把实际打开和关闭的仓库记到操作人名下。 */
    private <T> T logged(Supplier<T> action) {
        var store=db.get();
        if(store==null) return action.get();
        var current=settings.get();
        // 不能借用 settings 的锁：操作期间会访问代码平台，而且与 onboarding 的加锁顺序相反，会死锁
        synchronized(switchLocks.computeIfAbsent(space.get(),ignored->new Object())) {
            Set<String> before=current.repositories();
            try { return action.get(); }
            finally {
                Set<String> after=current.repositories();
                String username=SecurityContextHolder.getContext().getAuthentication().getName();
                for(String name:after) if(!before.contains(name)) store.logRepositoryChange(name,true,username);
                for(String name:before) if(!after.contains(name)) store.logRepositoryChange(name,false,username);
            }
        }
    }
    private void limitProbes() {
        if(!probes.tryAcquire(space.get().toString())) throw new AdminException("TOO_MANY_REQUESTS","测试和连接过于频繁，请一分钟后再试");
    }
    private String webhookUrl(HttpServletRequest request,Platform platform) {
        return PlatformOnboarding.publicWebhookUrl(request.getScheme(),request.getServerName(),request.getServerPort(),request.getContextPath(),platform,webhookKey.get());
    }
    @ExceptionHandler(AdminException.class)
    ResponseEntity<ProbeResult> invalid(AdminException e) {
        int status="STORAGE_ERROR".equals(e.code())?500:"TOO_MANY_REQUESTS".equals(e.code())?429:("PROVIDER_ERROR".equals(e.code())||"CONNECTION_FAILED".equals(e.code())||"TIMEOUT".equals(e.code())?502:400);
        return ResponseEntity.status(status).body(ProbeResult.failure(e.code(),e.getMessage()));
    }
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ProbeResult> malformed() { return ResponseEntity.badRequest().body(ProbeResult.failure("INVALID_REQUEST","请求格式错误")); }
}
