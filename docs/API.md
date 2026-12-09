# TripForge REST API 文档（As-Built）

> **基础地址**：`http://localhost:8086`（统一经 Gateway 进入）
> **最后核对**：2026-12-09（版本 1.59.1）
> **对照代码**：各服务 `*Controller.java` 与 `common-module` 的 `ApiResponse`
> **重要**：本文只写已实现的接口；未实现的设计（如独立 geo-service、Socket.io）不再出现。

---

## 目录

1. [通用约定](#1-通用约定)
2. [认证与用户（auth-service）](#2-认证与用户auth-service)
3. [行程与版本（trip-service）](#3-行程与版本trip-service)
4. [分享、导出、对话与替代方案](#4-分享导出对话与替代方案)
5. [内部接口（仅服务间）](#5-内部接口仅服务间)
6. [规划与地图（plan-service）](#6-规划与地图plan-service)
7. [Agent 能力（plan-service）](#7-agent-能力plan-service)
8. [通知（notification-service）](#8-通知notification-service)
9. [WebSocket](#9-websocket)
10. [网关与健康检查](#10-网关与健康检查)
11. [前端超时与典型流程](#11-前端超时与典型流程)
12. [TypeScript 类型参考](#12-typescript-类型参考)

---

## 1. 通用约定

### 1.1 认证

除公开接口外，请求需携带：

```
Authorization: Bearer <accessToken>
```

- Access Token：JWT RS256，有效期 **15 分钟**。
- Refresh Token：**30 天**，刷新时轮换；旧 token 再用会触发重放检测。
- 网关负责验签与吊销名单校验；下游服务信任网关注入的 `X-User-Id`。
- 服务间调用使用内部令牌；`/api/internal/**` 从网关访问一律 **404**。

### 1.2 统一响应

`ApiResponse<T>` 使用 `@JsonInclude(NON_NULL)`，空字段不输出。

**成功**

```json
{
  "success": true,
  "data": { },
  "meta": {
    "page": 1,
    "size": 20,
    "total": 42,
    "totalPages": 3,
    "version": 2
  },
  "requestId": "c1f0…"
}
```

**失败**

```json
{
  "success": false,
  "error": {
    "code": "NOT_FOUND",
    "message": "行程 不存在: 6993…",
    "details": { "field": "..." }
  },
  "requestId": "c1f0…"
}
```

> 不存在顶层 `code` / `message` / `timestamp` 字段。分页信息在 `meta` 或 `data` 内
> （不同接口略有差异，见各接口说明）。

### 1.3 错误码

| code | HTTP | 含义 |
|------|------|------|
| `VALIDATION_ERROR` | 400 | 参数校验失败，`details` 含字段错误 |
| `PARAM_TYPE_MISMATCH` | 400 | 参数类型不匹配 |
| `UNAUTHORIZED` | 401 | 未登录/令牌无效/分享密码错误 |
| `FORBIDDEN` | 403 | 无权访问该资源 |
| `NOT_FOUND` | 404 | 资源不存在 |
| `CONFLICT` | 409 | 状态冲突 |
| `GEOCODE_FAILED` | 422 | 地点无法识别 |
| `TIME_WINDOW_CONFLICT` | 422 | 时间窗冲突 |
| `RATE_LIMITED` | 429 | 触发限流/分享密码尝试过多 |
| `PLANNING_FAILED` | 500 | 规划失败 |
| `PLANNING_TIMEOUT` | 504 | 规划超时 |
| `INTERNAL_ERROR` | 500 | 未预期错误 |

### 1.4 分页与编码

- `trip` 列表：`page` 从 **1** 开始，默认 `size=20`。
- `notification` 列表：`page` 从 **0** 开始（Spring Data `Pageable`）。
- 请求/响应统一 UTF-8；网关会给缺失 charset 的 JSON 补 `application/json;charset=UTF-8`。
- 中文请求体请显式使用 UTF-8 编码，避免 PowerShell/终端默认编码造成乱码。

### 1.5 限流

| 路由 | 限额 | 维度 |
|------|------|------|
| `/api/auth/**` | 10 req/s（burst 20） | IP + 路径 |
| `/api/trips/**`、`/api/plan/**`、`/api/agent/**` | 50 req/s（burst 100） | 用户，未登录回退 IP |
| `/api/notifications/**`、`/ws/**` | 100 req/s（burst 200） | IP |

超限返回 **429**（网关直接返回，无业务响应体）。

---

## 2. 认证与用户（auth-service）

### 2.1 注册

`POST /api/auth/register`

```json
{
  "email": "user@example.com",
  "password": "Abc@1234",
  "confirmPassword": "Abc@1234",
  "name": "小明"
}
```

密码规则：8–72 字符，至少包含小写、大写、数字、特殊字符 `@$!%*?&`。

**200**

```json
{
  "success": true,
  "data": {
    "accessToken": "eyJ…",
    "refreshToken": "eyJ…",
    "tokenType": "Bearer",
    "expiresIn": 900,
    "user": {
      "id": "uuid",
      "email": "user@example.com",
      "name": "小明",
      "avatarUrl": null,
      "status": "active",
      "lastLoginAt": null,
      "createdAt": "2026-12-09T10:00:00"
    }
  }
}
```

### 2.2 登录

`POST /api/auth/login`

```json
{
  "email": "user@example.com",
  "password": "Abc@1234",
  "deviceId": "web-chrome",
  "rememberMe": false
}
```

- `deviceId` 可选；也可通过 `X-Device-Id` 头传。
- 连续失败会按 `email + IP` 计数并短时锁定。
- 返回结构同注册。

### 2.3 刷新令牌

`POST /api/auth/refresh`

```json
{ "refreshToken": "eyJ…", "deviceId": "web-chrome" }
```

**200**：返回新的 `accessToken` + `refreshToken`（轮换），`user` 字段为空。

### 2.4 登出

`POST /api/auth/logout`

- 需要 `Authorization`；可选 `X-Refresh-Token`、`X-Device-Id`。
- 撤销 refresh token，并把当前 access token 按 `jti` 写入吊销名单。
- **200** `{ "success": true }`。

### 2.5 当前用户

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/auth/me` | 当前用户资料 |
| PUT | `/api/auth/me` | 更新 `name` / `avatarUrl` |
| PUT | `/api/auth/me/password` | 修改密码 |

修改密码请求：

```json
{
  "currentPassword": "Abc@1234",
  "newPassword": "Xyz@5678",
  "confirmNewPassword": "Xyz@5678"
}
```

改密成功后：全部 refresh token 撤销、当前 access 吊销、用户 token 代次 +1
（此前签发的所有 access 立即失效）。

### 2.6 头像

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/api/auth/me/avatar` | `multipart/form-data`，字段名 `file` |
| GET | `/api/auth/avatars/{filename}` | 公开读取头像 |

上传会校验大小与文件魔数，文件名由服务端生成。

### 2.7 用户偏好

`GET /api/auth/preferences`

```json
{
  "success": true,
  "data": {
    "userId": "uuid",
    "visitDurationDefaults": { "museum": 180, "park": 90 },
    "mealDurations": { "breakfast": 45, "lunch": 90, "dinner": 90 },
    "activeWindow": { "start": "08:00", "end": "23:00" },
    "blockedPeriods": [{ "start": "13:00", "end": "14:00" }],
    "intensity": "moderate",
    "dietaryTags": ["local"],
    "accessibility": false,
    "homeLocation": null,
    "workLocation": null,
    "preferredTransportModes": ["transit", "walk"],
    "updatedAt": "2026-12-09T10:00:00"
  }
}
```

| 方法 | 路径 | 说明 |
|------|------|------|
| PUT | `/api/auth/preferences` | 全量覆盖 |
| PATCH | `/api/auth/preferences` | 局部更新 |

### 2.8 批量作者名（服务间，不经网关）

`GET /api/users/names?ids=uuid1,uuid2`

**200** `data` 为 `{ "uuid1": "小明", ... }`；仅供 `trip-service` 通过 Feign 填充公开行程卡片的
`authorName`。**网关没有 `/api/users/**` 路由**，外部请直接读取行程响应里的 `authorName`。

> 说明：`AuthUserClient` 直连 `http://localhost:8081`，不经过 8086。

---

## 3. 行程与版本（trip-service）

### 3.1 创建行程

`POST /api/trips`（需登录）

```json
{
  "title": "成都三日游",
  "rawInput": "想 11 月去成都玩三天，喜欢熊猫和老街，节奏别太赶",
  "timeStart": "2026-11-20T09:00:00",
  "timeEnd": "2026-11-22T18:00:00",
  "transportMode": "mixed",
  "pace": "relaxed",
  "city": "成都",
  "preferences": { "dietaryTags": ["local"] },
  "places": [
    { "name": "成都大熊猫繁育研究基地", "priority": "must", "type": "scenic" }
  ],
  "status": "planning"
}
```

字段说明：

| 字段 | 必填 | 说明 |
|------|------|------|
| `title` | 否 | ≤200 字符；缺省时由服务端生成 |
| `rawInput` | 是 | ≤10000 字符，自然语言需求 |
| `timeStart` / `timeEnd` | 是 | `LocalDateTime`；后端只校验非空，**未强制**校验结束晚于开始（前端表单会校验） |
| `transportMode` | 否 | `walk` / `transit` / `drive` / `bike` / `mixed`，默认 `mixed` |
| `pace` | 否 | `compact` / `moderate` / `relaxed`，默认 `moderate` |
| `city` | 否 | 显式城市，优先级最高 |
| `places` | 否 | 结构化地点，`priority`：`must/recommended/optional/excluded` |
| `status` | 否 | 传 `draft` 时只落库，不触发解析/规划 |

**行为**

- 非 `draft`：同步调用 `plan-service` 解析 + 规划，成功返回 **201**；失败走内联模板兜底。
- `draft`：只写 `trips` + 初始版本，立即返回 **201**。
- 前端创建超时为 **300s**（`API_TIMEOUTS.planning`）。

**201** `data` 为 `TripResponse`（字段见 §12）。

### 3.2 查询行程

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/trips?page=1&size=20&keyword=&status=` | 我的行程分页 |
| GET | `/api/trips/{id}` | 详情，含 `latestVersion` |
| GET | `/api/trips/public?page=1&size=20&keyword=` | 公开行程广场，免登录 |
| GET | `/api/trips/shared/{token}?password=` | 分享访问，免登录 |

列表响应：

```json
{
  "success": true,
  "data": {
    "items": [ { "id": "…", "title": "成都三日游", "status": "completed" } ],
    "total": 3,
    "page": 1,
    "size": 20,
    "totalPages": 1
  },
  "meta": { "page": 1, "size": 20, "total": 3 }
}
```

`keyword` 对标题、描述、地点名做模糊匹配；`status` 可选
`draft/planning/completed/failed/archived`。

### 3.3 更新与删除

| 方法 | 路径 | 说明 |
|------|------|------|
| PUT | `/api/trips/{id}` | 更新标题/时间/交通/节奏/偏好/公开状态 |
| DELETE | `/api/trips/{id}` | 软删除，**200** |

更新请求字段：`title`、`timeStart`、`timeEnd`、`transportMode`、`pace`、`status`、
`preferences`、`isPublic`。

### 3.4 触发规划 / 换版

`POST /api/trips/{id}/plan?baseVersionId={id}&variant=true`

- **同步执行**：创建新版本后立即通过 Feign 调 `plan-service`，请求会阻塞到规划完成才返回。
  虽然返回 **202**，但响应体只有一条 `message`，不包含行程内容；前端按
  `API_TIMEOUTS.planning`（300s）等待，完成后再查版本。
- 响应中的 `message` 仍为历史文案「规划任务已提交…」，不代表后台异步执行。

```json
{ "success": true, "data": { "message": "规划任务已提交，请通过 WebSocket 等待结果" } }
```

- `variant=true`：主题不变，排除基准版本已用 POI，生成内容不同的新路线。
- 与 `POST /api/trips/{id}/versions` 的区别：后者才是投递 Kafka 的异步重规划。

### 3.5 保存编辑后的活动

`POST /api/trips/{id}/activities`

请求体为前端编辑后的活动 JSON（结构由 `TripVersionResponse.activities` 决定）。
**200** `{ "message": "保存成功" }`。

### 3.6 版本管理

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/trips/{id}/versions?page=1&size=20` | 版本历史 |
| GET | `/api/trips/{id}/versions/{versionNum}` | 指定版本 |
| POST | `/api/trips/{id}/versions` | 基于反馈创建新版本（异步） |
| POST | `/api/trips/{id}/versions/{versionNum}/rollback` | 回滚 |
| POST | `/api/trips/{id}/versions/{versionNum}/fork?title=` | 派生新行程 |

**创建版本请求**

```json
{
  "feedback": "把午餐改成素食，西湖想多待一小时",
  "baseVersionId": "version-id",
  "changes": { }
}
```

- **202**，返回新版本（`status=planning`）。
- 服务端投递 `planning.replan.jobs`，worker 完成后回写。
- 版本号从 1 递增；`parentVersionId` 记录回溯链。

**回滚请求**

```json
{ "reason": "更喜欢上一版" }
```

`RollbackVersionRequest` 的字段可选；回滚生成的新版本会继承目标版本内容。

**版本响应**

```json
{
  "id": "version-id",
  "tripId": "trip-id",
  "versionNum": 2,
  "parentVersionId": "v1",
  "activities": [ ],
  "routes": [ ],
  "conflicts": [ ],
  "stats": { "totalDurationMin": 480, "travelMin": 90 },
  "feedback": "把午餐改成素食",
  "solverMeta": { },
  "status": "completed",
  "createdAt": "2026-12-09T10:00:00"
}
```

---

## 4. 分享、导出、对话与替代方案

### 4.1 分享

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/api/trips/{id}/share` | 生成/更新分享链接 |
| GET | `/api/trips/{id}/share` | 查询分享信息 |
| DELETE | `/api/trips/{id}/share` | 撤销分享 |
| GET | `/api/trips/shared/{token}` | 公开访问（免登录） |

**生成分享请求**

```json
{
  "isPublic": true,
  "expireDays": 7,
  "password": "1234",
  "allowExport": true,
  "shareTitle": "成都三日游",
  "shareDescription": "熊猫 + 老街"
}
```

**分享响应**

```json
{
  "shareToken": "abc123",
  "shareUrl": "http://localhost:8086/s/abc123",
  "isPublic": true,
  "expiresAt": "2026-12-16T10:00:00",
  "viewCount": 0
}
```

- 密码使用 BCrypt 存储，**不返回明文**。
- 公开访问若设了密码，传 `?password=1234` 或 `X-Share-Password: 1234`。
- 密码错误 → **401**；按 `token + IP` 连续失败会短时锁定 → **429**。
- 分享链接过期/撤销 → **404**。

### 4.2 导出

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/trips/{id}/export` | 返回导出元数据 |
| GET | `/api/trips/{id}/export/file` | 直接下载文件（`application/octet-stream` 或对应 MIME） |

查询参数（`ExportTripRequest`）：

| 参数 | 默认 | 说明 |
|------|------|------|
| `format` | `json` | 仅支持 `json` / `ics` / `pdf` / `template`；其它值返回 400 |
| `version` | 最新 | 指定版本号 |
| `includeMap` | `true` | 是否包含地图（PDF 渲染时使用） |
| `includeStats` | `true` | 是否包含统计 |
| `language` | `zh-CN` | 导出语言 |
| `timezone` | `Asia/Shanghai` | 时区 |

> 控制器注释里出现过 `PNG`，但 `TripExportService` 的 switch 没有实现该分支，传 `png` 会报
> 「不支持的导出格式」。前端只暴露 JSON / ICS / PDF / 模板四种。

元数据响应：

```json
{
  "downloadUrl": "/api/trips/{id}/export/file?format=pdf",
  "filename": "成都三日游.pdf",
  "fileSize": 123456,
  "contentType": "application/pdf",
  "expiresAt": "2026-12-09T11:00:00"
}
```

文件下载响应带 `Content-Disposition`（含 RFC 5987 中文文件名）。

### 4.3 对话改稿

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/api/trips/{tripId}/chat` | 发送改稿/问答/推荐指令 |
| GET | `/api/trips/{tripId}/chat?limit=` | 对话历史 |
| POST | `/api/trips/{tripId}/chat/{messageId}/choose` | 选择候选地点并落地 |
| POST | `/api/trips/{tripId}/chat/{messageId}/apply-suggestion` | 应用建议 |
| POST | `/api/trips/{tripId}/chat/{messageId}/fit-choice` | 时间放不下时的取舍 |
| GET | `/api/trips/{tripId}/chat/memories` | 查询改稿记忆 |
| DELETE | `/api/trips/{tripId}/chat/memories` | 清空改稿记忆 |

**发送消息**

```json
{ "message": "把故宫换成颐和园" }
```

处理链路：

```
trip-service
  → plan-service /api/agent/parse-edit-intent（15s，规则兜底）
      ├─ 有明确 action：replace/remove/add/retime → 校验 → 生成新版本
      └─ 无 action：/api/agent/chat（30s×2）→ 规则文案兜底
  → 写 trip_chat_messages（+ assistant_memories）
```

响应包含助手回复、意图、是否已落地、产生的版本 ID 等字段（以实际 DTO 为准）。

**选择候选**

```json
{ "name": "颐和园", "lat": 39.999, "lng": 116.275, "durationMin": 150 }
```

### 4.4 替代方案

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/api/trips/{tripId}/alternatives` | 为某个活动找替代地点 |
| POST | `/api/trips/{tripId}/replace` | 应用替代地点 |

找替代请求：

```json
{
  "tripId": "trip-id",
  "activityId": "activity-id",
  "activityName": "故宫",
  "seq": 2,
  "city": "北京",
  "activityType": "scenic",
  "limit": 5,
  "budget": 200,
  "radiusKm": 5
}
```

### 4.5 封面

`GET /api/trips/covers?city=成都&limit=6`

返回封面候选 URL 列表，用于创建页/分享页。

---

## 5. 内部接口（仅服务间）

以下接口**不能经网关访问**（网关直接返回 404），只允许带内部令牌直连 `trip-service:8082`。

| 方法 | 路径 | 调用方 | 说明 |
|------|------|--------|------|
| GET | `/api/internal/trips/{tripId}` | worker | 行程上下文 |
| GET | `/api/internal/trips/{tripId}/versions/latest` | worker | 最新版本 |
| GET | `/api/internal/trips/{tripId}/versions/{versionId}` | worker | 指定版本 |
| POST | `/api/internal/trips/{tripId}/versions` | worker | 回写规划结果 |
| PATCH | `/api/internal/planning-tasks/{taskId}/status` | worker/plan | 更新任务状态 |

认证头：`X-Internal-Token: <GATEWAY_INTERNAL_TOKEN>` 或服务间专用令牌。

---

## 6. 规划与地图（plan-service）

### 6.1 解析预览

`POST /api/plan/parse-preview`

```json
{
  "rawInput": "周末去杭州，想去西湖和灵隐寺",
  "timeStart": "2026-12-12T09:00:00",
  "timeEnd": "2026-12-13T18:00:00",
  "transportMode": "mixed",
  "preferences": { }
}
```

**200**

```json
{
  "parsedInput": {
    "places": [ { "name": "西湖", "priority": "must", "type": "scenic" } ],
    "meals": [ { "type": "lunch", "preference": "杭帮菜" } ],
    "timeRange": { "start": "2026-12-12T09:00:00", "end": "2026-12-13T18:00:00" },
    "transportMode": "mixed",
    "preferences": {},
    "rawInput": "周末去杭州，想去西湖和灵隐寺"
  },
  "valid": true,
  "warning": null
}
```

> `/parse-preview` 返回的是 `ParsedInput` DTO，**不含** `city` / `avoid`；
> 城市与排除项由 `/api/agent/parse` 的 Map 结果提供。

### 6.2 任务进度

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/plan/tasks/{taskId}` | 单任务进度 |
| GET | `/api/plan/trips/{tripId}/tasks` | 行程全部任务 |

```json
{
  "taskId": "…",
  "tripId": "…",
  "versionId": "…",
  "taskType": "planning",
  "status": "running",
  "progress": 60,
  "stage": "solve",
  "message": "正在求解行程",
  "solverStats": { },
  "errorMessage": null,
  "resultVersionId": null,
  "startedAt": "2026-12-09T10:00:00",
  "completedAt": null,
  "createdAt": "2026-12-09T09:59:58",
  "retryCount": 0
}
```

`status`：`pending/running/completed/failed`；`stage`：
`parse_input/geocode/build_model/solve/route/persist`。

### 6.3 地理编码

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/api/plan/geocode` | 单个地理编码 |
| POST | `/api/plan/batch-geocode` | 批量 |
| POST | `/api/plan/reverse-geocode?lat=&lng=&source=` | 逆地理编码 |
| POST | `/api/plan/poi-search` | POI 关键词搜索 |

单个请求：

```json
{ "query": "西湖", "city": "杭州", "source": "amap" }
```

响应字段：`query`、`success`、`formattedAddress`、`lat`、`lng`、`location`（WKT）、
`province`、`city`、`district`、`poiType`、`confidence`、`source`、`errorMessage`。

批量请求：`{ "queries": ["西湖", "灵隐寺"], "city": "杭州", "source": "amap" }`
→ `data.results` 为数组。

POI 搜索：`{ "keyword": "咖啡", "city": "成都", "limit": 10 }` → 返回含坐标/地址/评分的列表。

### 6.4 地图工具

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/api/plan/map/route` | 起终点路线 |
| POST | `/api/plan/map/distance-matrix` | 多点距离矩阵 |

这两个接口主要供联调/工具调用，业务前端通常不直接使用。

---

## 7. Agent 能力（plan-service）

| 方法 | 路径 | 说明 | 预算/降级 |
|------|------|------|-----------|
| POST | `/api/agent/parse` | 自然语言 → 结构化地点/餐饮/城市/排除项 | LLM 单次；失败 `success=false` |
| POST | `/api/agent/plan` | 早期规划入口 | LLM |
| POST | `/api/agent/react-plan` | ReAct 工具循环 | 固定 `glm-4-flash`，180s |
| POST | `/api/agent/plan-itinerary` | 主规划：景点+餐饮+时间窗 → 逐日活动 | LLM 180s 单次；本地模板兜底 |
| POST | `/api/agent/clarify` | 模糊需求 → 候选 + 澄清问题 | 45s 单次；POI 候选兜底 |
| POST | `/api/agent/parse-edit-intent` | 改稿意图 | 15s；规则兜底 |
| POST | `/api/agent/chat` | 对话/问答/推荐 | 30s×2 + 工具 8s；规则兜底 |
| POST | `/api/agent/recommend-places` | 推荐真实候选地点 | 地图检索；内置地标兜底 |
| GET | `/api/agent/health` | Agent 自检 | — |
| GET | `/api/agent/mcp/status` | 高德 MCP 连通性/工具名 | 5s 连接 / 15s 请求 |
| GET | `/api/agent/observability` | 进程内指标快照 | 重启归零 |

### 7.1 解析

`POST /api/agent/parse`

```json
{
  "rawInput": "想 11 月去成都玩三天，喜欢熊猫和老街",
  "timeStart": "2026-11-20T09:00:00",
  "timeEnd": "2026-11-22T18:00:00",
  "transportMode": "mixed",
  "pace": "relaxed",
  "city": "成都"
}
```

**200** 返回解析 envelope（`data` 内含 `places` / `meals` / `city` / `avoid` 等）。

### 7.2 主规划

`POST /api/agent/plan-itinerary`

```json
{
  "rawInput": "成都三日游，喜欢熊猫和老街",
  "timeStart": "2026-11-20T09:00:00",
  "timeEnd": "2026-11-22T18:00:00",
  "city": "成都",
  "pace": "relaxed",
  "places": [ { "name": "成都大熊猫繁育研究基地", "priority": "must" } ],
  "meals": [ { "name": "陈麻婆豆腐", "meal": "lunch" } ],
  "distanceMatrix": "…",
  "variant": false,
  "excludePois": [],
  "basePlanSummary": null,
  "avoid": []
}
```

响应 `data` 含 `activities`（逐日活动）、`stats`、`planner` 等；无活动时返回
`PLAN_NO_ACTIVITIES`，由 `trip-service` 触发内联兜底。

### 7.3 澄清

`POST /api/agent/clarify`

```json
{
  "rawInput": "想去点有意思的地方",
  "city": "成都",
  "round": 1,
  "limit": 6,
  "selected": [],
  "answers": [],
  "exclude": []
}
```

**200**（HTTP 恒为 200，成败看 `success`）：

```json
{
  "success": true,
  "round": 1,
  "city": "成都",
  "summary": "已按「有意思」推荐城市地标",
  "slots": { "city": "成都" },
  "missingSlots": ["days"],
  "candidates": [
    { "name": "宽窄巷子", "lat": 30.66, "lng": 104.05, "reason": "城市地标" }
  ],
  "questions": [
    {
      "id": "days",
      "prompt": "打算玩几天？",
      "options": ["1 天", "2 天", "3 天"],
      "allowFreeText": true
    }
  ],
  "fallback": false,
  "notice": null
}
```

- `fallback=true` 表示 LLM 不可用但 POI 给了候选，前端应提示“推荐可能有限”。
- 澄清不生成行程；前端把选择并入 `rawInput` 后再创建。

### 7.4 改稿意图

`POST /api/agent/parse-edit-intent`

```json
{
  "rawInput": "把故宫换成颐和园",
  "city": "北京",
  "activities": [ { "name": "故宫", "seq": 2 } ],
  "history": [],
  "memories": [],
  "round": 1
}
```

**200**：`action` 为 `replace/remove/add/retime` 或 `null`；`null` 表示不是改稿，
由调用方转普通对话。解析失败不会抛 500，也不会写行程。

### 7.5 对话

`POST /api/agent/chat`

```json
{
  "message": "第二天下午有什么推荐？",
  "city": "成都",
  "activities": [ ],
  "history": [ { "role": "user", "content": "…" } ],
  "memories": [ ]
}
```

### 7.6 推荐地点

`POST /api/agent/recommend-places`

```json
{
  "city": "成都",
  "query": "安静的咖啡馆",
  "exclude": ["星巴克"],
  "limit": 5
}
```

响应含候选列表与 `source`（地图/内置兜底），便于前端标注来源。

### 7.7 MCP 状态与指标

`GET /api/agent/mcp/status`

```json
{
  "enabled": true,
  "connected": true,
  "endpointHost": "mcp.amap.com",
  "toolCount": 15,
  "tools": ["maps_geo", "maps_route", "…"],
  "lastError": null,
  "lastToolError": null
}
```

不返回任何密钥或完整 URL。

`GET /api/agent/observability`

返回澄清、MCP、工具调用的次数/成功率/耗时快照；进程重启归零，不依赖 Prometheus。

---

## 8. 通知（notification-service）

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/notifications?page=0&size=20` | 分页（`page` 从 0 开始） |
| GET | `/api/notifications/unread?limit=50` | 未读列表 |
| GET | `/api/notifications/unread-count` | 未读数 |
| PUT | `/api/notifications/read` | 批量已读，body 为 ID 数组 |
| PUT | `/api/notifications/{id}/read` | 单条已读 |
| PUT | `/api/notifications/read-all` | 全部已读 |
| DELETE | `/api/notifications/cleanup` | 清理旧通知（保留最近 100 条） |

通知对象：

```json
{
  "id": "uuid",
  "type": "COMPLETED",
  "title": "行程规划完成",
  "content": "成都三日游 已生成",
  "data": { "tripId": "…", "versionId": "…" },
  "read": false,
  "priority": "normal",
  "createdAt": "2026-12-09T10:00:00"
}
```

`type`：`PROGRESS` / `COMPLETED` / `FAILED` / `REPLAN_COMPLETED` / `REPLAN_FAILED` /
`SYSTEM` / `SHARE`。

`GET /unread-count` 返回 `{ "count": 3 }`。

> `/api/ws-test/**` 是联调辅助接口（progress/completed/failed/broadcast/sessions/kickout），
> 不属于业务契约，生产环境不应暴露给终端用户。

---

## 9. WebSocket

### 9.1 服务端实际端点

```
STOMP over SockJS: /ws/notify
```

握手鉴权：

- `?token=<JWT>`，或
- `Authorization: Bearer <JWT>`

服务端校验签名、`exp`、`sub`，并检查吊销名单。

订阅目的地（必须带 `/user` 前缀；裸 `/queue/**` 会被握手拦截器拒绝）：

| 目的地 | 内容 |
|--------|------|
| `/user/queue/progress` | 规划进度 `{taskId, tripId, percent, stage, message}` |
| `/user/queue/notification` | 完成/失败/系统通知 |

服务端配置：`enableSimpleBroker("/queue", "/topic")`、`setUserDestinationPrefix("/user")`、
`setApplicationDestinationPrefixes("/app")`。

### 9.2 前端现状（重要）

- `PlanningPage.vue` 先尝试**原生 WebSocket** `/ws/planning/{taskId}`；后端没有该 handler。
- 连接失败后自动降级为每 **2 秒**轮询 `GET /api/trips/{id}`（以及任务进度接口）。
- `sockjs-client` / `@stomp/stompjs` 已安装，但业务代码尚未订阅 STOMP。
- 因此当前可靠的实时性保障是轮询；STOMP 是服务端已就绪、前端待接入的能力。

---

## 10. 网关与健康检查

| 路径 | 说明 |
|------|------|
| `GET /actuator/health` | 各服务健康检查（公开） |
| `GET /actuator/info` | 需认证/管理权限（按服务配置） |
| `GET /api/internal/**` | 网关直接 404 |

各服务端口：

| 服务 | 地址 |
|------|------|
| gateway | `http://localhost:8086` |
| auth-service | `http://localhost:8081` |
| trip-service | `http://localhost:8082` |
| plan-service | `http://localhost:8083` |
| planning-worker | `http://localhost:8084` |
| notification-service | `http://localhost:8085` |

前端开发代理：Vite 将 `/api` 与 `/ws` 代理到 `http://localhost:8086`。

---

## 11. 前端超时与典型流程

### 11.1 超时预算（`frontend-new/src/api/timeouts.ts`）

| 场景 | 前端超时 | 后端预算 |
|------|----------|----------|
| 默认请求 | 30s | — |
| 快速解析/预览 | 15s | 解析单次 |
| 澄清 | 60s | 45s（单次） |
| 创建/规划 | 300s | LLM 180s（单次） |
| 对话 | 120s | 30s × 2 + 工具 8s |

原则：**前端超时 > 后端预算**，让后端有机会返回结构化错误或兜底结果。

### 11.2 创建行程

```
1. POST /api/auth/login                 → accessToken
2. POST /api/trips                      → 201 TripResponse（同步规划，返回时已 completed/failed）
3. GET  /api/trips/{id}/versions/{n}    → 渲染时间轴/地图
```

### 11.3 反馈重规划（异步）与主动重规划（同步）

```
# 异步：基于自然语言反馈创建新版本
1. POST /api/trips/{id}/versions        → 202 新版本(planning)
2. 轮询 GET /api/trips/{id}             → status=completed
3. GET  /api/trips/{id}/versions        → 对比/回滚

# 同步：重新规划 / 换版
1. POST /api/trips/{id}/plan            → 202，但请求阻塞至规划完成
2. GET  /api/trips/{id}/versions        → 查看新版本
```

### 11.4 分享

```
1. POST /api/trips/{id}/share           → shareUrl
2. 访客 GET /api/trips/shared/{token}   → 只读行程
3. 设密码时带 ?password= 或 X-Share-Password
```

---

## 12. TypeScript 类型参考

```ts
interface ApiResponse<T> {
  success: boolean
  data?: T
  error?: { code: string; message: string; details?: Record<string, unknown> }
  meta?: { page?: number; size?: number; total?: number; totalPages?: number; version?: number }
  requestId?: string
}

interface Trip {
  id: string
  userId: string
  title: string
  rawInput: string
  summary?: string
  parsedInput?: unknown
  timeStart: string
  timeEnd: string
  transportMode: 'walk' | 'transit' | 'drive' | 'bike' | 'mixed'
  pace: 'compact' | 'moderate' | 'relaxed'
  preferences?: Record<string, unknown>
  status: 'draft' | 'planning' | 'completed' | 'failed' | 'archived'
  currentVersionId?: string
  isPublic?: boolean
  shareToken?: string
  viewCount?: number
  city?: string
  activityCount?: number
  landmarks?: string[]
  authorName?: string
  latestVersion?: TripVersion
  createdAt: string
  updatedAt: string
}

interface TripVersion {
  id: string
  tripId: string
  versionNum: number
  parentVersionId?: string
  activities: Activity[]
  routes?: RouteInfo[]
  conflicts?: unknown[]
  stats?: Record<string, number>
  feedback?: string
  solverMeta?: unknown
  status: string
  createdAt: string
}

interface Activity {
  id?: string
  seq: number
  day?: number
  poiName: string
  activityType: string
  priority: string
  scheduledStart?: string
  scheduledEnd?: string
  durationMin: number
  travelDurationMin?: number
  travelDistanceKm?: number
  transportMode?: string
  status: string
  notes?: string
  poiCategory?: string
  poiAddress?: string
  lat?: number
  lng?: number
  rating?: number
  cost?: string
}

interface RouteInfo {
  from: string
  to: string
  mode: string
  distance?: number
  duration?: number
  distance_km?: number
  duration_min?: number
  polyline?: string
}

interface Notification {
  id: string
  type:
    | 'PROGRESS'
    | 'COMPLETED'
    | 'FAILED'
    | 'REPLAN_COMPLETED'
    | 'REPLAN_FAILED'
    | 'SYSTEM'
    | 'SHARE'
  title: string
  content: string
  data?: Record<string, unknown>
  read: boolean
  priority: 'low' | 'normal' | 'high' | 'urgent'
  createdAt: string
}
```

---

## 13. 已废弃/未实现的接口说法

以下内容在旧文档中出现过，但**当前代码不存在**，请勿再按旧契约调用：

| 旧说法 | 现状 |
|--------|------|
| 基础地址 `http://localhost:8080` | 网关实际端口 **8086** |
| 顶层 `code` / `message` / `timestamp` | 实际为 `success` / `data` / `error` / `meta` |
| `/api/plans/**` | 实际为 `/api/plan/**` 与 `/api/agent/**` |
| 独立 `geo-service` / `Solver Engine` | 未实现；地图在 plan-service，求解在 worker 进程内 |
| Socket.io 实时推送 | 服务端是 STOMP/SockJS `/ws/notify`；前端未接入，降级轮询 |
| 创建行程“提交即返回 taskId” | 实际同步规划，成功后才返回 201 |
| OR-Tools CP-SAT 精确求解 | `CpSatSolver` 占位，实际 `HeuristicSolver` |
