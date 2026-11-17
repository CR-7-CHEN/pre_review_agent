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
    private final String master = Base64.getEncoder().encodeToString(new byte[32]);
    private SettingsService open(String key) { return new SettingsService(dir,key,new JsonStore(new ObjectMapper())); }
    @Test void missingOrWeakMasterIsRejected() {
        for (String key : List.of("", "abc")) assertThrows(IllegalStateException.class, () -> open(key));
    }
    @Test void encryptsSecretsAcrossRestartAndRetainsBlankEdits() throws Exception {
        var s=open(master);
        String key = UUID.randomUUID().toString();
        s.saveModel(new ModelInput("https://model.example/v1","m1",key));
        var updated = open(master);
        updated.saveModel(new ModelInput("https://model.example/gateway/v2","m2",""));
        assertEquals(key,updated.modelSnapshot().apiKey());
        assertEquals("/gateway/v2/chat/completions",updated.modelSnapshot().endpointPath());
        assertEquals(key.substring(key.length()-4),updated.modelView().apiKeySuffix());
        String url="https://open.feishu.cn/open-apis/bot/v2/hook/"+UUID.randomUUID();
        String sign=UUID.randomUUID().toString();
        s.saveNotification(new NotificationInput("FEISHU",url,sign,null,false));
        var restarted=open(master);
        assertEquals(url,restarted.notificationSnapshot().webhookUrl());
        assertEquals(sign,restarted.notificationSnapshot().signingSecret());
        for(Path path:Files.walk(dir).filter(Files::isRegularFile).toList()){
            var contents=Files.readString(path);
            assertFalse(contents.contains(key)||contents.contains(sign)||contents.contains(url));
        }
        assertFalse(new ObjectMapper().writeValueAsString(restarted.notificationView()).contains(url));
    }
    @Test void neverReturnsTheEntireKeyEvenIfItIsShort(){
        var s=open(master);
        for(String key:List.of("a","12","1234")) {
            s.saveModel(new ModelInput("https://a.example/v1","m1",key));
            assertNotEquals(key,s.modelView().apiKeySuffix());
        }
    }
    @Test void permitsNextReviewToUseAnEditedEndpointWithoutRestart(){
        var s=open(master);
        s.saveModel(new ModelInput("https://a.example/v1","m1",UUID.randomUUID().toString()));
        assertEquals("https://b.example",s.resolveModel(new ModelInput("https://b.example/v1","m1","")).origin());
    }
    @Test void refusesInvalidDestinationsAndUnconfiguredMail() {
        var s=open(master);
        assertThrows(AdminException.class,()->s.resolveNotification(new NotificationInput("FEISHU","https://bad.example/open-apis/bot/v2/hook/abc","","",false)));
        assertThrows(AdminException.class,()->s.resolveNotification(new NotificationInput("EMAIL","","","a@example.com",false)));
        assertEquals(NotificationSettings.Method.NONE,s.notificationSnapshot().method());
        assertEquals("NONE",s.notificationView().method());
        for(String method:Arrays.asList("GITHUB","NONE",null,""))
            assertThrows(AdminException.class,()->s.resolveNotification(new NotificationInput(method,"","","",false)));
    }
    @Test void legacyGithubSettingIsReadAsUnconfiguredWithoutLosingModel() throws Exception {
        var s=open(master);
        s.saveModel(new ModelInput("https://model.example/v1","m1","fixture-model-key"));
        Path file=dir.resolve("settings.json");
        Files.writeString(file,Files.readString(file).replaceFirst("\"method\":\"[A-Z]+\"","\"method\":\"GITHUB\""));
        var restarted=open(master);
        assertEquals(NotificationSettings.Method.NONE,restarted.notificationSnapshot().method());
        assertEquals("NONE",restarted.notificationView().method());
        assertEquals("fixture-model-key",restarted.modelSnapshot().apiKey());
    }
    @Test void authenticationTagAndPurposeProtectEncryptedSecrets(){
        var cipher=new SecretCipher(master);
        String encrypted=cipher.encrypt(UUID.randomUUID().toString(),"model-key");
        assertThrows(IllegalStateException.class,()->cipher.decrypt(encrypted,"feishu-url"));
        byte[] bytes=Base64.getDecoder().decode(encrypted); bytes[bytes.length-1]^=1;
        assertThrows(IllegalStateException.class,()->cipher.decrypt(Base64.getEncoder().encodeToString(bytes),"model-key"));
    }
}
