package dev.prreview.outbound;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.admin.*;
import dev.prreview.agent.ModelReview;
import dev.prreview.notify.*;
import dev.prreview.platform.*;
import dev.prreview.review.*;
import io.agentscope.core.message.*;
import io.agentscope.core.model.GenerateOptions;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

import java.net.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

/** 受限空间的每一种出站连接都到不了本机；加入允许名单后能到，说明不是因为别的原因失败。 */
class OutboundGuardTest {
    @TempDir Path dir;
    private ServerSocket listener;
    private final AtomicInteger connections = new AtomicInteger();
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach void listen() throws Exception {
        listener = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Thread accept = new Thread(() -> {
            while (!listener.isClosed()) {
                try (Socket socket = listener.accept()) { connections.incrementAndGet(); } catch (Exception ignored) {}
            }
        });
        accept.setDaemon(true);
        accept.start();
    }
    @AfterEach void close() throws Exception { listener.close(); }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "127.9.9.9", "0.0.0.0", "10.1.2.3", "172.16.0.1", "172.31.255.1", "192.168.1.1", "169.254.169.254",
        "100.100.100.200", "100.64.0.1", "224.0.0.1", "240.0.0.1", "255.255.255.255", "192.0.0.1", "::1", "::", "fe80::1", "fec0::1", "fc00::1",
        "fd12:3456::1", "ff02::1", "::ffff:127.0.0.1", "::ffff:10.0.0.1", "::7f00:1", "64:ff9b::a00:1", "2002:7f00:1::1", "2130706433", "localhost"})
    void internalAddressesAreRejected(String host) { assertThat(OutboundGuard.restricted("").permits(host)).isFalse(); }

    @ParameterizedTest
    @ValueSource(strings = {"8.8.8.8", "172.32.0.1", "172.15.0.1", "100.63.0.1", "100.128.0.1", "192.169.0.1", "192.0.2.1", "2606:4700::1111", "64:ff9b::808:808"})
    void publicAddressesAreAccepted(String host) { assertThat(OutboundGuard.restricted("").permits(host)).isTrue(); }

    @Test void theAllowListMatchesWholeHostNamesOnly() {
        var guard = OutboundGuard.restricted(" Git.Corp.Example , 10.0.0.5,,localhost");
        assertThat(guard.permits("10.0.0.5")).isTrue();
        assertThat(guard.permits("LOCALHOST")).isTrue();
        assertThat(guard.permits("10.0.0.6")).isFalse();
        assertThat(guard.permits("127.0.0.1")).isFalse();
        assertThat(OutboundGuard.UNRESTRICTED.permits("127.0.0.1")).isTrue();
    }

    private interface Attempt { Object run(OutboundGuard guard, String host) throws Exception; }

    private Map<String, Attempt> clients() throws Exception {
        int port = listener.getLocalPort();
        byte[] key = new byte[32];
        String head = "a".repeat(40), base = "b".repeat(40);
        var policy = new Policy(new MockEnvironment().withProperty("APP_DATA_DIR", dir.resolve("policy").toString()));
        Map<String, Attempt> clients = new LinkedHashMap<>();
        clients.put("模型测试", (guard, host) -> new ModelProbe(mapper).test(new ModelSettings("https://" + host + ":" + port, "m", "k"), guard).ok());
        clients.put("模型评审", (guard, host) -> ModelReview.model(new ModelSettings("https://" + host + ":" + port, "m", "k"), guard)
            .stream(List.of(Msg.builder().role(MsgRole.USER).textContent("hi").build()), List.of(), GenerateOptions.builder().build())
            .blockLast(Duration.ofSeconds(20)));
        clients.put("GitLab 接口", (guard, host) -> {
            var settings = settings(guard, host, port, key);
            return GitLabClient.forSpace(mapper, settings, 2).info(new Pull(Platform.GITLAB, "g/p", 1, head, "https://" + host + ":" + port));
        });
        clients.put("GitLab 连接", (guard, host) -> {
            var result = new PlatformOnboarding(settings(guard, host, port, key), mapper).testGitlab(null);
            if (!result.ok()) throw new IllegalStateException(result.message());
            return result;
        });
        clients.put("代码检出", (guard, host) -> new RepoCheckout(policy, new Pull(Platform.GITLAB, "g/p", 1, head, "https://" + host + ":" + port),
            base, "main", "token", "https://" + host + ":" + port, guard));
        clients.put("通知 Webhook", (guard, host) -> {
            new WebhookNotificationSender(guard).send(new WebhookNotificationSettings(true, "https://" + host + ":" + port + "/x",
                WebhookNotificationSettings.AuthType.NONE, "", false), "{}");
            return null;
        });
        for (var security : SmtpSettings.Security.values()) clients.put("邮件 " + security, (guard, host) -> {
            new NotificationService(mapper, settings(guard, host, port, key)).send(new NotificationSettings(NotificationSettings.Method.EMAIL,
                "to@example.com", new SmtpSettings(host, port, "from@example.com", "", "", security)), "s", "t");
            return null;
        });
        return clients;
    }

    /** 直接构造已保存的配置，绕过保存时的检查，验证连接时仍会拦住。 */
    private SettingsService settings(OutboundGuard guard, String host, int port, byte[] key) {
        var cipher = new SecretCipher(Base64.getEncoder().encodeToString(key)).forSpace(2);
        var service = org.mockito.Mockito.mock(SettingsService.class);
        org.mockito.Mockito.when(service.outbound()).thenReturn(guard);
        var connection = new SettingsService.GitlabConnection("https://" + host + ":" + port, "token", "");
        org.mockito.Mockito.when(service.gitlabConnection()).thenReturn(connection);
        org.mockito.Mockito.when(service.resolveGitlabConnection(null)).thenReturn(connection);
        return service;
    }

    @Test void noClientOfARestrictedSpaceReachesThisMachine() throws Exception {
        for (String host : List.of("127.0.0.1", "localhost")) {
            for (var client : clients().entrySet()) {
                connections.set(0);
                Object outcome = null;
                try { outcome = client.getValue().run(OutboundGuard.restricted(""), host); } catch (Exception expected) { }
                assertThat(outcome).as(client.getKey()).isIn(null, false);
                Thread.sleep(50);
                assertThat(connections).as(client.getKey() + " " + host).hasValue(0);
            }
        }
    }

    @Test void everyClientReachesAnAllowedHost() throws Exception {
        for (var client : clients().entrySet()) {
            connections.set(0);
            try { client.getValue().run(OutboundGuard.restricted("127.0.0.1"), "127.0.0.1"); } catch (Exception expected) { }
            for (int i = 0; i < 40 && connections.get() == 0; i++) Thread.sleep(50);
            assertThat(connections.get()).as(client.getKey()).isPositive();
        }
    }

    @Test void savingAnInternalAddressIsRefusedWithAnExplanation() {
        var cipher = new SecretCipher(Base64.getEncoder().encodeToString(new byte[32]));
        var settings = SettingsService.forSpace(dir, cipher, mapper, null, OutboundGuard.restricted(""));
        for (Runnable save : List.<Runnable>of(
            () -> settings.saveModel(new ModelInput("https://169.254.169.254/v1", "m", "key-123456")),
            () -> settings.saveGitlab(new GitlabInput("https://10.0.0.8", "token-123456", "secret-123456")),
            () -> settings.resolveGitlabConnection(new GitlabInput("https://[::1]", "token-123456", "")),
            () -> settings.saveNotification(new NotificationInput("EMAIL", "to@example.com",
                new SmtpInput("192.168.1.9", 587, "from@example.com", "", "", "STARTTLS", false))),
            () -> settings.saveWebhookNotification(new WebhookNotificationInput(true, "https://localhost/x", "NONE", "", false, false)))) {
            assertThatThrownBy(save::run).isInstanceOf(AdminException.class).hasMessageContaining("本机或内网");
        }
        assertThat(settings.modelView().configured()).isFalse();
        assertThat(settings.gitlabUrl()).isEqualTo("https://gitlab.com");
    }
}
