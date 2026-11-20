<script setup lang="ts">
import { ref, watch, computed, onUnmounted } from 'vue'
import { useI18n } from 'vue-i18n'
import UIModal from '@/components/ui/UIModal.vue'
import UIButton from '@/components/ui/UIButton.vue'
import UIInput from '@/components/ui/UIInput.vue'
import { tripApi } from '@/api/trip'
import type { ShareResponse } from '@/api/types'
import { createTaskScope } from '@/utils/taskScope'

interface Props {
  open: boolean
  tripId: string
}

const props = defineProps<Props>()

const emit = defineEmits<{
  close: []
}>()

const { t, locale } = useI18n()

const isPublic = ref(true)
const password = ref('')
const expireDays = ref<number | null>(7)
const shareInfo = ref<ShareResponse | null>(null)
const loading = ref(false)
const copying = ref(false)
const copied = ref(false)
const error = ref('')

/**
 * 分享密码强度规则（ISSUE-059）。
 *
 * 必须与后端 `com.tripplanner.trip.util.SharePasswordPolicy` 保持一致：
 * 至少 8 位、至少一个字母 + 一个数字、UTF-8 不超过 72 字节（BCrypt 的上限）。
 * 前端只是提前给反馈，真正的闸门在服务端 —— 绕过前端直接打接口同样会被拒。
 */
const PASSWORD_MIN_LENGTH = 8
const PASSWORD_MAX_BYTES = 72

function validatePassword(value: string): string {
  if (!value) return ''
  const length = [...value].length
  if (length < PASSWORD_MIN_LENGTH) {
    return t('shareDialog.passwordTooShort', { min: PASSWORD_MIN_LENGTH })
  }
  const bytes = new TextEncoder().encode(value).length
  if (bytes > PASSWORD_MAX_BYTES) {
    return t('shareDialog.passwordTooLong', { max: PASSWORD_MAX_BYTES })
  }
  if (!/\p{L}/u.test(value) || !/\p{N}/u.test(value)) {
    return t('shareDialog.passwordNeedsMixed')
  }
  return ''
}

/**
 * ISSUE-050（同源）：「已复制」提示的 2 秒复位定时器没有回收，复制完立刻关对话框
 * 就会在已卸载的组件上写 ref。这里用 `replace: false` 之外还要注意：
 * 复制按钮可以连点，默认防抖语义（后一次清掉前一次）反而更合适 ——
 * 用户想看到的就是「最后一次复制」的反馈。
 */
const dialogScope = createTaskScope()
onUnmounted(() => dialogScope.dispose())

/** 显示「已复制」并在 2 秒后复位 */
function flashCopied() {
  copied.value = true
  dialogScope.schedule(() => {
    copied.value = false
  }, 2000)
}

const expireOptions = computed(() => [
  { value: 7, label: t('share.days', { n: 7 }) },
  { value: 30, label: t('share.days', { n: 30 }) },
  { value: null, label: t('share.never') },
])

const shareLink = computed(() => {
  const info = shareInfo.value
  if (!info) return ''
  // 分享链接以当前站点为基准生成：后端 share.base-url 可能配的是旧域名，
  // 直接复制会把用户带到打不开的地址。
  if (typeof window !== 'undefined' && info.shareToken) {
    return `${window.location.origin}/s/${info.shareToken}`
  }
  return info.shareUrl
})

const expiresText = computed(() => {
  const iso = shareInfo.value?.expiresAt
  return iso ? new Date(iso).toLocaleDateString(locale.value) : ''
})

watch(
  () => props.open,
  async (isOpen) => {
    if (isOpen && props.tripId) {
      loading.value = true
      error.value = ''
      try {
        const info = await tripApi.getShareInfo(props.tripId)
        shareInfo.value = info
        isPublic.value = info.isPublic
      } catch {
        shareInfo.value = null
      } finally {
        loading.value = false
      }
    }
    if (!isOpen) {
      copied.value = false
    }
  }
)

