package com.flowcraft.module.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flowcraft.engine.scheduler.ExecutionStatus;
import com.flowcraft.module.execution.event.ExecutionStreamEvent;
import com.flowcraft.module.execution.event.RedisExecutionEventBus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class RedisExecutionEventBusTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    private ObjectMapper mapper;
    private RedisExecutionEventBus bus;

    @BeforeEach
    void setUp() {
        mapper = new ObjectMapper();
        bus = new RedisExecutionEventBus(redisTemplate, mapper);
    }

    @Test
    void publishSendsJsonToExecutionScopedRedisChannel() throws Exception {
        ExecutionStreamEvent evt = ExecutionStreamEvent.executionStarted(42L, 7L, "MANUAL");

        bus.publish(evt);

        ArgumentCaptor<String> channelCap = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> payloadCap = ArgumentCaptor.forClass(String.class);
        verify(redisTemplate).convertAndSend(channelCap.capture(), payloadCap.capture());

        assertThat(channelCap.getValue()).isEqualTo("flowcraft:exec:event:42");
        ExecutionStreamEvent decoded = mapper.readValue(payloadCap.getValue(), ExecutionStreamEvent.class);
        assertThat(decoded.eventType()).isEqualTo("EXECUTION_STARTED");
        assertThat(decoded.executionId()).isEqualTo(42L);
        assertThat(decoded.workflowId()).isEqualTo(7L);
    }

    @Test
    void onMessageRoutesOnlyToMatchingExecutionSubscribersAndCleansUpOnClose() throws Exception {
        List<ExecutionStreamEvent> sub42 = new CopyOnWriteArrayList<>();
        List<ExecutionStreamEvent> sub99 = new CopyOnWriteArrayList<>();

        AutoCloseable handle42 = bus.subscribe(42L, sub42::add);
        AutoCloseable handle99 = bus.subscribe(99L, sub99::add);

        assertThat(bus.activeSubscriberCount(42L)).isEqualTo(1);
        assertThat(bus.activeSubscriberCount(99L)).isEqualTo(1);

        ExecutionStreamEvent finished = ExecutionStreamEvent.executionFinished(
                42L, 7L, ExecutionStatus.SUCCESS, 128L, null);
        byte[] body = mapper.writeValueAsString(finished).getBytes(StandardCharsets.UTF_8);
        byte[] channel = RedisExecutionEventBus.channelFor(42L).getBytes(StandardCharsets.UTF_8);

        bus.onMessage(new DefaultMessage(channel, body), RedisExecutionEventBus.CHANNEL_PATTERN.getBytes(StandardCharsets.UTF_8));

        assertThat(sub42).hasSize(1);
        assertThat(sub42.getFirst().eventType()).isEqualTo("EXECUTION_FINISHED");
        assertThat(sub42.getFirst().durationMs()).isEqualTo(128L);
        assertThat(sub99).isEmpty();

        handle42.close();
        assertThat(bus.activeSubscriberCount(42L)).isZero();

        // Subsequent message must not reach closed subscriber
        bus.onMessage(new DefaultMessage(channel, body), null);
        assertThat(sub42).hasSize(1);

        handle99.close();
    }

    @Test
    void publishFallsBackToLocalDeliveryWhenRedisUnavailable() throws Exception {
        doThrow(new RuntimeException("Redis connection refused"))
                .when(redisTemplate).convertAndSend(anyString(), anyString());

        List<ExecutionStreamEvent> received = new CopyOnWriteArrayList<>();
        try (AutoCloseable ignored = bus.subscribe(88L, received::add)) {
            bus.publish(ExecutionStreamEvent.executionStarted(88L, 1L, "RESUME"));
        }

        assertThat(received).hasSize(1);
        assertThat(received.getFirst().executionId()).isEqualTo(88L);
        assertThat(received.getFirst().eventType()).isEqualTo("EXECUTION_STARTED");
    }
}
