package dev.prreview.admin;
import dev.prreview.notify.NotificationException;
import dev.prreview.notify.NotificationService;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin")
public class SettingsController {
    private final SettingsService settings;
    private final ModelProbe probe;
    private final NotificationService notifications;
    public SettingsController(SettingsService settings,ModelProbe probe,NotificationService notifications) {
        this.settings=settings; this.probe=probe; this.notifications=notifications;
    }
    @GetMapping("/model") public SettingsService.ModelView model() { return settings.modelView(); }
    @PutMapping("/model") public SettingsService.ModelView model(@RequestBody ModelInput input) { return settings.saveModel(input); }
    @PostMapping("/model/test") public ProbeResult testModel(@RequestBody ModelInput input) { return probe.test(settings.resolveModel(input)); }
    @GetMapping("/notification") public SettingsService.NotificationView notification() { return settings.notificationView(); }
    @PutMapping("/notification") public SettingsService.NotificationView notification(@RequestBody NotificationInput input) { return settings.saveNotification(input); }
    @GetMapping("/github") public SettingsService.GithubView github() { return settings.githubView(); }
    @PutMapping("/github") public SettingsService.GithubView github(@RequestBody GithubInput input) { return settings.saveGithub(input); }
    @GetMapping("/gitlab") public SettingsService.GitlabView gitlab() { return settings.gitlabView(); }
    @PutMapping("/gitlab") public SettingsService.GitlabView gitlab(@RequestBody GitlabInput input) { return settings.saveGitlab(input); }
    @GetMapping("/repositories") public SettingsService.RepositoriesView repositories() { return settings.repositoriesView(); }
    @PutMapping("/repositories") public SettingsService.RepositoriesView repositories(@RequestBody RepositoriesInput input) { return settings.saveRepositories(input); }
    @PostMapping("/notification/test") public ProbeResult testNotification(@RequestBody NotificationInput input) {
        var snapshot=settings.resolveNotification(input);
        try { notifications.send(snapshot,"PR 评审助手","通知通道测试成功"); return ProbeResult.success("测试通知已发送"); }
        catch(NotificationException e) { return ProbeResult.failure("NOTIFICATION_FAILED",e.getMessage()); }
    }
    @ExceptionHandler(AdminException.class)
    ResponseEntity<ProbeResult> invalid(AdminException e) {
        return ResponseEntity.status("STORAGE_ERROR".equals(e.code())?500:400).body(ProbeResult.failure(e.code(),e.getMessage()));
    }
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ProbeResult> malformed() { return ResponseEntity.badRequest().body(ProbeResult.failure("INVALID_REQUEST","请求格式错误")); }
}
