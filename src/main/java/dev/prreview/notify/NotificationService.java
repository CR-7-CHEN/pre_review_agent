package dev.prreview.notify;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import dev.prreview.admin.SettingsService;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Service;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;

@Service
public class NotificationService {
    @FunctionalInterface public interface Sender { void send(NotificationSettings settings,String subject,String text); }
    private final Sender feishu;
    private final Sender email;
    private final SettingsService settings;
    @Autowired
    public NotificationService(ObjectMapper mapper,SettingsService settings) {
        this(mapper,settings,NotificationService::mailSender);
    }
    NotificationService(ObjectMapper mapper,SettingsService settings,java.util.function.Function<SmtpSettings,JavaMailSenderImpl> factory) {
        this.settings=settings;
        this.feishu=feishuSender(mapper);
        this.email=emailSender(factory);
    }
    public NotificationService(Sender feishu,Sender email) { this.feishu=feishu; this.email=email;this.settings=null; }
    public void send(NotificationSettings snapshot,String subject,String safeText) {
        if(snapshot.method()==NotificationSettings.Method.NONE) return;
        if(snapshot.method()==NotificationSettings.Method.EMAIL && snapshot.smtp()==null && settings!=null) {
            SmtpSettings smtp;
            try { smtp=settings.smtpSnapshot(); }
            catch(RuntimeException e) { throw new NotificationException("邮件通知配置不完整"); }
            if(smtp==null)throw new NotificationException("邮件通知配置不完整");
            snapshot=new NotificationSettings(snapshot.method(),snapshot.webhookUrl(),snapshot.signingSecret(),snapshot.recipient(),smtp);
        }
        var parts=chunks(safeText,snapshot.method()==NotificationSettings.Method.FEISHU?2800:64000);
        Sender sender=snapshot.method()==NotificationSettings.Method.FEISHU?feishu:email;
        for(int i=0;i<parts.size();i++) sender.send(snapshot,subject+" ("+(i+1)+"/"+parts.size()+")",parts.get(i));
    }
    public static List<String> chunks(String text,int maxBytes) {
        if(maxBytes<4) throw new IllegalArgumentException("maxBytes must be >=4");
        List<String> result=new ArrayList<>(); int start=0,bytes=0;
        for(int i=0;i<text.length();) {
            int cp=text.codePointAt(i); int len=new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8).length;
            if(bytes+len>maxBytes) { result.add(text.substring(start,i)); start=i; bytes=0; }
            bytes+=len; i+=Character.charCount(cp);
        }
        if(start<text.length() || result.isEmpty()) result.add(text.substring(start));
        return List.copyOf(result);
    }
    private static Sender feishuSender(ObjectMapper mapper) {
        HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
        return (settings,subject,text)->{
            try {
                Map<String,Object> payload=new LinkedHashMap<>();
                payload.put("msg_type","text");
                payload.put("content",Map.of("text",subject+"\n"+text));
                if(!settings.signingSecret().isEmpty()) {
                    String timestamp=Long.toString(Instant.now().getEpochSecond());
                    Mac mac=Mac.getInstance("HmacSHA256");
                    mac.init(new SecretKeySpec((timestamp+"\n"+settings.signingSecret()).getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
                    payload.put("timestamp",timestamp); payload.put("sign",Base64.getEncoder().encodeToString(mac.doFinal(new byte[0])));
                }
                var request=HttpRequest.newBuilder(URI.create(settings.webhookUrl())).timeout(Duration.ofSeconds(20))
                    .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(payload))).build();
                var response=dev.prreview.admin.BoundedHttp.send(http,request);
                if(response.statusCode()!=200) throw new NotificationException("飞书通知发送失败");
                var result=mapper.readTree(response.body());
                if(result==null || result.path("code").asInt(-1)!=0) throw new NotificationException("飞书通知被拒绝，请核对机器人及签名配置");
            } catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new NotificationException("飞书通知被中止"); }
            catch(NotificationException e) { throw e; }
            catch(Exception e) { throw new NotificationException("飞书通知发送失败，请核对连接与机器人配置"); }
        };
    }
    static JavaMailSenderImpl mailSender(SmtpSettings settings) {
        if(settings==null || settings.host()==null || settings.from()==null || settings.security()==null)
            throw new NotificationException("邮件通知配置不完整");
        JavaMailSenderImpl mail=new JavaMailSenderImpl();
        mail.setHost(settings.host()); mail.setPort(settings.port());
        mail.setUsername(settings.username()); mail.setPassword(settings.password());
        mail.setDefaultEncoding(StandardCharsets.UTF_8.name());
        boolean ssl=settings.security()==SmtpSettings.Security.TLS;
        var props=mail.getJavaMailProperties();
        props.put("mail.from",settings.from());
        props.put("mail.smtp.auth",settings.username()!=null&&!settings.username().isBlank());
        props.put("mail.smtp.ssl.enable",ssl);
        props.put("mail.smtp.ssl.checkserveridentity",true);
        props.put("mail.smtp.starttls.enable",!ssl);
        props.put("mail.smtp.starttls.required",!ssl);
        props.put("mail.smtp.connectiontimeout","10000"); props.put("mail.smtp.timeout","20000"); props.put("mail.smtp.writetimeout","20000");
        return mail;
    }
    private static Sender emailSender(java.util.function.Function<SmtpSettings,JavaMailSenderImpl> factory) {
        return (settings,subject,text)->{
            if(settings.smtp()==null)throw new NotificationException("邮件通知配置不完整");
            try {
                var mail=factory.apply(settings.smtp());
                var message=new SimpleMailMessage(); message.setFrom(settings.smtp().from());
                message.setTo(settings.recipient()); message.setSubject(subject); message.setText(text);
                mail.send(message);
            } catch(Exception e) { throw new NotificationException("邮件通知发送失败，请核对 SMTP 配置"); }
        };
    }
}
