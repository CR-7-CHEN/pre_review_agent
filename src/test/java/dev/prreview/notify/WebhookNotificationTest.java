package dev.prreview.notify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.prreview.admin.*;
import dev.prreview.agent.RuleWorkspace;
import dev.prreview.finding.*;
import dev.prreview.platform.PlatformClient;
import dev.prreview.review.*;
import dev.prreview.storage.JsonStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import okhttp3.Dns;
import okhttp3.OkHttpClient;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.SocketFactory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class WebhookNotificationTest {
    @TempDir Path dir;
    final ObjectMapper mapper = new ObjectMapper();
    final String masterKey = Base64.getEncoder().encodeToString(new byte[32]);

    @Test void standardWebhooksSigningAndBearerAuthAndRedirectProtection() throws Exception {
        byte[] rawKey = "grok-bot-signing-key-32-bytes-ok".getBytes(StandardCharsets.UTF_8);
        String whsec = "whsec_" + Base64.getEncoder().encodeToString(rawKey);
        AtomicReference<String> receivedBody = new AtomicReference<>();
        AtomicReference<Map<String, String>> receivedHeaders = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/grok", ex -> {
            receivedBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            Map<String, String> headers = new HashMap<>();
            ex.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), String.join(",", v)));
            receivedHeaders.set(headers);
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        server.createContext("/unauthorized", ex -> {
            ex.sendResponseHeaders(401, -1);
            ex.close();
        });
        server.createContext("/redirect", ex -> {
            ex.getResponseHeaders().add("Location", "http://127.0.0.1:" + server.getAddress().getPort() + "/grok");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            Clock fixedClock = Clock.fixed(Instant.ofEpochSecond(1765872000L), ZoneOffset.UTC);
            var sender = new WebhookNotificationSender(
                WebhookNotificationSender.defaultClientBuilder().build(),
                fixedClock,
                () -> "msg_fixed123"
            );

            String json = mapper.writeValueAsString(WebhookNotificationPayload.testPayload());
            sender.send(new WebhookNotificationSettings(true, base + "/grok", WebhookNotificationSettings.AuthType.STANDARD_WEBHOOKS, whsec, false), json);

            assertThat(receivedBody.get()).isEqualTo(json);
            assertThat(receivedHeaders.get().get("webhook-id")).isEqualTo("msg_fixed123");
            assertThat(receivedHeaders.get().get("webhook-timestamp")).isEqualTo("1765872000");

            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(rawKey, "HmacSHA256"));
            String expectedSig = "v1," + Base64.getEncoder().encodeToString(
                mac.doFinal(("msg_fixed123.1765872000." + json).getBytes(StandardCharsets.UTF_8)));
            assertThat(receivedHeaders.get().get("webhook-signature")).isEqualTo(expectedSig);

            sender.send(new WebhookNotificationSettings(true, base + "/grok", WebhookNotificationSettings.AuthType.BEARER, "bearer_secret_999", false), json);
            assertThat(receivedHeaders.get().get("authorization")).isEqualTo("Bearer bearer_secret_999");

            assertThatThrownBy(() -> sender.send(
                new WebhookNotificationSettings(true, base + "/unauthorized", WebhookNotificationSettings.AuthType.BEARER, "bearer_secret_999", false), json))
                .isInstanceOf(NotificationException.class)
                .hasMessageContaining("鉴权失败")
                .hasMessageNotContaining("bearer_secret_999");

            assertThatThrownBy(() -> sender.send(
                new WebhookNotificationSettings(true, base + "/redirect", WebhookNotificationSettings.AuthType.BEARER, "bearer_secret_999", false), json))
                .isInstanceOf(NotificationException.class)
                .hasMessageContaining("重定向");
        } finally {
            server.stop(0);
        }
    }

    @Test void webhookApiEncryptsSecretStaysIndependentFromEmailAndValidatesInputs() throws Exception {
        var settings = new SettingsService(dir, masterKey, new JsonStore(mapper));
        var notifications = mock(NotificationService.class);
        var mvc = MockMvcBuilders.standaloneSetup(
            new SettingsController(settings, mock(ModelProbe.class), notifications)).build();

        String whsec = "whsec_" + Base64.getEncoder().encodeToString("secret-key-bytes-1234".getBytes(StandardCharsets.UTF_8));
        String draftWhsec = "whsec_" + Base64.getEncoder().encodeToString("draft-key-bytes-5678".getBytes(StandardCharsets.UTF_8));

        mvc.perform(get("/api/admin/notification/webhook"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.enabled").value(false))
            .andExpect(jsonPath("$.configured").value(false));

        String body = mapper.writeValueAsString(Map.of(
            "enabled", true,
            "url", "https://api.grok.com/v1/automations/webhook/ep_123",
            "authType", "STANDARD_WEBHOOKS",
            "secret", whsec,
            "clearSecret", false,
            "includeEvidence", true
        ));
        var saved = mvc.perform(put("/api/admin/notification/webhook").contentType("application/json").content(body))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.enabled").value(true))
            .andExpect(jsonPath("$.configured").value(true))
            .andExpect(jsonPath("$.secretConfigured").value(true))
            .andExpect(jsonPath("$.includeEvidence").value(true))
            .andExpect(jsonPath("$.secret").doesNotExist())
            .andReturn();
        assertThat(saved.getResponse().getContentAsString()).doesNotContain(whsec);
        assertThat(Files.readString(dir.resolve("settings.json"))).doesNotContain(whsec);

        // 保存邮件配置不得覆盖 Webhook 通知配置
        String emailBody = mapper.writeValueAsString(Map.of("method", "EMAIL", "recipient", "dev@example.invalid",
            "smtp", Map.of("host", "smtp.example.invalid", "port", 465, "from", "bot@example.invalid",
                "username", "bot", "password", "smtp-pass", "security", "TLS")));
        mvc.perform(put("/api/admin/notification").contentType("application/json").content(emailBody))
            .andExpect(status().isOk());
        assertThat(settings.webhookNotificationSnapshot().enabled()).isTrue();
        assertThat(settings.webhookNotificationSnapshot().secret()).isEqualTo(whsec);

        // 测试接口使用草稿参数且不改动已保存配置
        String draftBody = mapper.writeValueAsString(Map.of(
            "enabled", false,
            "url", "https://api.grok.com/v1/automations/webhook/draft",
            "authType", "STANDARD_WEBHOOKS",
            "secret", draftWhsec,
            "clearSecret", false,
            "includeEvidence", false
        ));
        mvc.perform(post("/api/admin/notification/webhook/test").contentType("application/json").content(draftBody))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.ok").value(true));
        var captor = ArgumentCaptor.forClass(WebhookNotificationSettings.class);
        verify(notifications).sendWebhookTest(captor.capture());
        assertThat(captor.getValue().url()).isEqualTo("https://api.grok.com/v1/automations/webhook/draft");
        assertThat(captor.getValue().secret()).isEqualTo(draftWhsec);
        assertThat(settings.webhookNotificationSnapshot().url()).isEqualTo("https://api.grok.com/v1/automations/webhook/ep_123");

        // 校验非 HTTPS 与非法 Base64 whsec_ 密钥
        mvc.perform(put("/api/admin/notification/webhook").contentType("application/json")
                .content(body.replace("https://", "http://")))
            .andExpect(status().isBadRequest());
        mvc.perform(put("/api/admin/notification/webhook").contentType("application/json")
                .content(body.replace(whsec, "whsec_not-valid-base64!!!")))
            .andExpect(status().isBadRequest());
    }

    @Test void outcomeLedgerDeliversEmailAndWebhookIndependentlyAndEncryptsOutbox() throws Exception {
        var store = new JsonStore(mapper);
        var policy = new Policy(new MockEnvironment().withProperty("APP_DATA_DIR", dir.toString())
            .withProperty("GITHUB_TOKEN", "fixture").withProperty("GITHUB_WEBHOOK_SECRET", "fixture"));
        var archive = new Archive(policy, mapper);
        var cipher = new SecretCipher(masterKey);

        List<String> webhookDeliveries = new CopyOnWriteArrayList<>();
        List<String> outboxOnDisk = new CopyOnWriteArrayList<>();
        Path outboxDir = dir.resolve("outbox");
        var emailSettings = new NotificationSettings(NotificationSettings.Method.EMAIL, "dev@example.invalid");
        String whsec = "whsec_" + Base64.getEncoder().encodeToString("outbox-secret-key".getBytes(StandardCharsets.UTF_8));
        var webhookSettings = new WebhookNotificationSettings(true, "https://api.grok.com/v1/automations/webhook/ep",
            WebhookNotificationSettings.AuthType.STANDARD_WEBHOOKS, whsec, false);

        var service = new NotificationService(
            (n, subject, text) -> { throw new NotificationException("邮件通知发送失败，请核对 SMTP 配置"); },
            (hook, payloadJson) -> {
                try (var files = Files.list(outboxDir)) {
                    files.forEach(p -> {
                        try { outboxOnDisk.add(Files.readString(p)); } catch (IOException e) { throw new AssertionError(e); }
                    });
                } catch (IOException e) { throw new AssertionError(e); }
                webhookDeliveries.add(payloadJson);
            }
        );
        var ledger = new OutcomeLedger(dir, cipher, store, archive, service, mapper);
        var pull = new Pull("owner/repo", 9, "b".repeat(40));
        var record = new Archive.Record(UUID.randomUUID().toString(), pull.repository(), 9, pull.head(), "SUCCESS",
            "2026-12-16T08:00:00Z", 500, 1, 1, "", List.of(), List.of(), Map.of(), List.of(), "GITHUB", null, "feat/x", "main");
        var payload = new WebhookNotificationPayload(
            "pr_review.completed", record.id(), "GITHUB", pull.repository(), 9, pull.url(),
            "feat/x", "main", pull.head(), "SUCCESS", "评审完成", record.startedAt(), 500,
            Map.of("P0", 0, "P1", 1, "P2", 0, "total", 1),
            List.of(new WebhookNotificationPayload.ResultItem("LINE", "P1", "R1", "src/App.java", 12, null, "空指针风险", "增加判空", null)),
            List.of(), "", "摘要正文");

        ledger.commit(pull, null, record, emailSettings, "评审完成", "摘要正文", webhookSettings, payload);

        // 即使邮件发送失败，Webhook 仍然独立送达
        assertThat(webhookDeliveries).hasSize(1);
        JsonNode delivered = mapper.readTree(webhookDeliveries.get(0));
        assertThat(delivered.path("results")).hasSize(1);
        assertThat(delivered.path("findings").isMissingNode()).isTrue();
        assertThat(delivered.path("sourceBranch").asText()).isEqualTo("feat/x");
        assertThat(delivered.path("targetBranch").asText()).isEqualTo("main");
        assertThat(delivered.path("headSha").asText()).isEqualTo(pull.head());

        // outbox 落盘文件不得明文包含密钥或评审意见
        assertThat(outboxOnDisk).isNotEmpty().allSatisfy(raw ->
            assertThat(raw).doesNotContain(whsec).doesNotContain("空指针风险"));
        assertThat(archive.record(record.id())).get().satisfies(saved -> {
            assertThat(saved.status()).isEqualTo("SUCCESS");
            assertThat(saved.failure()).contains("通知未送达：邮件通知发送失败");
        });
    }

    @Test void reviewServiceEmitsWebhookPayloadWithResultsFieldAndRespectsIncludeEvidence() throws Exception {
        var store = new JsonStore(mapper);
        var settings = new SettingsService(dir, masterKey, store, "fixture-token", "fixture-secret");
        settings.saveModel(new ModelInput("https://model.example.invalid/v1", "gpt-test", "sk-test-1234"));
        settings.saveRepositories(new RepositoriesInput(List.of("owner/repo")));
        String whsec = "whsec_" + Base64.getEncoder().encodeToString("review-webhook-key".getBytes(StandardCharsets.UTF_8));
        settings.saveWebhookNotification(new WebhookNotificationInput(
            true, "https://api.grok.com/v1/automations/webhook/ep", "STANDARD_WEBHOOKS", whsec, false, false));

        var policy = new Policy(new MockEnvironment().withProperty("APP_DATA_DIR", dir.toString())
            .withProperty("GITHUB_TOKEN", "fixture-token").withProperty("GITHUB_WEBHOOK_SECRET", "fixture-secret"));
        var rules = new RuleWorkspace(dir);
        var archive = new Archive(policy, mapper);
        List<String> payloads = new CopyOnWriteArrayList<>();
        var notifications = new NotificationService((n, s, t) -> {}, (hook, body) -> payloads.add(body));

        var pull = new Pull("owner/repo", 12, "c".repeat(40));
        var platform = mock(PlatformClient.class);
        when(platform.info(pull)).thenReturn(new PlatformClient.Info(pull, "d".repeat(40), "Grok PR", "desc", "feature/grok", "main", true, false, false));
        when(platform.targetCommit(any())).thenReturn("d".repeat(40));
        when(platform.comments(pull)).thenReturn(Map.of());
        when(platform.linePublishBatchSize(pull)).thenReturn(1);
        doAnswer(inv -> {
            List<PlatformClient.LineComment> batch = inv.getArgument(1);
            PlatformClient.PublishedCallback cb = inv.getArgument(2);
            for (var c : batch) cb.accept(c, 100L);
            return null;
        }).when(platform).publishLines(eq(pull), anyList(), any());
        when(platform.summary(eq(pull), any(), anyString())).thenReturn(200L);

        Path workDir = Files.createTempDirectory(dir, "repo");
        Files.writeString(workDir.resolve("App.java"), "class App {\n  void run() { String secret = load(); }\n}\n");
        String patch = "@@ -1,2 +1,3 @@\n class App {\n+  void run() { String secret = load(); }\n }\n";
        ChangedFile changed = new ChangedFile("App.java", "modified", patch, 1, 0);

        ReviewService.SourceFactory sources = (p, base) -> new ReviewSource() {
            @Override public Path root() { return workDir; }
            @Override public String mergeBase(String target, String head) { return "d".repeat(40); }
            @Override public boolean ancestor(String older, String newer) { return false; }
            @Override public List<ChangedFile> diff(String from, String to, int limit) { return List.of(changed); }
            @Override public void export(String commit) {}
            @Override public Map<String, String> skipped() { return Map.of(); }
            @Override public void close() {}
        };
        ReviewService.Engine engine = (model, tools, session, previous, timeout, calls) -> new Findings(
            List.of(new LineFinding("App.java", 2, "P1", "R1", "void run() { String secret = load(); }", "把 void run() { String secret = load(); } 改为安全读取")),
            List.of(new PrFinding("P2", "R5", List.of("App.java"), "缺少测试", "补充单元测试"))
        );

        var reviewService = new FixtureReviewService(policy, platform, settings, notifications, archive, rules, sources,
            (snapshot, model, tools, session, previous, timeout, calls) -> engine.review(model, tools, session, previous, timeout, calls));
        reviewService.review(pull, () -> true);

        assertThat(payloads).hasSize(1);
        JsonNode withoutEvidence = mapper.readTree(payloads.get(0));
        assertThat(withoutEvidence.path("status").asText()).as("payload=%s", payloads.get(0)).isEqualTo("SUCCESS");
        assertThat(withoutEvidence.path("event").asText()).isEqualTo("pr_review.completed");
        assertThat(withoutEvidence.path("sourceBranch").asText()).isEqualTo("feature/grok");
        assertThat(withoutEvidence.path("targetBranch").asText()).isEqualTo("main");
        assertThat(withoutEvidence.path("headSha").asText()).isEqualTo(pull.head());
        assertThat(withoutEvidence.path("counts").path("P1").asInt()).isEqualTo(1);
        assertThat(withoutEvidence.path("counts").path("P2").asInt()).isEqualTo(1);
        assertThat(withoutEvidence.path("results")).hasSize(2);
        assertThat(withoutEvidence.path("findings").isMissingNode()).isTrue();
        assertThat(withoutEvidence.path("results").get(0).has("evidence")).isFalse();
        assertThat(withoutEvidence.path("results").get(0).path("suggestion").asText()).doesNotContain("String secret = load()");

        // 打开 includeEvidence 后再评审一次新提交，应包含代码证据行
        settings.saveWebhookNotification(new WebhookNotificationInput(
            true, "https://api.grok.com/v1/automations/webhook/ep", "STANDARD_WEBHOOKS", "", false, true));
        var pull2 = new Pull("owner/repo", 13, "e".repeat(40));
        when(platform.info(pull2)).thenReturn(new PlatformClient.Info(pull2, "d".repeat(40), "Grok PR 2", "desc", "feature/grok-2", "main", true, false, false));
        when(platform.comments(pull2)).thenReturn(Map.of());
        when(platform.linePublishBatchSize(pull2)).thenReturn(1);
        doAnswer(inv -> {
            List<PlatformClient.LineComment> batch = inv.getArgument(1);
            PlatformClient.PublishedCallback cb = inv.getArgument(2);
            for (var c : batch) cb.accept(c, 101L);
            return null;
        }).when(platform).publishLines(eq(pull2), anyList(), any());
        when(platform.summary(eq(pull2), any(), anyString())).thenReturn(201L);

        reviewService.review(pull2, () -> true);
        assertThat(payloads).hasSize(2);
        JsonNode withEvidence = mapper.readTree(payloads.get(1));
        assertThat(withEvidence.path("results").get(0).path("evidence").asText()).contains("String secret = load()");
    }

    @Test void retriesTransientTimeoutAndServerErrorsWithSameWebhookIdAndFailsFastOnAuthError() throws Exception {
        byte[] rawKey = "retry-signing-key-32-bytes-value".getBytes(StandardCharsets.UTF_8);
        String whsec = "whsec_" + Base64.getEncoder().encodeToString(rawKey);
        AtomicInteger flakyCalls = new AtomicInteger();
        AtomicInteger slowCalls = new AtomicInteger();
        AtomicInteger authCalls = new AtomicInteger();
        List<String> seenIds = new CopyOnWriteArrayList<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/flaky", ex -> {
            ex.getRequestBody().readAllBytes();
            seenIds.add(ex.getRequestHeaders().getFirst("webhook-id"));
            int n = flakyCalls.incrementAndGet();
            if (n == 1) {
                try { Thread.sleep(300); } catch (InterruptedException ignored) {}
                ex.sendResponseHeaders(200, -1);
            } else if (n == 2) {
                ex.sendResponseHeaders(502, -1);
            } else {
                ex.sendResponseHeaders(200, -1);
            }
            ex.close();
        });
        server.createContext("/always-slow", ex -> {
            ex.getRequestBody().readAllBytes();
            slowCalls.incrementAndGet();
            try { Thread.sleep(300); } catch (InterruptedException ignored) {}
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        server.createContext("/auth-fail", ex -> {
            ex.getRequestBody().readAllBytes();
            authCalls.incrementAndGet();
            ex.sendResponseHeaders(401, -1);
            ex.close();
        });
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            List<Long> sleeps = new ArrayList<>();
            AtomicInteger idSeq = new AtomicInteger();
            var sender = new WebhookNotificationSender(
                WebhookNotificationSender.defaultClientBuilder().build(),
                Clock.fixed(Instant.ofEpochSecond(1765872000L), ZoneOffset.UTC),
                () -> "msg_" + idSeq.incrementAndGet(),
                Duration.ofMillis(120),
                3,
                10L,
                sleeps::add
            );
            String json = mapper.writeValueAsString(WebhookNotificationPayload.testPayload());

            // 第 1 次超时、第 2 次 502、第 3 次 200：应重试成功且复用同一个 webhook-id
            sender.send(new WebhookNotificationSettings(true, base + "/flaky",
                WebhookNotificationSettings.AuthType.STANDARD_WEBHOOKS, whsec, false), json);
            assertThat(flakyCalls.get()).isEqualTo(3);
            assertThat(seenIds).hasSize(3).containsOnly("msg_1");
            assertThat(sleeps).containsExactly(10L, 20L);

            // 连续 3 次均超时：抛出“Webhook 请求超时”
            sleeps.clear();
            assertThatThrownBy(() -> sender.send(new WebhookNotificationSettings(true, base + "/always-slow",
                WebhookNotificationSettings.AuthType.BEARER, "token-1", false), json))
                .isInstanceOf(NotificationException.class)
                .hasMessage("Webhook 请求超时");
            assertThat(slowCalls.get()).isEqualTo(3);
            assertThat(sleeps).containsExactly(10L, 20L);

            // 401 鉴权失败不重试
            sleeps.clear();
            assertThatThrownBy(() -> sender.send(new WebhookNotificationSettings(true, base + "/auth-fail",
                WebhookNotificationSettings.AuthType.BEARER, "token-1", false), json))
                .isInstanceOf(NotificationException.class)
                .hasMessageContaining("鉴权失败");
            assertThat(authCalls.get()).isEqualTo(1);
            assertThat(sleeps).isEmpty();
        } finally {
            server.stop(0);
        }
    }

    @Test void fallsBackToHealthyIpWhenFirstDnsAddressBlackholes() throws Exception {
        AtomicInteger delivered = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", ex -> {
            ex.getRequestBody().readAllBytes();
            delivered.incrementAndGet();
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        server.start();
        try {
            InetAddress blackholeIp = InetAddress.getByAddress("cursor-multi-ip.test", new byte[]{(byte) 192, 0, 2, 1});
            InetAddress healthyIp = InetAddress.getByAddress("cursor-multi-ip.test", new byte[]{127, 0, 0, 1});
            List<String> attemptedIps = new CopyOnWriteArrayList<>();
            Dns multiIpDns = hostname -> List.of(blackholeIp, healthyIp);
            SocketFactory flakyFactory = new SocketFactory() {
                @Override public Socket createSocket() {
                    return new Socket() {
                        @Override public void connect(SocketAddress endpoint, int timeout) throws IOException {
                            InetSocketAddress isa = (InetSocketAddress) endpoint;
                            String ip = isa.getAddress().getHostAddress();
                            attemptedIps.add(ip);
                            if ("192.0.2.1".equals(ip)) {
                                try {
                                    Thread.sleep(timeout > 0 ? timeout : 5000L);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                throw new SocketTimeoutException("connect timed out");
                            }
                            super.connect(endpoint, timeout);
                        }
                    };
                }
                @Override public Socket createSocket(String host, int port) { throw new UnsupportedOperationException(); }
                @Override public Socket createSocket(String host, int port, InetAddress localHost, int localPort) { throw new UnsupportedOperationException(); }
                @Override public Socket createSocket(InetAddress host, int port) { throw new UnsupportedOperationException(); }
                @Override public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) { throw new UnsupportedOperationException(); }
            };

            OkHttpClient client = WebhookNotificationSender.defaultClientBuilder()
                .dns(multiIpDns)
                .socketFactory(flakyFactory)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
            var sender = new WebhookNotificationSender(
                client,
                Clock.fixed(Instant.ofEpochSecond(1765872000L), ZoneOffset.UTC),
                () -> "msg_failover",
                Duration.ofSeconds(5),
                1,
                0L,
                ms -> {}
            );

            String url = "http://cursor-multi-ip.test:" + server.getAddress().getPort() + "/hook";
            String json = mapper.writeValueAsString(WebhookNotificationPayload.testPayload());
            long startMs = System.currentTimeMillis();
            sender.send(new WebhookNotificationSettings(true, url, WebhookNotificationSettings.AuthType.BEARER, "token-1", false), json);
            long elapsedMs = System.currentTimeMillis() - startMs;

            assertThat(delivered.get()).isEqualTo(1);
            assertThat(attemptedIps).contains("192.0.2.1", "127.0.0.1");
            assertThat(attemptedIps.get(0)).isEqualTo("192.0.2.1");
            assertThat(elapsedMs).isLessThan(3000L);
        } finally {
            server.stop(0);
        }
    }
}
