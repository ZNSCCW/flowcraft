import { http } from './http'
import type { ApiResponse, AuthResponse, UserProfile } from '@/types/workflow'

export async function loginApi(username: string, password: string): Promise<AuthResponse> {
  const { data } = await http.post<ApiResponse<AuthResponse>>('/auth/login', { username, password })
  return data.data
}

export async function registerApi(
  username: string,
  password: string,
  nickname?: string
): Promise<AuthResponse> {
  const { data } = await http.post<ApiResponse<AuthResponse>>('/auth/register', {
    username,
    password,
    nickname
  })
  return data.data
}

export async function fetchMeApi(): Promise<UserProfile> {
  const { data } = await http.get<ApiResponse<UserProfile>>('/auth/me')
  return data.data
}
