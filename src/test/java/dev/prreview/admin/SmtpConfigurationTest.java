package dev.prreview.admin;

import com.fasterxml.jackson.databind.*;
import dev.prreview.storage.JsonStore;
import dev.prreview.notify.NotificationSettings;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class SmtpConfigurationTest {
    @TempDir Path dir;
    final ObjectMapper mapper=new ObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    final String master=Base64.getEncoder().encodeToString(new byte[32]);
    SettingsService settings(){return new SettingsService(dir,master,new JsonStore(mapper));}
    NotificationInput email(String host,int port,String username,String password,String security)throws Exception {
        var smtp=Map.of("host",host,"port",port,"from","sender@example.invalid","username",username,"password",password,"security",security);
        return mapper.readValue(mapper.writeValueAsString(Map.of("method","EMAIL","recipient","receiver@example.invalid","smtp",smtp)),NotificationInput.class);
    }
    @Test void pageConfigurationWorksWithoutSmtpEnvironmentAndPasswordIsEncryptedAcrossRestart()throws Exception {
        var settings=settings();String password=UUID.randomUUID().toString();
        settings.saveNotification(email("smtp.example.invalid",465,"sender@example.invalid",password,"TLS"));
        var view=mapper.valueToTree(settings.notificationView());
        assertThat(view.path("smtp").path("configured").asBoolean()).isTrue();
        assertThat(view.path("smtp").path("passwordConfigured").asBoolean()).isTrue();
        assertThat(view.path("smtp").path("host").asText()).isEqualTo("smtp.example.invalid");
        assertThat(mapper.writeValueAsString(view)).doesNotContain(password,"\"password\":");
        assertThat(Files.readString(dir.resolve("settings.json"))).doesNotContain(password);
        var restored=settings();
        assertThat(restored.notificationSnapshot().method()).isEqualTo(NotificationSettings.Method.EMAIL);
        assertThat(mapper.writeValueAsString(restored.notificationSnapshot())).contains(password);
        restored.saveNotification(email("smtp.changed.invalid",2525,"sender@example.invalid","","STARTTLS"));
        var snapshot=mapper.valueToTree(restored.notificationSnapshot());
        assertThat(snapshot.path("smtp").path("password").asText()).isEqualTo(password);
        assertThat(snapshot.path("smtp").path("host").asText()).isEqualTo("smtp.changed.invalid");
        assertThat(snapshot.path("smtp").path("port").asInt()).isEqualTo(2525);
    }
    @Test void testResolutionDoesNotPersistUnsavedConfigurationAndModelEditsKeepSmtp()throws Exception {
        var settings=settings();String password=UUID.randomUUID().toString();
        settings.resolveNotification(email("smtp.example.invalid",587,"",password,"STARTTLS"));
        assertThat(Files.exists(dir.resolve("settings.json"))).isFalse();
        settings.saveNotification(email("smtp.example.invalid",587,"user",password,"STARTTLS"));
        settings.saveModel(new ModelInput("https://model.example.invalid/v1","model","fixture-model-key"));
        assertThat(mapper.valueToTree(settings().notificationSnapshot()).path("smtp").path("password").asText()).isEqualTo(password);
        settings.saveNotification(new NotificationInput("FEISHU","https://open.feishu.cn/open-apis/bot/v2/hook/fixture","","",false));
        assertThat(mapper.valueToTree(settings.notificationView()).path("smtp").path("host").asText()).isEqualTo("smtp.example.invalid");
        settings.saveNotification(email("smtp.example.invalid",587,"user","","STARTTLS"));
        assertThat(mapper.valueToTree(settings.notificationSnapshot()).path("smtp").path("password").asText()).isEqualTo(password);
    }
    @Test void invalidFieldsAndMissingAuthenticationPasswordAreRejectedWithoutLeakingInput()throws Exception {
        for(var input:List.of(email("https://bad.invalid/path",587,"user","secret","TLS"),
            email("smtp.example.invalid",0,"user","secret","TLS"),email("smtp.example.invalid",65536,"user","secret","TLS"),
            email("smtp.example.invalid",587,"user","secret","PLAIN"),email("smtp.example.invalid",587,"user","","TLS"))) {
            assertThatThrownBy(()->settings().resolveNotification(input)).isInstanceOf(AdminException.class);
        }
        var bad=mapper.readValue("{\"method\":\"EMAIL\",\"recipient\":\"a@example.invalid\",\"smtp\":{\"host\":\"smtp.example.invalid\",\"port\":587,\"from\":\"a@example.invalid\\r\\nBcc:bad@example.invalid\",\"username\":\"\",\"password\":\"\",\"security\":\"STARTTLS\"}}",NotificationInput.class);
        assertThatThrownBy(()->settings().resolveNotification(bad)).isInstanceOf(AdminException.class)
            .hasMessageNotContaining("Bcc").hasMessageNotContaining("bad@example.invalid");
    }
    @Test void legacySettingsRemainReadableAndBlankPasswordIsRetainedWhenEditingAccount()throws Exception {
        var settings=settings();
        settings.saveModel(new ModelInput("https://model.example.invalid/v1","m","fixture"));
        var old=(com.fasterxml.jackson.databind.node.ObjectNode)mapper.readTree(Files.readString(dir.resolve("settings.json")));
        old.remove("smtp");Files.writeString(dir.resolve("settings.json"),mapper.writeValueAsString(old));
        assertThat(settings().modelSnapshot().apiKey()).isEqualTo("fixture");
        settings=settings();settings.saveNotification(email("smtp.example.invalid",587,"old-user","old-pass","STARTTLS"));
        var resolved=settings.resolveNotification(email("smtp.example.invalid",587,"new-user","","STARTTLS"));
        assertThat(mapper.valueToTree(resolved).path("smtp").path("password").asText()).isEqualTo("old-pass");
    }
    @Test void explicitPasswordClearRequiresDisablingAuthenticationAndSurvivesRestart()throws Exception {
        var settings=settings();
        settings.saveNotification(email("smtp.example.invalid",587,"user","old-pass","STARTTLS"));
        var authenticatedClear=new NotificationInput("EMAIL","","","receiver@example.invalid",false,
            new SmtpInput("smtp.example.invalid",587,"sender@example.invalid","user","","STARTTLS",true));
        assertThatThrownBy(()->settings.saveNotification(authenticatedClear)).isInstanceOf(AdminException.class);
        assertThat(settings.smtpSnapshot().password()).isEqualTo("old-pass");
        var clear=new NotificationInput("EMAIL","","","receiver@example.invalid",false,
            new SmtpInput("smtp.example.invalid",587,"sender@example.invalid","","","STARTTLS",true));
        settings.saveNotification(clear);
        assertThat(settings().smtpSnapshot().username()).isEmpty();
        assertThat(settings().smtpSnapshot().password()).isEmpty();
        assertThat(settings().notificationView().smtp().passwordConfigured()).isFalse();
    }
    @Test void passwordReplacementPreservesExactValueAndCannotAlsoRequestClear()throws Exception {
        var settings=settings();
        settings.saveNotification(email("smtp.example.invalid",587,"user","old-pass","STARTTLS"));
        var conflict=new NotificationInput("EMAIL","","","receiver@example.invalid",false,
            new SmtpInput("smtp.example.invalid",587,"sender@example.invalid","user","new-pass","STARTTLS",true));
        assertThatThrownBy(()->settings.saveNotification(conflict)).isInstanceOf(AdminException.class);
        String password="  exact-password-value  ";
        settings.saveNotification(email("smtp.example.invalid",587,"user",password,"STARTTLS"));
        assertThat(settings().smtpSnapshot().password()).isEqualTo(password);
        assertThat(Files.readString(dir.resolve("settings.json"))).doesNotContain(password);
    }
}
