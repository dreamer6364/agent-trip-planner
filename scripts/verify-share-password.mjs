#!/usr/bin/env node
/**
 * ISSUE-034 校验脚本：分享密码必须真的发到后端，且 401 / 404 要分开处理。
 *
 * 前端没有测试框架（package.json 里没有 vitest/jest），所以这里做两件事：
 *
 *  1) **行为测试**：把 `src/api/trip.ts` 里 `LATIN1_SAFE_RE` 与 `sharePasswordTransport`
 *     的真实源码文本抽出来执行，断言密码到底走请求头还是 query 参数；
 *  2) **契约测试**：对 `SharePage.vue` / `api/trip.ts` / `api/index.ts` 的源码做断言 ——
 *     密码有没有被传下去、401 有没有被当成"需要密码"、分享 401 有没有被排除在
 *     令牌刷新拦截器之外。
 *
 * 用法：node scripts/verify-share-password.mjs
 * 退出码 0 = 全部通过；1 = 有失败项。
 */

import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'

const here = dirname(fileURLToPath(import.meta.url))
const root = resolve(here, '..')

const read = (rel) => readFileSync(resolve(root, rel), 'utf8')

const results = []
function check(name, fn) {
  try {
    const detail = fn()
    results.push({ name, ok: true, detail })
  } catch (err) {
    results.push({ name, ok: false, detail: err.message })
  }
}
function assert(cond, msg) {
  if (!cond) throw new Error(msg)
}

const tripApi = read('frontend-new/src/api/trip.ts')
const sharePage = read('frontend-new/src/views/SharePage.vue')
const apiIndex = read('frontend-new/src/api/index.ts')
const corsConfig = read('gateway/src/main/java/com/tripplanner/gateway/config/CorsPolicyConfig.java')

// ============ 1) 行为测试：真实执行 sharePasswordTransport 的源码 ============

// 从 trip.ts 里精确取出这两个声明的源码文本（不是另写一份实现）。
// 抽不到时不直接崩 —— 那样只会看到一行栈，看不到"到底哪条用例红了"。
let sharePasswordTransport
let transportLoadError = null
try {
  const m1 = tripApi.match(/const LATIN1_SAFE_RE = [^\n]+/)
  // 注意：不能停在第一个 \n} —— 返回值类型块本身就以 "\n} {" 结束
  const m2 = tripApi.match(/export function sharePasswordTransport\([\s\S]*?\n\}\n/)
  if (!m1) throw new Error('未能在 trip.ts 中找到 LATIN1_SAFE_RE 的声明')
  if (!m2) throw new Error('未能在 trip.ts 中找到 sharePasswordTransport 的声明')

  // 去掉 TS 语法（export / 参数与返回值类型标注），源码文本本身完全保留
  const body = m2[0]
    .replace(/^export\s+/, '')
    .replace(/\(password:\s*string\)/, '(password)')
    .replace(/\)\s*:\s*\{[\s\S]*?\}\s*\{/, ') {')

  // eslint-disable-next-line no-new-func
  sharePasswordTransport = new Function(`${m1[0]}\n${body}\nreturn sharePasswordTransport;`)()
} catch (err) {
  transportLoadError = err.message
  sharePasswordTransport = () => {
    throw new Error(`无法加载 sharePasswordTransport：${transportLoadError}`)
  }
}

check('ASCII 密码走 X-Share-Password 头（不进 URL）', () => {
  const t = sharePasswordTransport('s3cret')
  assert(t.headers && t.headers['X-Share-Password'] === 's3cret',
    `期望 headers['X-Share-Password']='s3cret'，实际 ${JSON.stringify(t)}`)
  assert(!t.params, `不应带 query 参数：${JSON.stringify(t)}`)
  return JSON.stringify(t)
})

check('含空格/西欧字符的密码同样走头', () => {
  const t = sharePasswordTransport('pass word é')
  assert(t.headers && t.headers['X-Share-Password'] === 'pass word é',
    `期望走头，实际 ${JSON.stringify(t)}`)
  return JSON.stringify(t)
})

check('中文等非 Latin-1 密码退回 query 参数（头按 ISO-8859-1 解析会乱码）', () => {
  const t = sharePasswordTransport('中文密码')
  assert(t.params && t.params.password === '中文密码',
    `期望 params.password='中文密码'，实际 ${JSON.stringify(t)}`)
  assert(!t.headers, `不应走请求头：${JSON.stringify(t)}`)
  return JSON.stringify(t)
})

check('空密码不产生任何传输字段', () => {
  const t = sharePasswordTransport('')
  assert(!t.headers && !t.params, `期望空对象，实际 ${JSON.stringify(t)}`)
  return '{}'
})

// ============ 2) 契约测试：密码是否真的被传下去 ============

check('getSharedTrip 签名接收 password', () => {
  assert(/getSharedTrip\(token:\s*string,\s*password\?:\s*string\)/.test(tripApi),
    'api/trip.ts 的 getSharedTrip 未声明 password 参数')
  return 'getSharedTrip(token: string, password?: string)'
})

