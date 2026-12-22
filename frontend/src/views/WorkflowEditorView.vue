<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, shallowRef } from 'vue'
import { onBeforeRouteLeave, useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { VueFlow, useVueFlow, type Connection, type Edge, type Node } from '@vue-flow/core'
import { Background } from '@vue-flow/background'
import { Controls } from '@vue-flow/controls'
import { MiniMap } from '@vue-flow/minimap'
import WorkflowNodeCard from '@/components/flow/WorkflowNodeCard.vue'
import { getWorkflowApi, saveWorkflowDraftApi } from '@/api/workflow'
import {
  dryRunWorkflowApi,
  getExecutionDetailApi,
  listExecutionsApi,
  resumeExecutionApi,
  subscribeExecutionStream,
  validateWorkflowApi
} from '@/api/execution'
import type {
  ExecutionDetail,
  ExecutionRunStatus,
  ExecutionStreamEvent,
  ExecutionSummary,
  FlowGraphJson,
  FlowNodeType,
  NodeExecutionSnapshot,
  NodeRunStatus,
  WorkflowDetail
} from '@/types/workflow'

interface PaletteItem {
  type: FlowNodeType
  label: string
  category: string
  accent: string
  implemented: boolean
  defaultConfig: Record<string, unknown>
}

const NODE_PALETTE: PaletteItem[] = [
  {
    type: 'MANUAL_TRIGGER',
    label: '手动触发',
    category: '触发器',
    accent: '#3b82f6',
    implemented: true,
    defaultConfig: {}
  },
  {
    type: 'CONDITION_IF',
    label: 'IF 条件分支',
    category: '控制流',
    accent: '#f59e0b',
    implemented: true,
    defaultConfig: { expression: 'trigger.score >= 60' }
  },
  {
    type: 'HTTP_REQUEST',
    label: 'HTTP 请求',
    category: '动作',
    accent: '#10b981',
    implemented: true,
    defaultConfig: {
      method: 'GET',
      url: 'https://httpbin.org/get',
      timeoutMs: 5000,
      maxRetries: 0,
      retryBackoffMs: 500,
      failOnHttpError: false
    }
  },
  {
    type: 'CRON_TRIGGER',
    label: '定时触发',
    category: '触发器',
    accent: '#2563eb',
    implemented: false,
    defaultConfig: { cron: '0 0 9 * * ?' }
  },
  {
    type: 'WEBHOOK_TRIGGER',
    label: 'Webhook 触发',
    category: '触发器',
    accent: '#1d4ed8',
    implemented: false,
    defaultConfig: {}
  },
  {
    type: 'DELAY',
    label: '延时等待',
    category: '控制流',
    accent: '#d97706',
    implemented: false,
    defaultConfig: { delayMs: 1000 }
  },
  {
    type: 'LLM_CHAT',
    label: '大模型对话',
    category: '动作',
    accent: '#8b5cf6',
    implemented: false,
    defaultConfig: { model: 'gpt-4o-mini', prompt: '请总结以下内容：{{trigger.body}}' }
  },
  {
    type: 'NOTIFY',
    label: '消息通知',
    category: '动作',
    accent: '#ec4899',
    implemented: false,
    defaultConfig: { channel: 'WEBHOOK', message: 'FlowCraft 通知' }
  }
]

const route = useRoute()
const router = useRouter()
const workflowId = Number(route.params.id)

const loading = ref(false)
const saving = ref(false)
const validating = ref(false)
const running = ref(false)
const resuming = ref(false)
const isDirty = ref(false)

const workflow = ref<WorkflowDetail | null>(null)
const workflowName = ref('')
const workflowDesc = ref('')

const nodes = shallowRef<Node[]>([])
const edges = shallowRef<Edge[]>([])
const selectedNodeId = ref<string | null>(null)
const configJsonText = ref('{}')

// Dry-run dialog, SSE streaming & execution result drawer state
const dryRunDialogVisible = ref(false)
const triggerPayloadText = ref('{\n  "score": 85,\n  "service": "flowcraft"\n}')
const drawerVisible = ref(false)
const drawerTab = ref<'detail' | 'history'>('detail')
const activeExecution = ref<ExecutionDetail | null>(null)
const executionHistory = ref<ExecutionSummary[]>([])
const historyLoading = ref(false)
const isStreaming = ref(false)

let idFallbackSeq = 0
let closeActiveStream: (() => void) | null = null
let fallbackPollTimer: number | null = null

const { onConnect, addEdges, onEdgesChange } = useVueFlow()

function generateShortId(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID().replace(/-/g, '').slice(0, 8)
  }
  idFallbackSeq += 1
  return `${Date.now().toString(36)}_${idFallbackSeq}`
}

