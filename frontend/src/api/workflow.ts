import { http } from './http'
import type { ApiResponse, WorkflowDetail, WorkflowSummary } from '@/types/workflow'

export async function listWorkflowsApi(): Promise<WorkflowSummary[]> {
  const { data } = await http.get<ApiResponse<WorkflowSummary[]>>('/workflows')
  return data.data
}

export async function getWorkflowApi(id: number): Promise<WorkflowDetail> {
  const { data } = await http.get<ApiResponse<WorkflowDetail>>(`/workflows/${id}`)
  return data.data
}

export async function createWorkflowApi(payload: {
  name: string
  description?: string
  draftGraphJson?: string
}): Promise<WorkflowDetail> {
  const { data } = await http.post<ApiResponse<WorkflowDetail>>('/workflows', payload)
  return data.data
}

export async function saveWorkflowDraftApi(
  id: number,
  payload: { name: string; description?: string; draftGraphJson: string }
): Promise<WorkflowDetail> {
  const { data } = await http.put<ApiResponse<WorkflowDetail>>(`/workflows/${id}`, payload)
  return data.data
}

export async function deleteWorkflowApi(id: number): Promise<void> {
  await http.delete<ApiResponse<null>>(`/workflows/${id}`)
}
