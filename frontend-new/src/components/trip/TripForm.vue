<script setup lang="ts">
import { ref, reactive, computed } from 'vue'
import { useI18n } from 'vue-i18n'
import { useToast } from '@/composables/useToast'
import type { CreateTripRequest, ClarifyResponse, ClarifyCandidate } from '@/api/types'
import ClarifyModal from '@/components/trip/ClarifyModal.vue'
import { planApi } from '@/api/plan'
import {
  MAX_PLANNING_DAYS,
  MAX_TITLE_LENGTH,
  buildTripTitle,
  endMinAttribute,
  isTripPlanningBlocked,
  validateTripDateRange,
} from '@/utils/tripValidation'
import {
  buildClarifyRequest,
  composeRawInput,
} from '@/utils/clarifySelection'

const { t } = useI18n()

interface TripFormData {
  title: string
  rawInput: string
  timeStart: string
  timeEnd: string
  transportMode: string
  pace: string
  /** 用户可选目的城市（v1.15.0） */
  city?: string
}

const props = defineProps<{
  loading?: boolean
}>()

const emit = defineEmits<{
  submit: [data: CreateTripRequest]
  draft: [data: CreateTripRequest]
}>()

const toast = useToast()

/** 规划时先拉澄清结果，有歧义才弹窗；避免重复弹窗/重复拉取 */
const clarifying = ref(false)
const clarifyResponse = ref<ClarifyResponse | null>(null)
const clarifyOpen = ref(false)

const form = reactive<TripFormData>({
  title: '',
  rawInput: '',
  timeStart: '',
  timeEnd: '',
  transportMode: 'mixed',
  pace: 'moderate',
  city: '',
})

const isInputFocused = ref(false)

/** 活动频率：hours 为每日游览时长（不含用餐与交通），visits 为每日游览景点数 */
const paceOptions = computed(() => [
  { value: 'compact', label: t('tripCreate.pace.compact'), hours: t('tripCreate.pace.compactHours'), visits: t('tripCreate.pace.compactVisits'), icon: 'M13 10V3L4 14h7v7l9-11h-7z' },
  { value: 'moderate', label: t('tripCreate.pace.moderate'), hours: t('tripCreate.pace.moderateHours'), visits: t('tripCreate.pace.moderateVisits'), icon: 'M9 5H7a2 2 0 00-2 2v12a2 2 0 002 2h10a2 2 0 002-2V7a2 2 0 00-2-2h-2M9 5a2 2 0 002 2h2a2 2 0 002-2M9 5a2 2 0 012-2h2a2 2 0 012 2' },
  { value: 'relaxed', label: t('tripCreate.pace.relaxed'), hours: t('tripCreate.pace.relaxedHours'), visits: t('tripCreate.pace.relaxedVisits'), icon: 'M4 6h16M4 12h16M4 18h7' },
])

const transportModes = computed(() => [
  { value: 'mixed', label: t('trip.mixed'), icon: 'M4 4v5h.582m15.356 2A8.001 8.001 0 004.582 9m0 0H9m11 11v-5h-.581m0 0a8.003 8.003 0 01-15.357-2m15.357 2H15' },
  { value: 'walk', label: t('trip.walk'), icon: 'M13 7a2 2 0 100-4 2 2 0 000 4zm-3 4l-2 6h3l1-4 2 2v4h2v-5l-2-2 1-3h-2l-1 1-1-3h2l1 2z' },
  { value: 'transit', label: t('trip.transit'), icon: 'M8 17h.01M16 17h.01M3 11l1.5-5A2 2 0 016.4 4h11.2a2 2 0 011.9 1.4L21 11M3 11h18M3 11v6a1 1 0 001 1h1a1 1 0 001-1v-1h12v1a1 1 0 001 1h1a1 1 0 001-1v-6' },
  { value: 'drive', label: t('trip.drive'), icon: 'M9 17a1 1 0 100-2 1 1 0 000 2zm6 0a1 1 0 100-2 1 1 0 000 2zM5 17H3v-4l2-5h10l2 5v4h-2m-10 0h10M5 8V6a1 1 0 011-1h8a1 1 0 011 1v2' },
  { value: 'bike', label: t('trip.bike'), icon: 'M5 17h2m10 0h2M7 17a3 3 0 110-6 3 3 0 010 6zm10 0a3 3 0 110-6 3 3 0 010 6zM5 11l3-6h4l2 6' },
])

