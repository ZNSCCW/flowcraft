package com.flowcraft.module.execution.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Redis Pub/Sub backed execution event bus.
 * <p>
 * Uses a single pattern subscription ({@code flowcraft:exec:event:*}) per JVM and routes
 * incoming messages locally by {@code executionId}, avoiding Redis SUBSCRIBE churn per SSE client.
 * Falls back gracefully to local delivery if Redis is temporarily unreachable.
 */
@Component
public class RedisExecutionEventBus implements ExecutionEventPublisher, MessageListener {

    private static final Logger log = LoggerFactory.getLogger(RedisExecutionEventBus.class);

    public static final String CHANNEL_PREFIX = "flowcraft:exec:event:";
    public static final String CHANNEL_PATTERN = CHANNEL_PREFIX + "*";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final Map<Long, CopyOnWriteArrayList<Consumer<ExecutionStreamEvent>>> localSubscribers =
            new ConcurrentHashMap<>();

    public RedisExecutionEventBus(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    public static String channelFor(Long executionId) {
        return CHANNEL_PREFIX + executionId;
    }

    @Override
    public void publish(ExecutionStreamEvent event) {
        if (event == null || event.executionId() == null) {
            return;
        }
        try {
            String json = objectMapper.writeValueAsString(event);
            redisTemplate.convertAndSend(channelFor(event.executionId()), json);
        } catch (Exception ex) {
            log.warn("Redis Pub/Sub publish failed for execution {}, falling back to local dispatch: {}",
                    event.executionId(), ex.getMessage());
            dispatchLocal(event);
        }
    }

    @Override
    public AutoCloseable subscribe(Long executionId, Consumer<ExecutionStreamEvent> listener) {
        if (executionId == null || listener == null) {
            return () -> {};
        }
        localSubscribers.computeIfAbsent(executionId, k -> new CopyOnWriteArrayList<>()).add(listener);
        return () -> {
            localSubscribers.computeIfPresent(executionId, (k, list) -> {
                list.remove(listener);
                return list.isEmpty() ? null : list;
            });
        };
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        if (message == null || message.getBody() == null) {
            return;
        }
        try {
            String payload = new String(message.getBody(), StandardCharsets.UTF_8);
            ExecutionStreamEvent event = objectMapper.readValue(payload, ExecutionStreamEvent.class);
            dispatchLocal(event);
        } catch (Exception ex) {
            log.warn("Failed to deserialize execution stream event from Redis: {}", ex.getMessage());
        }
    }

    public int activeSubscriberCount(Long executionId) {
        List<Consumer<ExecutionStreamEvent>> list = localSubscribers.get(executionId);
        return (list == null) ? 0 : list.size();
    }

    private void dispatchLocal(ExecutionStreamEvent event) {
        if (event == null || event.executionId() == null) {
            return;
        }
        List<Consumer<ExecutionStreamEvent>> listeners = localSubscribers.get(event.executionId());
        if (listeners == null || listeners.isEmpty()) {
            return;
        }
        for (Consumer<ExecutionStreamEvent> consumer : listeners) {
            try {
                consumer.accept(event);
            } catch (Exception ex) {
                log.debug("Execution event subscriber threw exception for execution {}: {}",
                        event.executionId(), ex.getMessage());
            }
        }
    }
}
