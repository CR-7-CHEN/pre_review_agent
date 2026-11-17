package dev.prreview.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.prreview.admin.ModelSettings;
import dev.prreview.tools.ReviewTools;
import dev.prreview.workspace.SafeFiles;
import io.agentscope.core.state.InMemoryAgentStateStore;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.*;
import static org.assertj.core.api.Assertions.*;

class OpenAiIntegrationTest {
    @TempDir Path dir;
    @Test void realSdkUsesCustomEndpointAndFreshConfigurationOnEachReview()throws Exception {
        List<String> endpoints=new ArrayList<>();
        var mapper=new ObjectMapper();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{
            endpoints.add(exchange.getRequestURI().getPath());
            assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isEqualTo("Bearer fixture-only-key");
            var request=mapper.readTree(exchange.getRequestBody());
            assertThat(request.path("model").asText()).isEqualTo("fixture-model");
            assertThat(request.path("stream").asBoolean()).isFalse();
            assertThat(request.path("tools")).hasSize(5);
            String content="{\"lineFindings\":[],\"prFindings\":[]}";
            byte[] body=mapper.writeValueAsBytes(Map.of("id","fixture","object","chat.completion","model","fixture-model","created",1,
                "choices",List.of(Map.of("index",0,"finish_reason","stop","message",Map.of("role","assistant","content",content))),
                "usage",Map.of("prompt_tokens",1,"completion_tokens",1,"total_tokens",2)));
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(200,body.length);exchange.getResponseBody().write(body);exchange.close();
        });
        server.start();
        try {
            var runner=new ModelReview(mapper);
            var tools=new ReviewTools(new SafeFiles(dir,4000,10),Map.of(),List.of(),List.of(),4000);
            for(String path:List.of("/v1","/custom/v4")){
                var settings=new ModelSettings("http://127.0.0.1:"+server.getAddress().getPort()+path,"fixture-model","fixture-only-key");
                var result=runner.run(ModelReview.model(settings),tools,dir,"规则","owner/repo#1",List.of(),3,
                    Duration.ofSeconds(5),new AtomicInteger(),new InMemoryAgentStateStore());
                assertThat(result.lineFindings()).isEmpty();
            }
            assertThat(endpoints).containsExactly("/v1/chat/completions","/custom/v4/chat/completions");
        } finally {server.stop(0);}
    }
}
