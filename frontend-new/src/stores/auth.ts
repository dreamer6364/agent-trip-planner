import { defineStore } from 'pinia'
import { ref, computed } from 'vue'
import { authApi } from '@/api/auth'
import type { UserProfile } from '@/api/types'
import {
  getAccessToken, getRefreshToken,
  // store 内部导出的也叫 saveTokens，这里改名避免自己调自己
  saveTokens as persistTokens, clearAuthTokens,
} from '@/utils/tokenStorage'
import { resetUnauthorizedGuard } from '@/utils/authRedirect'

export const useAuthStore = defineStore('auth', () => {
  // ISSUE-047：不再直接读 localStorage —— 令牌介质由 @/utils/tokenStorage 管理
  const token = ref(getAccessToken())
  const refreshToken = ref(getRefreshToken())
  const user = ref<UserProfile | null>(null)
  const loading = ref(false)

  const isLoggedIn = computed(() => !!token.value)
  const userName = computed(() => user.value?.name || '')
  const userInitial = computed(() => userName.value.charAt(0).toUpperCase() || '?')

  function saveTokens(access: string, refresh: string) {
    token.value = access
    refreshToken.value = refresh
    persistTokens(access, refresh)
    // 重新拿到令牌后解锁 401 跳转闸门（否则刷新令牌成功后旧的跳转闸门还关着）
    resetUnauthorizedGuard()
  }

  function clearTokens() {
    token.value = ''
    refreshToken.value = ''
    user.value = null
    clearAuthTokens()
  }

  async function login(email: string, password: string, rememberMe = false) {
    loading.value = true
    try {
      const data = await authApi.login({ email, password, rememberMe })
      saveTokens(data.accessToken, data.refreshToken)
      user.value = data.user
      return data
    } finally {
      loading.value = false
    }
  }

  async function register(name: string, email: string, password: string, confirmPassword: string) {
    loading.value = true
    try {
      const data = await authApi.register({ name, email, password, confirmPassword })
      saveTokens(data.accessToken, data.refreshToken)
      user.value = data.user
      return data
    } finally {
      loading.value = false
    }
  }

  async function fetchUser() {
    if (!token.value) return
    try {
      user.value = await authApi.getProfile()
    } catch {
      clearTokens()
    }
  }

  async function updateProfile(data: { name?: string; avatarUrl?: string }) {
    user.value = await authApi.updateProfile(data)
    return user.value
  }

  function logout() {
    authApi.logout().catch(() => {})
    clearTokens()
  }

  return {
    token, refreshToken, user, loading,
    isLoggedIn, userName, userInitial,
    login, register, fetchUser, updateProfile, logout, saveTokens, clearTokens,
  }
})