/**
 * ISSUE-048：起止时间校验。
 *
 * 原先只做非空判断，于是「开始 2026-10-10、结束 2026-10-01」能一路提交到后端
 * —— 服务端 `CreateTripRequest` 只有 `@NotNull`，落库后 TripCard 的
 * `Math.ceil((end-start)/86400000)+1` 会算出负数天数。这里把顺序、格式、
 * 以及「规划最多展开 MAX_PLANNING_DAYS 天」一并前置拦下。
 */
const dateCheck = computed(() => validateTripDateRange(form.timeStart, form.timeEnd))

/** 超过规划上限时天数仍然合法（可以存草稿），但不能直接发起 AI 规划 */
const tooLongForPlanning = computed(() => dateCheck.value.exceedsPlanningLimit)

/** 描述与起止时间都填且顺序正确 —— 「保存草稿」的底线，也是两项操作的公共前提 */
const basicReady = computed(() => !!form.rawInput.trim() && dateCheck.value.ok)

/** 是否具备提交条件：还需满足规划天数上限 */
const canSubmit = computed(() => !props.loading && basicReady.value && !tooLongForPlanning.value)

/** 「保存草稿」不受 60 天规划上限限制：草稿不会立刻触发规划 */
const canSaveDraft = computed(() => !props.loading && basicReady.value)

/** 起止时间输入区下方的一句提示：优先显示错误，其次显示天数/上限提示 */
const dateMessage = computed(() => {
  const c = dateCheck.value
  if (c.code === 'MISSING_START' || c.code === 'MISSING_END') return null
  if (c.code === 'INVALID_START' || c.code === 'INVALID_END') return t('tripForm.validation.invalidDate')
  if (c.code === 'END_NOT_AFTER_START') return t('tripForm.validation.endNotAfterStart')
  if (c.exceedsPlanningLimit) {
    return t('tripForm.validation.exceedsPlanningDays', { days: c.days, max: MAX_PLANNING_DAYS })
  }
  if (c.days !== null && c.days > 0) return t('tripForm.validation.totalDays', { days: c.days })
  return null
})

/** 是否为错误提示（true 用红色，false 用中性色） */
const dateMessageIsError = computed(() => dateCheck.value.code !== null)

/** 结束时间输入框的 min 属性，让日期选择器直接禁掉早于开始的选项 */
const endTimeMin = computed(() => endMinAttribute(form.timeStart))

/**
 * 标题的即时预览：用户留空时这里给出前端将要采用的名字，
 * 而不是等后端算完才在列表页看到一个陌生标题。
 */
const resolvedTitle = computed(() =>
  buildTripTitle(form.title, {
    city: form.city,
    rawInput: form.rawInput,
    fallback: t('tripForm.defaultTitle'),
  })
)

/** 把校验失败的原因码翻译成一句能看懂的话，供提交前的 toast 复用 */
function describeInvalid(): string {
  const c = dateCheck.value
  if (!form.rawInput.trim()) return t('tripForm.validation.descriptionRequired')
  if (c.code === 'MISSING_START') return t('tripForm.validation.startRequired')
  if (c.code === 'MISSING_END') return t('tripForm.validation.endRequired')
  if (c.code === 'INVALID_START' || c.code === 'INVALID_END') return t('tripForm.validation.invalidDate')
  if (c.code === 'END_NOT_AFTER_START') return t('tripForm.validation.endNotAfterStart')
  if (c.exceedsPlanningLimit) {
    return t('tripForm.validation.exceedsPlanningDays', { days: c.days, max: MAX_PLANNING_DAYS })
  }
  return t('tripForm.validation.generic')
}

/** 文本/日期输入框通用样式（行程标题、目的城市、起止时间） */
const fieldClass =
  'w-full rounded-xl border border-surface-200 dark:border-surface-600 bg-white dark:bg-surface-800 px-4 py-2.5 text-surface-900 dark:text-white placeholder:text-surface-400 focus:outline-none focus:ring-2 focus:ring-brand-500 focus:border-transparent transition-all'

function buildPayload(): CreateTripRequest | null {
  // ISSUE-048：非空之外还要顺序正确 —— dateCheck.ok 已经覆盖两者
  if (!form.rawInput.trim() || !dateCheck.value.ok) return null
  const payload: CreateTripRequest = {
    // 留空时按「城市 → 描述首句 → 兜底文案」取名，不再把空串丢给后端
    title: resolvedTitle.value.title,
    rawInput: form.rawInput,
    timeStart: form.timeStart,
    timeEnd: form.timeEnd,
    transportMode: form.transportMode,
    pace: form.pace || 'moderate',
  }
  const city = (form.city || '').trim()
  if (city) {
    payload.city = city
  }
  return payload
}

