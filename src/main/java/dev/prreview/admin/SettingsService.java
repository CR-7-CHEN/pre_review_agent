package dev.prreview.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.notify.NotificationSettings;
import dev.prreview.notify.SmtpSettings;
import dev.prreview.notify.WebhookNotificationSettings;
import dev.prreview.outbound.OutboundGuard;
import dev.prreview.platform.Platform;
import dev.prreview.review.Pull;
import dev.prreview.storage.DatabaseStore;
import dev.prreview.storage.JsonStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

@Service
public class SettingsService {
    private static final String DEFAULT_GITLAB_URL="https://gitlab.com";
    private final Path file;
    private final SecretCipher cipher;
    private final JsonStore store;
    private final ObjectMapper mapper;
    private final DatabaseStore db;
    private final String envToken, envSecret, envGitlabUrl, envGitlabToken, envGitlabSecret;
    private final OutboundGuard outbound;
    private Stored stored;
    private static final int MAX_REPOSITORIES=100;
    private static final Pattern REPOSITORY=Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})/[A-Za-z0-9_.-]{1,100}");
    private static final Pattern GITLAB_REPOSITORY=Pattern.compile("[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)+");

    @Autowired
    public SettingsService(Environment env,ObjectMapper mapper,ObjectProvider<DatabaseStore> dbProvider) {
        this(Path.of(env.getProperty("APP_DATA_DIR","./data")),env.getProperty("APP_MASTER_KEY"),
            new JsonStore(mapper),mapper,dbProvider.getIfAvailable(),
            env.getProperty("GITHUB_TOKEN",""),env.getProperty("GITHUB_WEBHOOK_SECRET",""),
            env.getProperty("GITLAB_URL",DEFAULT_GITLAB_URL),env.getProperty("GITLAB_TOKEN",""),env.getProperty("GITLAB_WEBHOOK_SECRET",""));
    }
    public SettingsService(Path directory,String key,JsonStore store) {
        this(directory,key,store,null,null,"","",DEFAULT_GITLAB_URL,"","");
    }
    public SettingsService(Path directory,String key,JsonStore store,String envToken,String envSecret) {
        this(directory,key,store,null,null,envToken,envSecret,DEFAULT_GITLAB_URL,"","");
    }
    public SettingsService(Path directory,String key,JsonStore store,String envToken,String envSecret,
                           String envGitlabUrl,String envGitlabToken,String envGitlabSecret) {
        this(directory,key,store,null,null,envToken,envSecret,envGitlabUrl,envGitlabToken,envGitlabSecret);
    }
    public SettingsService(Path directory,String key,JsonStore store,ObjectMapper mapper,DatabaseStore db,
                           String envToken,String envSecret,String envGitlabUrl,String envGitlabToken,String envGitlabSecret) {
        this(directory,new SecretCipher(key),store,mapper,db,OutboundGuard.UNRESTRICTED,envToken,envSecret,envGitlabUrl,envGitlabToken,envGitlabSecret);
    }
    /** 首个空间以外的空间：环境变量里的令牌只属于部署者，这里不做任何回退；填写的地址受 outbound 限制。 */
    public static SettingsService forSpace(Path directory,SecretCipher cipher,ObjectMapper mapper,DatabaseStore db,OutboundGuard outbound) {
        return new SettingsService(directory,cipher,new JsonStore(mapper),mapper,db,outbound,"","",DEFAULT_GITLAB_URL,"","");
    }
    private SettingsService(Path directory,SecretCipher cipher,JsonStore store,ObjectMapper mapper,DatabaseStore db,OutboundGuard outbound,
                            String envToken,String envSecret,String envGitlabUrl,String envGitlabToken,String envGitlabSecret) {
        this.file=directory.resolve("settings.json"); this.store=store; this.mapper=mapper; this.db=db; this.cipher=cipher; this.outbound=outbound;
        this.envToken=envToken==null?"":envToken.trim(); this.envSecret=blank(envSecret)?"":envSecret;
        this.envGitlabUrl=validGitlabUrl(envGitlabUrl);
        this.envGitlabToken=envGitlabToken==null?"":envGitlabToken.trim();
        this.envGitlabSecret=blank(envGitlabSecret)?"":envGitlabSecret;
        try { this.stored=loadInitialStored(); }
        catch(IOException e) { throw new IllegalStateException("配置文件不可读取"); }
        cipher.decrypt(stored.apiKey,"model-key");
        cipher.decrypt(stored.githubToken,"github-token");
        cipher.decrypt(stored.webhookSecret,"github-secret");
        cipher.decrypt(stored.gitlabToken,"gitlab-token");
        cipher.decrypt(stored.gitlabWebhookSecret,"gitlab-secret");
        if(stored.smtp!=null)cipher.decrypt(stored.smtp.password(),"smtp-password");
        if(stored.webhookNotification!=null)cipher.decrypt(stored.webhookNotification.secret(),"webhook-notify-secret");
    }
    /** 本空间访问用户所填地址时要遵守的限制。 */
    public OutboundGuard outbound() { return outbound; }
    private void requireReachable(String host) {
        if(!outbound.permits(host)) throw invalid("该地址指向本机或内网，不能使用。需要访问内网服务时，请联系部署者加入允许名单");
    }
    private Stored loadInitialStored() throws IOException {
        if(db!=null) {
            var fromDb=db.loadSettings();
            if(fromDb.isPresent()) return (mapper==null?new ObjectMapper():mapper).readValue(fromDb.get(),Stored.class);
            return new Stored("","","","NONE","",null,List.of(),"","","","","");
        }
        return store.read(file,Stored.class).orElse(new Stored("","","","NONE","",null,List.of(),"","","","",""));
    }
    public synchronized ModelView modelView() {
        String key=cipher.decrypt(stored.apiKey,"model-key");
        String suffix=key.length()<=4?"":key.substring(key.length()-4);
        return new ModelView(stored.baseUrl,stored.modelId,suffix,!key.isEmpty());
    }
    public synchronized ModelSettings modelSnapshot() {
        if(stored.apiKey.isBlank()) throw new AdminException("MODEL_NOT_CONFIGURED","尚未配置模型");
        return new ModelSettings(stored.baseUrl,stored.modelId,cipher.decrypt(stored.apiKey,"model-key"));
    }
    public synchronized ModelSettings resolveModel(ModelInput input) {
        if(input==null) throw invalid("模型配置不能为空");
        String url=required(input.baseUrl(),"请填写模型地址").replaceAll("/+$","");
        URI uri=uri(url);
        if(!"https".equals(uri.getScheme()) || uri.getHost()==null || uri.getUserInfo()!=null || uri.getQuery()!=null || uri.getFragment()!=null)
            throw invalid("模型地址必须为不含凭据、查询参数或片段的 HTTPS 地址");
        requireReachable(uri.getHost());
        String model=required(input.modelId(),"请填写模型 ID");
        if(model.length()>200 || model.contains("\n") || model.contains("\r")) throw invalid("模型 ID 格式错误");
        String key=blank(input.apiKey())?cipher.decrypt(stored.apiKey,"model-key"):input.apiKey().trim();
        if(key.isBlank() || key.length()>4096 || key.contains("\n") || key.contains("\r")) throw invalid("请填写有效 API Key");
        return new ModelSettings(url,model,key);
    }
    public synchronized ModelView saveModel(ModelInput input) {
        ModelSettings model=resolveModel(input);
        persist(new Stored(model.baseUrl(),model.modelId(),cipher.encrypt(model.apiKey(),"model-key"),
            stored.method,stored.recipient,stored.smtp,stored.repositories,stored.githubToken,stored.webhookSecret,
            stored.gitlabUrl,stored.gitlabToken,stored.gitlabWebhookSecret,stored.webhookNotification));
        return modelView();
    }
    public synchronized String githubToken() {
        String saved=cipher.decrypt(stored.githubToken,"github-token");
        return saved.isEmpty()?envToken:saved;
    }
    public synchronized String webhookSecret() {
        String saved=cipher.decrypt(stored.webhookSecret,"github-secret");
        return saved.isEmpty()?envSecret:saved;
    }
    public synchronized GithubView githubView() {
        String token=githubToken();
        return new GithubView(!token.isEmpty(),token.length()<=8?"":token.substring(token.length()-4),!webhookSecret().isEmpty());
    }
    public synchronized String resolveGithubToken(GithubInput input) {
        String token=input==null||blank(input.token())?githubToken():input.token().trim();
        if(token.isBlank())throw invalid("请先填写 GitHub 令牌");
        validateToken(token,"GitHub 令牌");
        return token;
    }
    public synchronized String ensureGithubWebhookSecret() {
        String current=webhookSecret();
        if(!current.isBlank())return current;
        String generated=randomHexSecret();
        persist(new Stored(stored.baseUrl,stored.modelId,stored.apiKey,stored.method,stored.recipient,stored.smtp,stored.repositories,
            stored.githubToken,cipher.encrypt(generated,"github-secret"),
            stored.gitlabUrl,stored.gitlabToken,stored.gitlabWebhookSecret,stored.webhookNotification));
        return generated;
    }
    public synchronized GithubView saveGithub(GithubInput input) {
        if(input==null)throw invalid("请填写 GitHub 令牌和 Webhook Secret");
        String token=blank(input.token())?null:input.token().trim();
        String secret=blank(input.webhookSecret())?null:input.webhookSecret().trim();
        if(token!=null)validateToken(token,"GitHub 令牌");
        if(secret!=null)validateSecret(secret);
        String nextSecret=secret!=null?cipher.encrypt(secret,"github-secret")
            :(token!=null&&webhookSecret().isEmpty()?cipher.encrypt(randomHexSecret(),"github-secret"):stored.webhookSecret);
        persist(new Stored(stored.baseUrl,stored.modelId,stored.apiKey,stored.method,stored.recipient,stored.smtp,stored.repositories,
            token==null?stored.githubToken:cipher.encrypt(token,"github-token"),
            nextSecret,
            stored.gitlabUrl,stored.gitlabToken,stored.gitlabWebhookSecret,stored.webhookNotification));
        return githubView();
    }
    public synchronized String gitlabUrl() {
        return blank(stored.gitlabUrl)?envGitlabUrl:validGitlabUrl(stored.gitlabUrl);
    }
    public synchronized String gitlabToken() {
        String saved=cipher.decrypt(stored.gitlabToken,"gitlab-token");
        return saved.isEmpty() && gitlabUrl().equals(envGitlabUrl)?envGitlabToken:saved;
    }
    public synchronized String gitlabWebhookSecret() {
        String saved=cipher.decrypt(stored.gitlabWebhookSecret,"gitlab-secret");
        return saved.isEmpty() && gitlabUrl().equals(envGitlabUrl)?envGitlabSecret:saved;
    }
    public record GitlabConnection(String origin, String token, String webhookSecret) {
        @Override public String toString() { return "GitlabConnection[redacted]"; }
        public void requireOrigin(Pull pull) {
            if (!origin.equals(pull.gitlabOrigin()))
                throw new GitlabInstanceChanged();
        }
    }
    public static final class GitlabInstanceChanged extends IllegalStateException {
        public GitlabInstanceChanged() { super("GitLab 实例已更换或任务缺少实例信息，请重新投递"); }
    }
    public synchronized GitlabConnection gitlabConnection() {
        return new GitlabConnection(gitlabUrl(),gitlabToken(),gitlabWebhookSecret());
    }
    public synchronized GitlabView gitlabView() {
        String token=gitlabToken();
        return new GitlabView(gitlabUrl(),!token.isEmpty(),token.length()<=8?"":token.substring(token.length()-4),!gitlabWebhookSecret().isEmpty());
    }
    public synchronized GitlabConnection resolveGitlabConnection(GitlabInput input) {
        String currentUrl=gitlabUrl();
        String url=input==null||blank(input.url())?currentUrl:validGitlabUrl(input.url());
        boolean switched=!url.equals(currentUrl);
        String token=input==null||blank(input.token())?(switched?"":gitlabToken()):input.token().trim();
        if(token.isBlank() || (switched && token.equals(gitlabToken())))throw invalid(switched?"更换 GitLab 实例时，请填写新实例的令牌":"请先填写 GitLab 令牌");
        validateToken(token,"GitLab 令牌");
        requireReachable(uri(url).getHost());
        return new GitlabConnection(url,token,"");
    }
    public synchronized String ensureGitlabWebhookSecret() {
        String current=gitlabWebhookSecret();
        if(!current.isBlank())return current;
        String generated=randomHexSecret();
        persist(new Stored(stored.baseUrl,stored.modelId,stored.apiKey,stored.method,stored.recipient,stored.smtp,stored.repositories,
            stored.githubToken,stored.webhookSecret,stored.gitlabUrl,stored.gitlabToken,cipher.encrypt(generated,"gitlab-secret"),
            stored.webhookNotification));
        return generated;
    }
    synchronized GitlabView saveConnectedGitlab(GitlabConnection connection) {
        boolean switched = !connection.origin().equals(gitlabUrl());
        String secret = switched ? randomHexSecret() : "";
        return saveGitlab(new GitlabInput(connection.origin(), connection.token(), secret));
    }
    public synchronized GitlabView saveGitlab(GitlabInput input) {
        if(input==null)throw invalid("请填写 GitLab 地址、令牌和 Webhook Secret");
        String url=blank(input.url())?gitlabUrl():validGitlabUrl(input.url());
        String token=blank(input.token())?null:input.token().trim();
        String secret=blank(input.webhookSecret())?null:input.webhookSecret().trim();
        if(!url.equals(gitlabUrl()) && (token==null || secret==null ||
                token.equals(gitlabToken()) || secret.equals(gitlabWebhookSecret())))
            throw invalid("更换 GitLab 实例时，请填写该实例的新令牌和新 Webhook Secret");
        if(token!=null)validateToken(token,"GitLab 令牌");
        requireReachable(uri(url).getHost());
        if(secret!=null)validateSecret(secret);
        String nextSecret=secret!=null?cipher.encrypt(secret,"gitlab-secret")
            :(token!=null&&gitlabWebhookSecret().isEmpty()?cipher.encrypt(randomHexSecret(),"gitlab-secret"):stored.gitlabWebhookSecret);
        List<String> repositories = url.equals(gitlabUrl()) ? stored.repositories
            : repositoriesView().repositories().stream().filter(name -> !name.startsWith("gitlab:")).toList();
        persist(new Stored(stored.baseUrl,stored.modelId,stored.apiKey,stored.method,stored.recipient,stored.smtp,repositories,
            stored.githubToken,stored.webhookSecret,url,
            token==null?stored.gitlabToken:cipher.encrypt(token,"gitlab-token"),
            nextSecret,stored.webhookNotification));
        return gitlabView();
    }
    private static String validGitlabUrl(String raw) {
        String cleaned=(blank(raw)?DEFAULT_GITLAB_URL:raw.trim()).replaceAll("/+$","");
        URI endpoint=uri(cleaned);
        if(!"https".equals(endpoint.getScheme())||endpoint.getHost()==null||endpoint.getUserInfo()!=null||
            !endpoint.getPath().isEmpty()||endpoint.getQuery()!=null||endpoint.getFragment()!=null)
            throw invalid("GitLab 地址必须为不含路径、凭据或查询参数的 HTTPS 根地址");
        int port=endpoint.getPort();
        if(port==0 || port>65535)throw invalid("GitLab 端口无效");
        return "https://"+endpoint.getHost().toLowerCase(Locale.ROOT)+(port<0||port==443?"":":"+port);
    }
    private NotificationSettings.Method method() {
        return NotificationSettings.Method.from(stored.method);
    }
    public synchronized NotificationView notificationView() {
        return new NotificationView(method().name(),stored.recipient,smtpView());
    }
    public synchronized NotificationSettings notificationSnapshot() {
        var method=method();
        return new NotificationSettings(method,stored.recipient,method==NotificationSettings.Method.EMAIL?smtpSnapshot():null);
    }
    public synchronized SmtpSettings smtpSnapshot() {
        StoredSmtp smtp=stored.smtp;
        return smtp==null?null:new SmtpSettings(smtp.host(),smtp.port(),smtp.from(),smtp.username(),
            cipher.decrypt(smtp.password(),"smtp-password"),SmtpSettings.Security.valueOf(smtp.security()));
    }
    private SmtpView smtpView() {
        StoredSmtp smtp=stored.smtp;
        return smtp==null?new SmtpView("",587,"","","STARTTLS",false,false):
            new SmtpView(smtp.host(),smtp.port(),smtp.from(),smtp.username(),smtp.security(),!smtp.password().isEmpty(),true);
    }
    public synchronized NotificationSettings resolveNotification(NotificationInput input) {
        if(input==null || !Set.of("EMAIL").contains(input.method()==null?"":input.method()))
            throw invalid("请选择邮件通知");
        var method=NotificationSettings.Method.valueOf(input.method());
        String recipient=blank(input.recipient())?stored.recipient:input.recipient().trim();
        mailbox(recipient,"收件邮箱格式错误");
        return new NotificationSettings(method,recipient,resolveSmtp(input.smtp()));
    }
    public synchronized NotificationView saveNotification(NotificationInput input) {
        var settings=resolveNotification(input);
        persist(new Stored(stored.baseUrl,stored.modelId,stored.apiKey,settings.method().name(),
            settings.recipient(),encryptedSmtp(settings.smtp()),stored.repositories,stored.githubToken,stored.webhookSecret,
            stored.gitlabUrl,stored.gitlabToken,stored.gitlabWebhookSecret,stored.webhookNotification));
        return notificationView();
    }
    public synchronized WebhookNotificationView webhookNotificationView() {
        StoredWebhookNotification hook=stored.webhookNotification;
        if(hook==null)return new WebhookNotificationView(false,"",WebhookNotificationSettings.AuthType.STANDARD_WEBHOOKS.name(),false,"",false,false);
        String secret=cipher.decrypt(hook.secret(),"webhook-notify-secret");
        String suffix=secret.length()<=4?"":secret.substring(secret.length()-4);
        boolean configured=hook.enabled()&&!blank(hook.url());
        return new WebhookNotificationView(hook.enabled(),hook.url(),WebhookNotificationSettings.AuthType.from(hook.authType()).name(),
            !secret.isEmpty(),suffix,hook.includeEvidence(),configured);
    }
    public synchronized WebhookNotificationSettings webhookNotificationSnapshot() {
        StoredWebhookNotification hook=stored.webhookNotification;
        if(hook==null)return WebhookNotificationSettings.disabled();
        return new WebhookNotificationSettings(hook.enabled(),hook.url(),WebhookNotificationSettings.AuthType.from(hook.authType()),
            cipher.decrypt(hook.secret(),"webhook-notify-secret"),hook.includeEvidence());
    }
    public synchronized WebhookNotificationSettings resolveWebhookNotification(WebhookNotificationInput input,boolean requireDeliverable) {
        if(input==null)throw invalid("Webhook 通知配置不能为空");
        boolean enabled=input.enabled()!=null?input.enabled():(stored.webhookNotification!=null&&stored.webhookNotification.enabled());
        boolean includeEvidence=input.includeEvidence()!=null?input.includeEvidence():(stored.webhookNotification!=null&&stored.webhookNotification.includeEvidence());
        WebhookNotificationSettings.AuthType authType;
        if(blank(input.authType())) {
            authType=stored.webhookNotification==null?WebhookNotificationSettings.AuthType.STANDARD_WEBHOOKS
                :WebhookNotificationSettings.AuthType.from(stored.webhookNotification.authType());
        } else {
            try { authType=WebhookNotificationSettings.AuthType.valueOf(input.authType().trim()); }
            catch(IllegalArgumentException e) { throw invalid("请选择有效的 Webhook 鉴权方式"); }
        }
        if(input.clearSecret()&&!blank(input.secret()))throw invalid("不能同时清除和替换 Webhook 密钥");
        String savedSecret=stored.webhookNotification==null?"":cipher.decrypt(stored.webhookNotification.secret(),"webhook-notify-secret");
        String secret=input.clearSecret()?"":(blank(input.secret())?savedSecret:input.secret().trim());
        String rawUrl=input.url()==null?"":input.url().trim();
        boolean mustValidate=enabled||requireDeliverable;
        String url="";
        if(!rawUrl.isEmpty()) {
            url=validWebhookUrl(rawUrl);
            requireReachable(uri(url).getHost());
        } else if(mustValidate) {
            throw invalid("请填写 Webhook 接收地址");
        }
        if(!secret.isEmpty()) validateWebhookSecret(secret,authType);
        else if(mustValidate&&authType!=WebhookNotificationSettings.AuthType.NONE) {
            throw invalid(authType==WebhookNotificationSettings.AuthType.STANDARD_WEBHOOKS
                ?"请填写 Standard Webhooks Signing Secret（如 whsec_ 开头）":"请填写 Bearer Token 密钥");
        }
        return new WebhookNotificationSettings(enabled||requireDeliverable,url,authType,secret,includeEvidence);
    }
    public synchronized WebhookNotificationView saveWebhookNotification(WebhookNotificationInput input) {
        var resolved=resolveWebhookNotification(input,false);
        var next=new StoredWebhookNotification(resolved.enabled(),resolved.url(),resolved.authType().name(),
            cipher.encrypt(resolved.secret(),"webhook-notify-secret"),resolved.includeEvidence());
        persist(new Stored(stored.baseUrl,stored.modelId,stored.apiKey,stored.method,stored.recipient,stored.smtp,stored.repositories,
            stored.githubToken,stored.webhookSecret,stored.gitlabUrl,stored.gitlabToken,stored.gitlabWebhookSecret,next));
        return webhookNotificationView();
    }
    public synchronized Set<String> repositories() {
        return stored.repositories==null?Set.of():Set.copyOf(stored.repositories);
    }
    public static boolean allows(Set<String> allowed,Pull pull) {
        if(allowed==null||pull==null)return false;
        String repo=pull.repository().toLowerCase(Locale.ROOT);
        return pull.platform()==Platform.GITLAB?allowed.contains("gitlab:"+repo):allowed.contains(repo);
    }
    public synchronized RepositoriesView repositoriesView() {
        return new RepositoriesView(stored.repositories==null?List.of():List.copyOf(stored.repositories));
    }
    public String normalizeRepository(Platform platform,String raw) {
        String name=raw==null?"":raw.trim();
        if(name.isEmpty())throw invalid("请提供有效的仓库名称");
        String lower=name.toLowerCase(Locale.ROOT);
        if(platform==Platform.GITLAB) {
            String path=lower.startsWith("gitlab:")?lower.substring(7):lower;
            if(path.length()>256||!GITLAB_REPOSITORY.matcher(path).matches()||
                Arrays.stream(path.split("/")).anyMatch(s->s.equals(".")||s.equals("..")))
                throw invalid("仓库名格式不对："+(name.length()>100?name.substring(0,100)+"…":name)+"（应为 group/project）");
            return "gitlab:"+path;
        }
        String gh=lower.startsWith("github:")?lower.substring(7):lower;
        if(!REPOSITORY.matcher(gh).matches()||gh.endsWith("/.")||gh.endsWith("/.."))
            throw invalid("仓库名格式不对："+(name.length()>100?name.substring(0,100)+"…":name)+"（应为 owner/repo）");
        return gh;
    }
    public synchronized RepositoriesView addRepository(Platform platform,String raw) {
        String canonical=normalizeRepository(platform,raw);
        Set<String> names=new LinkedHashSet<>(stored.repositories==null?List.of():stored.repositories);
        names.add(canonical);
        if(names.size()>MAX_REPOSITORIES)throw invalid("最多添加 "+MAX_REPOSITORIES+" 个仓库");
        persist(new Stored(stored.baseUrl,stored.modelId,stored.apiKey,stored.method,stored.recipient,stored.smtp,List.copyOf(names),
            stored.githubToken,stored.webhookSecret,stored.gitlabUrl,stored.gitlabToken,stored.gitlabWebhookSecret,stored.webhookNotification));
        return repositoriesView();
    }
    public synchronized RepositoriesView removeRepository(Platform platform,String raw) {
        String canonical=normalizeRepository(platform,raw);
        Set<String> names=new LinkedHashSet<>(stored.repositories==null?List.of():stored.repositories);
        if(names.remove(canonical)) {
            persist(new Stored(stored.baseUrl,stored.modelId,stored.apiKey,stored.method,stored.recipient,stored.smtp,List.copyOf(names),
                stored.githubToken,stored.webhookSecret,stored.gitlabUrl,stored.gitlabToken,stored.gitlabWebhookSecret,stored.webhookNotification));
        }
        return repositoriesView();
    }
    public synchronized RepositoriesView saveRepositories(RepositoriesInput input) {
        if(input==null||input.repositories()==null)throw invalid("请提供仓库列表");
        Set<String> names=new LinkedHashSet<>();
        for(String raw:input.repositories()) {
            String name=raw==null?"":raw.trim();
            if(name.isEmpty())continue;
            String lower=name.toLowerCase(Locale.ROOT);
            if(lower.startsWith("gitlab:")) {
                String path=lower.substring(7);
                if(path.length()>256||!GITLAB_REPOSITORY.matcher(path).matches()||
                    Arrays.stream(path.split("/")).anyMatch(s->s.equals(".")||s.equals("..")))
                    throw invalid("仓库名格式不对："+(name.length()>100?name.substring(0,100)+"…":name)+"（应为 gitlab:group/project）");
                names.add("gitlab:"+path);
                continue;
            }
            String gh=lower.startsWith("github:")?lower.substring(7):lower;
            if(!REPOSITORY.matcher(gh).matches()||gh.endsWith("/.")||gh.endsWith("/.."))
                throw invalid("仓库名格式不对："+(name.length()>100?name.substring(0,100)+"…":name)+"（应为 owner/repo 或 gitlab:group/project）");
            names.add(gh);
        }
        if(names.size()>MAX_REPOSITORIES)throw invalid("最多添加 "+MAX_REPOSITORIES+" 个仓库");
        persist(new Stored(stored.baseUrl,stored.modelId,stored.apiKey,stored.method,stored.recipient,stored.smtp,List.copyOf(names),
            stored.githubToken,stored.webhookSecret,stored.gitlabUrl,stored.gitlabToken,stored.gitlabWebhookSecret,stored.webhookNotification));
        return repositoriesView();
    }
    private SmtpSettings resolveSmtp(SmtpInput input) {
        if(input==null) {
            SmtpSettings saved=smtpSnapshot();
            if(saved==null)throw invalid("请在页面配置 SMTP 发件服务");
            return saved;
        }
        String host=required(input.host(),"请填写 SMTP 服务器");
        URI endpoint=uri("smtp://"+host);
        if(host.length()>253||endpoint.getHost()==null||endpoint.getUserInfo()!=null||endpoint.getPort()!=-1||
            !endpoint.getPath().isEmpty()||endpoint.getQuery()!=null||endpoint.getFragment()!=null)
            throw invalid("SMTP 服务器格式错误，请只填写主机名或 IP 地址");
        requireReachable(endpoint.getHost());
        if(input.port()==null||input.port()<1||input.port()>65535)throw invalid("SMTP 端口必须在 1 到 65535 之间");
        String from=required(input.from(),"请填写发件邮箱");mailbox(from,"发件邮箱格式错误");
        String username=input.username()==null?"":input.username().trim();
        if(username.length()>320||username.codePoints().anyMatch(Character::isISOControl))throw invalid("SMTP 账号格式错误");
        String password=input.clearPassword()?"":input.password()==null||input.password().isEmpty()?
            stored.smtp==null?"":cipher.decrypt(stored.smtp.password(),"smtp-password"):input.password();
        if(input.clearPassword()&&input.password()!=null&&!input.password().isEmpty())throw invalid("不能同时清除和替换 SMTP 密码");
        if(password.length()>4096||password.codePoints().anyMatch(Character::isISOControl))throw invalid("SMTP 密码格式错误");
        if(!username.isEmpty()&&password.isEmpty())throw invalid("SMTP 账号已填写，请填写密码或授权码");
        SmtpSettings.Security security;
        try{security=SmtpSettings.Security.valueOf(input.security()==null?"":input.security());}
        catch(IllegalArgumentException e){throw invalid("请选择 STARTTLS 或 TLS 连接");}
        return new SmtpSettings(host,input.port(),from,username,password,security);
    }
    private StoredSmtp encryptedSmtp(SmtpSettings smtp) {
        return new StoredSmtp(smtp.host(),smtp.port(),smtp.from(),smtp.username(),cipher.encrypt(smtp.password(),"smtp-password"),smtp.security().name());
    }
    private static void mailbox(String value,String message) {
        if(value.length()>254||!value.matches("[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+"))throw invalid(message);
    }
    private void persist(Stored next) {
        try {
            if(db!=null) {
                db.saveSettings((mapper==null?new ObjectMapper():mapper).writeValueAsString(next));
            } else {
                store.write(file,next);
            }
            stored=next;
        }
        catch(Exception e) { throw new AdminException("STORAGE_ERROR","配置保存失败，请检查存储连接或权限"); }
    }
    private static void validateToken(String token,String label) {
        if(token.length()>4096||token.chars().anyMatch(c->Character.isWhitespace(c)||Character.isISOControl(c)))
            throw invalid(label+"格式错误：不能含空格或换行，最长 4096 字符");
    }
    private static String validWebhookUrl(String raw) {
        if(raw.length()>2048||raw.chars().anyMatch(c->Character.isWhitespace(c)||Character.isISOControl(c)))
            throw invalid("Webhook 地址格式错误");
        URI endpoint=uri(raw);
        if(!"https".equalsIgnoreCase(endpoint.getScheme())||endpoint.getHost()==null||endpoint.getUserInfo()!=null||endpoint.getFragment()!=null)
            throw invalid("Webhook 地址必须为不含凭据或片段的 HTTPS 地址");
        int port=endpoint.getPort();
        if(port==0||port>65535)throw invalid("Webhook 端口无效");
        return raw;
    }
    private static void validateWebhookSecret(String secret,WebhookNotificationSettings.AuthType authType) {
        if(secret.length()>4096||secret.chars().anyMatch(c->Character.isWhitespace(c)||Character.isISOControl(c)))
            throw invalid("Webhook 密钥格式错误：不能含空格或换行，最长 4096 字符");
        if(authType==WebhookNotificationSettings.AuthType.STANDARD_WEBHOOKS) {
            String encoded=secret.startsWith("whsec_")?secret.substring(6):secret;
            try {
                byte[] decoded=Base64.getDecoder().decode(encoded);
                if(decoded.length==0)throw invalid("Standard Webhooks Secret 格式无效（需为 Base64 或 whsec_ 前缀密钥）");
            } catch(IllegalArgumentException e) {
                throw invalid("Standard Webhooks Secret 格式无效（需为 Base64 或 whsec_ 前缀密钥）");
            }
        }
    }
    private static void validateSecret(String secret) {
        if(secret.length()<8||secret.length()>256||secret.chars().anyMatch(c->Character.isWhitespace(c)||Character.isISOControl(c)))
            throw invalid("Webhook Secret 需为 8 到 256 个字符，且不能含空格或换行");
    }
    private static String randomHexSecret() {
        byte[] bytes=new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
    private static boolean blank(String value) { return value==null || value.isBlank(); }
    private static String required(String value,String message) { if(blank(value)) throw invalid(message); return value.trim(); }
    private static URI uri(String value) { try { return URI.create(value); } catch(IllegalArgumentException e) { throw invalid("地址格式错误"); } }
    private static AdminException invalid(String message) { return new AdminException("INVALID_CONFIGURATION",message); }
    public record ModelView(String baseUrl,String modelId,String apiKeySuffix,boolean configured) {}
    public record NotificationView(String method,String recipient,SmtpView smtp) {}
    public record SmtpView(String host,int port,String from,String username,String security,boolean passwordConfigured,boolean configured) {}
    public record StoredSmtp(String host,int port,String from,String username,String password,String security) {}
    public record WebhookNotificationView(boolean enabled,String url,String authType,boolean secretConfigured,String secretSuffix,boolean includeEvidence,boolean configured) {}
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown=true)
    public record StoredWebhookNotification(boolean enabled,String url,String authType,String secret,boolean includeEvidence) {
        public StoredWebhookNotification {
            url = url == null ? "" : url;
            authType = authType == null ? WebhookNotificationSettings.AuthType.STANDARD_WEBHOOKS.name() : authType;
            secret = secret == null ? "" : secret;
        }
    }
    public record RepositoriesView(List<String> repositories) {}
    public record GithubView(boolean tokenConfigured,String tokenSuffix,boolean secretConfigured) {}
    public record GitlabView(String url,boolean tokenConfigured,String tokenSuffix,boolean secretConfigured) {}
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown=true)
    public record Stored(String baseUrl,String modelId,String apiKey,String method,String recipient,StoredSmtp smtp,List<String> repositories,
                         String githubToken,String webhookSecret,String gitlabUrl,String gitlabToken,String gitlabWebhookSecret,
                         StoredWebhookNotification webhookNotification) {
        public Stored {
            githubToken = githubToken == null ? "" : githubToken;
            webhookSecret = webhookSecret == null ? "" : webhookSecret;
            gitlabUrl = gitlabUrl == null ? "" : gitlabUrl;
            gitlabToken = gitlabToken == null ? "" : gitlabToken;
            gitlabWebhookSecret = gitlabWebhookSecret == null ? "" : gitlabWebhookSecret;
        }
        public Stored(String baseUrl,String modelId,String apiKey,String method,String recipient,StoredSmtp smtp,List<String> repositories,
                      String githubToken,String webhookSecret,String gitlabUrl,String gitlabToken,String gitlabWebhookSecret) {
            this(baseUrl,modelId,apiKey,method,recipient,smtp,repositories,githubToken,webhookSecret,gitlabUrl,gitlabToken,gitlabWebhookSecret,null);
        }
    }
}
