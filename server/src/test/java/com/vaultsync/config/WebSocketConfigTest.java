package com.vaultsync.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.AutowiredAnnotationBeanPostProcessor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.annotation.ContextAnnotationAutowireCandidateResolver;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WebSocketConfigTest {

    private static final String SYNC_TOKEN = "sync-token-".repeat(6);

    @TempDir
    static Path root;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry settings) {
        settings.add("server.ssl.enabled", () -> false);
        settings.add("vault-sync.storage-path", () -> root.resolve("vault").toString());
        settings.add("vault-sync.token", () -> SYNC_TOKEN);
        settings.add("vault-sync.mcp-token", () -> "mcp-token-".repeat(6));
        settings.add("spring.datasource.url", () -> "jdbc:h2:file:" + root.resolve("data/metadata"));
    }

    @Value("${local.server.port}")
    int port;

    @Autowired
    SimpleBrokerMessageHandler simpleBroker;

    @Autowired
    ApplicationContext applicationContext;

    @Test
    void defaultsAreMobileSafeAndRejectNegativeValues() {
        WebSocketConfig config = new WebSocketConfig();
        assertThat(config.heartbeatValue()).containsExactly(15_000L, 15_000L);
        assertThat(config.heartbeatValue()[0]).isLessThanOrEqualTo(20_000L);
        assertThat(config.heartbeatValue()[1]).isLessThanOrEqualTo(20_000L);

        ReflectionTestUtils.setField(config, "wsHeartbeatOutgoingMs", 12_000L);
        ReflectionTestUtils.setField(config, "wsHeartbeatIncomingMs", 18_000L);
        assertThat(config.heartbeatValue()).containsExactly(12_000L, 18_000L);

        ReflectionTestUtils.setField(config, "wsHeartbeatOutgoingMs", -1L);
        assertThatThrownBy(config::heartbeatValue).isInstanceOf(IllegalArgumentException.class);

        ReflectionTestUtils.setField(config, "wsHeartbeatOutgoingMs", 15_000L);
        ReflectionTestUtils.setField(config, "wsHeartbeatIncomingMs", -1L);
        assertThatThrownBy(config::heartbeatValue).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void propertyBindingSupportsSharedAndDirectionalOverrides() {
        WebSocketConfig defaults = injectConfig(new MockEnvironment()
                .withProperty("vault-sync.token", SYNC_TOKEN));
        assertThat(defaults.heartbeatValue()).containsExactly(15_000L, 15_000L);

        WebSocketConfig shared = injectConfig(new MockEnvironment()
                .withProperty("vault-sync.token", SYNC_TOKEN)
                .withProperty("vault-sync.ws-heartbeat-ms", "20000"));
        assertThat(shared.heartbeatValue()).containsExactly(20_000L, 20_000L);

        WebSocketConfig overridden = injectConfig(new MockEnvironment()
                .withProperty("vault-sync.token", SYNC_TOKEN)
                .withProperty("vault-sync.ws-heartbeat-ms", "20000")
                .withProperty("vault-sync.ws-heartbeat-outgoing-ms", "12000")
                .withProperty("vault-sync.ws-heartbeat-incoming-ms", "18000"));
        assertThat(overridden.heartbeatValue()).containsExactly(12_000L, 18_000L);
    }

    @Test
    void brokerUsesMobileSafeHeartbeatAndNegotiatesItOverStomp() throws Exception {
        assertThat(simpleBroker.getHeartbeatValue()).containsExactly(15_000L, 15_000L);
        assertThat(simpleBroker.getTaskScheduler()).isNotNull();
        assertThat(applicationContext.getBeansOfType(TaskScheduler.class).values())
                .doesNotContain(simpleBroker.getTaskScheduler());

        String connectedAligned = connectAndReadConnected("15000,15000");
        assertThat(connectedAligned)
                .startsWith("CONNECTED\n")
                .contains("heart-beat:15000,15000");

        String connectedLegacy = connectAndReadConnected("10000,10000");
        assertThat(connectedLegacy)
                .startsWith("CONNECTED\n")
                .contains("heart-beat:15000,15000");
    }

    private String connectAndReadConnected(String clientHeartbeat) throws Exception {
        CompletableFuture<String> connectedFrame = new CompletableFuture<>();
        StringBuilder buffer = new StringBuilder();
        WebSocket ws = HttpClient.newHttpClient()
                .newWebSocketBuilder()
                .buildAsync(URI.create("ws://localhost:" + port + "/ws"), new WebSocket.Listener() {
                    @Override
                    public void onOpen(WebSocket webSocket) {
                        webSocket.request(1);
                    }

                    @Override
                    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                        buffer.append(data);
                        int terminator = buffer.indexOf("\0");
                        if (terminator >= 0) {
                            connectedFrame.complete(buffer.substring(0, terminator));
                        } else {
                            webSocket.request(1);
                        }
                        return CompletableFuture.completedFuture(null);
                    }

                    @Override
                    public void onError(WebSocket webSocket, Throwable error) {
                        connectedFrame.completeExceptionally(error);
                    }
                })
                .get(10, TimeUnit.SECONDS);

        try {
            String frame = "CONNECT\n"
                    + "accept-version:1.2\n"
                    + "heart-beat:" + clientHeartbeat + "\n"
                    + "X-Auth-Token:" + SYNC_TOKEN + "\n"
                    + "X-Device-Id:11111111-2222-4333-8444-555555555555\n\n\0";
            ws.sendText(frame, true).get(10, TimeUnit.SECONDS);
            return connectedFrame.get(10, TimeUnit.SECONDS);
        } finally {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done");
        }
    }

    private static WebSocketConfig injectConfig(MockEnvironment env) {
        DefaultListableBeanFactory beanFactory = new DefaultListableBeanFactory();
        beanFactory.setAutowireCandidateResolver(new ContextAnnotationAutowireCandidateResolver());
        beanFactory.addEmbeddedValueResolver(env::resolveRequiredPlaceholders);
        AutowiredAnnotationBeanPostProcessor processor = new AutowiredAnnotationBeanPostProcessor();
        processor.setBeanFactory(beanFactory);
        WebSocketConfig config = new WebSocketConfig();
        processor.processInjection(config);
        return config;
    }
}
