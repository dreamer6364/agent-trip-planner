<script setup lang="ts">
import { ref, watch, onUnmounted, nextTick } from 'vue'
import { useI18n } from 'vue-i18n'
import { tripApi } from '@/api/trip'
import type { TripChatMessage } from '@/api/types'
import { createTaskScope } from '@/utils/taskScope'

/**
 * 规划后对话改稿（v1.41.0 功能 2）。
 *
 * <p>右下角悬浮按钮 + 右侧抽屉。用户用自然语言改行程（"把故宫换成颐和园"、
 * "第二天下午太赶了"），后端解析成结构化意图并落地成新版本，这里实时刷新。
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

const { t } = useI18n()

const scope = createTaskScope()
onUnmounted(() => scope.dispose())

const open = ref(false)
const messages = ref<TripChatMessage[]>([])
const draft = ref('')
const sending = ref(false)
const loadingHistory = ref(false)
const messageListRef = ref<HTMLElement | null>(null)

/** 打开抽屉时拉一次历史；对话是后端持久化的，刷新页面也还在 */
watch(open, (isOpen) => {
  if (isOpen) {
    void loadHistory()
  }
})

async function loadHistory() {
  loadingHistory.value = true
  await scope.run(() => tripApi.getChatHistory(props.tripId), {
    onSuccess: (list) => {
      messages.value = Array.isArray(list) ? list : []
      scrollToBottom()
    },
    onError: () => {
      // 历史拉不到不影响继续改稿，静默降级为空列表
      messages.value = []
    },
  })
  loadingHistory.value = false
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

function scrollToBottom() {
  void nextTick(() => {
    const el = messageListRef.value
    if (el) {
      el.scrollTop = el.scrollHeight
    }
  })
}

function handleKeydown(event: KeyboardEvent) {
  // Enter 发送、Shift+Enter 换行；中文输入法组字期间不发送（否则一按回车就把半成品发出去）
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
    event.preventDefault()
    void send()
  }
}

/** 建议说法：降低"不知道能说什么"的门槛 */
const suggestions = [
  '把故宫换成颐和园',
  '去掉第二天下午的活动',
  '加个咖啡馆',
  '故宫只留 1 小时',
]
</script>

<template>
  <!-- 悬浮按钮 -->
  <button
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
          </header>

          <!-- 消息流 -->
          <div ref="messageListRef" class="flex-1 overflow-y-auto px-5 py-4">
            <p v-if="loadingHistory" class="text-center text-sm text-surface-400">
              {{ t('chat.loading') }}
            </p>
            <p v-else-if="messages.length === 0" class="text-center text-sm text-surface-400">
              {{ t('chat.empty') }}
            </p>

            <ul v-else class="space-y-3">
              <li
                v-for="(msg, index) in messages"
                :key="index"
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

          <!-- 输入区 -->
          <footer class="border-t border-surface-200 px-5 py-4 dark:border-surface-700">
            <div class="flex items-end gap-2">
              <textarea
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
