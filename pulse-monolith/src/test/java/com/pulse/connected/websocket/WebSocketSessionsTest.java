package com.pulse.connected.websocket;

import org.junit.jupiter.api.Test;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WebSocketSessionsTest {

    private final WebSocketSessions sessions = new WebSocketSessions();
    private final WebSocketHandler delegate = mock(WebSocketHandler.class);
    private final WebSocketHandler decorated = sessions.decorate(delegate);
    private final WebSocketSession session = mock(WebSocketSession.class);

    @Test
    void closesARegisteredSessionWithTheGivenStatus() throws Exception {
        when(session.getId()).thenReturn("s1");
        decorated.afterConnectionEstablished(session);

        CloseStatus status = new CloseStatus(4001, "Access token expired");

        assertThat(sessions.close("s1", status)).isTrue();
        verify(session).close(status);
        verify(delegate).afterConnectionEstablished(session);
    }

    @Test
    void doesNotCloseAnUnknownSession() {
        assertThat(sessions.close("nope", CloseStatus.NORMAL)).isFalse();
    }

    @Test
    void forgetsASessionOnceItIsClosed() throws Exception {
        when(session.getId()).thenReturn("s1");
        decorated.afterConnectionEstablished(session);
        decorated.afterConnectionClosed(session, CloseStatus.NORMAL);

        assertThat(sessions.close("s1", CloseStatus.NORMAL)).isFalse();
    }
}
