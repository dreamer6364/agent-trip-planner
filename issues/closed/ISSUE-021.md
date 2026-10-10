# ISSUE-021 · listTrips 的 status 过滤在分页之后做内存过滤，分页错乱且总数错误

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-021 |
| 优先级 | **P1** |
| 模块 | trip-service |
| 类型 | 功能-正确性 |
| 状态 | **CLOSED**（已修复并验证） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复版本 | **1.38.21** |
| 修复日期 | 2026-10-10 |
| 提交 | ISSUE-021 修复（status 过滤下沉 SQL，items 与 total 同源） |
| 复核签字 | 测试（2026-10-10） |

## 位置

trip-service/.../service/TripService.java:298-312

## 问题描述

SQL 层已 LIMIT offset,size，过滤只对当前页生效；且 total 被改写成本页过滤后的条数，与不带 status 时的全量总数语义不一致。源码注释自己都写了『数据量大时建议 SQL 过滤』。

## 代码证据

```
TripService.java:298-312
  trips = tripRepository.findByUserId(userId, offset, size);   // 先 LIMIT
  total = tripRepository.countByUserId(userId);
  if (status != null && !"all".equalsIgnoreCase(status)) {
      trips = trips.stream().filter(t -> status.equals(t.getStatus())).toList();
      total = trips.size();     // ← 改成『本页过滤后条数』
  }
```

## 影响

100 条行程（90 draft + 10 completed）查 status=completed&page=1&size=20：前 20 条里若只有 2 条 completed，本页只返回 2 条、total=2、totalPages=1，后续 8 条永久不可达。

## 复现 / 触发条件

造 100 条行程（大量 draft），请求 GET /api/trips?status=completed&page=1&size=20

## 修复建议

1) 把 status 条件下沉到 SQL（findByUserId 增加 status 参数，countByUserId 同步）；
2) 删除内存过滤与 total 改写；
3) listPublicTrips 若有同类问题一并修复。

---

## 修复记录（2026-10-10，v1.38.21）

1. **TripRepository**：删掉 `findByUserId` / `countByUserId` / `searchByKeyword` /
   `countSearchByKeyword`（全仓唯一调用方就是 `listTrips`），换成两个带过滤参数的动态
   SQL 方法 —— `searchTrips(userId, keyword, status, offset, size)` 与
   `countTrips(userId, keyword, status)`，`<if>` 谓词完全一致，保证 **items 与 total 同源**：

   ```sql
   WHERE user_id = #{userId} AND status NOT IN ('deleted', 'archived')
   <if test="status != null and status != ''">AND status = #{status}</if>
   <if test="keyword != null and keyword != ''">AND (title LIKE … OR raw_input LIKE …)</if>
   ORDER BY created_at DESC LIMIT #{offset}, #{size}
   ```

2. **TripService.listTrips**：删掉内存 stream 过滤与 `total = trips.size()` 改写，
   改为一次性 `searchTrips` + `countTrips`；新增 `normalizeStatusFilter`
   （null / 空白 / `all` 一律转 null，其余去空白），不再让空状态参与等值比较。

3. **listPublicTrips 无同类问题**：它的 `status = 'completed'` 原本就写在 SQL 里，
   keyword 也走 `searchPublicTrips` 的同一组谓词，没有内存过滤 —— 已核对，不改。

### 验证证据

| 项 | 修复前 | 修复后 |
|---|---|---|
| `TripServiceListTripsStatusTest`（6 例，Mockito） | 临时版前置用例失败：`expected: <2> but was: <1>`（SQL 已过滤的行被内存又滤掉一次） | 6/6 通过（含 status 不再二次过滤、total 取自 count、totalPages 正确、`all`/空白/trim/keyword 组合下传） |
| `TripRepositoryStatusFilterSqlTest`（5 例，BoundSql） | 不存在 | 5/5 通过：status 谓词进 SQL、status 为空则跳过、keyword+status 同时生效、count 与 search 谓词一致且无 LIMIT |
| MySQL 真实语义（临时库 `tp_iss021`，100 行 = 20 completed + 80 draft） | `LIMIT 0,20` 后内存过滤只剩 **4** 行，且 total 被写成 4 → 另 16 条 completed 永久不可达 | `countTrips(...)=20`、`LIMIT 0,20` 返回 20 行、`LIMIT 20,20` 返回 0 行；keyword+status 组合 count=20、取 10 行；无 status → 100 |
| 回归 | — | trip-service 122/122（原 111 + 新增 11）；全仓库 `test-compile` BUILD SUCCESS（确认被删的四个旧方法无残留调用） |