function markDirty() {
  if (!loading.value) {
    isDirty.value = true
  }
}

onConnect((params: Connection) => {
  const handle = params.sourceHandle || undefined
  const label = handle === 'true' ? 'true' : handle === 'false' ? 'false' : undefined
  const stroke = handle === 'true' ? '#10b981' : handle === 'false' ? '#ef4444' : '#64748b'

  addEdges([
    {
      ...params,
      id: `edge_${params.source}_${params.target}_${generateShortId()}`,
      label,
      animated: true,
      style: { stroke, strokeWidth: 2 }
    }
  ])
  markDirty()
})

onEdgesChange((changes) => {
  if (changes.some((c) => c.type === 'remove')) {
    markDirty()
  }
})

const selectedNode = computed(() => nodes.value.find((n) => n.id === selectedNodeId.value) || null)

const canResumeActiveExecution = computed(
  () => activeExecution.value?.status === 'FAILED' && !isStreaming.value && !running.value
)

function isTerminalStatus(status: string | null | undefined): boolean {
  return status === 'SUCCESS' || status === 'FAILED' || status === 'CANCELED'
}

function colorOf(type: FlowNodeType): string {
  return NODE_PALETTE.find((p) => p.type === type)?.accent || '#475569'
}

function hydrateGraph(rawJson: string) {
  try {
    const parsed = JSON.parse(rawJson) as FlowGraphJson
    nodes.value = (parsed.nodes || []).map((n) => ({
      id: n.id,
      type: 'flowNode',
      position: n.position || { x: 120, y: 120 },
      data: {
        nodeType: n.type,
        displayLabel: n.label,
        accent: colorOf(n.type),
        config: n.config || {},
        runStatus: null,
        durationMs: null,
        attemptCount: null,
        reused: false
      }
    }))
    edges.value = (parsed.edges || []).map((e) => {
      const handle = e.sourceHandle || undefined
      const stroke = handle === 'true' ? '#10b981' : handle === 'false' ? '#ef4444' : '#64748b'
      return {
        id: e.id,
        source: e.source,
        target: e.target,
        sourceHandle: handle,
        targetHandle: e.targetHandle || undefined,
        label: e.label || (handle === 'true' || handle === 'false' ? handle : undefined),
        animated: true,
        style: { stroke, strokeWidth: 2 }
      }
    })
  } catch {
    nodes.value = []
    edges.value = []
  }
}

function serializeGraph(): string {
  const graph: FlowGraphJson = {
    nodes: nodes.value.map((n) => ({
      id: n.id,
      type: (n.data?.nodeType as FlowNodeType) || 'HTTP_REQUEST',
      label: String(n.data?.displayLabel || n.id),
      position: { x: Math.round(n.position.x), y: Math.round(n.position.y) },
      config: (n.data?.config as Record<string, unknown>) || {}
    })),
    edges: edges.value.map((e) => ({
      id: e.id,
      source: e.source,
      target: e.target,
      sourceHandle: e.sourceHandle ?? null,
      targetHandle: e.targetHandle ?? null,
      label: typeof e.label === 'string' ? e.label : undefined
    }))
  }
  return JSON.stringify(graph)
}

function applyExecutionOverlay(detail: ExecutionDetail | null) {
  const map = new Map<string, NodeExecutionSnapshot>()
  detail?.nodes.forEach((n) => map.set(n.nodeId, n))

  nodes.value = nodes.value.map((node) => {
    const snap = map.get(node.id)
    return {
      ...node,
      data: {
        ...node.data,
        runStatus: snap ? snap.status : null,
        durationMs: snap ? snap.durationMs : null,
        attemptCount: snap ? snap.attemptCount : null,
        reused: snap ? Boolean(snap.reused) : false
      }
    }
  })
}

