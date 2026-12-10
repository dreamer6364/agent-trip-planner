<script setup lang="ts">
import { ref, watch, onMounted, onUnmounted, nextTick } from 'vue'
import { useI18n } from 'vue-i18n'
import { tripApi } from '@/api/trip'
import type { AssistantMemory, TripChatMessage } from '@/api/types'
import { createTaskScope } from '@/utils/taskScope'
import { formatDurationText } from '@/utils/activity'

/**
 * 规划后对话（v1.41.0 功能 2 起，v1.44.0 功能 3 扩展为对话助手）。
 *
 * <p>右下角悬浮按钮 + 右侧抽屉。用户用自然语言跟助手说话：
 * 改行程（"把故宫换成颐和园"）、问诊断（"太赶了"）、闲聊/求推荐（"你好"、
 * "推荐个博物馆"）。后端解析成结构化意图并落地成新版本，这里实时刷新。
 *
 * <p>不是改稿指令的话（寒暄/提问/求推荐）由对话助手接住：回复就是一句话，
 * 求推荐的轮次附带真实候选卡片，点一张卡就加进行程 —— 与泛指词被拦下时
 * （功能 2A）走的是同一套卡片与同一个点选接口。
 *
 * <h3>为什么用 TaskScope</h3>
 * 抽屉随详情页一起卸载时，正在飞的改稿请求如果回来继续写状态/弹 toast，
 * 就是 ISSUE-050 那类「幽灵任务」。这里统一走 `scope.run()`，
 * 卸载后 onSuccess/onError 都不再进 —— 只靠 props 判断是不够的
 * （组件卸载时 props 停在最后一帧，看起来还是"活着"）。
 */
const props = defineProps<{
  tripId: string
}>()

const emit = defineEmits<{
  /** 一次改稿真的落地了，父级需要刷新行程与版本列表 */
  applied: []
}>()

const { t, te } = useI18n()

const scope = createTaskScope()
onMounted(() => window.addEventListener('keydown', handleEscapeKey))
onUnmounted(() => {
  scope.dispose()
  window.removeEventListener('keydown', handleEscapeKey)
})

const open = ref(false)
const messages = ref<TripChatMessage[]>([])
const draft = ref('')
const sending = ref(false)
const loadingHistory = ref(false)
const memoryOpen = ref(false)
const memories = ref<AssistantMemory[]>([])
const loadingMemories = ref(false)
const clearingMemories = ref(false)
const memoryNotice = ref('')
const messageListRef = ref<HTMLElement | null>(null)
const textareaRef = ref<HTMLTextAreaElement | null>(null)
const fabRef = ref<HTMLButtonElement | null>(null)
/** 列表离底是否超过阈值：决定「回到底部」按钮显隐 */
const showBackToBottom = ref(false)

/** 打开抽屉时拉一次历史；对话是后端持久化的，刷新页面也还在 */
watch(open, (isOpen) => {
  if (isOpen) {
    void loadHistory()
    // 打开即可输入：焦点直接落在输入框，键盘用户不用 Tab 一路找
    void nextTick(() => textareaRef.value?.focus())
  } else {
    // 关闭后焦点还给悬浮按钮，键盘用户不至于迷路在页面深处
    void nextTick(() => fabRef.value?.focus())
  }
})

/**
 * 打开抽屉时拉历史；对话是后端持久化的，刷新页面也还在。
 *
 * <p>滚动必须发生在 `loadingHistory` 落回 false、消息列表真正渲染之后。
 * 曾经的写法在 `onSuccess` 里就 `scrollToBottom()`，那一刻模板还在渲染
 * 「加载中」占位符，列表的 scrollHeight 还没长出来，滚动落在占位高度上，
 * 等列表渲染完已没人再滚第二次 —— 于是每次打开抽屉都停在历史顶部。
 */
async function loadHistory() {
  loadingHistory.value = true
  await scope.run(() => tripApi.getChatHistory(props.tripId), {
    onSuccess: (list) => {
      messages.value = Array.isArray(list) ? list : []
    },
    onError: () => {
      // 历史拉不到不影响继续改稿，静默降级为空列表
      messages.value = []
    },
  })
  loadingHistory.value = false
  if (scope.isActive()) {
    scrollToBottom()
  }
}

/** 记忆面板：展开时按需拉取，收起不占请求；再次展开会刷新 */
async function toggleMemoryPanel() {
  if (memoryOpen.value) {
    memoryOpen.value = false
    return
  }
  memoryOpen.value = true
  await loadMemories()
}

async function loadMemories() {
  loadingMemories.value = true
  memoryNotice.value = ''
  await scope.run(() => tripApi.getChatMemories(props.tripId), {
    onSuccess: (list) => {
      memories.value = Array.isArray(list) ? list : []
    },
    onError: () => {
      memories.value = []
      memoryNotice.value = t('chat.memory.loadFailed')
    },
  })
  loadingMemories.value = false
}

function refreshMemoriesIfOpen() {
  if (memoryOpen.value) void loadMemories()
}

async function clearMemories() {
  if (clearingMemories.value || memories.value.length === 0) return
  if (!window.confirm(t('chat.memory.clearConfirm'))) return
  clearingMemories.value = true
  memoryNotice.value = ''
  await scope.run(() => tripApi.clearChatMemories(props.tripId), {
    onSuccess: (result) => {
      const count = result?.cleared ?? 0
      memories.value = []
      memoryNotice.value = t('chat.memory.cleared', { count })
    },
    onError: () => {
      memoryNotice.value = t('chat.memory.loadFailed')
    },
  })
  clearingMemories.value = false
}

async function send() {
  const text = draft.value.trim()
  if (!text || sending.value) return

  draft.value = ''
  sending.value = true
  // 乐观地先把用户这句显示出来：后端落库成功与否，用户都不该看到自己刚发的字消失
  messages.value.push({ role: 'user', content: text })
  scrollToBottom()

  await scope.run(() => tripApi.sendChatMessage(props.tripId, text), {
    onSuccess: (reply) => {
      if (reply) {
        messages.value.push(reply)
        if (reply.applied) {
          emit('applied')
        }
        refreshMemoriesIfOpen()
      }
      scrollToBottom()
    },
    onError: () => {
      // 失败也要给个交代，否则用户以为发出去了却毫无反应
      messages.value.push({
        role: 'assistant',
        content: t('chat.sendFailed'),
        applied: false,
      })
      scrollToBottom()
    },
  })
  sending.value = false
}