async function handleSubmit() {
  if (props.loading || clarifying.value) return
  const payload = buildPayload()
  if (!payload) {
    toast.error(describeInvalid())
    return
  }
  if (isTripPlanningBlocked(dateCheck.value)) {
    toast.error(describeInvalid())
    return
  }
  // 规划时先检测模糊语言：后端返回候选则说明有歧义，弹窗让用户挑；没有则直接规划
  clarifying.value = true
  try {
    const res = await planApi.clarify(
      buildClarifyRequest({
        rawInput: form.rawInput,
        city: form.city,
        timeStart: form.timeStart,
        timeEnd: form.timeEnd,
        transportMode: form.transportMode,
        pace: form.pace,
        round: 1,
        selected: [],
        answers: [],
        exclude: [],
        limit: 6,
      })
    )
    if (res && res.success !== false && Array.isArray(res.candidates) && res.candidates.length > 0) {
      clarifyResponse.value = res
      clarifyOpen.value = true
      return
    }
  } catch (e) {
    // 澄清接口不可用不应阻断规划：直接走原有流程（v1.56.2 起超时单独设 60s）
    console.warn('clarify 调用失败，按原需求直接规划', e)
    const err = e as { code?: string; message?: string }
    const isTimeout = err?.code === 'TIMEOUT'
      || (err?.message ?? '').includes('timeout')
      || (err?.message ?? '').includes('Timeout')
    if (isTimeout) {
      toast.info(t('clarify.timeoutFallback'))
    }
  } finally {
    clarifying.value = false
  }
  emit('submit', payload)
}

/** 弹窗确认：把勾选的景点作为「必去（must）」结构化约束下发，并合成进描述文本供 LLM 参考 */
function handleClarifyConfirm({ picked, extras }: { picked: ClarifyCandidate[]; extras: string[] }) {
  const base = buildPayload()
  clarifyOpen.value = false
  clarifyResponse.value = null
  if (!base) return
  const pickedNames = (picked || []).map((c) => c.name).filter(Boolean) as string[]
  const augmentedRawInput = composeRawInput(form.rawInput, pickedNames, extras, {
    selected: t('clarify.composeSelected'),
    extra: t('clarify.composeExtra'),
  })
  // 结构化「必去」约束：两条规划链路（AI Agent + 内联兜底）都必须把它们排进行程
  const places = (picked || [])
    .filter((c) => c && c.name)
    .map((c) => ({
      name: c.name,
      priority: 'must',
      type: c.category || 'scenic',
      preferredDurationMin: c.durationMin || undefined,
      lat: typeof c.lat === 'number' ? c.lat : undefined,
      lng: typeof c.lng === 'number' ? c.lng : undefined,
    }))
  emit('submit', { ...base, rawInput: augmentedRawInput, places })
}

/** 弹窗跳过：不挑候选，直接规划 */
function handleClarifySkip() {
  clarifyOpen.value = false
  clarifyResponse.value = null
  const payload = buildPayload()
  if (payload) emit('submit', payload)
}

/** 弹窗关闭（X / 遮罩）：取消本次规划，不提交 */
function handleClarifyClose() {
  clarifyOpen.value = false
  clarifyResponse.value = null
}

function handleSaveDraft() {
  if (props.loading) return
  const payload = buildPayload()
  if (!payload) {
    toast.error(describeInvalid())
    return
  }
  emit('draft', payload)
}
</script>

