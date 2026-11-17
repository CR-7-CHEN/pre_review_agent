package dev.prreview.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class ModelTransportTest {
    @Test void sendsConfiguredModelAndKeyToConfiguredChatEndpoint(){
        HttpServer local;
        try { local=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0); } catch(Exception e) { throw new AssertionError(e); }
        var body=new AtomicReference<String>(); var auth=new AtomicReference<String>();
        local.createContext("/custom/v2/chat/completions",exchange->{
            auth.set(exchange.getRequestHeaders().getFirst("Authorization")); body.set(new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));
            byte[] data="{\"choices\":[{\"message\":{\"content\":\"OK\"}}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200,data.length); try(var out=exchange.getResponseBody()) { out.write(data); }
        });
        local.start();
        try {
            var key=UUID.randomUUID().toString();
            var settings=new ModelSettings("http://127.0.0.1:"+local.getAddress().getPort()+"/custom/v2","configured-model",key);
            assertTrue(new ModelProbe(new ObjectMapper()).test(settings).ok());
            assertEquals("Bearer "+key,auth.get()); assertTrue(body.get().contains("configured-model")); assertFalse(body.get().contains("max_tokens"));
        } finally { local.stop(0); }
    }
}
