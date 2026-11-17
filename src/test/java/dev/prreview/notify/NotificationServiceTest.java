package dev.prreview.notify;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class NotificationServiceTest {
    @Test void splitsMultibyteTextInOrderWithoutDroppingLinesOrSurrogates(){
        String text=("P1 src/文件.java:23 检查 🧪\n").repeat(45)+"最后";
        var parts=NotificationService.chunks(text,67);
        assertTrue(parts.size()>1);
        assertEquals(text,String.join("",parts));
        assertTrue(parts.stream().allMatch(p->p.getBytes(StandardCharsets.UTF_8).length<=67 && !p.contains("�")));
    }
    @Test void unconfiguredDoesNotAttemptExternalDelivery() {
        AtomicInteger sent=new AtomicInteger();
        var service=new NotificationService((s,title,text)->sent.incrementAndGet(),(s,title,text)->sent.incrementAndGet());
        service.send(new NotificationSettings(NotificationSettings.Method.NONE,"","",""),"评审完成","内容");
        assertEquals(0,sent.get());
    }
    @Test void legacyGithubMethodIsReadAsUnconfigured() throws Exception {
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
        var legacy=mapper.readValue("{\"method\":\"GITHUB\",\"webhookUrl\":\"\",\"signingSecret\":\"\",\"recipient\":\"\"}",NotificationSettings.class);
        assertEquals(NotificationSettings.Method.NONE,legacy.method());
        assertEquals(List.of("NONE","FEISHU","EMAIL"),Arrays.stream(NotificationSettings.Method.values()).map(Enum::name).toList());
    }
    @Test void notificationIsSequentialAndCompleteForBothChannels(){
        for(var method:List.of(NotificationSettings.Method.FEISHU, NotificationSettings.Method.EMAIL)) {
            var parts=new ArrayList<String>(); String text="第 20 条 P2 问题🧪\n".repeat(11000);
            NotificationService.Sender sender=(s,subject,body)->parts.add(body);
            new NotificationService(sender,sender).send(new NotificationSettings(method,"","",""),"评审结果",text);
            assertTrue(parts.size()>1); assertEquals(text,String.join("",parts));
        }
    }
}