/** 距底部多少像素内算「贴底」（handleListScroll 与 scrollToBottom 共用同一口径） */
const BACK_TO_BOTTOM_THRESHOLD = 48

function scrollToBottom(smooth = false) {
  void nextTick(() => {
    const el = messageListRef.value
    if (el) {
      if (smooth) {
        el.scrollTo({ top: el.scrollHeight, behavior: 'smooth' })
      } else {
        el.scrollTop = el.scrollHeight
      }
      showBackToBottom.value = false
    }
  })
}

/** 列表滚动时维护「回到底部」按钮显隐：只有真的离底了才出现 */
function handleListScroll() {
  const el = messageListRef.value
  if (!el) return
  showBackToBottom.value = el.scrollHeight - el.scrollTop - el.clientHeight > BACK_TO_BOTTOM_THRESHOLD
}

function jumpToBottom() {
  scrollToBottom(true)
}

/** Esc 关闭抽屉：与背景点击、右上角按钮同一个出口 */
function handleEscapeKey(event: KeyboardEvent) {
  if (event.key === 'Escape' && open.value) {
    open.value = false
  }
}

function handleKeydown(event: KeyboardEvent) {
  // Enter 发送、Shift+Enter 换行；中文输入法组字期间不发送（否则一按回车就把半成品发出去）
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
    event.preventDefault()
    void send()
  }
}

/** 建议说法：降低"不知道能说什么"的门槛（改稿、诊断、闲聊各来一条） */
const suggestions = [
  '把故宫换成颐和园',
  '去掉第二天下午的活动',
  '加个咖啡馆',
  '故宫只留 1 小时',
  '太赶了',
  '对比最近两个版本',
  '第二天交通要多久',
  '你记得我改过什么吗',
  '你好',
  '有什么好玩的？',
]

/** 候选地点卡片（功能 2A）：从助手消息的 resultJson 里解析出来 */
interface PlaceCandidate {
  name: string
  type?: string
  address?: string
  rating?: number
  source?: string
  /** 候选坐标：带上可让后端省一次地理编码 */
  lat?: number
  lng?: number
}

/** 诊断建议卡片（功能 2B）：系统算完负荷后给的可执行建议 */
interface DaySuggestion {
  id: string
  label: string
  action?: string
  targetName?: string
  durationMin?: number
}

/** 「放不下」决策卡片（v1.48.0）：换掉一个安排，或仍要放入当天末尾 */
interface FitDecision {
  day: number
  newName: string
  insertLabel: string
  replaceCandidates: { name: string; label: string }[]
}

/** 版本对比卡片（v1.49.0）：两版之间新增/移除/调整了什么 */
interface CompareStop {
  name: string
  day: number
}

interface ChangedStop extends CompareStop {
  changes: string[]
}

interface VersionCompare {
  leftNum: number
  rightNum: number
  added: CompareStop[]
  removed: CompareStop[]
  changed: ChangedStop[]
  kept: number
  leftVisitMin: number
  rightVisitMin: number
  leftTravelMin: number
  rightTravelMin: number
}

/** 版本列表卡片（v1.49.0） */
interface VersionBrief {
  versionNum: number
  statusText: string
  createdAt?: string
  activityCount: number
  latest: boolean
}

/** 交通耗时卡片（v1.49.0）：当天/全程的已落库时长，或两地各方式路线 */
interface TransportLeg {
  from: string
  to: string
  mode?: string
  modeText?: string
  durationMin: number
  distanceKm?: number
  estimated?: boolean
}

interface TransportMode {
  mode: string
  label?: string
  durationMin: number
  distanceKm?: number
  cost?: number
  estimated?: boolean
}

interface TransportDay {
  day: number
  travelMin: number
  activityCount: number
}

interface TransportInfo {
  scope: 'day' | 'trip' | 'route'
  day?: number
  from?: string
  to?: string
  totalMin?: number
  distanceKm?: number
  estimated?: boolean
  legs: TransportLeg[]
  modes: TransportMode[]
  days: TransportDay[]
}

/**
 * 解析一条助手消息里的候选地点。
 *
 * <p>候选只在"泛指词被硬闸门拦下"那一轮存在，且只显示一次 ——
 * 用户点过之后这条消息就不再给卡片（{@code shouldShowCandidates} 判）。
 * 解析失败一律当没有候选：卡片是增强项，不能因为它把消息流搞崩。
 */
function candidatesOf(msg: TripChatMessage): PlaceCandidate[] {
  if (msg.role !== 'assistant' || !msg.resultJson) return []
  try {
    const parsed = JSON.parse(msg.resultJson) as { candidates?: unknown }
    const list = Array.isArray(parsed.candidates) ? parsed.candidates : []
    return list
      .filter((c): c is Record<string, unknown> => !!c && typeof c === 'object')
      .map((c) => ({
        name: String(c.name ?? ''),
        type: c.type == null ? undefined : String(c.type),
        address: c.address == null ? undefined : String(c.address),
        rating: typeof c.rating === 'number' ? c.rating : undefined,
        source: c.source == null ? undefined : String(c.source),
        lat: typeof c.lat === 'number' ? c.lat : undefined,
        lng: typeof c.lng === 'number' ? c.lng : undefined,
      }))
      .filter((c) => c.name.length > 0)
  } catch {
    return []
  }
}

/**
 * 解析一条助手消息里的诊断建议（功能 2B）。
 *
 * <p>与候选地点同一个套路：只在「抱怨赶/满 → 系统算完负荷」那一轮存在。
 * 解析失败一律当没有建议 —— 卡片是增强项，不能因为它把消息流搞崩。
 */
