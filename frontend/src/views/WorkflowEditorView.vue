<script setup lang="ts">
import { computed, onMounted, ref, shallowRef } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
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
  validateWorkflowApi
} from '@/api/execution'
import type {
  ExecutionDetail,
  ExecutionSummary,
  FlowGraphJson,
  FlowNodeType,
  NodeExecutionSnapshot,
  WorkflowDetail
} from '@/types/workflow'

interface PaletteItem {
  type: FlowNodeType
  label: string
  category: string
  accent: string
  defaultConfig: Record<string, unknown>
}

const NODE_PALETTE: PaletteItem[] = [
  { type: 'MANUAL_TRIGGER', label: '手动触发', category: '触发器', accent: '#3b82f6', defaultConfig: {} },
  { type: 'CRON_TRIGGER', label: '定时触发', category: '触发器', accent: '#2563eb', defaultConfig: { cron: '0 0 9 * * ?' } },
  { type: 'WEBHOOK_TRIGGER', label: 'Webhook 触发', category: '触发器', accent: '#1d4ed8', defaultConfig: {} },
  {
    type: 'CONDITION_IF',
    label: 'IF 条件分支',
    category: '控制流',
    accent: '#f59e0b',
    defaultConfig: { expression: 'trigger.score >= 60' }
  },
  { type: 'DELAY', label: '延时等待', category: '控制流', accent: '#d97706', defaultConfig: { delayMs: 1000 } },
  {
    type: 'HTTP_REQUEST',
    label: 'HTTP 请求',
    category: '动作',
    accent: '#10b981',
    defaultConfig: { method: 'GET', url: 'https://httpbin.org/get', timeoutMs: 5000, failOnHttpError: false }
  },
  {
    type: 'LLM_CHAT',
    label: '大模型对话',
    category: '动作',
    accent: '#8b5cf6',
    defaultConfig: { model: 'gpt-4o-mini', prompt: '请总结以下内容：{{trigger.body}}' }
  },
  {
    type: 'NOTIFY',
    label: '消息通知',
    category: '动作',
    accent: '#ec4899',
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

const workflow = ref<WorkflowDetail | null>(null)
const workflowName = ref('')
const workflowDesc = ref('')

const nodes = shallowRef<Node[]>([])
const edges = shallowRef<Edge[]>([])
const selectedNodeId = ref<string | null>(null)
const configJsonText = ref('{}')

// Dry-run dialog & execution result drawer state
const dryRunDialogVisible = ref(false)
const triggerPayloadText = ref('{\n  "score": 85,\n  "service": "flowcraft"\n}')
const drawerVisible = ref(false)
const drawerTab = ref<'detail' | 'history'>('detail')
const activeExecution = ref<ExecutionDetail | null>(null)
const executionHistory = ref<ExecutionSummary[]>([])
const historyLoading = ref(false)

const { onConnect, addEdges } = useVueFlow()

onConnect((params: Connection) => {
  const handle = params.sourceHandle || undefined
  const label = handle === 'true' ? 'true' : handle === 'false' ? 'false' : undefined
  const stroke = handle === 'true' ? '#10b981' : handle === 'false' ? '#ef4444' : '#64748b'

  addEdges([
    {
      ...params,
      id: `edge_${params.source}_${params.target}_${Date.now()}`,
      label,
      animated: true,
      style: { stroke, strokeWidth: 2 }
    }
  ])
})

const selectedNode = computed(() => nodes.value.find((n) => n.id === selectedNodeId.value) || null)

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
        durationMs: null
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
        durationMs: snap ? snap.durationMs : null
      }
    }
  })
}

function addNodeFromPalette(item: PaletteItem) {
  const id = `${item.type.toLowerCase()}_${Date.now().toString().slice(-4)}`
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
        durationMs: null
      }
    }
  ]
}

function handleNodeClick(event: { node: Node }) {
  selectedNodeId.value = event.node.id
  configJsonText.value = JSON.stringify(event.node.data?.config || {}, null, 2)
}

