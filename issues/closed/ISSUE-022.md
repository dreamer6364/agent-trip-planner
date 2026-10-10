# ISSUE-022 · 分页 size 无上限且 offset 存在整数溢出，免登录接口可触发 OOM

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-022 |
| 优先级 | **P1** |
| 模块 | trip-service |
| 类型 | 安全-可用性 |
| 状态 | **CLOSED**（已修复并验证） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复版本 | **1.38.22** |
| 修复日期 | 2026-10-10 |
| 提交 | ISSUE-022 修复（分页参数统一收口到 PageGuard） |
| 复核签字 | 测试（2026-10-10） |

## 位置

trip-service/.../service/TripService.java:290-293、758-761；trip-service/.../service/TripVersionService.java:215-217；trip-service/.../config/SecurityConfig.java:29

## 问题描述

safeSize 只有下界 Math.max(1, size)，没有上界；offset = (page-1)*size 为 int 运算可溢出为负数，导致 SQL LIMIT 负数语法错误。size 极大时把整表拉进内存（每条还要走 N+1 的 enrichListMeta）。/api/trips/public 是 permitAll，无需登录即可触发。

## 代码证据

```
TripService.java:290-293
  int safePage = Math.max(1, page);
  int safeSize = Math.max(1, size);        // ← 无上界
  int offset = (safePage - 1) * safeSize;  // ← 可溢出
SecurityConfig.java:29  /api/trips/public permitAll
```

## 影响

未登录攻击者用 size=100000 打 /api/trips/public 可把整表拉进内存导致 OOM；size=2147483647&page=2 造成 SQL 语法错误 500。

## 复现 / 触发条件

GET /api/trips/public?size=2147483647&page=2（无需登录）

## 修复建议

1) 统一改为 Math.min(100, Math.max(1, size))；
2) offset 用 long 计算并做范围校验，超限返回 400；
3) 抽一个公共分页参数校验工具类，listTrips / listPublicTrips / getVersionHistory 共用。

---

## 修复记录（2026-10-10，v1.38.22）

按建议 3 抽了 `com.tripplanner.trip.util.PageGuard`（含 `PageSpec(int page, int size, int offset)` 记录），
三处列表共用：

- `size` 钳到 `[1, 100]`（`MAX_PAGE_SIZE`）：超限静默收敛到上限，不影响正常调用方，
  但彻底堵死"一次请求把整表拉进内存"
- `page` 钳到 `[1, …]`；`offset` 改为 **long 运算**（`(long)(safePage-1) * safeSize`），
  再对 `MAX_OFFSET = 1_000_000` 做上界校验，超限抛 `BizException.validationError(..., 400)`
  并带上 scene/page/size/offset/maxOffset 的 details 便于排障
- 接入点：`TripService.listTrips`、`TripService.listPublicTrips`（**permitAll，唯一免登录可达**）、
  `TripVersionService.getVersionHistory`

### 验证证据

| 项 | 修复前 | 修复后 |
|---|---|---|
| `PageGuardTest`（7 例） | 不存在 | 7/7（size 钳位、page 钳位、MAX_INT 不溢出、边界 offset 放行、超限 400 且 httpStatus=400） |
| `TripServicePublicListPageGuardTest`（5 例） | 5 例失败：Mockito 捕获到实际入参 **`findPublicTrips(-2, 2147483647)`**；`searchPublicTrips(杭州, 0, 100000)` 未被收敛；超深翻页不抛任何异常 | 5/5 |
| `TripVersionServicePageGuardTest`（4 例） | 3 例失败：实际入参 **`findByTripId(trip, -2, 2147483647)`**；超限不抛异常 | 4/4 |
| HTTP 冒烟（trip-service 8082，免登录路径） | `page=3&size=2147483647` → `LIMIT -2` 语法错误 / 服务被打垮 | `200`，响应 `"size":100`（size 已被收敛）；`page=2000000&size=100` → **`400 VALIDATION_ERROR`**（details 含 scene/offset/maxOffset）；`size=100000`、`page=-5&size=0` 均 200 且被钳到安全区间 |
| 回归 | — | trip-service **138/138**（原 122 + 新增 16）；全仓库 `test-compile` BUILD SUCCESS |

> 冒烟小记：本机 `nohup java -jar &` 起的进程会随 bash 工具调用结束被回收，
> 多个 curl 必须放在**同一次调用**里；且不加 `-Xmx` 时超大 size 请求会让 JVM 被系统杀掉
> （加 `-Xmx512m` 后稳定）。启动还需要显式 `-Dserver.port`（本机 SERVER_PORT=51095）
> 与 `-DMYSQL_HOST=127.0.0.1 -DMYSQL_PASSWORD=…`（默认 localhost + 空密码会被拒）。
