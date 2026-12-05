package com.pulse.connected.auth;

import com.pulse.connected.common.FailureThrottle;
import com.pulse.connected.auth.dto.*;
import com.pulse.connected.common.exception.DuplicateResourceException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

    @Mock
    private UserRepository userRepository;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private JwtService jwtService;

    @Mock
    private com.pulse.connected.common.AuditLogService auditLogService;

    @Mock
    private RefreshTokenService refreshTokens;

    @Mock
    private FailureThrottle loginThrottle;

    @InjectMocks
    private AuthService authService;

    private User sampleUser;

    @BeforeEach
    void setUp() {
        sampleUser = User.builder()
                .id(UUID.randomUUID())
                .email("basar@example.com")
                .passwordHash("hashed_pass")
                .fullName("Başar Soytürk")
                .roles(Set.of(Role.OWNER))
                .build();
    }

    @Test
    void register_Success() {
        RegisterRequest request = new RegisterRequest("basar@example.com", "password123", "Başar Soytürk");

        when(userRepository.existsByEmail("basar@example.com")).thenReturn(false);
        when(passwordEncoder.encode("password123")).thenReturn("hashed_pass");
        when(userRepository.save(any(User.class))).thenReturn(sampleUser);
        when(jwtService.generateAccessToken(any(User.class))).thenReturn("mock_access_token");
        when(refreshTokens.issue(any(User.class))).thenReturn("mock_refresh_token");
        when(jwtService.getExpirationMs()).thenReturn(3600000L);

        AuthResponse response = authService.register(request);

        assertThat(response).isNotNull();
        assertThat(response.accessToken()).isEqualTo("mock_access_token");
        assertThat(response.user().email()).isEqualTo("basar@example.com");
        verify(userRepository).save(any(User.class));
    }

    @Test
    void register_DuplicateEmail_ThrowsException() {
        RegisterRequest request = new RegisterRequest("basar@example.com", "password123", "Başar Soytürk");

        when(userRepository.existsByEmail("basar@example.com")).thenReturn(true);

        assertThatThrownBy(() -> authService.register(request))
                .isInstanceOf(DuplicateResourceException.class)
                .hasMessageContaining("Email 'basar@example.com' is already registered");

        verify(userRepository, never()).save(any());
    }

    @Test
    void login_Success() {
        LoginRequest request = new LoginRequest("basar@example.com", "password123");

        when(userRepository.findByEmail("basar@example.com")).thenReturn(Optional.of(sampleUser));
        when(passwordEncoder.matches("password123", "hashed_pass")).thenReturn(true);
        when(jwtService.generateAccessToken(sampleUser)).thenReturn("mock_access_token");
        when(refreshTokens.issue(sampleUser)).thenReturn("mock_refresh_token");

        AuthResponse response = authService.login(request);

        assertThat(response).isNotNull();
        assertThat(response.accessToken()).isEqualTo("mock_access_token");
    }

    /** The check must see the stored form, or a differently cased duplicate reaches the constraint (500). */
    @Test
    void register_DuplicateEmailInOtherCase_ThrowsDuplicate() {
        RegisterRequest request = new RegisterRequest(" Basar@Example.COM ", "password123", "Başar Soytürk");

        when(userRepository.existsByEmail("basar@example.com")).thenReturn(true);

        assertThatThrownBy(() -> authService.register(request))
                .isInstanceOf(DuplicateResourceException.class);
        verify(userRepository, never()).save(any());
    }

    @Test
    void login_EmailInOtherCase_FindsUser() {
        LoginRequest request = new LoginRequest("BASAR@example.com", "password123");

        when(userRepository.findByEmail("basar@example.com")).thenReturn(Optional.of(sampleUser));
        when(passwordEncoder.matches("password123", "hashed_pass")).thenReturn(true);

        assertThat(authService.login(request)).isNotNull();
    }

    /** "I" lowercases to a dotless "ı" under a Turkish default locale unless the locale is fixed. */
    @Test
    void normaliseEmail_IgnoresTurkishDefaultLocale() {
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            assertThat(AuthService.normaliseEmail("INFO@PULSE.DEMO")).isEqualTo("info@pulse.demo");
        } finally {
            Locale.setDefault(previous);
        }
    }

    /** An unknown email still pays for a bcrypt check, so response time doesn't reveal which accounts exist. */
    @Test
    void login_UnknownEmail_StillChecksAPassword() {
        LoginRequest request = new LoginRequest("nobody@example.com", "some_password");
        when(userRepository.findByEmail("nobody@example.com")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> authService.login(request)).isInstanceOf(BadCredentialsException.class);
        verify(passwordEncoder).matches(eq("some_password"), any());
    }

    @Test
    void login_InvalidPassword_ThrowsException() {
        LoginRequest request = new LoginRequest("basar@example.com", "wrong_password");

        when(userRepository.findByEmail("basar@example.com")).thenReturn(Optional.of(sampleUser));
        when(passwordEncoder.matches("wrong_password", "hashed_pass")).thenReturn(false);

        assertThatThrownBy(() -> authService.login(request))
                .isInstanceOf(BadCredentialsException.class)
                .hasMessageContaining("Invalid email or password");
    }
}
