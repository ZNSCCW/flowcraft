package com.flowcraft.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Issues and atomically consumes short-lived, single-use, execution-scoped SSE stream tickets.
 * <p>
 * Browser {@code EventSource} cannot attach custom {@code Authorization} headers. Exchanging a JWT
 * via an authenticated POST endpoint for a 30-second single-use ticket prevents long-lived JWTs from
 * ever appearing in URLs, reverse-proxy access logs, or browser history.
 * <p>
 * Backed by Redis ({@code SET EX} + atomic {@code GETDEL}) for multi-instance support, with automatic
 * bounded local fallback if Redis is temporarily unavailable.
 */
@Service
public class SseTicketService {

    private static final Logger log = LoggerFactory.getLogger(SseTicketService.class);
    private static final String KEY_PREFIX = "flowcraft:sse:ticket:";
    private static final int TICKET_BYTES = 32;
    private static final int MAX_LOCAL_FALLBACK_ENTRIES = 10_000;

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final FlowCraftProperties properties;
    private final SecureRandom secureRandom = new SecureRandom();
    private final Map<String, LocalTicketEntry> localFallback = new ConcurrentHashMap<>();

    @Autowired
    public SseTicketService(StringRedisTemplate redisTemplate,
                            ObjectMapper objectMapper,
                            FlowCraftProperties properties) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.properties = (properties == null) ? new FlowCraftProperties() : properties;
    }

    public IssuedTicket issueTicket(SecurityUser user, Long executionId) {
        long ttlSeconds = Math.max(5L, properties.getExecution().getStreamTicketTtlSeconds());
        byte[] raw = new byte[TICKET_BYTES];
        secureRandom.nextBytes(raw);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);

        TicketPayload payload = new TicketPayload(user.userId(), user.username(), user.role(), executionId);
        boolean storedInRedis = false;
        if (redisTemplate != null) {
            try {
                String json = objectMapper.writeValueAsString(payload);
                redisTemplate.opsForValue().set(KEY_PREFIX + ticket, json, Duration.ofSeconds(ttlSeconds));
                storedInRedis = true;
            } catch (Exception ex) {
                log.warn("Redis unavailable while issuing SSE ticket for execution {}, falling back to local store: {}",
                        executionId, ex.getMessage());
            }
        }
        if (!storedInRedis) {
            pruneExpiredLocalEntriesIfNeeded();
            long expiresAt = System.currentTimeMillis() + (ttlSeconds * 1000L);
            localFallback.put(ticket, new LocalTicketEntry(payload, expiresAt));
        }
        return new IssuedTicket(ticket, ttlSeconds);
    }

    public Optional<SecurityUser> consumeTicket(String ticket, Long expectedExecutionId) {
        if (ticket == null || ticket.isBlank() || expectedExecutionId == null) {
            return Optional.empty();
        }
        TicketPayload payload = consumeFromRedis(ticket);
        if (payload == null) {
            payload = consumeFromLocal(ticket);
        }
        if (payload == null || !expectedExecutionId.equals(payload.executionId())) {
            return Optional.empty();
        }
        return Optional.of(new SecurityUser(payload.userId(), payload.username(), payload.role()));
    }

    private TicketPayload consumeFromRedis(String ticket) {
        if (redisTemplate == null) {
            return null;
        }
        try {
            String json = redisTemplate.opsForValue().getAndDelete(KEY_PREFIX + ticket);
            if (json == null || json.isBlank()) {
                return null;
            }
            return objectMapper.readValue(json, TicketPayload.class);
        } catch (Exception ex) {
            log.warn("Redis unavailable while consuming SSE ticket, checking local fallback: {}", ex.getMessage());
            return null;
        }
    }

    private TicketPayload consumeFromLocal(String ticket) {
        LocalTicketEntry entry = localFallback.remove(ticket);
        if (entry == null) {
            return null;
        }
        if (entry.expiresAtMillis() < System.currentTimeMillis()) {
            return null;
        }
        return entry.payload();
    }

    private void pruneExpiredLocalEntriesIfNeeded() {
        if (localFallback.size() < MAX_LOCAL_FALLBACK_ENTRIES) {
            return;
        }
        long now = System.currentTimeMillis();
        localFallback.entrySet().removeIf(e -> e.getValue().expiresAtMillis() < now);
        if (localFallback.size() >= MAX_LOCAL_FALLBACK_ENTRIES) {
            localFallback.clear();
        }
    }

    public record IssuedTicket(String ticket, long expiresInSeconds) {
    }

    record TicketPayload(Long userId, String username, String role, Long executionId) {
    }

    private record LocalTicketEntry(TicketPayload payload, long expiresAtMillis) {
    }
}
