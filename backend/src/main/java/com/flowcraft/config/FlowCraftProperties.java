package com.flowcraft.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

@ConfigurationProperties(prefix = "flowcraft")
public class FlowCraftProperties {

    private Jwt jwt = new Jwt();
    private Credential credential = new Credential();
    private Cors cors = new Cors();
    private Http http = new Http();
    private Execution execution = new Execution();

    public Jwt getJwt() {
        return jwt;
    }

    public void setJwt(Jwt jwt) {
        this.jwt = jwt;
    }

    public Credential getCredential() {
        return credential;
    }

    public void setCredential(Credential credential) {
        this.credential = credential;
    }

    public Cors getCors() {
        return cors;
    }

    public void setCors(Cors cors) {
        this.cors = cors;
    }

    public Http getHttp() {
        return http;
    }

    public void setHttp(Http http) {
        this.http = http;
    }

    public Execution getExecution() {
        return execution;
    }

    public void setExecution(Execution execution) {
        this.execution = execution;
    }

    public static class Jwt {
        private String secret;
        private long expirationSeconds = 86400;

        public String getSecret() {
            return secret;
        }

        public void setSecret(String secret) {
            this.secret = secret;
        }

        public long getExpirationSeconds() {
            return expirationSeconds;
        }

        public void setExpirationSeconds(long expirationSeconds) {
            this.expirationSeconds = expirationSeconds;
        }
    }

    public static class Credential {
        private String aesKey;

        public String getAesKey() {
            return aesKey;
        }

        public void setAesKey(String aesKey) {
            this.aesKey = aesKey;
        }
    }

    public static class Cors {
        private List<String> allowedOrigins = List.of("http://localhost:5173");

        public List<String> getAllowedOrigins() {
            return allowedOrigins;
        }

        public void setAllowedOrigins(List<String> allowedOrigins) {
            this.allowedOrigins = allowedOrigins;
        }
    }

    public static class Http {
        private boolean allowPrivateNetwork = false;
        private int maxRedirects = 3;
        private int maxResponseBytes = 1_048_576;

        public boolean isAllowPrivateNetwork() {
            return allowPrivateNetwork;
        }

        public void setAllowPrivateNetwork(boolean allowPrivateNetwork) {
            this.allowPrivateNetwork = allowPrivateNetwork;
        }

        public int getMaxRedirects() {
            return maxRedirects;
        }

        public void setMaxRedirects(int maxRedirects) {
            this.maxRedirects = maxRedirects;
        }

        public int getMaxResponseBytes() {
            return maxResponseBytes;
        }

        public void setMaxResponseBytes(int maxResponseBytes) {
            this.maxResponseBytes = maxResponseBytes;
        }
    }

    public static class Execution {
        private int maxConcurrentPerUser = 5;
        private long overallTimeoutMs = 300_000L;
        private long sseTimeoutMs = 300_000L;
        private long sseHeartbeatIntervalMs = 15_000L;
        private long streamTicketTtlSeconds = 30L;

        public int getMaxConcurrentPerUser() {
            return maxConcurrentPerUser;
        }

        public void setMaxConcurrentPerUser(int maxConcurrentPerUser) {
            this.maxConcurrentPerUser = maxConcurrentPerUser;
        }

        public long getOverallTimeoutMs() {
            return overallTimeoutMs;
        }

        public void setOverallTimeoutMs(long overallTimeoutMs) {
            this.overallTimeoutMs = overallTimeoutMs;
        }

        public long getSseTimeoutMs() {
            return sseTimeoutMs;
        }

        public void setSseTimeoutMs(long sseTimeoutMs) {
            this.sseTimeoutMs = sseTimeoutMs;
        }

        public long getSseHeartbeatIntervalMs() {
            return sseHeartbeatIntervalMs;
        }

        public void setSseHeartbeatIntervalMs(long sseHeartbeatIntervalMs) {
            this.sseHeartbeatIntervalMs = sseHeartbeatIntervalMs;
        }

        public long getStreamTicketTtlSeconds() {
            return streamTicketTtlSeconds;
        }

        public void setStreamTicketTtlSeconds(long streamTicketTtlSeconds) {
            this.streamTicketTtlSeconds = streamTicketTtlSeconds;
        }
    }
}
