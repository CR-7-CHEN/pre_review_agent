package dev.prreview.space;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.admin.*;
import dev.prreview.agent.Verification;
import dev.prreview.finding.FindingFilter;
import dev.prreview.outbound.OutboundGuard;
import dev.prreview.platform.Platform;
import dev.prreview.review.*;
import dev.prreview.storage.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.*;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 两个空间互相读不到、改不了对方的数据；首个空间保持原有行为。 */
@SpringBootTest
@AutoConfigureMockMvc
class SpaceIsolationTest {
    static Path data;
    static TestDatabase database;
    @AfterAll static void dropDatabase() throws Exception { database.close(); }
    @DynamicPropertySource static void properties(DynamicPropertyRegistry props) throws Exception {
        data = Files.createTempDirectory("review-space-test-");
        database = new TestDatabase();
        props.add("APP_DATA_DIR", () -> data.toString());
        props.add("APP_MASTER_KEY", () -> Base64.getEncoder().encodeToString(new byte[32]));
        props.add("APP_ADMIN_USERNAME", () -> "fixture-admin");
        props.add("APP_ADMIN_PASSWORD", () -> "fixture-password");
        props.add("GITHUB_TOKEN", () -> "deployer-token");
        props.add("GITHUB_WEBHOOK_SECRET", () -> "deployer-secret");
        props.add("GITLAB_TOKEN", () -> "deployer-gitlab");
        props.add("GITLAB_WEBHOOK_SECRET", () -> "deployer-gitlab-secret");
        props.add("DB_URL", database::url);
        props.add("DB_USERNAME", database::username);
        props.add("DB_PASSWORD", database::password);
    }

    @Autowired MockMvc mvc;
    @Autowired SpaceRegistry spaces;
    @Autowired JobQueue queue;
    @Autowired DatabaseStore db;
    final ObjectMapper mapper = new ObjectMapper();
    Space a, b;

    @BeforeEach void twoSpaces() {
        a = spaces.create("甲", SpaceStore.Type.TEAM);
        b = spaces.create("乙", SpaceStore.Type.PERSONAL);
    }

    private static SpacePrincipal member(int space) {
        return new SpacePrincipal("user-" + space, "", List.of(new SimpleGrantedAuthority("ROLE_ADMIN")), space);
    }
    private MockHttpServletRequestBuilder as(int space, MockHttpServletRequestBuilder request) {
        return request.secure(true).with(user(member(space))).with(csrf()).contentType(MediaType.APPLICATION_JSON);
    }
    private static Archive.Record record(String id) {
        var verification = new Verification(
            new Verification.Candidate("security", "R1", "P1", "src/A.java", 1, List.of(), "问题", "code"),
            List.of(), Verification.Status.CONFIRMED, 1L, true);
        return new Archive.Record(id, "owner/secret-repo", 3, "a".repeat(40), "SUCCESS", "2026-12-20T00:00:00Z", 1, 1, 0, "",
            List.of(), List.of(), Map.of("R1", new FindingFilter.RuleStat(4, 2)), List.of(), "GITHUB", null, "f", "main", List.of(verification));
    }

    @Test void aNewSpaceStartsEmptyEvenWhenTheServerHasDeployerCredentials() throws Exception {
        mvc.perform(as(1, get("/api/admin/github"))).andExpect(jsonPath("$.tokenConfigured").value(true));
        mvc.perform(as(a.id(), get("/api/admin/github"))).andExpect(status().isOk())
            .andExpect(jsonPath("$.tokenConfigured").value(false)).andExpect(jsonPath("$.secretConfigured").value(false));
        mvc.perform(as(a.id(), get("/api/admin/gitlab"))).andExpect(jsonPath("$.tokenConfigured").value(false))
            .andExpect(jsonPath("$.secretConfigured").value(false));
        mvc.perform(as(a.id(), get("/api/admin/model"))).andExpect(jsonPath("$.configured").value(false));
        mvc.perform(as(a.id(), get("/api/admin/notification"))).andExpect(jsonPath("$.method").value("NONE"));
        mvc.perform(as(a.id(), get("/api/admin/notification/webhook"))).andExpect(jsonPath("$.configured").value(false));
        mvc.perform(as(a.id(), get("/api/admin/repositories"))).andExpect(jsonPath("$.repositories").isEmpty());
        mvc.perform(as(a.id(), get("/api/admin/github/repositories"))).andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.message").value("请先填写 GitHub 令牌"));
        mvc.perform(as(a.id(), get("/api/admin/rules"))).andExpect(jsonPath("$.length()").value(10));
    }

