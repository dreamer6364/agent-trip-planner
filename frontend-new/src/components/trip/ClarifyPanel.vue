<script setup lang="ts">
import { ref, computed, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { planApi } from '@/api/plan'
import type { ClarifyAnswer, ClarifyCandidate, ClarifyQuestion } from '@/api/types'
import {
  buildClarifyRequest,
  composeRawInput,
  freeTextsOf,
  hasAnythingToApply,
  isSelected,
  mergeAnswers,
  nextExclude,
  poiMatchedCount,
  selectedNames,
  toggleSelection,
} from '@/utils/clarifySelection'

const props = defineProps<{
  /** 当前需求描述（点推荐时作为 rawInput 送出；应用结果时由本组件回写） */
  description: string
  city?: string
  timeStart?: string
  timeEnd?: string
  transportMode?: string
  pace?: string
  disabled?: boolean
}>()

const emit = defineEmits<{
  /** 把勾选与补充写回需求描述 */
  apply: [text: string]
}>()

const { t } = useI18n()

const loading = ref(false)
const failed = ref('')

const round = ref(1)
const exclude = ref<string[]>([])
const candidates = ref<ClarifyCandidate[]>([])
const questions = ref<ClarifyQuestion[]>([])
const summary = ref('')
const fallback = ref(false)
const missingSlots = ref<string[]>([])

/** 已勾选的候选（独立于 candidates：换一批后旧的勾选仍然保留） */
const selected = ref<ClarifyCandidate[]>([])
const answers = ref<ClarifyAnswer[]>([])

const hasRun = computed(() => candidates.value.length > 0 || questions.value.length > 0)
const pickedNames = computed(() => selectedNames(selected.value))
const extras = computed(() => freeTextsOf(answers.value))
const canApply = computed(() => hasAnythingToApply(pickedNames.value, extras.value))
const matchedCount = computed(() => poiMatchedCount(candidates.value))

const labels = computed(() => ({
  selected: t('clarify.composeSelected'),
  extra: t('clarify.composeExtra'),
}))

/** 换一批：把本轮展示过的全部名字纳入排除，并清空展示区（已勾选的保留在 selected 里） */
async function reshuffle() {
  if (loading.value || !hasRun.value) return
  exclude.value = nextExclude(candidates.value, exclude.value)
  await run()
}

async function run() {
  if (loading.value || !props.description.trim()) return
  loading.value = true
  failed.value = ''
  try {
    const payload = buildClarifyRequest({
      rawInput: props.description,
      city: props.city,
      timeStart: props.timeStart,
      timeEnd: props.timeEnd,
      transportMode: props.transportMode,
      pace: props.pace,
      round: round.value,
      selected: selected.value,
      answers: answers.value,
      exclude: exclude.value,
      limit: 6,
    })
    const res = await planApi.clarify(payload)
    // 后端 success=false 表示连降级都没有候选：如实提示，不展示空面板
    if (res && res.success === false) {
      failed.value = res.notice || t('clarify.errors.empty')
      candidates.value = []
      questions.value = []
      return
    }
    candidates.value = Array.isArray(res?.candidates) ? res.candidates : []
    questions.value = Array.isArray(res?.questions) ? res.questions : []
    summary.value = res?.summary || ''
    fallback.value = !!res?.fallback
    missingSlots.value = Array.isArray(res?.missingSlots) ? res.missingSlots : []
    round.value = (res?.round || round.value) + 1
  } catch (e: unknown) {
    failed.value = e instanceof Error ? e.message : t('clarify.errors.general')
  } finally {
    loading.value = false
  }
}

function toggle(candidate: ClarifyCandidate) {
  selected.value = toggleSelection(selected.value, candidate)
}

function pickOption(q: ClarifyQuestion, option: string) {
  answers.value = mergeAnswers(answers.value, {
    questionId: q.id,
    prompt: q.prompt,
    choice: option,
    freeText: '',
  })
}

function setFreeText(q: ClarifyQuestion, value: string) {
  answers.value = mergeAnswers(answers.value, {
    questionId: q.id,
    prompt: q.prompt,
    choice: '',
    freeText: value,
  })
}

function answerOf(q: ClarifyQuestion): ClarifyAnswer | undefined {
  const key = (q.id || '').trim() || (q.prompt || '').trim()
  return answers.value.find((a) => ((a.questionId || '').trim() || (a.prompt || '').trim()) === key)
}

/** 把勾选与补充写回父级的描述框 */
function applyToDescription() {
  if (!canApply.value) return
  const text = composeRawInput(props.description, pickedNames.value, extras.value, labels.value)
  emit('apply', text)
}

/** 换城市/换日期后上一轮的候选就没意义了，重置以免用户拿旧结果去规划 */
watch(
  () => [props.city, props.timeStart, props.timeEnd],
  () => {
    if (!hasRun.value) return
    candidates.value = []
    questions.value = []
    summary.value = ''
    missingSlots.value = []
    exclude.value = []
    round.value = 1
  }
)

defineExpose({ run, reshuffle })
</script>

<template>
  <div class="space-y-3">
    <!-- 触发区 -->
    <div class="flex items-center justify-between gap-3">
      <p class="text-xs text-surface-500 dark:text-surface-400">
        {{ t('clarify.hint') }}
      </p>
      <button
        type="button"
        :disabled="disabled || loading || !description.trim()"
        class="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-medium
               bg-gradient-to-r from-brand-500 to-accent-500 text-white
               hover:opacity-90 disabled:opacity-40 disabled:cursor-not-allowed transition-opacity"
        @click="run"
      >
        <i :class="loading ? 'ri-loader-4-line animate-spin' : 'ri-magic-line'"></i>
        {{ loading ? t('clarify.running') : hasRun ? t('clarify.rerun') : t('clarify.start') }}
      </button>
    </div>

    <!-- 失败 -->
    <p v-if="failed" class="text-xs text-red-600 dark:text-red-400">
      <i class="ri-error-warning-line mr-1"></i>{{ failed }}
    </p>

    <div v-if="hasRun && !failed" class="rounded-xl border border-surface-200 dark:border-surface-700 p-4 space-y-4">
      <!-- 降级提示：功能还在，但候选质量下降，必须让用户知道 -->
      <p v-if="fallback" class="text-xs text-amber-600 dark:text-amber-400">
        <i class="ri-information-line mr-1"></i>{{ t('clarify.fallbackNotice') }}
      </p>

      <p v-if="summary" class="text-sm text-surface-700 dark:text-surface-300">{{ summary }}</p>

      <p v-if="missingSlots.length" class="text-xs text-surface-500 dark:text-surface-400">
        {{ t('clarify.missing') }}{{ missingSlots.join('、') }}
      </p>

      <!-- 候选卡片：多选 -->
      <div class="space-y-2">
        <div class="flex items-center justify-between">
          <h4 class="text-sm font-semibold text-surface-800 dark:text-surface-200">
            {{ t('clarify.candidatesTitle') }}
            <span class="ml-1 text-xs font-normal text-surface-500 dark:text-surface-400">
              {{ t('clarify.multiSelectHint') }}
            </span>
          </h4>
          <button
            type="button"
            :disabled="loading"
            class="text-xs text-brand-600 dark:text-brand-400 hover:underline disabled:opacity-40"
            @click="reshuffle"
          >
            <i class="ri-refresh-line mr-1"></i>{{ t('clarify.reshuffle') }}
          </button>
        </div>

        <div class="grid grid-cols-1 sm:grid-cols-2 gap-2">
          <button
            v-for="c in candidates"
            :key="c.id || c.name"
            type="button"
            class="text-left p-3 rounded-lg border-2 transition-all duration-150"
            :class="isSelected(selected, c.name)
              ? 'border-brand-500 bg-brand-50 dark:bg-brand-900/30'
              : 'border-surface-200 dark:border-surface-600 bg-white dark:bg-surface-800 hover:border-surface-300 dark:hover:border-surface-500'"
            @click="toggle(c)"
          >
            <div class="flex items-start justify-between gap-2">
              <span class="text-sm font-medium text-surface-900 dark:text-white">{{ c.name }}</span>
              <i
                :class="isSelected(selected, c.name)
                  ? 'ri-checkbox-circle-fill text-brand-600 dark:text-brand-400'
                  : 'ri-checkbox-blank-circle-line text-surface-400'"
              ></i>
            </div>
            <p class="mt-1 text-xs text-surface-600 dark:text-surface-400 leading-relaxed">
              {{ c.reason }}
            </p>
            <div class="mt-1.5 flex flex-wrap items-center gap-1.5 text-[11px] text-surface-500 dark:text-surface-400">
              <span v-if="c.durationMin">{{ c.durationMin }}{{ t('clarify.minutesUnit') }}</span>
              <span v-if="c.rating"><i class="ri-star-fill text-amber-400"></i>{{ c.rating }}</span>
              <span v-if="c.address" class="truncate max-w-[10rem]">{{ c.address }}</span>
              <!-- 没匹配到坐标的候选不做地图展示：避免把用户导航到不存在的点 -->
              <span v-if="!c.poiMatched" class="text-amber-600 dark:text-amber-400">
                {{ t('clarify.unverified') }}
              </span>
            </div>
          </button>
        </div>

        <p class="text-[11px] text-surface-400 dark:text-surface-500">
          {{ t('clarify.matchedCount', { matched: matchedCount, total: candidates.length }) }}
        </p>
      </div>

      <!-- 澄清问题：预设选项 + 自由补充 -->
      <div v-if="questions.length" class="space-y-3">
        <h4 class="text-sm font-semibold text-surface-800 dark:text-surface-200">
          {{ t('clarify.questionsTitle') }}
        </h4>
        <div v-for="q in questions" :key="q.id || q.prompt" class="space-y-1.5">
          <p class="text-xs text-surface-700 dark:text-surface-300">{{ q.prompt }}</p>
          <div class="flex flex-wrap gap-1.5">
            <button
              v-for="opt in q.options || []"
              :key="opt"
              type="button"
              class="px-2.5 py-1 rounded-full text-xs border transition-colors"
              :class="answerOf(q)?.choice === opt
                ? 'border-brand-500 bg-brand-50 dark:bg-brand-900/30 text-brand-700 dark:text-brand-300'
                : 'border-surface-200 dark:border-surface-600 text-surface-600 dark:text-surface-400 hover:border-surface-300 dark:hover:border-surface-500'"
              @click="pickOption(q, opt)"
            >
              {{ opt }}
            </button>
          </div>
          <input
            type="text"
            :value="answerOf(q)?.freeText || ''"
            :placeholder="t('clarify.freeTextPlaceholder')"
            class="w-full rounded-lg border border-surface-200 dark:border-surface-600 bg-white dark:bg-surface-800 px-3 py-1.5 text-xs text-surface-900 dark:text-white placeholder:text-surface-400 focus:outline-none focus:ring-2 focus:ring-brand-500"
            @input="setFreeText(q, ($event.target as HTMLInputElement).value)"
          />
        </div>
      </div>

      <!-- 应用 -->
      <div class="flex items-center justify-between gap-3 pt-1">
        <span class="text-xs text-surface-500 dark:text-surface-400">
          {{ t('clarify.appliedCount', { count: pickedNames.length }) }}
        </span>
        <button
          type="button"
          :disabled="!canApply"
          class="px-3 py-1.5 rounded-lg text-xs font-medium bg-brand-600 text-white hover:bg-brand-700 disabled:opacity-40 disabled:cursor-not-allowed transition-colors"
          @click="applyToDescription"
        >
          {{ t('clarify.apply') }}
        </button>
      </div>
    </div>
  </div>
</template>
