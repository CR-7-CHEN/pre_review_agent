package dev.prreview.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.platform.Platform;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

@Service
public class PlatformOnboarding {
    private static final int PAGE_SIZE = 100;
    private static final int LIST_MAX_BYTES = 4 * 1024 * 1024;
    private static final URI DEFAULT_GITHUB_API = URI.create("https://api.github.com/");

    private final SettingsService settings;
    private final ObjectMapper mapper;
    private final URI githubApiRoot;
    private final URI gitlabApiOverride;
    private static final HttpClient SHARED_CLIENT = defaultClient();
    private final HttpSender client;

    private final EnumMap<Platform, String> connectionIds = new EnumMap<>(Platform.class);

    public record RepoItem(String fullName, String canonical, Boolean privateRepo, boolean enabled, boolean canAdmin) {}
    public record RepositoryListView(List<RepoItem> items, boolean truncated, String connectionId, String webhookUrl) {}
    public record ConnectResult(boolean enabled, String canonical, String webhookStatus, String message, List<String> repositories) {}

    @Autowired
    public PlatformOnboarding(SettingsService settings, ObjectMapper mapper) {
        this(settings, mapper, DEFAULT_GITHUB_API, null, HttpSender.of(settings.outbound(), SHARED_CLIENT));
    }

    PlatformOnboarding(SettingsService settings, ObjectMapper mapper, URI githubApiRoot, URI gitlabApiOverride) {
        this(settings, mapper, githubApiRoot, gitlabApiOverride, HttpSender.of(SHARED_CLIENT));
    }

    PlatformOnboarding(SettingsService settings, ObjectMapper mapper, URI githubApiRoot, URI gitlabApiOverride, HttpSender client) {
        this.settings = settings;
        this.mapper = mapper;
        this.githubApiRoot = githubApiRoot;
        this.gitlabApiOverride = gitlabApiOverride;
        this.client = client;
    }

    private static HttpClient defaultClient() {
        return HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    }

    public static String publicWebhookUrl(String scheme, String host, int port, String contextPath, Platform platform) {
        return publicWebhookUrl(scheme, host, port, contextPath, platform, null);
    }

    public static String publicWebhookUrl(String scheme, String host, int port, String contextPath, Platform platform, String spaceKey) {
        if (!"https".equalsIgnoreCase(scheme) || host == null || host.isBlank()) return null;
        String lower = host.trim().toLowerCase(Locale.ROOT);
        if (lower.equals("localhost") || lower.equals("127.0.0.1") || lower.equals("::1")
                || lower.equals("[::1]") || lower.equals("0.0.0.0") || lower.endsWith(".localhost")) {
            return null;
        }
        String prefix = contextPath == null ? "" : contextPath.replaceAll("/+$", "");
        String portPart = port <= 0 || port == 443 ? "" : ":" + port;
        String suffix = platform == Platform.GITLAB ? "/webhook/gitlab" : "/webhook/github";
        return "https://" + lower + portPart + prefix + suffix + (spaceKey == null ? "" : "/" + spaceKey);
    }

    public record ConnectionView<T>(String message, T config, RepositoryListView repositories) {}
    private record Identity(String account, Boolean hookWrite) {}
    private record Page(List<RepoItem> items, boolean hasNext) {}

    private record Connection(Platform platform, URI root, String token) {
        @Override public String toString() { return "Connection[redacted]"; }
        String label() { return platform == Platform.GITHUB ? "GitHub" : "GitLab"; }
        String hookPath(String canonical) {
            if (platform == Platform.GITHUB) return "repos/" + canonical + "/hooks";
            String project = URLEncoder.encode(canonical.substring(7), StandardCharsets.UTF_8);
            return "projects/" + project + "/hooks";
        }
    }

    private Connection github(GithubInput input) {
        return new Connection(Platform.GITHUB, githubApiRoot, settings.resolveGithubToken(input));
    }

    private Connection gitlab(SettingsService.GitlabConnection conn) {
        return new Connection(Platform.GITLAB, URI.create(conn.origin()), conn.token());
    }

