package dev.prreview.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.admin.HttpSender;
import dev.prreview.admin.SettingsService;
import dev.prreview.finding.DiffLines;
import dev.prreview.finding.LineFinding;
import dev.prreview.review.Pull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class GitLabClient implements PlatformClient {
    private static final int PAGE_SIZE = 100;
    private static final int MAX_CACHED_REFS = 512;
    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();
    private final String tag;
    private final Pattern summaryMarker, inlineMarker;

    private record DiffRefs(String baseSha, String startSha) {}
    private record DiffEntry(String oldPath, String newPath, String diff, boolean newFile, boolean renamedFile) {}
    private record Identity(String origin, String token, String username) {
        @Override public String toString() { return "Identity[redacted]"; }
    }

    private final ObjectMapper mapper;
    private final Supplier<SettingsService.GitlabConnection> connections;
    private final HttpSender http;
    private volatile Identity identity;
    private final Map<String, DiffRefs> cachedRefs = Collections.synchronizedMap(
        new LinkedHashMap<>(64, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, DiffRefs> eldest) {
                return size() > MAX_CACHED_REFS;
            }
        }
    );
    private final Map<String, Map<String, DiffEntry>> cachedDiffs = Collections.synchronizedMap(
        new LinkedHashMap<>(64, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, Map<String, DiffEntry>> eldest) {
                return size() > MAX_CACHED_REFS;
            }
        }
    );

    @Autowired
    public GitLabClient(ObjectMapper mapper, SettingsService settings) {
        this(mapper, settings::gitlabConnection, 1);
    }

    public static GitLabClient forSpace(ObjectMapper mapper, SettingsService settings, int spaceId) {
        return new GitLabClient(mapper, settings::gitlabConnection, spaceId, HttpSender.of(settings.outbound(), HTTP));
    }

    public GitLabClient(ObjectMapper mapper, String token, URI gitlabOrigin) {
        this(mapper, () -> new SettingsService.GitlabConnection(gitlabOrigin.toString(),token,""), 1);
    }

    GitLabClient(ObjectMapper mapper, Supplier<SettingsService.GitlabConnection> connections, int spaceId) {
        this(mapper, connections, spaceId, HttpSender.of(HTTP));
    }

    private GitLabClient(ObjectMapper mapper, Supplier<SettingsService.GitlabConnection> connections, int spaceId, HttpSender http) {
        this.http = http;
        this.mapper = mapper;
        this.connections = connections;
        this.tag = PlatformClient.spaceTag(spaceId);
        this.summaryMarker = PlatformClient.summaryMarker(tag);
        this.inlineMarker = PlatformClient.inlineMarker(tag);
    }

    private SettingsService.GitlabConnection connection(Pull pull) {
        var connection=connections.get();
        connection.requireOrigin(pull);
        if (connection.token()==null || connection.token().isBlank()) throw new GitLabException("尚未配置 GitLab 令牌，请在管理页填写");
        return connection;
    }

    private static URI apiRoot(SettingsService.GitlabConnection connection) {
        return URI.create(connection.origin() + "/api/v4/");
    }

    private HttpResponse<byte[]> send(URI root, String token, String method, String path, Object body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(root.resolve(path))
            .timeout(Duration.ofSeconds(30))
            .header("PRIVATE-TOKEN", token)
            .header("Accept", "application/json");
        b.method(method, body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        if (body != null) b.header("Content-Type", "application/json");
        return http.send(b.build(), 4 * 1024 * 1024);
    }

    private JsonNode call(URI root, String token, String method, String path, Object body) throws Exception {
        var response = send(root, token, method, path, body);
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new GitLabException(response.statusCode());
        }
        try {
            var json = mapper.readTree(response.body());
            if (json == null) throw new GitLabException(502);
            return json;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new GitLabException(502);
        }
    }

    private String username(URI root, String token) throws Exception {
        Identity known = identity;
        String origin = root.toString();
        if (known != null && origin.equals(known.origin()) && token.equals(known.token())) return known.username();
        String name = call(root, token, "GET", "user", null).path("username").asText("");
        if (name.isBlank() || name.length() > 128) throw new GitLabException(502);
        identity = new Identity(origin, token, name);
        return name;
    }

    private static String projectPath(Pull p) {
        return "projects/" + URLEncoder.encode(p.repository(), StandardCharsets.UTF_8);
    }

    private static String mrBase(Pull p) {
        return projectPath(p) + "/merge_requests/" + p.number();
    }

    private static String optionalSha(JsonNode node) {
        if (node.isMissingNode() || node.isNull() || (node.isTextual() && node.textValue().isEmpty())) return null;
        if (!node.isTextual() || !node.textValue().matches("[a-f0-9]{40}")) throw new GitLabException(502);
        return node.textValue();
    }

    @Override
    public String targetCommit(Info info) throws Exception {
        if (info.targetBranch().isBlank()) throw new GitLabException(502);
        String branch = URLEncoder.encode(info.targetBranch(), StandardCharsets.UTF_8);
        var connection=connection(info.pull());
        JsonNode target = call(apiRoot(connection), connection.token(), "GET", projectPath(info.pull()) + "/repository/branches/" + branch, null);
        String sha = optionalSha(target.path("commit").path("id"));
        if (sha == null) throw new GitLabException(502);
        return sha;
    }

    @Override
    public Info info(Pull p) throws Exception {
        return info(p,connection(p));
    }
    private Info info(Pull p,SettingsService.GitlabConnection connection) throws Exception {
        JsonNode n = call(apiRoot(connection), connection.token(), "GET", mrBase(p), null);
        JsonNode refs = n.path("diff_refs");
        if (!(refs.isObject() || refs.isNull() || refs.isMissingNode())) throw new GitLabException(502);
        String diffHead = optionalSha(refs.path("head_sha"));
        String base = optionalSha(refs.path("base_sha"));
        String start = optionalSha(refs.path("start_sha"));
        String head = optionalSha(n.path("sha"));
        if (head == null) head = diffHead == null ? p.head() : diffHead;
        Pull current = new Pull(Platform.GITLAB, p.repository(), p.number(), head,p.gitlabOrigin());
        boolean ready = head.equals(diffHead) && base != null && start != null;
        if (ready) cachedRefs.put(current.key() + "@" + head, new DiffRefs(base, start));
        boolean open = "opened".equals(n.path("state").asText());
        boolean draft = n.path("draft").asBoolean() || n.path("work_in_progress").asBoolean();
        long srcProject = n.path("source_project_id").asLong(-1);
        long tgtProject = n.path("target_project_id").asLong(-1);
        boolean fork = srcProject > 0 && tgtProject > 0 && srcProject != tgtProject;
        return new Info(
            current, ready ? base : null,
            n.path("title").asText(""),
            n.path("description").asText(""),
            n.path("source_branch").asText(""),
            n.path("target_branch").asText(""),
            open, draft, fork
        );
    }

    @Override
    public Map<String, Long> comments(Pull p) throws Exception {
        return comments(p,connection(p));
    }
    private Map<String,Long> comments(Pull p,SettingsService.GitlabConnection connection) throws Exception {
        URI root = apiRoot(connection);
        String token = connection.token();
        String self = username(root, token);
        Map<String, Long> found = new HashMap<>();
        String endpoint = mrBase(p) + "/notes";
        for (int page = 1; ; page++) {
            JsonNode items = call(root, token, "GET", endpoint + "?per_page=" + PAGE_SIZE + "&page=" + page, null);
            if (!items.isArray()) throw new GitLabException(502);
            for (JsonNode item : items) {
                if (!self.equalsIgnoreCase(item.path("author").path("username").asText())) continue;
                String body = item.path("body").asText("");
                Matcher summaryMatcher = summaryMarker.matcher(body);
                if (summaryMatcher.find()) {
                    found.putIfAbsent(summaryMatcher.group(1), positiveId(item));
                    continue;
                }
                Matcher inlineMatcher = inlineMarker.matcher(body);
                if (inlineMatcher.find()) {
                    found.putIfAbsent(inlineMatcher.group(1), positiveId(item));
                }
            }
            if (items.size() < PAGE_SIZE) return found;
        }
    }

    @Override
    public long publishLine(Pull p, LineFinding f, String key) throws Exception {
        return publishLine(p, f, key, null);
    }

    private Map<String, DiffEntry> mrDiffs(Pull p, SettingsService.GitlabConnection connection) throws Exception {
        String cacheKey = p.key() + "@" + p.head();
        Map<String, DiffEntry> known = cachedDiffs.get(cacheKey);
        if (known != null) return known;
        URI root = apiRoot(connection);
        String token = connection.token();
        Map<String, DiffEntry> found = new HashMap<>();
        String endpoint = mrBase(p) + "/diffs";
        for (int page = 1; ; page++) {
            JsonNode items = call(root, token, "GET", endpoint + "?per_page=" + PAGE_SIZE + "&page=" + page, null);
            if (!items.isArray()) throw new GitLabException(502);
            for (JsonNode item : items) {
                if (item.path("deleted_file").asBoolean(false)) continue;
                String newPath = item.path("new_path").asText("");
                if (newPath.isBlank()) continue;
                String oldPath = item.path("old_path").asText("");
                found.put(newPath, new DiffEntry(
                    oldPath.isBlank() ? newPath : oldPath,
                    newPath,
                    item.path("diff").asText(""),
                    item.path("new_file").asBoolean(false),
                    item.path("renamed_file").asBoolean(false)
                ));
            }
            if (items.size() < PAGE_SIZE) break;
        }
        Map<String, DiffEntry> frozen = Map.copyOf(found);
        cachedDiffs.put(cacheKey, frozen);
        return frozen;
    }

    @Override
    public long publishLine(Pull p, LineFinding f, String key, Integer oldLine) throws Exception {
        var connection=connection(p);
        DiffRefs refs = cachedRefs.get(p.key() + "@" + p.head());
        if (refs == null) {
            info(p,connection);
            refs = cachedRefs.get(p.key() + "@" + p.head());
            if (refs == null) throw new GitLabException(502);
        }
        DiffEntry entry = mrDiffs(p, connection).get(f.path());
        String oldPath = entry != null ? entry.oldPath() : f.path();
        String newPath = entry != null ? entry.newPath() : f.path();
        Integer resolvedOldLine;
        if (entry == null) {
            resolvedOldLine = oldLine;
        } else if (entry.newFile()) {
            resolvedOldLine = null;
        } else if (!entry.diff().isBlank()) {
            resolvedOldLine = DiffLines.oldLineIncludingUnchanged(entry.diff(), f.line());
        } else if (entry.renamedFile()) {
            resolvedOldLine = f.line();
        } else {
            resolvedOldLine = oldLine;
        }
        String body = PlatformClient.inlineComment(f, tag + key);
        Map<String, Object> position = new LinkedHashMap<>();
        position.put("position_type", "text");
        position.put("base_sha", refs.baseSha());
        position.put("start_sha", refs.startSha());
        position.put("head_sha", p.head());
        position.put("old_path", oldPath);
        position.put("new_path", newPath);
        position.put("new_line", f.line());
        if (resolvedOldLine != null) position.put("old_line", resolvedOldLine);
        JsonNode result = call(apiRoot(connection), connection.token(), "POST", mrBase(p) + "/discussions", Map.of("body", body, "position", position));
        JsonNode firstNote = result.path("notes").path(0);
        return positiveId(firstNote);
    }

    @Override
    public long summary(Pull p, Long id, String text) throws Exception {
        var connection=connection(p);
        URI root = apiRoot(connection);
        String token = connection.token();
        String body = "<!-- pr-review-agent:" + tag + "summary -->\n" + text;
        var payload = Map.of("body", body);
        String notesEndpoint = mrBase(p) + "/notes";
        if (id != null) {
            try {
                return positiveId(call(root, token, "PUT", notesEndpoint + "/" + id, payload));
            } catch (GitLabException e) {
                if (e.status != 404) throw e;
            }
            Long replacement = comments(p,connection).get("summary");
            if (replacement != null) {
                return positiveId(call(root, token, "PUT", notesEndpoint + "/" + replacement, payload));
            }
        }
        return positiveId(call(root, token, "POST", notesEndpoint, payload));
    }

    private static long positiveId(JsonNode node) {
        long id = node.path("id").asLong();
        if (id <= 0) throw new GitLabException(502);
        return id;
    }

    public static class GitLabException extends PlatformClient.PlatformException {
        private final int status;
        public GitLabException(int status) {
            super(describe(status) + "（HTTP " + status + "）");
            this.status = status;
        }
        public GitLabException(String message) {
            super(message);
            this.status = 0;
        }
        private static String describe(int status) {
            return switch (status) {
                case 401 -> "GitLab 令牌无效或已过期";
                case 403 -> "GitLab 令牌权限不足，或请求被限流";
                case 404 -> "GitLab 令牌无权访问该仓库，或 MR 不存在";
                default -> "GitLab 请求失败";
            };
        }
    }
}
