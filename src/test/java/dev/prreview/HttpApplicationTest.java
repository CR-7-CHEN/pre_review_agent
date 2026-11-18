package dev.prreview;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.review.JobQueue;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
class HttpApplicationTest {
    static final String credential=UUID.randomUUID().toString();
    static Path data;
    @LocalServerPort int port;
    @Autowired JobQueue queue;
    @DynamicPropertySource static void properties(DynamicPropertyRegistry props)throws Exception {
        data=Files.createTempDirectory("review-http-test-");
        props.add("APP_DATA_DIR",()->data.toString());props.add("APP_MASTER_KEY",()->Base64.getEncoder().encodeToString(new byte[32]));
        props.add("APP_ADMIN_USERNAME",()->"fixture-admin");
        props.add("APP_ADMIN_PASSWORD",()->credential);
        props.add("GITHUB_TOKEN",()->"fixture-token");props.add("GITHUB_WEBHOOK_SECRET",()->"fixture-secret");
        props.add("server.address",()->"127.0.0.1");
    }
    @AfterEach void cleanup()throws Exception {
        queue.stop();
        try(var paths=Files.walk(data)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}
    }
    @Test void nativeProxyHttpsCookiesLoginCsrfAndLogoutWorkThroughRealTomcat()throws Exception {
        var client=HttpClient.newHttpClient();var mapper=new ObjectMapper();
        String origin="http://127.0.0.1:"+port;
        assertThat(client.send(HttpRequest.newBuilder(URI.create(origin+"/health")).build(),HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
        assertThat(client.send(HttpRequest.newBuilder(URI.create(origin+"/index.html")).build(),HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(426);
        var page=client.send(HttpRequest.newBuilder(URI.create(origin+"/index.html")).header("X-Forwarded-Proto","https").build(),HttpResponse.BodyHandlers.ofString());
        assertThat(page.statusCode()).isEqualTo(200);assertThat(page.body()).contains("root");
        try(Socket socket=new Socket()) {
            socket.bind(new InetSocketAddress("127.0.0.2",0));socket.connect(new InetSocketAddress("127.0.0.1",port));socket.setSoTimeout(3000);
            socket.getOutputStream().write("GET /index.html HTTP/1.1\r\nHost: localhost\r\nX-Forwarded-Proto: https\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            String response=new String(socket.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
            assertThat(response).startsWith("HTTP/1.1 426");
        }
        var csrf=client.send(HttpRequest.newBuilder(URI.create(origin+"/api/auth/csrf")).header("X-Forwarded-Proto","https").build(),HttpResponse.BodyHandlers.ofString());
        String cookie=csrf.headers().firstValue("set-cookie").orElseThrow();
        assertThat(cookie.toLowerCase()).contains("secure","httponly","samesite=strict");
        var token=mapper.readTree(csrf.body());String session=cookie.split(";")[0];
        var login=client.send(HttpRequest.newBuilder(URI.create(origin+"/api/auth/login")).header("X-Forwarded-Proto","https")
            .header("Cookie",session).header(token.path("headerName").asText(),token.path("token").asText())
            .header("Content-Type","application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString("username=fixture-admin&password="+credential)).build(),HttpResponse.BodyHandlers.ofString());
        assertThat(login.statusCode()).isEqualTo(200);
        session=login.headers().firstValue("set-cookie").orElseThrow().split(";")[0];
        var records=client.send(HttpRequest.newBuilder(URI.create(origin+"/api/admin/reviews")).header("X-Forwarded-Proto","https")
            .header("Cookie",session).build(),HttpResponse.BodyHandlers.ofString());
        assertThat(records.statusCode()).isEqualTo(200);
        assertThat(mapper.readTree(records.body()).path("items").isArray()).isTrue();
        csrf=client.send(HttpRequest.newBuilder(URI.create(origin+"/api/auth/csrf")).header("X-Forwarded-Proto","https").header("Cookie",session).build(),HttpResponse.BodyHandlers.ofString());
        token=mapper.readTree(csrf.body());
        var logout=client.send(HttpRequest.newBuilder(URI.create(origin+"/api/auth/logout")).header("X-Forwarded-Proto","https")
            .header("Cookie",session).header(token.path("headerName").asText(),token.path("token").asText())
            .POST(HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString());
        assertThat(logout.statusCode()).isEqualTo(200);
        var expired=client.send(HttpRequest.newBuilder(URI.create(origin+"/api/auth/session")).header("X-Forwarded-Proto","https")
            .header("Cookie",session).build(),HttpResponse.BodyHandlers.ofString());
        assertThat(expired.statusCode()).isEqualTo(401);
    }
}
