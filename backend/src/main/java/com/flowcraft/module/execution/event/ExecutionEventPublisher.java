package com.flowcraft.module.execution.event;

import java.util.function.Consumer;

public interface ExecutionEventPublisher {

    ExecutionEventPublisher NOOP = new ExecutionEventPublisher() {
        @Override
        public void publish(ExecutionStreamEvent event) {
        }

        @Override
        public AutoCloseable subscribe(Long executionId, Consumer<ExecutionStreamEvent> listener) {
            return () -> {};
        }
    };

    void publish(ExecutionStreamEvent event);

    AutoCloseable subscribe(Long executionId, Consumer<ExecutionStreamEvent> listener);
}
