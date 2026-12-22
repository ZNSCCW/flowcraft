import { http } from './http'
import type {
  ApiResponse,
  ExecutionDetail,
  ExecutionStreamEvent,
  ExecutionStreamEventType,
  ExecutionSummary,
  ResumeExecutionRequest,
  StreamTicketResponse,
  ValidateGraphResponse
} from '@/types/workflow'

export async function validateWorkflowApi(workflowId: number): Promise<ValidateGraphResponse> {
  const { data } = await http.post<ApiResponse<ValidateGraphResponse>>(`/workflows/${workflowId}/validate`)
  return data.data
}

export async function dryRunWorkflowApi(
  workflowId: number,
  triggerPayload: Record<string, unknown>,
  async = true
): Promise<ExecutionDetail> {
  const { data } = await http.post<ApiResponse<ExecutionDetail>>(
    `/workflows/${workflowId}/dry-run`,
    { triggerPayload },
    { params: { async } }
  )
  return data.data
}

export async function resumeExecutionApi(
  executionId: number,
  body: ResumeExecutionRequest = {},
  async = true
): Promise<ExecutionDetail> {
  const { data } = await http.post<ApiResponse<ExecutionDetail>>(
    `/executions/${executionId}/resume`,
    body,
    { params: { async } }
  )
  return data.data
}

export async function listExecutionsApi(workflowId: number, limit = 20): Promise<ExecutionSummary[]> {
  const { data } = await http.get<ApiResponse<ExecutionSummary[]>>(
    `/workflows/${workflowId}/executions`,
    { params: { limit } }
  )
  return data.data
}

export async function getExecutionDetailApi(executionId: number): Promise<ExecutionDetail> {
  const { data } = await http.get<ApiResponse<ExecutionDetail>>(`/executions/${executionId}`)
  return data.data
}

export async function issueStreamTicketApi(executionId: number): Promise<StreamTicketResponse> {
  const { data } = await http.post<ApiResponse<StreamTicketResponse>>(
    `/executions/${executionId}/stream-ticket`
  )
  return data.data
}

export interface ExecutionStreamHandlers {
  onSnapshot: (detail: ExecutionDetail) => void
  onEvent: (event: ExecutionStreamEvent) => void
  onFinish: (event: ExecutionStreamEvent) => void
  onError?: () => void
}

const STREAM_EVENT_TYPES: ExecutionStreamEventType[] = [
  'EXECUTION_STARTED',
  'NODE_STARTED',
  'NODE_RETRYING',
  'NODE_COMPLETED',
  'NODE_SKIPPED',
  'NODE_FAILED',
  'EXECUTION_FINISHED'
]

/**
 * Exchanges JWT for a short-lived single-use SSE ticket and opens an EventSource
 * stream to `/api/v1/executions/{id}/stream?ticket=...`.
 * Returns a cleanup function that closes the EventSource immediately.
 */
export async function subscribeExecutionStream(
  executionId: number,
  handlers: ExecutionStreamHandlers
): Promise<() => void> {
  const { ticket } = await issueStreamTicketApi(executionId)
  const url = `/api/v1/executions/${executionId}/stream?ticket=${encodeURIComponent(ticket)}`
  const es = new EventSource(url)

  let closed = false
  const close = () => {
    if (!closed) {
      closed = true
      es.close()
    }
  }

  es.addEventListener('SNAPSHOT', (rawEvent: MessageEvent) => {
    if (closed) return
    try {
      const snapshot = JSON.parse(rawEvent.data) as ExecutionDetail
      handlers.onSnapshot(snapshot)
      if (snapshot.status === 'SUCCESS' || snapshot.status === 'FAILED' || snapshot.status === 'CANCELED') {
        close()
      }
    } catch {
      // Ignore malformed frame
    }
  })

  for (const eventType of STREAM_EVENT_TYPES) {
    es.addEventListener(eventType, (rawEvent: MessageEvent) => {
      if (closed) return
      try {
        const evt = JSON.parse(rawEvent.data) as ExecutionStreamEvent
        handlers.onEvent(evt)
        if (eventType === 'EXECUTION_FINISHED') {
          close()
          handlers.onFinish(evt)
        }
      } catch {
        // Ignore malformed frame
      }
    })
  }

  es.onerror = () => {
    if (closed) return
    // Single-use ticket cannot be replayed on browser auto-reconnect; close and let caller fall back
    close()
    handlers.onError?.()
  }

  return close
}