check('getSharedTrip 把 transport 结果交给 apiGet（密码不再被丢弃）', () => {
  assert(/apiGet<Trip>\(`\/api\/trips\/shared\/\$\{token\}`,[^)]*transport/.test(tripApi),
    'api/trip.ts 里 apiGet 调用没有传 transport（headers/params）')
  return 'apiGet(..., transport.params, { headers: transport.headers })'
})

check('SharePage.fetchSharedTrip 把 pwd 传给 getSharedTrip', () => {
  const m = sharePage.match(/async function fetchSharedTrip[\s\S]*?\n\}/)
  assert(m, '未找到 fetchSharedTrip')
  assert(/getSharedTrip\(token\.value,\s*pwd\)/.test(m[0]),
    'fetchSharedTrip 里调用 getSharedTrip 时没有把 pwd 传下去 —— 这正是 ISSUE-034 的原始缺陷')
  return 'getSharedTrip(token.value, pwd)'
})

check('SharePage.submitPassword 把用户输入的密码传下去', () => {
  const m = sharePage.match(/async function submitPassword[\s\S]*?\n\}/)
  assert(m, '未找到 submitPassword')
  assert(/getSharedTrip\(token\.value,\s*password\.value\)/.test(m[0]),
    'submitPassword 里调用 getSharedTrip 时没有把 password.value 传下去')
  return 'getSharedTrip(token.value, password.value)'
})

check('401 → 需要密码（此前误判成 404/不存在）', () => {
  const m = sharePage.match(/async function fetchSharedTrip[\s\S]*?\n\}/)
  assert(m, '未找到 fetchSharedTrip')
  const body = m[0]
  const idx401 = body.indexOf('401')
  const idxNeeds = body.indexOf('needsPassword.value = true')
  assert(idx401 >= 0 && idxNeeds > idx401,
    'fetchSharedTrip 没有把 401 映射到 needsPassword')
  return 'status === 401 → needsPassword.value = true'
})

check('404 / 403 → 链接失效，而非"密码错误"', () => {
  const m = sharePage.match(/async function fetchSharedTrip[\s\S]*?\n\}/)
  const body = m[0]
  assert(/status !== 404 && status !== 403/.test(body),
    'fetchSharedTrip 未区分 404/403 与其它错误（toast 提示会被误报）')
  return '仅非 404/403 才 toast loadFailed'
})

check('提交密码后：401 才是"密码错误"，其它状态码切到链接失效视图', () => {
  const m = sharePage.match(/async function submitPassword[\s\S]*?\n\}/)
  const body = m[0]
  assert(/status === 401[\s\S]{0,120}passwordError\.value = t\('sharePage\.passwordWrong'\)/.test(body),
    'submitPassword 未把 401 单独映射成密码错误')
  assert(/notFound\.value = true/.test(body),
    'submitPassword 在非 401 时未切到链接失效视图（会把链接失效误报成密码错误）')
  return '401 → passwordWrong；其它 → notFound'
})

check('分享链接的 401 排除在令牌刷新拦截器之外（否则匿名访客被弹到 /login）', () => {
  const defLine = apiIndex.split('\n').find((l) => l.includes('SHARE_URL_RE') && l.includes('='))
  assert(defLine && defLine.includes('shared'),
    'api/index.ts 未定义 SHARE_URL_RE（应匹配 /api/trips/shared/）')
  assert(/status === 401 && !isAuthCall && !isShareCall/.test(apiIndex),
    '401 分支没有排除 isShareCall —— 分享密码错误会触发令牌刷新并跳转到 /login')
  return 'status === 401 && !isAuthCall && !isShareCall'
})

check('apiGet 支持自定义请求头（否则密码无处可放）', () => {
  assert(/export async function apiGet<T>\(\s*url: string,\s*params\?:[^)]*config\?:\s*\{[^}]*headers\?/.test(apiIndex),
    'apiGet 未支持 config.headers')
  return 'apiGet(url, params, config?: { headers?, timeout? })'
})

check('网关 CORS 允许 X-Share-Password（跨域部署时预检不被拦）', () => {
  assert(corsConfig.includes('"X-Share-Password"'),
    'CorsPolicyConfig.ALLOWED_HEADERS 未包含 X-Share-Password')
  return 'ALLOWED_HEADERS 含 X-Share-Password'
})

// ============ 汇总 ============

const failed = results.filter((r) => !r.ok)
console.log('\nISSUE-034 校验：分享密码链路\n' + '-'.repeat(60))
for (const r of results) {
  console.log(`${r.ok ? '  PASS' : '  FAIL'}  ${r.name}`)
  if (!r.ok) console.log(`        └─ ${r.detail}`)
  else if (process.env.VERBOSE) console.log(`        └─ ${r.detail}`)
}
console.log('-'.repeat(60))
console.log(`${results.length - failed.length}/${results.length} 通过\n`)

process.exit(failed.length === 0 ? 0 : 1)
