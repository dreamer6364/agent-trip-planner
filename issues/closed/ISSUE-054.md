# ISSUE-054 · 软删除配置与实现不一致，索引脚本不可重入且存在重复索引

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-054 |
| 优先级 | **P2** |
| 模块 | init-sql / 配置 |
| 类型 | 数据-一致性 |
| 状态 | **CLOSED**（已修复 · v1.38.54 · 2026-10-14） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复人 | 开发 |
| 复核 | 测试（守卫 9 项全绿 + 真机实跑 + 两级反向验证） |

## 位置（原）

`auth-service/src/main/resources/application.yml:53-55`；
`trip-service/src/main/resources/application.yml:65-67`；
`init-sql/01_schema.sql:18、27、48、54`；`init-sql/02_indexes.sql:13-47`

## 问题描述（原始）

1) 全局配置 `logic-delete-field: deleted`，但全库 9 张表无任何 `deleted` 列（软删除
实际靠 `users.status='deleted'`、`trips.status='archived'`）；
2) `02_indexes.sql` 的 `CREATE INDEX` 均未加 `IF NOT EXISTS`，重复执行报 ERROR 1061；
3) `email` UNIQUE 与 `idx_email`、`share_token` UNIQUE 与 `idx_share_token` 重复建索引；
4) `trips.current_version_id` / `activities.poi_id` / `audit_logs.user_id` 无外键约束。

## 根因分析

### 死配置最危险：MyBatis-Plus 的全局逻辑删除只对"实体真有该字段"的表生效

全项目**没有一个实体声明 `deleted` 字段，也没有 `@TableLogic`**。
`db-config.logic-delete-field: deleted` 因此从头到尾没起过任何作用 —— 但每个读配置的
人都会以为 `deleteById()` 是逻辑删除，实际每一行都被物理删掉。它是
"看起来在保护数据、实际什么也没做"的典型：**不报错、不告警、只在真正需要回滚时才暴雷**。

### UNIQUE 约束本身就是一个索引

MySQL 建 UNIQUE 约束时会自动建一棵 B+Tree。再建一个同列同序的普通索引是纯浪费：
每次写入多维护一棵树，且优化器在两个等价索引之间随机挑，执行计划不稳定。

### 外键缺失是静默的

没有约束时，版本被删后 `trips.current_version_id` 仍指向不存在的版本 —— 详情页
取不到活动却也不报错，只有看到空页面才发现。

### 第 2 点复查结论：已由 ISSUE-012 修好

现在整份 `02_indexes.sql` 走 `tp_create_index_if_absent` +
`information_schema.STATISTICS` 守卫，无任何裸 `CREATE INDEX`。本次未做新改动，
只补了防回退的守卫断言。

## 影响

删除语义不可预期（配置说逻辑删除、实际物理删除）；重复索引浪费写放大与空间；
缺外键会产生孤儿 `current_version_id`。

## 修复方案

1. **软删除**：删掉两处 `logic-delete-*` 配置，原地注释说明软删除由 status 列实现，
   并写明"将来若要改回 MP 逻辑删除，必须先给所有表补 `deleted` 列"。
2. **重复索引**：`01_schema.sql` 移除 `users.idx_email` 与 `trips.idx_share_token`；
   `04_migration` 新增 `tp_drop_index_if_exists` 把存量库一起收敛。
3. **外键**：`04_migration` 新增 `tp_add_fk_if_absent`，补
   `fk_trips_current_version`（`trips.current_version_id → trip_versions(id)`）与
   `fk_audit_user`（`audit_logs.user_id → users(id)`），**均为 ON DELETE SET NULL** ——
   `trip_versions` 走 `fk_version_trip ON DELETE CASCADE`，删行程会级联删掉它的所有
   版本，RESTRICT 会让"删除行程"这个最基础的操作直接失败。
   加约束前先清孤儿行（否则存量库 ERROR 1452 中断迁移，且之前的步骤已提交）。
4. **有意豁免**：`activities.poi_id` 不建外键，理由写进 `01_schema.sql` ——
   `pois` 是**缓存表**，POI 行可能尚未缓存、也可能被定期清理，而 activities 已冗余
   保存 `poi_name` / `poi_address` / `poi_location`，查询从不 JOIN。加外键会让
   任何一条未缓存 POI 的活动在落库时 ERROR 1452，风险远大于收益。