function suggestionsOf(msg: TripChatMessage): DaySuggestion[] {
  if (msg.role !== 'assistant' || !msg.resultJson) return []
  try {
    const parsed = JSON.parse(msg.resultJson) as { suggestions?: unknown }
    const list = Array.isArray(parsed.suggestions) ? parsed.suggestions : []
    return list
      .filter((s): s is Record<string, unknown> => !!s && typeof s === 'object')
      .map((s) => ({
        id: String(s.id ?? ''),
        label: String(s.label ?? ''),
        action: s.action == null ? undefined : String(s.action),
        targetName: s.targetName == null ? undefined : String(s.targetName),
        durationMin: typeof s.durationMin === 'number' ? s.durationMin : undefined,
      }))
      .filter((s) => s.id.length > 0 && s.label.length > 0)
  } catch {
    return []
  }
}

/**
 * 解析一条助手消息里的「放不下」决策（v1.48.0）。
 *
 * <p>只在「加景点但没有空档、末尾也接不上」那一轮存在。候选里每个
 * {@code name} 都是服务端存下的替换目标，{@code insertLabel} 已经写好了
 * 落点后果（会排到几点）。解析失败一律当没有卡片 —— 卡片是增强项。
 */
function fitDecisionOf(msg: TripChatMessage): FitDecision | null {
  if (msg.role !== 'assistant' || !msg.resultJson) return null
  try {
    const parsed = JSON.parse(msg.resultJson) as { needFitDecision?: unknown; dayFit?: unknown }
    if (parsed.needFitDecision !== true || !parsed.dayFit || typeof parsed.dayFit !== 'object') {
      return null
    }
    const fit = parsed.dayFit as Record<string, unknown>
    const list = Array.isArray(fit.replaceCandidates) ? fit.replaceCandidates : []
    const replaceCandidates = list
      .filter((c): c is Record<string, unknown> => !!c && typeof c === 'object')
      .map((c) => ({ name: String(c.name ?? ''), label: String(c.label ?? '') }))
      .filter((c) => c.name.length > 0 && c.label.length > 0)
    const insertLabel = String(fit.insertLabel ?? '')
    if (replaceCandidates.length === 0 && insertLabel.length === 0) return null
    return {
      day: typeof fit.day === 'number' ? fit.day : 0,
      newName: String(fit.newName ?? ''),
      insertLabel,
      replaceCandidates,
    }
  } catch {
    return null
  }
}

function insightResultOf(msg: TripChatMessage): Record<string, unknown> | null {
  if (msg.role !== 'assistant' || !msg.resultJson) return null
  try {
    const parsed = JSON.parse(msg.resultJson) as unknown
    return parsed && typeof parsed === 'object' ? parsed as Record<string, unknown> : null
  } catch {
    return null
  }
}

function recordAt(source: Record<string, unknown>, key: string): Record<string, unknown> | null {
  const value = source[key]
  return value && typeof value === 'object' && !Array.isArray(value)
    ? value as Record<string, unknown>
    : null
}

function numberAt(source: Record<string, unknown>, key: string, fallback = 0): number {
  const value = source[key]
  return typeof value === 'number' && Number.isFinite(value) ? value : fallback
}

function textAt(source: Record<string, unknown>, key: string, fallback = ''): string {
  const value = source[key]
  return value == null ? fallback : String(value)
}

function stopsOf(value: unknown): CompareStop[] {
  if (!Array.isArray(value)) return []
  return value
    .filter((v): v is Record<string, unknown> => !!v && typeof v === 'object')
    .map((v) => ({ name: textAt(v, 'name'), day: numberAt(v, 'day', 1) }))
    .filter((v) => v.name.length > 0)
}

function changedStopsOf(value: unknown): ChangedStop[] {
  if (!Array.isArray(value)) return []
  return value
    .filter((v): v is Record<string, unknown> => !!v && typeof v === 'object')
    .map((v) => ({
      name: textAt(v, 'name'),
      day: numberAt(v, 'day', 1),
      changes: Array.isArray(v.changes) ? v.changes.map((c) => String(c)) : [],
    }))
    .filter((v) => v.name.length > 0)
}

/** 版本对比卡片：只在 canCompare=true 的版本对比轮出现 */
function versionCompareOf(msg: TripChatMessage): VersionCompare | null {
  const data = insightResultOf(msg)
  if (!data || data.kind !== 'version_compare' || data.canCompare !== true) return null
  const summary = recordAt(data, 'summary') ?? {}
  return {
    leftNum: numberAt(data, 'leftVersionNum'),
    rightNum: numberAt(data, 'rightVersionNum'),
    added: stopsOf(data.added),
    removed: stopsOf(data.removed),
    changed: changedStopsOf(data.changed),
    kept: numberAt(summary, 'kept'),
    leftVisitMin: numberAt(summary, 'leftVisitMin'),
    rightVisitMin: numberAt(summary, 'rightVisitMin'),
    leftTravelMin: numberAt(summary, 'leftTravelMin'),
    rightTravelMin: numberAt(summary, 'rightTravelMin'),
  }
}

/** 版本列表卡片：列出 vN、状态、时间、活动数 */
function versionListOf(msg: TripChatMessage): VersionBrief[] {
  const data = insightResultOf(msg)
  if (!data || data.kind !== 'version_list' || !Array.isArray(data.versions)) return []
  return data.versions
    .filter((v): v is Record<string, unknown> => !!v && typeof v === 'object')
    .map((v) => ({
      versionNum: numberAt(v, 'versionNum'),
      statusText: textAt(v, 'statusText'),
      createdAt: v.createdAt == null ? undefined : String(v.createdAt),
      activityCount: numberAt(v, 'activityCount'),
      latest: v.latest === true,
    }))
    .filter((v) => v.versionNum > 0)
}

