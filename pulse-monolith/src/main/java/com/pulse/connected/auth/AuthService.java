package com.pulse.connected.auth;

import com.pulse.connected.auth.dto.*;
import com.pulse.connected.common.FailureThrottle;
import com.pulse.connected.common.exception.DuplicateResourceException;
import com.pulse.connected.common.exception.ResourceNotFoundException;
import com.pulse.connected.common.exception.ThrottledException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import com.pulse.connected.common.AuditLogService;

@Service
public class AuthService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final AuditLogService auditLogService;
    private final RefreshTokenService refreshTokens;
    private final FailureThrottle loginThrottle;
    private volatile String dummyPasswordHash;

    public AuthService(UserRepository userRepository, PasswordEncoder passwordEncoder, JwtService jwtService,
                       AuditLogService auditLogService, RefreshTokenService refreshTokens,
                       @Qualifier("loginThrottle") FailureThrottle loginThrottle) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.auditLogService = auditLogService;
        this.refreshTokens = refreshTokens;
        this.loginThrottle = loginThrottle;
    }

    @Transactional
    public AuthResponse register(RegisterRequest request) {
        // Emails are stored normalised, so the check must use the same form: otherwise "Foo@x.com"
        // passes it while "foo@x.com" exists, and the unique constraint fails instead.
        String email = normaliseEmail(request.email());
        if (userRepository.existsByEmail(email)) {
            throw new DuplicateResourceException("Email '" + email + "' is already registered");
        }

        // Self-registration always yields an OWNER; privileged roles are never caller-controlled.
        User user = User.builder()
                .email(email)
                .passwordHash(passwordEncoder.encode(request.password()))
                .fullName(request.fullName())
                .roles(new HashSet<>(Set.of(Role.OWNER)))
                .build();

        User savedUser = userRepository.save(user);
        auditLogService.log(savedUser.getId(), "USER_REGISTERED", "User", savedUser.getId().toString(), null);

        return issueTokens(savedUser, refreshTokens.issue(savedUser));
    }

    public AuthResponse login(LoginRequest request) {
        String email = normaliseEmail(request.email());
        // Counted before the password, so a locked account can't be probed with more guesses, and a
        // burst of parallel guesses can't all get in while bcrypt runs.
        loginThrottle.attempt(email).ifPresent(retryAfter -> {
            throw new ThrottledException("Too many failed sign-in attempts. Try again later.", retryAfter);
        });

        User user = userRepository.findByEmail(email).orElse(null);
        // An unknown email is checked against a dummy hash, so it takes as long as a wrong password
        // and the response time doesn't reveal which accounts exist.
        boolean matches = passwordEncoder.matches(request.password(),
                user != null ? user.getPasswordHash() : dummyPasswordHash());
        if (user == null || !matches) {
            throw new BadCredentialsException("Invalid email or password");
        }
        loginThrottle.reset(email);

        auditLogService.log(user.getId(), "USER_LOGIN", "User", user.getId().toString(), null);

        return issueTokens(user, refreshTokens.issue(user));
    }

    /** A hash made by the configured encoder, so checking against it costs the same as a real one. */
    private String dummyPasswordHash() {
        String hash = dummyPasswordHash;
        if (hash == null) {
            hash = passwordEncoder.encode(UUID.randomUUID().toString());
            dummyPasswordHash = hash;
        }
        return hash;
    }

    // Deliberately not @Transactional: rotate runs in its own transaction, so a reuse-triggered revocation commits.
    public AuthResponse refreshToken(RefreshTokenRequest request) {
        RefreshTokenService.Rotation rotation = refreshTokens.rotate(request.refreshToken())
                .orElseThrow(() -> new BadCredentialsException("Invalid or expired refresh token"));

        User user = userRepository.findById(rotation.userId())
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        return issueTokens(user, rotation.refreshToken());
    }

    /** Ends the session the token belongs to. Succeeds for unknown tokens too, so it reveals nothing. */
    public void logout(RefreshTokenRequest request) {
        refreshTokens.revoke(request.refreshToken()).ifPresent(userId ->
                auditLogService.log(userId, "USER_LOGOUT", "User", userId.toString(), null));
    }

    /**
     * The form emails are stored and looked up in. {@code Locale.ROOT}, so a JVM whose default
     * locale is Turkish doesn't lowercase "I" to a dotless "ı".
     */
    public static String normaliseEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    private AuthResponse issueTokens(User user, String refreshToken) {
        return new AuthResponse(
                jwtService.generateAccessToken(user),
                refreshToken,
                "Bearer",
                jwtService.getExpirationMs(),
                mapToUserResponse(user));
    }

    public UserResponse mapToUserResponse(User user) {
        return new UserResponse(
                user.getId(),
                user.getEmail(),
                user.getFullName(),
                user.getRoles(),
                user.getCreatedAt());
    }
}
