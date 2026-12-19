package com.flowcraft.engine.scheduler;

import java.util.Map;

/**
 * Per-node timeout and exponential backoff retry policy parsed from {@code node.config}.
 */
public record RetryPolicy(
        int maxRetries,
        long initialBackoffMs,
        double backoffMultiplier,
        long maxBackoffMs,
        long nodeTimeoutMs
) {

    public static final int MAX_ALLOWED_RETRIES = 5;
    public static final long DEFAULT_INITIAL_BACKOFF_MS = 500L;
    public static final double DEFAULT_MULTIPLIER = 2.0;
    public static final long DEFAULT_MAX_BACKOFF_MS = 10_000L;
    public static final long DEFAULT_NODE_TIMEOUT_MS = 30_000L;
    public static final long MIN_NODE_TIMEOUT_MS = 100L;
    public static final long MAX_NODE_TIMEOUT_MS = 120_000L;

    public static RetryPolicy fromConfig(Map<String, Object> config) {
        if (config == null || config.isEmpty()) {
            return new RetryPolicy(0, DEFAULT_INITIAL_BACKOFF_MS, DEFAULT_MULTIPLIER,
                    DEFAULT_MAX_BACKOFF_MS, DEFAULT_NODE_TIMEOUT_MS);
        }

        int maxRetries = clampInt(readInt(config, "maxRetries", 0), 0, MAX_ALLOWED_RETRIES);
        long initialBackoff = clampLong(
                readLong(config, "retryBackoffMs", readLong(config, "initialBackoffMs", DEFAULT_INITIAL_BACKOFF_MS)),
                0L, 30_000L
        );
        double multiplier = clampDouble(
                readDouble(config, "retryMultiplier", readDouble(config, "backoffMultiplier", DEFAULT_MULTIPLIER)),
                1.0, 4.0
        );
        long maxBackoff = clampLong(
                readLong(config, "maxRetryBackoffMs", readLong(config, "maxBackoffMs", DEFAULT_MAX_BACKOFF_MS)),
                initialBackoff, 60_000L
        );

        long nodeTimeout;
        if (config.containsKey("nodeTimeoutMs")) {
            nodeTimeout = clampLong(readLong(config, "nodeTimeoutMs", DEFAULT_NODE_TIMEOUT_MS),
                    MIN_NODE_TIMEOUT_MS, MAX_NODE_TIMEOUT_MS);
        } else if (config.containsKey("timeoutMs")) {
            // Give executor's internal I/O timeout room to surface a clean error before hard cancellation
            long innerTimeout = readLong(config, "timeoutMs", 10_000L);
            nodeTimeout = clampLong(Math.max(DEFAULT_NODE_TIMEOUT_MS, innerTimeout + 2_000L),
                    MIN_NODE_TIMEOUT_MS, MAX_NODE_TIMEOUT_MS);
        } else {
            nodeTimeout = DEFAULT_NODE_TIMEOUT_MS;
        }

        return new RetryPolicy(maxRetries, initialBackoff, multiplier, maxBackoff, nodeTimeout);
    }

    /**
     * Calculates delay before the next retry after {@code failedAttempt} (1-based).
     */
    public long backoffDelayMs(int failedAttempt) {
        if (initialBackoffMs <= 0) {
            return 0L;
        }
        int exponent = Math.max(0, failedAttempt - 1);
        double raw = initialBackoffMs * Math.pow(backoffMultiplier, exponent);
        if (Double.isInfinite(raw) || Double.isNaN(raw)) {
            return maxBackoffMs;
        }
        return Math.min(maxBackoffMs, Math.round(raw));
    }

    private static int readInt(Map<String, Object> map, String key, int defaultVal) {
        Object val = map.get(key);
        if (val instanceof Number n) return n.intValue();
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return defaultVal;
            }
        }
        return defaultVal;
    }

    private static long readLong(Map<String, Object> map, String key, long defaultVal) {
        Object val = map.get(key);
        if (val instanceof Number n) return n.longValue();
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return defaultVal;
            }
        }
        return defaultVal;
    }

    private static double readDouble(Map<String, Object> map, String key, double defaultVal) {
        Object val = map.get(key);
        if (val instanceof Number n) return n.doubleValue();
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {
                return defaultVal;
            }
        }
        return defaultVal;
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static long clampLong(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    private static double clampDouble(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }
}
