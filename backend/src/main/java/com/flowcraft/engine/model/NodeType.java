package com.flowcraft.engine.model;

public enum NodeType {
    MANUAL_TRIGGER(true),
    CRON_TRIGGER(true),
    WEBHOOK_TRIGGER(true),
    CONDITION_IF(false),
    DELAY(false),
    HTTP_REQUEST(false),
    LLM_CHAT(false),
    NOTIFY(false);

    private final boolean trigger;

    NodeType(boolean trigger) {
        this.trigger = trigger;
    }

    public boolean isTrigger() {
        return trigger;
    }
}
