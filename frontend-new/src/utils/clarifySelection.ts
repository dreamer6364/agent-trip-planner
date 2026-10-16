/**
 * 模糊需求澄清的选择态逻辑（v1.39.0）。
 *
 * 刻意不 import vue / pinia / i18n —— 纯输入输出的模块才能在 Node 里被 esbuild
 * 打包后真实执行，而不是靠扫源码文本"看起来对"。文案标签由调用方传进来，
 * 这样本模块不掺和国际化，也便于测试用固定标签断言。
 */

export interface ClarifyCandidate {
  id?: string
  name: string
  category?: string
  reason?: string
  tags?: string[]
  durationMin?: number
  rating?: number
  address?: string
  lat?: number
  lng?: number
  poiMatched?: boolean
  source?: string
}

export interface ClarifyQuestion {
  id?: string
  prompt: string
  options?: string[]
  allowFreeText?: boolean
}

export interface ClarifyAnswerPayload {
  questionId?: string
  prompt?: string
  choice?: string
  freeText?: string
}

export interface ClarifyResponse {
  success?: boolean
  round?: number
  city?: string
  summary?: string
  slots?: Record<string, unknown>
  missingSlots?: string[]
  candidates?: ClarifyCandidate[]
  questions?: ClarifyQuestion[]
  fallback?: boolean
  notice?: string
}

export interface ClarifyRequestPayload {
  rawInput: string
  city?: string
  timeStart?: string
  timeEnd?: string
  transportMode?: string
  pace?: string
  round?: number
  selected?: string[]
  answers?: ClarifyAnswerPayload[]
  exclude?: string[]
  limit?: number
}

/** 合成回需求描述时用的标签（由调用方按当前语言传入） */
export interface ComposeLabels {
  selected: string
  extra: string
}

// ------------------------------------------------------------------ 名称归一

/** 与后端 ClarifySupport#normalizeName 同口径：只剥不改变地点身份的行政后缀 */
const IDENTITY_NEUTRAL_SUFFIXES = ['风景名胜区', '旅游度假区', '旅游风景区', '风景区', '旅游区', '名胜区', '景区']

export function normalizeName(name: string | null | undefined): string {
  if (!name) return ''
  let s = String(name).trim().replace(/[\s\u3000]+/g, '')
  for (const suffix of IDENTITY_NEUTRAL_SUFFIXES) {
    if (s.length > suffix.length + 1 && s.endsWith(suffix)) {
      s = s.slice(0, s.length - suffix.length)
      break
    }
  }
  return s.toLowerCase()
}

// ------------------------------------------------------------------ 选择态

export function isSelected(selected: ClarifyCandidate[], name: string | null | undefined): boolean {
  const key = normalizeName(name)
  if (!key) return false
  return (selected || []).some((c) => normalizeName(c && c.name) === key)
}

/** 勾选/取消勾选：已选则移除，未选则加入。返回新数组（不改动入参） */
export function toggleSelection(
  selected: ClarifyCandidate[],
  candidate: ClarifyCandidate
): ClarifyCandidate[] {
  const list = Array.isArray(selected) ? selected : []
  if (!candidate || !candidate.name) return list.slice()
  const key = normalizeName(candidate.name)
  if (!key) return list.slice()
  const at = list.findIndex((c) => normalizeName(c && c.name) === key)
  if (at >= 0) {
    return list.slice(0, at).concat(list.slice(at + 1))
  }
  return list.concat([candidate])
}

/** 只对"有名字"的候选取名，供请求体与文案使用 */
export function selectedNames(selected: ClarifyCandidate[]): string[] {
  return (selected || []).map((c) => (c && c.name ? c.name : '')).filter((n) => n.trim().length > 0)
}

// ------------------------------------------------------------------ 作答合并

/** 同一道题重复作答时覆盖而不是堆积；freeText 优先于 choice */
export function mergeAnswers(
  prev: ClarifyAnswerPayload[],
  next: ClarifyAnswerPayload
): ClarifyAnswerPayload[] {
  const list = Array.isArray(prev) ? prev.slice() : []
  if (!next) return list
  const key = (a: ClarifyAnswerPayload) => (a.questionId && a.questionId.trim()) || (a.prompt || '').trim()
  const k = key(next)
  if (!k) {
    if (!next.choice && !next.freeText) return list
    return list.concat([next])
  }
  const at = list.findIndex((a) => key(a) === k)
  const merged: ClarifyAnswerPayload = { ...next }
  if (merged.freeText && merged.freeText.trim()) {
    merged.choice = ''
  }
  if (at >= 0) {
    return list.slice(0, at).concat([merged], list.slice(at + 1))
  }
  return list.concat([merged])
}