/** 交通耗时卡片：当天/全程读已落库时长，两地读各方式路线 */
function transportOf(msg: TripChatMessage): TransportInfo | null {
  const data = insightResultOf(msg)
  if (!data || data.kind !== 'transport') return null
  const raw = recordAt(data, 'transport')
  if (!raw) return null
  const scope = textAt(raw, 'scope')
  if (scope !== 'day' && scope !== 'trip' && scope !== 'route') return null

  const legs = Array.isArray(raw.legs)
    ? raw.legs
        .filter((v): v is Record<string, unknown> => !!v && typeof v === 'object')
        .map((v) => ({
          from: textAt(v, 'from'),
          to: textAt(v, 'to'),
          mode: v.mode == null ? undefined : String(v.mode),
          modeText: v.modeText == null ? undefined : String(v.modeText),
          durationMin: numberAt(v, 'durationMin'),
          distanceKm: typeof v.distanceKm === 'number' ? v.distanceKm : undefined,
          estimated: v.estimated === true,
        }))
        .filter((v) => v.from.length > 0 && v.to.length > 0)
    : []

  const modes = Array.isArray(raw.modes)
    ? raw.modes
        .filter((v): v is Record<string, unknown> => !!v && typeof v === 'object')
        .map((v) => ({
          mode: textAt(v, 'mode'),
          label: v.label == null ? undefined : String(v.label),
          durationMin: numberAt(v, 'durationMin'),
          distanceKm: typeof v.distanceKm === 'number' ? v.distanceKm : undefined,
          cost: typeof v.cost === 'number' ? v.cost : undefined,
          estimated: v.estimated === true,
        }))
        .filter((v) => v.mode.length > 0 && v.durationMin > 0)
    : []

  const days = Array.isArray(raw.days)
    ? raw.days
        .filter((v): v is Record<string, unknown> => !!v && typeof v === 'object')
        .map((v) => ({
          day: numberAt(v, 'day', 1),
          travelMin: numberAt(v, 'travelMin'),
          activityCount: numberAt(v, 'activityCount'),
        }))
    : []

  return {
    scope,
    day: typeof raw.day === 'number' ? raw.day : undefined,
    from: raw.from == null ? undefined : String(raw.from),
    to: raw.to == null ? undefined : String(raw.to),
    totalMin: numberAt(raw, 'totalMin'),
    distanceKm: typeof raw.distanceKm === 'number' ? raw.distanceKm : undefined,
    estimated: raw.estimated === true,
    legs,
    modes,
    days,
  }
}

function modeLabel(mode?: string, fallback?: string): string {
  if (!mode) return fallback ?? ''
  const key = `transport.${mode}`
  return te(key) ? t(key) : (fallback ?? mode)
}

function scopeLabel(info: TransportInfo | null): string {
  if (!info) return ''
  if (info.scope === 'route') {
    return t('chat.insight.routeScope', { from: info.from ?? '', to: info.to ?? '' })
  }
  if (info.scope === 'day') {
    return t('chat.insight.dayShort', { day: info.day ?? 1 })
  }
  return t('chat.insight.tripScope')
}

function dayLabel(day: number): string {
  return t('chat.insight.dayShort', { day })
}

function joinChanges(changes: string[]): string {
  return changes.join(t('chat.insight.sep'))
}

/** 正在落地的那条消息 id：同一批卡片只让点一次，连点不会并发请求 */
const choosingId = ref<string | null>(null)
const applyingId = ref<string | null>(null)
const fittingId = ref<string | null>(null)

/**
 * 「这批卡片还该不该显示」的唯一判据（2A 候选与 2B 建议共用）。
 *
 * <p>抽成一个是为了两处口径永远一致：漏改任何一处，就会出现
 * "建议点过了还挂着卡片"或"候选被落地结果藏掉"这种不对称行为。
 */
/** 这条回复里还有没有"等用户点一下"的步骤（多意图时可能与 applied=true 共存） */
function pendingDecision(msg: TripChatMessage): boolean {
  if (!msg.resultJson) return false
  try {
    const parsed = JSON.parse(msg.resultJson) as { needChoice?: unknown; needFitDecision?: unknown }
    return parsed.needChoice === true || parsed.needFitDecision === true
  } catch {
    return false
  }
}

function shouldShowCards(msg: TripChatMessage, index: number): boolean {
  // 多意图消息里可能已经落地了一部分（applied=true），但还剩一个待挑地点/待决策的步骤。
  // 这种卡片必须照常显示；否则用户看到「已删故宫」却找不到刚才推荐的咖啡馆卡片。
  const pending = pendingDecision(msg)
  if (msg.applied && !pending) return false
  const hasPickAfter = messages.value
    .slice(index + 1)
    .some((m) => m.role === 'user' && m.content.startsWith('选：'))
  return !hasPickAfter
}

async function choose(msg: TripChatMessage, candidate: PlaceCandidate) {
  if (!msg.id || choosingId.value) return
  choosingId.value = msg.id
  // 先乐观显示"选：XX"，和后端落库的那条对得上；失败时下面会补一条说明
  messages.value.push({ role: 'user', content: `选：${candidate.name}` })
  scrollToBottom()

  await scope.run(
    () => tripApi.chooseChatPlace(props.tripId, msg.id as string, {
      name: candidate.name,
      lat: candidate.lat,
      lng: candidate.lng,
    }),
    {
      onSuccess: (reply) => {
        if (reply) {
          messages.value.push(reply)
          if (reply.applied) {
            emit('applied')
          }
          refreshMemoriesIfOpen()
        }
        scrollToBottom()
      },
      onError: () => {
        messages.value.push({
          role: 'assistant',
          content: t('chat.sendFailed'),
          applied: false,
        })
        scrollToBottom()
      },
    },
  )
  choosingId.value = null
}

/**
 * 点一条诊断建议，让后端按服务端算好的命令落地（功能 2B）。
 *
 * <p>与 {@link choose} 同款异步收口：乐观插入「选：…」、scope.run 判活、
 * applyingId 防连点。只传建议 id，动作/目标/时长都以服务端存的为准。
 */
async function applySuggestion(msg: TripChatMessage, suggestion: DaySuggestion) {
  if (!msg.id || applyingId.value) return
  applyingId.value = msg.id
  messages.value.push({ role: 'user', content: `选：${suggestion.label}` })
  scrollToBottom()

  await scope.run(
    () => tripApi.applySuggestion(props.tripId, msg.id as string, suggestion.id),
    {
      onSuccess: (reply) => {
        if (reply) {
          messages.value.push(reply)
          if (reply.applied) {
            emit('applied')
          }
          refreshMemoriesIfOpen()
        }
        scrollToBottom()
      },
      onError: () => {
        messages.value.push({
          role: 'assistant',
          content: t('chat.sendFailed'),
          applied: false,
        })
        scrollToBottom()
      },
    },
  )
  applyingId.value = null
}

