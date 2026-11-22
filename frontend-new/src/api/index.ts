import axios, { type AxiosInstance, type InternalAxiosRequestConfig } from 'axios'
import i18n from '@/i18n'
import type { ApiResponse } from './types'
import { getAccessToken, clearAuthTokens, getRefreshToken, saveRefreshedTokens } from '@/utils/tokenStorage'
import { notifyUnauthorized } from '@/utils/authRedirect'
import { API_TIMEOUTS } from './timeouts'

export const API_BASE = import.meta.env.VITE_API_BASE || ''

const instance: AxiosInstance = axios.create({
  baseURL: API_BASE,
  timeout: API_TIMEOUTS.default,
  headers: { 'Content-Type': 'application/json' },
})

// 请求拦截器 - 注入 Token
// ISSUE-047：令牌来源收口到 @/utils/tokenStorage —— access 在 sessionStorage，
// refresh 只在内存，这里不再直接碰 localStorage。
instance.interceptors.request.use((config: InternalAxiosRequestConfig) => {
  const token = getAccessToken()
  if (token && config.headers) {
    config.headers.Authorization = `Bearer ${token}`
  }
  return config
})

/**
 * 统一 API 错误对象
 *
 * 所有失败响应（含网络/超时）都归一化为 ApiError，
 * 携带后端 message / code / details（字段级校验错误）。
 */
export class ApiError extends Error {
  code?: string
  status?: number
  details?: Record<string, string>

  constructor(message: string, code?: string, status?: number, details?: Record<string, string>) {
    super(message)
    this.name = 'ApiError'
    this.code = code
    this.status = status
    this.details = details
  }
}

function defaultStatusMessage(status?: number): string {
  switch (status) {
    case 400: return i18n.global.t('api.status400')
    case 401: return i18n.global.t('api.status401')
    case 403: return i18n.global.t('api.status403')
    case 404: return i18n.global.t('api.status404')
    case 409: return i18n.global.t('api.status409')
    case 429: return i18n.global.t('api.status429')
    case 500: return i18n.global.t('api.status500')
    case 502: return i18n.global.t('api.status502')
    case 503: return i18n.global.t('api.status503')
    default: return status ? i18n.global.t('api.statusFailWith', { status }) : i18n.global.t('api.statusFail')
  }
}

/** 将 axios 错误归一化为 ApiError */
export function toApiError(error: unknown): ApiError {
  if (error instanceof ApiError) return error

  const err = error as { response?: { status?: number; data?: { error?: { code?: string; message?: string; details?: Record<string, string> } } }; code?: string; message?: string }
  const res = err?.response
  const backendError = res?.data?.error

  if (backendError?.message || backendError?.details) {
    return new ApiError(
      backendError.message || defaultStatusMessage(res?.status),
      backendError.code,
      res?.status,
      backendError.details
    )
  }

  if (res) {
    return new ApiError(defaultStatusMessage(res.status), undefined, res.status)
  }

  if (err?.code === 'ECONNABORTED') {
    return new ApiError(i18n.global.t('api.timeout'), 'TIMEOUT')
  }

  return new ApiError(i18n.global.t('api.network'), 'NETWORK_ERROR')
}

/** 响应拦截器 - 统一错误处理 + Token 刷新 */
let isRefreshing = false
let failedQueue: Array<{ resolve: (value: unknown) => void; reject: (reason?: unknown) => void }> = []

function processQueue(error: unknown) {
  if (error) {
    const normalized = toApiError(error)
    failedQueue.forEach(({ reject }) => reject(normalized))
  } else {
    // 刷新成功：放行排队请求，由各自 then 分支重试原请求
    failedQueue.forEach(({ resolve }) => resolve(null))
  }
  failedQueue = []
}

// 认证类请求的 401 是业务失败（密码错误/邮箱已注册），不能触发 Token 刷新与强制跳转
const AUTH_URL_RE = /\/api\/auth\/(login|register|refresh|logout)/

/**
 * ISSUE-034：分享访问的 401 同样是**业务失败** —— 后端
 * `TripShareService.validateShareAccess` 用 401 表示"需要密码或密码不正确"。
 * 若让它走进令牌刷新分支，匿名访客（没有 refresh token）会被直接弹到登录页，
 * 连"密码错误"都看不到 —— 现在弹的是 router.push（ISSUE-047），比原来的整页
 * 跳转温和，但同样不该触发，故此处依旧排除。
 */
const SHARE_URL_RE = /\/api\/trips\/shared\//

instance.interceptors.response.use(
  (response) => response,
  async (error) => {
    const originalRequest = error.config as ({ url?: string; _retry?: boolean; headers?: Record<string, string> } | undefined)
    const status: number | undefined = error.response?.status
    const requestUrl: string = originalRequest?.url ?? ''
    const isAuthCall = AUTH_URL_RE.test(requestUrl)
    const isShareCall = SHARE_URL_RE.test(requestUrl)

    if (status === 401 && !isAuthCall && !isShareCall && originalRequest && !originalRequest._retry) {
      if (isRefreshing) {
        return new Promise((resolve, reject) => {
          failedQueue.push({ resolve, reject })
        }).then(() => instance(originalRequest))
      }

      originalRequest._retry = true
      isRefreshing = true

      // ISSUE-047：refresh token 只存在内存中（刷新页面即失效）
      const refreshToken = getRefreshToken()
      if (!refreshToken) {
        isRefreshing = false
        clearAuthTokens()
        notifyUnauthorized('no-refresh-token')
        return Promise.reject(toApiError(error))
      }

      try {
        const { data } = await axios.post(`${API_BASE}/api/auth/refresh`, {
          refreshToken,
        })
        const { accessToken, refreshToken: newRefresh } = data.data
        saveRefreshedTokens(accessToken, newRefresh)
        if (originalRequest.headers) {
          originalRequest.headers.Authorization = `Bearer ${accessToken}`
        }
        processQueue(null)
        return instance(originalRequest)
      } catch (refreshError) {
        processQueue(refreshError)
        clearAuthTokens()
        // ISSUE-047：不再整页跳转，交给路由层带 redirect 参数做 SPA 跳转（见 router/index.ts）
        notifyUnauthorized('refresh-failed')
        return Promise.reject(toApiError(refreshError))
      } finally {
        isRefreshing = false
      }
    }

    return Promise.reject(toApiError(error))
  }
)

// 通用 API 调用
export async function apiGet<T>(
  url: string,
  params?: Record<string, unknown>,
  config?: { headers?: Record<string, string>; timeout?: number }
): Promise<T> {
  const response = await instance.get<ApiResponse<T>>(url, { params, ...config })
  return response.data.data
}

export async function apiPost<T>(url: string, data?: unknown, config?: { params?: Record<string, unknown>; headers?: Record<string, string>; timeout?: number }): Promise<T> {
  const response = await instance.post<ApiResponse<T>>(url, data, config)
  return response.data.data
}

export async function apiPut<T>(url: string, data?: unknown): Promise<T> {
  const response = await instance.put<ApiResponse<T>>(url, data)
  return response.data.data
}

export async function apiPatch<T>(url: string, data?: unknown): Promise<T> {
  const response = await instance.patch<ApiResponse<T>>(url, data)
  return response.data.data
}

export async function apiDelete<T>(url: string): Promise<T> {
  const response = await instance.delete<ApiResponse<T>>(url)
  return response.data.data
}

export default instance
