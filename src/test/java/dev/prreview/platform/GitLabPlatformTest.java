package dev.prreview.platform;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import dev.prreview.admin.*;
import dev.prreview.finding.*;
import dev.prreview.notify.*;
import dev.prreview.review.*;
import dev.prreview.storage.JsonStore;
import dev.prreview.webhook.WebhookController;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class GitLabPlatformTest {
    @TempDir Path dir;
    final ObjectMapper mapper = new ObjectMapper();
    final Queue<Step> script = new ConcurrentLinkedQueue<>();
    final List<Call> calls = new CopyOnWriteArrayList<>();
    HttpServer server;
    GitLabClient gitlab;

    record Step(String method, String path, int status, Object result) {}
    record Call(String method, String path, JsonNode json, String token) {}

    @BeforeEach void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", e -> {
            var step = script.poll();
            String path = e.getRequestURI().getRawPath() + (e.getRequestURI().getRawQuery() == null ? "" : "?" + e.getRequestURI().getRawQuery());
            byte[] body = e.getRequestBody().readAllBytes();
            calls.add(new Call(e.getRequestMethod(), path, body.length == 0 ? null : mapper.readTree(body),
                e.getRequestHeaders().getFirst("PRIVATE-TOKEN")));
            boolean ok = step != null && step.method().equals(e.getRequestMethod()) && step.path().equals(path);
            byte[] outBytes = mapper.writeValueAsBytes(ok ? step.result() : Map.of("message", "unexpected: " + e.getRequestMethod() + " " + path));
            e.sendResponseHeaders(ok ? step.status() : 500, outBytes.length);
            try (var out = e.getResponseBody()) { out.write(outBytes); }
        });
        server.start();
        gitlab = new GitLabClient(mapper, "glpat-fixture-token", URI.create(localOrigin()));
    }

    String localOrigin() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
    @AfterEach void stop() { server.stop(0); }

    void step(String method, String path, int status, Object body) {
        script.add(new Step(method, path, status, body));
    }

    @Test void repositoriesConfigSupportsPerRepoPlatformIncludingNestedGitLabGroups() {
        var settings = new SettingsService(dir, Base64.getEncoder().encodeToString(new byte[32]), new JsonStore(mapper));
        var saved = settings.saveRepositories(new RepositoriesInput(List.of(
            "github:Owner/Repo",
            "gitlab:Group/SubGroup/Service",
            "owner/repo"
        )));
        assertThat(saved.repositories()).containsExactly("owner/repo", "gitlab:group/subgroup/service");
        assertThat(SettingsService.allows(settings.repositories(), new Pull(Platform.GITHUB, "owner/repo", 1, "a".repeat(40)))).isTrue();
        assertThat(SettingsService.allows(settings.repositories(), new Pull(Platform.GITLAB, "group/subgroup/service", 2, "a".repeat(40)))).isTrue();
        assertThat(SettingsService.allows(settings.repositories(), new Pull(Platform.GITHUB, "group/subgroup", 2, "a".repeat(40)))).isFalse();
        assertThatThrownBy(() -> settings.saveRepositories(new RepositoriesInput(List.of("gitlab:onlyone"))))
            .isInstanceOf(AdminException.class);
    }

    @Test void gitlabSettingsEncryptAtRestFallbackToEnvAndValidateHttpsRoot() throws Exception {
        String key = Base64.getEncoder().encodeToString(new byte[32]);
        var settings = new SettingsService(dir, key, new JsonStore(mapper), "", "",
            "https://git.corp.invalid/", "glpat-env-token-9999", "env-gitlab-secret");
        assertThat(settings.gitlabUrl()).isEqualTo("https://git.corp.invalid");
        assertThat(settings.gitlabToken()).isEqualTo("glpat-env-token-9999");
        assertThat(settings.gitlabWebhookSecret()).isEqualTo("env-gitlab-secret");

        var saved = settings.saveGitlab(new GitlabInput("https://gitlab.example.invalid/", "glpat-page-token-abcd", "page-gitlab-secret-123"));
        assertThat(saved.url()).isEqualTo("https://gitlab.example.invalid");
        assertThat(saved.tokenConfigured()).isTrue();
        assertThat(saved.tokenSuffix()).isEqualTo("abcd");
        assertThat(saved.secretConfigured()).isTrue();

        String raw = Files.readString(dir.resolve("settings.json"));
        assertThat(raw).doesNotContain("glpat-page-token-abcd", "page-gitlab-secret-123");

        assertThatThrownBy(() -> settings.saveGitlab(new GitlabInput("http://insecure.invalid", "", "")))
            .isInstanceOf(AdminException.class);
        assertThatThrownBy(() -> settings.saveGitlab(new GitlabInput("https://gitlab.example.invalid/subpath", "", "")))
            .isInstanceOf(AdminException.class);
    }

    @Test void switchingInstanceRequiresNewCredentialsAndNeverChangesSettingsOnRejection() {
        var settings = new SettingsService(dir, Base64.getEncoder().encodeToString(new byte[32]), new JsonStore(mapper),
            "", "", "https://first.invalid", "fixture-first", "first-hook-secret");
        for (var input : List.of(new GitlabInput("https://second.invalid", "", ""),
                new GitlabInput("https://second.invalid", "fixture-second", ""))) {
            assertThatThrownBy(() -> settings.saveGitlab(input)).isInstanceOf(AdminException.class);
            assertThat(settings.gitlabUrl()).isEqualTo("https://first.invalid");
            assertThat(settings.gitlabToken()).isEqualTo("fixture-first");
        }
        settings.saveGitlab(new GitlabInput("https://second.invalid", "fixture-second", "second-hook-secret"));
        settings.saveGitlab(new GitlabInput("https://second.invalid", "", ""));
        assertThat(settings.gitlabToken()).isEqualTo("fixture-second");
        assertThat(settings.gitlabWebhookSecret()).isEqualTo("second-hook-secret");
    }

    @Test void webhookJobsFromTwoInstancesHaveSeparateKeysAndArchives() throws Exception {
        var policy = new Policy(new MockEnvironment().withProperty("APP_DATA_DIR", dir.toString()));
        var settings = new SettingsService(dir, Base64.getEncoder().encodeToString(new byte[32]), new JsonStore(mapper));
        var queue = mock(JobQueue.class);
        var mvc = MockMvcBuilders.standaloneSetup(new WebhookController(policy,settings,queue,mapper)).build();
        for(String host : List.of("first", "second")) {
            settings.saveGitlab(new GitlabInput("https://"+host+".invalid", "fixture-"+host, host+"-hook-secret"));
            settings.saveRepositories(new RepositoriesInput(List.of("gitlab:group/app")));
            mvc.perform(post("/webhook/gitlab").header("X-Gitlab-Token",host+"-hook-secret")
                .header("X-Gitlab-Event","Merge Request Hook").header("X-Gitlab-Event-UUID","same-event")
                .content(mrEvent("group/app","open",false,1,1,"a".repeat(40)))).andExpect(status().isAccepted());
        }
        var jobs=org.mockito.ArgumentCaptor.forClass(Pull.class);
        var deliveries=org.mockito.ArgumentCaptor.forClass(String.class);
        verify(queue,times(2)).enqueue(deliveries.capture(),jobs.capture(),eq(false),eq(false));
        var a=jobs.getAllValues().get(0);
        var b=jobs.getAllValues().get(1);
        assertThat(deliveries.getAllValues()).doesNotHaveDuplicates();
        assertThat(a.key()).isNotEqualTo(b.key());
        assertThat(Pull.fromKey(a.key(),a.head())).isEqualTo(a);
        assertThat(mapper.readValue(mapper.writeValueAsBytes(a),Pull.class)).isEqualTo(a);
        assertThat(dev.prreview.agent.ModelReview.runtimeSession(a.key()))
            .isNotEqualTo(dev.prreview.agent.ModelReview.runtimeSession(b.key()));
        var archive=new Archive(policy,mapper);
        var session=new Archive.Session(); session.head=a.head(); archive.save(a,session);
        assertThat(archive.load(b).head).isNull();
        assertThatThrownBy(()->gitlab.info(a)).hasMessageContaining("实例");
        assertThat(calls).isEmpty();
    }

    @Test void switchedOrLegacyQueuedMrIsCancelledBeforeAnyGitlabRequest() throws Exception {
        var policy=new Policy(new MockEnvironment().withProperty("APP_DATA_DIR",dir.toString()));
        var archive=new Archive(policy,mapper);
        var settings=new SettingsService(dir,Base64.getEncoder().encodeToString(new byte[32]),new JsonStore(mapper));
        var sources=mock(ReviewService.SourceFactory.class);
        var engine=mock(ReviewService.Engine.class);
        var service=new ReviewService(policy,new PlatformRouter(null,gitlab),settings,
            new NotificationService((n,s,t)->{}),archive,sources,engine);
        for(String origin:Arrays.asList("https://previous.invalid",null)){
            service.review(new Pull(Platform.GITLAB,"same/app",8,"a".repeat(40),origin),()->true);
        }
        assertThat(archive.list()).hasSize(2).allSatisfy(record->assertThat(record.status()).isEqualTo("CANCELLED"));
        assertThat(calls).isEmpty();
        verifyNoInteractions(sources,engine);
    }

    @Test void gitlabWebhookVerifiesSecretReturns503WhenUnconfiguredAndFiltersEvents() throws Exception {
        var policy = new Policy(new MockEnvironment().withProperty("APP_DATA_DIR", dir.toString()));
        var settings = new SettingsService(dir, Base64.getEncoder().encodeToString(new byte[32]), new JsonStore(mapper));
        settings.saveRepositories(new RepositoriesInput(List.of("gitlab:org/team/app")));
        var queue = mock(JobQueue.class);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new WebhookController(policy, settings, queue, mapper)).build();

        String validBody = mrEvent("org/team/app", "open", false, 10, 10, "a".repeat(40));
        mvc.perform(post("/webhook/gitlab").header("X-Gitlab-Token", "any").header("X-Gitlab-Event", "Merge Request Hook")
            .content(validBody)).andExpect(status().isServiceUnavailable())
            .andExpect(jsonPath("$.status").value("not_configured"));

        settings.saveGitlab(new GitlabInput("https://gitlab.com", "glpat-fixture-1234", "gl-secret-123456"));

        mvc.perform(post("/webhook/gitlab").header("X-Gitlab-Token", "wrong").header("X-Gitlab-Event", "Merge Request Hook")
            .content(validBody)).andExpect(status().isUnauthorized());

        mvc.perform(post("/webhook/gitlab").header("X-Gitlab-Token", "gl-secret-123456").header("X-Gitlab-Event", "Push Hook")
            .content(validBody)).andExpect(status().isOk());
        mvc.perform(post("/webhook/gitlab").header("X-Gitlab-Token", "gl-secret-123456").header("X-Gitlab-Event", "Merge Request Hook")
            .header("X-Gitlab-Event-UUID", "uuid-draft")
            .content(mrEvent("org/team/app", "open", true, 10, 10, "a".repeat(40)))).andExpect(status().isOk());
        mvc.perform(post("/webhook/gitlab").header("X-Gitlab-Token", "gl-secret-123456").header("X-Gitlab-Event", "Merge Request Hook")
            .header("X-Gitlab-Event-UUID", "uuid-fork")
            .content(mrEvent("org/team/app", "open", false, 99, 10, "a".repeat(40)))).andExpect(status().isOk());
        verifyNoInteractions(queue);

        mvc.perform(post("/webhook/gitlab").header("X-Gitlab-Token", "gl-secret-123456").header("X-Gitlab-Event", "Merge Request Hook")
            .header("X-Gitlab-Event-UUID", "uuid-1")
            .content(validBody)).andExpect(status().isAccepted());
        var expected=new Pull(Platform.GITLAB,"org/team/app",5,"a".repeat(40),"https://gitlab.com");
        String prefix="gl:"+expected.instanceId()+":";
        verify(queue).enqueue(eq(prefix+"uuid-1"),eq(expected),eq(false),eq(false));

        mvc.perform(post("/webhook/gitlab").header("X-Gitlab-Token", "gl-secret-123456").header("X-Gitlab-Event", "Merge Request Hook")
            .header("X-Gitlab-Event-UUID", "uuid-label")
            .content(mrUpdate("", "{\"labels\":{\"previous\":[],\"current\":[{\"title\":\"bug\"}]}}"))).andExpect(status().isOk());
        verify(queue, times(1)).enqueue(anyString(), any(), anyBoolean(), anyBoolean());

        mvc.perform(post("/webhook/gitlab").header("X-Gitlab-Token", "gl-secret-123456").header("X-Gitlab-Event", "Merge Request Hook")
            .header("X-Gitlab-Event-UUID", "uuid-push")
            .content(mrUpdate(",\"oldrev\":\"" + "c".repeat(40) + "\"", "{}"))).andExpect(status().isAccepted());
        verify(queue).enqueue(eq(prefix+"uuid-push"), any(), eq(false), eq(false));

        mvc.perform(post("/webhook/gitlab").header("X-Gitlab-Token", "gl-secret-123456").header("X-Gitlab-Event", "Merge Request Hook")
            .header("X-Gitlab-Event-UUID", "uuid-ready")
            .content(mrUpdate("", "{\"draft\":{\"previous\":true,\"current\":false}}"))).andExpect(status().isAccepted());
        verify(queue).enqueue(eq(prefix+"uuid-ready"), any(), eq(false), eq(false));

        mvc.perform(post("/webhook/gitlab").header("X-Gitlab-Token", "gl-secret-123456").header("X-Gitlab-Event", "Merge Request Hook")
            .header("X-Gitlab-Event-UUID", "uuid-retarget")
            .content(mrUpdate("", "{\"target_branch\":{\"previous\":\"main\",\"current\":\"develop\"}}"))).andExpect(status().isAccepted());
        verify(queue).enqueue(eq(prefix+"uuid-retarget"), any(), eq(false), eq(true));
    }

    private static String mrUpdate(String extraAttrs, String changes) {
        return "{\"object_kind\":\"merge_request\",\"project\":{\"path_with_namespace\":\"org/team/app\"}," +
            "\"object_attributes\":{\"iid\":5,\"action\":\"update\",\"state\":\"opened\",\"draft\":false" +
            ",\"source_project_id\":10,\"target_project_id\":10,\"last_commit\":{\"id\":\"" + "a".repeat(40) + "\"}" + extraAttrs + "}," +
            "\"changes\":" + changes + "}";
    }

    @Test void gitlabClientReadsDiffRefsPublishesPositionedDiscussionsAndUpdatesSummary() throws Exception {
        Pull mr = new Pull(Platform.GITLAB, "org/team/app", 5, "a".repeat(40),localOrigin());
        String root = "/api/v4/projects/org%2Fteam%2Fapp/merge_requests/5";
        String baseSha = "b".repeat(40);
        String startSha = "c".repeat(40);
        String marker = "d".repeat(64);

        step("GET", root, 200, Map.of(
            "iid", 5,
            "state", "opened",
            "draft", false,
            "title", "修复订单逻辑",
            "description", "描述",
            "source_branch", "fix/order",
            "target_branch", "main",
            "source_project_id", 10,
            "target_project_id", 10,
            "diff_refs", Map.of("base_sha", baseSha, "start_sha", startSha, "head_sha", mr.head())
        ));
        PlatformClient.Info info = gitlab.info(mr);
        assertThat(info.open()).isTrue();
        assertThat(info.base()).isEqualTo(baseSha);

        step("GET", "/api/v4/user", 200, Map.of("username", "review-bot"));
        step("GET", root + "/notes?per_page=100&page=1", 200, List.of(
            Map.of("id", 71, "author", Map.of("username", "other"), "body", "<!-- pr-review-agent:summary -->\nfake"),
            Map.of("id", 72, "author", Map.of("username", "review-bot"), "body", "<!-- pr-review-agent:summary -->\nold")
        ));
        assertThat(gitlab.comments(mr)).isEqualTo(Map.of("summary", 72L));

        step("GET", root + "/diffs?per_page=100&page=1", 200, List.of(
            Map.of(
                "old_path", "src/Order.java",
                "new_path", "src/Order.java",
                "new_file", false,
                "renamed_file", false,
                "deleted_file", false,
                "diff", "@@ -11,3 +11,4 @@\n class Order {\n+  catch (Exception e) {}\n   int id;\n   return total;\n"
            )
        ));
        step("POST", root + "/discussions", 201, Map.of(
            "id", "disc-1",
            "notes", List.of(Map.of("id", 301, "author", Map.of("username", "review-bot"), "body", "<!-- pr-review-agent:" + marker + " -->\nok"))
        ));
        long inlineId = gitlab.publishLine(mr, new LineFinding("src/Order.java", 12, "P1", "R1", "catch (Exception e) {}", "上抛异常"), marker);
        assertThat(inlineId).isEqualTo(301L);
        JsonNode pos = calls.get(calls.size() - 1).json().path("position");
        assertThat(pos.path("position_type").asText()).isEqualTo("text");
        assertThat(pos.path("base_sha").asText()).isEqualTo(baseSha);
        assertThat(pos.path("start_sha").asText()).isEqualTo(startSha);
        assertThat(pos.path("head_sha").asText()).isEqualTo(mr.head());
        assertThat(pos.path("new_path").asText()).isEqualTo("src/Order.java");
        assertThat(pos.path("new_line").asInt()).isEqualTo(12);
        assertThat(pos.has("old_line")).isFalse();

        String contextMarker = "e".repeat(64);
        step("POST", root + "/discussions", 201, Map.of(
            "id", "disc-2",
            "notes", List.of(Map.of("id", 302, "author", Map.of("username", "review-bot"), "body", "<!-- pr-review-agent:" + contextMarker + " -->\nok"))
        ));
        assertThat(gitlab.publishLine(mr, new LineFinding("src/Order.java", 14, "P2", "R4", "return total;", "复用工具方法"), contextMarker, 13))
            .isEqualTo(302L);
        JsonNode contextCall = calls.get(calls.size() - 1).json();
        assertThat(contextCall.path("body").asText()).contains("```\nreturn total;\n```");
        JsonNode contextPos = contextCall.path("position");
        assertThat(contextPos.path("new_line").asInt()).isEqualTo(14);
        assertThat(contextPos.path("old_line").asInt()).isEqualTo(13);

        step("PUT", root + "/notes/72", 200, Map.of("id", 72));
        assertThat(gitlab.summary(mr, 72L, "更新总结")).isEqualTo(72L);
        assertThat(calls).allSatisfy(c -> assertThat(c.token()).isEqualTo("glpat-fixture-token"));
    }

    @Test void renamedAndModifiedFileUsesGitLabMrDiffCoordinatesForInlineDiscussions() throws Exception {
        Pull mr = new Pull(Platform.GITLAB, "org/team/app", 9, "a".repeat(40), localOrigin());
        String root = "/api/v4/projects/org%2Fteam%2Fapp/merge_requests/9";
        String baseSha = "b".repeat(40);
        String startSha = "c".repeat(40);

        step("GET", root, 200, Map.of(
            "iid", 9,
            "state", "opened",
            "draft", false,
            "title", "重命名订单类",
            "description", "",
            "source_branch", "refactor/order",
            "target_branch", "main",
            "source_project_id", 10,
            "target_project_id", 10,
            "diff_refs", Map.of("base_sha", baseSha, "start_sha", startSha, "head_sha", mr.head())
        ));
        gitlab.info(mr);

        step("GET", root + "/diffs?per_page=100&page=1", 200, List.of(
            Map.of(
                "old_path", "src/OldOrder.java",
                "new_path", "src/NewOrder.java",
                "new_file", false,
                "renamed_file", true,
                "deleted_file", false,
                "diff", "@@ -10,3 +10,4 @@\n class Order {\n+  void broken() {}\n   int id;\n }\n"
            )
        ));
        String addedKey = "1".repeat(64);
        step("POST", root + "/discussions", 201, Map.of(
            "id", "disc-added",
            "notes", List.of(Map.of("id", 401, "author", Map.of("username", "review-bot"), "body", "ok"))
        ));
        assertThat(gitlab.publishLine(mr, new LineFinding("src/NewOrder.java", 11, "P1", "R1", "void broken() {}", "修复空实现"), addedKey, null))
            .isEqualTo(401L);
        JsonNode addedPos = calls.get(calls.size() - 1).json().path("position");
        assertThat(addedPos.path("old_path").asText()).isEqualTo("src/OldOrder.java");
        assertThat(addedPos.path("new_path").asText()).isEqualTo("src/NewOrder.java");
        assertThat(addedPos.path("new_line").asInt()).isEqualTo(11);
        assertThat(addedPos.has("old_line")).isFalse();

        String contextKey = "2".repeat(64);
        step("POST", root + "/discussions", 201, Map.of(
            "id", "disc-ctx",
            "notes", List.of(Map.of("id", 402, "author", Map.of("username", "review-bot"), "body", "ok"))
        ));
        assertThat(gitlab.publishLine(mr, new LineFinding("src/NewOrder.java", 12, "P2", "R4", "int id;", "命名规范"), contextKey, null))
            .isEqualTo(402L);
        JsonNode ctxPos = calls.get(calls.size() - 1).json().path("position");
        assertThat(ctxPos.path("old_path").asText()).isEqualTo("src/OldOrder.java");
        assertThat(ctxPos.path("new_path").asText()).isEqualTo("src/NewOrder.java");
        assertThat(ctxPos.path("new_line").asInt()).isEqualTo(12);
        assertThat(ctxPos.path("old_line").asInt()).isEqualTo(11);

        String unchangedKey = "3".repeat(64);
        step("POST", root + "/discussions", 201, Map.of(
            "id", "disc-unchanged",
            "notes", List.of(Map.of("id", 403, "author", Map.of("username", "review-bot"), "body", "ok"))
        ));
        assertThat(gitlab.publishLine(mr, new LineFinding("src/NewOrder.java", 20, "P2", "R4", "void tail() {}", "清理尾行"), unchangedKey, null))
            .isEqualTo(403L);
        JsonNode unchangedPos = calls.get(calls.size() - 1).json().path("position");
        assertThat(unchangedPos.path("old_path").asText()).isEqualTo("src/OldOrder.java");
        assertThat(unchangedPos.path("new_path").asText()).isEqualTo("src/NewOrder.java");
        assertThat(unchangedPos.path("new_line").asInt()).isEqualTo(20);
        assertThat(unchangedPos.path("old_line").asInt()).isEqualTo(19);

        long diffFetchCount = calls.stream().filter(c -> c.path().startsWith(root + "/diffs")).count();
        assertThat(diffFetchCount).isEqualTo(1L);
        assertThat(script).isEmpty();
    }

    @Test void gitlabMrAndGithubPrProduceConsistentReviewResultsOnSameDiff() throws Exception {
        var policy = new Policy(new MockEnvironment().withProperty("APP_DATA_DIR", dir.toString()));
        var settings = new SettingsService(dir, Base64.getEncoder().encodeToString(new byte[32]), new JsonStore(mapper));
        settings.saveRepositories(new RepositoriesInput(List.of("owner/repo", "gitlab:org/repo")));
        settings.saveModel(new ModelInput("https://fixture.invalid/v1", "m1", "fixture-key"));

        var changed = List.of(new ChangedFile("src/Service.java", "modified",
            "@@ -1,2 +1,3 @@\n class Service {\n+  try { run(); } catch (Exception ignored) {}\n }\n", 1, 0));
        var fixedFindings = new Findings(
            List.of(new LineFinding("src/Service.java", 2, "P1", "R1", "try { run(); } catch (Exception ignored) {}", "禁止空 catch 吞异常")),
            List.of(new PrFinding("P1", "R5", List.of("src/Service.java"), "缺少异常分支测试", "补充失败用例"))
        );

        var archive = new Archive(policy, mapper);
        var memPlatform = new DualMemoryPlatform();
        var service = new FixtureReviewService(policy, memPlatform, settings, new NotificationService((n, s, t) -> {}),
            archive,
            (pull, base) -> new ReviewSource() {
                public Path root() { return dir; }
                public String mergeBase(String b, String h) { return b; }
                public boolean ancestor(String older, String h) { return false; }
                public List<ChangedFile> diff(String b, String h, int max) { return changed; }
                public void export(String h) {}
                public Map<String, String> skipped() { return Map.of(); }
                public void close() {}
            },
            (model, tools, session, previous, timeout, calls) -> { calls.incrementAndGet(); return fixedFindings; });

        Pull ghPr = new Pull(Platform.GITHUB, "owner/repo", 1, "a".repeat(40));
        Pull glMr = new Pull(Platform.GITLAB, "org/repo", 1, "a".repeat(40),"https://gitlab.com");
        service.review(ghPr, () -> true);
        service.review(glMr, () -> true);

        assertThat(memPlatform.linesByKey.get(ghPr.key())).isEqualTo(memPlatform.linesByKey.get(glMr.key()));
        assertThat(memPlatform.summaryByKey.get(ghPr.key())).isEqualTo(memPlatform.summaryByKey.get(glMr.key()));
        assertThat(archive.list()).extracting(Archive.Record::platform).containsExactlyInAnyOrder("GITHUB", "GITLAB");
    }

    @Test void permanentGitLabErrorsAreNotTreatedAsPendingDiffs() {
        var mr = new Pull(Platform.GITLAB, "org/app", 3, "a".repeat(40),localOrigin());
        String path = "/api/v4/projects/org%2Fapp/merge_requests/3";
        step("GET", path, 403, Map.of());
        assertThatThrownBy(() -> gitlab.info(mr)).isInstanceOf(GitLabClient.GitLabException.class)
            .hasMessageContaining("403");
        step("GET", path, 200, Map.of("state", "opened", "diff_refs", Map.of("base_sha", "invalid")));
        assertThatThrownBy(() -> gitlab.info(mr)).isInstanceOf(GitLabClient.GitLabException.class)
            .hasMessageContaining("502");
        assertThat(calls).hasSize(2);
    }

    @Test @Timeout(10) void waitingForGitLabDiffUsesBoundedDeadline() throws Exception {
        var mr = new Pull(Platform.GITLAB, "org/app", 3, "a".repeat(40),localOrigin());
        var pending = new PlatformClient.Info(mr, null, "title", "", "feature", "main", true, false, false);
        var platform = mock(PlatformClient.class);
        when(platform.info(mr)).thenReturn(pending);
        var policy = new Policy(new MockEnvironment().withProperty("APP_DATA_DIR", dir.toString())
            .withProperty("REVIEW_TIMEOUT_SECONDS", "1"));
        var archive = new Archive(policy, mapper);
        var settings = mock(SettingsService.class);
        when(settings.repositories()).thenReturn(Set.of("gitlab:org/app"));
        when(settings.gitlabUrl()).thenReturn("https://gitlab.com");
        when(settings.notificationSnapshot()).thenReturn(new NotificationSettings(NotificationSettings.Method.NONE, "", null));
        var sources = mock(ReviewService.SourceFactory.class);
        var engine = mock(ReviewService.Engine.class);
        var service = new ReviewService(policy, platform, settings, new NotificationService((n, s, t) -> {}),
            archive, sources, engine);
        service.review(mr, () -> true);
        verifyNoInteractions(sources, engine);
        assertThat(archive.list()).singleElement().satisfies(r -> {
            assertThat(r.status()).isEqualTo("FAILED");
            assertThat(r.failure()).contains("超时");
        });
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void reviewsFirstEventUsingCurrentTargetRulesAndMrVersionDiff(boolean initiallyPending) throws Exception {
        var mr = new Pull(Platform.GITLAB, "org/app", 3, "a".repeat(40),localOrigin());
        String project = "/api/v4/projects/org%2Fapp";
        String path = project + "/merge_requests/3";
        String mergeBase = "b".repeat(40), versionStart = "c".repeat(40), targetHead = "d".repeat(40);
        var response = new HashMap<String, Object>();
        response.put("state", "opened");
        response.put("target_branch", "release/v2");
        response.put("sha", mr.head());
        if (initiallyPending) step("GET", path, 200, Map.copyOf(response));
        response.put("diff_refs", Map.of("head_sha", mr.head(), "base_sha", mergeBase, "start_sha", versionStart));
        step("GET", path, 200, response);
        step("GET", project + "/repository/branches/release%2Fv2", 200, Map.of("commit", Map.of("id", targetHead)));
        step("GET", "/api/v4/user", 200, Map.of("username", "bot"));
        step("GET", path + "/notes?per_page=100&page=1", 200, List.of());
        step("GET", path, 200, response);
        step("POST", path + "/notes", 201, Map.of("id", 7));

        var policy = new Policy(new MockEnvironment().withProperty("APP_DATA_DIR", dir.toString()));
        var archive = new Archive(policy, mapper);
        var settings = mock(SettingsService.class);
        when(settings.repositories()).thenReturn(Set.of("gitlab:org/app"));
        when(settings.gitlabUrl()).thenReturn("https://gitlab.com");
        when(settings.modelSnapshot()).thenReturn(new ModelSettings("https://example.invalid", "fixture", "fixture"));
        when(settings.notificationSnapshot()).thenReturn(new NotificationSettings(NotificationSettings.Method.NONE, "", null));
        var source = mock(ReviewSource.class);
        when(source.root()).thenReturn(dir);
        var service = new ReviewService(policy, new PlatformRouter(null, gitlab), settings,
            new NotificationService((n, s, t) -> {}), archive,
            (pull, base) -> source, (model, tools, session, previous, timeout, calls) -> new Findings(List.of(), List.of()));
        service.review(mr, () -> true);
        verify(source).targetRules(targetHead);
        verify(source).diff(mergeBase, mr.head(), policy.chars);
        assertThat(archive.list()).singleElement().satisfies(r -> {
            assertThat(r.status()).isEqualTo("SUCCESS");
            assertThat(r.platform()).isEqualTo("GITLAB");
        });
        assertThat(script).isEmpty();
    }

    private static String mrEvent(String repo, String action, boolean draft, int srcProj, int tgtProj, String sha) {
        return "{\"object_kind\":\"merge_request\",\"project\":{\"path_with_namespace\":\"" + repo + "\"}," +
            "\"object_attributes\":{\"iid\":5,\"action\":\"" + action + "\",\"state\":\"opened\",\"draft\":" + draft +
            ",\"source_project_id\":" + srcProj + ",\"target_project_id\":" + tgtProj +
            ",\"last_commit\":{\"id\":\"" + sha + "\"}}}";
    }

    static class DualMemoryPlatform implements PlatformClient {
        final Map<String, List<LineFinding>> linesByKey = new HashMap<>();
        final Map<String, String> summaryByKey = new HashMap<>();
        public Info info(Pull p) {
            return new Info(p, "0".repeat(40), "title", "desc", "feat", "main", true, false, false);
        }
        public Map<String, Long> comments(Pull p) { return Map.of(); }
        public long publishLine(Pull p, LineFinding f, String marker) {
            linesByKey.computeIfAbsent(p.key(), k -> new ArrayList<>()).add(f);
            return 1L;
        }
        public long summary(Pull p, Long id, String text) {
            summaryByKey.put(p.key(), text);
            return 2L;
        }
    }
}