<template>
  <form @submit.prevent="handleSubmit" class="space-y-6">
    <div class="space-y-2">
      <label class="block text-sm font-semibold text-surface-700 dark:text-surface-300">
        {{ t('tripForm.descriptionLabel') }}
      </label>
      <div class="relative">
        <div
          :class="[
            'absolute -inset-0.5 rounded-2xl bg-gradient-to-r from-brand-500 via-accent-500 to-brand-500 bg-[length:200%_200%] transition-all duration-500',
            isInputFocused ? 'opacity-100 animate-gradient' : 'opacity-0'
          ]"
        />
        <textarea
          v-model="form.rawInput"
          rows="4"
          :placeholder="t('tripForm.descriptionPlaceholder')"
          class="relative w-full rounded-xl border border-surface-200 dark:border-surface-600 bg-white dark:bg-surface-800 px-4 py-3 text-surface-900 dark:text-white placeholder:text-surface-400 focus:outline-none focus:ring-0 resize-none transition-colors duration-200"
          @focus="isInputFocused = true"
          @blur="isInputFocused = false"
        />
      </div>
    </div>

    <!-- 模糊需求澄清：规划时若后端检测到歧义，会由本弹窗承接（见 handleSubmit） -->

    <div class="space-y-2">
      <label class="block text-sm font-semibold text-surface-700 dark:text-surface-300">
        {{ t('trip.transportMode') }}
      </label>
      <div class="grid grid-cols-5 gap-2">
        <button
          v-for="mode in transportModes"
          :key="mode.value"
          type="button"
          :class="[
            'flex flex-col items-center gap-1.5 p-3 rounded-xl border-2 transition-all duration-200',
            form.transportMode === mode.value
              ? 'border-brand-500 bg-brand-50 dark:bg-brand-900/30 text-brand-700 dark:text-brand-300 shadow-glow'
              : 'border-surface-200 dark:border-surface-600 bg-white dark:bg-surface-800 text-surface-600 dark:text-surface-400 hover:border-surface-300 dark:hover:border-surface-500'
          ]"
          @click="form.transportMode = mode.value"
        >
          <svg class="w-6 h-6" fill="none" stroke="currentColor" viewBox="0 0 24 24">
            <path stroke-linecap="round" stroke-linejoin="round" stroke-width="1.5" :d="mode.icon" />
          </svg>
          <span class="text-xs font-medium">{{ mode.label }}</span>
        </button>
      </div>
    </div>

    <div class="space-y-2">
      <label class="block text-sm font-semibold text-surface-700 dark:text-surface-300">
        {{ t('tripCreate.pace.label') }}
      </label>
      <div class="grid grid-cols-3 gap-2">
        <button
          v-for="option in paceOptions"
          :key="option.value"
          type="button"
          :class="[
            'flex flex-col items-start gap-1 p-3 rounded-xl border-2 text-left transition-all duration-200',
            form.pace === option.value
              ? 'border-brand-500 bg-brand-50 dark:bg-brand-900/30 text-brand-700 dark:text-brand-300 shadow-glow'
              : 'border-surface-200 dark:border-surface-600 bg-white dark:bg-surface-800 text-surface-600 dark:text-surface-400 hover:border-surface-300 dark:hover:border-surface-500'
          ]"
          @click="form.pace = option.value"
        >
          <span class="flex items-center gap-1.5">
            <svg class="w-4 h-4" fill="none" stroke="currentColor" viewBox="0 0 24 24">
              <path stroke-linecap="round" stroke-linejoin="round" stroke-width="1.5" :d="option.icon" />
            </svg>
            <span class="text-sm font-semibold">{{ option.label }}</span>
          </span>
          <span class="text-xs font-medium">{{ option.hours }}</span>
          <span class="text-xs text-surface-400 dark:text-surface-500">{{ option.visits }}</span>
        </button>
      </div>
      <p class="text-xs text-surface-400">{{ t('tripCreate.pace.hint') }}</p>
    </div>

    <div class="grid grid-cols-2 gap-4">
      <div class="space-y-2">
        <label class="block text-sm font-semibold text-surface-700 dark:text-surface-300">
          {{ t('tripForm.startTime') }}
        </label>
        <input
          v-model="form.timeStart"
          type="datetime-local"
          :class="fieldClass"
        />
      </div>
      <div class="space-y-2">
        <label class="block text-sm font-semibold text-surface-700 dark:text-surface-300">
          {{ t('tripForm.endTime') }}
        </label>
        <input
          v-model="form.timeEnd"
          type="datetime-local"
          :min="endTimeMin"
          :class="fieldClass"
        />
      </div>
    </div>

    <!-- ISSUE-048：起止时间校验反馈（填写顺序、天数、规划上限） -->
    <p
      v-if="dateMessage"
      :class="[
        '-mt-3 text-xs',
        dateMessageIsError ? 'text-red-600 dark:text-red-400' : 'text-surface-500 dark:text-surface-400'
      ]"
    >
      {{ dateMessage }}
    </p>

    <div class="grid grid-cols-2 gap-4">
      <div class="space-y-2">
        <label class="block text-sm font-semibold text-surface-700 dark:text-surface-300">
          {{ t('trip.title') }}
        </label>
        <input
          v-model="form.title"
          type="text"
          :maxlength="MAX_TITLE_LENGTH"
          :placeholder="t('tripForm.titlePlaceholder')"
          :class="fieldClass"
        />
        <p v-if="resolvedTitle.autoNamed && resolvedTitle.title" class="text-xs text-surface-500 dark:text-surface-400">
          {{ t('tripForm.autoTitleHint', { title: resolvedTitle.title }) }}
        </p>
      </div>
      <div class="space-y-2">
        <label class="block text-sm font-semibold text-surface-700 dark:text-surface-300">
          {{ t('tripCreate.cityLabel') }}
        </label>
        <input
          v-model="form.city"
          type="text"
          :placeholder="t('tripCreate.cityPlaceholder')"
          :class="fieldClass"
        />
      </div>
    </div>

    <div class="flex flex-col sm:flex-row gap-3">
      <button
        type="submit"
        :disabled="!canSubmit || clarifying"
        :class="[
          'relative flex-1 py-3 px-6 rounded-xl font-semibold text-white transition-all duration-300 overflow-hidden',
          (canSubmit && !clarifying)
            ? 'bg-gradient-to-r from-brand-600 to-accent-600 hover:from-brand-700 hover:to-accent-700 shadow-lg shadow-brand-500/25 hover:shadow-xl hover:shadow-brand-500/30 active:scale-[0.98]'
            : 'bg-surface-300 dark:bg-surface-600 cursor-not-allowed'
        ]"
      >
        <span v-if="clarifying" class="absolute inset-0 flex items-center justify-center bg-brand-600/80">
          <svg class="animate-spin h-5 w-5 text-white" fill="none" viewBox="0 0 24 24">
            <circle class="opacity-25" cx="12" cy="12" r="10" stroke="currentColor" stroke-width="4" />
            <path class="opacity-75" fill="currentColor" d="M4 12a8 8 0 018-8V0C5.373 0 0 5.373 0 12h4z" />
          </svg>
          <span class="ml-2">{{ t('clarify.clarifying') }}</span>
        </span>
        <span v-else-if="loading" class="absolute inset-0 flex items-center justify-center bg-brand-600/80">
          <svg class="animate-spin h-5 w-5 text-white" fill="none" viewBox="0 0 24 24">
            <circle class="opacity-25" cx="12" cy="12" r="10" stroke="currentColor" stroke-width="4" />
            <path class="opacity-75" fill="currentColor" d="M4 12a8 8 0 018-8V0C5.373 0 0 5.373 0 12h4z" />
          </svg>
          <span class="ml-2">{{ t('tripForm.planning') }}</span>
        </span>
        <span v-else class="flex items-center justify-center gap-2">
          <svg class="w-5 h-5" fill="none" stroke="currentColor" viewBox="0 0 24 24">
            <path stroke-linecap="round" stroke-linejoin="round" stroke-width="2" d="M13 10V3L4 14h7v7l9-11h-7z" />
          </svg>
          {{ t('tripForm.startPlan') }}
        </span>
      </button>

      <button
        type="button"
        :disabled="!canSaveDraft"
        :class="[
          'flex-1 py-3 px-6 rounded-xl font-semibold transition-all duration-300',
          canSaveDraft
            ? 'bg-surface-100 dark:bg-surface-800 text-surface-700 dark:text-surface-300 hover:bg-surface-200 dark:hover:bg-surface-700 active:scale-[0.98]'
            : 'bg-surface-100 dark:bg-surface-800 text-surface-400 cursor-not-allowed'
        ]"
        @click="handleSaveDraft"
      >
        <span class="flex items-center justify-center gap-2">
          <svg class="w-5 h-5" fill="none" stroke="currentColor" viewBox="0 0 24 24">
            <path stroke-linecap="round" stroke-linejoin="round" stroke-width="2" d="M8 7H5a2 2 0 00-2 2v9a2 2 0 002 2h14a2 2 0 002-2V9a2 2 0 00-2-2h-3m-1 4l-3 3m0 0l-3-3m3 3V4" />
          </svg>
          {{ t('tripForm.saveDraft') }}
        </span>
      </button>
    </div>

    <!-- 规划时澄清弹窗：检测到模糊需求才出现，确认/跳过后继续规划 -->
    <ClarifyModal
      :open="clarifyOpen"
      :response="clarifyResponse"
      @confirm="handleClarifyConfirm"
      @skip="handleClarifySkip"
      @close="handleClarifyClose"
    />
  </form>
</template>
