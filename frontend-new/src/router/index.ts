import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import { getAccessToken, clearAuthTokens } from '@/utils/tokenStorage'
import { setUnauthorizedHandler, resetUnauthorizedGuard } from '@/utils/authRedirect'

const routes: RouteRecordRaw[] = [
  {
    path: '/',
    component: () => import('@/layouts/DefaultLayout.vue'),
    children: [
      { path: '', name: 'landing', component: () => import('@/views/LandingPage.vue') },
      { path: 'explore', name: 'explore', component: () => import('@/views/ExplorePage.vue') },
      { path: 'dashboard', name: 'dashboard', component: () => import('@/views/DashboardPage.vue'), meta: { requiresAuth: true } },
      { path: 'trips/create', name: 'trip-create', component: () => import('@/views/TripCreatePage.vue'), meta: { requiresAuth: true } },
      { path: 'trips/:id', name: 'trip-detail', component: () => import('@/views/TripDetailPage.vue'), meta: { requiresAuth: true } },
      { path: 'trips/:id/planning', name: 'planning', component: () => import('@/views/PlanningPage.vue'), meta: { requiresAuth: true } },
      { path: 'profile', name: 'profile', component: () => import('@/views/ProfilePage.vue'), meta: { requiresAuth: true } },
      { path: 'notifications', name: 'notifications', component: () => import('@/views/NotificationPage.vue'), meta: { requiresAuth: true } },
      // ISSUE-036：必须放在 DefaultLayout 的**最后一个**子路由 —— 匹配不到任何记录时
      // 至少还有导航栏，用户不至于被留在纯白屏里。
      { path: ':pathMatch(.*)*', name: 'not-found', component: () => import('@/views/NotFoundPage.vue') },
    ],
  },
  {
    path: '/',
    component: () => import('@/layouts/AuthLayout.vue'),
    children: [
      { path: 'login', name: 'login', component: () => import('@/views/AuthPage.vue'), meta: { guest: true } },
      { path: 'register', name: 'register', component: () => import('@/views/AuthPage.vue'), meta: { guest: true } },
    ],
  },
  {
    path: '/s/:token',
    name: 'share',
    component: () => import('@/views/SharePage.vue'),
  },
]

const router = createRouter({
  history: createWebHistory(),
  routes,
  scrollBehavior: () => ({ top: 0 }),
})

/**
 * 判断 token 是否仍然有效（解析 JWT exp，非 JWT 时视为有效）
 * 过期 token 会导致「已登录」假象：访问 /login、/register 被守卫重定向到 /dashboard，
 * 用户看起来就是「注册页打不开 / 无法注册」
 */
function isTokenAlive(token: string | null): boolean {
  if (!token) return false
  try {
    const parts = token.split('.')
    if (parts.length !== 3) return true
    const payload = JSON.parse(atob(parts[1].replace(/-/g, '+').replace(/_/g, '/')))
    if (typeof payload.exp !== 'number') return true
    return payload.exp * 1000 > Date.now() + 5000
  } catch {
    return true
  }
}

// ISSUE-047：令牌读取收口到 @/utils/tokenStorage（原来这里直接读 localStorage，
// 任何一处漏改都会让"会话判断"与"令牌真实存放位置"脱节）
router.beforeEach((to) => {
  const token = getAccessToken()
  const alive = isTokenAlive(token)
  if (token && !alive) {
    clearAuthTokens()
  }
  if (to.meta.requiresAuth && !alive) {
    // 带上原路 addr，登录后可以直接回去（ISSUE-047 建议 2）
    return { name: 'login', query: { redirect: to.fullPath } }
  }
  if (to.meta.guest && alive) {
    return { name: 'dashboard' }
  }
})

// 路由推进后解锁 401 跳转让位：上一轮的失效已经处理完，若之后又有新的 401 应当还能跳
router.afterEach(() => {
  resetUnauthorizedGuard()
})

/**
 * ISSUE-047：axios 拦截器检测到令牌彻底不可用时调用这里，由路由层做 SPA 跳转。
 *
 * 原来是 `window.location.href = '/login'`：
 *  - 整页刷新，SPA 状态与未提交的表单全丢；
 *  - 硬编码根路径，非根 base 部署直接 404；
 *  - 并发 401 会触发多次重复跳转（`notifyUnauthorized` 内部已去重）。
 */
setUnauthorizedHandler(() => {
  const current = router.currentRoute.value
  // 已经在认证页就不用跳了，否则会出现"跳了等于没跳"的死循环
  if (current.name === 'login' || current.name === 'register') return
  const redirect = current.fullPath
  router.push({
    name: 'login',
    query: redirect && redirect !== '/' ? { redirect } : {},
  })
})

export default router
