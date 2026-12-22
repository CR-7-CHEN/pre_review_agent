package dev.prreview.notify;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.admin.SettingsService;
import org.junit.jupiter.api.Test;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SmtpSettingsTest {
    SmtpSettings smtp(SmtpSettings.Security security) {
        return new SmtpSettings("smtp.example",587,"sender@example.com","sender",UUID.randomUUID().toString(),security);
    }
    @Test void configuresTlsAndStarttlsWithHostValidationAndOptionalAuthentication() {
        for(var security:SmtpSettings.Security.values()) {
            var settings=smtp(security);
            var mail=NotificationService.mailSender(settings);var props=mail.getJavaMailProperties();
            assertEquals(settings.host(),mail.getHost());assertEquals(settings.port(),mail.getPort());
            assertEquals(settings.username(),mail.getUsername());assertEquals(settings.password(),mail.getPassword());
            assertEquals(security==SmtpSettings.Security.TLS,props.get("mail.smtp.ssl.enable"));
            assertEquals(security==SmtpSettings.Security.STARTTLS,props.get("mail.smtp.starttls.required"));
            assertEquals(true,props.get("mail.smtp.ssl.checkserveridentity"));
            assertEquals(true,props.get("mail.smtp.auth"));
            assertFalse(settings.toString().contains(settings.password()));
        }
        var anonymous=new SmtpSettings("smtp.example",465,"sender@example.com","","",SmtpSettings.Security.TLS);
        assertEquals(false,NotificationService.mailSender(anonymous).getJavaMailProperties().get("mail.smtp.auth"));
    }
    @Test void newSnapshotIsAuthoritativeAndOldOutboxResolvesCurrentSmtpOnceForAllParts() {
        var store=mock(SettingsService.class);var old=smtp(SmtpSettings.Security.STARTTLS);
        var current=smtp(SmtpSettings.Security.TLS);when(store.smtpSnapshot()).thenReturn(current);
        var transports=new ArrayList<SmtpSettings>();var texts=new ArrayList<String>();
        var service=new NotificationService(new ObjectMapper(),store,s->{
            transports.add(s);var mail=mock(JavaMailSenderImpl.class);
            doAnswer(invocation->{SimpleMailMessage message=invocation.getArgument(0);
                assertEquals(s.from(),message.getFrom());assertEquals("receiver@example.com",message.getTo()[0]);
                texts.add(message.getText());return null;}).when(mail).send(any(SimpleMailMessage.class));
            return mail;
        });
        String text="完整建议和代码\n".repeat(14000);
        service.send(new NotificationSettings(NotificationSettings.Method.EMAIL,"receiver@example.com",old),"评审完成",text);
        verifyNoInteractions(store);assertTrue(transports.size()>1);assertTrue(transports.stream().allMatch(old::equals));
        assertEquals(text,String.join("",texts));transports.clear();texts.clear();
        service.send(new NotificationSettings(NotificationSettings.Method.EMAIL,"receiver@example.com"),"评审完成",text);
        verify(store,times(1)).smtpSnapshot();assertTrue(transports.stream().allMatch(current::equals));assertEquals(text,String.join("",texts));
    }
    @Test void missingLegacyConfigurationFailsSafelyButNoneDoesNotReadSettings() {
        var store=mock(SettingsService.class);when(store.outbound()).thenReturn(dev.prreview.outbound.OutboundGuard.UNRESTRICTED);
        var service=new NotificationService(new ObjectMapper(),store);clearInvocations(store);
        service.send(new NotificationSettings(NotificationSettings.Method.NONE,""),"subject","body");verifyNoInteractions(store);
        var error=assertThrows(NotificationException.class,()->service.send(new NotificationSettings(NotificationSettings.Method.EMAIL,"a@example.com"),"subject","body"));
        assertEquals("邮件通知配置不完整",error.getMessage());
    }
    @Test void transportFailureDoesNotDiscloseCredentialsOrProviderDetails() {
        var store=mock(SettingsService.class);var config=smtp(SmtpSettings.Security.TLS);
        var service=new NotificationService(new ObjectMapper(),store,s->{
            var mail=mock(JavaMailSenderImpl.class);
            doThrow(new IllegalStateException("details "+config.password()+" "+config.host())).when(mail).send(any(SimpleMailMessage.class));
            return mail;
        });
        var error=assertThrows(NotificationException.class,()->service.send(new NotificationSettings(NotificationSettings.Method.EMAIL,"a@example.com",config),"subject","body"));
        assertEquals("邮件通知发送失败，请核对 SMTP 配置",error.getMessage());assertNull(error.getCause());
    }
    @Test void oldOutboxWithoutSmtpStillDeserializes() throws Exception {
        var snapshot=new ObjectMapper().readValue("{\"method\":\"EMAIL\",\"webhookUrl\":\"\",\"signingSecret\":\"\",\"recipient\":\"r@example.com\"}",NotificationSettings.class);
        assertNull(snapshot.smtp());
    }
}
