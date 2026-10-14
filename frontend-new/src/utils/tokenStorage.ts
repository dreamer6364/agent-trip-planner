/**
 * 令牌存储策略（ISSUE-047）
 *
 * 修复前 access token 与 refresh token **都写在 localStorage**：
 * 同一浏览器所有标签页、所有子域脚本共享，关掉浏览器也不失效，
 * 任意 XSS（或恶意浏览器扩展）`localStorage.getItem('tf_token')` 就能整个拿走，
 * 而 refresh token 同处存放意味着拿到后可长期换票，危害被放大。
 *
 * 现在的分层：
 *
 * | 令牌 | 存放 | 生命周期 | 理由 |
 * |------|------|----------|------|
 * | access token | `sessionStorage` | 标签页关闭即失效，标签页之间不共享 | 短期凭证，XSS 能读取的窗口被压到一个标签页的一次会话 |
 * | refresh token | **仅内存**（模块级变量） | 页面刷新即失效 | 长期凭证，不落到任何可被脚本枚举的持久化介质 |
 *
 * 注意这 **不是** httpOnly Cookie 方案（那需要后端把 /api/auth/login 的响应改成
 * Set-Cookie 并配合 CSRF 防护）。彻底消除 XSS 窃取只能靠 httpOnly；此处的取舍是：
 * 不依赖后端改动的前提下，把"一次 XSS 拿走两张票并能长期续期"降级为
 * "只能在当前标签页会话内窃取一张 30 分钟有效的 access token"。
 *
 * 副作用（已知且接受）：刷新页面后内存里的 refresh token 丢失，此时若 access token
 * 也已过期，401 会走重新登录流程 —— 但因为 401 已经改成带 `redirect` 的
 * `router.push`（见 `utils/authRedirect.ts`），登录后会回到原页面。
 */
const ACCESS_KEY = 'tf_token'
/** 旧版本写在 localStorage 的键，升级后需要清理（见 migrateLegacyTokens） */
const LEGACY_ACCESS_KEY = 'tf_token'
const LEGACY_REFRESH_KEY = 'tf_refresh'

/** refresh token 只活在这里 */
let refreshInMemory: string | null = null

/** sessionStorage 不可用（隐私模式 / 非浏览器环境 / 配额异常）时退化到这里 */
const memoryStore = new Map<string, string>()

let storageOk: boolean | null = null

function storage(): Storage | null {
  if (storageOk !== null && !storageOk) return null
  try {
    if (typeof window === 'undefined' || !window.sessionStorage) {
      storageOk = false
      return null
    }
    if (storageOk === null) {
      // Safari 隐私模式下 sessionStorage 存在但 setItem 抛异常，探测一次即可
      const probe = '__tf_storage_probe__'
      window.sessionStorage.setItem(probe, '1')
      window.sessionStorage.removeItem(probe)
      storageOk = true
    }
    return window.sessionStorage
  } catch {
    storageOk = false
    return null
  }
}

export function getAccessToken(): string {
  const s = storage()
  let raw: string | null = null
  if (s) {
    try {
      raw = s.getItem(ACCESS_KEY)
    } catch {
      // 读取也可能抛（隐私模式 / 存储被禁用），落到内存副本
      raw = null
    }
  }
  return raw ?? memoryStore.get(ACCESS_KEY) ?? ''
}

export function setAccessToken(token: string | null): void {
  const value = token ?? ''
  memoryStore.set(ACCESS_KEY, value)
  const s = storage()
  if (!s) return
  try {
    if (value) s.setItem(ACCESS_KEY, value)
    else s.removeItem(ACCESS_KEY)
  } catch {
    // 配额/隐私模式异常：内存副本已经写好，不阻塞登录流程
  }
}

export function getRefreshToken(): string {
  return refreshInMemory ?? ''
}

export function setRefreshToken(token: string | null): void {
  refreshInMemory = token ?? null
}

/** 登录 / 注册成功后一次性写入两张票 */
export function saveTokens(access: string, refresh: string): void {
  setAccessToken(access)
  setRefreshToken(refresh)
}

/** 刷新成功后写入：新 access 持久化到 sessionStorage，新 refresh 仍只留在内存 */
export function saveRefreshedTokens(access: string, refresh: string): void {
  setAccessToken(access)
  setRefreshToken(refresh)
}

export function clearAuthTokens(): void {
  setAccessToken(null)
  setRefreshToken(null)
}

/**
 * 从旧版本升级：把 localStorage 里的 tf_token / tf_refresh 搬到新介质并**删干净**。
 *
 * 不清理的话，用户只要曾经登录过，旧令牌就永远躺在 localStorage 里 ——
 * 这次等于没修（这是升级路径上最容易漏的一步）。
 */
export function migrateLegacyTokens(): void {
  try {
    if (typeof window === 'undefined' || !window.localStorage) return
    const legacy = window.localStorage
    const oldAccess = legacy.getItem(LEGACY_ACCESS_KEY)
    const oldRefresh = legacy.getItem(LEGACY_REFRESH_KEY)

    if (!getAccessToken() && oldAccess) {
      setAccessToken(oldAccess)
    }
    if (!getRefreshToken() && oldRefresh) {
      setRefreshToken(oldRefresh)
    }
    legacy.removeItem(LEGACY_ACCESS_KEY)
    legacy.removeItem(LEGACY_REFRESH_KEY)
  } catch {
    // 读不到就算了，不影响后续流程
  }
}
