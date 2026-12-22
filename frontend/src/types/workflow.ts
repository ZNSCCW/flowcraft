export interface ApiResponse<T> {
  code: number
  message: string
  data: T
  timestamp: number
}

export interface UserProfile {
  id: number
  username: string
  nickname: string
  role: string
}

export interface AuthResponse {
  accessToken: string
  expiresIn: number
  user: UserProfile
}

export type FlowNodeType =
  | 'MANUAL_TRIGGER'
  | 'CRON_TRIGGER'
  | 'WEBHOOK_TRIGGER'
  | 'CONDITION_IF'
  | 'DELAY'
  | 'HTTP_REQUEST'
  | 'LLM_CHAT'
  | 'NOTIFY'

export interface FlowNodeDef {
  id: string
  type: FlowNodeType
  label: string
  position: { x: number; y: number }
  config: Record<string, unknown>
}

export interface FlowEdgeDef {
  id: string
  source: string
  target: string
  sourceHandle?: string | null
  targetHandle?: string | null
  label?: string
}

export interface FlowGraphJson {
  nodes: FlowNodeDef[]
  edges: FlowEdgeDef[]
}

export interface WorkflowSummary {
  id: number
  name: string
  description: string
  status: string
  publishedVersionId: number | null
  cronEnabled: boolean
  updatedAt: string
}

export interface WorkflowDetail {
  id: number
  name: string
  description: string
  status: string
  draftGraphJson: string
  publishedVersionId: number | null
  cronExpr: string | null
  cronEnabled: boolean
  webhookToken: string | null
  createdAt: string
  updatedAt: string
}

export type NodeRunStatus = 'PENDING' | 'RUNNING' | 'RETRYING' | 'SUCCESS' | 'FAILED' | 'SKIPPED'
export type ExecutionRunStatus = 'PENDING' | 'RUNNING' | 'SUCCESS' | 'FAILED' | 'CANCELED'

export interface ValidateGraphResponse {
  valid: boolean
  topologicalOrder: string[]
  entryNodeIds: string[]
  nodeCount: number
  edgeCount: number
}

export interface NodeExecutionSnapshot {
  id: number
  nodeId: string
  nodeName: string
  nodeType: FlowNodeType
  status: NodeRunStatus
  attemptCount: number
  reused: boolean
  selectedHandle?: string | null
  input: unknown
  output: unknown
  errorMessage: string | null
  startedAt: string | null
  finishedAt: string | null
  durationMs: number | null
}

export interface ExecutionSummary {
  id: number
  workflowId: number
  triggerType: string
  status: ExecutionRunStatus
  errorMessage: string | null
  startedAt: string | null
  finishedAt: string | null
  durationMs: number | null
  createdAt: string
}

export interface ExecutionDetail {
  id: number
  workflowId: number
  versionId: number | null
  triggerType: string
  parentExecutionId: number | null
  status: ExecutionRunStatus
  triggerPayload: unknown
  errorMessage: string | null
  startedAt: string | null
  finishedAt: string | null
  durationMs: number | null
  createdAt: string
  nodes: NodeExecutionSnapshot[]
}

export interface ResumeExecutionRequest {
  overrideTriggerPayload?: Record<string, unknown> | null
  forceRerunNodeIds?: string[] | null
}

export interface StreamTicketResponse {
  ticket: string
  expiresInSeconds: number
}

export type ExecutionStreamEventType =
  | 'EXECUTION_STARTED'
  | 'NODE_STARTED'
  | 'NODE_RETRYING'
  | 'NODE_COMPLETED'
  | 'NODE_SKIPPED'
  | 'NODE_FAILED'
  | 'EXECUTION_FINISHED'

export interface ExecutionStreamEvent {
  eventType: ExecutionStreamEventType
  executionId: number
  workflowId: number
  nodeId: string | null
  nodeName: string | null
  status: string
  attemptCount: number | null
  reused: boolean | null
  durationMs: number | null
  message: string | null
  timestamp: number
}
