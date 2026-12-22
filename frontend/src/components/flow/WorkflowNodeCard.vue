<script setup lang="ts">
import { computed } from 'vue'
import { Handle, Position } from '@vue-flow/core'
import type { FlowNodeType, NodeRunStatus } from '@/types/workflow'

export interface FlowNodeCardData {
  nodeType: FlowNodeType
  displayLabel: string
  accent: string
  config: Record<string, unknown>
  runStatus?: NodeRunStatus | null
  durationMs?: number | null
  attemptCount?: number | null
  reused?: boolean
}

const props = defineProps<{
  id: string
  data: FlowNodeCardData
  selected?: boolean
}>()

const isTrigger = computed(() =>
  props.data.nodeType === 'MANUAL_TRIGGER' ||
  props.data.nodeType === 'CRON_TRIGGER' ||
  props.data.nodeType === 'WEBHOOK_TRIGGER'
)

const isConditionIf = computed(() => props.data.nodeType === 'CONDITION_IF')

const statusMeta = computed(() => {
  const attempts = props.data.attemptCount ?? 0
  switch (props.data.runStatus) {
    case 'PENDING':
      return { text: '等待中', cls: 'st-pending' }
    case 'RUNNING':
      return { text: attempts > 1 ? `运行中 #${attempts}` : '运行中', cls: 'st-running' }
    case 'RETRYING':
      return { text: `重试中 #${Math.max(1, attempts)}`, cls: 'st-retrying' }
    case 'SUCCESS':
      return { text: attempts > 1 ? `成功 (#${attempts})` : '成功', cls: 'st-success' }
    case 'FAILED':
      return { text: attempts > 1 ? `失败 (#${attempts})` : '失败', cls: 'st-failed' }
    case 'SKIPPED':
      return { text: '跳过', cls: 'st-skipped' }
    default:
      return null
  }
})
</script>

<template>
  <div
    class="fc-node-card"
    :class="[statusMeta?.cls, { 'is-selected': selected }]"
    :style="{ '--node-accent': data.accent }"
  >
    <Handle v-if="!isTrigger" type="target" :position="Position.Left" class="fc-handle" />

    <div class="fc-node-top">
      <span class="fc-type-pill">{{ data.nodeType }}</span>
      <div class="fc-badges">
        <span v-if="data.reused" class="fc-reused-pill">复用</span>
        <span v-if="statusMeta" class="fc-status-pill" :class="statusMeta.cls">
          {{ statusMeta.text }}
          <template
            v-if="
              typeof data.durationMs === 'number' &&
              data.runStatus !== 'SKIPPED' &&
              data.runStatus !== 'PENDING' &&
              data.runStatus !== 'RUNNING' &&
              data.runStatus !== 'RETRYING'
            "
          >
            · {{ data.durationMs }}ms
          </template>
        </span>
      </div>
    </div>

    <div class="fc-node-title">{{ data.displayLabel }}</div>
    <div class="fc-node-id">#{{ id }}</div>

    <template v-if="isConditionIf">
      <div class="branch-badge branch-true">T</div>
      <Handle
        id="true"
        type="source"
        :position="Position.Right"
        :style="{ top: '34%', background: '#10b981' }"
        class="fc-handle"
      />
      <div class="branch-badge branch-false">F</div>
      <Handle
        id="false"
        type="source"
        :position="Position.Right"
        :style="{ top: '72%', background: '#ef4444' }"
        class="fc-handle"
      />
    </template>
    <Handle v-else type="source" :position="Position.Right" class="fc-handle" />
  </div>
</template>