async function handleCreateShare() {
  // ISSUE-059：弱密码在提交前就拦下来并给出具体原因，而不是等服务端返回一句笼统的 400
  const passwordError = validatePassword(password.value)
  if (passwordError) {
    error.value = passwordError
    return
  }
  loading.value = true
  error.value = ''
  try {
    const result = await tripApi.createShare(props.tripId, {
      isPublic: isPublic.value,
      expireDays: expireDays.value ?? undefined,
      password: password.value || undefined,
    })
    shareInfo.value = result
    // 设置密码后后端会强制转为私有，开关状态以服务端返回为准
    isPublic.value = result.isPublic
  } catch (e: unknown) {
    error.value = e instanceof Error ? e.message : t('shareDialog.createFailed')
  } finally {
    loading.value = false
  }
}

async function handleRevoke() {
  loading.value = true
  error.value = ''
  try {
    await tripApi.revokeShare(props.tripId)
    shareInfo.value = null
    isPublic.value = true
    password.value = ''
    expireDays.value = 7
  } catch (e: unknown) {
    error.value = t('shareDialog.revokeFailed')
  } finally {
    loading.value = false
  }
}

async function handleCopy() {
  if (!shareLink.value) return
  try {
    await navigator.clipboard.writeText(shareLink.value)
    copying.value = true
    flashCopied()
  } catch {
    // 非安全上下文（http 内网部署）下没有 Clipboard API，退回 execCommand
    const input = document.createElement('input')
    input.value = shareLink.value
    document.body.appendChild(input)
    input.select()
    document.execCommand('copy')
    document.body.removeChild(input)
    flashCopied()
  }
}
</script>

