package com.pulse.connected.auth;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class JwtService {

    private static final String TYPE_CLAIM = "type";
    private static final String ACCESS = "ACCESS";

    private final SecretKey key;
    private final long expirationMs;

    public JwtService(
            @Value("${pulse.security.jwt.secret}") String secret,
            @Value("${pulse.security.jwt.expiration-ms}") long expirationMs) {
        this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.expirationMs = expirationMs;
    }

    public String generateAccessToken(User user) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("email", user.getEmail());
        claims.put("fullName", user.getFullName());
        claims.put("roles", user.getRoles().stream().map(Role::name).collect(Collectors.toList()));
        claims.put(TYPE_CLAIM, ACCESS);

        Date now = new Date();
        Date expiryDate = new Date(now.getTime() + expirationMs);

        return Jwts.builder()
                .subject(user.getId().toString())
                .claims(claims)
                .issuedAt(now)
                .expiration(expiryDate)
                .signWith(key)
                .compact();
    }

    /**
     * Returns the user id of a valid, unexpired <em>access</em> token. Empty for tokens of another type,
     * tokens signed with another key, and expired or malformed tokens.
     */
    public Optional<UUID> parseAccessToken(String token) {
        return verifyAccessToken(token).map(AccessToken::userId);
    }

    /** Like {@link #parseAccessToken}, but also returns when the token expires. */
    public Optional<AccessToken> verifyAccessToken(String token) {
        return verify(token, ACCESS);
    }

    public record AccessToken(UUID userId, Instant expiresAt) {
    }

    public long getExpirationMs() {
        return expirationMs;
    }

    private Optional<AccessToken> verify(String token, String expectedType) {
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(key)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            if (!expectedType.equals(claims.get(TYPE_CLAIM, String.class))) {
                return Optional.empty();
            }
            return Optional.of(new AccessToken(UUID.fromString(claims.getSubject()), claims.getExpiration().toInstant()));
        } catch (JwtException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
