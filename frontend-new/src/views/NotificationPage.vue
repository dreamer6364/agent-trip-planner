<script setup lang="ts">
/**
 * ISSUE-036：通知面板的「查看全部」此前 `router.push('/notifications')`，
 * 而路由表里根本没有这条记录 —— URL 变了、<router-view> 匹配不到任何组件 → 白屏。
 *
 * 列表本体复用 `NotificationList`（此前是个没有任何引用点的孤儿组件），
 * 这里只负责给它一个可路由的宿主。
 */
import NotificationList from '@/components/notification/NotificationList.vue'
</script>

<template>
  <NotificationList />
</template>
