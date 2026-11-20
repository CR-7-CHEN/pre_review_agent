package dev.prreview.webhook;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.admin.*;
import dev.prreview.storage.JsonStore;
import dev.prreview.review.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class WebhookTest {
    @TempDir java.nio.file.Path dir;
    SettingsService settings;
    JobQueue queue=mock(JobQueue.class);
    MockMvc mvc;
    String secret="unit-test-webhook-fixture";
    @BeforeEach void setup() {
        Policy policy=new Policy(new MockEnvironment());
        settings=new SettingsService(dir,Base64.getEncoder().encodeToString(new byte[32]),new JsonStore(new ObjectMapper()));
        settings.saveRepositories(new RepositoriesInput(List.of("owner/repo")));
        settings.saveGithub(new GithubInput("fixture-token-value",secret));
        mvc=MockMvcBuilders.standaloneSetup(new WebhookController(policy,settings,queue,new ObjectMapper())).build();
    }
    String body(String repo,String action,boolean draft,boolean fork) {
        return "{\"action\":\""+action+"\",\"repository\":{\"full_name\":\""+repo+"\"},\"number\":3,\"pull_request\":{"+
            "\"head\":{\"sha\":\""+"a".repeat(40)+"\",\"repo\":{\"full_name\":\""+(fork?"someone/fork":repo)+"\"}},"+
            "\"draft\":"+draft+"}}";
    }
    void postEvent(String body,String event,int status)throws Exception {
        Mac mac=Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
        String sig="sha256="+HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        mvc.perform(post("/webhook/github").header("X-Hub-Signature-256",sig)
            .header("X-GitHub-Delivery","fixture-delivery").header("X-GitHub-Event",event)
            .content(body)).andExpect(status().is(status));
    }
    @Test void rejectsInvalidSignatureBeforeQueue()throws Exception {
        mvc.perform(post("/webhook/github").header("X-Hub-Signature-256","sha256="+"0".repeat(64))
            .content(body("owner/repo","opened",false,false))).andExpect(status().isUnauthorized());
        verifyNoInteractions(queue);
    }
    @Test void admissionIgnoresUnrelatedDraftForkAndNonWhitelisted()throws Exception {
        postEvent(body("owner/repo","opened",false,false),"push",200);
        postEvent(body("other/repo","opened",false,false),"pull_request",200);
        postEvent(body("owner/repo","opened",true,false),"pull_request",200);
        postEvent(body("owner/repo","opened",false,true),"pull_request",200);
        postEvent(body("owner/repo","labeled",false,false),"pull_request",200);
        verifyNoInteractions(queue);
        postEvent(body("owner/repo","ready_for_review",false,false),"pull_request",202);
        verify(queue).enqueue(eq("fixture-delivery"),eq(new Pull("owner/repo",3,"a".repeat(40))),eq(false),eq(false));
    }
    @Test void whitelistChangesFromAdminPageApplyWithoutRestart()throws Exception {
        postEvent(body("other/repo","opened",false,false),"pull_request",200);
        verifyNoInteractions(queue);
        settings.saveRepositories(new RepositoriesInput(List.of("owner/repo","Other/Repo")));
        postEvent(body("other/repo","opened",false,false),"pull_request",202);
        verify(queue).enqueue(anyString(),eq(new Pull("other/repo",3,"a".repeat(40))),eq(false),eq(false));
        settings.saveRepositories(new RepositoriesInput(List.of()));
        postEvent(body("owner/repo","opened",false,false),"pull_request",200);
        verify(queue,times(1)).enqueue(anyString(),any(),anyBoolean(),anyBoolean());
    }
    @Test void secretChangedOnThePageAppliesWithoutRestart()throws Exception {
        String oldSecret=secret;
        settings.saveGithub(new GithubInput("","new-page-secret-value"));
        String text=body("owner/repo","opened",false,false);
        mvc.perform(post("/webhook/github").header("X-Hub-Signature-256",sign(oldSecret,text)).header("X-GitHub-Delivery","d-old")
            .header("X-GitHub-Event","pull_request").content(text)).andExpect(status().isUnauthorized());
        verifyNoInteractions(queue);
        mvc.perform(post("/webhook/github").header("X-Hub-Signature-256",sign("new-page-secret-value",text)).header("X-GitHub-Delivery","d-new")
            .header("X-GitHub-Event","pull_request").content(text)).andExpect(status().isAccepted());
        verify(queue).enqueue(eq("d-new"),any(),eq(false),eq(false));
    }
    @Test void noSecretConfiguredRejectsEverythingAsNotConfigured()throws Exception {
        var empty=new SettingsService(java.nio.file.Files.createTempDirectory("webhook-empty"),Base64.getEncoder().encodeToString(new byte[32]),new JsonStore(new ObjectMapper()));
        var bare=MockMvcBuilders.standaloneSetup(new WebhookController(new Policy(new MockEnvironment()),empty,queue,new ObjectMapper())).build();
        String text=body("owner/repo","opened",false,false);
        bare.perform(post("/webhook/github").header("X-Hub-Signature-256",sign("none",text)).header("X-GitHub-Delivery","d-1")
            .header("X-GitHub-Event","pull_request").content(text)).andExpect(status().isServiceUnavailable())
            .andExpect(jsonPath("$.status").value("not_configured"));
        verifyNoInteractions(queue);
    }
    private static String sign(String key,String text)throws Exception {
        Mac mac=Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
        return "sha256="+HexFormat.of().formatHex(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
    }
    @Test void editedOnlyTriggersWhenTheBaseBranchChanged()throws Exception {
        String titleEdit=body("owner/repo","edited",false,false).replaceFirst("\\}$",",\"changes\":{\"title\":{\"from\":\"old\"}}}");
        postEvent(titleEdit,"pull_request",200);
        verifyNoInteractions(queue);
        String retarget=body("owner/repo","edited",false,false).replaceFirst("\\}$",",\"changes\":{\"base\":{\"ref\":{\"from\":\"main\"}}}}");
        postEvent(retarget,"pull_request",202);
        verify(queue).enqueue(anyString(),eq(new Pull("owner/repo",3,"a".repeat(40))),eq(false),eq(true));
    }
    @Test void closeCancelsEvenWhenDraft()throws Exception {
        postEvent(body("owner/repo","closed",true,false),"pull_request",202);
        verify(queue).enqueue(anyString(),any(),eq(true),eq(false));
    }
}