    public ProbeResult testGithub(GithubInput input) {
        return test(github(input));
    }

    public ProbeResult testGitlab(GitlabInput input) {
        return test(gitlab(settings.resolveGitlabConnection(input)));
    }

    private ProbeResult test(Connection connection) {
        try {
            return ProbeResult.success(connectionMessage(connection, identity(connection), List.of(), false));
        } catch (AdminException e) {
            return ProbeResult.failure(e.code(), e.getMessage());
        }
    }

    private Identity identity(Connection connection) {
        var response = read(connection, "user", 65536);
        var user = parse(response);
        boolean github = connection.platform() == Platform.GITHUB;
        String account = user.path(github ? "login" : "username").asText("");
        if (account.isBlank()) throw new AdminException("INVALID_RESPONSE", connection.label() + " 返回了无效的账号信息");
        Boolean hookWrite = null;
        if (github) {
            var scopes = response.headers().firstValue("x-oauth-scopes");
            if (scopes.isPresent() && !scopes.get().isBlank()) hookWrite = hasGithubHookScope(scopes.get());
        } else {
            try {
                var metadata = parse(read(connection, "personal_access_tokens/self", 65536));
                if (metadata.path("scopes").isArray() && !metadata.hasNonNull("granular_scopes")) {
                    hookWrite = false;
                    for (var scope : metadata.path("scopes")) {
                        if ("api".equals(scope.asText())) hookWrite = true;
                    }
                }
            } catch (AdminException e) {
                if ("INTERRUPTED".equals(e.code())) throw e;
                // 部分 GitLab 版本或项目令牌不支持查询自身权限。
            }
        }
        return new Identity(account, hookWrite);
    }

    private String connectionMessage(Connection connection, Identity identity, List<RepoItem> items, boolean useEnabledRepos) {
        String instance = connection.platform() == Platform.GITLAB ? "（" + connection.root() + "）" : "";
        String prefix = "已连接 " + connection.label() + instance + "，账号 " + identity.account() + "。";
        if (Boolean.FALSE.equals(identity.hookWrite())) return prefix + "仅支持手动配置 Webhook。";
        if (Boolean.TRUE.equals(identity.hookWrite())) return prefix + "支持自动配置 Webhook，需具备对应仓库的管理权限。";
        if (!items.isEmpty()) {
            Set<String> enabled = useEnabledRepos ? settings.repositories() : Set.of();
            var enabledSample = items.stream()
                .filter(item -> enabled.contains(item.canonical()))
                .sorted(Comparator.comparing(RepoItem::canAdmin).reversed())
                .findFirst()
                .orElse(null);
            var sample = enabledSample != null
                ? enabledSample
                : items.stream().filter(RepoItem::canAdmin).findFirst().orElse(items.get(0));
            try {
                String canonical = settings.normalizeRepository(connection.platform(), sample.fullName());
                parseArray(read(connection, connection.hookPath(canonical) + "?per_page=1", LIST_MAX_BYTES));
                return prefix + "可读取 Webhook，开启仓库时确认自动配置写权限。";
            } catch (AdminException e) {
                if ("INTERRUPTED".equals(e.code())) throw e;
                if ("FORBIDDEN".equals(e.code()) || "ENDPOINT_NOT_FOUND".equals(e.code())) {
                    if (enabledSample != null) {
                        return prefix + enabledSample.fullName() + " 仅支持手动配置 Webhook，其他仓库开启时确认。";
                    }
                    return prefix + "部分仓库仅支持手动配置 Webhook，开启仓库时按实际权限确认。";
                }
            }
        }
        return prefix + "开启仓库时确认自动配置 Webhook 权限，权限不足可手动配置。";
    }

