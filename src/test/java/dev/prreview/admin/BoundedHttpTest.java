package dev.prreview.admin;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import java.net.*;
import java.net.http.*;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import static org.junit.jupiter.api.Assertions.*;

class BoundedHttpTest {
    @Test void deadlineIncludesResponseBodyAndOversizedBodiesAreCancelled() throws Exception {
        var stalled=new CountDownLatch(1);
        HttpServer local=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        local.createContext("/stall",exchange->{
            exchange.sendResponseHeaders(200,8192);
            try(var out=exchange.getResponseBody()) {
                out.write(1); out.flush();
                try { stalled.await(); } catch(InterruptedException e){ Thread.currentThread().interrupt(); }
            }
        });
        local.createContext("/large",exchange->{
            byte[] body=new byte[65537];
            exchange.sendResponseHeaders(200,body.length);
            try(var out=exchange.getResponseBody()) { out.write(body); }
        });
        local.start();
        try {
            var client=HttpClient.newHttpClient();
            String base="http://127.0.0.1:"+local.getAddress().getPort();
            var large=HttpRequest.newBuilder(URI.create(base+"/large")).timeout(Duration.ofSeconds(2)).GET().build();
            assertThrows(BoundedHttp.TooLarge.class,()->BoundedHttp.send(client,large));
            var stall=HttpRequest.newBuilder(URI.create(base+"/stall")).timeout(Duration.ofMillis(250)).GET().build();
            assertTimeoutPreemptively(Duration.ofSeconds(3),()->assertThrows(HttpTimeoutException.class,()->BoundedHttp.send(client,stall)));
        } finally { stalled.countDown(); local.stop(0); }
    }
}
