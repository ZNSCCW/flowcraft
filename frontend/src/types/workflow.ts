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