    public synchronized ConnectionView<SettingsService.GithubView> connectGithub(GithubInput input, String webhookUrl) {
        var connection = github(input);
        var identity = identity(connection);
        var page = page(connection, 1);
        String message = connectionMessage(connection, identity, page.items(), true);
        if (input.token() != null && !input.token().isBlank()) saveGithub(new GithubInput(connection.token(), ""));
        else settings.ensureGithubWebhookSecret();
        return new ConnectionView<>(message, settings.githubView(), view(Platform.GITHUB, page, true, webhookUrl));
    }

    public synchronized ConnectionView<SettingsService.GitlabView> connectGitlab(GitlabInput input, String expected, String webhookUrl) {
        checkConnection(Platform.GITLAB, expected);
        var resolved = settings.resolveGitlabConnection(input);
        var connection = gitlab(resolved);
        var identity = identity(connection);
        var page = page(connection, 1);
        boolean sameInstance = resolved.origin().equals(settings.gitlabUrl());
        String message = connectionMessage(connection, identity, page.items(), sameInstance);
        if (input.token() != null && !input.token().isBlank()) {
            settings.saveConnectedGitlab(resolved);
            connectionIds.remove(Platform.GITLAB);
        } else {
            settings.ensureGitlabWebhookSecret();
        }
        return new ConnectionView<>(message, settings.gitlabView(), view(Platform.GITLAB, page, true, webhookUrl));
    }

    public synchronized SettingsService.GithubView saveGithub(GithubInput input) {
        var config = settings.saveGithub(input);
        connectionIds.remove(Platform.GITHUB);
        return config;
    }

    public synchronized SettingsService.GitlabView saveGitlab(GitlabInput input) {
        var config = settings.saveGitlab(input);
        connectionIds.remove(Platform.GITLAB);
        return config;
    }

    public synchronized SettingsService.RepositoriesView saveRepositories(RepositoriesInput input) {
        return settings.saveRepositories(input);
    }

    private String connectionId(Platform platform) {
        return connectionIds.computeIfAbsent(platform, key -> UUID.randomUUID().toString());
    }

    private void checkConnection(Platform platform, String expected) {
        if (expected != null && !connectionId(platform).equals(expected)) {
            throw new AdminException("STALE_CONNECTION", "平台连接已更新，请刷新仓库列表后再操作。");
        }
    }

    public RepositoryListView listRepositories(Platform platform) {
        return listRepositories(platform, 1, false, null, null);
    }

    public synchronized RepositoryListView listRepositories(Platform platform, int number, boolean local,
                                                            String expected, String webhookUrl) {
        checkConnection(platform, expected);
        if (number < 1) throw new AdminException("INVALID_CONFIGURATION", "页码必须大于零");
        if (local) return view(platform, new Page(List.of(), false), true, webhookUrl);
        var connection = platform == Platform.GITHUB ? github(null) : gitlab(settings.resolveGitlabConnection(null));
        return view(platform, page(connection, number), number == 1, webhookUrl);
    }

    private Page page(Connection connection, int number) {
        boolean github = connection.platform() == Platform.GITHUB;
        String path = github ? "user/repos?affiliation=owner,collaborator,organization_member&sort=full_name&direction=asc"
            : "projects?membership=true&order_by=id&sort=asc";
        var response = read(connection, path + "&per_page=" + PAGE_SIZE + "&page=" + number, LIST_MAX_BYTES);
        var items = parseArray(response);
        List<RepoItem> result = new ArrayList<>();
        for (JsonNode item : items) {
            String name = item.path(github ? "full_name" : "path_with_namespace").asText("");
            if (name.isBlank()) continue;
            String canonical = (github ? "" : "gitlab:") + name.toLowerCase(Locale.ROOT);
            boolean privateRepo = github ? item.path("private").asBoolean() : !"public".equals(item.path("visibility").asText());
            JsonNode permissions = item.path("permissions");
            boolean admin = github ? permissions.path("admin").asBoolean()
                : Math.max(permissions.path("project_access").path("access_level").asInt(),
                           permissions.path("group_access").path("access_level").asInt()) >= 40;
            result.add(new RepoItem(name, canonical, privateRepo, false, admin));
        }
        return new Page(result, hasNext(response, items.size()));
    }

