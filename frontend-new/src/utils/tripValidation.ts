/**
 * 行程表单校验工具（ISSUE-048）。
 *
 * <p>刻意<b>不引用</b> vue / vue-i18n / pinia —— 这样守卫脚本能用 esbuild 把它
 * 单独打成一份可执行 ESM 在 Node 里跑真实断言，而不必搭一整套组件测试环境。
 * 所有需要展示给用户看的文案由调用方（TripForm.vue）根据返回的 code 去查 i18n。
 *
 * <p>口径对齐声明：
 * <ul>
 *   <li>天数用<b>日历日</b>（起止各算一天），与后端 {@code TripDateUtils.calculateDays}
 *       一致 —— 5/1 22:00 → 5/2 10:00 是 2 天，而不是按时长算的 0 天。</li>
 *   <li>{@link MAX_PLANNING_DAYS} 取自后端 {@code TripDateUtils.MAX_PLANNING_DAYS}，
 *       不在这里另立一套数字。</li>
 *   <li>{@link MAX_TITLE_LENGTH} 取自 {@code CreateTripRequest.title} 的
 *       {@code @Size(max = 200)}。</li>
 * </ul>
 */

/** 单次 AI 规划允许展开的最大天数，同后端 TripDateUtils.MAX_PLANNING_DAYS */
export const MAX_PLANNING_DAYS = 60

/** 标题最大长度，同后端 CreateTripRequest.title 的 @Size(max = 200) */
export const MAX_TITLE_LENGTH = 200

/** 起止时间的取值浏览器的 datetime-local 支持两种分隔符（T 与空格） */
const DATETIME_LOCAL_RE =
  /^(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2})(?::(\d{2}))?(?:\.(\d{1,3}))?$/

/**
 * 把 `datetime-local` 输入框的值解析成时间戳（毫秒，本地时区语义）。
 *
 * <p>不用 `new Date(value)`：不同浏览器对「不带时区后缀」的字符串解析口径不一致，
 * 而且它会静默接受 `2026-02-31T10:00`（溢出成 3 月 3 日）、`2026-01-01T24:00`
 * （溢出成 1 月 2 日 00:00）这类本该判为非法的输入。这里手工拆字段后用
 * **回读比对**确认没有发生过溢出。
 *
 * @returns 时间戳；空串、格式不符、日期/时间越界一律返回 null
 */
export function parseDateTimeLocal(value: unknown): number | null {
  if (typeof value !== 'string') return null
  const raw = value.trim()
  if (!raw) return null
  const m = DATETIME_LOCAL_RE.exec(raw)
  if (!m) return null

  const year = Number(m[1])
  const month = Number(m[2])
  const day = Number(m[3])
  const hour = Number(m[4])
  const minute = Number(m[5])

  // 先用便宜的范围判断挡掉明显的越界，再用 Date 回读确认真的是这一天这一刻
  if (month < 1 || month > 12) return null
  if (day < 1 || day > 31) return null
  if (hour < 0 || hour > 23) return null
  if (minute < 0 || minute > 59) return null

  const dt = new Date(year, month - 1, day, hour, minute, 0, 0)
  if (
    dt.getFullYear() !== year ||
    dt.getMonth() !== month - 1 ||
    dt.getDate() !== day ||
    dt.getHours() !== hour ||
    dt.getMinutes() !== minute
  ) {
    return null
  }
  return dt.getTime()
}

/** 取某个时间戳所在自然日的 0 点（本地时区） */
export function startOfDay(ms: number): number {
  const d = new Date(ms)
  return new Date(d.getFullYear(), d.getMonth(), d.getDate(), 0, 0, 0, 0).getTime()
}

/**
 * 日历日口径天数：起止各算一天。
 *
 * <p>用 {@link startOfDay} 相减再取整，而不是直接 `(b-a)/86400000`：
 * 夏令时切换日只有 23 或 25 小时，直接除会得到 0.958 或 1.04；{@code Math.round}
 * 把它们拉回整日历差。
 *
 * @returns 起止在同一自然日时返回 1；结束早于开始时返回 ≤0 的值（调用方需自行判负）
 */
export function calendarDays(startMs: number, endMs: number): number {
  return Math.round((startOfDay(endMs) - startOfDay(startMs)) / 86400000) + 1
}

/** 日期范围校验不通过的原因码 */
export type TripDateCode =
  | 'MISSING_START'
  | 'MISSING_END'
  | 'INVALID_START'
  | 'INVALID_END'
  | 'END_NOT_AFTER_START'

export interface TripDateCheck {
  /** 整体是否通过（缺失 / 格式非法 / 顺序不对 任一命中即为 false） */
  ok: boolean
  /** 首个不通过的原因码；通过时为 null */
  code: TripDateCode | null
  /** 起止解析成功时的时间戳，否则为 null */
  startMs: number | null
  endMs: number | null
  /** 日历日天数；无法计算时为 null */
  days: number | null
  /**
   * 天数超过 {@link MAX_PLANNING_DAYS}。
   *
   * <p>**不算校验失败**（仍为 ok=true），但意味着后端规划只会展开前 60 天
   * （{@code TripDateUtils.planningDays} 做了截断），所以「开始规划」按钮应当
   * 置灰，而「保存草稿」不受影响 —— 草稿不会立刻触发规划。
   */
  exceedsPlanningLimit: boolean
}