/**
 * 对「当天放不下」的询问做出选择（v1.48.0）。
 *
 * <p>与 {@link choose} / {@link applySuggestion} 同款异步收口：乐观插入
 * 「选：…」、scope.run 判活、fittingId 防连点。替换目标只传名字，
 * 地点/时长/坐标都以服务端消息里存的那份为准。
 */
async function chooseFit(msg: TripChatMessage, pick: {
  choice: 'replace' | 'insert'
  targetName?: string
  label: string
}) {
  if (!msg.id || fittingId.value) return
  fittingId.value = msg.id
  messages.value.push({ role: 'user', content: `选：${pick.label}` })
  scrollToBottom()

  await scope.run(
    () => tripApi.chooseChatFit(props.tripId, msg.id as string, {
      choice: pick.choice,
      targetName: pick.targetName,
    }),
    {
      onSuccess: (reply) => {
        if (reply) {
          messages.value.push(reply)
          if (reply.applied) {
            emit('applied')
          }
          refreshMemoriesIfOpen()
        }
        scrollToBottom()
      },
      onError: () => {
        messages.value.push({
          role: 'assistant',
          content: t('chat.sendFailed'),
          applied: false,
        })
        scrollToBottom()
      },
    },
  )
  fittingId.value = null
}
</script>