    private RepositoryListView view(Platform platform, Page page, boolean includeEnabled, String webhookUrl) {
        Set<String> enabled = settings.repositories();
        Map<String, RepoItem> repos = new LinkedHashMap<>();
        for (RepoItem item : page.items()) {
            repos.put(item.canonical(), new RepoItem(item.fullName(), item.canonical(), item.privateRepo(),
                enabled.contains(item.canonical()), item.canAdmin()));
        }
        if (includeEnabled) {
            for (String name : enabled) {
                boolean gitlab = name.startsWith("gitlab:");
                if (gitlab != (platform == Platform.GITLAB)) continue;
                repos.putIfAbsent(name, new RepoItem(gitlab ? name.substring(7) : name, name, null, true, false));
            }
        }
        return new RepositoryListView(sortRepos(repos.values()), page.hasNext(), connectionId(platform), webhookUrl);
    }

    public synchronized String secretForEnabledRepository(Platform platform, RepoToggleInput input) {
        checkConnection(platform, input.connectionId());
        String canonical = settings.normalizeRepository(platform, input.repository());
        if (!settings.repositories().contains(canonical)) throw new AdminException("INVALID_CONFIGURATION", "请先启用该仓库");
        return platform == Platform.GITLAB ? settings.ensureGitlabWebhookSecret() : settings.ensureGithubWebhookSecret();
    }

    public synchronized ConnectResult toggleRepository(Platform platform, RepoToggleInput input, String webhookUrl) {
        return toggleRepository(platform, input, webhookUrl, false);
    }

    /** @param member 员工看不到 Webhook 密钥，自动配置失败时提示联系管理员 */
    public synchronized ConnectResult toggleRepository(Platform platform, RepoToggleInput input, String webhookUrl, boolean member) {
        checkConnection(platform, input.connectionId());
        boolean manageWebhook = member || input.autoManageWebhook();
        return input.enabled()
            ? enableRepository(platform, input.repository(), webhookUrl, manageWebhook, member)
            : disableRepository(platform, input.repository(), webhookUrl, manageWebhook, member);
    }

    public synchronized ConnectResult enableRepository(Platform platform, String repository, String webhookUrl, boolean manageWebhook) {
        return enableRepository(platform, repository, webhookUrl, manageWebhook, false);
    }

    private ConnectResult enableRepository(Platform platform, String repository, String webhookUrl, boolean manageWebhook, boolean member) {
        String canonical = settings.normalizeRepository(platform, repository);
        String secret = platform == Platform.GITLAB ? settings.ensureGitlabWebhookSecret() : settings.ensureGithubWebhookSecret();
        var updated = settings.addRepository(platform, canonical);
        if (!manageWebhook) return new ConnectResult(true, canonical, "SKIPPED", "已加入评审白名单", updated.repositories());
        return syncWebhook(platform, canonical, webhookUrl, secret, true, updated.repositories(), member);
    }

    public synchronized ConnectResult disableRepository(Platform platform, String repository, String webhookUrl, boolean manageWebhook) {
        return disableRepository(platform, repository, webhookUrl, manageWebhook, false);
    }

    private ConnectResult disableRepository(Platform platform, String repository, String webhookUrl, boolean manageWebhook, boolean member) {
        String canonical = settings.normalizeRepository(platform, repository);
        boolean enabled = settings.repositories().contains(canonical);
        var updated = settings.removeRepository(platform, canonical);
        if (!enabled || !manageWebhook) {
            return new ConnectResult(false, canonical, "SKIPPED", "已移出评审白名单", updated.repositories());
        }
        return syncWebhook(platform, canonical, webhookUrl, null, false, updated.repositories(), member);
    }

