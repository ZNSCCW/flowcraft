package com.flowcraft.config;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

@Component
public class JwtTokenProvider {

    private static final String HMAC_ALG = "HmacSHA256";
    private static final String HEADER_B64 = Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));

    private final FlowCraftProperties properties;
    private final ObjectMapper objectMapper;

    public JwtTokenProvider(FlowCraftProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    public String createToken(SecurityUser user) {
        long now = Instant.now().getEpochSecond();
        long exp = now + properties.getJwt().getExpirationSeconds();

        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("sub", String.valueOf(user.userId()));
        claims.put("usr", user.username());
        claims.put("role", user.role());
        claims.put("iat", now);
        claims.put("exp", exp);

        try {
            byte[] payloadBytes = objectMapper.writeValueAsBytes(claims);
            String payloadB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(payloadBytes);
            String signingInput = HEADER_B64 + "." + payloadB64;
            String signatureB64 = sign(signingInput);
            return signingInput + "." + signatureB64;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to generate JWT", ex);
        }
    }

    public Optional<SecurityUser> parseToken(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            return Optional.empty();
        }
        try {
            String signingInput = parts[0] + "." + parts[1];
            String expectedSig = sign(signingInput);
            if (!MessageDigest.isEqual(
                    expectedSig.getBytes(StandardCharsets.UTF_8),
                    parts[2].getBytes(StandardCharsets.UTF_8))) {
                return Optional.empty();
            }

            byte[] payloadBytes = Base64.getUrlDecoder().decode(parts[1]);
            Map<String, Object> claims = objectMapper.readValue(payloadBytes, new TypeReference<>() {});
            Object expObj = claims.get("exp");
            if (!(expObj instanceof Number expNum)) {
                return Optional.empty();
            }
            if (Instant.now().getEpochSecond() >= expNum.longValue()) {
                return Optional.empty();
            }

            Long userId = Long.parseLong(String.valueOf(claims.get("sub")));
            String username = String.valueOf(claims.get("usr"));
            String role = String.valueOf(claims.getOrDefault("role", "USER"));
            return Optional.of(new SecurityUser(userId, username, role));
        } catch (Exception ex) {
            return Optional.empty();
        }
    }

    private String sign(String signingInput) throws Exception {
        String secret = properties.getJwt().getSecret();
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("JWT secret must be at least 32 bytes");
        }
        Mac mac = Mac.getInstance(HMAC_ALG);
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALG));
        byte[] sig = mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(sig);
    }
}
