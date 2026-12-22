package com.flowcraft.module.execution.service;

import com.flowcraft.config.FlowCraftProperties;
import com.flowcraft.engine.scheduler.ExecutionStatus;
import com.flowcraft.module.execution.dto.ExecutionDtos.ExecutionDetailDto;
import com.flowcraft.module.execution.event.ExecutionEventPublisher;
import com.flowcraft.module.execution.event.ExecutionStreamEvent;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;

/**
 * Manages live Server-Sent Events (SSE) streams for workflow executions.
 * <p>
 * Race-condition & resource-leak guarantees:
 * <ol>
 *   <li>Verifies execution ownership before allocating an emitter or registering any subscriber.</li>
 *   <li>Subscribes to {@link ExecutionEventPublisher} and buffers incoming events <em>before</em>
 *       reading the DB snapshot, eliminating first-packet / completion loss between snapshot read
 *       and subscription setup.</li>
 *   <li>If the DB snapshot is already terminal ({@code SUCCESS / FAILED / CANCELED}), emits the
 *       initial {@code SNAPSHOT} event and completes immediately without holding a connection.</li>
 *   <li>All emitter sends and lifecycle transitions are serialized under a per-stream lock,
 *       automatically closing subscriptions and heartbeats on {@code EXECUTION_FINISHED},
 *       client disconnect, timeout, or application shutdown.</li>
 * </ol>
 */
@Service
public class ExecutionSseService {

    private static final Logger log = LoggerFactory.getLogger(ExecutionSseService.class);
    private static final int MAX_PRE_SNAPSHOT_BUFFER = 256;
    private static final String EVENT_SNAPSHOT = "SNAPSHOT";
    private static final String EVENT_EXECUTION_FINISHED = "EXECUTION_FINISHED";

    private final WorkflowExecutionService executionService;
    private final ExecutionEventPublisher eventPublisher;
    private final FlowCraftProperties properties;
    private final LongFunction<SseEmitter> emitterFactory;

