package dev.prreview.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.notify.NotificationException;
import dev.prreview.notify.NotificationService;
import dev.prreview.platform.Platform;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin")
public class SettingsController {
    private final SettingsService settings;
    private final ModelProbe probe;
    private final NotificationService notifications;
    private final PlatformOnboarding onboarding;
    @Autowired
    public SettingsController(SettingsService settings,ModelProbe probe,NotificationService notifications,PlatformOnboarding onboarding) {
        this.settings=settings; this.probe=probe; this.notifications=notifications; this.onboarding=onboarding;
    }
    public SettingsController(SettingsService settings,ModelProbe probe,NotificationService notifications) {
        this(settings,probe,notifications,new PlatformOnboarding(settings,new ObjectMapper()));
    }
    @GetMapping("/model") public SettingsService.ModelView model() { return settings.modelView(); }
    @PutMapping("/model") public SettingsService.ModelView model(@RequestBody ModelInput input) { return settings.saveModel(input); }
    @PostMapping("/model/test") public ProbeResult testModel(@RequestBody ModelInput input) { return probe.test(settings.resolveModel(input)); }
    @GetMapping("/notification") public SettingsService.NotificationView notification() { return settings.notificationView(); }
    @PutMapping("/notification") public SettingsService.NotificationView notification(@RequestBody NotificationInput input) { return settings.saveNotification(input); }
    @GetMapping("/notification/webhook") public SettingsService.WebhookNotificationView webhookNotification() { return settings.webhookNotificationView(); }
    @PutMapping("/notification/webhook") public SettingsService.WebhookNotificationView webhookNotification(@RequestBody WebhookNotificationInput input) {
        return settings.saveWebhookNotification(input);
    }
    @PostMapping("/notification/webhook/test") public ProbeResult testWebhookNotification(@RequestBody WebhookNotificationInput input) {
        var snapshot=settings.resolveWebhookNotification(input,true);
        try { notifications.sendWebhookTest(snapshot); return ProbeResult.success("测试 Webhook 已发送"); }
        catch(NotificationException e) { return ProbeResult.failure("NOTIFICATION_FAILED",e.getMessage()); }
    }
    @GetMapping("/github") public SettingsService.GithubView github() { return settings.githubView(); }
    @PutMapping("/github") public SettingsService.GithubView github(@RequestBody GithubInput input) {
        return onboarding.saveGithub(input);
    }
    @PostMapping("/github/test") public ProbeResult testGithub(@RequestBody(required=false) GithubInput input) {
        return onboarding.testGithub(input);
    }
    @PostMapping("/github/connect") public PlatformOnboarding.ConnectionView<SettingsService.GithubView> connectGithub(@RequestBody GithubInput input, HttpServletRequest request) {
        return onboarding.connectGithub(input, webhookUrl(request, Platform.GITHUB));
    }
    @GetMapping("/gitlab") public SettingsService.GitlabView gitlab() { return settings.gitlabView(); }
    @PutMapping("/gitlab") public SettingsService.GitlabView gitlab(@RequestBody GitlabInput input) {
        return onboarding.saveGitlab(input);
    }
    @PostMapping("/gitlab/test") public ProbeResult testGitlab(@RequestBody(required=false) GitlabInput input) {
        return onboarding.testGitlab(input);
    }
    @PostMapping("/gitlab/connect") public PlatformOnboarding.ConnectionView<SettingsService.GitlabView> connectGitlab(
            @RequestBody GitlabInput input, @RequestParam(required=false) String connectionId, HttpServletRequest request) {
        return onboarding.connectGitlab(input, connectionId, webhookUrl(request, Platform.GITLAB));
    }
    @GetMapping("/{platform:github|gitlab}/repositories")
    public PlatformOnboarding.RepositoryListView platformRepositories(@PathVariable String platform,
            @RequestParam(defaultValue="1") int page, @RequestParam(defaultValue="false") boolean local,
            @RequestParam(required=false) String connectionId, HttpServletRequest request) {
        Platform target = platform.equals("gitlab") ? Platform.GITLAB : Platform.GITHUB;
        return onboarding.listRepositories(target, page, local, connectionId, webhookUrl(request, target));
    }
    @PostMapping("/{platform:github|gitlab}/repositories/connect")
    public PlatformOnboarding.ConnectResult toggle(@PathVariable String platform, @RequestBody RepoToggleInput input,
                                                    HttpServletRequest request) {
        if (input == null || input.enabled() == null) throw new AdminException("INVALID_CONFIGURATION","请指定仓库开关状态");
        Platform target = platform.equals("gitlab") ? Platform.GITLAB : Platform.GITHUB;
        return onboarding.toggleRepository(target, input, webhookUrl(request, target));
    }
    @PostMapping("/{platform:github|gitlab}/webhook-secret")
    public ResponseEntity<java.util.Map<String,String>> copySecret(@PathVariable String platform, @RequestBody RepoToggleInput input) {
        Platform target = platform.equals("gitlab") ? Platform.GITLAB : Platform.GITHUB;
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(java.util.Map.of("secret", onboarding.secretForEnabledRepository(target, input)));
    }
    @GetMapping("/repositories") public SettingsService.RepositoriesView repositories() { return settings.repositoriesView(); }
    @PutMapping("/repositories") public SettingsService.RepositoriesView repositories(@RequestBody RepositoriesInput input) { return onboarding.saveRepositories(input); }
    @PostMapping("/notification/test") public ProbeResult testNotification(@RequestBody NotificationInput input) {
        var snapshot=settings.resolveNotification(input);
        try { notifications.send(snapshot,"PR 评审助手","通知通道测试成功"); return ProbeResult.success("测试通知已发送"); }
        catch(NotificationException e) { return ProbeResult.failure("NOTIFICATION_FAILED",e.getMessage()); }
    }
    private static String webhookUrl(HttpServletRequest request,Platform platform) {
        return PlatformOnboarding.publicWebhookUrl(request.getScheme(),request.getServerName(),request.getServerPort(),request.getContextPath(),platform);
    }
    @ExceptionHandler(AdminException.class)
    ResponseEntity<ProbeResult> invalid(AdminException e) {
        int status="STORAGE_ERROR".equals(e.code())?500:("PROVIDER_ERROR".equals(e.code())||"CONNECTION_FAILED".equals(e.code())||"TIMEOUT".equals(e.code())?502:400);
        return ResponseEntity.status(status).body(ProbeResult.failure(e.code(),e.getMessage()));
    }
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ProbeResult> malformed() { return ResponseEntity.badRequest().body(ProbeResult.failure("INVALID_REQUEST","请求格式错误")); }
}