<template>
  <!-- 悬浮按钮 -->
  <button
    ref="fabRef"
    type="button"
    class="fixed bottom-6 right-6 z-40 flex h-14 w-14 items-center justify-center rounded-full bg-gradient-to-r from-brand-600 to-accent-600 text-white shadow-lg shadow-brand-500/30 transition-all hover:scale-105 hover:shadow-xl active:scale-95"
    :aria-label="t('chat.open')"
    @click="open = true"
  >
    <svg class="h-6 w-6" fill="none" stroke="currentColor" viewBox="0 0 24 24">
      <path
        stroke-linecap="round"
        stroke-linejoin="round"
        stroke-width="2"
        d="M8 12h.01M12 12h.01M16 12h.01M21 12c0 4.418-4.03 8-9 8a9.863 9.863 0 01-4.255-.949L3 20l1.395-3.72C3.512 15.042 3 13.574 3 12c0-4.418 4.03-8 9-8s9 3.582 9 8z"
      />
    </svg>
  </button>

  <!-- 抽屉 -->
  <Teleport to="body">
    <Transition name="chat-drawer">
      <div v-if="open" class="fixed inset-0 z-50 flex justify-end">
        <div class="absolute inset-0 bg-black/30 backdrop-blur-sm" @click="open = false" />

        <aside
          class="relative flex h-full w-full max-w-md flex-col bg-white shadow-2xl dark:bg-surface-800"
        >
          <!-- 头部 -->
          <header class="flex items-center justify-between border-b border-surface-200 px-5 py-4 dark:border-surface-700">
            <div>
              <h3 class="text-base font-bold text-surface-900 dark:text-white">{{ t('chat.title') }}</h3>
              <p class="mt-0.5 text-xs text-surface-500 dark:text-surface-400">{{ t('chat.subtitle') }}</p>
            </div>
            <div class="flex items-center gap-1">
              <button
                type="button"
                class="rounded-lg p-2 text-surface-400 transition-colors hover:bg-surface-100 hover:text-surface-600 dark:hover:bg-surface-700"
                :class="{ 'bg-surface-100 text-brand-600 dark:bg-surface-700 dark:text-brand-400': memoryOpen }"
                :aria-label="t('chat.memory.open')"
                :aria-expanded="memoryOpen"
                @click="toggleMemoryPanel"
              >
                <svg class="h-5 w-5" fill="none" stroke="currentColor" viewBox="0 0 24 24">
                  <path stroke-linecap="round" stroke-linejoin="round" stroke-width="2" d="M9 5H7a2 2 0 00-2 2v12a2 2 0 002 2h10a2 2 0 002-2V7a2 2 0 00-2-2h-2M9 5a2 2 0 002 2h2a2 2 0 002-2M9 5a2 2 0 012-2h2a2 2 0 012 2m-6 9l2 2 4-4" />
                </svg>
              </button>
              <button
                type="button"
                class="rounded-lg p-2 text-surface-400 transition-colors hover:bg-surface-100 hover:text-surface-600 dark:hover:bg-surface-700"
                :aria-label="t('common.close')"
                @click="open = false"
              >
                <svg class="h-5 w-5" fill="none" stroke="currentColor" viewBox="0 0 24 24">
                  <path stroke-linecap="round" stroke-linejoin="round" stroke-width="2" d="M6 18L18 6M6 6l12 12" />
                </svg>
              </button>
            </div>
          </header>

          <!-- 助手记忆（v1.55.0）：只列成功落地的改动，可一键清除 -->
          <div v-if="memoryOpen" class="border-b border-surface-200 bg-surface-50/70 px-5 py-3 dark:border-surface-700 dark:bg-surface-900/30">
            <div class="flex items-center justify-between gap-3">
              <p class="text-sm font-semibold text-surface-900 dark:text-white">{{ t('chat.memory.title') }}</p>
              <button
                v-if="memories.length > 0"
                type="button"
                :disabled="clearingMemories"
                class="text-xs font-medium text-rose-600 transition-colors hover:text-rose-700 disabled:cursor-not-allowed disabled:opacity-50 dark:text-rose-400"
                @click="clearMemories"
              >
                {{ clearingMemories ? t('chat.memory.clearing') : t('chat.memory.clear') }}
              </button>
            </div>
            <p v-if="loadingMemories" class="mt-2 text-xs text-surface-400">{{ t('chat.memory.loading') }}</p>
            <p v-else-if="memories.length === 0" class="mt-2 text-xs text-surface-400">{{ t('chat.memory.empty') }}</p>
            <ul v-else class="mt-2 max-h-44 space-y-1.5 overflow-y-auto pr-1">
              <li
                v-for="memory in memories"
                :key="memory.id"
                class="rounded-lg bg-white px-3 py-2 text-xs leading-relaxed text-surface-700 shadow-sm dark:bg-surface-700 dark:text-surface-200"
              >
                {{ memory.content }}
              </li>
            </ul>
            <p v-if="memoryNotice" class="mt-2 text-xs text-brand-600 dark:text-brand-400">{{ memoryNotice }}</p>
            <p class="mt-2 text-[11px] leading-relaxed text-surface-400">{{ t('chat.memory.hint') }}</p>
          </div>

          <!-- 消息流 -->
          <div class="relative flex-1 overflow-hidden">
            <div
              ref="messageListRef"
              class="h-full overflow-y-auto px-5 py-4"
              @scroll="handleListScroll"
            >
            <p v-if="loadingHistory && messages.length === 0" class="text-center text-sm text-surface-400">
              {{ t('chat.loading') }}
            </p>
            <p v-else-if="messages.length === 0" class="text-center text-sm text-surface-400">
              {{ t('chat.empty') }}
            </p>

            <ul v-else class="space-y-3">
              <li
                v-for="(msg, index) in messages"
                :key="msg.id ?? index"
                :class="[
                  'flex',
                  msg.role === 'user' ? 'justify-end' : 'justify-start',
                ]"
              >
                <div
                  :class="[
                    'max-w-[80%] rounded-2xl px-4 py-2.5 text-sm leading-relaxed',
                    msg.role === 'user'
                      ? 'bg-brand-600 text-white'
                      : 'bg-surface-100 text-surface-800 dark:bg-surface-700 dark:text-surface-100',
                  ]"
                >
                  <p class="whitespace-pre-wrap break-words">{{ msg.content }}</p>
                  <!-- 候选地点卡片：泛指词被拦下时，让用户点一个真实地名（功能 2A） -->
                  <div
                    v-if="msg.role === 'assistant' && shouldShowCards(msg, index) && candidatesOf(msg).length > 0"
                    class="mt-2 space-y-1.5"
                  >
                    <p class="text-xs font-medium text-surface-500 dark:text-surface-400">
                      {{ t('chat.pickOne') }}
                    </p>
                    <button
                      v-for="c in candidatesOf(msg)"
                      :key="c.name"
                      type="button"
                      :disabled="choosingId !== null"
                      class="block w-full rounded-xl border border-surface-200 bg-white px-3 py-2 text-left transition-colors hover:border-brand-300 hover:bg-brand-50 disabled:cursor-not-allowed disabled:opacity-50 dark:border-surface-600 dark:bg-surface-700 dark:hover:border-brand-500 dark:hover:bg-surface-600"
                      @click="choose(msg, c)"
                    >
                      <span class="flex items-baseline justify-between gap-2">
                        <span class="text-sm font-semibold text-surface-900 dark:text-white">
                          {{ c.name }}
                        </span>
                        <span
                          v-if="c.rating != null"
                          class="shrink-0 text-xs text-amber-500"
                        >★ {{ c.rating.toFixed(1) }}</span>
                      </span>
                      <span
                        v-if="c.type || c.address"
                        class="mt-0.5 block truncate text-xs text-surface-500 dark:text-surface-400"
                      >{{ [c.type, c.address].filter(Boolean).join(' · ') }}</span>
                    </button>
                  </div>
                  <!-- 诊断建议卡片：算完负荷后，点一条就直接改（功能 2B） -->
                  <div
                    v-if="msg.role === 'assistant' && shouldShowCards(msg, index) && suggestionsOf(msg).length > 0"
                    class="mt-2 space-y-1.5"
                  >
                    <p class="text-xs font-medium text-surface-500 dark:text-surface-400">
                      {{ t('chat.pickSuggestion') }}
                    </p>
                    <button
                      v-for="s in suggestionsOf(msg)"
                      :key="s.id"
                      type="button"
                      :disabled="applyingId !== null"
                      class="block w-full rounded-xl border border-surface-200 bg-white px-3 py-2 text-left transition-colors hover:border-brand-300 hover:bg-brand-50 disabled:cursor-not-allowed disabled:opacity-50 dark:border-surface-600 dark:bg-surface-700 dark:hover:border-brand-500 dark:hover:bg-surface-600"
                      @click="applySuggestion(msg, s)"
                    >
                      <span class="text-sm font-semibold text-surface-900 dark:text-white">
                        {{ s.label }}
                      </span>
                    </button>
                  </div>
                  <!-- 「放不下」决策卡片：换个安排，或仍要放入当天末尾（v1.48.0） -->
                  <div
                    v-if="msg.role === 'assistant' && shouldShowCards(msg, index) && fitDecisionOf(msg)"
                    class="mt-2 space-y-1.5"
                  >
                    <p class="text-xs font-medium text-surface-500 dark:text-surface-400">
                      {{ t('chat.fitAsk') }}
                    </p>
                    <button
                      v-for="c in (fitDecisionOf(msg)?.replaceCandidates ?? [])"
                      :key="c.name"
                      type="button"
                      :disabled="fittingId !== null"
                      class="block w-full rounded-xl border border-surface-200 bg-white px-3 py-2 text-left transition-colors hover:border-brand-300 hover:bg-brand-50 disabled:cursor-not-allowed disabled:opacity-50 dark:border-surface-600 dark:bg-surface-700 dark:hover:border-brand-500 dark:hover:bg-surface-600"
                      @click="chooseFit(msg, { choice: 'replace', targetName: c.name, label: c.label })"
                    >
                      <span class="text-sm font-semibold text-surface-900 dark:text-white">
                        {{ c.label }}
                      </span>
                    </button>
                    <button
                      v-if="fitDecisionOf(msg)?.insertLabel"
                      type="button"
                      :disabled="fittingId !== null"
                      class="block w-full rounded-xl border border-dashed border-surface-300 bg-white px-3 py-2 text-left transition-colors hover:border-brand-300 hover:bg-brand-50 disabled:cursor-not-allowed disabled:opacity-50 dark:border-surface-600 dark:bg-surface-700 dark:hover:border-brand-500 dark:hover:bg-surface-600"
                      @click="chooseFit(msg, { choice: 'insert', label: fitDecisionOf(msg)?.insertLabel ?? '' })"
                    >
                      <span class="text-sm font-medium text-surface-700 dark:text-surface-200">
                        {{ fitDecisionOf(msg)?.insertLabel }}
                      </span>
                    </button>
                  </div>
                  <!-- 版本对比卡片：两版之间新增/移除/调整了什么（v1.49.0） -->
                  <div
                    v-if="msg.role === 'assistant' && versionCompareOf(msg)"
                    class="mt-2 rounded-xl border border-surface-200 bg-white px-3 py-2.5 text-xs dark:border-surface-600 dark:bg-surface-700"
                  >
                    <p class="font-semibold text-surface-900 dark:text-white">
                      {{ t('chat.insight.compareTitle') }} · v{{ versionCompareOf(msg)?.leftNum }} → v{{ versionCompareOf(msg)?.rightNum }}
                    </p>
                    <div class="mt-2 flex flex-wrap gap-1.5">
                      <span class="rounded-full bg-emerald-50 px-2 py-0.5 text-[11px] font-medium text-emerald-700 dark:bg-emerald-900/30 dark:text-emerald-300">
                        {{ t('compare.status.added') }} {{ versionCompareOf(msg)?.added.length }}
                      </span>
                      <span class="rounded-full bg-rose-50 px-2 py-0.5 text-[11px] font-medium text-rose-700 dark:bg-rose-900/30 dark:text-rose-300">
                        {{ t('compare.status.removed') }} {{ versionCompareOf(msg)?.removed.length }}
                      </span>
                      <span class="rounded-full bg-amber-50 px-2 py-0.5 text-[11px] font-medium text-amber-700 dark:bg-amber-900/30 dark:text-amber-300">
                        {{ t('compare.status.changed') }} {{ versionCompareOf(msg)?.changed.length }}
                      </span>
                      <span class="rounded-full bg-surface-100 px-2 py-0.5 text-[11px] font-medium text-surface-600 dark:bg-surface-600 dark:text-surface-300">
                        {{ t('compare.status.kept') }} {{ versionCompareOf(msg)?.kept }}
                      </span>
                    </div>
                    <ul
                      v-if="(versionCompareOf(msg)?.added.length ?? 0) + (versionCompareOf(msg)?.removed.length ?? 0) > 0"
                      class="mt-2 space-y-0.5"
                    >
                      <li
                        v-for="a in (versionCompareOf(msg)?.added ?? [])"
                        :key="`add-${a.name}`"
                        class="text-emerald-700 dark:text-emerald-300"
                      >
                        {{ t('compare.status.added') }} {{ a.name }} · {{ dayLabel(a.day) }}
                      </li>
                      <li
                        v-for="r in (versionCompareOf(msg)?.removed ?? [])"
                        :key="`remove-${r.name}`"
                        class="text-rose-700 dark:text-rose-300"
                      >
                        {{ t('compare.status.removed') }} {{ r.name }} · {{ dayLabel(r.day) }}
                      </li>
                    </ul>
                    <ul v-if="(versionCompareOf(msg)?.changed.length ?? 0) > 0" class="mt-1.5 space-y-0.5">
                      <li
                        v-for="c in (versionCompareOf(msg)?.changed ?? [])"
                        :key="`change-${c.name}`"
                        class="text-amber-700 dark:text-amber-300"
                      >
                        {{ t('compare.status.changed') }} {{ c.name }} · {{ dayLabel(c.day) }}
                        <template v-if="c.changes.length"> · {{ joinChanges(c.changes) }}</template>
                      </li>
                    </ul>
                    <p class="mt-2 text-[11px] text-surface-500 dark:text-surface-400">
                      {{ t('compare.stats.visit') }} {{ formatDurationText(versionCompareOf(msg)?.leftVisitMin) }}
                      → {{ formatDurationText(versionCompareOf(msg)?.rightVisitMin) }}
                      · {{ t('compare.stats.transit') }} {{ formatDurationText(versionCompareOf(msg)?.leftTravelMin) }}
                      → {{ formatDurationText(versionCompareOf(msg)?.rightTravelMin) }}
                    </p>
                    <p class="mt-1 text-[11px] text-surface-400 dark:text-surface-500">
                      {{ t('chat.insight.compareHint') }}
                    </p>
                  </div>
                  <!-- 版本列表卡片（v1.49.0） -->
                  <div
                    v-if="msg.role === 'assistant' && versionListOf(msg).length > 0"
                    class="mt-2 rounded-xl border border-surface-200 bg-white px-3 py-2.5 text-xs dark:border-surface-600 dark:bg-surface-700"
                  >
                    <p class="font-semibold text-surface-900 dark:text-white">
                      {{ t('chat.insight.versionListTitle') }}
                    </p>
                    <ul class="mt-2 space-y-1">
                      <li
                        v-for="v in versionListOf(msg)"
                        :key="v.versionNum"
                        class="flex items-start justify-between gap-2"
                      >
                        <span class="font-semibold text-surface-900 dark:text-white">
                          v{{ v.versionNum }}
                          <span
                            v-if="v.latest"
                            class="ml-1 rounded bg-brand-50 px-1 py-0.5 text-[10px] font-medium text-brand-700 dark:bg-brand-900/30 dark:text-brand-300"
                          >{{ t('chat.insight.latest') }}</span>
                        </span>
                        <span class="text-right text-surface-500 dark:text-surface-400">
                          {{ v.statusText }} · {{ t('chat.insight.itemCount', { count: v.activityCount }) }}
                          <template v-if="v.createdAt"> · {{ v.createdAt }}</template>
                        </span>
                      </li>
                    </ul>
                    <p
                      v-if="versionListOf(msg).length >= 2"
                      class="mt-2 text-[11px] text-surface-400 dark:text-surface-500"
                    >
                      {{ t('chat.insight.listHint', {
                        left: versionListOf(msg)[1].versionNum,
                        right: versionListOf(msg)[0].versionNum,
                      }) }}
                    </p>
                  </div>
                  <!-- 交通耗时卡片：当天/全程读已落库时长，两地读各方式路线（v1.49.0） -->
                  <div
                    v-if="msg.role === 'assistant' && transportOf(msg)"
                    class="mt-2 rounded-xl border border-surface-200 bg-white px-3 py-2.5 text-xs dark:border-surface-600 dark:bg-surface-700"
                  >
                    <p class="font-semibold text-surface-900 dark:text-white">
                      {{ t('chat.insight.transportTitle') }} · {{ scopeLabel(transportOf(msg)) }}
                    </p>
                    <ul v-if="transportOf(msg)?.scope === 'route'" class="mt-2 space-y-1">
                      <li
                        v-for="m in (transportOf(msg)?.modes ?? [])"
                        :key="m.mode"
                        class="flex items-center justify-between gap-2"
                      >
                        <span class="font-medium text-surface-800 dark:text-surface-100">
                          {{ modeLabel(m.mode, m.label) }}
                        </span>
                        <span class="text-surface-500 dark:text-surface-400">
                          {{ formatDurationText(m.durationMin) }}
                          <template v-if="m.distanceKm"> · {{ m.distanceKm }} km</template>
                          <template v-if="m.cost"> · ¥{{ m.cost }}</template>
                          <template v-if="m.estimated"> · {{ t('chat.insight.estimated') }}</template>
                        </span>
                      </li>
                    </ul>
                    <template v-else>
                      <p class="mt-1.5 text-surface-700 dark:text-surface-200">
                        <span class="font-medium">
                          {{ t('chat.insight.total') }} {{ formatDurationText(transportOf(msg)?.totalMin) }}
                        </span>
                        <span v-if="(transportOf(msg)?.distanceKm ?? 0) > 0" class="text-surface-500 dark:text-surface-400">
                          · {{ transportOf(msg)?.distanceKm }} km
                        </span>
                        <span v-if="transportOf(msg)?.estimated" class="text-amber-600 dark:text-amber-300">
                          · {{ t('chat.insight.estimated') }}
                        </span>
                      </p>
                      <ul
                        v-if="(transportOf(msg)?.legs.length ?? 0) > 0"
                        class="mt-1.5 space-y-0.5 text-surface-500 dark:text-surface-400"
                      >
                        <li v-for="leg in (transportOf(msg)?.legs ?? [])" :key="`${leg.from}-${leg.to}`">
                          {{ leg.from }} → {{ leg.to }} · {{ modeLabel(leg.mode, leg.modeText) }}
                          {{ formatDurationText(leg.durationMin) }}
                        </li>
                      </ul>
                      <ul
                        v-else-if="(transportOf(msg)?.days.length ?? 0) > 0"
                        class="mt-1.5 space-y-0.5 text-surface-500 dark:text-surface-400"
                      >
                        <li v-for="d in (transportOf(msg)?.days ?? [])" :key="d.day">
                          {{ dayLabel(d.day) }} · {{ t('compare.stats.transit') }}
                          {{ formatDurationText(d.travelMin) }} · {{ t('chat.insight.itemCount', { count: d.activityCount }) }}
                        </li>
                      </ul>
                      <p v-else class="mt-1.5 text-surface-400 dark:text-surface-500">
                        {{ t('chat.insight.noLegs') }}
                      </p>
                    </template>
                  </div>
                  <!-- 落地结果：让用户一眼看出这次改成功了没有 -->
                  <p
                    v-if="msg.role === 'assistant' && msg.applied === false"
                    class="mt-1 text-xs opacity-70"
                  >
                    {{ t('chat.notApplied') }}
                  </p>
                </div>
              </li>
            </ul>

            <!-- 建议说法 -->
            <div v-if="messages.length === 0 && !loadingHistory" class="mt-4 space-y-2">
              <p class="text-xs font-medium text-surface-500 dark:text-surface-400">
                {{ t('chat.trySaying') }}
              </p>
              <button
                v-for="s in suggestions"
                :key="s"
                type="button"
                class="block w-full rounded-xl border border-surface-200 bg-white px-3 py-2 text-left text-xs text-surface-600 transition-colors hover:border-brand-300 hover:bg-brand-50 dark:border-surface-600 dark:bg-surface-700 dark:text-surface-300"
                @click="draft = s"
              >
                {{ s }}
              </button>
            </div>
            </div>

            <!-- 回到底部：只有真的离底了才出现（读长历史时无需求助滚动条） -->
            <button
              v-if="showBackToBottom"
              type="button"
              class="absolute bottom-3 left-1/2 z-10 flex -translate-x-1/2 items-center gap-1 rounded-full border border-surface-200 bg-white px-3 py-1.5 text-xs font-medium text-surface-600 shadow-md transition-colors hover:bg-surface-50 dark:border-surface-600 dark:bg-surface-700 dark:text-surface-300 dark:hover:bg-surface-600"
              @click="jumpToBottom"
            >
              <svg class="h-3.5 w-3.5" fill="none" stroke="currentColor" viewBox="0 0 24 24">
                <path stroke-linecap="round" stroke-linejoin="round" stroke-width="2" d="M19 14l-7 7m0 0l-7-7m7 7V3" />
              </svg>
              {{ t('chat.backToBottom') }}
            </button>
          </div>

          <!-- 输入区 -->
          <footer class="border-t border-surface-200 px-5 py-4 dark:border-surface-700">
            <div class="flex items-end gap-2">
              <textarea
                ref="textareaRef"
                v-model="draft"
                rows="2"
                :placeholder="t('chat.placeholder')"
                class="flex-1 resize-none rounded-xl border border-surface-200 bg-white px-3 py-2 text-sm text-surface-900 outline-none transition-colors placeholder:text-surface-400 focus:border-brand-400 dark:border-surface-600 dark:bg-surface-700 dark:text-white"
                @keydown="handleKeydown"
              />
              <button
                type="button"
                :disabled="!draft.trim() || sending"
                :class="[
                  'rounded-xl px-4 py-2.5 text-sm font-semibold text-white transition-all',
                  draft.trim() && !sending
                    ? 'bg-brand-600 shadow-md hover:bg-brand-700'
                    : 'cursor-not-allowed bg-surface-300 dark:bg-surface-600',
                ]"
                @click="send"
              >
                {{ sending ? t('chat.sending') : t('chat.send') }}
              </button>
            </div>
          </footer>
        </aside>
      </div>
    </Transition>
  </Teleport>
</template>

<style scoped>
.chat-drawer-enter-active,
.chat-drawer-leave-active {
  transition: opacity 0.2s ease;
}
.chat-drawer-enter-active aside,
.chat-drawer-leave-active aside {
  transition: transform 0.25s ease;
}
.chat-drawer-enter-from,
.chat-drawer-leave-to {
  opacity: 0;
}
.chat-drawer-enter-from aside,
.chat-drawer-leave-to aside {
  transform: translateX(100%);
}
</style>
