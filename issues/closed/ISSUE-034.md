# ISSUE-034 · SharePage 密码分享永远无法解锁（密码根本没传给后端）

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-034 |
| 优先级 | **P1** |
| 模块 | frontend-new |
| 类型 | 前端-功能 |
| 状态 | **CLOSED**（已修复 1.38.34） |
| 修复人 | 开发 |
| 修复日期 | 2026-10-12 |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |

## 位置

frontend-new/src/views/SharePage.vue:28-48、50-66；frontend-new/src/api/trip.ts:126-128

## 问题描述

fetchSharedTrip(pwd?: string) 的函数签名收了 pwd，函数体里却完全没用；提交密码时同样调用 tripApi.getSharedTrip(token) 裸请求。api 层接口本身也不支持传密码。

## 代码证据

```
SharePage.vue:29-33
  async function fetchSharedTrip(pwd?: string) {
    const data = await tripApi.getSharedTrip(token.value)   // pwd 被丢弃
SharePage.vue:57-60  提交密码时同样是裸请求
api/trip.ts:126-128  getSharedTrip(token) { return apiGet(`/api/trips/shared/${token}`) }
```

## 影响

密码保护功能 100% 不可用，用户无论输入什么都进不去；且前端把『授权失败』误报成『密码错误』，误导用户。

## 复现 / 触发条件

1) 行程详情 → 分享 → 设置密码 → 生成链接；2) 无痕窗口打开 /s/{token}；
3) 输入正确密码点解锁 → 依旧 403 → 提示密码错误

## 修复建议

1) api.trip.getSharedTrip 增加 password 参数（走 POST /api/trips/shared/{token}/verify 或 body）；
2) SharePage 传入并使用 pwd；
3) 区分 401（密码错误）与 403/404（链接失效）的提示文案；
4) 需与 ISSUE-019 后端校验一起联调。

---

## 修复记录（1.38.34）

### 实际改动

| 文件 | 改动 |
|---|---|
| `frontend-new/src/api/index.ts` | `apiGet` 支持 `config.headers`；新增 `SHARE_URL_RE`，分享链接的 401 排除在令牌刷新之外 |
| `frontend-new/src/api/trip.ts` | `getSharedTrip(token, password?)`；新增 `sharePasswordTransport()` 决定走头还是 query |
| `frontend-new/src/views/SharePage.vue` | 两处调用都传密码；状态码按后端语义分流 |
| `gateway/.../CorsPolicyConfig.java` | `ALLOWED_HEADERS` 补 `X-Share-Password` |
| `scripts/verify-share-password.mjs` | 新增校验脚本（14 项） |
| `gateway/src/test/.../CorsPolicyConfigTest.java` | 新增 `sharePasswordHeaderIsAllowed` |

commit 见 `docs/CHANGELOG.md` 1.38.34。

### 三条缺陷（issue 原文只点出第一条）

1. **密码收了不用**（原文）：`fetchSharedTrip(pwd?: string)` 的 `pwd` 在函数体里从未使用，
   `submitPassword()` 同样调裸请求；`api/trip.ts` 的 `getSharedTrip(token)` 签名里根本没这个参数。
   类型检查查不出来 —— 未使用的参数只是 lint 警告，不是编译错误。
2. **状态码映射全错**：原实现把 **403** 当"需要密码"，而后端
   `TripShareService.validateShareAccess`（ISSUE-019）实际返回 **401**（需要密码/密码错误）
   和 **404**（链接无效/已过期）。于是密码链接首次加载被判成"行程不存在"，
   提交密码后又把 401/404/网络故障一律报成"密码错误" —— 输入对了也永远进不去。
3. **拦截器会把匿名访客弹到登录页**（原文未提）：响应拦截器见到 401 就尝试令牌刷新，
   匿名访客 localStorage 里没有 refresh token，直接 `window.location.href = '/login'`。
   就算前两条都修好，用户也只看到跳登录，看不到"密码错误"。

### 密码传输通道的取舍

- 默认走 **`X-Share-Password` 请求头** —— 密码不进 URL，也就不会留在
  浏览器历史、网关访问日志和 Referer。后端 `TripController#getByShareToken` 两者都支持
  （query 优先，退回头）。
- **含非 Latin-1 字符（如中文）时退回 query 参数**：Tomcat 按 ISO-8859-1 解析请求头，
  中文密码会变乱码。分享密码的写入端走 JSON body（UTF-8 安全），没有任何限制，
  用户完全可能设中文密码。此时功能正确性优先于"不进 URL"。
- 网关 `ALLOWED_HEADERS` 补上该头：跨域部署时自定义头会触发预检，
  不在允许列表里会被浏览器静默拦下，而服务端完全无感。

### 验证

新增 `scripts/verify-share-password.mjs`（14 项，退出码即结论，`VERBOSE=1` 可看细节）。
前端没有测试框架（`package.json` 无 vitest/jest），因此分两层：

- **行为测试 4 项**：把 `src/api/trip.ts` 里 `LATIN1_SAFE_RE` 与 `sharePasswordTransport`
  的**真实源码文本**抽出来执行（去掉 TS 类型标注后 `new Function` 求值，不是另写一份实现），
  断言 ASCII/西欧密码 → 请求头、中文密码 → query、空密码 → 空对象。
- **契约测试 10 项**：断言密码有没有被传下去、401 有没有映射成"需要密码"、
  分享 401 有没有排除在令牌刷新之外、`apiGet` 是否支持 headers、网关是否允许该头。

**反向验证**：4 个源文件 `git show HEAD:` 还原后 **0/14 通过**（退出码 1），
恢复修复版本后 **14/14**。

另：`npm run build`（vue-tsc 类型检查 + vite 构建）通过，产物已 robocopy 到
`gateway/src/main/resources/static`（exit 3）；网关新增 CORS 用例 1 例。
后端分享语义（401 密码 / 404 失效）由既有 `TripShareServiceAccessPolicyTest`
（TC-02 404、TC-06/TC-07 401）覆盖，本轮未改动后端校验逻辑。

### 遗留

1. 未做真实浏览器端到端验证（无前端测试框架、本机未起 trip-service）。
   建议上线前手工回归：设密码 → 无痕窗口打开 `/s/{token}` → 正确密码直接进入；
   错误密码提示"密码错误"且**停留在密码页**（不跳登录）；过期链接显示"链接无效"。
2. 非 Latin-1 密码走 query 参数会进 URL。若后续要统一走头，需后端把
   `X-Share-Password` 按 UTF-8 解码（或前端百分号编码 + 后端解码）。
3. `SharePage` 未处理"分享链接要求登录用户才能访问"的情形（后端目前没有该模式）。
