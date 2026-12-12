package com.tongji.auth.token;

import com.tongji.auth.config.AuthConfiguration;
import com.tongji.auth.config.AuthProperties;
import com.tongji.user.domain.User;
import com.tongji.user.service.UserService;
import com.tongji.auth.api.dto.TokenRefreshRequest;
import com.tongji.auth.service.AuthService;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import static org.mockito.Mockito.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.nio.charset.StandardCharsets;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;

import static org.assertj.core.api.Assertions.assertThat;

class JwtServiceTest {

    private JwtService jwtService;

    private static ByteArrayResource pem(String type, byte[] bytes) {
        String text = "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder().encodeToString(bytes)
                + "\n-----END " + type + "-----\n";
        return new ByteArrayResource(text.getBytes(StandardCharsets.US_ASCII));
    }

    @BeforeEach
    void setUp() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var keys = generator.generateKeyPair();
        AuthProperties properties = new AuthProperties();
        properties.getJwt().setIssuer("test-issuer");
        properties.getJwt().setPrivateKey(pem("PRIVATE KEY", keys.getPrivate().getEncoded()));
        properties.getJwt().setPublicKey(pem("PUBLIC KEY", keys.getPublic().getEncoded()));
        AuthConfiguration configuration = new AuthConfiguration(properties);
        JwtEncoder encoder = configuration.jwtEncoder();
        JwtDecoder decoder = configuration.jwtDecoder();
        jwtService = new JwtService(encoder, decoder, properties);
    }

    @Test
    void issueTokenPairAndDecode() {
        User user = User.builder()
                .id(123L)
                .nickname("tester")
                .build();

        TokenPair tokenPair = jwtService.issueTokenPair(user);

        assertThat(tokenPair.accessToken()).isNotBlank();
        assertThat(tokenPair.refreshToken()).isNotBlank();
        assertThat(tokenPair.refreshTokenId()).isNotBlank();

        Jwt accessJwt = jwtService.decode(tokenPair.accessToken());
        assertThat(jwtService.extractTokenType(accessJwt)).isEqualTo("access");
        assertThat(jwtService.extractUserId(accessJwt)).isEqualTo(123L);

        Jwt refreshJwt = jwtService.decode(tokenPair.refreshToken());
        assertThat(jwtService.extractTokenType(refreshJwt)).isEqualTo("refresh");
        assertThat(jwtService.extractUserId(refreshJwt)).isEqualTo(123L);
        assertThat(jwtService.extractTokenId(refreshJwt)).isEqualTo(tokenPair.refreshTokenId());
    }
    @Test
    void sequentialRefreshRotatesTheSessionAndLogoutRevokesItsLatestToken() {
        var user = User.builder().id(123L).nickname("reader").build();
        var users = mock(UserService.class);
        when(users.findById(user.getId())).thenReturn(Optional.of(user));
        var sessions = new MemorySessions();
        var service = new AuthService(users, null, null, jwtService, sessions, null, new AuthProperties());
        TokenPair initial = jwtService.issueTokenPair(user);
        sessions.storeToken(user.getId(), initial.refreshTokenId(), Duration.ofDays(7));
        String refresh = initial.refreshToken();
        for (int rotation = 0; rotation < 32; rotation++) {
            String previousId = jwtService.decode(refresh).getId();
            var tokens = service.refresh(new TokenRefreshRequest(refresh));
            var access = jwtService.decode(tokens.accessToken());
            var next = jwtService.decode(tokens.refreshToken());
            assertThat(access.getHeaders().get("alg")).isEqualTo("RS256");
            assertThat(next.getHeaders().get("alg")).isEqualTo("RS256");
            assertThat(Duration.between(access.getIssuedAt(), access.getExpiresAt())).isEqualTo(Duration.ofMinutes(15));
            assertThat(Duration.between(next.getIssuedAt(), next.getExpiresAt())).isEqualTo(Duration.ofDays(7));
            assertThat(sessions.isTokenValid(123L, previousId)).isFalse();
            assertThat(sessions.owners).containsOnlyKeys(next.getId());
            refresh = tokens.refreshToken();
        }
        service.logout(refresh);
        assertThat(sessions.owners).isEmpty();
    }

    // A sequential whitelist fixture. Redis expiry and concurrent consumption are outside this test.
    private static final class MemorySessions implements RefreshTokenStore {
        private final Map<String, Long> owners = new HashMap<>();
        public void storeToken(long userId, String id, Duration ttl) { owners.put(id, userId); }
        public boolean isTokenValid(long userId, String id) { return Long.valueOf(userId).equals(owners.get(id)); }
        public void revokeToken(long userId, String id) { owners.remove(id, userId); }
        public void revokeAll(long userId) { owners.values().removeIf(owner -> owner == userId); }
    }

}