    @Test void settingsAndRulesChangedInOneSpaceStayThere() throws Exception {
        int firstRules = spaces.first().rules().list().size();
        mvc.perform(as(a.id(), put("/api/admin/model")).content("{\"baseUrl\":\"https://a.example/v1\",\"modelId\":\"m\",\"apiKey\":\"key-of-a-1234\"}")).andExpect(status().isOk());
        mvc.perform(as(a.id(), put("/api/admin/github")).content("{\"token\":\"token-of-a-1234\",\"webhookSecret\":\"secret-of-a\"}")).andExpect(status().isOk());
        mvc.perform(as(a.id(), put("/api/admin/repositories")).content("{\"repositories\":[\"team/a\"]}")).andExpect(status().isOk());
        mvc.perform(as(a.id(), post("/api/admin/rules")).content("{\"content\":\"甲的规则\"}")).andExpect(status().isCreated())
            .andExpect(jsonPath("$.id").value("R11"));

        mvc.perform(as(b.id(), get("/api/admin/model"))).andExpect(jsonPath("$.configured").value(false));
        mvc.perform(as(b.id(), get("/api/admin/github"))).andExpect(jsonPath("$.tokenConfigured").value(false));
        mvc.perform(as(b.id(), get("/api/admin/repositories"))).andExpect(jsonPath("$.repositories").isEmpty());
        mvc.perform(as(b.id(), get("/api/admin/rules"))).andExpect(jsonPath("$.length()").value(10));
        mvc.perform(as(b.id(), delete("/api/admin/rules/R11")).content("{\"previousContent\":\"甲的规则\"}")).andExpect(status().isNotFound());
        assertThat(a.rules().list()).extracting(r -> r.id()).contains("R11");
        assertThat(spaces.first().settings().repositories()).doesNotContain("team/a");
        assertThat(spaces.first().rules().list()).hasSize(firstRules);
        assertThat(spaces.first().settings().githubToken()).isEqualTo("deployer-token");
    }

    @Test void recordsOfAnotherSpaceLookNonexistent() throws Exception {
        String id = UUID.randomUUID().toString();
        a.archive().record(record(id));
        mvc.perform(as(a.id(), get("/api/admin/reviews"))).andExpect(jsonPath("$.total").value(1));
        mvc.perform(as(a.id(), get("/api/admin/reviews/" + id))).andExpect(status().isOk());
        mvc.perform(as(a.id(), get("/api/admin/reviews/" + id + "/verifications/0"))).andExpect(status().isOk());
        mvc.perform(as(a.id(), get("/api/admin/rules/stats"))).andExpect(jsonPath("$.R1.triggered").value(4));
        for (int other : new int[] {1, b.id()}) {
            mvc.perform(as(other, get("/api/admin/reviews"))).andExpect(jsonPath("$.total").value(0));
            mvc.perform(as(other, get("/api/admin/reviews").param("keyword", "secret-repo"))).andExpect(jsonPath("$.total").value(0));
            mvc.perform(as(other, get("/api/admin/reviews/" + id))).andExpect(status().isNotFound());
            mvc.perform(as(other, get("/api/admin/reviews/" + id + "/verifications/0"))).andExpect(status().isNotFound());
            mvc.perform(as(other, get("/api/admin/verifications"))).andExpect(jsonPath("$.total").value(0)).andExpect(jsonPath("$.counts").isEmpty());
            mvc.perform(as(other, get("/api/admin/verifications").param("reviewId", id))).andExpect(jsonPath("$.total").value(0));
            mvc.perform(as(other, get("/api/admin/rules/stats"))).andExpect(content().json("{}", true));
        }
    }

    private MockHttpServletRequestBuilder delivery(String path, String secret, String repository, String id) throws Exception {
        // closed 事件只改状态、不启动评审，测试不会访问外网
        byte[] body = mapper.writeValueAsBytes(Map.of("action", "closed", "number", 9, "repository", Map.of("full_name", repository),
            "pull_request", Map.of("head", Map.of("sha", "c".repeat(40)))));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return post(path).content(body).header("X-GitHub-Event", "pull_request").header("X-GitHub-Delivery", id)
            .header("X-Hub-Signature-256", "sha256=" + HexFormat.of().formatHex(mac.doFinal(body)));
    }

