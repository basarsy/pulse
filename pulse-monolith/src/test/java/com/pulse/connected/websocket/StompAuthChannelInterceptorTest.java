package com.pulse.connected.websocket;

import com.pulse.connected.auth.JwtService;
import com.pulse.connected.auth.Role;
import com.pulse.connected.auth.User;
import com.pulse.connected.auth.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.security.authentication.BadCredentialsException;

import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class StompAuthChannelInterceptorTest {

    private final JwtService jwtService = mock(JwtService.class);
    private final UserRepository userRepository = mock(UserRepository.class);
    private final StompTopicAuthorizer authorizer = mock(StompTopicAuthorizer.class);
    private final SessionExpiry sessionExpiry = mock(SessionExpiry.class);
    private final MessageChannel channel = mock(MessageChannel.class);
    private final StompAuthChannelInterceptor interceptor =
            new StompAuthChannelInterceptor(jwtService, userRepository, authorizer, sessionExpiry);

    private Message<?> connect(String sessionId, String token) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(StompCommand.CONNECT);
        accessor.setSessionId(sessionId);
        accessor.setNativeHeader("Authorization", "Bearer " + token);
        accessor.setLeaveMutable(true);
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }

    @Test
    void connectSchedulesTheSessionCloseAtTokenExpiry() {
        UUID userId = UUID.randomUUID();
        Instant expiresAt = Instant.now().plusSeconds(900);
        User user = User.builder().id(userId).email("a@b.c").passwordHash("x").fullName("A")
                .roles(Set.of(Role.values()[0])).build();
        when(jwtService.verifyAccessToken("good")).thenReturn(Optional.of(new JwtService.AccessToken(userId, expiresAt)));
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        assertThat(interceptor.preSend(connect("s1", "good"), channel)).isNotNull();

        verify(sessionExpiry).closeAt("s1", expiresAt);
    }

    @Test
    void connectWithAnInvalidTokenIsRejectedAndSchedulesNothing() {
        when(jwtService.verifyAccessToken("bad")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> interceptor.preSend(connect("s1", "bad"), channel))
                .isInstanceOf(BadCredentialsException.class);

        verifyNoInteractions(sessionExpiry);
    }
}
