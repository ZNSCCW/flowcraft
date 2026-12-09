package com.flowcraft;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flowcraft.common.AesGcmCryptoUtil;
import com.flowcraft.config.FlowCraftProperties;
import com.flowcraft.config.JwtTokenProvider;
import com.flowcraft.config.SecurityUser;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class FlowCraftSecurityUnitTest {

    @Test
    void jwtRoundTripAndTamperRejection() {
        FlowCraftProperties props = new FlowCraftProperties();
        props.getJwt().setSecret("UnitTestSecretKeyWithMoreThanThirtyTwoBytes!!");
        props.getJwt().setExpirationSeconds(3600);

        JwtTokenProvider provider = new JwtTokenProvider(props, new ObjectMapper());
        SecurityUser alice = new SecurityUser(42L, "alice", "USER");

        String token = provider.createToken(alice);
        Optional<SecurityUser> parsed = provider.parseToken(token);

        assertThat(parsed).isPresent();
        assertThat(parsed.get().userId()).isEqualTo(42L);
        assertThat(parsed.get().username()).isEqualTo("alice");
        assertThat(parsed.get().role()).isEqualTo("USER");

        // Tampering payload must invalidate signature
        String tampered = token.substring(0, token.length() - 2) + "xx";
        assertThat(provider.parseToken(tampered)).isEmpty();
    }

    @Test
    void jwtExpiredTokenShouldBeRejected() {
        FlowCraftProperties props = new FlowCraftProperties();
        props.getJwt().setSecret("UnitTestSecretKeyWithMoreThanThirtyTwoBytes!!");
        props.getJwt().setExpirationSeconds(-10);

        JwtTokenProvider provider = new JwtTokenProvider(props, new ObjectMapper());
        String expired = provider.createToken(new SecurityUser(7L, "bob", "USER"));

        assertThat(provider.parseToken(expired)).isEmpty();
    }

    @Test
    void aesGcmEncryptDecryptRoundTrip() {
        String keyB64 = Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes());
        String secret = "{\"apiKey\":\"sk-flowcraft-demo-12345\"}";

        String encrypted = AesGcmCryptoUtil.encrypt(secret, keyB64);
        assertThat(encrypted).isNotEqualTo(secret);
        assertThat(AesGcmCryptoUtil.decrypt(encrypted, keyB64)).isEqualTo(secret);
    }
}
