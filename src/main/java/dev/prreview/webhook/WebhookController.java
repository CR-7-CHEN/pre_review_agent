package dev.prreview.webhook;

import com.fasterxml.jackson.databind.*;
import dev.prreview.admin.SettingsService;
import dev.prreview.platform.Platform;
import dev.prreview.review.*;
import dev.prreview.space.Space;
import dev.prreview.space.SpaceRegistry;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

@RestController
public class WebhookController {
    @FunctionalInterface private interface Enqueue { void accept(String delivery, Pull pull, boolean closed, boolean retargeted) throws IOException; }

    private final Policy policy;
    private final SettingsService firstSettings;
    private final JobQueue queue;
    private final ObjectMapper mapper;
    private final SpaceRegistry spaces;

    @Autowired
    public WebhookController(Policy policy, SettingsService settings, JobQueue queue, ObjectMapper mapper, SpaceRegistry spaces) {
        this.policy = policy;
        this.firstSettings = settings;
        this.queue = queue;
        this.mapper = mapper;
        this.spaces = spaces;
    }

    public WebhookController(Policy policy, SettingsService settings, JobQueue queue, ObjectMapper mapper) {
        this(policy, settings, queue, mapper, null);
    }

    @PostMapping("/webhook/github")
    public ResponseEntity<Map<String, String>> receive(HttpServletRequest request) throws Exception {
        return receive(request, firstSettings, queue::enqueue);
    }

    @PostMapping("/webhook/gitlab")
    public ResponseEntity<Map<String, String>> receiveGitlab(HttpServletRequest request) throws Exception {
        return receiveGitlab(request, firstSettings, queue::enqueue);
    }

    /** 每个空间自己的地址：标识只用来定位空间，是否可信仍由该空间的密钥决定。 */
    @PostMapping("/webhook/{platform:github|gitlab}/{key}")
    public ResponseEntity<Map<String, String>> receiveForSpace(@PathVariable String platform, @PathVariable String key,
                                                               HttpServletRequest request) throws Exception {
        var space = spaces == null ? Optional.<Space>empty() : spaces.activeByWebhookKey(key);
        if (space.isEmpty()) return response(404, "not_found");
        int id = space.get().id();
        SettingsService settings = space.get().settings();
        Enqueue enqueue = (delivery, pull, closed, retargeted) -> queue.enqueue(id, delivery, pull, closed, retargeted);
        return "gitlab".equals(platform) ? receiveGitlab(request, settings, enqueue) : receive(request, settings, enqueue);
    }

    private ResponseEntity<Map<String, String>> receive(HttpServletRequest request, SettingsService settings, Enqueue enqueue) throws Exception {
        byte[] body = request.getInputStream().readNBytes(2 * 1024 * 1024 + 1);
        if (body.length > 2 * 1024 * 1024) return response(413, "too_large");
        String secret = settings.webhookSecret();
        if (secret.isBlank()) return response(503, "not_configured");
        String signature = request.getHeader("X-Hub-Signature-256");
        if (!verifiedGithub(body, signature, secret)) return response(401, "invalid_signature");
        if (!"pull_request".equals(request.getHeader("X-GitHub-Event"))) return response(200, "ignored");
        String delivery = request.getHeader("X-GitHub-Delivery");
        if (delivery == null || !delivery.matches("[A-Za-z0-9-]{1,128}")) return response(400, "invalid_delivery");
        JsonNode event;
        try { event = mapper.readTree(body); }
        catch (com.fasterxml.jackson.core.JsonProcessingException e) { return response(400, "invalid_json"); }
        if (event == null) return response(400, "invalid_event");
        String repo = event.path("repository").path("full_name").asText().toLowerCase(Locale.ROOT);
        if (!settings.repositories().contains(repo)) return response(200, "ignored");
        String action = event.path("action").asText();
        boolean closed = "closed".equals(action);
        boolean retargeted = "edited".equals(action) && event.path("changes").has("base");
        if (!closed && !retargeted && !Set.of("opened", "synchronize", "reopened", "ready_for_review").contains(action)) {
            return response(200, "ignored");
        }
        var pr = event.path("pull_request");
        if (!closed && (pr.path("draft").asBoolean() ||
            (!policy.forks && !repo.equals(pr.path("head").path("repo").path("full_name").asText().toLowerCase(Locale.ROOT))))) {
            return response(200, "ignored");
        }
        Pull pull;
        try { pull = new Pull(Platform.GITHUB, repo, event.path("number").asInt(), pr.path("head").path("sha").asText()); }
        catch (IllegalArgumentException e) { return response(400, "invalid_pr"); }
        enqueue.accept(delivery, pull, closed, retargeted);
        return response(202, "accepted");
    }

