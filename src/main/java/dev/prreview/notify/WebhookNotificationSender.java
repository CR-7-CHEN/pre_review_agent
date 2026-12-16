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
    private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final int DEFAULT_MAX_ATTEMPTS = 3;
    private static final long DEFAULT_INITIAL_BACKOFF_MS = 2000L;

    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private final HttpClient client;
    private final Clock clock;
    private final Supplier<String> idGenerator;
    private final Duration requestTimeout;
    private final int maxAttempts;
    private final long initialBackoffMs;
    private final Sleeper sleeper;

    public WebhookNotificationSender() {
        this(defaultClient(), Clock.systemUTC(), () -> "msg_" + UUID.randomUUID().toString().replace("-", ""),
            DEFAULT_REQUEST_TIMEOUT, DEFAULT_MAX_ATTEMPTS, DEFAULT_INITIAL_BACKOFF_MS, Thread::sleep);
    }

    WebhookNotificationSender(HttpClient client, Clock clock, Supplier<String> idGenerator) {
        this(client, clock, idGenerator, DEFAULT_REQUEST_TIMEOUT, DEFAULT_MAX_ATTEMPTS, DEFAULT_INITIAL_BACKOFF_MS, Thread::sleep);
    }

    WebhookNotificationSender(HttpClient client, Clock clock, Supplier<String> idGenerator,
                              Duration requestTimeout, int maxAttempts, long initialBackoffMs, Sleeper sleeper) {
        this.client = client;
        this.clock = clock;
        this.idGenerator = idGenerator;
        this.requestTimeout = requestTimeout;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.initialBackoffMs = Math.max(0L, initialBackoffMs);
        this.sleeper = sleeper;
    }

    private static HttpClient defaultClient() {
        return HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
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
        String webhookId = settings.authType() == WebhookNotificationSettings.AuthType.STANDARD_WEBHOOKS
            ? idGenerator.get() : null;

        long backoffMs = initialBackoffMs;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            HttpRequest.Builder req = HttpRequest.newBuilder(target)
                .timeout(requestTimeout)
                .header("Content-Type", "application/json; charset=utf-8")
                .header("User-Agent", "pr-review-agent")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bodyBytes));
            applyAuth(req, settings, body, webhookId);
            NotificationException retryable = null;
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
                NotificationException error = new NotificationException("Webhook 发送失败（HTTP " + status + "）");
                if (status == 429 || status >= 500) {
                    retryable = error;
                } else {
                    throw error;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new NotificationException("Webhook 请求被中止");
            } catch (IOException e) {
                retryable = isTimeout(e)
                    ? new NotificationException("Webhook 请求超时")
                    : new NotificationException("无法连接 Webhook 服务，请核对地址与网络");
            }
            if (attempt >= maxAttempts) throw retryable;
            if (backoffMs > 0) {
                try {
                    sleeper.sleep(backoffMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new NotificationException("Webhook 请求被中止");
                }
                backoffMs *= 2;
            }
        }
    }

    private void applyAuth(HttpRequest.Builder req, WebhookNotificationSettings settings, String rawBody, String webhookId) {
        switch (settings.authType()) {
            case STANDARD_WEBHOOKS -> {
                if (settings.secret().isBlank()) {
                    throw new NotificationException("Webhook 通知配置不完整：缺少 Signing Secret");
                }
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
