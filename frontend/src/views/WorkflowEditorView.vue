<script setup lang="ts">
import { computed, onMounted, ref, shallowRef } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { VueFlow, useVueFlow, type Connection, type Edge, type Node } from '@vue-flow/core'
import { Background } from '@vue-flow/background'
import { Controls } from '@vue-flow/controls'
import { MiniMap } from '@vue-flow/minimap'
import { getWorkflowApi, saveWorkflowDraftApi } from '@/api/workflow'
import type { FlowGraphJson, FlowNodeType, WorkflowDetail } from '@/types/workflow'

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
  { type: 'CONDITION_IF', label: 'IF 条件分支', category: '控制流', accent: '#f59e0b', defaultConfig: { expression: 'true' } },
  { type: 'DELAY', label: '延时等待', category: '控制流', accent: '#d97706', defaultConfig: { delayMs: 1000 } },
  {
    type: 'HTTP_REQUEST',
    label: 'HTTP 请求',
    category: '动作',
    accent: '#10b981',
    defaultConfig: { method: 'GET', url: 'https://httpbin.org/get', timeoutMs: 5000 }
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
const workflow = ref<WorkflowDetail | null>(null)
const workflowName = ref('')
const workflowDesc = ref('')

const nodes = shallowRef<Node[]>([])
const edges = shallowRef<Edge[]>([])
const selectedNodeId = ref<string | null>(null)
const configJsonText = ref('{}')

const { onConnect, addEdges } = useVueFlow()

onConnect((params: Connection) => {
  addEdges([
    {
      ...params,
      id: `edge_${params.source}_${params.target}_${Date.now()}`,
      animated: true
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
      position: n.position || { x: 120, y: 120 },
      label: `[${n.type}] ${n.label}`,
      style: {
        border: `2px solid ${colorOf(n.type)}`,
        background: '#ffffff',
        padding: '10px 14px',
        fontSize: '13px',
        fontWeight: '600',
        minWidth: '170px'
      },
      data: {
        nodeType: n.type,
        displayLabel: n.label,
        config: n.config || {}
      }
    }))
    edges.value = (parsed.edges || []).map((e) => ({
      id: e.id,
      source: e.source,
      target: e.target,
      sourceHandle: e.sourceHandle ?? undefined,
      targetHandle: e.targetHandle ?? undefined,
      label: e.label,
      animated: true
    }))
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
      label: String(n.data?.displayLabel || n.label || n.id),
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

function addNodeFromPalette(item: PaletteItem) {
  const id = `${item.type.toLowerCase()}_${Date.now().toString().slice(-4)}`
  const offset = nodes.value.length * 36
  nodes.value = [
    ...nodes.value,
    {
      id,
      position: { x: 160 + (offset % 320), y: 120 + (offset % 220) },
      label: `[${item.type}] ${item.label}`,
      style: {
        border: `2px solid ${item.accent}`,
        background: '#ffffff',
        padding: '10px 14px',
        fontSize: '13px',
        fontWeight: '600',
        minWidth: '170px'
      },
      data: {
        nodeType: item.type,
        displayLabel: item.label,
        config: { ...item.defaultConfig }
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
    target.data.config = parsedConfig
    target.label = `[${target.data.nodeType}] ${target.data.displayLabel}`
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

async function handleSaveDraft() {
  if (!workflowName.value.trim()) {
    ElMessage.warning('工作流名称不能为空')
    return
  }
  saving.value = true
  try {
    workflow.value = await saveWorkflowDraftApi(workflowId, {
      name: workflowName.value.trim(),
      description: workflowDesc.value.trim(),
      draftGraphJson: serializeGraph()
    })
    ElMessage.success('草稿已保存')
  } finally {
    saving.value = false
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
        <el-input v-model="workflowName" placeholder="工作流名称" style="width: 260px" />
        <el-tag size="small" type="info">{{ workflow?.status || 'DRAFT' }}</el-tag>
      </div>
      <div class="toolbar-right">
        <el-button type="primary" :loading="saving" @click="handleSaveDraft">保存草稿</el-button>
      </div>
    </header>

    <div class="editor-body">
      <aside class="palette-panel">
        <div class="panel-title">节点组件库</div>
        <p class="panel-hint">点击节点添加到画布，拖拽端口完成连线</p>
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
          <Background pattern-color="#cbd5e1" :gap="18" />
          <Controls />
          <MiniMap />
        </VueFlow>
      </section>

      <aside class="inspector-panel">
        <div class="panel-title">节点属性检查器</div>
        <div v-if="selectedNode" class="inspector-form">
          <div class="meta-row">
            <span>节点 ID</span>
            <code>{{ selectedNode.id }}</code>
          </div>
          <div class="meta-row">
            <span>节点类型</span>
            <el-tag size="small">{{ selectedNode.data.nodeType }}</el-tag>
          </div>
          <el-form label-position="top" style="margin-top: 12px">
            <el-form-item label="显示名称">
              <el-input v-model="selectedNode.data.displayLabel" />
            </el-form-item>
            <el-form-item label="节点配置 (JSON)">
              <el-input v-model="configJsonText" type="textarea" :rows="10" style="font-family: monospace" />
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
  gap: 12px;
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
  width: 300px;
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
</style>
