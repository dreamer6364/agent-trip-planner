<script setup lang="ts">
import { computed } from 'vue'
import { useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { useAuthStore } from '@/stores/auth'

const router = useRouter()
const { t } = useI18n()
const authStore = useAuthStore()

/**
 * ISSUE-036：此前全站没有 catch-all 路由，任何未匹配的地址都会让 <router-view>
 * 渲染出空白（连导航栏都没有），用户只能手动改地址栏。
 *
 * 这个页面挂在 DefaultLayout 下，所以导航栏始终在 —— 就算用户是直接敲错 URL
 * 进来的，也一定有出路。
 */
const homeLabel = computed(() => t('notFound.backHome'))
const dashboardLabel = computed(() => t('notFound.backDashboard'))

function goHome() {
  router.push({ name: 'landing' })
}

function goDashboard() {
  router.push({ name: 'dashboard' })
}
</script>

<template>
  <div class="flex min-h-[70vh] items-center justify-center px-4 py-16">
    <div class="max-w-md text-center">
      <p class="text-7xl font-black tracking-tight text-brand-500/20 dark:text-brand-400/20">
        {{ t('notFound.code') }}
      </p>
      <h1 class="mt-2 text-2xl font-bold text-surface-900 dark:text-white">
        {{ t('notFound.title') }}
      </h1>
      <p class="mt-3 text-sm text-surface-500 dark:text-surface-400">
        {{ t('notFound.desc') }}
      </p>

      <div class="mt-8 flex flex-col items-center justify-center gap-3 sm:flex-row">
        <button class="btn-primary w-full sm:w-auto" @click="goHome">
          {{ homeLabel }}
        </button>
        <button
          v-if="authStore.token"
          class="btn-secondary w-full sm:w-auto"
          @click="goDashboard"
        >
          {{ dashboardLabel }}
        </button>
      </div>
    </div>
  </div>
</template>