/**
 * 校验起止时间。
 *
 * <p>要求<b>严格递增</b>：结束必须晚于开始。同一时刻（0 分钟行程）同样拒绝 ——
 * 排程逻辑要在这个区间里塞活动，区间为空时排出来的东西没有意义。
 */
export function validateTripDateRange(
  timeStart: unknown,
  timeEnd: unknown
): TripDateCheck {
  const result: TripDateCheck = {
    ok: false,
    code: null,
    startMs: null,
    endMs: null,
    days: null,
    exceedsPlanningLimit: false,
  }

  const rawStart = typeof timeStart === 'string' ? timeStart.trim() : ''
  const rawEnd = typeof timeEnd === 'string' ? timeEnd.trim() : ''
  if (!rawStart) {
    result.code = 'MISSING_START'
    return result
  }
  if (!rawEnd) {
    result.code = 'MISSING_END'
    return result
  }

  const startMs = parseDateTimeLocal(rawStart)
  if (startMs === null) {
    result.code = 'INVALID_START'
    return result
  }
  const endMs = parseDateTimeLocal(rawEnd)
  if (endMs === null) {
    result.code = 'INVALID_END'
    return result
  }

  result.startMs = startMs
  result.endMs = endMs
  const days = calendarDays(startMs, endMs)
  result.days = days
  result.exceedsPlanningLimit = days > MAX_PLANNING_DAYS

  if (!(endMs > startMs)) {
    result.code = 'END_NOT_AFTER_START'
    return result
  }

  result.ok = true
  return result
}

/**
 * 结束时间输入框的 `min` 取值：直接取开始时间的字符串。
 *
 * <p>两边都由同一个输入框产生，格式天然一致，无需二次规范化。浏览器据此
 * 在时间选择器里禁掉早于开始的选项；手输绕过的情况由 {@link validateTripDateRange}
 * 兜住 —— min 只是**提示**，不是校验。
 */
export function endMinAttribute(timeStart: unknown): string | undefined {
  if (typeof timeStart !== 'string' || !timeStart.trim()) return undefined
  return timeStart.trim()
}

/**
 * 生成落库标题。
 *
 * <p>后端 `TripService.createTrip` 本来就有 `autoTitle` 兜底，但那个兜底要等
 * 请求发出去之后才生效 —— 用户看到的是「行程已创建」toast，回列表却发现标题
 * 是后端拼的陌生名字，中间没有一句解释。这里在前端就先把名字定下来，让「留空
 * 将自动命名」这句 placeholder 在提交前就成立。
 *
 * @param rawTitle 用户输入的标题（可为空白）
 * @param options.city 显式目的城市，优先级最高
 * @param options.rawInput 行程描述，用于截取兜底
 * @param options.fallback i18n 提供的最终兜底文案
 */
export function buildTripTitle(
  rawTitle: unknown,
  options: { city?: unknown; rawInput?: unknown; fallback?: string } = {}
): { title: string; autoNamed: boolean } {
  const trimmed = typeof rawTitle === 'string' ? rawTitle.trim() : ''
  if (trimmed) {
    return { title: trimmed.slice(0, MAX_TITLE_LENGTH), autoNamed: false }
  }

  const city = typeof options.city === 'string' ? options.city.trim() : ''
  if (city) {
    return { title: city.slice(0, MAX_TITLE_LENGTH), autoNamed: true }
  }

  const rawInput = typeof options.rawInput === 'string' ? options.rawInput.trim() : ''
  if (rawInput) {
    // 按标点/空白切成词再拼回去，避免出现半个句子或孤立的标点
    const collapsed = rawInput.replace(/\s+/g, ' ')
    const head = collapsed.slice(0, 20)
    const cut = Math.max(head.lastIndexOf('，'), head.lastIndexOf('。'), head.lastIndexOf(','))
    const title = (cut >= 8 ? head.slice(0, cut) : head).trim()
    if (title) return { title: title.slice(0, MAX_TITLE_LENGTH), autoNamed: true }
  }

  return { title: (options.fallback ?? '').slice(0, MAX_TITLE_LENGTH), autoNamed: true }
}

/**
 * 「开始规划」是否被拦下：顺序校验不通过，或天数超过 {@link MAX_PLANNING_DAYS}。
 *
 * <p>与 {@link TripDateCheck.ok} 的区别：ok 是所有提交路径（含保存草稿）的底线，
 * 超长只阻塞「立刻展开 AI 规划」这一条路径。
 */
export function isTripPlanningBlocked(check: TripDateCheck): boolean {
  return !check.ok || check.exceedsPlanningLimit
}
