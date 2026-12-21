package com.flowcraft.config;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Set;

/**
 * Prevents production/staging deployments from booting with bundled development default secrets.
 */
@Component
public class SecuritySecretGuard {

    private static final Logger log = LoggerFactory.getLogger(SecuritySecretGuard.class);
    private static final String DEV_DEFAULT_JWT = "FlowCraftDevJwtSecretKeyMustBeAtLeast32BytesLong2026!";
    private static final String DEV_DEFAULT_AES = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";
    private static final Set<String> LOCAL_DEV_PROFILES = Set.of("dev", "local", "test");

    private final FlowCraftProperties properties;
    private final Environment environment;

    public SecuritySecretGuard(FlowCraftProperties properties, Environment environment) {
        this.properties = properties;
        this.environment = environment;
    }

    @PostConstruct
    public void verifySecrets() {
        String[] activeProfiles = environment.getActiveProfiles();
        boolean nonDevProfileActive = activeProfiles.length > 0
                && Arrays.stream(activeProfiles).noneMatch(p -> LOCAL_DEV_PROFILES.contains(p.toLowerCase()));

        String jwtSecret = properties.getJwt().getSecret();
        String aesKey = properties.getCredential().getAesKey();

        boolean jwtWeak = jwtSecret == null
                || jwtSecret.getBytes(StandardCharsets.UTF_8).length < 32
                || DEV_DEFAULT_JWT.equals(jwtSecret);
        boolean aesWeak = !isValidAes256Key(aesKey) || DEV_DEFAULT_AES.equals(aesKey);

        if (nonDevProfileActive && (jwtWeak || aesWeak)) {
            throw new IllegalStateException(
                    "Refusing to start in non-dev profile with default or weak JWT_SECRET / CREDENTIAL_AES_KEY. "
                            + "Provide strong 32-byte production secrets via environment variables.");
        }
        if (jwtWeak || aesWeak) {
            log.warn("Using bundled development default JWT_SECRET / CREDENTIAL_AES_KEY; override before deploying to production.");
        }
    }

    private boolean isValidAes256Key(String base64Key) {
        if (base64Key == null || base64Key.isBlank()) {
            return false;
        }
        try {
            return Base64.getDecoder().decode(base64Key).length == 32;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }
}
