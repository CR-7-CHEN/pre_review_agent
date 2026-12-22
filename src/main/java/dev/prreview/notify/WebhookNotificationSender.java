package dev.prreview.notify;

import dev.prreview.outbound.OutboundGuard;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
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
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final int DEFAULT_MAX_ATTEMPTS = 3;
    private static final long DEFAULT_INITIAL_BACKOFF_MS = 2000L;

    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private final OkHttpClient client;
    private final Clock clock;
    private final Supplier<String> idGenerator;
    private final int maxAttempts;
    private final long initialBackoffMs;
    private final Sleeper sleeper;

    public WebhookNotificationSender() { this(OutboundGuard.UNRESTRICTED); }

    public WebhookNotificationSender(OutboundGuard outbound) {
        this(outbound.apply(defaultClientBuilder()).build(), Clock.systemUTC(),
            () -> "msg_" + UUID.randomUUID().toString().replace("-", ""),
            DEFAULT_REQUEST_TIMEOUT, DEFAULT_MAX_ATTEMPTS, DEFAULT_INITIAL_BACKOFF_MS, Thread::sleep);
    }

    WebhookNotificationSender(OkHttpClient client, Clock clock, Supplier<String> idGenerator) {
        this(client, clock, idGenerator, DEFAULT_REQUEST_TIMEOUT, DEFAULT_MAX_ATTEMPTS, DEFAULT_INITIAL_BACKOFF_MS, Thread::sleep);
    }

    WebhookNotificationSender(OkHttpClient client, Clock clock, Supplier<String> idGenerator,
                              Duration requestTimeout, int maxAttempts, long initialBackoffMs, Sleeper sleeper) {
        this.client = client.newBuilder()
            .readTimeout(requestTimeout)
            .writeTimeout(requestTimeout)
            .callTimeout(requestTimeout)
            .build();
        this.clock = clock;
        this.idGenerator = idGenerator;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.initialBackoffMs = Math.max(0L, initialBackoffMs);
        this.sleeper = sleeper;
    }

    static OkHttpClient.Builder defaultClientBuilder() {
        return new OkHttpClient.Builder()
            .connectTimeout(DEFAULT_CONNECT_TIMEOUT)
            .readTimeout(DEFAULT_REQUEST_TIMEOUT)
            .writeTimeout(DEFAULT_REQUEST_TIMEOUT)
            .callTimeout(DEFAULT_REQUEST_TIMEOUT)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .fastFallback(true);
    }

    public void send(WebhookNotificationSettings settings, String jsonPayload) {
        if (settings == null || !settings.enabled()) return;
        if (settings.url() == null || settings.url().isBlank()) {
            throw new NotificationException("Webhook 通知配置不完整：缺少接收地址");
        }
        HttpUrl target = HttpUrl.parse(settings.url().trim());
        if (target == null) {
            throw new NotificationException("Webhook 地址格式错误");
        }
        String body = jsonPayload == null ? "{}" : jsonPayload;
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        String webhookId = settings.authType() == WebhookNotificationSettings.AuthType.STANDARD_WEBHOOKS
            ? idGenerator.get() : null;

        long backoffMs = initialBackoffMs;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            Request.Builder req = new Request.Builder()
                .url(target)
                .header("User-Agent", "pr-review-agent")
                .post(RequestBody.create(bodyBytes, JSON));
            applyAuth(req, settings, body, webhookId);
            NotificationException retryable = null;
            try (Response response = client.newCall(req.build()).execute()) {
                int status = response.code();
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
            } catch (IOException e) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new NotificationException("Webhook 请求被中止");
                }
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

    private void applyAuth(Request.Builder req, WebhookNotificationSettings settings, String rawBody, String webhookId) {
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
            if (current instanceof SocketTimeoutException
                    || current instanceof InterruptedIOException
                    || current instanceof HttpTimeoutException
                    || current instanceof TimeoutException) {
                return true;
            }
        }
        return false;
    }
}