<template>
  <UIModal
    :open="open"
    :title="t('share.title')"
    size="md"
    @close="emit('close')"
  >
    <div class="space-y-5">
      <div v-if="loading && !shareInfo" class="flex items-center justify-center py-8">
        <svg class="h-6 w-6 text-brand-500 animate-spin" fill="none" viewBox="0 0 24 24">
          <circle class="opacity-25" cx="12" cy="12" r="10" stroke="currentColor" stroke-width="4" />
          <path class="opacity-75" fill="currentColor" d="M4 12a8 8 0 018-8V0C5.373 0 0 5.373 0 12h4z" />
        </svg>
      </div>

      <template v-else>
        <div class="flex items-center justify-between rounded-xl bg-surface-50 p-4">
          <div class="flex items-center gap-3">
            <div class="flex h-10 w-10 items-center justify-center rounded-full bg-brand-100">
              <svg class="h-5 w-5 text-brand-600" fill="none" viewBox="0 0 24 24" stroke="currentColor" stroke-width="2">
                <path stroke-linecap="round" stroke-linejoin="round" d="M13.828 10.172a4 4 0 00-5.656 0l-4 4a4 4 0 105.656 5.656l1.102-1.101m-.758-4.899a4 4 0 005.656 0l4-4a4 4 0 00-5.656-5.656l-1.1 1.1" />
              </svg>
            </div>
            <div>
              <p class="text-sm font-medium text-surface-900">{{ t('shareDialog.publicAccess') }}</p>
              <p class="text-xs text-surface-500">{{ isPublic ? t('shareDialog.anyoneWithLink') : t('shareDialog.authorizedOnly') }}</p>
            </div>
          </div>
          <button
            type="button"
            :class="[
              'relative inline-flex h-6 w-11 items-center rounded-full transition-colors duration-200 focus:outline-none focus:ring-2 focus:ring-brand-500 focus:ring-offset-2',
              isPublic ? 'bg-brand-500' : 'bg-surface-300',
            ]"
            @click="isPublic = !isPublic"
          >
            <span
              :class="[
                'inline-block h-4 w-4 transform rounded-full bg-white transition-transform duration-200 shadow-sm',
                isPublic ? 'translate-x-6' : 'translate-x-1',
              ]"
            />
          </button>
        </div>

        <UIInput
          v-model="password"
          :label="t('shareDialog.passwordLabel')"
          :placeholder="t('shareDialog.passwordPlaceholder')"
          type="password"
        />
        <p class="-mt-3 text-xs text-surface-500 dark:text-surface-400">
          {{ t('shareDialog.passwordHint') }}
        </p>

        <div>
          <label class="mb-1.5 block text-sm font-medium text-surface-700">{{ t('shareDialog.expireLabel') }}</label>
          <div class="flex gap-2">
            <button
              v-for="opt in expireOptions"
              :key="String(opt.value)"
              :class="[
                'flex-1 rounded-xl border px-3 py-2.5 text-sm font-medium transition-all duration-200',
                expireDays === opt.value
                  ? 'border-brand-400 bg-brand-50 text-brand-700 shadow-sm'
                  : 'border-surface-200 bg-white text-surface-600 hover:border-surface-300',
              ]"
              @click="expireDays = opt.value"
            >
              {{ opt.label }}
            </button>
          </div>
        </div>

        <div
          v-if="shareInfo"
          class="rounded-xl border border-success-200 bg-success-50 p-4"
        >
          <p class="text-xs font-medium text-success-700 mb-2">{{ t('shareDialog.linkLabel') }}</p>
          <div class="flex items-center gap-2">
            <div class="flex-1 min-w-0 rounded-lg bg-white px-3 py-2 border border-success-200">
              <p class="text-sm text-surface-900 truncate font-mono">{{ shareLink }}</p>
            </div>
            <button
              :class="[
                'inline-flex items-center gap-1.5 rounded-xl px-4 py-2 text-sm font-semibold transition-all duration-200',
                copied
                  ? 'bg-success-500 text-white shadow-lg shadow-success-500/25'
                  : 'bg-brand-500 text-white shadow-lg shadow-brand-500/25 hover:shadow-xl hover:-translate-y-0.5',
              ]"
              @click="handleCopy"
            >
              <svg v-if="!copied" class="h-4 w-4" fill="none" viewBox="0 0 24 24" stroke="currentColor" stroke-width="2">
                <path stroke-linecap="round" stroke-linejoin="round" d="M8 5H6a2 2 0 00-2 2v12a2 2 0 002 2h10a2 2 0 002-2v-1M8 5a2 2 0 002 2h2a2 2 0 002-2M8 5a2 2 0 012-2h2a2 2 0 012 2m0 0h2a2 2 0 012 2v3m2 4H10m0 0l3-3m-3 3l3 3" />
              </svg>
              <svg v-else class="h-4 w-4" fill="none" viewBox="0 0 24 24" stroke="currentColor" stroke-width="2">
                <path stroke-linecap="round" stroke-linejoin="round" d="M5 13l4 4L19 7" />
              </svg>
              {{ copied ? t('shareDialog.copied') : t('shareDialog.copy') }}
            </button>
          </div>
          <p v-if="shareInfo.expiresAt" class="mt-2 text-xs text-success-600">
            {{ t('shareDialog.expiresAt', { date: expiresText }) }}
          </p>
        </div>

        <p v-if="error" class="text-sm text-danger-500 flex items-center gap-1">
          <svg class="h-4 w-4" fill="none" viewBox="0 0 24 24" stroke="currentColor" stroke-width="2">
            <path stroke-linecap="round" stroke-linejoin="round" d="M12 8v4m0 4h.01M21 12a9 9 0 11-18 0 9 9 0 0118 0z" />
          </svg>
          {{ error }}
        </p>
      </template>
    </div>

    <template #footer>
      <template v-if="shareInfo">
        <UIButton variant="danger" size="sm" :loading="loading" @click="handleRevoke">
          {{ t('share.revoke') }}
        </UIButton>
        <UIButton variant="primary" size="sm" @click="emit('close')">
          {{ t('shareDialog.done') }}
        </UIButton>
      </template>
      <template v-else>
        <UIButton variant="secondary" size="sm" @click="emit('close')">
          {{ t('common.cancel') }}
        </UIButton>
        <UIButton variant="primary" size="sm" :loading="loading" @click="handleCreateShare">
          {{ t('shareDialog.createLink') }}
        </UIButton>
      </template>
    </template>
  </UIModal>
</template>