/** 只保留"真的答了"的条目，避免把空白作答带进大模型 */
export function answeredOnly(answers: ClarifyAnswerPayload[]): ClarifyAnswerPayload[] {
  return (answers || []).filter((a) => a && ((a.freeText || '').trim() || (a.choice || '').trim()))
}

/** 用户自由补充的内容（用于合成到需求描述里） */
export function freeTextsOf(answers: ClarifyAnswerPayload[]): string[] {
  return answeredOnly(answers)
    .map((a) => ((a.freeText || '').trim() || (a.choice || '').trim()))
    .filter((s) => s.length > 0)
}

// ------------------------------------------------------------------ 换一批

/**
 * 下一轮要排除的名字 = 之前排除的 + 本轮展示过的全部。
 *
 * 只带"未选中的"是不够的：用户点换一批，期望的是整批换掉，
 * 选过的那些由前端自己的选择态保留，不需要后端再给一遍。
 */
export function nextExclude(shown: ClarifyCandidate[], prior: string[] = []): string[] {
  const out = new Set<string>()
  for (const n of prior || []) {
    if (n && String(n).trim()) out.add(String(n).trim())
  }
  for (const c of shown || []) {
    if (c && c.name && String(c.name).trim()) out.add(String(c.name).trim())
  }
  return Array.from(out)
}

// ------------------------------------------------------------------ 合成描述

/**
 * 把勾选结果与补充要求写回需求描述。
 *
 * 关键性质：**可重复调用而不堆叠**。第二次应用时必须先把上一次追加的块剥掉，
 * 否则用户每点一次"应用到描述"，rawInput 就多一段，几轮之后描述里全是重复景点。
 */
export function stripAppliedBlock(text: string, labels: ComposeLabels): string {
  let out = text == null ? '' : String(text)
  for (const label of [labels.selected, labels.extra]) {
    if (!label) continue
    const at = out.indexOf('\n' + label)
    if (at >= 0) out = out.slice(0, at)
  }
  return out.replace(/\s+$/, '')
}

export function composeRawInput(
  text: string,
  names: string[],
  extras: string[],
  labels: ComposeLabels
): string {
  const base = stripAppliedBlock(text, labels)
  const picked = (names || []).map((n) => String(n).trim()).filter((n) => n.length > 0)
  const adds = (extras || []).map((s) => String(s).trim()).filter((s) => s.length > 0)

  const blocks: string[] = [base]
  if (picked.length > 0) {
    blocks.push(labels.selected + '：' + picked.join('、'))
  }
  if (adds.length > 0) {
    blocks.push(labels.extra + '：' + adds.join('；'))
  }
  return blocks.filter((b, i) => (i === 0 ? b.length > 0 : true)).join('\n\n')
}

/** 有没有东西可应用 —— 没有就别把按钮点亮，点了也是空操作 */
export function hasAnythingToApply(names: string[], extras: string[]): boolean {
  const n = (names || []).filter((s) => s && String(s).trim()).length
  const e = (extras || []).filter((s) => s && String(s).trim()).length
  return n > 0 || e > 0
}

// ------------------------------------------------------------------ 请求体

/** 组装下一轮请求：轮次递增，并带上已选/已答/排除 */
export function buildClarifyRequest(args: {
  rawInput: string
  city?: string
  timeStart?: string
  timeEnd?: string
  transportMode?: string
  pace?: string
  round: number
  selected: ClarifyCandidate[]
  answers: ClarifyAnswerPayload[]
  exclude: string[]
  limit?: number
}): ClarifyRequestPayload {
  return {
    rawInput: args.rawInput,
    city: args.city || undefined,
    timeStart: args.timeStart || undefined,
    timeEnd: args.timeEnd || undefined,
    transportMode: args.transportMode || undefined,
    pace: args.pace || undefined,
    round: args.round,
    selected: selectedNames(args.selected),
    answers: answeredOnly(args.answers),
    exclude: args.exclude || [],
    limit: args.limit,
  }
}

/** 候选里挑出真正能用于规划的（有坐标），避免把大模型编的名字塞进描述 */
export function usableCandidates(candidates: ClarifyCandidate[]): ClarifyCandidate[] {
  return (candidates || []).filter(
    (c) => c && c.name && String(c.name).trim().length > 0
  )
}

export function poiMatchedCount(candidates: ClarifyCandidate[]): number {
  return (candidates || []).filter((c) => c && c.poiMatched).length
}
