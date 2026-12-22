package com.flowcraft.module.execution;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.flowcraft.common.BusinessException;
import com.flowcraft.common.ErrorCode;
import com.flowcraft.config.FlowCraftProperties;
import com.flowcraft.config.SecurityUser;
import com.flowcraft.config.SseTicketService;
import com.flowcraft.engine.executor.ConditionIfExecutor;
import com.flowcraft.engine.executor.ManualTriggerExecutor;
import com.flowcraft.engine.executor.NodeExecutionContext;
import com.flowcraft.engine.executor.NodeExecutionResult;
import com.flowcraft.engine.executor.NodeExecutor;
import com.flowcraft.engine.executor.NodeExecutorRegistry;
import com.flowcraft.engine.expression.SafeExpressionEvaluator;
import com.flowcraft.engine.expression.TemplateResolver;
import com.flowcraft.engine.model.NodeType;
import com.flowcraft.engine.parser.DagParser;
import com.flowcraft.engine.scheduler.DagScheduler;
import com.flowcraft.engine.scheduler.ExecutionStatus;
import com.flowcraft.module.execution.dto.ExecutionDtos.ExecutionDetailDto;
import com.flowcraft.module.execution.dto.ExecutionDtos.NodeExecutionSnapshotDto;
import com.flowcraft.module.execution.entity.WfExecution;
import com.flowcraft.module.execution.entity.WfNodeExecution;
import com.flowcraft.module.execution.event.ExecutionEventPublisher;
import com.flowcraft.module.execution.event.ExecutionStreamEvent;
import com.flowcraft.module.execution.mapper.WfExecutionMapper;
import com.flowcraft.module.execution.mapper.WfNodeExecutionMapper;
import com.flowcraft.module.execution.service.ExecutionSseService;
import com.flowcraft.module.execution.service.WorkflowExecutionService;
import com.flowcraft.module.workflow.entity.WfWorkflow;
import com.flowcraft.module.workflow.mapper.WfWorkflowMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AsyncExecutionAndSseTest {

    @Mock
    private WfWorkflowMapper workflowMapper;
    @Mock
    private WfExecutionMapper executionMapper;
    @Mock
    private WfNodeExecutionMapper nodeExecutionMapper;

    private ObjectMapper objectMapper;
    private FlowCraftProperties properties;
    private InMemoryEventBus eventBus;
    private DagScheduler scheduler;
    private WorkflowExecutionService executionService;
    private ExecutionSseService sseService;

    private ConcurrentHashMap<Long, WfExecution> execStore;
    private ConcurrentHashMap<Long, CopyOnWriteArrayList<WfNodeExecution>> nodesByExec;
    private ConcurrentHashMap<Long, WfNodeExecution> nodeById;

    private AtomicReference<CountDownLatch> nodeEnteredLatch;
    private AtomicReference<CountDownLatch> nodeReleaseLatch;
    private AtomicBoolean failHttpNode;
    private AtomicLong httpSleepMs;
    private AtomicReference<Runnable> onNodeSelectHook;

    private static final String TWO_STEP_GRAPH = """
            {
              "nodes": [
                {"id":"start","type":"MANUAL_TRIGGER","label":"手动触发","position":{"x":0,"y":0},"config":{}},
                {"id":"step_work","type":"HTTP_REQUEST","label":"异步任务","position":{"x":220,"y":0},"config":{"nodeTimeoutMs":10000}},
                {"id":"step_after","type":"CONDITION_IF","label":"后续检查","position":{"x":440,"y":0},"config":{"expression":"true"}}
              ],
              "edges": [
                {"id":"e1","source":"start","target":"step_work"},
                {"id":"e2","source":"step_work","target":"step_after"}
              ]
            }
            """;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        InMemoryWrapperUpdater.ensureInitialized();
        objectMapper = new ObjectMapper();
        properties = new FlowCraftProperties();
        properties.getExecution().setMaxConcurrentPerUser(5);
        properties.getExecution().setOverallTimeoutMs(10_000L);
        properties.getExecution().setSseTimeoutMs(30_000L);
        properties.getExecution().setSseHeartbeatIntervalMs(60_000L);

        execStore = new ConcurrentHashMap<>();
        nodesByExec = new ConcurrentHashMap<>();
        nodeById = new ConcurrentHashMap<>();
        nodeEnteredLatch = new AtomicReference<>();
        nodeReleaseLatch = new AtomicReference<>();
        failHttpNode = new AtomicBoolean(false);
        httpSleepMs = new AtomicLong(0L);
        onNodeSelectHook = new AtomicReference<>();

        AtomicLong execSeq = new AtomicLong(500L);
        AtomicLong nodeSeq = new AtomicLong(5000L);

        lenient().when(executionMapper.insert(any(WfExecution.class))).thenAnswer(inv -> {
            WfExecution row = inv.getArgument(0);
            row.setId(execSeq.incrementAndGet());
            execStore.put(row.getId(), row);
            nodesByExec.put(row.getId(), new CopyOnWriteArrayList<>());
            return 1;
        });
        lenient().when(executionMapper.update(isNull(), any(LambdaUpdateWrapper.class))).thenAnswer(inv -> {
            InMemoryWrapperUpdater.applyToExecution(execStore, inv.getArgument(1));
            return 1;
        });
        lenient().when(executionMapper.selectById(any(Long.class))).thenAnswer(inv -> execStore.get(inv.getArgument(0)));

        lenient().when(nodeExecutionMapper.insert(any(WfNodeExecution.class))).thenAnswer(inv -> {
            WfNodeExecution row = inv.getArgument(0);
            row.setId(nodeSeq.incrementAndGet());
            nodeById.put(row.getId(), row);
            nodesByExec.computeIfAbsent(row.getExecutionId(), k -> new CopyOnWriteArrayList<>()).add(row);
            return 1;
        });
        lenient().when(nodeExecutionMapper.update(isNull(), any(LambdaUpdateWrapper.class))).thenAnswer(inv -> {
            InMemoryWrapperUpdater.applyToNodeExecution(nodeById, inv.getArgument(1));
            return 1;
        });
        lenient().when(nodeExecutionMapper.selectList(any())).thenAnswer(inv -> {
            Runnable hook = onNodeSelectHook.getAndSet(null);
            if (hook != null) {
                hook.run();
            }
            Wrapper<?> wrapper = inv.getArgument(0);
            Long targetExecId = extractExecutionIdFromWrapper(wrapper);
            return List.copyOf(nodesByExec.getOrDefault(targetExecId, new CopyOnWriteArrayList<>()));
        });

        NodeExecutor controllableHttp = new NodeExecutor() {
            @Override
            public NodeType supportedType() {
                return NodeType.HTTP_REQUEST;
            }

            @Override
            public NodeExecutionResult execute(NodeExecutionContext ctx) {
                CountDownLatch entered = nodeEnteredLatch.get();
                if (entered != null) {
                    entered.countDown();
                }
                CountDownLatch release = nodeReleaseLatch.get();
                if (release != null) {
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(ex);
                    }
                }
                long sleep = httpSleepMs.get();
                if (sleep > 0) {
                    try {
                        Thread.sleep(sleep);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(ex);
                    }
                }
                if (failHttpNode.get()) {
                    throw new IllegalStateException("mock remote error");
                }
                return NodeExecutionResult.of(Map.of("ok", true, "node", ctx.node().id()));
            }
        };

        DagParser dagParser = new DagParser(objectMapper);
        NodeExecutorRegistry registry = new NodeExecutorRegistry(List.of(
                new ManualTriggerExecutor(),
                new ConditionIfExecutor(new SafeExpressionEvaluator()),
                controllableHttp
        ));
        scheduler = new DagScheduler(registry, new TemplateResolver());
        eventBus = new InMemoryEventBus();
        executionService = new WorkflowExecutionService(
                workflowMapper, executionMapper, nodeExecutionMapper,
                dagParser, registry, scheduler, objectMapper, eventBus, properties
        );
        sseService = new ExecutionSseService(executionService, eventBus, properties, RecordingSseEmitter::new);
    }

    @AfterEach
    void tearDown() {
        sseService.shutdown();
        executionService.shutdown();
        scheduler.shutdown();
    }

    @Test
    void asyncDryRunReturnsRunningImmediatelyAndCompletesInBackground() throws Exception {
        when(workflowMapper.selectById(10L)).thenReturn(workflow(10L, 1L, TWO_STEP_GRAPH));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        nodeEnteredLatch.set(entered);
        nodeReleaseLatch.set(release);

        ExecutionDetailDto initial = executionService.dryRunDraft(1L, 10L, Map.of("k", "v"), true);

        assertThat(initial.status()).isEqualTo("RUNNING");
        assertThat(initial.nodes()).hasSize(3);
        assertThat(initial.nodes()).allMatch(n -> "PENDING".equals(n.status()));
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(executionService.activeRunCount(1L)).isEqualTo(1);

        try (AutoCloseable ignored = eventBus.subscribe(initial.id(), evt -> {
            if ("EXECUTION_FINISHED".equals(evt.eventType())) {
                finished.countDown();
            }
        })) {
            release.countDown();
            assertThat(finished.await(3, TimeUnit.SECONDS)).isTrue();
        }

        // Wait briefly for finally block to release slot
        waitUntil(() -> executionService.activeRunCount(1L) == 0, 2_000L);
        ExecutionDetailDto completed = executionService.getExecutionDetail(1L, initial.id());
        assertThat(completed.status()).isEqualTo("SUCCESS");
        assertThat(completed.nodes()).allMatch(n -> "SUCCESS".equals(n.status()));
    }

    @Test
    void asyncResumeReusesUpstreamAndCompletesInBackground() throws Exception {
        when(workflowMapper.selectById(10L)).thenReturn(workflow(10L, 1L, TWO_STEP_GRAPH));
        failHttpNode.set(true);

        ExecutionDetailDto failed = executionService.dryRunDraft(1L, 10L, Map.of("job", "sync"), false);
        assertThat(failed.status()).isEqualTo("FAILED");

        failHttpNode.set(false);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        nodeEnteredLatch.set(entered);
        nodeReleaseLatch.set(release);

        ExecutionDetailDto initialResume = executionService.resumeExecution(1L, failed.id(), null, null, true);
        assertThat(initialResume.status()).isEqualTo("RUNNING");
        assertThat(initialResume.triggerType()).isEqualTo("RESUME");
        assertThat(initialResume.parentExecutionId()).isEqualTo(failed.id());
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();

        try (AutoCloseable ignored = eventBus.subscribe(initialResume.id(), evt -> {
            if ("EXECUTION_FINISHED".equals(evt.eventType())) {
                finished.countDown();
            }
        })) {
            release.countDown();
            assertThat(finished.await(3, TimeUnit.SECONDS)).isTrue();
        }

        waitUntil(() -> executionService.activeRunCount(1L) == 0, 2_000L);
        ExecutionDetailDto done = executionService.getExecutionDetail(1L, initialResume.id());
        assertThat(done.status()).isEqualTo("SUCCESS");
        NodeExecutionSnapshotDto startSnap = done.nodes().stream()
                .filter(n -> "start".equals(n.nodeId())).findFirst().orElseThrow();
        NodeExecutionSnapshotDto workSnap = done.nodes().stream()
                .filter(n -> "step_work".equals(n.nodeId())).findFirst().orElseThrow();
        assertThat(startSnap.reused()).isTrue();
        assertThat(workSnap.reused()).isFalse();
        assertThat(workSnap.status()).isEqualTo("SUCCESS");
    }

    @Test
    void perUserConcurrencyLimitRejectsExcessRunsAndReleasesOnFinish() throws Exception {
        properties.getExecution().setMaxConcurrentPerUser(2);
        when(workflowMapper.selectById(10L)).thenReturn(workflow(10L, 1L, TWO_STEP_GRAPH));
        when(workflowMapper.selectById(20L)).thenReturn(workflow(20L, 2L, TWO_STEP_GRAPH));

        CountDownLatch enteredTwo = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        nodeEnteredLatch.set(enteredTwo);
        nodeReleaseLatch.set(release);

        executionService.dryRunDraft(1L, 10L, Map.of(), true);
        executionService.dryRunDraft(1L, 10L, Map.of(), true);
        assertThat(enteredTwo.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(executionService.activeRunCount(1L)).isEqualTo(2);

        // 3rd concurrent run for user 1 must be rate-limited (42900)
        assertThatThrownBy(() -> executionService.dryRunDraft(1L, 10L, Map.of(), true))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.RATE_LIMITED);

        // Another user (user 2) has its own quota and is unaffected
        ExecutionDetailDto user2Run = executionService.dryRunDraft(2L, 20L, Map.of(), true);
        assertThat(user2Run.status()).isEqualTo("RUNNING");

        release.countDown();
        waitUntil(() -> executionService.activeRunCount(1L) == 0 && executionService.activeRunCount(2L) == 0, 3_000L);

        // Once slots are released, user 1 can execute again
        nodeEnteredLatch.set(null);
        nodeReleaseLatch.set(null);
        ExecutionDetailDto nextRun = executionService.dryRunDraft(1L, 10L, Map.of(), false);
        assertThat(nextRun.status()).isEqualTo("SUCCESS");
    }

    @Test
    void overallExecutionTimeoutAbortsSlowWorkflowWithoutHanging() {
        properties.getExecution().setOverallTimeoutMs(300L);
        when(workflowMapper.selectById(10L)).thenReturn(workflow(10L, 1L, TWO_STEP_GRAPH));
        httpSleepMs.set(5_000L);

        long startNanos = System.nanoTime();
        ExecutionDetailDto detail = executionService.dryRunDraft(1L, 10L, Map.of(), false);
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;

        assertThat(elapsedMs).isLessThan(2_500L);
        assertThat(detail.status()).isEqualTo("FAILED");
        assertThat(detail.errorMessage()).contains("timed out");
        assertThat(executionService.activeRunCount(1L)).isZero();

        NodeExecutionSnapshotDto workSnap = detail.nodes().stream()
                .filter(n -> "step_work".equals(n.nodeId())).findFirst().orElseThrow();
        NodeExecutionSnapshotDto afterSnap = detail.nodes().stream()
                .filter(n -> "step_after".equals(n.nodeId())).findFirst().orElseThrow();
        assertThat(workSnap.status()).isEqualTo("FAILED");
        assertThat(afterSnap.status()).isEqualTo("SKIPPED");
    }

    @Test
    void sseStreamOnTerminalExecutionEmitsSnapshotAndCompletesImmediately() {
        when(workflowMapper.selectById(10L)).thenReturn(workflow(10L, 1L, TWO_STEP_GRAPH));
        ExecutionDetailDto done = executionService.dryRunDraft(1L, 10L, Map.of(), false);
        assertThat(done.status()).isEqualTo("SUCCESS");

        RecordingSseEmitter emitter = (RecordingSseEmitter) sseService.openStream(1L, done.id());

        assertThat(emitter.completed.get()).isTrue();
        assertThat(emitter.eventNames).containsExactly("SNAPSHOT");
        assertThat(sseService.activeStreamCount()).isZero();
        assertThat(eventBus.activeSubscriberCount(done.id())).isZero();
    }

    @Test
    void sseStreamReceivesSnapshotLiveEventsAndAutoClosesOnFinish() throws Exception {
        when(workflowMapper.selectById(10L)).thenReturn(workflow(10L, 1L, TWO_STEP_GRAPH));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        nodeEnteredLatch.set(entered);
        nodeReleaseLatch.set(release);

        ExecutionDetailDto running = executionService.dryRunDraft(1L, 10L, Map.of(), true);
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();

        RecordingSseEmitter emitter = (RecordingSseEmitter) sseService.openStream(1L, running.id());
        assertThat(emitter.completed.get()).isFalse();
        assertThat(emitter.eventNames).containsExactly("SNAPSHOT");
        assertThat(sseService.activeStreamCount()).isEqualTo(1);
        assertThat(eventBus.activeSubscriberCount(running.id())).isEqualTo(1);

        release.countDown();
        assertThat(emitter.completedLatch.await(3, TimeUnit.SECONDS)).isTrue();

        assertThat(emitter.eventNames.getFirst()).isEqualTo("SNAPSHOT");
        assertThat(emitter.eventNames).contains("NODE_COMPLETED", "EXECUTION_FINISHED");
        assertThat(emitter.eventNames.getLast()).isEqualTo("EXECUTION_FINISHED");
        assertThat(sseService.activeStreamCount()).isZero();
        assertThat(eventBus.activeSubscriberCount(running.id())).isZero();
    }

    @Test
    void sseStreamBuffersEventsArrivingDuringSnapshotReadWithoutLosingFinish() throws Exception {
        when(workflowMapper.selectById(10L)).thenReturn(workflow(10L, 1L, TWO_STEP_GRAPH));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        nodeEnteredLatch.set(entered);
        nodeReleaseLatch.set(release);

        ExecutionDetailDto running = executionService.dryRunDraft(1L, 10L, Map.of(), true);
        Long execId = running.id();
        // Ensure 'start' has finished and 'step_work' is parked on release latch so no stray background events race with the hook
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();

        // Simulate events arriving on the bus AFTER subscribe() but BEFORE getExecutionDetail() finishes
        onNodeSelectHook.set(() -> {
            eventBus.publish(new ExecutionStreamEvent(
                    "NODE_COMPLETED", execId, 10L, "step_work", "异步任务", "SUCCESS",
                    1, false, 12L, null, System.currentTimeMillis()));
            eventBus.publish(ExecutionStreamEvent.executionFinished(
                    execId, 10L, ExecutionStatus.SUCCESS, 25L, null));
        });

        RecordingSseEmitter emitter = (RecordingSseEmitter) sseService.openStream(1L, execId);
        release.countDown();

        assertThat(emitter.eventNames).containsExactly("SNAPSHOT", "NODE_COMPLETED", "EXECUTION_FINISHED");
        assertThat(emitter.completed.get()).isTrue();
        assertThat(sseService.activeStreamCount()).isZero();
        assertThat(eventBus.activeSubscriberCount(execId)).isZero();
        waitUntil(() -> executionService.activeRunCount(1L) == 0, 2_000L);
    }

    @Test
    void sseStreamRejectsForeignOwnerWithoutLeakingSubscriber() {
        when(workflowMapper.selectById(10L)).thenReturn(workflow(10L, 1L, TWO_STEP_GRAPH));
        ExecutionDetailDto done = executionService.dryRunDraft(1L, 10L, Map.of(), false);

        assertThatThrownBy(() -> sseService.openStream(999L, done.id()))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.FORBIDDEN);

        assertThat(sseService.activeStreamCount()).isZero();
        assertThat(eventBus.activeSubscriberCount(done.id())).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void sseTicketServiceSupportsRedisAtomicConsumeAndLocalFallback() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);

        ConcurrentHashMap<String, String> fakeRedis = new ConcurrentHashMap<>();
        lenient().doAnswer(inv -> {
            fakeRedis.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(valueOps).set(anyString(), anyString(), any(Duration.class));
        lenient().when(valueOps.getAndDelete(anyString())).thenAnswer(inv -> fakeRedis.remove(inv.getArgument(0)));

        SseTicketService ticketService = new SseTicketService(redisTemplate, objectMapper, properties);
        SecurityUser alice = new SecurityUser(7L, "alice", "USER");

        SseTicketService.IssuedTicket issued = ticketService.issueTicket(alice, 88L);
        assertThat(issued.ticket()).isNotBlank();
        assertThat(issued.expiresInSeconds()).isEqualTo(30L);

        // First consume succeeds
        assertThat(ticketService.consumeTicket(issued.ticket(), 88L))
                .isPresent()
                .get()
                .extracting(SecurityUser::userId, SecurityUser::username)
                .containsExactly(7L, "alice");
        // Replay fails (single-use)
        assertThat(ticketService.consumeTicket(issued.ticket(), 88L)).isEmpty();

        // Simulate Redis outage -> automatic fallback to local store
        when(redisTemplate.opsForValue()).thenThrow(new RuntimeException("Redis down"));
        SseTicketService.IssuedTicket localTicket = ticketService.issueTicket(alice, 99L);
        assertThat(ticketService.consumeTicket(localTicket.ticket(), 99L))
                .isPresent()
                .get()
                .extracting(SecurityUser::userId)
                .isEqualTo(7L);
        assertThat(ticketService.consumeTicket(localTicket.ticket(), 99L)).isEmpty();
    }

    private void waitUntil(java.util.function.BooleanSupplier condition, long maxWaitMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + maxWaitMs;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(15);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private Long extractExecutionIdFromWrapper(Wrapper<?> wrapper) {
        if (wrapper instanceof com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?> aw) {
            for (Object v : aw.getParamNameValuePairs().values()) {
                if (v instanceof Long id && nodesByExec.containsKey(id)) {
                    return id;
                }
            }
        }
        return nodesByExec.keySet().stream().reduce((a, b) -> b).orElse(-1L);
    }

    private WfWorkflow workflow(Long id, Long ownerId, String graphJson) {
        WfWorkflow wf = new WfWorkflow();
        wf.setId(id);
        wf.setOwnerId(ownerId);
        wf.setName("Async SSE Flow");
        wf.setStatus("DRAFT");
        wf.setDraftGraphJson(graphJson);
        return wf;
    }

    private static final class RecordingSseEmitter extends SseEmitter {
        final List<String> eventNames = new CopyOnWriteArrayList<>();
        final AtomicBoolean completed = new AtomicBoolean(false);
        final CountDownLatch completedLatch = new CountDownLatch(1);
        final AtomicInteger sendCount = new AtomicInteger(0);

        RecordingSseEmitter(long timeout) {
            super(timeout);
        }

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            Set<ResponseBodyEmitter.DataWithMediaType> parts = builder.build();
            for (ResponseBodyEmitter.DataWithMediaType part : parts) {
                Object data = part.getData();
                if (data instanceof String s && s.contains("event:")) {
                    for (String line : s.split("\n")) {
                        if (line.startsWith("event:")) {
                            eventNames.add(line.substring("event:".length()).trim());
                        }
                    }
                }
            }
            sendCount.incrementAndGet();
            super.send(builder);
        }

        @Override
        public synchronized void complete() {
            completed.set(true);
            completedLatch.countDown();
            super.complete();
        }
    }

    private static final class InMemoryEventBus implements ExecutionEventPublisher {
        private final ConcurrentHashMap<Long, CopyOnWriteArrayList<Consumer<ExecutionStreamEvent>>> subscribers =
                new ConcurrentHashMap<>();

        @Override
        public void publish(ExecutionStreamEvent event) {
            if (event == null || event.executionId() == null) {
                return;
            }
            List<Consumer<ExecutionStreamEvent>> list = subscribers.get(event.executionId());
            if (list == null) {
                return;
            }
            for (Consumer<ExecutionStreamEvent> listener : list) {
                listener.accept(event);
            }
        }

        @Override
        public AutoCloseable subscribe(Long executionId, Consumer<ExecutionStreamEvent> listener) {
            subscribers.computeIfAbsent(executionId, k -> new CopyOnWriteArrayList<>()).add(listener);
            return () -> subscribers.computeIfPresent(executionId, (k, list) -> {
                list.remove(listener);
                return list.isEmpty() ? null : list;
            });
        }

        int activeSubscriberCount(Long executionId) {
            List<Consumer<ExecutionStreamEvent>> list = subscribers.get(executionId);
            return (list == null) ? 0 : list.size();
        }
    }
}
