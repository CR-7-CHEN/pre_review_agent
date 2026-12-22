package dev.prreview.notify;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import dev.prreview.admin.SettingsService;
import dev.prreview.outbound.OutboundGuard;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Service;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;

@Service
public class NotificationService {
    @FunctionalInterface public interface Sender { void send(NotificationSettings settings,String subject,String text); }
    @FunctionalInterface public interface WebhookSender { void send(WebhookNotificationSettings settings,String jsonPayload); }
    private final Sender email;
    private final WebhookSender webhook;
    private final ObjectMapper mapper;
    private final SettingsService settings;
    @Autowired
    public NotificationService(ObjectMapper mapper,SettingsService settings) {
        this(mapper,settings,smtp->mailSender(smtp,settings.outbound()),new WebhookNotificationSender(settings.outbound())::send);
    }
    NotificationService(ObjectMapper mapper,SettingsService settings,java.util.function.Function<SmtpSettings,JavaMailSenderImpl> factory) {
        this(mapper,settings,factory,new WebhookNotificationSender()::send);
    }
    NotificationService(ObjectMapper mapper,SettingsService settings,java.util.function.Function<SmtpSettings,JavaMailSenderImpl> factory,WebhookSender webhook) {
        this.mapper=mapper;
        this.settings=settings;
        this.email=emailSender(factory);
        this.webhook=webhook;
    }
    public NotificationService(Sender email) { this(email,new WebhookNotificationSender()::send,new ObjectMapper()); }
    public NotificationService(Sender email,WebhookSender webhook) { this(email,webhook,new ObjectMapper()); }
    private NotificationService(Sender email,WebhookSender webhook,ObjectMapper mapper) {
        this.email=email;this.webhook=webhook;this.mapper=mapper;this.settings=null;
    }
    public void send(NotificationSettings snapshot,String subject,String safeText) {
        if(snapshot.method()==NotificationSettings.Method.NONE) return;
        if(snapshot.method()==NotificationSettings.Method.EMAIL && snapshot.smtp()==null && settings!=null) {
            SmtpSettings smtp;
            try { smtp=settings.smtpSnapshot(); }
            catch(RuntimeException e) { throw new NotificationException("邮件通知配置不完整"); }
            if(smtp==null)throw new NotificationException("邮件通知配置不完整");
            snapshot=new NotificationSettings(snapshot.method(),snapshot.recipient(),smtp);
        }
        var parts=chunks(safeText,64000);
        for(int i=0;i<parts.size();i++) email.send(snapshot,subject+" ("+(i+1)+"/"+parts.size()+")",parts.get(i));
    }
    public void sendWebhook(WebhookNotificationSettings snapshot,String jsonPayload) {
        if(snapshot==null || !snapshot.enabled()) return;
        webhook.send(snapshot,jsonPayload);
    }
    public void sendWebhookTest(WebhookNotificationSettings snapshot) {
        if(snapshot==null) throw new NotificationException("Webhook 通知配置不完整");
        String payload;
        try { payload=mapper.writeValueAsString(WebhookNotificationPayload.testPayload()); }
        catch(Exception e) { throw new NotificationException("测试 Webhook 载荷序列化失败"); }
        webhook.send(snapshot,payload);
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
    static JavaMailSenderImpl mailSender(SmtpSettings settings) { return mailSender(settings,OutboundGuard.UNRESTRICTED); }
    static JavaMailSenderImpl mailSender(SmtpSettings settings,OutboundGuard outbound) {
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
        if(outbound.restricted()) {
            // 只给普通套接字工厂，隐式 TLS 由邮件库叠加在上面；给它 TLS 工厂时，它会自己新建套接字去连接，绕过地址检查
            props.put("mail.smtp.socketFactory",outbound.sockets());
            // 默认在工厂连接失败后换用自建套接字重试，同样会绕过
            props.put("mail.smtp.socketFactory.fallback","false");
        }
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