function applyInspectorChanges() {
  const target = selectedNode.value
  if (!target) return
  try {
    const parsedConfig = JSON.parse(configJsonText.value)
    target.data = {
      ...target.data,
      config: parsedConfig
    }
    nodes.value = [...nodes.value]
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
    const detail = await dryRunWorkflowApi(workflowId, parsedPayload)
    activeExecution.value = detail
    applyExecutionOverlay(detail)
    dryRunDialogVisible.value = false
    drawerTab.value = 'detail'
    drawerVisible.value = true
    if (detail.status === 'SUCCESS') {
      ElMessage.success(`试运行成功（耗时 ${detail.durationMs ?? 0}ms）`)
    } else {
      ElMessage.error(`试运行失败：${detail.errorMessage || '请查看节点详情'}`)
    }
  } finally {
    running.value = false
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
  activeExecution.value = detail
  applyExecutionOverlay(detail)
  drawerTab.value = 'detail'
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

onMounted(async () => {
  loading.value = true
  try {
    const detail = await getWorkflowApi(workflowId)
    workflow.value = detail
    workflowName.value = detail.name
    workflowDesc.value = detail.description || ''
    hydrateGraph(detail.draftGraphJson)
  } finally {
    loading.value = false
  }
})
</script>

<template>
  <div class="editor-layout" v-loading="loading">
    <header class="editor-toolbar">
      <div class="toolbar-left">
        <el-button text @click="router.push('/workflows')">← 返回列表</el-button>
        <el-input v-model="workflowName" placeholder="工作流名称" style="width: 240px" />
        <el-tag size="small" type="info">{{ workflow?.status || 'DRAFT' }}</el-tag>
      </div>
      <div class="toolbar-right">
        <el-button @click="openHistoryDrawer">运行历史</el-button>
        <el-button :loading="validating" @click="handleValidate">校验 DAG</el-button>
        <el-button type="success" plain @click="dryRunDialogVisible = true">▶ 试运行</el-button>
        <el-button type="primary" :loading="saving" @click="handleSaveDraft">保存草稿</el-button>
      </div>
    </header>

    <div class="editor-body">
      <aside class="palette-panel">
        <div class="panel-title">节点组件库</div>
        <p class="panel-hint">点击节点添加到画布；IF 节点右侧绿点为 true、红点为 false</p>
        <div class="palette-list">
          <button
            v-for="item in NODE_PALETTE"
            :key="item.type"
            type="button"
            class="palette-item"
            @click="addNodeFromPalette(item)"
          >
            <span class="dot" :style="{ backgroundColor: item.accent }" />
            <div>
              <div class="item-label">{{ item.label }}</div>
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
            title="表达式示例：trigger.score >= 60 或 http_1.status == 200"
            style="margin-top: 8px"
          />
          <el-alert
            v-if="selectedNode.data.nodeType === 'HTTP_REQUEST'"
            type="info"
            :closable="false"
            title="支持 {{trigger.xxx}} 或 {{上游节点ID.body.xxx}} 模板插值"
            style="margin-top: 8px"
          />
          <el-form label-position="top" style="margin-top: 12px">
            <el-form-item label="显示名称">
              <el-input v-model="selectedNode.data.displayLabel" />
            </el-form-item>
            <el-form-item label="节点配置 (JSON)">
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

    <el-dialog v-model="dryRunDialogVisible" title="手动试运行（自动保存当前草稿）" width="520px">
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
        <el-button type="success" :loading="running" @click="handleConfirmDryRun">立即执行</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="drawerVisible" title="执行结果与快照" size="560px">
      <el-tabs v-model="drawerTab" @tab-change="(tab: string | number) => tab === 'history' && refreshHistory()">
        <el-tab-pane label="本次节点快照" name="detail">
          <div v-if="activeExecution">
            <div class="exec-summary-bar">
              <span>执行 #{{ activeExecution.id }}</span>
              <el-tag :type="statusTagType(activeExecution.status)" size="small">
                {{ activeExecution.status }}
              </el-tag>
              <span>耗时 {{ activeExecution.durationMs ?? 0 }} ms</span>
              <el-button text size="small" @click="applyExecutionOverlay(null)">清除画布高亮</el-button>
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
                    <strong>{{ nodeSnap.nodeName }}</strong>
                    <code class="snap-id">{{ nodeSnap.nodeId }}</code>
                    <span class="snap-ms">{{ nodeSnap.durationMs ?? 0 }}ms</span>
                  </div>
                </template>
                <div class="snap-detail">
                  <div v-if="nodeSnap.errorMessage" class="snap-err">{{ nodeSnap.errorMessage }}</div>
                  <div class="snap-label">Input（解析后入参）</div>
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
              <el-table-column prop="id" label="ID" width="68" />
              <el-table-column prop="status" label="状态" width="95">
                <template #default="{ row }">
                  <el-tag :type="statusTagType(row.status)" size="small">{{ row.status }}</el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="durationMs" label="耗时(ms)" width="85" />
              <el-table-column prop="createdAt" label="时间" min-width="150" />
              <el-table-column label="操作" width="76">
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
  width: 248px;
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
  transition: border-color 0.15s, background 0.15s;
}
.palette-item:hover {
  border-color: var(--fc-primary);
  background: #eff6ff;
}
.dot {
  width: 10px;
  height: 10px;
  border-radius: 50%;
  flex-shrink: 0;
}
.item-label {
  font-size: 13px;
  font-weight: 600;
  color: var(--fc-text);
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
  gap: 12px;
  font-size: 13px;
  margin-bottom: 14px;
  padding: 10px 12px;
  background: #f8fafc;
  border-radius: 8px;
}
.snap-title {
  display: flex;
  align-items: center;
  gap: 8px;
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
