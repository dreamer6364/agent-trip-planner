import type { Activity } from '@/api/types'
import { formatTimePoint, normalizeActivity } from './activity'

const MS_PER_DAY = 24 * 60 * 60 * 1000

function toMillis(value?: string | Date | null): number {
  if (!value) return Number.NaN
  const t = value instanceof Date ? value.getTime() : Date.parse(String(value))
  return Number.isFinite(t) ? t : Number.NaN
}

/**
 * 活动所属天号 —— **天分组与拖拽重建共用的唯一口径**。
 *
 * ISSUE-035：此前 `days` 分组用 `activity.day`，而 `handleDrop` 重建列表时用
 * `new Date(a.scheduledStart)` 反推天号。纯时间字符串（"09:00"）解析成
 * Invalid Date → `NaN !== dayNumber` 恒真 → 其它天的活动被当成"其它天"全部
 * 保留，再拼上重排后的当天活动 → 活动翻倍。两边口径统一后翻倍不再可能。
 *
 * 取值顺序：
 * 1. `activity.day`（`normalizeActivity` 保证是有限正数）；
 * 2. `scheduledStart` 是纯 "HH:mm" → 第 1 天（无法定位到具体日期）；
 * 3. `scheduledStart` 与行程起始日相差的天数 + 1；
 * 4. 以上都无法判定（含解析出 NaN）→ 第 1 天，**绝不返回 NaN**。
 */
export function dayNumberOf(
  activity: Activity | null | undefined,
  tripStart?: string | Date | null,
): number {
  if (!activity) return 1
  const raw = Number(activity.day)
  if (Number.isFinite(raw) && raw > 0) return Math.floor(raw)

  if (!activity.scheduledStart) return 1
  const s = String(activity.scheduledStart).trim()
  if (/^\d{1,2}:\d{2}/.test(s) && !s.includes('T') && !s.includes('-')) return 1

  const t = toMillis(s)
  const base = toMillis(tripStart)
  if (!Number.isFinite(t) || !Number.isFinite(base)) return 1
  return Math.max(1, Math.floor((t - base) / MS_PER_DAY) + 1)
}

/**
 * 同一天内的展示顺序。
 *
 * `seq` 即行程顺序，拖拽后由 {@link reorderActivities} 重新编号，因此以它为主
 * 键；`seq` 缺失、为 0 或重复时才退回时间点比较（兼容 seq 未落库的旧数据）。
 *
 * ISSUE-035：原先无条件按 `scheduledStart` 排序，拖拽改完 seq 后列表又被
 * 按时间排回去 → 松手瞬间顺序复原，排序看起来"完全没生效"。
 */
export function sortDayItems(items: Activity[]): Activity[] {
  return [...items].sort((a, b) => {
    const sa = Number(a.seq)
    const sb = Number(b.seq)
    const saOk = Number.isFinite(sa) && sa > 0
    const sbOk = Number.isFinite(sb) && sb > 0
    if (saOk && sbOk && sa !== sb) return sa - sb
    const ta = formatTimePoint(a.scheduledStart)
    const tb = formatTimePoint(b.scheduledStart)
    if (ta && tb && ta !== tb) return ta.localeCompare(tb)
    return (saOk ? sa : 0) - (sbOk ? sb : 0)
  })
}

/** 按天号升序分桶（桶内顺序即 {@link sortDayItems} 的结果） */
function bucketByDay(
  activities: Activity[],
  tripStart?: string | Date | null,
): Map<number, Activity[]> {
  const buckets = new Map<number, Activity[]>()
  for (const a of activities) {
    const d = dayNumberOf(a, tripStart)
    const bucket = buckets.get(d)
    if (bucket) bucket.push(a)
    else buckets.set(d, [a])
  }
  return buckets
}

/**
 * 把某天内的活动从 `fromIndex` 移到 `toIndex`，返回**整份**重排并重编号后的
 * 活动列表；参数不合法或无需变更时返回 `null`（调用方直接放弃本次拖拽）。
 *
 * - 不修改入参（每个活动先经 `normalizeActivity` 拷贝）；
 * - 天号一律走 {@link dayNumberOf}，与 `days` 分组口径一致 → 不会丢活动也不会翻倍；
 * - `seq` 在**全局**重新编号为 1..N（按天号升序、天内按新顺序），旧实现只重编
 *   当天导致跨天 seq 撞号，落库后全局排序会错乱。
 */
export function reorderActivities(
  activities: Activity[] | null | undefined,
  dayNumber: number,
  fromIndex: number,
  toIndex: number,
  tripStart?: string | Date | null,
): Activity[] | null {
  const list = Array.isArray(activities) ? activities.map(normalizeActivity) : []
  const day = Number(dayNumber)
  const from = Number(fromIndex)
  const to = Number(toIndex)

  if (!Number.isFinite(day)) return null
  if (!Number.isInteger(from) || !Number.isInteger(to)) return null
  if (from === to) return null

  const buckets = bucketByDay(list, tripStart)
  const dayNumbers = Array.from(buckets.keys()).sort((a, b) => a - b)
  const target = buckets.get(day)
  if (!target) return null

  const ordered = sortDayItems(target)
  if (from < 0 || from >= ordered.length) return null
  if (to < 0 || to >= ordered.length) return null

  const moved = ordered[from]
  const reordered = ordered.filter((_, i) => i !== from)
  reordered.splice(to, 0, moved)

  const out: Activity[] = []
  let seq = 0
  for (const d of dayNumbers) {
    const items = d === day ? reordered : sortDayItems(buckets.get(d) ?? [])
    for (const item of items) {
      out.push({ ...item, day: d, seq: ++seq })
    }
  }
  return out
}
