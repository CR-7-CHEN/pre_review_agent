package dev.prreview.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.prreview.notify.NotificationService;
import dev.prreview.platform.Platform;
import dev.prreview.storage.JsonStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class PlatformOnboardingTest {
    @TempDir Path dir;
    final ObjectMapper mapper = new ObjectMapper();
    final String master = Base64.getEncoder().encodeToString(new byte[32]);

    SettingsService openSettings() {
        return new SettingsService(dir, master, new JsonStore(mapper));
    }

    @Test void savingTokenWithoutSecretAutoGeneratesWebhookSecretForFirstSetup() {
        var settings = openSettings();
        var gh = settings.saveGithub(new GithubInput("ghp_auto_secret_token_1234", ""));
        assertThat(gh.tokenConfigured()).isTrue();
        assertThat(gh.secretConfigured()).isTrue();
        assertThat(settings.webhookSecret()).matches("[0-9a-f]{64}");

        var gl = settings.saveGitlab(new GitlabInput("", "glpat_auto_secret_token_1234", ""));
        assertThat(gl.tokenConfigured()).isTrue();
        assertThat(gl.secretConfigured()).isTrue();
        assertThat(settings.gitlabWebhookSecret()).matches("[0-9a-f]{64}");
    }

    @Test void githubProbeListsReposAndManagesWebhooksEndToEnd() throws Exception {
        List<String> calls = new CopyOnWriteArrayList<>();
        List<Map<String, Object>> hooks = new CopyOnWriteArrayList<>();
        AtomicInteger nextHookId = new AtomicInteger(10);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/user/repos", ex -> {
            calls.add(ex.getRequestMethod() + " " + ex.getRequestURI());
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            if (!"Bearer ghp_valid_token_9999".equals(auth)) {
                reply(ex, 401, "{\"message\":\"Bad credentials\"}");
                return;
            }
            String body = ex.getRequestURI().getQuery().contains("page=1")
                ? "[{\"full_name\":\"Acme/Api\",\"private\":true,\"permissions\":{\"admin\":true}},"
                  + "{\"full_name\":\"Acme/Docs\",\"private\":false,\"permissions\":{\"admin\":false}}]"
                : "[]";
            reply(ex, 200, body);
        });
        server.createContext("/user", ex -> {
            calls.add(ex.getRequestMethod() + " " + ex.getRequestURI());
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            if (!"Bearer ghp_valid_token_9999".equals(auth)) {
                reply(ex, 401, "{\"message\":\"Bad credentials\"}");
                return;
            }
            ex.getResponseHeaders().add("X-OAuth-Scopes", "repo, admin:repo_hook");
            reply(ex, 200, "{\"login\":\"octo-reviewer\"}");
        });
        server.createContext("/repos/acme/api/hooks", ex -> {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            calls.add(method + " " + path);
            if ("GET".equals(method)) {
                reply(ex, 200, mapper.writeValueAsString(hooks));
                return;
            }
            if ("POST".equals(method)) {
                JsonNode body = mapper.readTree(ex.getRequestBody().readAllBytes());
                int id = nextHookId.incrementAndGet();
                hooks.add(Map.of(
                    "id", id,
                    "events", mapper.convertValue(body.path("events"), List.class),
                    "config", Map.of("url", body.path("config").path("url").asText(),
                        "secret", body.path("config").path("secret").asText())
                ));
                reply(ex, 201, "{\"id\":" + id + "}");
                return;
            }
            if ("PATCH".equals(method)) {
                JsonNode body = mapper.readTree(ex.getRequestBody().readAllBytes());
                int id = Integer.parseInt(path.substring(path.lastIndexOf('/') + 1));
                hooks.removeIf(h -> ((Number) h.get("id")).intValue() == id);
                hooks.add(Map.of(
                    "id", id,
                    "events", mapper.convertValue(body.path("events"), List.class),
                    "config", Map.of("url", body.path("config").path("url").asText(),
                        "secret", body.path("config").path("secret").asText())
                ));
                reply(ex, 200, "{\"id\":" + id + "}");
                return;
            }
            if ("DELETE".equals(method)) {
                int id = Integer.parseInt(path.substring(path.lastIndexOf('/') + 1));
                hooks.removeIf(h -> ((Number) h.get("id")).intValue() == id);
                reply(ex, 204, "");
                return;
            }
            reply(ex, 405, "{}");
        });
        server.createContext("/repos/acme/docs/hooks", ex -> {
            calls.add(ex.getRequestMethod() + " " + ex.getRequestURI().getPath());
            reply(ex, 403, "{\"message\":\"Resource not accessible by personal access token\"}");
        });
        server.start();
        try {
            var settings = openSettings();
            var onboarding = new PlatformOnboarding(settings, mapper, URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"), null);

            var badProbe = onboarding.testGithub(new GithubInput("ghp_wrong_token", ""));
            assertThat(badProbe.ok()).isFalse();
            assertThat(badProbe.code()).isEqualTo("AUTHENTICATION_FAILED");
            assertThat(badProbe.message()).doesNotContain("ghp_wrong_token");

            var okProbe = onboarding.testGithub(new GithubInput("ghp_valid_token_9999", ""));
            assertThat(okProbe.ok()).isTrue();
            assertThat(okProbe.message()).contains("octo-reviewer").contains("自动配置 Webhook");

            settings.saveGithub(new GithubInput("ghp_valid_token_9999", ""));
            var list = onboarding.listRepositories(Platform.GITHUB);
            assertThat(list.items()).extracting(PlatformOnboarding.RepoItem::canonical)
                .containsExactly("acme/api", "acme/docs");

            String hookUrl = "https://review.example.com/webhook/github";
            var created = onboarding.enableRepository(Platform.GITHUB, "Acme/Api", hookUrl, true);
            assertThat(created.enabled()).isTrue();
            assertThat(created.webhookStatus()).isEqualTo("CREATED");
            assertThat(created.repositories()).containsExactly("acme/api");
            assertThat(hooks).hasSize(1);
            @SuppressWarnings("unchecked")
            Map<String, String> savedConfig = (Map<String, String>) hooks.get(0).get("config");
            assertThat(savedConfig.get("url")).isEqualTo(hookUrl);
            assertThat(savedConfig.get("secret")).isEqualTo(settings.webhookSecret());

            // 再次启用同一个仓库应更新已有 Webhook，不重复创建
            var updated = onboarding.enableRepository(Platform.GITHUB, "Acme/Api", hookUrl, true);
            assertThat(updated.webhookStatus()).isEqualTo("UPDATED");
            assertThat(hooks).hasSize(1);

            // 缺少 Webhook 写权限时降级：仍加入白名单并给出明确提示
            var denied = onboarding.enableRepository(Platform.GITHUB, "Acme/Docs", hookUrl, true);
            assertThat(denied.enabled()).isTrue();
            assertThat(denied.webhookStatus()).isEqualTo("PERMISSION_DENIED");
            assertThat(settings.repositories()).containsExactlyInAnyOrder("acme/api", "acme/docs");

            // 停用仓库应同时移出白名单并删除对应 Webhook
            var removed = onboarding.disableRepository(Platform.GITHUB, "Acme/Api", hookUrl, true);
            assertThat(removed.enabled()).isFalse();
            assertThat(removed.webhookStatus()).isEqualTo("REMOVED");
            assertThat(hooks).isEmpty();
            assertThat(settings.repositories()).containsExactly("acme/docs");
        } finally {
            server.stop(0);
        }
    }

    @Test void gitlabProbeProtectsOldTokenOnInstanceSwitchAndManagesSubgroupWebhooks() throws Exception {
        List<Map<String, Object>> hooks = new CopyOnWriteArrayList<>();
        AtomicInteger nextHookId = new AtomicInteger(20);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v4/user", ex -> {
            if (!"glpat_valid_token_8888".equals(ex.getRequestHeaders().getFirst("PRIVATE-TOKEN"))) {
                reply(ex, 401, "{\"message\":\"401 Unauthorized\"}");
                return;
            }
            reply(ex, 200, "{\"username\":\"gl-bot\"}");
        });
        server.createContext("/api/v4/projects", ex -> {
            String rawPath = ex.getRequestURI().getRawPath();
            String method = ex.getRequestMethod();
            if ("/api/v4/projects".equals(rawPath)) {
                reply(ex, 200, "[{\"path_with_namespace\":\"Team/Sub/Service\",\"visibility\":\"private\"}]");
                return;
            }
            if (rawPath.startsWith("/api/v4/projects/team%2Fsub%2Fservice/hooks")) {
                if ("GET".equals(method)) {
                    reply(ex, 200, mapper.writeValueAsString(hooks));
                    return;
                }
                if ("POST".equals(method)) {
                    JsonNode body = mapper.readTree(ex.getRequestBody().readAllBytes());
                    assertThat(body.path("merge_requests_events").asBoolean()).isTrue();
                    assertThat(body.path("push_events").asBoolean()).isFalse();
                    assertThat(body.path("enable_ssl_verification").asBoolean()).isTrue();
                    int id = nextHookId.incrementAndGet();
                    hooks.add(Map.of("id", id, "url", body.path("url").asText(), "token", body.path("token").asText()));
                    reply(ex, 201, "{\"id\":" + id + "}");
                    return;
                }
                if ("PUT".equals(method)) {
                    JsonNode body = mapper.readTree(ex.getRequestBody().readAllBytes());
                    int id = Integer.parseInt(rawPath.substring(rawPath.lastIndexOf('/') + 1));
                    hooks.removeIf(h -> ((Number) h.get("id")).intValue() == id);
                    hooks.add(Map.of("id", id, "url", body.path("url").asText(), "token", body.path("token").asText()));
                    reply(ex, 200, "{\"id\":" + id + "}");
                    return;
                }
                if ("DELETE".equals(method)) {
                    int id = Integer.parseInt(rawPath.substring(rawPath.lastIndexOf('/') + 1));
                    hooks.removeIf(h -> ((Number) h.get("id")).intValue() == id);
                    reply(ex, 204, "");
                    return;
                }
            }
            reply(ex, 404, "{}");
        });
        server.start();
        try {
            var settings = openSettings();
            settings.saveGitlab(new GitlabInput("https://gitlab.first.invalid", "glpat_valid_token_8888", "first-secret-123"));
            URI gitlabApi = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v4/");
            var onboarding = new PlatformOnboarding(settings, mapper, URI.create("http://127.0.0.1:1/"), gitlabApi);

            // 换实例地址但未填新令牌时必须拒绝，绝不把旧实例令牌发往新主机
            assertThatThrownBy(() -> onboarding.testGitlab(new GitlabInput("https://gitlab.other.invalid", "", "")))
                .isInstanceOf(AdminException.class)
                .hasMessageContaining("新实例的令牌");

            var ok = onboarding.testGitlab(new GitlabInput("", "", ""));
            assertThat(ok.ok()).isTrue();
            assertThat(ok.message()).contains("gl-bot").contains("https://gitlab.first.invalid");

            var list = onboarding.listRepositories(Platform.GITLAB);
            assertThat(list.items()).singleElement().satisfies(item -> {
                assertThat(item.fullName()).isEqualTo("Team/Sub/Service");
                assertThat(item.canonical()).isEqualTo("gitlab:team/sub/service");
                assertThat(item.privateRepo()).isTrue();
                assertThat(item.enabled()).isFalse();
            });

            String hookUrl = "https://review.example.com/webhook/gitlab";
            var created = onboarding.enableRepository(Platform.GITLAB, "Team/Sub/Service", hookUrl, true);
            assertThat(created.webhookStatus()).isEqualTo("CREATED");
            assertThat(created.repositories()).containsExactly("gitlab:team/sub/service");
            assertThat(hooks).hasSize(1);
            assertThat(hooks.get(0).get("token")).isEqualTo("first-secret-123");

            var updated = onboarding.enableRepository(Platform.GITLAB, "Team/Sub/Service", hookUrl, true);
            assertThat(updated.webhookStatus()).isEqualTo("UPDATED");
            assertThat(hooks).hasSize(1);

            var removed = onboarding.disableRepository(Platform.GITLAB, "Team/Sub/Service", hookUrl, true);
            assertThat(removed.webhookStatus()).isEqualTo("REMOVED");
            assertThat(hooks).isEmpty();
            assertThat(settings.repositories()).isEmpty();
        } finally {
            server.stop(0);
        }
    }

    @Test void controllerDerivesPublicWebhookUrlSafelyAndNeverReturns401ForUpstreamErrors() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/user/repos", ex -> reply(ex, 401, "{\"message\":\"Bad credentials\"}"));
        server.createContext("/repos/acme/app/hooks", ex -> {
            if ("GET".equals(ex.getRequestMethod())) reply(ex, 200, "[]");
            else reply(ex, 201, "{\"id\":77}");
        });
        server.start();
        try {
            var settings = openSettings();
            settings.saveGithub(new GithubInput("ghp_controller_token_1", ""));
            var onboarding = new PlatformOnboarding(settings, mapper, URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"), null);
            var mvc = MockMvcBuilders.standaloneSetup(
                new SettingsController(settings, mock(ModelProbe.class), mock(NotificationService.class), onboarding)).build();

            // 上游 401 不得返回 HTTP 401，避免前端误判管理员会话过期而登出
            mvc.perform(get("/api/admin/github/repositories"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_FAILED"));

            // 本地回环地址跳过远程建 Webhook，仍加入白名单
            mvc.perform(post("/api/admin/github/repositories/connect")
                    .secure(true).with(req -> { req.setScheme("https"); req.setServerName("127.0.0.1"); req.setServerPort(8443); return req; })
                    .contentType("application/json")
                    .content("{\"repository\":\"acme/app\",\"enabled\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.webhookStatus").value("MANUAL_REQUIRED"))
                .andExpect(jsonPath("$.repositories[0]").value("acme/app"));

            // 公网 HTTPS 域名自动派生 webhookUrl 并创建 Webhook
            mvc.perform(post("/api/admin/github/repositories/connect")
                    .secure(true).with(req -> { req.setScheme("https"); req.setServerName("review.example.com"); req.setServerPort(443); return req; })
                    .contentType("application/json")
                    .content("{\"repository\":\"acme/app\",\"enabled\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.webhookStatus").value("CREATED"));
        } finally {
            server.stop(0);
        }
    }

    @Test void publicWebhookUrlRejectsHttpAndLoopbackHosts() {
        assertThat(PlatformOnboarding.publicWebhookUrl("http", "review.example.com", 80, "", Platform.GITHUB)).isNull();
        assertThat(PlatformOnboarding.publicWebhookUrl("https", "localhost", 443, "", Platform.GITHUB)).isNull();
        assertThat(PlatformOnboarding.publicWebhookUrl("https", "127.0.0.1", 8443, "", Platform.GITLAB)).isNull();
        assertThat(PlatformOnboarding.publicWebhookUrl("https", "review.example.com", 443, "", Platform.GITHUB))
            .isEqualTo("https://review.example.com/webhook/github");
        assertThat(PlatformOnboarding.publicWebhookUrl("https", "review.example.com", 8443, "/pr", Platform.GITLAB))
            .isEqualTo("https://review.example.com:8443/pr/webhook/gitlab");
    }

    @Test void connectProbesBeforeSavingAndManualSetupCopiesTheStoredSecret() throws Exception {
        var settings = openSettings();
        settings.saveGithub(new GithubInput("previous-fixture", ""));
        String secret = settings.webhookSecret();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/user", ex -> {
            if (ex.getRequestHeaders().getFirst("Authorization").endsWith("invalid")) {
                reply(ex, 401, "{}");
            } else {
                reply(ex, 200, "{\"login\":\"octo\"}");
            }
        });
        server.createContext("/user/repos", ex -> reply(ex, 200,
            "[{\"full_name\":\"Acme/Api\",\"permissions\":{\"admin\":true}}]"));
        server.createContext("/repos/acme/api/hooks", ex -> reply(ex, 403, "{}"));
        server.start();
        try {
            var onboarding = new PlatformOnboarding(settings, mapper,
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"), null);
            var mvc = MockMvcBuilders.standaloneSetup(
                new SettingsController(settings, mock(ModelProbe.class), mock(NotificationService.class), onboarding)).build();
            mvc.perform(post("/api/admin/github/connect").contentType("application/json")
                    .content("{\"token\":\"invalid\"}")).andExpect(status().isBadRequest());
            assertThat(settings.githubToken()).isEqualTo("previous-fixture");
            var connected = mvc.perform(post("/pr/api/admin/github/connect").contextPath("/pr")
                    .with(req -> { req.setScheme("https"); req.setServerName("review.example.com"); req.setServerPort(443); return req; })
                    .contentType("application/json").content("{\"token\":\"next-fixture\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("octo")))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("仅支持手动配置 Webhook")))
                .andExpect(jsonPath("$.repositories.items[0].canonical").value("acme/api"))
                .andExpect(jsonPath("$.repositories.webhookUrl").value("https://review.example.com/pr/webhook/github"))
                .andReturn().getResponse().getContentAsString();
            assertThat(connected).doesNotContain(secret, "next-fixture");
            assertThat(openSettings().githubToken()).isEqualTo("next-fixture");
            assertThat(openSettings().webhookSecret()).isEqualTo(secret);
            String body = "{\"repository\":\"acme/api\",\"enabled\":true}";
            mvc.perform(post("/api/admin/github/webhook-secret").contentType("application/json").content(body))
                .andExpect(status().isBadRequest());
            mvc.perform(post("/api/admin/github/repositories/connect").contentType("application/json").content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(true));
            mvc.perform(post("/api/admin/github/webhook-secret").contentType("application/json").content(body))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.secret").value(secret));
            mvc.perform(post("/api/admin/github/repositories/connect").contentType("application/json")
                    .content("{\"repository\":\"acme/api\"}")).andExpect(status().isBadRequest());
            assertThat(settings.repositories()).contains("acme/api");
        } finally {
            server.stop(0);
        }
    }

    @Test void instanceChangeNeverProbesAnOldTokenAndGeneratesANewSecretOnConnect() throws Exception {
        var settings = openSettings();
        settings.saveGitlab(new GitlabInput("", "first-fixture", "first-hook-fixture"));
        settings.saveRepositories(new RepositoriesInput(List.of("gitlab:group/app", "owner/other")));
        var calls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v4/user", ex -> {
            calls.incrementAndGet();
            reply(ex, 200, "{\"username\":\"bot\"}");
        });
        server.createContext("/api/v4/personal_access_tokens/self", ex -> reply(ex, 200, "{\"scopes\":[\"read_api\"]}"));
        server.createContext("/api/v4/projects", ex -> reply(ex, 200, "[{\"path_with_namespace\":\"group/app\"}]"));
        server.start();
        try {
            var onboarding = new PlatformOnboarding(settings, mapper, null,
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v4/"));
            assertThatThrownBy(() -> onboarding.testGitlab(new GitlabInput("https://other.invalid", "first-fixture", "")))
                .isInstanceOf(AdminException.class);
            assertThat(calls).hasValue(0);
            var mvc = MockMvcBuilders.standaloneSetup(
                new SettingsController(settings, mock(ModelProbe.class), mock(NotificationService.class), onboarding)).build();
            mvc.perform(post("/api/admin/gitlab/connect").contentType("application/json")
                    .content("{\"url\":\"https://other.invalid\",\"token\":\"next-fixture\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("仅支持手动配置 Webhook")))
                .andExpect(jsonPath("$.repositories.items[0].enabled").value(false));
            assertThat(settings.gitlabWebhookSecret()).matches("[0-9a-f]{64}");
            assertThat(openSettings().repositories()).containsExactly("owner/other");
        } finally {
            server.stop(0);
        }
    }

    @Test void findsExistingHookOnLaterPageAndNeverCreatesOnMalformedResults() throws Exception {
        var settings = openSettings();
        settings.saveGithub(new GithubInput("fixture-token", ""));
        var url = "https://review.example.com/pr/webhook/github";
        var writes = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/repos/acme/api/hooks", ex -> {
            if (!"GET".equals(ex.getRequestMethod())) {
                writes.add(ex.getRequestMethod() + " " + ex.getRequestURI().getPath());
                reply(ex, 200, "{}");
            } else if (ex.getRequestURI().getQuery().contains("&page=2")) {
                reply(ex, 200, "[{\"id\":42,\"config\":{\"url\":\"" + url + "\"}}]");
            } else {
                ex.getResponseHeaders().add("Link", "<https://api.github.com/repos/acme/api/hooks?page=2>; rel=\"next\"");
                reply(ex, 200, "[]");
            }
        });
        server.createContext("/repos/acme/bad/hooks", ex -> {
            if (!"GET".equals(ex.getRequestMethod())) writes.add(ex.getRequestMethod());
            reply(ex, 200, "{}");
        });
        server.start();
        try {
            var onboarding = new PlatformOnboarding(settings, mapper,
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"), null);
            onboarding.disableRepository(Platform.GITHUB, "acme/api", url, true);
            assertThat(writes).isEmpty();
            assertThat(onboarding.enableRepository(Platform.GITHUB, "acme/api", url, true).webhookStatus()).isEqualTo("UPDATED");
            assertThat(onboarding.disableRepository(Platform.GITHUB, "acme/api", url, true).webhookStatus()).isEqualTo("REMOVED");
            assertThat(onboarding.enableRepository(Platform.GITHUB, "acme/bad", url, true).webhookStatus()).isEqualTo("FAILED");
            assertThat(writes).containsExactly("PATCH /repos/acme/api/hooks/42", "DELETE /repos/acme/api/hooks/42");
        } finally {
            server.stop(0);
        }
    }

    @Test void failedDiscoveryKeepsPriorConfigAndStalePagesCannotChangeAnotherConnection() throws Exception {
        var settings = openSettings();
        settings.saveGithub(new GithubInput("previous-fixture", ""));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/user", ex -> {
            ex.getResponseHeaders().add("X-OAuth-Scopes", "repo");
            reply(ex, 200, "{\"login\":\"bot\"}");
        });
        server.createContext("/user/repos", ex -> {
            if (ex.getRequestHeaders().getFirst("Authorization").endsWith("forbidden")) {
                reply(ex, 403, "{}");
            } else if (ex.getRequestURI().getQuery().contains("&page=2")) {
                reply(ex, 200, "[{\"full_name\":\"team/last\"}]");
            } else {
                ex.getResponseHeaders().add("Link", "<https://api.github.com/user/repos?page=2>; rel=\"next\"");
                reply(ex, 200, "[{\"full_name\":\"team/first\",\"permissions\":{\"admin\":true}}]");
            }
        });
        server.start();
        try {
            var onboarding = new PlatformOnboarding(settings, mapper,
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"), null);
            var oldPage = onboarding.listRepositories(Platform.GITHUB);
            assertThatThrownBy(() -> onboarding.connectGithub(new GithubInput("forbidden", ""), null))
                .isInstanceOf(AdminException.class);
            assertThat(openSettings().githubToken()).isEqualTo("previous-fixture");
            var connected = onboarding.connectGithub(new GithubInput("current-fixture", ""), null);
            assertThat(connected.message()).contains("支持自动配置 Webhook");
            assertThat(connected.repositories().truncated()).isTrue();
            var next = onboarding.listRepositories(Platform.GITHUB, 2, false, connected.repositories().connectionId(), null);
            assertThat(next.items()).extracting(PlatformOnboarding.RepoItem::canonical).containsExactly("team/last");
            assertThat(next.truncated()).isFalse();
            var stale = new RepoToggleInput("team/first", true, true, oldPage.connectionId());
            assertThatThrownBy(() -> onboarding.toggleRepository(Platform.GITHUB, stale, null))
                .isInstanceOf(AdminException.class).hasMessageContaining("刷新");
            assertThat(settings.repositories()).isEmpty();
        } finally {
            server.stop(0);
        }
    }

    @Test void concurrentEnablesCreateOneHookAndTheSecondUpdatesIt() throws Exception {
        var settings = openSettings();
        settings.saveGithub(new GithubInput("fixture-token", ""));
        String url = "https://review.example.com/pr/webhook/github";
        var writes = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/repos/owner/repo/hooks", ex -> {
            if (ex.getRequestMethod().equals("GET")) {
                reply(ex, 200, writes.isEmpty() ? "[]" : "[{\"id\":7,\"config\":{\"url\":\"" + url + "\"}}]");
            } else {
                writes.add(ex.getRequestMethod());
                reply(ex, 200, "{\"id\":7}");
            }
        });
        server.start();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var onboarding = new PlatformOnboarding(settings, mapper,
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"), null);
            var start = new java.util.concurrent.CyclicBarrier(2);
            java.util.concurrent.Callable<String> enable = () -> {
                start.await(5, java.util.concurrent.TimeUnit.SECONDS);
                return onboarding.enableRepository(Platform.GITHUB, "Owner/Repo", url, true).webhookStatus();
            };
            var first = pool.submit(enable);
            var second = pool.submit(enable);
            assertThat(List.of(first.get(), second.get())).containsExactlyInAnyOrder("CREATED", "UPDATED");
            assertThat(writes).containsExactly("POST", "PATCH");
            assertThat(openSettings().repositories()).containsExactly("owner/repo");
        } finally {
            pool.shutdownNow();
            server.stop(0);
        }
    }

    @Test void connectTimeoutMapsHttpAndSocketTimeoutsToTimeoutCode() throws Exception {
        var settings = openSettings();
        var client = mock(java.net.http.HttpClient.class);
        org.mockito.Mockito.when(client.sendAsync(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
            .thenReturn(java.util.concurrent.CompletableFuture.failedFuture(new java.net.http.HttpTimeoutException("request timed out")))
            .thenReturn(java.util.concurrent.CompletableFuture.failedFuture(new IOException("wrapped", new java.net.SocketTimeoutException("read timed out"))));
        var onboarding = new PlatformOnboarding(settings, mapper, URI.create("https://api.github.com/"), null, HttpSender.of(client));
        var mvc = MockMvcBuilders.standaloneSetup(
            new SettingsController(settings, mock(ModelProbe.class), mock(NotificationService.class), onboarding)).build();

        mvc.perform(post("/api/admin/github/connect").contentType("application/json")
                .content("{\"token\":\"ghp_timeout_token_1234\"}"))
            .andExpect(status().isBadGateway())
            .andExpect(jsonPath("$.code").value("TIMEOUT"))
            .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("超时")));

        mvc.perform(post("/api/admin/github/connect").contentType("application/json")
                .content("{\"token\":\"ghp_timeout_token_1234\"}"))
            .andExpect(status().isBadGateway())
            .andExpect(jsonPath("$.code").value("TIMEOUT"))
            .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("超时")));
    }

    @Test void connectProbesEnabledRepositoryAndDoesNotNameUnselectedRepos() throws Exception {
        var settings = openSettings();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/user", ex -> reply(ex, 200, "{\"login\":\"octo\"}"));
        server.createContext("/user/repos", ex -> reply(ex, 200,
            "[{\"full_name\":\"Acme/Alpha\",\"permissions\":{\"admin\":true}},"
            + "{\"full_name\":\"Acme/Beta\",\"permissions\":{\"admin\":true}}]"));
        server.createContext("/repos/acme/alpha/hooks", ex -> reply(ex, 403, "{}"));
        server.createContext("/repos/acme/beta/hooks", ex -> reply(ex, 403, "{}"));
        server.start();
        try {
            var onboarding = new PlatformOnboarding(settings, mapper,
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"), null);

            // 未启用任何仓库时，不应点名未选中的 Acme/Alpha
            var noneEnabled = onboarding.connectGithub(new GithubInput("ghp_fine_grained_1", ""), null);
            assertThat(noneEnabled.message())
                .contains("仅支持手动配置 Webhook")
                .doesNotContain("Acme/Alpha");

            // 启用 Acme/Beta 后，应优先探测已启用的 Acme/Beta 而非字母排第一的 Acme/Alpha
            settings.saveRepositories(new RepositoriesInput(List.of("acme/beta")));
            var betaEnabled = onboarding.connectGithub(new GithubInput("", ""), null);
            assertThat(betaEnabled.message())
                .contains("Acme/Beta")
                .contains("仅支持手动配置 Webhook")
                .doesNotContain("Acme/Alpha");
        } finally {
            server.stop(0);
        }
    }

    private static void reply(com.sun.net.httpserver.HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) ex.getResponseBody().write(bytes);
        ex.close();
    }
}