function applyLiveStreamEvent(evt: ExecutionStreamEvent) {
  if (!activeExecution.value || activeExecution.value.id !== evt.executionId) {
    return
  }

  if (evt.eventType === 'EXECUTION_FINISHED') {
    activeExecution.value = {
      ...activeExecution.value,
      status: evt.status as ExecutionRunStatus,
      durationMs: evt.durationMs ?? activeExecution.value.durationMs,
      errorMessage: evt.message ?? activeExecution.value.errorMessage
    }
    return
  }

  if (!evt.nodeId) {
    return
  }

  const nextStatus = evt.status as NodeRunStatus
  activeExecution.value = {
    ...activeExecution.value,
    nodes: activeExecution.value.nodes.map((snap) => {
      if (snap.nodeId !== evt.nodeId) {
        return snap
      }
      return {
        ...snap,
        status: nextStatus,
        attemptCount: evt.attemptCount ?? snap.attemptCount,
        reused: evt.reused ?? snap.reused,
        durationMs: evt.durationMs ?? snap.durationMs,
        errorMessage: evt.eventType === 'NODE_COMPLETED' ? null : (evt.message ?? snap.errorMessage)
      }
    })
  }

  nodes.value = nodes.value.map((node) => {
    if (node.id !== evt.nodeId) {
      return node
    }
    return {
      ...node,
      data: {
        ...node.data,
        runStatus: nextStatus,
        durationMs: evt.durationMs ?? node.data.durationMs,
        attemptCount: evt.attemptCount ?? node.data.attemptCount,
        reused: evt.reused ?? node.data.reused
      }
    }
  })
}

function stopStreamAndPolling() {
  if (closeActiveStream) {
    closeActiveStream()
    closeActiveStream = null
  }
  if (fallbackPollTimer !== null) {
    window.clearInterval(fallbackPollTimer)
    fallbackPollTimer = null
  }
  isStreaming.value = false
}

async function finalizeExecutionView(executionId: number, notifyToast: boolean) {
  stopStreamAndPolling()
  try {
    const finalDetail = await getExecutionDetailApi(executionId)
    activeExecution.value = finalDetail
    applyExecutionOverlay(finalDetail)
    if (notifyToast) {
      const actionLabel = finalDetail.triggerType === 'RESUME' ? '断点续跑' : '试运行'
      if (finalDetail.status === 'SUCCESS') {
        ElMessage.success(`${actionLabel}成功（耗时 ${finalDetail.durationMs ?? 0}ms）`)
      } else {
        ElMessage.error(`${actionLabel}失败：${finalDetail.errorMessage || '请查看节点详情'}`)
      }
    }
    if (drawerTab.value === 'history') {
      await refreshHistory()
    }
  } catch {
    // Error toast is already surfaced by axios interceptor
  }
}

function startFallbackPolling(executionId: number) {
  if (fallbackPollTimer !== null) {
    return
  }
  let attempts = 0
  const maxAttempts = 60
  isStreaming.value = true
  fallbackPollTimer = window.setInterval(async () => {
    attempts += 1
    try {
      const latest = await getExecutionDetailApi(executionId)
      activeExecution.value = latest
      applyExecutionOverlay(latest)
      if (isTerminalStatus(latest.status) || attempts >= maxAttempts) {
        await finalizeExecutionView(executionId, isTerminalStatus(latest.status))
      }
    } catch {
      stopStreamAndPolling()
    }
  }, 1000)
}

async function startTrackingExecution(initialDetail: ExecutionDetail) {
  stopStreamAndPolling()
  activeExecution.value = initialDetail
  applyExecutionOverlay(initialDetail)
  drawerTab.value = 'detail'
  drawerVisible.value = true

  if (isTerminalStatus(initialDetail.status)) {
    const actionLabel = initialDetail.triggerType === 'RESUME' ? '断点续跑' : '试运行'
    if (initialDetail.status === 'SUCCESS') {
      ElMessage.success(`${actionLabel}成功（耗时 ${initialDetail.durationMs ?? 0}ms）`)
    } else {
      ElMessage.error(`${actionLabel}失败：${initialDetail.errorMessage || '请查看节点详情'}`)
    }
    return
  }

  isStreaming.value = true
  try {
    closeActiveStream = await subscribeExecutionStream(initialDetail.id, {
      onSnapshot: (snapshot) => {
        activeExecution.value = snapshot
        applyExecutionOverlay(snapshot)
        if (isTerminalStatus(snapshot.status)) {
          void finalizeExecutionView(snapshot.id, true)
        }
      },
      onEvent: (evt) => {
        applyLiveStreamEvent(evt)
      },
      onFinish: () => {
        void finalizeExecutionView(initialDetail.id, true)
      },
      onError: () => {
        closeActiveStream = null
        startFallbackPolling(initialDetail.id)
      }
    })
  } catch {
    // Failed to obtain SSE ticket or open stream -> gracefully fall back to polling
    startFallbackPolling(initialDetail.id)
  }
}

