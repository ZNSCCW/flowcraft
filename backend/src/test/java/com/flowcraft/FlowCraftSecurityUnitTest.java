package com.flowcraft;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flowcraft.common.AesGcmCryptoUtil;
import com.flowcraft.config.FlowCraftProperties;
import com.flowcraft.config.JwtAuthenticationFilter;
import com.flowcraft.config.JwtTokenProvider;
import com.flowcraft.config.SecuritySecretGuard;
import com.flowcraft.config.SecurityUser;
import com.flowcraft.config.SseTicketService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Base64;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FlowCraftSecurityUnitTest {

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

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

    @Test
    void sseStreamRequiresShortLivedSingleUseTicketAndRejectsQueryJwt() throws Exception {
        FlowCraftProperties props = new FlowCraftProperties();
        props.getJwt().setSecret("UnitTestSecretKeyWithMoreThanThirtyTwoBytes!!");
        props.getJwt().setExpirationSeconds(3600);
        ObjectMapper objectMapper = new ObjectMapper();
        JwtTokenProvider provider = new JwtTokenProvider(props, objectMapper);
        SseTicketService ticketService = new SseTicketService(null, objectMapper, props);
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(provider, ticketService);

        SecurityUser carol = new SecurityUser(9L, "carol", "USER");
        String jwt = provider.createToken(carol);
        SseTicketService.IssuedTicket ticket = ticketService.issueTicket(carol, 101L);

        // 1) Normal REST endpoint must ignore ?token= and ?ticket=
        MockHttpServletRequest normalReq = new MockHttpServletRequest("GET", "/api/v1/workflows");
        normalReq.setParameter("token", jwt);
        normalReq.setParameter("ticket", ticket.ticket());
        filter.doFilter(normalReq, new MockHttpServletResponse(), new MockFilterChain());
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();

        // 2) SSE stream endpoint must reject long-lived JWT in ?token=
        MockHttpServletRequest queryJwtReq = new MockHttpServletRequest("GET", "/api/v1/executions/101/stream");
        queryJwtReq.setParameter("token", jwt);
        filter.doFilter(queryJwtReq, new MockHttpServletResponse(), new MockFilterChain());
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();

        // 3) SSE stream endpoint accepts valid ?ticket= bound to execution 101
        MockHttpServletRequest sseReq = new MockHttpServletRequest("GET", "/api/v1/executions/101/stream");
        sseReq.setParameter("ticket", ticket.ticket());
        filter.doFilter(sseReq, new MockHttpServletResponse(), new MockFilterChain());
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
        assertThat(((SecurityUser) SecurityContextHolder.getContext().getAuthentication().getPrincipal()).userId())
                .isEqualTo(9L);

        // 4) Replaying the consumed single-use ticket must be rejected
        SecurityContextHolder.clearContext();
        MockHttpServletRequest replayReq = new MockHttpServletRequest("GET", "/api/v1/executions/101/stream");
        replayReq.setParameter("ticket", ticket.ticket());
        filter.doFilter(replayReq, new MockHttpServletResponse(), new MockFilterChain());
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();

        // 5) Ticket bound to execution 101 must be rejected on execution 202
        SseTicketService.IssuedTicket ticketFor101 = ticketService.issueTicket(carol, 101L);
        MockHttpServletRequest wrongExecReq = new MockHttpServletRequest("GET", "/api/v1/executions/202/stream");
        wrongExecReq.setParameter("ticket", ticketFor101.ticket());
        filter.doFilter(wrongExecReq, new MockHttpServletResponse(), new MockFilterChain());
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();

        // 6) Authorization: Bearer header still works directly on SSE stream endpoint
        MockHttpServletRequest bearerSseReq = new MockHttpServletRequest("GET", "/api/v1/executions/101/stream");
        bearerSseReq.addHeader("Authorization", "Bearer " + jwt);
        filter.doFilter(bearerSseReq, new MockHttpServletResponse(), new MockFilterChain());
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
        assertThat(((SecurityUser) SecurityContextHolder.getContext().getAuthentication().getPrincipal()).userId())
                .isEqualTo(9L);
    }

    @Test
    void secretGuardBlocksDefaultSecretsInProdAndAllowsStrongSecrets() {
        FlowCraftProperties weakProps = new FlowCraftProperties();
        weakProps.getJwt().setSecret("FlowCraftDevJwtSecretKeyMustBeAtLeast32BytesLong2026!");
        weakProps.getCredential().setAesKey("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=");

        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod");
        assertThatThrownBy(() -> new SecuritySecretGuard(weakProps, prodEnv).verifySecrets())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Refusing to start");

        FlowCraftProperties strongProps = new FlowCraftProperties();
        strongProps.getJwt().setSecret("ProductionStrongRandomJwtSecretValue2026_99887766!!");
        strongProps.getCredential().setAesKey(
                Base64.getEncoder().encodeToString("prod-aes-256-secret-key-32-bytes".getBytes()));
        new SecuritySecretGuard(strongProps, prodEnv).verifySecrets();
    }
}