    private final Set<StreamSession> activeSessions = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "flowcraft-sse-heartbeat");
        t.setDaemon(true);
        return t;
    });

    @Autowired
    public ExecutionSseService(WorkflowExecutionService executionService,
                               ExecutionEventPublisher eventPublisher,
                               FlowCraftProperties properties) {
        this(executionService, eventPublisher, properties, SseEmitter::new);
    }

    public ExecutionSseService(WorkflowExecutionService executionService,
                               ExecutionEventPublisher eventPublisher,
                               FlowCraftProperties properties,
                               LongFunction<SseEmitter> emitterFactory) {
        this.executionService = executionService;
        this.eventPublisher = (eventPublisher == null) ? ExecutionEventPublisher.NOOP : eventPublisher;
        this.properties = (properties == null) ? new FlowCraftProperties() : properties;
        this.emitterFactory = (emitterFactory == null) ? SseEmitter::new : emitterFactory;
    }

    public SseEmitter openStream(Long ownerId, Long executionId) {
        // 1) Ownership check upfront before registering any resources
        executionService.assertOwnedExecution(ownerId, executionId);

        long sseTimeoutMs = Math.max(5_000L, properties.getExecution().getSseTimeoutMs());
        SseEmitter emitter = emitterFactory.apply(sseTimeoutMs);
        StreamSession session = new StreamSession(executionId, emitter);
        activeSessions.add(session);

        emitter.onCompletion(session::cleanup);
        emitter.onTimeout(() -> session.close(true));
        emitter.onError(ex -> session.cleanup());

        // 2) Subscribe BEFORE loading DB snapshot so events arriving during the read are buffered
        AutoCloseable subscription = eventPublisher.subscribe(executionId, session::onLiveEvent);
        session.attachSubscription(subscription);

        // 3) Read authoritative DB snapshot; cleanup immediately if DB read fails
        ExecutionDetailDto snapshot;
        try {
            snapshot = executionService.getExecutionDetail(ownerId, executionId);
        } catch (Throwable ex) {
            session.cleanup();
            throw ex;
        }

        // 4) Emit initial SNAPSHOT, complete immediately if terminal, else flush buffer & start heartbeat
        session.deliverSnapshotAndFlush(snapshot);
        return emitter;
    }

    public int activeStreamCount() {
        return activeSessions.size();
    }

    @PreDestroy
    public void shutdown() {
        for (StreamSession session : activeSessions) {
            session.close(true);
        }
        activeSessions.clear();
        heartbeatScheduler.shutdownNow();
    }

    private static boolean isTerminalStatus(String status) {
        return ExecutionStatus.SUCCESS.name().equals(status)
                || ExecutionStatus.FAILED.name().equals(status)
                || ExecutionStatus.CANCELED.name().equals(status);
    }

    private final class StreamSession {
        private final Long executionId;
        private final SseEmitter emitter;
        private final Object sendLock = new Object();
        private final Deque<ExecutionStreamEvent> preSnapshotBuffer = new ArrayDeque<>();
        private final AtomicLong eventSeq = new AtomicLong(0);

        private AutoCloseable subscription;
        private ScheduledFuture<?> heartbeatFuture;
        private boolean snapshotDelivered = false;
        private boolean closed = false;

        StreamSession(Long executionId, SseEmitter emitter) {
            this.executionId = executionId;
            this.emitter = emitter;
        }

        void attachSubscription(AutoCloseable subscription) {
            synchronized (sendLock) {
                if (closed) {
                    closeQuietly(subscription);
                    return;
                }
                this.subscription = subscription;
            }
        }

        void deliverSnapshotAndFlush(ExecutionDetailDto snapshot) {
            synchronized (sendLock) {
                if (closed) {
                    return;
                }
                try {
                    emitter.send(SseEmitter.event()
                            .id(executionId + "-0")
                            .name(EVENT_SNAPSHOT)
                            .data(snapshot, MediaType.APPLICATION_JSON));
                } catch (IOException | IllegalStateException ex) {
                    log.debug("Failed to emit initial SSE snapshot for execution {}: {}", executionId, ex.getMessage());
                    cleanupLocked();
                    return;
                }

                snapshotDelivered = true;

                // Already terminal in DB -> complete immediately; discard buffered duplicates
                if (isTerminalStatus(snapshot.status())) {
                    preSnapshotBuffer.clear();
                    completeAndCleanupLocked();
                    return;
                }

                // Replay any events buffered while the DB snapshot was being read
                while (!preSnapshotBuffer.isEmpty() && !closed) {
                    sendLiveEventLocked(preSnapshotBuffer.removeFirst());
                }

                if (!closed) {
                    startHeartbeatLocked();
                }
            }
        }

        void onLiveEvent(ExecutionStreamEvent event) {
            if (event == null) {
                return;
            }
            synchronized (sendLock) {
                if (closed) {
                    return;
                }
                if (!snapshotDelivered) {
                    if (preSnapshotBuffer.size() < MAX_PRE_SNAPSHOT_BUFFER) {
                        preSnapshotBuffer.addLast(event);
                    }
                    return;
                }
                sendLiveEventLocked(event);
            }
        }

        private void sendLiveEventLocked(ExecutionStreamEvent event) {
            try {
                long seq = eventSeq.incrementAndGet();
                String eventName = (event.eventType() != null && !event.eventType().isBlank())
                        ? event.eventType()
                        : "MESSAGE";
                emitter.send(SseEmitter.event()
                        .id(executionId + "-" + seq)
                        .name(eventName)
                        .data(event, MediaType.APPLICATION_JSON));

                if (EVENT_EXECUTION_FINISHED.equals(eventName)) {
                    completeAndCleanupLocked();
                }
            } catch (IOException | IllegalStateException ex) {
                log.debug("SSE client disconnected for execution {}: {}", executionId, ex.getMessage());
                cleanupLocked();
            }
        }

        private void startHeartbeatLocked() {
            long intervalMs = Math.max(1_000L, properties.getExecution().getSseHeartbeatIntervalMs());
            heartbeatFuture = heartbeatScheduler.scheduleAtFixedRate(
                    this::sendHeartbeat, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
        }

        private void sendHeartbeat() {
            synchronized (sendLock) {
                if (closed) {
                    return;
                }
                try {
                    emitter.send(SseEmitter.event().comment("heartbeat"));
                } catch (IOException | IllegalStateException ex) {
                    log.debug("SSE heartbeat failed for execution {}, closing stream: {}", executionId, ex.getMessage());
                    cleanupLocked();
                }
            }
        }

        void close(boolean completeEmitter) {
            synchronized (sendLock) {
                if (completeEmitter) {
                    completeAndCleanupLocked();
                } else {
                    cleanupLocked();
                }
            }
        }

        void cleanup() {
            synchronized (sendLock) {
                cleanupLocked();
            }
        }

        private void completeAndCleanupLocked() {
            if (closed) {
                return;
            }
            cleanupLocked();
            try {
                emitter.complete();
            } catch (Exception ignored) {
                // Emitter may already be completed or client disconnected
            }
        }

        private void cleanupLocked() {
            if (closed) {
                return;
            }
            closed = true;
            preSnapshotBuffer.clear();
            activeSessions.remove(this);
            if (heartbeatFuture != null) {
                heartbeatFuture.cancel(false);
                heartbeatFuture = null;
            }
            if (subscription != null) {
                closeQuietly(subscription);
                subscription = null;
            }
        }

        private void closeQuietly(AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception ex) {
                log.debug("Ignoring error closing SSE subscription for execution {}: {}", executionId, ex.getMessage());
            }
        }
    }
}