function addNodeFromPalette(item: PaletteItem) {
  if (!item.implemented) {
    ElMessage.info(`「${item.label}」节点计划在 M4 阶段接入`)
    return
  }
  const id = `${item.type.toLowerCase()}_${generateShortId()}`
  const offset = nodes.value.length * 42
  nodes.value = [
    ...nodes.value,
    {
      id,
      type: 'flowNode',
      position: { x: 140 + (offset % 420), y: 120 + (offset % 220) },
      data: {
        nodeType: item.type,
        displayLabel: item.label,
        accent: item.accent,
        config: { ...item.defaultConfig },
        runStatus: null,
        durationMs: null,
        attemptCount: null,
        reused: false
      }
    }
  ]
  markDirty()
}

function handleNodeClick(event: { node: Node }) {
  selectedNodeId.value = event.node.id
  configJsonText.value = JSON.stringify(event.node.data?.config || {}, null, 2)
}

function updateSelectedNodeLabel(newLabel: string) {
  const targetId = selectedNodeId.value
  if (!targetId) return
  nodes.value = nodes.value.map((n) =>
    n.id === targetId
      ? {
          ...n,
          data: {
            ...n.data,
            displayLabel: newLabel
          }
        }
      : n
  )
  markDirty()
}

function applyInspectorChanges() {
  const targetId = selectedNodeId.value
  if (!targetId) return
  try {
    const parsedConfig = JSON.parse(configJsonText.value)
    if (typeof parsedConfig !== 'object' || parsedConfig === null || Array.isArray(parsedConfig)) {
      ElMessage.error('节点配置必须是一个 JSON 对象（例如 {"timeoutMs": 5000}）')
      return
    }
    nodes.value = nodes.value.map((n) =>
      n.id === targetId
        ? {
            ...n,
            data: {
              ...n.data,
              config: parsedConfig as Record<string, unknown>
            }
          }
        : n
    )
    markDirty()
    ElMessage.success('节点配置已更新到画布')
  } catch {
    ElMessage.error('节点配置不是合法 JSON')
  }
}

function removeSelectedNode() {
  if (!selectedNodeId.value) return
  const targetId = selectedNodeId.value
  nodes.value = nodes.value.filter((n) => n.id !== targetId)
  edges.value = edges.value.filter((e) => e.source !== targetId && e.target !== targetId)
  selectedNodeId.value = null
  markDirty()
}

async function persistDraftSilently(): Promise<boolean> {
  if (!workflowName.value.trim()) {
    ElMessage.warning('工作流名称不能为空')
    return false
  }
  workflow.value = await saveWorkflowDraftApi(workflowId, {
    name: workflowName.value.trim(),
    description: workflowDesc.value.trim(),
    draftGraphJson: serializeGraph()
  })
  isDirty.value = false
  return true
}

async function handleSaveDraft() {
  saving.value = true
  try {
    const ok = await persistDraftSilently()
    if (ok) ElMessage.success('草稿已保存')
  } finally {
    saving.value = false
  }
}

async function handleValidate() {
  validating.value = true
  try {
    const ok = await persistDraftSilently()
    if (!ok) return
    const res = await validateWorkflowApi(workflowId)
    ElMessage.success(
      `DAG 校验通过：${res.nodeCount} 个节点，${res.edgeCount} 条边，拓扑序 [${res.topologicalOrder.join(' → ')}]`
    )
  } finally {
    validating.value = false
  }
}