## 验证

新增 `common-module/src/test/java/com/tripplanner/common/schema/SchemaIndexAndDeletePolicyTest.java`
（9 项，全绿）：

| 类别 | 断言 |
|---|---|
| 软删除 | 配置与 `deleted` 列**同真同假**（配了就要求全表都有，反之全库都不许有） |
| 软删除 | 必须真的有按 status 过滤的代码（配置删掉后要有落地的替代） |
| 索引 | 普通 INDEX 不得与 UNIQUE（含**列级** UNIQUE）的列组重复 |
| 索引 | `users.idx_email` / `trips.idx_share_token` 不得复活 |
| 脚本 | 02 不得有裸 `CREATE INDEX`，且守卫式调用 ≥ 6 处 |
| 外键 | 两个外键存在且带 `ON DELETE SET NULL` |
| 外键 | 加约束前必须先清孤儿行 |
| 脚本 | 裸 `ALTER TABLE … ADD CONSTRAINT` / `DROP INDEX` 一律禁止 |
| 豁免 | `poi_id` 不建外键必须写明理由（显式豁免而非遗漏） |

**真机实跑**（本机 MySQL，非静态断言）：

- `scripts/verify-init-sql.sh` 通过：全新环境回放 + 幂等复跑 + 存量漂移收敛，
  收敛结果 `11/2/7/3/30.244752,120.153576`；
- 临时库 `information_schema.KEY_COLUMN_USAGE`：
  `audit_logs.user_id -> users.id`、`trips.current_version_id -> trip_versions.id` 已生效；
  `users` 只剩 `email`(UNIQUE) / `idx_status` / `PRIMARY`，`trips` 只剩 `share_token`(UNIQUE)
  等 —— 两个重复索引确实消失；
- 行为验证：
  - 插入 `current_version_id='no-such-version'` 的行程 → **ERROR 1452**
    （`fk_trips_current_version`，修复前静默接受）；
  - 删掉被引用的版本 → `trips.current_version_id` 自动变 NULL（不再留孤儿指针）。

**反向验证 A**（四个文件还原 HEAD：`01_schema.sql` + `04_migration_20260926.sql` +
两个 `application.yml`）→ **红 6 项**，取证：

```
这些文件配了 logic-delete-field，但只有 0/11 张表有 deleted 列 ——
    全局逻辑删除只对「实体真有该字段」的表生效，其余表仍是物理删除
与 UNIQUE 约束重复的索引（每次写入多维护一棵 B+Tree，优化器还会随机挑）：
    [trips.idx_share_token 与 UNIQUE (share_token;) 重复, users.idx_email 与 UNIQUE (email;) 重复]
users 又建了与 email UNIQUE 重复的 idx_email
04_migration 应补上 trips.current_version_id → trip_versions(id) 的外键
未找到对 trips.current_version_id 的孤儿清理 —— ADD CONSTRAINT 就 ERROR 1452，
    且之前的步骤已提交、库停在一半
poi_id 不建外键必须写明理由
```

**反向验证 B**（三种语义退化分别跑）：

| 退化 | 红 | 取证 |
|---|---|---|
| `ON DELETE SET NULL` → `RESTRICT` | 1 | `外键必须是 ON DELETE SET NULL：删行程会级联删掉它的所有版本，RESTRICT 会让「删除行程」直接失败` |
| 删掉孤儿清理整段 | 1 | `未找到对 trips.current_version_id 的孤儿清理` |
| `users` 加回 `idx_email` | 2 | `users.idx_email 与 UNIQUE (email;) 重复` / `users 又建了与 email UNIQUE 重复的 idx_email` |

恢复后 9/9 全绿；全仓 `mvn -B clean test` 通过。

## 复核结论

四类缺陷都不报错，靠人眼复查很难稳定守住；现在它们各自有一条可执行的断言，且
两条（重复索引、外键）还做了真机实跑与行为验证。两级反向验证均能复现修复前的失效
模式。**同意关闭。**

## 遗留

- `activities.poi_id` 仍无外键 —— 有意豁免，理由已写入 DDL 注释，并由守卫强制
  "豁免必须写明理由"，避免它退化成"忘了加"。
- 索引可重入那条（02 脚本）本次复查为"已修"，只补了防回退守卫。
