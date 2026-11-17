package dev.prreview.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.notify.NotificationService;
import dev.prreview.storage.JsonStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.file.*;
import java.util.*;
import java.util.stream.IntStream;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class RepositoriesTest {
    @TempDir Path dir;
    final ObjectMapper mapper = new ObjectMapper();
    final String master = Base64.getEncoder().encodeToString(new byte[32]);
    SettingsService open() { return new SettingsService(dir, master, new JsonStore(mapper)); }
    RepositoriesInput input(String... names) { return new RepositoriesInput(Arrays.asList(names)); }

    @Test void emptyByDefaultAndNormalizedSavePersistsAcrossRestart() {
        var s = open();
        assertEquals(Set.of(), s.repositories());
        assertEquals(List.of(), s.repositoriesView().repositories());
        var view = s.saveRepositories(input(" Owner/Repo ", "owner/repo", "", "another-org/svc.api_v2"));
        assertEquals(List.of("owner/repo", "another-org/svc.api_v2"), view.repositories());
        assertEquals(Set.of("owner/repo", "another-org/svc.api_v2"), open().repositories());
        assertEquals(List.of(), s.saveRepositories(input()).repositories());
        assertEquals(Set.of(), open().repositories());
    }

    @Test void invalidNamesAndTooManyAreRejectedWithoutChangingSaved() {
        var s = open();
        s.saveRepositories(input("owner/repo"));
        for (String bad : List.of("owner", "a/b/c", "../x", "a/..", "a/.", "https://github.com/a/b", "own er/repo", "-bad/repo", "owner/re po"))
            assertThrows(AdminException.class, () -> s.saveRepositories(input(bad)), bad);
        var many = IntStream.range(0, 101).mapToObj(i -> "owner/repo" + i).toArray(String[]::new);
        assertThrows(AdminException.class, () -> s.saveRepositories(input(many)));
        assertThrows(AdminException.class, () -> s.saveRepositories(null));
        assertThrows(AdminException.class, () -> s.saveRepositories(new RepositoriesInput(null)));
        assertEquals(Set.of("owner/repo"), s.repositories());
        assertEquals(Set.of("owner/repo"), open().repositories());
    }

    @Test void legacySettingsWithoutWhitelistLoadAndOtherSavesKeepIt() throws Exception {
        Files.writeString(dir.resolve("settings.json"),
            "{\"baseUrl\":\"\",\"modelId\":\"\",\"apiKey\":\"\",\"method\":\"NONE\",\"webhookUrl\":\"\",\"signingSecret\":\"\",\"recipient\":\"\",\"smtp\":null}");
        var legacy = open();
        assertEquals(Set.of(), legacy.repositories());
        legacy.saveRepositories(input("owner/repo"));
        legacy.saveModel(new ModelInput("https://model.example/v1", "m1", "fixture-key"));
        legacy.saveNotification(new NotificationInput("FEISHU", "https://open.feishu.cn/open-apis/bot/v2/hook/abc", "", null, false));
        var restarted = open();
        assertEquals(Set.of("owner/repo"), restarted.repositories());
        assertEquals("fixture-key", restarted.modelSnapshot().apiKey());
    }

    @Test void apiReadsAndWritesWhitelist() throws Exception {
        var settings = open();
        var mvc = MockMvcBuilders.standaloneSetup(new SettingsController(settings, mock(ModelProbe.class), mock(NotificationService.class))).build();
        mvc.perform(get("/api/admin/repositories")).andExpect(status().isOk()).andExpect(jsonPath("$.repositories").isEmpty());
        mvc.perform(put("/api/admin/repositories").contentType("application/json").content("{\"repositories\":[\"Owner/Repo\"]}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.repositories[0]").value("owner/repo"));
        mvc.perform(put("/api/admin/repositories").contentType("application/json").content("{\"repositories\":[\"not a repo\"]}"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CONFIGURATION"));
        assertEquals(Set.of("owner/repo"), settings.repositories());
    }
}