async function handleConfirmDryRun() {
  let parsedPayload: Record<string, unknown> = {}
  const trimmed = triggerPayloadText.value.trim()
  if (trimmed) {
    try {
      const obj = JSON.parse(trimmed)
      if (typeof obj !== 'object' || obj === null || Array.isArray(obj)) {
        ElMessage.error('触发入参必须是一个 JSON 对象')
        return
      }
      parsedPayload = obj as Record<string, unknown>
    } catch {
      ElMessage.error('触发入参 JSON 格式不正确')
      return
    }
  }

  running.value = true
  try {
    const ok = await persistDraftSilently()
    if (!ok) return
    const initial = await dryRunWorkflowApi(workflowId, parsedPayload, true)
    dryRunDialogVisible.value = false
    await startTrackingExecution(initial)
  } finally {
    running.value = false
  }
}

async function handleResumeExecution() {
  if (!activeExecution.value || activeExecution.value.status !== 'FAILED') {
    return
  }
  const parentId = activeExecution.value.id
  resuming.value = true
  try {
    const ok = await persistDraftSilently()
    if (!ok) return
    const resumed = await resumeExecutionApi(parentId, {}, true)
    await startTrackingExecution(resumed)
  } finally {
    resuming.value = false
  }
}

async function openHistoryDrawer() {
  drawerVisible.value = true
  drawerTab.value = 'history'
  await refreshHistory()
}

async function refreshHistory() {
  historyLoading.value = true
  try {
    executionHistory.value = await listExecutionsApi(workflowId, 20)
  } finally {
    historyLoading.value = false
  }
}

async function inspectHistoryRow(row: ExecutionSummary) {
  const detail = await getExecutionDetailApi(row.id)
  if (isTerminalStatus(detail.status)) {
    stopStreamAndPolling()
    activeExecution.value = detail
    applyExecutionOverlay(detail)
    drawerTab.value = 'detail'
  } else {
    await startTrackingExecution(detail)
  }
}

function clearCanvasOverlay() {
  stopStreamAndPolling()
  applyExecutionOverlay(null)
}

function statusTagType(status: string): 'success' | 'danger' | 'info' | 'warning' {
  if (status === 'SUCCESS') return 'success'
  if (status === 'FAILED') return 'danger'
  if (status === 'RUNNING' || status === 'RETRYING') return 'warning'
  return 'info'
}

function prettyJson(val: unknown): string {
  if (val === null || val === undefined) return 'null'
  if (typeof val === 'string') return val
  try {
    return JSON.stringify(val, null, 2)
  } catch {
    return String(val)
  }
}

function handleBeforeUnload(event: BeforeUnloadEvent) {
  if (isDirty.value) {
    event.preventDefault()
    event.returnValue = ''
  }
}

onBeforeRouteLeave(async () => {
  if (!isDirty.value) {
    stopStreamAndPolling()
    return true
  }
  try {
    await ElMessageBox.confirm('当前画布草稿有未保存的改动，确定离开编辑器吗？', '未保存提醒', {
      type: 'warning',
      confirmButtonText: '仍要离开',
      cancelButtonText: '留下保存'
    })
    stopStreamAndPolling()
    return true
  } catch {
    return false
  }
})

onMounted(async () => {
  window.addEventListener('beforeunload', handleBeforeUnload)
  loading.value = true
  try {
    const detail = await getWorkflowApi(workflowId)
    workflow.value = detail
    workflowName.value = detail.name
    workflowDesc.value = detail.description || ''
    hydrateGraph(detail.draftGraphJson)
    isDirty.value = false
  } finally {
    loading.value = false
  }
})

onUnmounted(() => {
  window.removeEventListener('beforeunload', handleBeforeUnload)
  stopStreamAndPolling()
})
</script>

