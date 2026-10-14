<script setup lang="ts">
/**
 * ISSUE-051：这个铃铛此前有三处「一次性」：
 *   1) `onMounted` 只拉一次未读数 —— 之后停留多久都不会再变；
 *   2) `togglePanel` 里 `notifications.value.length === 0` 才拉列表 ——
 *      列表一旦非空就**永不刷新**；
 *   3) `markAsRead` 只改本地 read 字段并本地减 1，从不与服务端对账。
 *
 * 现在：未读数与列表都以 `notificationStore` 为唯一数据源（与通知页共享），
 * 由 `createUnreadPoller` 每 30s 轮询一次（页面不可见时跳过当次），
 * 路由变化 / 标签页重新可见 / 打开面板都会立刻取一次。
 * 轮询定时器走 taskScope，组件卸载即作废（沿用 ISSUE-050 的约定）。
 */
import { ref, computed, onMounted, onUnmounted, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { useNotificationStore } from '@/stores/notification'
import { createTaskScope } from '@/utils/taskScope'
import {
  UNREAD_POLL_INTERVAL_MS,
  createUnreadPoller,
  isDocumentHidden,
} from '@/utils/notificationRefresh'

const { t } = useI18n()
const route = useRoute()
const store = useNotificationStore()

const panelOpen = ref(false)

const unreadCount = computed(() => store.unreadCount)
const hasUnread = computed(() => store.unreadCount > 0)
const notifications = computed(() => store.notifications.slice(0, 10))

/** 轮询与「打开面板刷新」共用一个作用域：卸载时一次清干净 */
const scope = createTaskScope()

function pageHidden(): boolean {
  return isDocumentHidden(typeof document === 'undefined' ? null : document)
}

const poller = createUnreadPoller(
  {
    schedule: (task, delayMs) => scope.schedule(task, delayMs),
    cancel: () => scope.cancel(),
    isActive: () => scope.isActive(),
    isHidden: pageHidden,
    fetch: () => store.fetchUnreadCount(),
  },
  UNREAD_POLL_INTERVAL_MS,
)

function handleVisibilityChange() {
  // 切回前台时立刻补一次：后台期间累计的通知不该等到下一个轮询周期
  if (!pageHidden()) void poller.pollNow()
}

onMounted(() => {
  void poller.pollNow()
  document.addEventListener('visibilitychange', handleVisibilityChange)
})

// 路由变化时刷新未读数：跨页操作（比如规划完成跳回 dashboard）后红点要跟上
watch(() => route.fullPath, () => {
  void poller.pollNow()
})

onUnmounted(() => {
  poller.stop()
  scope.dispose()
  document.removeEventListener('visibilitychange', handleVisibilityChange)
})

function togglePanel() {
  panelOpen.value = !panelOpen.value
  if (!panelOpen.value) return
  // 每次打开都刷（内部有 2s 节流），不再看「列表是不是空的」
  void store.refreshList({ page: 0, size: 10 })
  void poller.pollNow()
}

async function markAsRead(id: string) {
  try {
    await store.markAsRead([id])
  } catch {
    // 静默失败：标记已读不是关键路径，store 内部已用服务端数据对账
  }
}

async function markAllRead() {
  try {
    await store.markAllAsRead()
  } catch {
    // 静默失败
  }
}

function formatTime(dateStr: string): string {
  const date = new Date(dateStr)
  const now = new Date()
  const diffMs = now.getTime() - date.getTime()
  const diffMin = Math.floor(diffMs / 60000)

  if (diffMin < 1) return t('notificationBell.justNow')
  if (diffMin < 60) return t('notificationBell.minutesAgo', { n: diffMin })
  const diffHr = Math.floor(diffMin / 60)
  if (diffHr < 24) return t('notificationBell.hoursAgo', { n: diffHr })
  const diffDay = Math.floor(diffHr / 24)
  return t('notificationBell.daysAgo', { n: diffDay })
}
</script>

<template>
  <div class="relative">
    <!-- Bell Button -->
    <button
      class="relative flex h-9 w-9 items-center justify-center rounded-xl text-gray-600 transition-all hover:bg-gray-100"
      @click="togglePanel"
    >
      <svg class="h-5 w-5" fill="none" viewBox="0 0 24 24" stroke="currentColor" stroke-width="2">
        <path stroke-linecap="round" stroke-linejoin="round" d="M15 17h5l-1.405-1.405A2.032 2.032 0 0118 14.158V11a6.002 6.002 0 00-4-5.659V5a2 2 0 10-4 0v.341C7.67 6.165 6 8.388 6 11v3.159c0 .538-.214 1.055-.595 1.436L4 17h5m6 0v1a3 3 0 11-6 0v-1m6 0H9" />
      </svg>

      <!-- Unread Badge -->
      <span
        v-if="hasUnread"
        class="absolute -right-0.5 -top-0.5 flex h-4 min-w-4 items-center justify-center rounded-full bg-gradient-to-r from-red-500 to-pink-500 px-1 text-[10px] font-bold text-white shadow-lg shadow-red-500/30"
      >
        {{ unreadCount > 99 ? '99+' : unreadCount }}
      </span>

      <!-- Pulsing Dot -->
      <span
        v-if="hasUnread"
        class="absolute -right-0.5 -top-0.5 h-2.5 w-2.5"
      >
        <span class="absolute inline-flex h-full w-full animate-ping rounded-full bg-red-400 opacity-75" />
        <span class="relative inline-flex h-2.5 w-2.5 rounded-full bg-red-500" />
      </span>
    </button>

    <!-- Notification Panel -->
    <Transition
      enter-active-class="transition duration-200 ease-out"
      enter-from-class="scale-95 opacity-0"
      enter-to-class="scale-100 opacity-100"
      leave-active-class="transition duration-150 ease-in"
      leave-from-class="scale-100 opacity-100"
      leave-to-class="scale-95 opacity-0"
    >
      <div
        v-if="panelOpen"
        class="absolute right-0 z-50 mt-2 w-80 origin-top-right rounded-2xl border border-gray-100 bg-white shadow-2xl ring-1 ring-black/5"
      >
        <!-- Header -->
        <div class="flex items-center justify-between border-b border-gray-100 px-4 py-3">
          <h3 class="text-sm font-semibold text-gray-900">{{ t('notification.title') }}</h3>
          <button
            v-if="unreadCount > 0"
            class="text-xs font-medium text-brand-600 hover:text-brand-700"
            @click="markAllRead"
          >
            {{ t('notification.markAllRead') }}
          </button>
        </div>

        <!-- Notification List -->
        <div class="max-h-80 overflow-y-auto">
          <div v-if="notifications.length === 0" class="px-4 py-8 text-center">
            <svg class="mx-auto h-10 w-10 text-gray-300" fill="none" viewBox="0 0 24 24" stroke="currentColor" stroke-width="1.5">
              <path stroke-linecap="round" stroke-linejoin="round" d="M14.857 17.082a23.848 23.848 0 005.454-1.31A8.967 8.967 0 0118 9.75v-.7V9A6 6 0 006 9v.75a8.967 8.967 0 01-2.312 6.022c1.733.64 3.56 1.085 5.455 1.31m5.714 0a24.255 24.255 0 01-5.714 0m5.714 0a3 3 0 11-5.714 0" />
            </svg>
            <p class="mt-2 text-sm text-gray-500">{{ t('notification.empty') }}</p>
          </div>

          <button
            v-for="notification in notifications"
            :key="notification.id"
            :class="[
              'flex w-full flex-col gap-1 border-b border-gray-50 px-4 py-3 text-left transition-colors hover:bg-gray-50',
              !notification.read ? 'bg-brand-50/30' : '',
            ]"
            @click="markAsRead(notification.id)"
          >
            <div class="flex items-start justify-between">
              <p class="text-sm font-medium text-gray-900">{{ notification.title }}</p>
              <span
                v-if="!notification.read"
                class="mt-1 h-2 w-2 flex-shrink-0 rounded-full bg-brand-500"
              />
            </div>
            <p class="text-xs text-gray-500 line-clamp-2">{{ notification.content }}</p>
            <span class="text-[10px] text-gray-400">{{ formatTime(notification.createdAt) }}</span>
          </button>
        </div>

        <!-- Footer -->
        <div class="border-t border-gray-100 px-4 py-2.5 text-center">
          <button
            class="text-xs font-medium text-brand-600 hover:text-brand-700"
            @click="panelOpen = false"
          >
            {{ t('notificationBell.collapse') }}
          </button>
        </div>
      </div>
    </Transition>

    <!-- Backdrop -->
    <div
      v-if="panelOpen"
      class="fixed inset-0 z-40"
      @click="panelOpen = false"
    />
  </div>
</template>