<style scoped>
.fc-node-card {
  position: relative;
  min-width: 215px;
  max-width: 265px;
  background: #ffffff;
  border: 2px solid var(--node-accent, #64748b);
  border-radius: 12px;
  padding: 10px 14px;
  box-shadow: 0 4px 14px rgba(15, 23, 42, 0.08);
  transition: box-shadow 0.16s, border-color 0.16s, opacity 0.16s, background-color 0.16s;
}
.fc-node-card.is-selected {
  box-shadow: 0 0 0 3px rgba(59, 130, 246, 0.25), 0 8px 20px rgba(15, 23, 42, 0.12);
}
.fc-node-card.st-pending {
  border-color: #94a3b8;
  background: #f8fafc;
}
.fc-node-card.st-success {
  border-color: #10b981;
  background: #f0fdf4;
}
.fc-node-card.st-failed {
  border-color: #ef4444;
  background: #fef2f2;
}
.fc-node-card.st-skipped {
  border-color: #94a3b8;
  border-style: dashed;
  background: #f8fafc;
  opacity: 0.72;
}
.fc-node-card.st-running {
  border-color: #3b82f6;
  background: #eff6ff;
  animation: fc-pulse-blue 1.3s ease-in-out infinite;
}
.fc-node-card.st-retrying {
  border-color: #f59e0b;
  background: #fffbeb;
  animation: fc-pulse-amber 1.1s ease-in-out infinite;
}
@keyframes fc-pulse-blue {
  0%, 100% {
    box-shadow: 0 0 0 0 rgba(59, 130, 246, 0.45), 0 4px 14px rgba(15, 23, 42, 0.08);
  }
  50% {
    box-shadow: 0 0 0 6px rgba(59, 130, 246, 0.12), 0 4px 14px rgba(15, 23, 42, 0.08);
  }
}
@keyframes fc-pulse-amber {
  0%, 100% {
    box-shadow: 0 0 0 0 rgba(245, 158, 11, 0.5), 0 4px 14px rgba(15, 23, 42, 0.08);
  }
  50% {
    box-shadow: 0 0 0 6px rgba(245, 158, 11, 0.14), 0 4px 14px rgba(15, 23, 42, 0.08);
  }
}
.fc-node-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  margin-bottom: 6px;
}
.fc-badges {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
}
.fc-type-pill {
  font-size: 10px;
  font-weight: 700;
  letter-spacing: 0.3px;
  color: var(--node-accent, #475569);
  background: rgba(148, 163, 184, 0.14);
  padding: 2px 6px;
  border-radius: 5px;
  white-space: nowrap;
}
.fc-reused-pill {
  font-size: 10px;
  font-weight: 700;
  padding: 2px 6px;
  border-radius: 999px;
  background: #e0e7ff;
  color: #3730a3;
  white-space: nowrap;
}
.fc-status-pill {
  font-size: 10px;
  font-weight: 700;
  padding: 2px 6px;
  border-radius: 999px;
  white-space: nowrap;
}
.fc-status-pill.st-pending {
  background: #e2e8f0;
  color: #64748b;
}
.fc-status-pill.st-success {
  background: #dcfce7;
  color: #15803d;
}
.fc-status-pill.st-failed {
  background: #fee2e2;
  color: #b91c1c;
}
.fc-status-pill.st-skipped {
  background: #e2e8f0;
  color: #475569;
}
.fc-status-pill.st-running {
  background: #dbeafe;
  color: #1d4ed8;
}
.fc-status-pill.st-retrying {
  background: #fef3c7;
  color: #b45309;
}
.fc-node-title {
  font-size: 13px;
  font-weight: 700;
  color: #0f172a;
  line-height: 1.35;
  padding-right: 16px;
}
.fc-node-id {
  margin-top: 3px;
  font-size: 11px;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  color: #94a3b8;
}
.fc-handle {
  width: 10px;
  height: 10px;
  border: 2px solid #ffffff;
  background: #475569;
}
.branch-badge {
  position: absolute;
  right: 10px;
  font-size: 10px;
  font-weight: 800;
  line-height: 1;
  pointer-events: none;
}
.branch-true {
  top: calc(34% - 5px);
  color: #15803d;
}
.branch-false {
  top: calc(72% - 5px);
  color: #b91c1c;
}
</style>