<template>
  <div class="editor-layout" v-loading="loading">
    <header class="editor-toolbar">
      <div class="toolbar-left">
        <el-button text @click="router.push('/workflows')">← 返回列表</el-button>
        <el-input
          v-model="workflowName"
          placeholder="工作流名称"
          style="width: 240px"
          @input="markDirty"
        />
        <el-tag size="small" type="info">{{ workflow?.status || 'DRAFT' }}</el-tag>
        <el-tag v-if="isDirty" size="small" type="warning" effect="plain">未保存</el-tag>
        <el-tag v-if="isStreaming" size="small" type="primary" effect="light">● SSE 推流中</el-tag>
      </div>
      <div class="toolbar-right">
        <el-button @click="openHistoryDrawer">运行历史</el-button>
        <el-button :loading="validating" @click="handleValidate">校验 DAG</el-button>
        <el-button type="success" plain :disabled="isStreaming" @click="dryRunDialogVisible = true">
          ▶ 试运行
        </el-button>
        <el-button type="primary" :loading="saving" @click="handleSaveDraft">保存草稿</el-button>
      </div>
    </header>

    <div class="editor-body">
      <aside class="palette-panel">
        <div class="panel-title">节点组件库</div>
        <p class="panel-hint">点击可用节点添加到画布；IF 节点右侧绿点为 true、红点为 false</p>
        <div class="palette-list">
          <button
            v-for="item in NODE_PALETTE"
            :key="item.type"
            type="button"
            class="palette-item"
            :class="{ 'is-planned': !item.implemented }"
            @click="addNodeFromPalette(item)"
          >
            <span class="dot" :style="{ backgroundColor: item.accent }" />
            <div class="item-body">
              <div class="item-head">
                <span class="item-label">{{ item.label }}</span>
                <span v-if="!item.implemented" class="planned-badge">M4 开发中</span>
              </div>
              <div class="item-cat">{{ item.category }} · {{ item.type }}</div>
            </div>
          </button>
        </div>
      </aside>

      <section class="canvas-panel">
        <VueFlow
          v-model:nodes="nodes"
          v-model:edges="edges"
          fit-view-on-init
          @node-click="handleNodeClick"
          @node-drag-stop="markDirty"
          @pane-click="selectedNodeId = null"
        >
          <template #node-flowNode="nodeProps">
            <WorkflowNodeCard
              :id="nodeProps.id"
              :data="nodeProps.data"
              :selected="nodeProps.selected"
            />
          </template>
          <Background pattern-color="#cbd5e1" :gap="18" />
          <Controls />
          <MiniMap />
        </VueFlow>
      </section>

      <aside class="inspector-panel">
        <div class="panel-title">节点属性检查器</div>
        <div v-if="selectedNode" class="inspector-form">
          <div class="meta-row">
            <span>节点 ID（下游引用名）</span>
            <code>{{ selectedNode.id }}</code>
          </div>
          <div class="meta-row">
            <span>节点类型</span>
            <el-tag size="small">{{ selectedNode.data.nodeType }}</el-tag>
          </div>
          <el-alert
            v-if="selectedNode.data.nodeType === 'CONDITION_IF'"
            type="warning"
            :closable="false"
            title="表达式示例：trigger.score >= 60 && http_1.status == 200"
            style="margin-top: 8px"
          />
          <el-alert
            v-if="selectedNode.data.nodeType === 'HTTP_REQUEST'"
            type="info"
            :closable="false"
            title="支持 {{trigger.xxx}} 插值；可配 maxRetries / retryBackoffMs / nodeTimeoutMs"
            style="margin-top: 8px"
          />
          <el-form label-position="top" style="margin-top: 12px">
            <el-form-item label="显示名称">
              <el-input
                :model-value="selectedNode.data.displayLabel"
                @update:model-value="updateSelectedNodeLabel"
              />
            </el-form-item>
            <el-form-item label="节点配置 (JSON 对象)">
              <el-input v-model="configJsonText" type="textarea" :rows="11" style="font-family: monospace" />
            </el-form-item>
            <div class="inspector-actions">
              <el-button type="primary" size="small" @click="applyInspectorChanges">应用修改</el-button>
              <el-button type="danger" plain size="small" @click="removeSelectedNode">删除节点</el-button>
            </div>
          </el-form>
        </div>
        <el-empty v-else description="点击画布中的任意节点进行配置" :image-size="72" />
      </aside>
    </div>

    <el-dialog v-model="dryRunDialogVisible" title="手动试运行（自动保存并实时推送进度）" width="520px">
      <el-form label-position="top">
        <el-form-item label="触发入参 Payload (JSON 对象，下游通过 {{trigger.xxx}} 引用)">
          <el-input
            v-model="triggerPayloadText"
            type="textarea"
            :rows="7"
            style="font-family: monospace"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dryRunDialogVisible = false">取消</el-button>
        <el-button type="success" :loading="running" @click="handleConfirmDryRun">异步执行并追踪</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="drawerVisible" title="执行结果与实时快照" size="580px">
      <el-tabs v-model="drawerTab" @tab-change="(tab: string | number) => tab === 'history' && refreshHistory()">
        <el-tab-pane label="本次节点快照" name="detail">
          <div v-if="activeExecution">
            <div class="exec-summary-bar">
              <div class="exec-summary-left">
                <span>执行 #{{ activeExecution.id }}</span>
                <el-tag :type="statusTagType(activeExecution.status)" size="small">
                  {{ activeExecution.status }}
                </el-tag>
                <el-tag
                  v-if="activeExecution.parentExecutionId"
                  size="small"
                  type="info"
                  effect="plain"
                >
                  续跑自 #{{ activeExecution.parentExecutionId }}
                </el-tag>
                <span v-if="!isStreaming">耗时 {{ activeExecution.durationMs ?? 0 }} ms</span>
                <span v-else class="live-hint">实时追踪中…</span>
              </div>
              <div class="exec-summary-actions">
                <el-button
                  v-if="canResumeActiveExecution"
                  type="warning"
                  size="small"
                  :loading="resuming"
                  @click="handleResumeExecution"
                >
                  ↻ 从失败节点断点续跑
                </el-button>
                <el-button text size="small" @click="clearCanvasOverlay">清除高亮</el-button>
              </div>
            </div>

            <el-alert
              v-if="activeExecution.errorMessage"
              type="error"
              :closable="false"
              :title="activeExecution.errorMessage"
              style="margin-bottom: 14px"
            />

            <el-collapse>
              <el-collapse-item
                v-for="nodeSnap in activeExecution.nodes"
                :key="nodeSnap.id"
                :name="nodeSnap.nodeId"
              >
                <template #title>
                  <div class="snap-title">
                    <el-tag :type="statusTagType(nodeSnap.status)" size="small">{{ nodeSnap.status }}</el-tag>
                    <el-tag v-if="nodeSnap.reused" size="small" effect="plain" type="primary">复用</el-tag>
                    <el-tag v-if="(nodeSnap.attemptCount ?? 0) > 1" size="small" effect="plain" type="warning">
                      {{ nodeSnap.attemptCount }} 次尝试
                    </el-tag>
                    <strong>{{ nodeSnap.nodeName }}</strong>
                    <code class="snap-id">{{ nodeSnap.nodeId }}</code>
                    <span class="snap-ms">{{ nodeSnap.durationMs ?? 0 }}ms</span>
                  </div>
                </template>
                <div class="snap-detail">
                  <div v-if="nodeSnap.selectedHandle" class="snap-meta">
                    路由分支：<code>{{ nodeSnap.selectedHandle }}</code>
                  </div>
                  <div v-if="nodeSnap.errorMessage" class="snap-err">{{ nodeSnap.errorMessage }}</div>
                  <div class="snap-label">Input（解析后入参，敏感请求头已脱敏）</div>
                  <pre class="json-pre">{{ prettyJson(nodeSnap.input) }}</pre>
                  <div class="snap-label">Output（节点输出）</div>
                  <pre class="json-pre">{{ prettyJson(nodeSnap.output) }}</pre>
                </div>
              </el-collapse-item>
            </el-collapse>
          </div>
          <el-empty v-else description="点击右上角「试运行」或从历史记录中查看执行快照" />
        </el-tab-pane>

        <el-tab-pane label="历史执行记录" name="history">
          <div v-loading="historyLoading">
            <el-empty v-if="!historyLoading && executionHistory.length === 0" description="暂无运行记录" />
            <el-table v-else :data="executionHistory" size="small" style="width: 100%">
              <el-table-column prop="id" label="ID" width="64" />
              <el-table-column prop="triggerType" label="触发方式" width="88" />
              <el-table-column prop="status" label="状态" width="94">
                <template #default="{ row }">
                  <el-tag :type="statusTagType(row.status)" size="small">{{ row.status }}</el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="durationMs" label="耗时(ms)" width="82" />
              <el-table-column prop="createdAt" label="时间" min-width="142" />
              <el-table-column label="操作" width="70">
                <template #default="{ row }">
                  <el-button link type="primary" size="small" @click="inspectHistoryRow(row)">查看</el-button>
                </template>
              </el-table-column>
            </el-table>
          </div>
        </el-tab-pane>
      </el-tabs>
    </el-drawer>
  </div>