    private ResponseEntity<Map<String, String>> receiveGitlab(HttpServletRequest request, SettingsService settings, Enqueue enqueue) throws Exception {
        byte[] body = request.getInputStream().readNBytes(2 * 1024 * 1024 + 1);
        if (body.length > 2 * 1024 * 1024) return response(413, "too_large");
        var connection=settings.gitlabConnection();
        String secret = connection.webhookSecret();
        if (secret.isBlank()) return response(503, "not_configured");
        String token = request.getHeader("X-Gitlab-Token");
        if (!verifiedGitlab(token, secret)) return response(401, "invalid_signature");
        if (!"Merge Request Hook".equals(request.getHeader("X-Gitlab-Event"))) return response(200, "ignored");
        String delivery = request.getHeader("X-Gitlab-Event-UUID");
        if (delivery == null || delivery.isBlank()) {
            delivery = "gl-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)).substring(0, 32);
        } else if (!delivery.matches("[A-Za-z0-9_-]{1,128}")) {
            return response(400, "invalid_delivery");
        }
        JsonNode event;
        try { event = mapper.readTree(body); }
        catch (com.fasterxml.jackson.core.JsonProcessingException e) { return response(400, "invalid_json"); }
        if (event == null) return response(400, "invalid_event");
        String repo = event.path("project").path("path_with_namespace").asText().toLowerCase(Locale.ROOT);
        if (!settings.repositories().contains("gitlab:" + repo)) return response(200, "ignored");
        JsonNode attrs = event.path("object_attributes");
        String action = attrs.path("action").asText();
        boolean closed = Set.of("close", "merge").contains(action);
        if (!closed && !Set.of("open", "reopen", "update").contains(action)) return response(200, "ignored");
        if ("update".equals(action) && !codeDraftOrTargetChanged(event)) return response(200, "ignored");
        boolean draft = attrs.path("draft").asBoolean() || attrs.path("work_in_progress").asBoolean();
        long srcProj = attrs.path("source_project_id").asLong(-1);
        long tgtProj = attrs.path("target_project_id").asLong(-1);
        boolean fork = srcProj > 0 && tgtProj > 0 && srcProj != tgtProj;
        if (!closed && (draft || (!policy.forks && fork))) return response(200, "ignored");
        Pull mr;
        try {
            mr = new Pull(Platform.GITLAB, repo, attrs.path("iid").asInt(), attrs.path("last_commit").path("id").asText(),connection.origin());
        } catch (IllegalArgumentException e) {
            return response(400, "invalid_mr");
        }
        boolean retargeted="update".equals(action) && event.path("changes").has("target_branch");
        enqueue.accept("gl:" + mr.instanceId() + ":" + delivery, mr, closed, retargeted);
        return response(202, "accepted");
    }

    private static boolean codeDraftOrTargetChanged(JsonNode event) {
        if (!event.path("object_attributes").path("oldrev").asText("").isBlank()) return true;
        JsonNode changes = event.path("changes");
        return changes.has("draft") || changes.has("work_in_progress") || changes.has("target_branch");
    }

    private boolean verifiedGithub(byte[] body, String value, String secret) throws Exception {
        if (value == null || !value.matches("sha256=[a-fA-F0-9]{64}")) return false;
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return MessageDigest.isEqual(mac.doFinal(body), HexFormat.of().parseHex(value.substring(7)));
    }

    private boolean verifiedGitlab(String token, String secret) {
        if (token == null || token.isEmpty()) return false;
        return MessageDigest.isEqual(
            secret.getBytes(StandardCharsets.UTF_8),
            token.getBytes(StandardCharsets.UTF_8)
        );
    }

    private ResponseEntity<Map<String, String>> response(int status, String value) {
        return ResponseEntity.status(status).body(Map.of("status", value));
    }
}
