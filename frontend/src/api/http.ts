import axios from 'axios'
import { ElMessage } from 'element-plus'
import type { ApiResponse } from '@/types/workflow'

export const http = axios.create({
  baseURL: '/api/v1',
  timeout: 15000
})

http.interceptors.request.use((config) => {
  const token = localStorage.getItem('flowcraft_token')
  if (token) {
    config.headers.Authorization = `Bearer ${token}`
  }
  return config
})

http.interceptors.response.use(
  (response) => {
    const payload = response.data as ApiResponse<unknown>
    if (payload && typeof payload.code === 'number' && payload.code !== 0) {
      ElMessage.error(payload.message || '请求失败')
      return Promise.reject(new Error(payload.message || 'Request failed'))
    }
    return response
  },
  (error) => {
    const status = error.response?.status
    const msg = error.response?.data?.message || error.message || '网络异常'
    if (status === 401) {
      const isAuthRequest = typeof error.config?.url === 'string' && error.config.url.includes('/auth/')
      if (isAuthRequest || window.location.pathname === '/login') {
        ElMessage.error(msg)
      } else {
        localStorage.removeItem('flowcraft_token')
        localStorage.removeItem('flowcraft_user')
        ElMessage.error('登录状态已过期，请重新登录')
        window.location.href = '/login'
      }
    } else {
      ElMessage.error(msg)
    }
    return Promise.reject(error)
  }
)
