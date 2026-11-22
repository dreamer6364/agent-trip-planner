import { apiGet, apiPost, apiPut, apiDelete } from './index'
import { API_TIMEOUTS } from './timeouts'
import type {
  AssistantMemory,
  Trip,
  TripListResponse,
  CreateTripRequest,
  UpdateTripRequest,
  TripVersion,
  AlternativesResponse,
  ShareResponse,
  ExportResponse,
  CoverResponse,
  TripChatMessage,
} from './types'

/** 仅含 ISO-8859-1 可表示字符（含 ASCII 与常见西欧字符）的密码可以安全地放在请求头里 */
const LATIN1_SAFE_RE = /^[\x20-\x7E\xA0-\xFF]*$/

/**
 * 决定分享密码走请求头还是 query 参数，见 {@link tripApi.getSharedTrip} 的说明。
 * 导出是为了让校验脚本能直接对这个函数做行为测试，不必依赖 Vue 组件。
 */
export function sharePasswordTransport(password: string): {
  headers?: Record<string, string>
  params?: Record<string, unknown>
} {
  if (!password) return {}
  return LATIN1_SAFE_RE.test(password)
    ? { headers: { 'X-Share-Password': password } }
    : { params: { password } }
}

export const tripApi = {
  // 行程 CRUD
  list(params?: { page?: number; size?: number; keyword?: string; status?: string }) {
    return apiGet<TripListResponse>('/api/trips', params as Record<string, unknown>)
  },

  get(id: string) {
    return apiGet<Trip>(`/api/trips/${id}`)
  },

  create(data: CreateTripRequest) {
    return apiPost<Trip>('/api/trips', data, { timeout: API_TIMEOUTS.planning })
  },

  update(id: string, data: UpdateTripRequest) {
    return apiPut<Trip>(`/api/trips/${id}`, data)
  },

  remove(id: string) {
    return apiDelete<null>(`/api/trips/${id}`)
  },

  // 版本
  getVersions(id: string, params?: { page?: number; size?: number }) {
    return apiGet<TripVersion[]>(`/api/trips/${id}/versions`, params as Record<string, unknown>)
  },

  getVersion(id: string, versionNum: number) {
    return apiGet<TripVersion>(`/api/trips/${id}/versions/${versionNum}`)
  },

  createVersion(id: string, data: { feedback: string; baseVersionId: string }) {
    return apiPost<TripVersion>(`/api/trips/${id}/versions`, data)
  },

  rollbackVersion(id: string, versionNum: number, data?: { reason?: string }) {
    return apiPost<TripVersion>(`/api/trips/${id}/versions/${versionNum}/rollback`, data)
  },

  forkVersion(id: string, versionNum: number, title?: string) {
    const params = title ? `?title=${encodeURIComponent(title)}` : ''
    return apiPost<{ newTripId: string }>(
      `/api/trips/${id}/versions/${versionNum}/fork${params}`,
      undefined,
    )
  },

  // 规划（同步 AI/内联，LLM 可能耗时较长）；variant=true 换版规划：主题不变、排除已用 POI、内容不同
  triggerPlan(id: string, baseVersionId?: string, variant?: boolean) {
    const params = new URLSearchParams()
    if (baseVersionId) params.set('baseVersionId', baseVersionId)
    if (variant) params.set('variant', 'true')
    const qs = params.toString()
    return apiPost<{ message: string }>(`/api/trips/${id}/plan${qs ? `?${qs}` : ''}`, undefined, { timeout: API_TIMEOUTS.planning })
  },

  saveActivities(id: string, data: unknown) {
    return apiPost<{ message: string }>(`/api/trips/${id}/activities`, data)
  },

  // 对话（功能 2/3）：一句话可能串起「意图解析 + 助手回复」两次 LLM 调用，
  // 每次最长 30s 且失败会重试一次，实测最坏 60s+ —— 默认 30s 超时会在后端
  // 还在干活时报「发送失败」（线上真出过：parse 首次超时重试共 36.5s，前端先放弃）。
  // 与规划接口一样放宽到 300s，慢就慢点，也不能谎报失败。
  sendChatMessage(id: string, message: string) {
    return apiPost<TripChatMessage>(`/api/trips/${id}/chat`, { message }, { timeout: API_TIMEOUTS.chat })
  },

  getChatHistory(id: string) {
    return apiGet<TripChatMessage[]>(`/api/trips/${id}/chat`)
  },

  /** 助手动作记忆（v1.55.0）：只含已成功落地的改稿摘要 */
  getChatMemories(id: string) {
    return apiGet<AssistantMemory[]>(`/api/trips/${id}/chat/memories`)
  },

  clearChatMemories(id: string) {
    return apiDelete<{ cleared: number }>(`/api/trips/${id}/chat/memories`)
  },

  /**
   * 从候选里挑一个地点完成改稿（功能 2A）。
   *
   * <p>用户说「加个咖啡馆」这类需求时，上一轮助手回复会带一批真实候选；
   * 点一张卡片就带着地名（和坐标）来落地，不用再打字。
   */
  chooseChatPlace(id: string, messageId: string, choice: {
    name: string
    lat?: number
    lng?: number
    durationMin?: number
  }) {
    return apiPost<TripChatMessage>(
      `/api/trips/${id}/chat/${messageId}/choose`, choice, { timeout: API_TIMEOUTS.chat })
  },

  /**
   * 对「当天放不下」的询问做出选择（v1.48.0）。
   *
   * <p>加景点时如果当天没有空档、末尾也接不上，上一轮助手回复会带 dayFit
   * （可替换候选 + 仍要放入的落点预告）。这里只传选择本身：
   * 替换目标必须在服务端候选里，地点/时长/坐标以消息里存的那份为准。
   */
  chooseChatFit(id: string, messageId: string, choice: {
    choice: 'replace' | 'insert'
    targetName?: string
  }) {
    return apiPost<TripChatMessage>(
      `/api/trips/${id}/chat/${messageId}/fit-choice`, choice, { timeout: API_TIMEOUTS.chat })
  },

  /**
   * 挑一条诊断建议完成改稿（功能 2B）。
   *
   * <p>用户说「太赶了」，系统算出当天负荷后给几条可执行建议（删哪个、谁缩到多少分钟）；
   * 点一张卡片就带着建议 id 来落地。只传 id —— 命令以服务端算出的建议为准，
   * 客户端不拼指令，也就没有"伪造一条删除指令"的空间。
   */
  applySuggestion(id: string, messageId: string, suggestionId: string) {
    return apiPost<TripChatMessage>(
      `/api/trips/${id}/chat/${messageId}/apply-suggestion`,
      { suggestionId }, { timeout: API_TIMEOUTS.chat })
  },

  // 替换
  getAlternatives(tripId: string, data: {
    activityId?: string
    activityName: string
    seq?: number
    city?: string
    activityType?: string
    limit?: number
    radiusKm?: number
  }) {
    return apiPost<AlternativesResponse>(`/api/trips/${tripId}/alternatives`, data)
  },

  replaceActivity(tripId: string, data: {
    activityId?: string
    activityName: string
    seq?: number
    alternativeId: string
    alternativeName: string
    /** 搜索换入时携带目标 POI 坐标/地址（后端直接写入并重算距离时间） */
    lat?: number
    lng?: number
    address?: string
    autoAdjust?: boolean
  }) {
    return apiPost<Record<string, unknown>>(`/api/trips/${tripId}/replace`, data)
  },

  // 分享
  getShareInfo(id: string) {
    return apiGet<ShareResponse>(`/api/trips/${id}/share`)
  },

  createShare(id: string, data: { isPublic: boolean; expireDays?: number; password?: string }) {
    return apiPost<ShareResponse>(`/api/trips/${id}/share`, data)
  },

  revokeShare(id: string) {
    return apiDelete<null>(`/api/trips/${id}/share`)
  },

  // 导出
  exportTrip(id: string, params?: { format?: string; language?: string; includeMap?: boolean; includeStats?: boolean; version?: number }) {
    return apiGet<ExportResponse>(`/api/trips/${id}/export`, params as Record<string, unknown>)
  },

  // 封面图（联网按关键词搜索，供行程卡片展示）
  searchCover(kw: string) {
    return apiGet<CoverResponse>('/api/trips/covers', { kw })
  },

  // 公开/分享
  /**
   * ISSUE-034：第二个参数此前在函数体里被完全丢弃，密码保护的分享链接 100% 打不开。
   *
   * 传输通道的选择（后端 `TripController#getByShareToken` 两者都支持，query 优先）：
   * - **默认走 `X-Share-Password` 头** —— 密码不进 URL，也就不会留在浏览器历史、
   *   网关访问日志和 Referer 里；
   * - 头值按 ISO-8859-1 解析（Tomcat 默认），中文密码会变乱码，因此**仅当密码含
   *   非 Latin-1 字符时**才退回 query 参数（axios 会做百分号编码，Spring 按 UTF-8
   *   解码 URI）。宁可在这一种情况下牺牲"不进 URL"，也不能让功能失效。
   */
  getSharedTrip(token: string, password?: string) {
    const transport = password ? sharePasswordTransport(password) : {}
    return apiGet<Trip>(`/api/trips/shared/${token}`, transport.params, { headers: transport.headers })
  },

  getPublicTrips(params?: { page?: number; size?: number; keyword?: string }) {
    return apiGet<TripListResponse>('/api/trips/public', params as Record<string, unknown>)
  },
}
