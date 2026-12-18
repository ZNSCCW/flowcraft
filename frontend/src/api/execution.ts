import { http } from './http'
import type {
  ApiResponse,
  ExecutionDetail,
  ExecutionSummary,
  ValidateGraphResponse
} from '@/types/workflow'

export async function validateWorkflowApi(workflowId: number): Promise<ValidateGraphResponse> {
  const { data } = await http.post<ApiResponse<ValidateGraphResponse>>(`/workflows/${workflowId}/validate`)
  return data.data
}

export async function dryRunWorkflowApi(
  workflowId: number,
  triggerPayload: Record<string, unknown>
): Promise<ExecutionDetail> {
  const { data } = await http.post<ApiResponse<ExecutionDetail>>(`/workflows/${workflowId}/dry-run`, {
    triggerPayload
  })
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
