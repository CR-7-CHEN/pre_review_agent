package dev.prreview;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.review.JobQueue;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties="server.servlet.context-path=/pr")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
class ContextPathHttpTest {
    static final String credential=UUID.randomUUID().toString();
    static final String webhookSecret=UUID.randomUUID().toString();
    static Path directory;
    @LocalServerPort int port;
    @Autowired JobQueue queue;
    final HttpClient client=HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    final ObjectMapper mapper=new ObjectMapper();

    @DynamicPropertySource static void properties(DynamicPropertyRegistry props)throws Exception {
        directory=Files.createTempDirectory("review-context-http-test-");
        props.add("APP_DATA_DIR",()->directory.toString());
        props.add("APP_MASTER_KEY",()->Base64.getEncoder().encodeToString(new byte[32]));
        props.add("APP_ADMIN_USERNAME",()->"fixture-admin");props.add("APP_ADMIN_PASSWORD",()->credential);
        props.add("GITHUB_TOKEN",()->"fixture-token");props.add("GITHUB_WEBHOOK_SECRET",()->webhookSecret);
        props.add("server.address",()->"127.0.0.1");
        props.add("server.forward-headers-strategy",()->"native");
        props.add("server.tomcat.remoteip.internal-proxies",()->"127\\.0\\.0\\.1");
        props.add("server.tomcat.remoteip.protocol-header",()->"x-forwarded-proto");
    }
    @AfterAll void cleanup()throws Exception {
        queue.stop();
        try(var paths=Files.walk(directory)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}
    }
    HttpRequest.Builder request(String path,boolean https) {
        var builder=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/pr"+path));
        return https?builder.header("X-Forwarded-Proto","https"):builder;
    }
    HttpResponse<String> send(HttpRequest.Builder request)throws Exception {
        return client.send(request.build(),HttpResponse.BodyHandlers.ofString());
    }
    @Test void healthAndWebhookRemainHttpReachableButTheAdminSurfaceDoesNot()throws Exception {
        assertThat(send(request("/health",false)).statusCode()).isEqualTo(200);
        assertThat(send(request("/webhook/github",false).POST(HttpRequest.BodyPublishers.ofString("{}"))).statusCode()).isEqualTo(401);
        Mac hmac=Mac.getInstance("HmacSHA256");
        hmac.init(new SecretKeySpec(webhookSecret.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
        String signature="sha256="+HexFormat.of().formatHex(hmac.doFinal("{}".getBytes(StandardCharsets.UTF_8)));
        assertThat(send(request("/webhook/github",false).header("X-Hub-Signature-256",signature).header("X-GitHub-Event","ping")
            .POST(HttpRequest.BodyPublishers.ofString("{}"))).statusCode()).isEqualTo(200);
        assertThat(send(request("/api/auth/csrf",false)).statusCode()).isEqualTo(426);
        assertThat(send(request("/pr/health",false)).statusCode()).isEqualTo(426);
    }
    @Test void unauthenticatedAdminRedirectStaysInsideContextPath()throws Exception {
        for(String path:List.of("/admin","/admin/")){
            var response=send(request(path,true));
            assertThat(response.statusCode()).isEqualTo(302);
            assertThat(URI.create(response.headers().firstValue("location").orElseThrow()).getPath()).isEqualTo("/pr/login");
        }
        assertThat(send(request("/api/admin/reviews",true)).statusCode()).isEqualTo(401);
        assertThat(send(request("/api/admin/rules",true)).statusCode()).isEqualTo(401);
    }
    @Test void proxyHttpsLoginCsrfCookiesAndLogoutWorkAtContextPath()throws Exception {
        var csrf=send(request("/api/auth/csrf",true));
        assertThat(csrf.statusCode()).isEqualTo(200);
        String rawCookie=csrf.headers().firstValue("set-cookie").orElseThrow();
        assertThat(rawCookie.toLowerCase()).contains("path=/pr","secure","httponly","samesite=strict");
        String cookie=rawCookie.split(";")[0];
        var token=mapper.readTree(csrf.body());
        assertThat(send(request("/api/auth/login",true).header("Cookie",cookie).header("Content-Type","application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString("username=fixture-admin&password="+credential))).statusCode()).isEqualTo(403);
        var logged=send(request("/api/auth/login",true).header("Cookie",cookie).header("Content-Type","application/x-www-form-urlencoded")
            .header(token.path("headerName").asText(),token.path("token").asText())
            .POST(HttpRequest.BodyPublishers.ofString("username=fixture-admin&password="+credential)));
        assertThat(logged.statusCode()).isEqualTo(200);
        String loggedCookie=logged.headers().firstValue("set-cookie").orElseThrow();
        assertThat(loggedCookie.toLowerCase()).contains("path=/pr","secure","httponly");
        cookie=loggedCookie.split(";")[0];
        assertThat(send(request("/api/auth/session",true).header("Cookie",cookie)).statusCode()).isEqualTo(200);
        assertThat(send(request("/api/admin/reviews",true).header("Cookie",cookie)).statusCode()).isEqualTo(200);
        assertThat(send(request("/api/admin/model",true).header("Cookie",cookie).header("Content-Type","application/json")
            .PUT(HttpRequest.BodyPublishers.ofString("{}"))).statusCode()).isEqualTo(403);
        csrf=send(request("/api/auth/csrf",true).header("Cookie",cookie));token=mapper.readTree(csrf.body());
        String secretPath="/api/admin/github/webhook-secret";
        var repo=HttpRequest.BodyPublishers.ofString("{\"repository\":\"example/app\",\"enabled\":true,\"manageWebhook\":false}");
        assertThat(send(request(secretPath,true).header("Cookie",cookie).header("Content-Type","application/json")
            .POST(repo)).statusCode()).isEqualTo(403);
        String csrfName=token.path("headerName").asText(),csrfValue=token.path("token").asText();
        var enabled=send(request("/api/admin/github/repositories/connect",true).header("Cookie",cookie)
            .header("Content-Type","application/json").header(csrfName,csrfValue).POST(repo));
        assertThat(enabled.statusCode()).isEqualTo(200);
        assertThat(enabled.body()).doesNotContain(webhookSecret);
        var copied=send(request(secretPath,true).header("Cookie",cookie).header("Content-Type","application/json")
            .header(csrfName,csrfValue).POST(repo));
        assertThat(copied.statusCode()).isEqualTo(200);
        assertThat(copied.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(mapper.readTree(copied.body()).path("secret").asText()).isEqualTo(webhookSecret);
        var ruleBody=HttpRequest.BodyPublishers.ofString("{\"content\":\"fixture rule\"}");
        String rulesPath="/api/admin/rules";
        assertThat(send(request(rulesPath,true).header("Cookie",cookie)).statusCode()).isEqualTo(200);
        assertThat(send(request(rulesPath,true).header("Cookie",cookie).header("Content-Type","application/json")
            .POST(ruleBody)).statusCode()).isEqualTo(403);
        var created=send(request(rulesPath,true).header("Cookie",cookie).header("Content-Type","application/json")
            .header(token.path("headerName").asText(),token.path("token").asText()).POST(ruleBody));
        assertThat(created.statusCode()).isEqualTo(201);
        String rulePath=rulesPath+"/"+mapper.readTree(created.body()).path("id").asText();
        var previous=HttpRequest.BodyPublishers.ofString("{\"previousContent\":\"fixture rule\"}");
        assertThat(send(request(rulePath,true).header("Cookie",cookie).header("Content-Type","application/json")
            .method("DELETE",previous)).statusCode()).isEqualTo(403);
        assertThat(send(request(rulePath,true).header("Cookie",cookie).header("Content-Type","application/json")
            .header(token.path("headerName").asText(),token.path("token").asText()).method("DELETE",previous)).statusCode()).isEqualTo(200);
        var logout=send(request("/api/auth/logout",true).header("Cookie",cookie)
            .header(token.path("headerName").asText(),token.path("token").asText()).POST(HttpRequest.BodyPublishers.noBody()));
        assertThat(logout.statusCode()).isEqualTo(200);
        assertThat(logout.headers().allValues("set-cookie")).anyMatch(c->c.toLowerCase().contains("path=/pr"));
        assertThat(send(request("/api/auth/session",true).header("Cookie",cookie)).statusCode()).isEqualTo(401);
    }
}
