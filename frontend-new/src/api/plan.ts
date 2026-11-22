import { apiGet, apiPost } from './index'
import { API_TIMEOUTS } from './timeouts'
import type {
  PlanTaskProgress,
  ParsePreviewRequest,
  ParsePreviewResponse,
  PoiSearchItem,
  ClarifyRequest,
  ClarifyResponse,
} from './types'

export const planApi = {
  parsePreview(data: ParsePreviewRequest) {
    return apiPost<ParsePreviewResponse>('/api/plan/parse-preview', data)
  },

  /**
   * 模糊需求澄清：把一句模糊描述摊开成候选景点 + 澄清问题（v1.39.0，不生成行程）。
   *
   * 这是用户在提交规划前同步等待的交互动作，后端还会依次调用 LLM 与高德 POI；
   * 全局默认 30s 会早于后端预算（v1.56.2 起为 45s）触发超时，导致前端已经
   * 降级、后台却仍在白跑。这里单独给到 60s，留出 15s 网络与排队余量。
   */
  clarify(data: ClarifyRequest) {
    return apiPost<ClarifyResponse>('/api/agent/clarify', data, { timeout: API_TIMEOUTS.clarify })
  },

  getTaskProgress(taskId: string) {
    return apiGet<PlanTaskProgress>(`/api/plan/tasks/${taskId}`)
  },

  getTripTasks(tripId: string) {
    return apiGet<PlanTaskProgress[]>(`/api/plan/trips/${tripId}/tasks`)
  },

  geocode(data: { query: string; city?: string; source?: string }) {
    return apiPost<Record<string, unknown>>('/api/plan/geocode', data)
  },

  /** POI 关键词搜索（换景点搜索框，返回多条含坐标/地址/评分） */
  poiSearch(data: { keyword: string; city?: string; limit?: number }) {
    return apiPost<PoiSearchItem[]>('/api/plan/poi-search', data)
  },

  batchGeocode(data: { queries: string[]; city?: string; source?: string }) {
    return apiPost<{ results: Record<string, unknown>[] }>('/api/plan/batch-geocode', data)
  },

  reverseGeocode(params: { lat: number; lng: number; source?: string }) {
    return apiPost<Record<string, unknown>>('/api/plan/reverse-geocode', undefined, { params: params as Record<string, unknown> })
  },

  /** 路径规划：返回真实道路 polyline（高德 lng,lat;lng,lat 格式） */
  route(data: {
    originLat: number
    originLng: number
    destLat: number
    destLng: number
    mode?: string
    city?: string
  }) {
    return apiPost<{
      success?: boolean
      distance?: number
      duration?: number
      polyline?: string
      mode?: string
      steps?: Array<{ polyline?: string }>
    }>('/api/plan/map/route', data)
  },
}