    private ConnectResult syncWebhook(Platform platform, String canonical, String url, String secret, boolean enable,
                                      List<String> repositories, boolean member) {
        String action = enable ? "已加入评审白名单" : "已移出评审白名单";
        String manual = (member ? "请联系管理员" : "请") + (enable ? "手动配置 Webhook。" : "到仓库检查并移除 Webhook。");
        if (url == null || url.isBlank()) {
            return new ConnectResult(enable, canonical, "MANUAL_REQUIRED",
                action + "。请使用公网 HTTPS 地址访问管理台。" + manual, repositories);
        }
        boolean github = platform == Platform.GITHUB;
        var connection = github ? new Connection(platform, githubApiRoot, settings.githubToken()) : gitlab(settings.gitlabConnection());
        if (connection.token().isBlank()) {
            return new ConnectResult(enable, canonical, "MANUAL_REQUIRED", action + "，尚未连接平台。" + manual, repositories);
        }
        String path = connection.hookPath(canonical);
        try {
            Long id = findHook(connection, path, url);
            if (!enable && id == null) return new ConnectResult(false, canonical, "SKIPPED", action, repositories);
            String method;
            if (!enable) method = "DELETE";
            else if (id == null) method = "POST";
            else method = github ? "PATCH" : "PUT";
            Object payload = enable ? hookPayload(github, url, secret, id == null) : null;
            var result = send(connection, method, id == null ? path : path + "/" + id, payload, 65536);
            if (enable || result.statusCode() != 404) checkStatus(connection.label(), result.statusCode());
            if (!enable) return new ConnectResult(false, canonical, "REMOVED", "已停用评审并移除 Webhook", repositories);
            return new ConnectResult(true, canonical, id == null ? "CREATED" : "UPDATED",
                id == null ? "已启用评审并创建 Webhook" : "已启用评审并更新 Webhook", repositories);
        } catch (AdminException e) {
            boolean denied = "FORBIDDEN".equals(e.code()) || "ENDPOINT_NOT_FOUND".equals(e.code());
            String reason = denied ? "无法管理 Webhook，请检查仓库权限或访问限制。" : e.getMessage() + "。";
            return new ConnectResult(enable, canonical, denied ? "PERMISSION_DENIED" : "FAILED",
                action + "。" + reason + manual, repositories);
        }
    }

    private static Map<String, Object> hookPayload(boolean github, String url, String secret, boolean create) {
        if (!github) return Map.of("url", url, "token", secret, "merge_requests_events", true,
            "push_events", false, "enable_ssl_verification", true);
        Map<String, Object> payload = new LinkedHashMap<>();
        if (create) payload.put("name", "web");
        payload.put("active", true);
        payload.put("events", List.of("pull_request"));
        payload.put("config", Map.of("url", url, "content_type", "json", "secret", secret, "insecure_ssl", "0"));
        return payload;
    }

    private Long findHook(Connection connection, String path, String url) {
        for (int number = 1; number <= 100; number++) {
            var response = read(connection, path + "?per_page=" + PAGE_SIZE + "&page=" + number, LIST_MAX_BYTES);
            var hooks = parseArray(response);
            for (JsonNode hook : hooks) {
                JsonNode config = connection.platform() == Platform.GITHUB ? hook.path("config") : hook;
                if (!url.equals(config.path("url").asText())) continue;
                long id = hook.path("id").asLong();
                if (id <= 0) throw new AdminException("INVALID_RESPONSE", "平台返回的 Webhook 编号无效");
                return id;
            }
            if (!hasNext(response, hooks.size())) return null;
        }
        throw new AdminException("INVALID_RESPONSE", "无法确认 Webhook 列表是否完整");
    }

    private static boolean hasNext(HttpResponse<byte[]> response, int size) {
        var next = response.headers().firstValue("x-next-page");
        if (next.isPresent()) return !next.get().isBlank();
        var links = response.headers().allValues("link");
        if (!links.isEmpty()) return links.stream().anyMatch(link -> link.contains("rel=\"next\""));
        return size == PAGE_SIZE;
    }

    private static boolean hasGithubHookScope(String scopes) {
        return Arrays.stream(scopes.split(",")).map(String::trim)
            .anyMatch(Set.of("repo", "public_repo", "admin:repo_hook", "write:repo_hook")::contains);
    }

