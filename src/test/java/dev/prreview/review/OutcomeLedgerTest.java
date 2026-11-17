package dev.prreview.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.admin.SecretCipher;
import dev.prreview.notify.*;
import dev.prreview.storage.JsonStore;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class OutcomeLedgerTest {
    @TempDir Path dir;
    @Test void persistedOutcomeRecoversHeadRecordAndEncryptedNotificationAfterCrash()throws Exception {
        var mapper=new ObjectMapper();var store=new JsonStore(mapper);
        var policy=new Policy(new MockEnvironment().withProperty("APP_DATA_DIR",dir.toString()).withProperty("GITHUB_TOKEN","fixture")
            .withProperty("GITHUB_WEBHOOK_SECRET","fixture"));
        var archive=new Archive(policy,mapper);
        var cipher=new SecretCipher(Base64.getEncoder().encodeToString(new byte[32]));
        var notification=new NotificationSettings(NotificationSettings.Method.FEISHU,"https://fixture.invalid/secret-url","fixture-signing-secret","");
        List<String> messages=new ArrayList<>();
        var service=new NotificationService((n,s,t)->{assertThat(n).isEqualTo(notification);messages.add(t);},(n,s,t)->{});
        var session=new Archive.Session();session.head="a".repeat(40);session.summaryId=10L;
        var pull=new Pull("owner/repo",3,session.head);
        var record=new Archive.Record(UUID.randomUUID().toString(),pull.repository(),3,pull.head(),"SUCCESS","2026-11-16T12:00:00Z",1,1,0,"",List.of(),List.of());
        var entry=new OutcomeLedger.Entry(pull,session,record,cipher.encrypt(mapper.writeValueAsString(notification),"notification:"+record.id()),"评审完成",null,cipher.encrypt("未发现不符合项","notification-text:"+record.id()));
        store.write(dir.resolve("outbox").resolve(record.id()+".json"),entry);
        assertThat(Files.readString(dir.resolve("outbox").resolve(record.id()+".json"))).doesNotContain(notification.webhookUrl(),notification.signingSecret());
        var restarted=new OutcomeLedger(dir,cipher,store,archive,service,mapper);
        restarted.recover();
        assertThat(messages).containsExactly("未发现不符合项");
        assertThat(archive.load(pull).head).isEqualTo(pull.head());
        assertThat(archive.record(record.id())).isPresent();
        restarted.recover();assertThat(messages).hasSize(1);
    }
    @Test void undeliveredNotificationIsNotedWithoutTurningASuccessfulReviewIntoAFailure()throws Exception {
        var mapper=new ObjectMapper();var store=new JsonStore(mapper);
        var policy=new Policy(new MockEnvironment().withProperty("APP_DATA_DIR",dir.toString()).withProperty("GITHUB_TOKEN","fixture")
            .withProperty("GITHUB_WEBHOOK_SECRET","fixture"));
        var archive=new Archive(policy,mapper);
        var cipher=new SecretCipher(Base64.getEncoder().encodeToString(new byte[32]));
        var notification=new NotificationSettings(NotificationSettings.Method.EMAIL,"","","a@example.invalid");
        var service=new NotificationService((n,s,t)->{},(n,s,t)->{throw new NotificationException("邮件通知发送失败，请核对 SMTP 配置");});
        var ledger=new OutcomeLedger(dir,cipher,store,archive,service,mapper);
        var pull=new Pull("owner/repo",3,"a".repeat(40));
        var ok=new Archive.Record(UUID.randomUUID().toString(),pull.repository(),3,pull.head(),"SUCCESS","2026-11-16T12:00:00Z",1,1,2,"",List.of(),List.of());
        ledger.commit(pull,null,ok,notification,"评审完成","正文");
        assertThat(archive.record(ok.id())).get().satisfies(r->{
            assertThat(r.status()).isEqualTo("SUCCESS");assertThat(r.findingCount()).isEqualTo(2);
            assertThat(r.failure()).isEqualTo("通知未送达：邮件通知发送失败，请核对 SMTP 配置");
        });
        var failed=new Archive.Record(UUID.randomUUID().toString(),pull.repository(),3,pull.head(),"FAILED","2026-11-16T12:01:00Z",1,1,0,"模型请求失败",List.of(),List.of());
        ledger.commit(pull,null,failed,notification,"评审失败","正文");
        assertThat(archive.record(failed.id())).get().satisfies(r->{
            assertThat(r.status()).isEqualTo("FAILED");
            assertThat(r.failure()).isEqualTo("模型请求失败；通知未送达：邮件通知发送失败，请核对 SMTP 配置");
        });
        assertThat(dir.resolve("outbox")).isEmptyDirectory();
    }
    @Test void pendingNotificationTextIsEncryptedOnDiskAndLegacyPlainEntriesStillDeliver()throws Exception {
        var mapper=new ObjectMapper();var store=new JsonStore(mapper);
        var policy=new Policy(new MockEnvironment().withProperty("APP_DATA_DIR",dir.toString()).withProperty("GITHUB_TOKEN","fixture")
            .withProperty("GITHUB_WEBHOOK_SECRET","fixture"));
        var archive=new Archive(policy,mapper);
        var cipher=new SecretCipher(Base64.getEncoder().encodeToString(new byte[32]));
        var notification=new NotificationSettings(NotificationSettings.Method.EMAIL,"","","a@example.invalid");
        var pull=new Pull("owner/repo",3,"a".repeat(40));
        var record=new Archive.Record(UUID.randomUUID().toString(),pull.repository(),3,pull.head(),"SUCCESS","2026-11-16T12:00:00Z",1,1,1,"",List.of(),List.of());
        String text="建议：把 String token = load(); 改成从配置读取";
        Path pending=dir.resolve("outbox").resolve(record.id()+".json");
        List<String> onDisk=new ArrayList<>(),messages=new ArrayList<>();
        var service=new NotificationService((n,s,t)->{},(n,s,t)->{
            try{onDisk.add(Files.readString(pending));}catch(java.io.IOException e){throw new AssertionError(e);}
            messages.add(t);
        });
        new OutcomeLedger(dir,cipher,store,archive,service,mapper).commit(pull,null,record,notification,"评审完成",text);
        assertThat(messages).containsExactly(text);
        assertThat(onDisk).singleElement().satisfies(json->assertThat(json).doesNotContain("String token").doesNotContain("从配置读取"));
        assertThat(pending).doesNotExist();
        var legacy=new OutcomeLedger.Entry(pull,null,record,cipher.encrypt(mapper.writeValueAsString(notification),"notification:"+record.id()),"评审完成","旧版明文通知",null);
        store.write(pending,legacy);
        new OutcomeLedger(dir,cipher,store,archive,service,mapper).recover();
        assertThat(messages).containsExactly(text,"旧版明文通知");
    }
}
