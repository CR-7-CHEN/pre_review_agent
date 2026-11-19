package dev.prreview.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.notify.NotificationSettings;
import dev.prreview.notify.SmtpSettings;
import dev.prreview.storage.JsonStore;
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
    private final Path file;
    private final SecretCipher cipher;
    private final JsonStore store;
    private final String envToken, envSecret;
    private Stored stored;
    private static final int MAX_REPOSITORIES=100;
    private static final Pattern REPOSITORY=Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})/[A-Za-z0-9_.-]{1,100}");

    @Autowired
    public SettingsService(Environment env,ObjectMapper mapper) {
        this(Path.of(env.getProperty("APP_DATA_DIR","./data")),env.getProperty("APP_MASTER_KEY"),
            new JsonStore(mapper),env.getProperty("GITHUB_TOKEN",""),env.getProperty("GITHUB_WEBHOOK_SECRET",""));
    }
    public SettingsService(Path directory,String key,JsonStore store) {
        this(directory,key,store,"","");
    }
    public SettingsService(Path directory,String key,JsonStore store,String envToken,String envSecret) {
        this.file=directory.resolve("settings.json"); this.store=store; this.cipher=new SecretCipher(key);
        this.envToken=envToken==null?"":envToken.trim(); this.envSecret=blank(envSecret)?"":envSecret;
        try { this.stored=store.read(file,Stored.class).orElse(new Stored("","","","NONE","",null,List.of(),"","")); }
        catch(IOException e) { throw new IllegalStateException("配置文件不可读取"); }
        cipher.decrypt(stored.apiKey,"model-key");
        cipher.decrypt(stored.githubToken,"github-token");
        cipher.decrypt(stored.webhookSecret,"github-secret");
        if(stored.smtp!=null)cipher.decrypt(stored.smtp.password(),"smtp-password");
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
        String model=required(input.modelId(),"请填写模型 ID");
        if(model.length()>200 || model.contains("\n") || model.contains("\r")) throw invalid("模型 ID 格式错误");
        String key=blank(input.apiKey())?cipher.decrypt(stored.apiKey,"model-key"):input.apiKey().trim();
        if(key.isBlank() || key.length()>4096 || key.contains("\n") || key.contains("\r")) throw invalid("请填写有效 API Key");
        return new ModelSettings(url,model,key);
    }
    public synchronized ModelView saveModel(ModelInput input) {
        ModelSettings model=resolveModel(input);
        persist(new Stored(model.baseUrl(),model.modelId(),cipher.encrypt(model.apiKey(),"model-key"),
            stored.method,stored.recipient,stored.smtp,stored.repositories,stored.githubToken,stored.webhookSecret));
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
    public synchronized GithubView saveGithub(GithubInput input) {
        if(input==null)throw invalid("请填写 GitHub 令牌和 Webhook Secret");
        String token=blank(input.token())?null:input.token().trim();
        String secret=blank(input.webhookSecret())?null:input.webhookSecret().trim();
        if(token!=null&&(token.length()>4096||token.chars().anyMatch(c->Character.isWhitespace(c)||Character.isISOControl(c))))
            throw invalid("GitHub 令牌格式错误：不能含空格或换行，最长 4096 字符");
        if(secret!=null&&(secret.length()<8||secret.length()>256||secret.chars().anyMatch(c->Character.isWhitespace(c)||Character.isISOControl(c))))
            throw invalid("Webhook Secret 需为 8 到 256 个字符，且不能含空格或换行");
        persist(new Stored(stored.baseUrl,stored.modelId,stored.apiKey,stored.method,stored.recipient,stored.smtp,stored.repositories,
            token==null?stored.githubToken:cipher.encrypt(token,"github-token"),
            secret==null?stored.webhookSecret:cipher.encrypt(secret,"github-secret")));
        return githubView();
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
            settings.recipient(),encryptedSmtp(settings.smtp()),stored.repositories,stored.githubToken,stored.webhookSecret));
        return notificationView();
    }
    public synchronized Set<String> repositories() {
        return stored.repositories==null?Set.of():Set.copyOf(stored.repositories);
    }
    public synchronized RepositoriesView repositoriesView() {
        return new RepositoriesView(stored.repositories==null?List.of():List.copyOf(stored.repositories));
    }
    public synchronized RepositoriesView saveRepositories(RepositoriesInput input) {
        if(input==null||input.repositories()==null)throw invalid("请提供仓库列表");
        Set<String> names=new LinkedHashSet<>();
        for(String raw:input.repositories()) {
            String name=raw==null?"":raw.trim();
            if(name.isEmpty())continue;
            if(!REPOSITORY.matcher(name).matches()||name.endsWith("/.")||name.endsWith("/.."))
                throw invalid("仓库名格式不对："+(name.length()>100?name.substring(0,100)+"…":name)+"（应为 owner/repo）");
            names.add(name.toLowerCase(Locale.ROOT));
        }
        if(names.size()>MAX_REPOSITORIES)throw invalid("最多添加 "+MAX_REPOSITORIES+" 个仓库");
        persist(new Stored(stored.baseUrl,stored.modelId,stored.apiKey,stored.method,stored.recipient,stored.smtp,List.copyOf(names),
            stored.githubToken,stored.webhookSecret));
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
        try { store.write(file,next); stored=next; }
        catch(IOException e) { throw new AdminException("STORAGE_ERROR","配置保存失败，请检查数据卷权限"); }
    }
    private static boolean blank(String value) { return value==null || value.isBlank(); }
    private static String required(String value,String message) { if(blank(value)) throw invalid(message); return value.trim(); }
    private static URI uri(String value) { try { return URI.create(value); } catch(IllegalArgumentException e) { throw invalid("地址格式错误"); } }
    private static AdminException invalid(String message) { return new AdminException("INVALID_CONFIGURATION",message); }
    public record ModelView(String baseUrl,String modelId,String apiKeySuffix,boolean configured) {}
    public record NotificationView(String method,String recipient,SmtpView smtp) {}
    public record SmtpView(String host,int port,String from,String username,String security,boolean passwordConfigured,boolean configured) {}
    public record StoredSmtp(String host,int port,String from,String username,String password,String security) {}
    public record RepositoriesView(List<String> repositories) {}
    public record GithubView(boolean tokenConfigured,String tokenSuffix,boolean secretConfigured) {}
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown=true)
    public record Stored(String baseUrl,String modelId,String apiKey,String method,String recipient,StoredSmtp smtp,List<String> repositories,String githubToken,String webhookSecret) {}
}
