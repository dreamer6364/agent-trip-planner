# ISSUE-045 · 高德路线/地理编码解析在异常响应下 NPE，且 GeocodeCacheRepository 存在 ${} 注入点

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-045 |
| 优先级 | **P2** |
| 模块 | plan-service |
| 类型 | 健壮性-安全 |
| 状态 | **CLOSED**（已修复并验证） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复日期 | 2026-10-14 |
| 修复版本 | **1.38.45** |
| 修复提交 | 见 `git log --grep ISSUE-045` |

## 位置

- `plan-service/.../service/RouteService.java`（`parseAmapRouteResponse` / `parseAmapTransitResponse`）
- `plan-service/.../service/GeocodeService.java`（高德/百度各两个解析方法）
- `plan-service/.../repository/GeocodeCacheRepository.java:26`

## 问题描述

1) `parseAmapRouteResponse` 在 `response == null` 分支里仍调用 `response.get("info")` 造成 NPE；
`route` 可能为 null 时直接 `route.get("paths")`、`paths.get(0)` 未判空；
2) `GeocodeService` 对 null `location` 做 `split` 与 `coords[1]` 越界；
3) `GeocodeCacheRepository.findByHashes` 用 `${hashes}` 文本替换（同文件 `findByHash` 用的是 `#{}`）。

## 代码证据（修复前）

```java
// RouteService.java:246-258
if (response == null || !"1".equals(String.valueOf(response.get("status")))) {
    return ... .errorMessage("高德返回错误: " + response.get("info"));   // NPE
}
Map route = (Map) response.get("route");
List paths = (List) route.get("paths");      // route/paths 均未判空
Map path = paths.get(0);

// GeocodeCacheRepository.java:26
@Select("SELECT * FROM geocode_cache WHERE query_hash IN (${hashes}) AND source = #{source}")
```

## 影响

错误信息变成 NPE 文案掩盖真实失败原因（虽被外层 catch 兜住降级）；
`GeocodeCacheRepository` 一旦接上批量地理编码即成为真实注入点。

**最要命的是可观测性**：这些异常都被外层 `catch (Exception)` 兜成
`log.error("高德骑行规划失败: {}", e.getMessage())`，而 NPE 的 `getMessage()` 常常是 null，
日志里只剩"高德骑行规划失败: null" —— 真正的原因（限流、`INVALID_USER_KEY`、
响应结构变化）被彻底盖掉，线上排查拿不到任何有效信息。

## 修复方案

### 1) RouteService 两个解析方法

- 空响应 / `status != 1` 分支**拆开**：空响应给"高德返回为空响应"，错误分支用
  `getOrDefault("info", "UNKNOWN_ERROR")` —— 原来是 `null`，保住了高德的真实错误原因；
- `route` / `paths` / 首条路径逐层判空；失败响应统一走新增的 `routeFailure(mode, message)`。

### 2) GeocodeService 四个解析方法

高德/百度地理编码 + 高德/百度逆地理编码，统一加判空与格式校验：
响应为 null、`geocodes` 为空、`location` 缺失 / 只有一个坐标 / 非数字、
`result` / `location` / `regeocode` 缺失等，一律转成明确的失败原因。
新增两个安全取值辅助：`splitLngLat()`（缺失或不足两位返回 null）、
`toDoubleOrNull()`（解析不了返回 null）。

### 3) GeocodeCacheRepository.findByHashes

`WHERE query_hash IN (${hashes})` 改为 `<foreach>` + `#{}`，入参从 `String`
收紧为 `List<String>` —— 原来是让调用方自己拼好 `'a','b'` 这种带引号的字符串，
正是注入的温床。空列表退化成 `1 = 0`，不再生成语法非法的 `IN ()`。

### 4) 六个解析方法从 private 改为包级可见

这些分支只在外部 API 返回脏数据时才走到，靠 mock WebClient 走公开入口很难稳定覆盖，
直接调用才能形成可靠守卫。

## 附带修掉的缺陷（issue 原文未提，写守卫时暴露）

`GeocodeResponse.of(...)` 有 **11 参（带 location）** 与 **10 参（不带 location）** 两个重载。
百度地理编码与两个逆地理编码的调用少传了参数，匹配上 10 参重载：

| 调用点 | 后果 |
|--------|------|
| `parseAmapRegeocodeResponse` | 多传的空 `""` 被当成 province → **省/市/区整体错位一位**：province 永远空串、city 收到省、district 收到市、区被塞进 poiType 后丢失 |
| `parseBaiduRegeocodeResponse` | 同上 |
| `parseBaiduGeocodeResponse` | WKT 被当成 province，省市同样错位；且 `lat`/`lng` 是反着传的 → **经纬度颠倒** |

反向验证实测：`expected: <39.909> but was: <116.397>`（经纬度颠倒）、
`expected: <浙江省> but was: <>`（province 错位）。

## 守卫测试

| 测试 | 项数 | 说明 |
|------|------|------|
| `AmapResponseParseRobustnessTest` | **34** | 直接调用解析方法，覆盖空响应、`status != 1` 有/无 info、字段缺失、坐标格式非法、正常解析保序（高德 `location` 是 `lng,lat`）、以及"省市区不得错位 / 经纬度不得颠倒"的回归断言 |
| `GeocodeCacheRepositorySqlTest` | **9** | 不是扫源码文本，而是让 MyBatis 真正解析 `@Select`、用带注入载荷的参数生成 `BoundSql`，断言载荷出现在**绑定参数**（`__frch_hash_*`）里而不是 SQL 文本里 |

## 验证

- 修复后：**43/43 全绿**（34 + 9）。
- **反向验证**：三个源文件还原到 HEAD（保留方法可见性以便编译）后 **43 项变红 36 项**：
  - SQL 9 项中 **8 项红**，实测生成
    `SELECT * FROM geocode_cache WHERE query_hash IN ([x') OR 1=1 -- , normal-hash]) AND source = ?`
    —— 注入载荷被原样拼进 SQL，注入点坐实；
  - 解析 34 项中 **28 项红**：12 处 NPE、`ArrayIndexOutOfBounds: Index 1 out of bounds for
    length 1`、`NumberFormatException: For input string: "def"`、
    `ClassCastException: String cannot be cast to Number`，外加经纬度颠倒与省市区错位。
