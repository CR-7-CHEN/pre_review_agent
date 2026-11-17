package dev.prreview.notify;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class FeishuTransportTest {
    @Test void signsRealOutboundJsonWithoutSendingTheSecret() throws Exception {
        var local=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var request=new AtomicReference<String>();
        local.createContext("/hook",exchange->{
            request.set(new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));
            byte[] data="{\"code\":0}".getBytes(StandardCharsets.UTF_8); exchange.sendResponseHeaders(200,data.length);
            try(var out=exchange.getResponseBody()) { out.write(data); }
        });
        local.start();
        try {
            var signing=UUID.randomUUID().toString(); var mapper=new ObjectMapper();
            new NotificationService(mapper,org.mockito.Mockito.mock(dev.prreview.admin.SettingsService.class)).send(
                new NotificationSettings(NotificationSettings.Method.FEISHU,"http://127.0.0.1:"+local.getAddress().getPort()+"/hook",signing,""),
                "评审完成","第一条意见\n第二条意见");
            var payload=mapper.readTree(request.get()); assertFalse(request.get().contains(signing));
            assertTrue(payload.path("content").path("text").asText().contains("第一条意见\n第二条意见"));
            var hmac=Mac.getInstance("HmacSHA256"); hmac.init(new SecretKeySpec((payload.get("timestamp").asText()+"\n"+signing).getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
            assertEquals(Base64.getEncoder().encodeToString(hmac.doFinal()),payload.path("sign").asText());
        } finally { local.stop(0); }
    }
}
