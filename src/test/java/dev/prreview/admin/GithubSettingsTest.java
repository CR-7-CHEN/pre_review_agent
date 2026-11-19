package dev.prreview.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.notify.NotificationService;
import dev.prreview.storage.JsonStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class GithubSettingsTest {
    @TempDir Path dir;
    final ObjectMapper mapper = new ObjectMapper();
    final String master = Base64.getEncoder().encodeToString(new byte[32]);
    SettingsService open() { return new SettingsService(dir, master, new JsonStore(mapper)); }
    SettingsService open(String envToken, String envSecret) { return new SettingsService(dir, master, new JsonStore(mapper), envToken, envSecret); }

    @Test void emptyByDefault() {
        var s = open();
        assertEquals("", s.githubToken());
        assertEquals("", s.webhookSecret());
        var view = s.githubView();
        assertFalse(view.tokenConfigured());
        assertFalse(view.secretConfigured());
        assertEquals("", view.tokenSuffix());
    }

    @Test void savesEncryptedKeepsBlankEditsAndOnlyShowsTheTokenSuffix() throws Exception {
        var s = open();
        String token = "github_pat_" + UUID.randomUUID().toString().replace("-", "");
        String secret = "whsec-" + UUID.randomUUID();
        var view = s.saveGithub(new GithubInput(" " + token + " ", secret));
        assertEquals(token, s.githubToken());
        assertEquals(secret, s.webhookSecret());
        assertTrue(view.tokenConfigured() && view.secretConfigured());
        assertEquals(token.substring(token.length() - 4), view.tokenSuffix());
        assertFalse(mapper.writeValueAsString(view).contains(token));
        assertFalse(mapper.writeValueAsString(view).contains(secret));

        var restarted = open();
        assertEquals(token, restarted.githubToken());
        assertEquals(secret, restarted.webhookSecret());
        for (Path path : Files.walk(dir).filter(Files::isRegularFile).toList()) {
            String text = Files.readString(path);
            assertFalse(text.contains(token) || text.contains(secret), path.toString());
        }

        restarted.saveGithub(new GithubInput("", ""));
        assertEquals(token, restarted.githubToken());
        assertEquals(secret, restarted.webhookSecret());
        restarted.saveGithub(new GithubInput("", "another-secret-value"));
        assertEquals(token, restarted.githubToken());
        assertEquals("another-secret-value", restarted.webhookSecret());
    }

    @Test void invalidInputIsRejectedWithoutChangingWhatIsSaved() {
        var s = open();
        s.saveGithub(new GithubInput("tok-valid-value-1", "secret-valid-1"));
        for (var bad : List.of(
                new GithubInput("has space", ""), new GithubInput("line\nbreak", ""), new GithubInput("x".repeat(4097), ""),
                new GithubInput("", "short"), new GithubInput("", "has space secret"), new GithubInput("", "x".repeat(257)))) {
            assertThrows(AdminException.class, () -> s.saveGithub(bad));
        }
        assertThrows(AdminException.class, () -> s.saveGithub(null));
        assertEquals("tok-valid-value-1", s.githubToken());
        assertEquals("secret-valid-1", s.webhookSecret());
    }

    @Test void otherSettingsSavesKeepTheGithubValues() {
        var s = open();
        s.saveGithub(new GithubInput("tok-valid-value-2", "secret-valid-2"));
        s.saveModel(new ModelInput("https://model.example/v1", "m1", "fixture-key"));
        s.saveRepositories(new RepositoriesInput(List.of("owner/repo")));
        var restarted = open();
        assertEquals("tok-valid-value-2", restarted.githubToken());
        assertEquals("secret-valid-2", restarted.webhookSecret());
        assertEquals("fixture-key", restarted.modelSnapshot().apiKey());
    }

    @Test void legacySettingsFileWithoutGithubFieldsStillLoads() throws Exception {
        Files.writeString(dir.resolve("settings.json"),
            "{\"baseUrl\":\"\",\"modelId\":\"\",\"apiKey\":\"\",\"method\":\"NONE\",\"recipient\":\"\",\"smtp\":null,\"repositories\":[\"owner/repo\"]}");
        var s = open();
        assertEquals("", s.githubToken());
        assertEquals(Set.of("owner/repo"), s.repositories());
        s.saveGithub(new GithubInput("tok-valid-value-3", ""));
        assertEquals("tok-valid-value-3", open().githubToken());
        assertEquals(Set.of("owner/repo"), open().repositories());
    }

    @Test void environmentValuesAreOnlyAFallbackForExistingDeployments() {
        var s = open("env-token-value", "env-secret-value");
        assertEquals("env-token-value", s.githubToken());
        assertEquals("env-secret-value", s.webhookSecret());
        assertTrue(s.githubView().tokenConfigured() && s.githubView().secretConfigured());
        s.saveGithub(new GithubInput("page-token-value", "page-secret-value"));
        assertEquals("page-token-value", s.githubToken());
        assertEquals("page-secret-value", s.webhookSecret());
        assertEquals("page-token-value", open("env-token-value", "env-secret-value").githubToken());
    }

    @Test void legacyWebhookSecretKeepsItsOriginalSigningBytes() {
        String oldSecret="  legacy-secret-value  ";
        assertEquals(oldSecret,open("env-token-value",oldSecret).webhookSecret());
        assertFalse(open("env-token-value","   ").githubView().secretConfigured());
    }
    @Test void apiNeverReturnsTheValues() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new SettingsController(open(), mock(ModelProbe.class), mock(NotificationService.class))).build();
        mvc.perform(get("/api/admin/github")).andExpect(status().isOk()).andExpect(jsonPath("$.tokenConfigured").value(false));
        var saved = mvc.perform(put("/api/admin/github").contentType("application/json")
                .content("{\"token\":\"api-token-value-9\",\"webhookSecret\":\"api-secret-value-9\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.tokenConfigured").value(true))
            .andExpect(jsonPath("$.secretConfigured").value(true)).andExpect(jsonPath("$.tokenSuffix").value("ue-9")).andReturn();
        String body = saved.getResponse().getContentAsString();
        assertFalse(body.contains("api-token-value-9") || body.contains("api-secret-value-9"));
        mvc.perform(put("/api/admin/github").contentType("application/json").content("{\"token\":\"bad token\"}"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CONFIGURATION"));
    }
}