    private HttpResponse<byte[]> read(Connection connection, String path, int maxBytes) {
        var response = send(connection, "GET", path, null, maxBytes);
        checkStatus(connection.label(), response.statusCode());
        return response;
    }

    private HttpResponse<byte[]> send(Connection connection, String method, String path, Object body, int maxBytes) {
        try {
            return connection.platform() == Platform.GITHUB
                ? sendGithub(connection.token(), method, path, body, maxBytes)
                : sendGitlab(gitlabApiRoot(connection.root().toString()), connection.token(), method, path, body, maxBytes);
        } catch (IOException | InterruptedException e) {
            throw mapIoError(connection.label(), e);
        }
    }

    private JsonNode parse(HttpResponse<byte[]> response) {
        try {
            JsonNode json = mapper.readTree(response.body());
            if (json != null) return json;
        } catch (IOException e) {
            throw new AdminException("INVALID_RESPONSE", "平台未返回有效 JSON");
        }
        throw new AdminException("INVALID_RESPONSE", "平台返回空响应");
    }

    private JsonNode parseArray(HttpResponse<byte[]> response) {
        JsonNode array = parse(response);
        if (!array.isArray()) throw new AdminException("INVALID_RESPONSE", "平台返回的列表格式错误");
        return array;
    }

    private static List<RepoItem> sortRepos(Collection<RepoItem> items) {
        List<RepoItem> list = new ArrayList<>(items);
        list.sort(Comparator.comparing(RepoItem::enabled).reversed().thenComparing(RepoItem::canonical));
        return List.copyOf(list);
    }

    private URI gitlabApiRoot(String origin) {
        return gitlabApiOverride != null ? gitlabApiOverride : URI.create(origin + "/api/v4/");
    }

    private HttpResponse<byte[]> sendGithub(String token, String method, String path, Object body, int maxBytes) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(githubApiRoot.resolve(path))
            .timeout(Duration.ofSeconds(15))
            .header("Authorization", "Bearer " + token)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28");
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        if (body != null) b.header("Content-Type", "application/json");
        return client.send(b.build(), maxBytes);
    }

    private HttpResponse<byte[]> sendGitlab(URI root, String token, String method, String path, Object body, int maxBytes) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(root.resolve(path))
            .timeout(Duration.ofSeconds(15))
            .header("PRIVATE-TOKEN", token)
            .header("Accept", "application/json");
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        if (body != null) b.header("Content-Type", "application/json");
        return client.send(b.build(), maxBytes);
    }

    private static void checkStatus(String platform, int status) {
        if (status == 401) throw new AdminException("AUTHENTICATION_FAILED", platform + " 令牌无效或已过期");
        if (status == 403) throw new AdminException("FORBIDDEN", platform + " 令牌权限不足或请求被限流");
        if (status == 404) throw new AdminException("ENDPOINT_NOT_FOUND", "未找到 " + platform + " 接口，请核对配置");
        if (status >= 500) throw new AdminException("PROVIDER_ERROR", platform + " 服务暂时异常（HTTP " + status + "）");
        if (status < 200 || status >= 300) throw new AdminException("REQUEST_REJECTED", platform + " 请求失败（HTTP " + status + "）");
    }

    private static AdminException mapIoError(String platform, Exception e) {
        if (e instanceof InterruptedException) {
            Thread.currentThread().interrupt();
            return new AdminException("INTERRUPTED", "请求已中止");
        }
        if (isTimeout(e)) return new AdminException("TIMEOUT", "连接 " + platform + " 超时");
        if (e instanceof BoundedHttp.TooLarge) return new AdminException("INVALID_RESPONSE", platform + " 返回了超大响应");
        return new AdminException("CONNECTION_FAILED", "无法连接 " + platform + " 服务");
    }

    private static boolean isTimeout(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof HttpTimeoutException
                    || current instanceof java.net.SocketTimeoutException
                    || current instanceof java.util.concurrent.TimeoutException) {
                return true;
            }
        }
        return false;
    }
}
