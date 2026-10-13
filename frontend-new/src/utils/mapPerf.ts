/**
 * ISSUE-042 · TripMap 大行程下的并发 / 去重 / 缓存工具
 *
 * 背景：TripMap 过去对缺坐标的活动用 `for + await` 逐个串行搜 POI，
 * 每两个相邻活动发一次路径规划请求（N 个活动 = N-1 个并发请求），
 * 于是 30+ 活动的大行程首屏会打爆 /api/plan/map/route 并卡住主线程。
 *
 * 这里把「可控并发 / 段去重 / 有界缓存 / 防抖」四件事抽成不依赖 Vue 的纯函数，
 * 便于 scripts/verify-tripmap-throttle.mjs 直接构建执行做回归。
 */

/** POI 搜索并发上限（高德 Web 服务与 JS SDK 都有 QPS 限制） */
export const POI_CONCURRENCY = 3

/** 路径规划并发上限 */
export const ROUTE_CONCURRENCY = 3

/** activities 变化重算的防抖窗口（毫秒） */
export const GEO_DEBOUNCE_MS = 300

/** 单个缓存的默认容量上限，防止跨行程无限增长 */
export const DEFAULT_CACHE_LIMIT = 500

export interface Coord {
  lat: number
  lng: number
}

/**
 * 有界 FIFO 缓存：超过 limit 时淘汰最早写入的条目。
 * 用 Map 的插入顺序做 FIFO，命中时不刷新顺序（地图场景读多写少，避免每次命中都 delete+set）。
 */
export class BoundedCache<V> {
  private readonly map = new Map<string, V>()

  constructor(private readonly limit: number = DEFAULT_CACHE_LIMIT) {
    this.limit = Math.max(1, Math.floor(limit) || 1)
  }

  get size(): number {
    return this.map.size
  }

  get limitSize(): number {
    return this.limit
  }

  has(key: string): boolean {
    return this.map.has(key)
  }

  get(key: string): V | undefined {
    return this.map.get(key)
  }

  set(key: string, value: V): void {
    if (!this.map.has(key) && this.map.size >= this.limit) {
      const oldest = this.map.keys().next()
      if (!oldest.done) this.map.delete(oldest.value)
    }
    this.map.set(key, value)
  }

  clear(): void {
    this.map.clear()
  }
}

/** POI 搜索结果缓存：key = `${city}|${query}` → 坐标。模块级，跨组件实例复用。 */
export const poiCoordCache = new BoundedCache<Coord>(DEFAULT_CACHE_LIMIT)

/** 路径 polyline 缓存：key = 段键（量化坐标 + 出行方式）→ polyline 字符串。 */
export const routeLineCache = new BoundedCache<string>(DEFAULT_CACHE_LIMIT)

/** POI 缓存键：城市 + 查询名 */
export function poiCacheKey(city: string, query: string): string {
  return `${(city || '').trim()}|${(query || '').trim().toLowerCase()}`
}

/** 坐标量化：保留 5 位小数（约 1 米），避免浮点抖动导致同一段被当成不同段 */
function quantize(value: number): string {
  const n = Number(value)
  if (!Number.isFinite(n)) return 'x'
  return (Math.round(n * 1e5) / 1e5).toFixed(5)
}

/** 出行方式归一：大小写 / 同义词收敛，保证 'Walk' 与 'walk' 命中同一份缓存 */
export function normalizeRouteMode(mode?: string): string {
  const k = String(mode || '')
    .toLowerCase()
    .trim()
  if (k === 'walking') return 'walk'
  if (k === 'driving' || k === 'car' || k === 'taxi') return 'drive'
  if (k === 'bicycle' || k === 'cycling') return 'bike'
  if (k === 'subway' || k === 'metro') return 'transit'
  return k || 'transit'
}

/**
 * 路段键：起点 → 终点 + 出行方式。
 * A→B 与 B→A 是两条不同的路段，不能归一（公交/驾车都是有向的）。
 */
export function routeSegmentKey(from: Coord, to: Coord, mode?: string): string {
  return `${quantize(from.lat)},${quantize(from.lng)}>${quantize(to.lat)},${quantize(to.lng)}:${normalizeRouteMode(mode)}`
}

/**
 * 有限并发映射。
 *
 * - 同时最多 `limit` 个 worker 在跑，其余排队（不再一次性 Promise.all 打爆后端）；
 * - 返回值按**输入顺序**排列，失败项为 null，单个任务抛错不影响其余任务；
 * - `items` 为空时返回空数组。
 */
export async function mapWithConcurrency<T, R>(
  items: readonly T[],
  limit: number,
  worker: (item: T, index: number) => Promise<R>,
): Promise<Array<R | null>> {
  const list = Array.isArray(items) ? items : Array.from(items || [])
  const out: Array<R | null> = new Array(list.length).fill(null)
  if (list.length === 0) return out

  const width = Math.max(1, Math.min(Math.floor(limit) || 1, list.length))
  let cursor = 0

  const runners = Array.from({ length: width }, async () => {
    for (;;) {
      const i = cursor++
      if (i >= list.length) return
      try {
        out[i] = await worker(list[i], i)
      } catch {
        out[i] = null
      }
    }
  })

  await Promise.all(runners)
  return out
}

/**
 * 活动集合指纹：只有 id / seq / 名称 / 坐标发生变化时才返回不同的字符串。
 * 用来替代 `watch(activities, ..., { deep: true })` —— 后者任何一个字段
 * （例如埋点用的临时字段、评分四舍五入）变化都会触发整套地理编码 + 路径重算。
 */
export function activitySignature(
  activities: ReadonlyArray<Record<string, unknown> | null | undefined>,
): string {
  const list = Array.isArray(activities) ? activities : []
  let sig = ''
  for (const a of list) {
    if (!a) continue
    const id = String(a.id ?? '')
    const seq = String(a.seq ?? '')
    const name = String(a.poiName ?? '')
    sig += `${id}:${seq}:${name}:${quantize(Number(a.lat))}:${quantize(Number(a.lng))}|`
  }
  return sig
}

/**
 * 防抖调度器：`schedule` 在窗口内被重复调用时只保留最后一次。
 * 组件卸载时调 `cancel()`，避免定时器泄漏（ISSUE-050 同类的卸载泄漏）。
 */
export interface DebouncedRunner {
  schedule(fn: () => void): void
  cancel(): void
  pending(): boolean
}

export function createDebouncedRunner(delayMs: number = GEO_DEBOUNCE_MS): DebouncedRunner {
  const delay = Math.max(0, Math.floor(delayMs) || 0)
  let timer: ReturnType<typeof setTimeout> | null = null

  return {
    schedule(fn: () => void): void {
      if (timer !== null) clearTimeout(timer)
      timer = setTimeout(() => {
        timer = null
        try {
          fn()
        } catch {
          /* 调度体自身的异常不应炸掉定时器状态 */
        }
      }, delay)
    },
    cancel(): void {
      if (timer !== null) {
        clearTimeout(timer)
        timer = null
      }
    },
    pending(): boolean {
      return timer !== null
    },
  }
}
