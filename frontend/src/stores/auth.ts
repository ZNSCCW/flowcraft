import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import type { AuthResponse, UserProfile } from '@/types/workflow'
import { fetchMeApi, loginApi, registerApi } from '@/api/auth'

const TOKEN_KEY = 'flowcraft_token'
const USER_KEY = 'flowcraft_user'

export const useAuthStore = defineStore('auth', () => {
  const token = ref<string>(localStorage.getItem(TOKEN_KEY) || '')
  const user = ref<UserProfile | null>(loadSavedUser())

  const isAuthenticated = computed(() => Boolean(token.value))

  function loadSavedUser(): UserProfile | null {
    const raw = localStorage.getItem(USER_KEY)
    if (!raw) return null
    try {
      return JSON.parse(raw) as UserProfile
    } catch {
      return null
    }
  }

  function applySession(res: AuthResponse) {
    token.value = res.accessToken
    user.value = res.user
    localStorage.setItem(TOKEN_KEY, res.accessToken)
    localStorage.setItem(USER_KEY, JSON.stringify(res.user))
  }

  async function login(username: string, password: string) {
    const res = await loginApi(username, password)
    applySession(res)
  }

  async function register(username: string, password: string, nickname?: string) {
    const res = await registerApi(username, password, nickname)
    applySession(res)
  }

  async function refreshProfile() {
    if (!token.value) return
    const profile = await fetchMeApi()
    user.value = profile
    localStorage.setItem(USER_KEY, JSON.stringify(profile))
  }

  function logout() {
    token.value = ''
    user.value = null
    localStorage.removeItem(TOKEN_KEY)
    localStorage.removeItem(USER_KEY)
  }

  return {
    token,
    user,
    isAuthenticated,
    login,
    register,
    refreshProfile,
    logout
  }
})
