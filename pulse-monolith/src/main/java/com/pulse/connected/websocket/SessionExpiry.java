package com.pulse.connected.websocket;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Closes a STOMP session when the access token it connected with expires; the token is only
 * checked at CONNECT, so without this a session would outlive it indefinitely.
 * <p>
 * Deliberately not a {@code @Scheduled} sweep: sessions live on one replica, whereas every
 * {@code @Scheduled} job in this project holds a cluster-wide lock and so would run on a single
 * replica only. Each replica instead schedules a one-off close per session it holds, on the
 * broker's own task scheduler.
 */
@Component
class SessionExpiry {

    static final CloseStatus TOKEN_EXPIRED = new CloseStatus(4001, "Access token expired");

    private final WebSocketSessions sessions;
    private final TaskScheduler scheduler;
    private final Map<String, ScheduledFuture<?>> pending = new ConcurrentHashMap<>();

    // @Lazy: the scheduler is defined by the broker configuration, which depends (through
    // WebSocketConfig and the interceptor) on this bean.
    SessionExpiry(WebSocketSessions sessions,
                  @Lazy @Qualifier("messageBrokerTaskScheduler") TaskScheduler scheduler) {
        this.sessions = sessions;
        this.scheduler = scheduler;
    }

    void closeAt(String sessionId, Instant at) {
        AtomicReference<ScheduledFuture<?>> self = new AtomicReference<>();
        ScheduledFuture<?> future = scheduler.schedule(() -> {
            // Only this task's own entry: a newer one for the same session must stay cancellable.
            ScheduledFuture<?> own = self.get();
            if (own != null) {
                pending.remove(sessionId, own);
            }
            sessions.close(sessionId, TOKEN_EXPIRED);
        }, at);
        self.set(future);
        ScheduledFuture<?> previous = pending.put(sessionId, future);
        if (previous != null) {
            previous.cancel(false);
        }
    }

    void cancel(String sessionId) {
        ScheduledFuture<?> future = pending.remove(sessionId);
        if (future != null) {
            future.cancel(false);
        }
    }

    @EventListener
    void onDisconnect(SessionDisconnectEvent event) {
        cancel(event.getSessionId());
    }
}
