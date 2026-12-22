package dev.prreview.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.notify.NotificationSettings;
import dev.prreview.storage.JsonStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class SettingsServiceTest {
    @TempDir Path dir;
    private final String master=Base64.getEncoder().encodeToString(new byte[32]);
    private SettingsService open(String key){return new SettingsService(dir,key,new JsonStore(new ObjectMapper()));}
    private NotificationInput email(String recipient,String password){
        return new NotificationInput("EMAIL",recipient,
            new SmtpInput("smtp.example.invalid",587,"sender@example.invalid","sender",password,"STARTTLS",false));
    }
    @Test void turningOffARepositoryKeepsTheWebhookNotification()throws Exception{
        var settings=open(master);
        settings.addRepository(dev.prreview.platform.Platform.GITHUB,"owner/repo");
        settings.saveWebhookNotification(new WebhookNotificationInput(true,"https://hook.example/x","NONE","",false,false));
        settings.removeRepository(dev.prreview.platform.Platform.GITHUB,"owner/repo");
        assertTrue(settings.webhookNotificationView().configured());
        assertTrue(open(master).webhookNotificationView().configured());
    }
    @Test void missingOrWeakMasterIsRejected(){
        for(String key:List.of("","abc"))assertThrows(IllegalStateException.class,()->open(key));
    }
    @Test void encryptsSecretsAcrossRestartAndRetainsBlankModelEdits()throws Exception{
        var settings=open(master);String key=UUID.randomUUID().toString();
        settings.saveModel(new ModelInput("https://model.example/v1","m1",key));
        var updated=open(master);updated.saveModel(new ModelInput("https://model.example/gateway/v2","m2",""));
        assertEquals(key,updated.modelSnapshot().apiKey());
        assertEquals("/gateway/v2/chat/completions",updated.modelSnapshot().endpointPath());
        assertEquals(key.substring(key.length()-4),updated.modelView().apiKeySuffix());
        updated.saveNotification(email("dev@example.com","smtp-secret"));
        var restarted=open(master);
        assertEquals(NotificationSettings.Method.EMAIL,restarted.notificationSnapshot().method());
        assertEquals("dev@example.com",restarted.notificationSnapshot().recipient());
        assertFalse(new ObjectMapper().writeValueAsString(restarted.notificationView()).contains("smtp-secret"));
        assertFalse(Files.readString(dir.resolve("settings.json")).contains("smtp-secret"));
    }
    @Test void neverReturnsTheEntireKeyEvenIfItIsShort(){
        var settings=open(master);
        for(String key:List.of("a","12","1234")){
            settings.saveModel(new ModelInput("https://a.example/v1","m1",key));
            assertNotEquals(key,settings.modelView().apiKeySuffix());
        }
    }
    @Test void permitsNextReviewToUseAnEditedEndpointWithoutRestart(){
        var settings=open(master);
        settings.saveModel(new ModelInput("https://a.example/v1","m1",UUID.randomUUID().toString()));
        assertEquals("https://b.example",settings.resolveModel(new ModelInput("https://b.example/v1","m1","")).origin());
    }
    @Test void refusesInvalidNotificationMethodsAndUnconfiguredMail(){
        var settings=open(master);
        assertThrows(AdminException.class,()->settings.resolveNotification(new NotificationInput("EMAIL","a@example.com",null)));
        for(String method:Arrays.asList("FEISHU","GITHUB","NONE",null,""))
            assertThrows(AdminException.class,()->settings.resolveNotification(new NotificationInput(method,"a@example.com",null)));
        assertEquals(NotificationSettings.Method.NONE,settings.notificationSnapshot().method());
        assertEquals("NONE",settings.notificationView().method());
    }
    @Test void legacySettingsAreReadableAndOldFeishuConfigBecomesUnconfigured()throws Exception{
        var settings=open(master);
        settings.saveModel(new ModelInput("https://model.example/v1","m1","fixture-model-key"));
        Path file=dir.resolve("settings.json");
        Files.writeString(file,Files.readString(file).replaceFirst("\"method\":\"[A-Z]+\"","\"method\":\"FEISHU\""));
        var restarted=open(master);
        assertEquals(NotificationSettings.Method.NONE,restarted.notificationSnapshot().method());
        assertEquals("NONE",restarted.notificationView().method());
        assertEquals("fixture-model-key",restarted.modelSnapshot().apiKey());
    }
    @Test void authenticationTagAndPurposeProtectEncryptedSecrets(){
        var cipher=new SecretCipher(master);
        String encrypted=cipher.encrypt(UUID.randomUUID().toString(),"model-key");
        assertThrows(IllegalStateException.class,()->cipher.decrypt(encrypted,"smtp-password"));
        byte[] bytes=Base64.getDecoder().decode(encrypted);bytes[bytes.length-1]^=1;
        assertThrows(IllegalStateException.class,()->cipher.decrypt(Base64.getEncoder().encodeToString(bytes),"model-key"));
    }
}
