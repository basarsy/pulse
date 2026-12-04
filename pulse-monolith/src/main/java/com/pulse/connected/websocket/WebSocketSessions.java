package com.pulse.connected.websocket;

import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.WebSocketHandlerDecorator;
import org.springframework.web.socket.handler.WebSocketHandlerDecoratorFactory;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks the open WebSocket sessions of this replica by id, so a session can be closed from
 * outside the message flow. The id equals the STOMP {@code simpSessionId}.
 */
@Component
class WebSocketSessions implements WebSocketHandlerDecoratorFactory {

    private final Map<String, WebSocketSession> sessions = new ConcurrentHashMap<>();

    @Override
    public WebSocketHandler decorate(WebSocketHandler handler) {
        return new WebSocketHandlerDecorator(handler) {
            @Override
            public void afterConnectionEstablished(WebSocketSession session) throws Exception {
                sessions.put(session.getId(), session);
                super.afterConnectionEstablished(session);
            }

            @Override
            public void afterConnectionClosed(WebSocketSession session, CloseStatus closeStatus) throws Exception {
                sessions.remove(session.getId());
                super.afterConnectionClosed(session, closeStatus);
            }
        };
    }

    /** Closes the session if it is open on this replica; returns whether it was. */
    boolean close(String sessionId, CloseStatus status) {
        WebSocketSession session = sessions.remove(sessionId);
        if (session == null) {
            return false;
        }
        try {
            session.close(status);
        } catch (IOException e) {
            // Already closing or broken: either way the session is going away.
        }
        return true;
    }
}
