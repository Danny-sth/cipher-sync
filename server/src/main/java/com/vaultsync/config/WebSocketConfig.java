package com.vaultsync.config;

import com.vaultsync.util.TokenValidator;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.messaging.Message;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketTransportRegistration;

import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

import java.security.Principal;
import java.util.Map;

@Slf4j
@Configuration
@EnableWebSocketMessageBroker
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    /**
     * STOMP frame ceiling. The full-state sync response is ONE frame listing every file
     * and tombstone; on a large vault (long encrypted paths) it can pass 4MB, and an
     * oversized frame is dropped SILENTLY — the stale device just never syncs. So the
     * limit is config (prod raises it) instead of a hardcoded 4MB.
     */
    @Value("${vault-sync.ws-message-size-bytes:16777216}")
    private int wsMessageSizeBytes;

    /**
     * Default STOMP heartbeat interval (both directions). Kept short enough for mobile
     * NAT/Wi-Fi gateways that silently drop idle TCP connections after ~30–60s.
     */
    static final long DEFAULT_WS_HEARTBEAT_MS = 15_000L;

    @Value("${vault-sync.ws-session-idle-timeout-ms:600000}")
    private long wsSessionIdleTimeoutMs;

    @Value("${vault-sync.ws-heartbeat-outgoing-ms:${vault-sync.ws-heartbeat-ms:15000}}")
    private long wsHeartbeatOutgoingMs = DEFAULT_WS_HEARTBEAT_MS;

    @Value("${vault-sync.ws-heartbeat-incoming-ms:${vault-sync.ws-heartbeat-ms:15000}}")
    private long wsHeartbeatIncomingMs = DEFAULT_WS_HEARTBEAT_MS;

    /**
     * Configure native WebSocket container buffer sizes.
     * Required for Tomcat 11+ to handle large STOMP messages.
     */
    @Bean
    public ServletServerContainerFactoryBean createWebSocketContainer() {
        ServletServerContainerFactoryBean container = new ServletServerContainerFactoryBean();
        container.setMaxTextMessageBufferSize(wsMessageSizeBytes);
        container.setMaxBinaryMessageBufferSize(wsMessageSizeBytes);
        container.setMaxSessionIdleTimeout(wsSessionIdleTimeoutMs);
        return container;
    }

    @Value("${vault-sync.token}")
    private String authToken;

    /**
     * Dedicated scheduler for STOMP broker heartbeats. Intentionally NOT exposed as a
     * Spring {@link TaskScheduler} bean so {@code @EnableScheduling} tasks (such as the
     * full-vault {@code SyncService.reconcile()} walk) cannot share this pool and starve
     * WebSocket heartbeats.
     */
    private ThreadPoolTaskScheduler heartbeatScheduler;

    synchronized TaskScheduler heartbeatScheduler() {
        if (heartbeatScheduler == null) {
            ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
            scheduler.setPoolSize(2);
            scheduler.setThreadNamePrefix("ws-heartbeat-");
            scheduler.initialize();
            heartbeatScheduler = scheduler;
        }
        return heartbeatScheduler;
    }

    @PreDestroy
    synchronized void shutdownHeartbeatScheduler() {
        if (heartbeatScheduler != null) {
            heartbeatScheduler.shutdown();
            heartbeatScheduler = null;
        }
    }

    long[] heartbeatValue() {
        if (wsHeartbeatOutgoingMs < 0 || wsHeartbeatIncomingMs < 0) {
            throw new IllegalArgumentException(
                    "STOMP heartbeat intervals must be non-negative: outgoing="
                            + wsHeartbeatOutgoingMs + ", incoming=" + wsHeartbeatIncomingMs);
        }
        return new long[] {wsHeartbeatOutgoingMs, wsHeartbeatIncomingMs};
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry config) {
        config.enableSimpleBroker("/topic", "/queue")
              .setHeartbeatValue(heartbeatValue())
              .setTaskScheduler(heartbeatScheduler());
        config.setApplicationDestinationPrefixes("/app");
        config.setUserDestinationPrefix("/user");
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        registry.addEndpoint("/ws")
                .setAllowedOriginPatterns("*")
                .addInterceptors(new ClientAddress());
        registry.addEndpoint("/ws")
                .setAllowedOriginPatterns("*")
                .addInterceptors(new ClientAddress())
                .withSockJS();
    }

    @Override
    public void configureWebSocketTransport(WebSocketTransportRegistration registration) {
        registration.setSendBufferSizeLimit(wsMessageSizeBytes);
        registration.setMessageSizeLimit(wsMessageSizeBytes);
        registration.setSendTimeLimit(120 * 1000);
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(new ChannelInterceptor() {
            @Override
            public Message<?> preSend(Message<?> message, MessageChannel channel) {
                StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);

                if (accessor != null && StompCommand.CONNECT.equals(accessor.getCommand())) {
                    String token = accessor.getFirstNativeHeader("X-Auth-Token");
                    String deviceId = accessor.getFirstNativeHeader("X-Device-Id");

                    if (!TokenValidator.validate(token, authToken)) {
                        Map<String, Object> session = accessor.getSessionAttributes();
                        log.warn("WebSocket auth failed (token) from {}",
                                session == null ? null : session.get(ClientAddress.ATTRIBUTE));
                        throw new SecurityException("Invalid authentication token");
                    }

                    if (deviceId != null && !deviceId.isBlank()) {
                        accessor.setUser(new DevicePrincipal(deviceId));
                    }
                }
                return message;
            }
        });
    }

    /** Keeps the client's address of the handshake: the token comes later, in a STOMP frame that has none. */
    private static final class ClientAddress implements HandshakeInterceptor {
        static final String ATTRIBUTE = "clientAddress";

        @Override
        public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                       WebSocketHandler handler, Map<String, Object> attributes) {
            if (request instanceof ServletServerHttpRequest servlet) {
                attributes.put(ATTRIBUTE, servlet.getServletRequest().getRemoteAddr());
            }
            return true;
        }

        @Override
        public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler handler, Exception exception) {
            // Nothing to undo.
        }
    }

    private record DevicePrincipal(String deviceId) implements Principal {
        @Override
        public String getName() {
            return deviceId;
        }
    }
}
