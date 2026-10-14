import { defineStore } from 'pinia'
import { ref } from 'vue'
import { notificationApi } from '@/api/notification'
import type { Notification } from '@/api/types'
import {
  LIST_REFRESH_MIN_INTERVAL_MS,
  decrementUnread,
  shouldRefresh,
} from '@/utils/notificationRefresh'

export const useNotificationStore = defineStore('notification', () => {
  const notifications = ref<Notification[]>([])
  const unreadCount = ref(0)
  const loading = ref(false)

  /**
   * ISSUE-051：列表最后一次**成功**拉取的时刻。
   * 之前没有任何时间戳，于是调用方只能用「列表是不是空的」来决定要不要拉 ——
   * 列表一旦非空就永远不刷新。
   */
  const lastListFetchAt = ref<number | null>(null)

  async function fetchNotifications(params?: { page?: number; size?: number }) {
    loading.value = true
    try {
      const page = await notificationApi.list(params)
      notifications.value = page?.content ?? []
      lastListFetchAt.value = Date.now()
    } finally {
      loading.value = false
    }
  }

  /**
   * 「打开面板就刷新，但别打爆接口」。
   * 距上次成功拉取不足 `minIntervalMs` 时跳过，返回 false 表示这次没真拉。
   */
  async function refreshList(
    params?: { page?: number; size?: number },
    minIntervalMs: number = LIST_REFRESH_MIN_INTERVAL_MS,
  ): Promise<boolean> {
    if (!shouldRefresh(lastListFetchAt.value, Date.now(), minIntervalMs)) return false
    await fetchNotifications(params)
    return true
  }

  /** 未读数一律以服务端为准（本地扣减只是乐观显示，随后会对账）。 */
  async function fetchUnreadCount() {
    try {
      const data = await notificationApi.getUnreadCount()
      unreadCount.value = data?.count ?? 0
    } catch {
      // 未读数是非关键路径，失败就保留上一次的值
    }
  }

  async function fetchUnread() {
    try {
      const data = await notificationApi.getUnread()
      unreadCount.value = data.length
      return data
    } catch {
      return []
    }
  }

  async function markAsRead(ids: string[]) {
    await notificationApi.markAsRead(ids)
    notifications.value = notifications.value.map((n) =>
      ids.includes(n.id) ? { ...n, read: true } : n,
    )
    unreadCount.value = decrementUnread(unreadCount.value, ids.length)
    // 本地扣完必须回服务端对账：别的端可能已经读过，本地计数会偏大
    await fetchUnreadCount()
  }

  async function markAllAsRead() {
    await notificationApi.markAllAsRead()
    notifications.value = notifications.value.map((n) => ({ ...n, read: true }))
    unreadCount.value = 0
    await fetchUnreadCount()
  }

  function addNotification(notification: Notification) {
    notifications.value.unshift(notification)
    if (!notification.read) {
      unreadCount.value++
    }
  }

  return {
    notifications, unreadCount, loading, lastListFetchAt,
    fetchNotifications, refreshList, fetchUnreadCount, fetchUnread,
    markAsRead, markAllAsRead, addNotification,
  }
})
