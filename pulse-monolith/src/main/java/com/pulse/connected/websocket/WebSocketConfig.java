package com.pulse.connected.websocket;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketTransportRegistration;

@Configuration
@EnableWebSocketMessageBroker
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer, DisposableBean {

    private static final long HEARTBEAT_MS = 10_000;

    private final StompAuthChannelInterceptor authInterceptor;

    private final WebSocketSessions webSocketSessions;

    // Its own thread, so no slow job on a shared scheduler can hold the heartbeats up. Not a bean:
    // a second TaskScheduler bean would change which one Spring picks for the @Scheduled jobs.
    private final ThreadPoolTaskScheduler heartbeats = new ThreadPoolTaskScheduler();

    WebSocketConfig(StompAuthChannelInterceptor authInterceptor, WebSocketSessions webSocketSessions) {
        this.authInterceptor = authInterceptor;
        this.webSocketSessions = webSocketSessions;
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry config) {
        heartbeats.setThreadNamePrefix("ws-heartbeat-");
        heartbeats.initialize();
        // Proxies close a connection that carries nothing (nginx after 60 s), and heartbeats let the
        // browser notice a dead one. None are asked of the browser (the 0): it slows timers in
        // hidden tabs to about one a minute, so the server would drop those tabs.
        config.enableSimpleBroker("/topic")
                .setTaskScheduler(heartbeats)
                .setHeartbeatValue(new long[] {HEARTBEAT_MS, 0});
        config.setApplicationDestinationPrefixes("/app");
        // Messages to clients go through a thread pool, so without this a session can receive
        // them out of order; the dashboard keeps the last update, so order matters.
        config.setPreservePublishOrder(true);
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        // Auth is token-based at the STOMP level (no cookies), so cross-origin handshakes
        // cannot ride on a victim's session.
        registry.addEndpoint("/ws-pulse")
                .setAllowedOriginPatterns("*")
                .withSockJS();
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(authInterceptor);
    }

    @Override
    public void configureWebSocketTransport(WebSocketTransportRegistration registration) {
        registration.addDecoratorFactory(webSocketSessions);
    }

    @Override
    public void destroy() {
        heartbeats.shutdown();
    }
}
