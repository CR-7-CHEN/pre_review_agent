package dev.prreview.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.notify.*;
import dev.prreview.storage.JsonStore;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.file.*;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SmtpApiTest {
    @TempDir Path dir;
    ObjectMapper mapper=new ObjectMapper();
    NotificationService notifications=mock(NotificationService.class);
    SettingsService settings;
    MockMvc mvc;
    @BeforeEach void setup(){
        settings=new SettingsService(dir,Base64.getEncoder().encodeToString(new byte[32]),new JsonStore(mapper));
        mvc=MockMvcBuilders.standaloneSetup(new SettingsController(settings,mock(ModelProbe.class),notifications)).build();
    }
    String input(String host,String password)throws Exception{
        return mapper.writeValueAsString(Map.of("method","EMAIL","recipient","recipient@example.invalid","smtp",Map.of(
            "host",host,"port",465,"from","sender@example.invalid","username","sender","password",password,"security","TLS")));
    }
    @Test void responseNeverReturnsPasswordAndTestUsesUnsavedDraftWithoutChangingStoredSettings()throws Exception{
        String password=UUID.randomUUID().toString(),draftPassword=UUID.randomUUID().toString();
        mvc.perform(get("/api/admin/notification")).andExpect(status().isOk()).andExpect(jsonPath("$.smtp.configured").value(false));
        var saved=mvc.perform(put("/api/admin/notification").contentType("application/json").content(input("smtp.saved.invalid",password)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.smtp.host").value("smtp.saved.invalid"))
            .andExpect(jsonPath("$.smtp.passwordConfigured").value(true)).andExpect(jsonPath("$.smtp.password").doesNotExist()).andReturn();
        assertThat(saved.getResponse().getContentAsString()).doesNotContain(password);
        mvc.perform(post("/api/admin/notification/test").contentType("application/json").content(input("smtp.draft.invalid",draftPassword)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(true));
        var snapshot=ArgumentCaptor.forClass(NotificationSettings.class);
        verify(notifications).send(snapshot.capture(),anyString(),anyString());
        assertThat(snapshot.getValue().smtp().host()).isEqualTo("smtp.draft.invalid");
        assertThat(snapshot.getValue().smtp().password()).isEqualTo(draftPassword);
        assertThat(settings.smtpSnapshot().host()).isEqualTo("smtp.saved.invalid");
        mvc.perform(put("/api/admin/notification").contentType("application/json").content(input("smtp.saved.invalid","")))
            .andExpect(status().isOk()).andExpect(jsonPath("$.smtp.passwordConfigured").value(true));
        assertThat(settings.smtpSnapshot().password()).isEqualTo(password);
        assertThat(Files.readString(dir.resolve("settings.json"))).doesNotContain(password,draftPassword);
    }
    @Test void failedTestIsShownSafelyAndStillAllowsSavingAndInvalidPortsAreRejected()throws Exception{
        doThrow(new NotificationException("邮件通知发送失败，请核对 SMTP 配置")).when(notifications).send(any(),anyString(),anyString());
        String input=input("smtp.invalid","fixture-pass");
        mvc.perform(post("/api/admin/notification/test").contentType("application/json").content(input))
            .andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(false)).andExpect(jsonPath("$.code").value("NOTIFICATION_FAILED"));
        mvc.perform(put("/api/admin/notification").contentType("application/json").content(input)).andExpect(status().isOk());
        mvc.perform(put("/api/admin/notification").contentType("application/json").content(input.replace("\"port\":465","\"port\":0")))
            .andExpect(status().isBadRequest());
    }
}
