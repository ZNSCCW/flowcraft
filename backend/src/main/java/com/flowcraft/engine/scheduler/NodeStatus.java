package com.flowcraft.engine.scheduler;

public enum NodeStatus {
    PENDING,
    RUNNING,
    RETRYING,
    SUCCESS,
    FAILED,
    SKIPPED
}
