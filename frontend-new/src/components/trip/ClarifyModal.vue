<script setup lang="ts">
import { ref, computed, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import UIModal from '@/components/ui/UIModal.vue'
import type { ClarifyAnswer, ClarifyCandidate, ClarifyQuestion, ClarifyResponse } from '@/api/types'
import {
  freeTextsOf,
  hasAnythingToApply,
  isSelected,
  mergeAnswers,
  poiMatchedCount,
  selectedNames,
  toggleSelection,
} from '@/utils/clarifySelection'

const props = defineProps<{
  /** 是否打开弹窗 */
  open: boolean
  /** 后端澄清结果（点“开始规划”时由父组件拉取后传入） */
  response: ClarifyResponse | null
}>()

const emit = defineEmits<{
  /** 确认并规划：把勾选的候选对象与补充回传给父级，由父级作为「必去」约束下发 */
  confirm: [payload: { picked: ClarifyCandidate[]; extras: string[] }]
  /** 跳过澄清，直接规划（不强制选择） */
  skip: []
  /** 关闭（X / 遮罩）：取消本次规划，不提交 */
  close: []
}>()

const { t } = useI18n()

const candidates = ref<ClarifyCandidate[]>([])
const questions = ref<ClarifyQuestion[]>([])
const summary = ref('')
const fallback = ref(false)
const missingSlots = ref<string[]>([])

/** 已勾选的候选（独立于 candidates：换一批后旧的勾选仍然保留） */
const selected = ref<ClarifyCandidate[]>([])
const answers = ref<ClarifyAnswer[]>([])

const hasData = computed(() => candidates.value.length > 0 || questions.value.length > 0)
const pickedNames = computed(() => selectedNames(selected.value))
const extras = computed(() => freeTextsOf(answers.value))
const canApply = computed(() => hasAnythingToApply(pickedNames.value, extras.value))
const matchedCount = computed(() => poiMatchedCount(candidates.value))

/** 弹窗打开时，用传入的 response 初始化选择态 */
watch(
  () => [props.open, props.response] as const,
  ([open]) => {
    if (!open) return
    const res = props.response
    candidates.value = Array.isArray(res?.candidates) ? res.candidates : []
    questions.value = Array.isArray(res?.questions) ? res.questions : []
    summary.value = res?.summary || ''
    fallback.value = !!res?.fallback
    missingSlots.value = Array.isArray(res?.missingSlots) ? res.missingSlots : []
    selected.value = []
    answers.value = []
  },
  { immediate: true }
)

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

function handleConfirm() {
  emit('confirm', { picked: selected.value, extras: extras.value })
}

function handleSkip() {
  emit('skip')
}

function handleClose() {
  emit('close')
}
</script>

<template>
  <UIModal :open="open" size="lg" @close="handleClose">
    <template #header>
      <div class="flex items-center gap-3">
        <div
          class="flex h-10 w-10 items-center justify-center rounded-xl bg-gradient-to-br from-brand-500 to-accent-500 shadow-lg shadow-brand-500/25"
        >
          <i class="ri-question-answer-line text-lg text-white"></i>
        </div>
        <div>
          <h3 class="text-lg font-semibold text-surface-900 dark:text-white">
            {{ t('clarify.modalTitle') }}
          </h3>
          <p class="text-xs text-surface-400">{{ t('clarify.modalSubtitle') }}</p>
        </div>
      </div>
    </template>

    <div v-if="hasData" class="space-y-4">
      <!-- 降级提示：功能还在，但候选质量下降，必须让用户知道 -->
      <p v-if="fallback" class="text-xs text-amber-600 dark:text-amber-400">
        <i class="ri-information-line mr-1"></i>{{ t('clarify.fallbackNotice') }}
      </p>

      <p v-if="summary" class="text-sm text-surface-700 dark:text-surface-300">{{ summary }}</p>

      <p v-if="missingSlots.length" class="text-xs text-surface-500 dark:text-surface-400">
        {{ t('clarify.missing') }}{{ missingSlots.join('、') }}
      </p>

      <!-- 候选卡片：多选 -->
      <div v-if="candidates.length" class="space-y-2">
        <div class="flex items-center justify-between">
          <h4 class="text-sm font-semibold text-surface-800 dark:text-surface-200">
            {{ t('clarify.candidatesTitle') }}
            <span class="ml-1 text-xs font-normal text-surface-500 dark:text-surface-400">
              {{ t('clarify.multiSelectHint') }}
            </span>
          </h4>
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
    </div>

    <template #footer>
      <span class="mr-auto text-xs text-surface-400">
        {{ t('clarify.appliedCount', { count: pickedNames.length }) }}
      </span>
      <button class="btn-ghost px-4 py-2.5 text-sm" @click="handleSkip">
        {{ t('clarify.skipAndPlan') }}
      </button>
      <button
        class="btn-primary px-4 py-2.5 text-sm"
        :disabled="!canApply"
        @click="handleConfirm"
      >
        <i class="ri-sparkling-line"></i>
        {{ t('clarify.confirmAndPlan') }}
      </button>
    </template>
  </UIModal>
</template>
