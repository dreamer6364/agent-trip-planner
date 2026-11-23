# init-sql 目录说明

MySQL 容器把整个目录挂到 `/docker-entrypoint-initdb.d`，但**只执行这一层的
`*.sql`**（镜像用 `/docker-entrypoint-initdb.d/*` 遍历并按扩展名分派，子目录因为
扩展名是目录名而被忽略）。利用这一点把「建库必备」与「演示数据」分开：

| 文件 | 是否自动执行 | 作用 |
|------|--------------|------|
| `01_schema.sql` | ✅ 自动 | 建库 DDL |
| `02_indexes.sql` | ✅ 自动 | 索引与约束 |
| `04_migration_20260926.sql` | ✅ 自动 | 存量漂移收敛（幂等） |
| `manual/03_test_data.sql` | ❌ 手动 | 演示账号 / POI / 示例行程 |

`03` 的编号保留原样是为了维持「01 → 02 → 03 → 04」的阅读顺序：**必须先跑完
01/02/04 建好结构，再手工灌演示数据**。

## 加载演示数据

```bash
# 本机 / 已有库
mysql -uroot -p trip_planner < init-sql/manual/03_test_data.sql

# Docker 起来的一次性库
docker compose exec -T mysql mysql -uroot -p"$MYSQL_ROOT_PASSWORD" trip_planner \
  < init-sql/manual/03_test_data.sql
```

脚本整体幂等（`INSERT IGNORE`），重复执行不会产生重复行。

## 演示账号

**仅限本地开发/联调，任何共享或生产环境都不要加载本文件。**

| 邮箱 | 口令 | 说明 |
|------|------|------|
| `admin@tripplanner.com` | `Test@123` | `{"theme": "dark"}` |
| `test@tripplanner.com` | `Test@123` | 带完整 `user_preferences` |
| `demo@tripplanner.com` | `Test@123` | 无障碍偏好示例 |

`password_hash` 是 BCrypt(rounds=10) 真值、三个账号各自独立加盐；口令明文不写进
SQL 文件本身，只写在这里和守卫测试里。`auth-service` 的
`DemoAccountPasswordTest` 会用 `BCryptPasswordEncoder.matches()` 逐个校验，
哈希一旦被改回占位串/被复制成同一个，测试立即变红。

重新生成哈希（改口令时用）：

```bash
java -cp "<spring-security-crypto.jar>;<spring-jcl.jar>" \
  scripts/demo-password-hash.java "新口令"
```

## 自检

```bash
./scripts/verify-init-sql.sh     # 全新环境回放 + 幂等复跑 + 存量漂移收敛
```

## 与 Flyway 的关系（v1.58.0）

本目录仍是「脚本来源」和 `init-sql-check.yml` 的输入；自 1.58.0 起，应用启动时的
版本化迁移由 **trip-service** 独占执行，脚本位于
`trip-service/src/main/resources/db/migration/`：

| init-sql 脚本 | Flyway 迁移 |
|---------------|-------------|
| `01_schema.sql` | `V1__schema.sql` |
| `02_indexes.sql` | `V2__indexes.sql` |
| `04_migration_20260926.sql` | `V3__migration_20260926.sql` |
| `05_migration_20261016.sql` | `V4__migration_20261016.sql` |
| `06_migration_20261022.sql` | `V5__migration_20261022.sql` |

新增迁移时两边必须同步，并递增 Flyway 版本号。存量库通过
`baseline-on-migrate=true` + `baseline-version=5` 只登记历史、不重放 V1~V5。