    @Test void eachSpaceOnlyAcceptsItsOwnWebhookAddressSecretAndRepositories() throws Exception {
        a.settings().saveGithub(new GithubInput("token-of-a-1234", "secret-of-a"));
        b.settings().saveGithub(new GithubInput("token-of-b-1234", "secret-of-b"));
        a.settings().addRepository(Platform.GITHUB, "team/shared");
        b.settings().addRepository(Platform.GITHUB, "team/only-b");
        spaces.first().settings().addRepository(Platform.GITHUB, "team/first");
        String address = "/webhook/github/" + spaces.webhookKey(a);

        mvc.perform(delivery(address, "secret-of-b", "team/shared", "d1")).andExpect(status().isUnauthorized());
        mvc.perform(delivery(address, "deployer-secret", "team/shared", "d1")).andExpect(status().isUnauthorized());
        mvc.perform(delivery("/webhook/github", "secret-of-a", "team/shared", "d1")).andExpect(status().isUnauthorized());
        mvc.perform(delivery(address, "secret-of-a", "team/only-b", "d1")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ignored"));
        mvc.perform(delivery("/webhook/github/" + "0".repeat(32), "secret-of-a", "team/shared", "d1")).andExpect(status().isNotFound());
        mvc.perform(delivery(address, "secret-of-a", "team/shared", "d1")).andExpect(status().isAccepted());
        mvc.perform(delivery("/webhook/github", "deployer-secret", "team/first", "d1")).andExpect(status().isAccepted());
        assertThat(a.archive().prStates()).containsOnlyKeys("team/shared#9");
        assertThat(b.archive().prStates()).isEmpty();
        assertThat(spaces.first().archive().prStates()).containsKey("team/first#9").doesNotContainKey("team/shared#9");

        mvc.perform(post("/webhook/gitlab/" + spaces.webhookKey(b)).content("{}").header("X-Gitlab-Token", "deployer-gitlab-secret"))
            .andExpect(status().isServiceUnavailable());
    }

    @Test void webhookAddressShownInTheConsoleBelongsToTheSpace() throws Exception {
        a.settings().saveGithub(new GithubInput("token-of-a-1234", ""));
        mvc.perform(as(a.id(), get("https://review.example:443/api/admin/github/repositories")).param("local", "true"))
            .andExpect(jsonPath("$.webhookUrl").value("https://review.example/webhook/github/" + spaces.webhookKey(a)));
        mvc.perform(as(1, get("https://review.example:443/api/admin/github/repositories")).param("local", "true"))
            .andExpect(jsonPath("$.webhookUrl").value("https://review.example/webhook/github"));
    }

    @Test void identitiesWithoutAnActiveSpaceAreRejected() throws Exception {
        mvc.perform(get("/api/admin/model").secure(true).with(user("someone").roles("ADMIN"))).andExpect(status().isForbidden());
        a.settings().saveGithub(new GithubInput("token-of-a-1234", "secret-of-a"));
        a.settings().addRepository(Platform.GITHUB, "team/shared");
        String address = "/webhook/github/" + spaces.webhookKey(a);
        queue.stopSpace(a.id());
        mvc.perform(as(a.id(), get("/api/admin/model"))).andExpect(status().isForbidden());
        mvc.perform(delivery(address, "secret-of-a", "team/shared", "d2")).andExpect(status().isNotFound());
        queue.resumeSpace(a.id());
        mvc.perform(as(a.id(), get("/api/admin/model"))).andExpect(status().isOk());
        assertThatThrownBy(() -> queue.stopSpace(1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void ciphertextCopiedToAnotherSpaceCannotBeRead() {
        a.settings().saveGithub(new GithubInput("token-of-a-1234", "secret-of-a"));
        String copied = a.db().loadSettings().orElseThrow();
        assertThat(copied).doesNotContain("token-of-a-1234");
        b.db().saveSettings(copied);
        var cipher = new SecretCipher(Base64.getEncoder().encodeToString(new byte[32]));
        assertThatThrownBy(() -> SettingsService.forSpace(data, cipher.forSpace(b.id()), mapper, b.db(), OutboundGuard.UNRESTRICTED)).hasMessageContaining("解密失败");
        assertThat(SettingsService.forSpace(data, cipher.forSpace(a.id()), mapper, a.db(), OutboundGuard.UNRESTRICTED).githubToken()).isEqualTo("token-of-a-1234");
    }

    @Test void workingFilesOfEachSpaceStayInItsOwnDirectory() {
        assertThat(a.policy().data).isEqualTo(data.toAbsolutePath().normalize().resolve("spaces").resolve(Integer.toString(a.id())));
        assertThat(a.rules().subagentsDirectory()).startsWith(a.policy().data);
        assertThat(spaces.first().policy().data).isEqualTo(data.toAbsolutePath().normalize());
    }
}
