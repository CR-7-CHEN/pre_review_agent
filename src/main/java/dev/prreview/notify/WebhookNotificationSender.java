package dev.prreview.notify;

import dev.prreview.admin.BoundedHttp;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

public class WebhookNotificationSender {
    private static final int MAX_RESPONSE_BYTES = 65536;
    private final HttpClient client;
    private final Clock clock;
    private final Supplier<String> idGenerator;

    public WebhookNotificationSender() {
        this(defaultClient(), Clock.systemUTC(), () -> "msg_" + UUID.randomUUID().toString().replace("-", ""));
    }

    WebhookNotificationSender(HttpClient client, Clock clock, Supplier<String> idGenerator) {
        this.client = client;
        this.clock = clock;
        this.idGenerator = idGenerator;
    }

    private static HttpClient defaultClient() {
        return HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    }

    public void send(WebhookNotificationSettings settings, String jsonPayload) {
        if (settings == null || !settings.enabled()) return;
        if (settings.url() == null || settings.url().isBlank()) {
            throw new NotificationException("Webhook 通知配置不完整：缺少接收地址");
        }
        URI target;
        try {
            target = URI.create(settings.url().trim());
        } catch (IllegalArgumentException e) {
            throw new NotificationException("Webhook 地址格式错误");
        }
        String body = jsonPayload == null ? "{}" : jsonPayload;
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        HttpRequest.Builder req = HttpRequest.newBuilder(target)
            .timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/json; charset=utf-8")
            .header("User-Agent", "pr-review-agent")
            .POST(HttpRequest.BodyPublishers.ofByteArray(bodyBytes));
        applyAuth(req, settings, body);
        try {
            HttpResponse<byte[]> response = BoundedHttp.send(client, req.build(), MAX_RESPONSE_BYTES);
            int status = response.statusCode();
            if (status >= 200 && status < 300) return;
            if (status == 401 || status == 403) {
                throw new NotificationException("Webhook 鉴权失败（HTTP " + status + "），请核对密钥或鉴权方式");
            }
            if (status >= 300 && status < 400) {
                throw new NotificationException("Webhook 地址返回重定向（HTTP " + status + "），请填写最终接收地址");
            }
            throw new NotificationException("Webhook 发送失败（HTTP " + status + "）");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new NotificationException("Webhook 请求被中止");
        } catch (IOException e) {
            if (isTimeout(e)) throw new NotificationException("Webhook 请求超时");
            throw new NotificationException("无法连接 Webhook 服务，请核对地址与网络");
        }
    }

    private void applyAuth(HttpRequest.Builder req, WebhookNotificationSettings settings, String rawBody) {
        switch (settings.authType()) {
            case STANDARD_WEBHOOKS -> {
                if (settings.secret().isBlank()) {
                    throw new NotificationException("Webhook 通知配置不完整：缺少 Signing Secret");
                }
                String webhookId = idGenerator.get();
                String timestamp = String.valueOf(clock.instant().getEpochSecond());
                String signature = signStandardWebhook(settings.secret(), webhookId, timestamp, rawBody);
                req.header("webhook-id", webhookId)
                    .header("webhook-timestamp", timestamp)
                    .header("webhook-signature", signature);
            }
            case BEARER -> {
                if (settings.secret().isBlank()) {
                    throw new NotificationException("Webhook 通知配置不完整：缺少 Bearer Token");
                }
                req.header("Authorization", "Bearer " + settings.secret());
            }
            case NONE -> {
            }
        }
    }

    public static String signStandardWebhook(String secret, String webhookId, String timestamp, String rawBody) {
        String encoded = secret.startsWith("whsec_") ? secret.substring(6) : secret;
        byte[] keyBytes;
        try {
            keyBytes = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException e) {
            throw new NotificationException("Standard Webhooks Secret 格式无效");
        }
        if (keyBytes.length == 0) {
            throw new NotificationException("Standard Webhooks Secret 格式无效");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(keyBytes, "HmacSHA256"));
            byte[] toSign = (webhookId + "." + timestamp + "." + rawBody).getBytes(StandardCharsets.UTF_8);
            return "v1," + Base64.getEncoder().encodeToString(mac.doFinal(toSign));
        } catch (GeneralSecurityException e) {
            throw new NotificationException("Webhook 签名计算失败");
        }
    }

    private static boolean isTimeout(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof HttpTimeoutException
                    || current instanceof SocketTimeoutException
                    || current instanceof TimeoutException) {
                return true;
            }
        }
        return false;
    }
}
