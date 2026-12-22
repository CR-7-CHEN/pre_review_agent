package dev.prreview.platform;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import dev.prreview.admin.SettingsService;
import dev.prreview.finding.LineFinding;
import dev.prreview.review.Pull;
import org.junit.jupiter.api.*;

import java.net.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.*;

/** 两个空间用同一个平台账号评审同一个 PR 时，各认各的评论。 */
class SpaceCommentMarkerTest {
    final ObjectMapper mapper = new ObjectMapper();
    final List<Map<String, Object>> comments = new CopyOnWriteArrayList<>();
    HttpServer server;
    String origin;

    @BeforeEach void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/", e -> {
            String path = e.getRequestURI().getPath();
            byte[] input = e.getRequestBody().readAllBytes();
            Object result;
            if (path.endsWith("/user")) result = Map.of("login", "bot", "username", "bot");
            else if ("GET".equals(e.getRequestMethod())) {
                boolean issue = path.contains("/issues/"), notes = path.endsWith("/notes");
                result = comments.stream().filter(c -> notes || issue == (boolean) c.get("summary")).toList();
            } else {
                JsonNode json = mapper.readTree(input);
                if (path.endsWith("/reviews")) for (JsonNode c : json.path("comments")) add(c.path("body").asText(), false);
                else add(json.path("body").asText(), true);
                result = Map.of("id", comments.size());
            }
            byte[] output = mapper.writeValueAsBytes(result);
            e.sendResponseHeaders(200, output.length);
            try (var out = e.getResponseBody()) { out.write(output); }
        });
        server.start();
    }

    @AfterEach void stop() { server.stop(0); }

    private void add(String body, boolean summary) {
        comments.add(Map.of("id", comments.size() + 1, "body", body, "summary", summary,
            "user", Map.of("login", "bot"), "author", Map.of("username", "bot")));
    }

    @Test void githubSpacesOnlyRecogniseTheirOwnComments() throws Exception {
        Pull pull = new Pull("owner/repo", 3, "a".repeat(40));
        String key = "c".repeat(64);
        var first = new GitHubClient(mapper, () -> "t", URI.create(origin + "/"), 1);
        var second = new GitHubClient(mapper, () -> "t", URI.create(origin + "/"), 2);
        var tenth = new GitHubClient(mapper, () -> "t", URI.create(origin + "/"), 20);
        var finding = new LineFinding("A.java", 4, "P1", "R1", "evidence", "建议");
        long firstSummary = first.summary(pull, null, "一");
        long firstLine = first.publishLine(pull, finding, key);
        assertThat(second.comments(pull)).isEmpty();
        long secondSummary = second.summary(pull, null, "二");
        long secondLine = second.publishLine(pull, finding, key);
        assertThat(comments.get(0).get("body").toString()).startsWith("<!-- pr-review-agent:summary -->");
        assertThat(first.comments(pull)).isEqualTo(Map.of("summary", firstSummary, key, firstLine));
        assertThat(second.comments(pull)).isEqualTo(Map.of("summary", secondSummary, key, secondLine));
        assertThat(tenth.comments(pull)).isEmpty();
    }

    @Test void gitlabSpacesOnlyRecogniseTheirOwnComments() throws Exception {
        Pull pull = new Pull(Platform.GITLAB, "group/repo", 3, "a".repeat(40), origin);
        var connection = new SettingsService.GitlabConnection(origin, "t", "");
        var first = new GitLabClient(mapper, () -> connection, 1);
        var second = new GitLabClient(mapper, () -> connection, 2);
        long firstSummary = first.summary(pull, null, "一");
        assertThat(second.comments(pull)).isEmpty();
        long secondSummary = second.summary(pull, null, "二");
        assertThat(first.comments(pull)).isEqualTo(Map.of("summary", firstSummary));
        assertThat(second.comments(pull)).isEqualTo(Map.of("summary", secondSummary));
    }
}
