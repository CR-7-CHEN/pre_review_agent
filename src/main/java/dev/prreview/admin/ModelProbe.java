package dev.prreview.admin;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import dev.prreview.outbound.OutboundGuard;

@Service
public class ModelProbe {
    private final ObjectMapper mapper;
    private final HttpClient client;
    public ModelProbe(ObjectMapper mapper) {
        this.mapper=mapper;
        this.client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
    }
    public ProbeResult test(ModelSettings settings) { return test(settings,OutboundGuard.UNRESTRICTED); }
    public ProbeResult test(ModelSettings settings,OutboundGuard outbound) {
        try {
            byte[] body=mapper.writeValueAsBytes(Map.of("model",settings.modelId(),"messages",List.of(Map.of("role","user","content","Reply OK")),"stream",false));
            var request=HttpRequest.newBuilder(URI.create(settings.origin()+settings.endpointPath()))
                .timeout(Duration.ofSeconds(30)).header("Authorization","Bearer "+settings.apiKey())
                .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            var response=HttpSender.of(outbound,client).send(request,65536);
            return classify(response.statusCode(),new String(response.body(),StandardCharsets.UTF_8));
        } catch(HttpTimeoutException e) { return ProbeResult.failure("TIMEOUT","模型连接或响应超时"); }
        catch(BoundedHttp.TooLarge e) { return ProbeResult.failure("INVALID_RESPONSE","服务返回了超大响应，请核对模型地址"); }
        catch(IOException e) { return ProbeResult.failure("CONNECTION_FAILED","模型地址无法连接或 TLS 校验失败"); }
        catch(InterruptedException e) { Thread.currentThread().interrupt(); return ProbeResult.failure("INTERRUPTED","连通测试已中止"); }
        catch(IllegalArgumentException e) { return ProbeResult.failure("INVALID_ADDRESS","模型地址格式错误"); }
    }
    ProbeResult classify(int status,String body) {
        if(status==401 || status==403) return ProbeResult.failure("AUTHENTICATION_FAILED","API Key 无效或没有访问权限");
        if(status==429) return ProbeResult.failure("RATE_LIMITED","供应商限流或额度不足");
        if(status>=500) return ProbeResult.failure("PROVIDER_ERROR","模型供应商服务异常");
        try {
            var json=mapper.readTree(body);
            if(json==null) return ProbeResult.failure("INVALID_RESPONSE","服务响应不符合 Chat Completions 格式");
            String code=json.path("error").path("code").asText("");
            String message=json.path("error").path("message").asText("").toLowerCase(Locale.ROOT);
            if(code.contains("model") || (message.contains("model") && (message.contains("not found") || message.contains("does not exist") || message.contains("invalid"))))
                return ProbeResult.failure("MODEL_NOT_FOUND","模型 ID 不存在或当前账号不可访问");
            if(status==404) return ProbeResult.failure("ENDPOINT_NOT_FOUND","模型接口路径不存在，请核对 base-url");
            if(status>=300) return ProbeResult.failure("REQUEST_REJECTED","供应商拒绝请求，请核对模型配置与兼容性");
            if(!json.path("choices").isArray() || json.path("choices").isEmpty())
                return ProbeResult.failure("INVALID_RESPONSE","服务响应不符合 Chat Completions 格式");
            return ProbeResult.success("模型连接成功");
        } catch(IOException e) {
            return ProbeResult.failure(status==404?"ENDPOINT_NOT_FOUND":"INVALID_RESPONSE",status==404?"模型接口路径不存在，请核对 base-url":"服务响应不符合 Chat Completions 格式");
        }
    }
}