</template>

<style scoped>
.editor-layout {
  display: flex;
  flex-direction: column;
  height: 100%;
}
.editor-toolbar {
  height: 58px;
  background: #ffffff;
  border-bottom: 1px solid var(--fc-border);
  padding: 0 18px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-shrink: 0;
}
.toolbar-left,
.toolbar-right {
  display: flex;
  align-items: center;
  gap: 10px;
}
.editor-body {
  flex: 1;
  display: flex;
  min-height: 0;
}
.palette-panel {
  width: 256px;
  background: #ffffff;
  border-right: 1px solid var(--fc-border);
  padding: 16px;
  overflow-y: auto;
}
.inspector-panel {
  width: 316px;
  background: #ffffff;
  border-left: 1px solid var(--fc-border);
  padding: 16px;
  overflow-y: auto;
}
.canvas-panel {
  flex: 1;
  min-width: 0;
  background: #f8fafc;
}
.panel-title {
  font-weight: 700;
  font-size: 14px;
  margin-bottom: 6px;
}
.panel-hint {
  font-size: 12px;
  color: var(--fc-muted);
  margin: 0 0 14px;
  line-height: 1.4;
}
.palette-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.palette-item {
  width: 100%;
  text-align: left;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 12px;
  border-radius: 10px;
  border: 1px solid var(--fc-border);
  background: #f8fafc;
  cursor: pointer;
  transition: border-color 0.15s, background 0.15s, opacity 0.15s;
}
.palette-item:hover {
  border-color: var(--fc-primary);
  background: #eff6ff;
}
.palette-item.is-planned {
  opacity: 0.6;
  border-style: dashed;
  cursor: not-allowed;
}
.palette-item.is-planned:hover {
  border-color: var(--fc-border);
  background: #f8fafc;
}
.dot {
  width: 10px;
  height: 10px;
  border-radius: 50%;
  flex-shrink: 0;
}
.item-body {
  flex: 1;
  min-width: 0;
}
.item-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}
.item-label {
  font-size: 13px;
  font-weight: 600;
  color: var(--fc-text);
}
.planned-badge {
  font-size: 10px;
  font-weight: 600;
  color: #64748b;
  background: #e2e8f0;
  padding: 1px 5px;
  border-radius: 4px;
  white-space: nowrap;
}
.item-cat {
  font-size: 11px;
  color: var(--fc-muted);
}
.meta-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
  color: var(--fc-muted);
  margin-bottom: 8px;
}
.inspector-actions {
  display: flex;
  gap: 8px;
}
.exec-summary-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
  font-size: 13px;
  margin-bottom: 14px;
  padding: 10px 12px;
  background: #f8fafc;
  border-radius: 8px;
}
.exec-summary-left,
.exec-summary-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.live-hint {
  color: #2563eb;
  font-weight: 600;
}
.snap-title {
  display: flex;
  align-items: center;
  gap: 6px;
  width: 100%;
  padding-right: 10px;
}
.snap-id {
  color: #64748b;
  font-size: 12px;
}
.snap-ms {
  margin-left: auto;
  font-size: 12px;
  color: #64748b;
}
.snap-detail {
  padding: 4px 0;
}
.snap-meta {
  font-size: 12px;
  color: #475569;
  margin-bottom: 6px;
}
.snap-label {
  font-size: 12px;
  font-weight: 600;
  color: #475569;
  margin: 8px 0 4px;
}
.snap-err {
  background: #fef2f2;
  color: #b91c1c;
  padding: 8px 10px;
  border-radius: 6px;
  font-size: 12px;
  margin-bottom: 8px;
}
.json-pre {
  margin: 0;
  padding: 10px;
  background: #0f172a;
  color: #e2e8f0;
  border-radius: 8px;
  font-size: 12px;
  overflow-x: auto;
  max-height: 220px;
}
</style>
