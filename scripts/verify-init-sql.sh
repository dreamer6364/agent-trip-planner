#!/usr/bin/env bash
# ==========================================================
# init-sql 全新环境初始化验证脚本（ISSUE-012）
#
# 目的：init-sql/*.sql 挂在 docker-entrypoint-initdb.d 下，全新 volume
#       会按 01 -> 02 -> 03 -> 04 顺序跑一遍。历史上 04 与 01 直接冲突
#       （ERROR 1060 Duplicate column name），脚本从未被真正验证过。
#       本脚本在**一次性临时库**上完整回放整个目录，任一步报错即失败退出，
#       用于本地自检与 CI 门禁。
#
# 用法：
#   ./scripts/verify-init-sql.sh                 # 用本机 mysql 客户端 + .env 凭据
#   MYSQL_HOST=127.0.0.1 MYSQL_PORT=3306 \
#   MYSQL_ROOT_PASSWORD=xxx ./scripts/verify-init-sql.sh
#   USE_DOCKER=1 ./scripts/verify-init-sql.sh    # 走 docker compose 里的 mysql 容器
#
# 三段检查：
#   1) 全新环境：在一次性临时库上按 01 -> 02 -> 04 完整回放（即 docker 自动执行的
#      那一层；03 演示数据在 manual/ 子目录，不参与自动初始化，见 init-sql/README.md）
#   2) 幂等性：同一套脚本再跑一遍，必须同样成功
#   3) 存量漂移（ISSUE-037）：在另一个临时库上人为制造「缺表 / 缺 version 列 /
#      poi_location 是 POINT 且已有数据」的线上漂移态，再跑 04 migration，
#      断言它被收敛回来且 ST_AsText() 保住了既有坐标
#
# 依赖：mysql 客户端（或 USE_DOCKER=1 时的 docker compose）
# ==========================================================
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
INIT_DIR="$ROOT/init-sql"
# 注意：不能用 mktemp -d —— 在 Git Bash 下它会返回 `C:\...\Temp/tmp.XXX` 这种
# 带盘符前缀的路径，清理时会被安全策略拦下，导致脚本明明跑通却退出非 0（CI 误判）。
# 这里直接用 POSIX 形态的 /tmp 路径。
TMP_DIR="/tmp/trip_planner_initcheck_$$"
mkdir -p "$TMP_DIR"
# 清理失败不能改变脚本自身的退出码
trap 'rm -rf "$TMP_DIR" 2>/dev/null || true' EXIT

# ---- 读取 .env（不覆盖已导出的环境变量）
if [[ -f "$ROOT/.env" ]]; then
  while IFS= read -r line || [[ -n "$line" ]]; do
    line="${line%$'\r'}"
    line="${line#$'\xef\xbb\xbf'}"   # 去 BOM
    [[ -z "$line" || "$line" =~ ^[[:space:]]*# ]] && continue
    [[ "$line" != *=* ]] && continue
    key="${line%%=*}"
    val="${line#*=}"
    key="$(echo "$key" | tr -d '[:space:]')"
    [[ "$key" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]] || continue
        if [[ -z "${!key:-}" ]]; then
      export "$key=$val"
    fi
  done < "$ROOT/.env"
fi

MYSQL_HOST="${MYSQL_HOST:-127.0.0.1}"
MYSQL_PORT="${MYSQL_PORT:-3306}"
MYSQL_ROOT_PASSWORD="${MYSQL_ROOT_PASSWORD:-}"
VERIFY_DB="${VERIFY_DB:-trip_planner_initcheck}"
DRIFT_DB="${DRIFT_DB:-${VERIFY_DB}_drift}"
USE_DOCKER="${USE_DOCKER:-0}"

run_sql_file() {
  local file="$1"
  if [[ "$USE_DOCKER" == "1" ]]; then
    docker compose -f "$ROOT/docker-compose.yml" exec -T mysql \
      mysql --default-character-set=utf8mb4 -uroot -p"$MYSQL_ROOT_PASSWORD" < "$file"
  else
    mysql --default-character-set=utf8mb4 \
      -h "$MYSQL_HOST" -P "$MYSQL_PORT" -uroot -p"$MYSQL_ROOT_PASSWORD" < "$file"
  fi
}

run_sql() {
  local sql="$1"; shift
  if [[ "$USE_DOCKER" == "1" ]]; then
    docker compose -f "$ROOT/docker-compose.yml" exec -T mysql \
      mysql --default-character-set=utf8mb4 -uroot -p"$MYSQL_ROOT_PASSWORD" "$@" -e "$sql"
  else
    mysql --default-character-set=utf8mb4 \
      -h "$MYSQL_HOST" -P "$MYSQL_PORT" -uroot -p"$MYSQL_ROOT_PASSWORD" "$@" -e "$sql"
  fi
}

if [[ "$USE_DOCKER" != "1" ]] && ! command -v mysql >/dev/null 2>&1; then
  echo "ERROR: 未找到 mysql 客户端，请安装后重试，或设置 USE_DOCKER=1 走容器执行。" >&2
  exit 2
fi

mapfile -t SQL_FILES < <(find "$INIT_DIR" -maxdepth 1 -name '*.sql' -type f | sort)
if [[ ${#SQL_FILES[@]} -eq 0 ]]; then
  echo "ERROR: $INIT_DIR 下没有 .sql 文件" >&2
  exit 2
fi

# ---- 静态契约：每张 CREATE TABLE 都必须显式声明 COLLATE=utf8mb4_0900_ai_ci
#
# 起因（v1.41.0）：05 迁移里的新表写成了 utf8mb4_unicode_ci，与库里其它表不一致，
# 于是「清孤儿行的 NOT IN 比较」抛 ERROR 1267 Illegal mix of collations，
# 外键也一并加不上。更隐蔽的是：把 COLLATE 整段省略同样会出事 —— 那样新表会继承
# **数据库默认**排序规则，而库默认随部署环境而变（本机是 unicode_ci，docker 里是
# 0900_ai_ci），问题只在"某个特定环境"才暴露。
# 所以这里按文件逐个比对：出现了 CREATE TABLE 就必须出现那条 COLLATE 声明。
# 只做静态文本比对是不够的（写错成别的排序规则要靠下面真跑一遍才抓得到），两条互补。
echo "==> 静态契约：CREATE TABLE 必须显式声明排序规则"
COLLATION_VIOLATIONS=0
for src in "${SQL_FILES[@]}"; do
  name="$(basename "$src")"
  # 剥掉 -- 行注释后再统计，避免注释里举例的 CREATE TABLE 被算进去
  stripped="$(sed 's/--.*$//' "$src")"
  create_count="$(printf '%s\n' "$stripped" | grep -c 'CREATE TABLE' || true)"
  collate_count="$(printf '%s\n' "$stripped" | grep -c 'COLLATE=utf8mb4_0900_ai_ci' || true)"
  if [[ "$create_count" -ne "$collate_count" ]]; then
    echo "ERROR: $name 有 $create_count 处 CREATE TABLE，却只有 $collate_count 处 COLLATE=utf8mb4_0900_ai_ci。" >&2
    echo "       建表必须显式声明排序规则，否则会继承库默认、与既有表不一致（ERROR 1267）。" >&2
    COLLATION_VIOLATIONS=1
  fi
done
if [[ "$COLLATION_VIOLATIONS" -ne 0 ]]; then
  echo "ERROR: 排序规则静态契约未通过。" >&2
  exit 1
fi

echo "==> 丢弃并重建临时库 \`$VERIFY_DB\`"
run_sql "DROP DATABASE IF EXISTS \`$VERIFY_DB\`; CREATE DATABASE \`$VERIFY_DB\` DEFAULT CHARACTER SET utf8mb4 DEFAULT COLLATE utf8mb4_0900_ai_ci;"

FAILED=0
for src in "${SQL_FILES[@]}"; do
  name="$(basename "$src")"
  # 脚本里硬编码了 USE \`trip_planner\`，这里改指向临时库，避免污染真实库
  prepared="$TMP_DIR/$name"
  sed "s/\`trip_planner\`/\`$VERIFY_DB\`/g" "$src" > "$prepared"
  echo "==> 执行 $name"
  if ! run_sql_file "$prepared"; then
    echo "ERROR: $name 执行失败，全新环境初始化会在这一步中断。" >&2
    FAILED=1
    break
  fi
done

if [[ "$FAILED" -eq 0 ]]; then
  echo "==> 校验关键表与列"
  run_sql "SELECT COUNT(*) AS table_count FROM information_schema.TABLES WHERE TABLE_SCHEMA='$VERIFY_DB';"
  run_sql "SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='$VERIFY_DB' AND TABLE_NAME='user_preferences' ORDER BY ORDINAL_POSITION;"
  echo "==> 校验全库排序规则一致（任一表漂移都会让跨表比较/外键失败）"
  drifted="$(run_sql "SELECT TABLE_NAME, TABLE_COLLATION FROM information_schema.TABLES
                      WHERE TABLE_SCHEMA='$VERIFY_DB' AND TABLE_COLLATION <> 'utf8mb4_0900_ai_ci';")"
  if [[ -n "$drifted" ]]; then
    echo "ERROR: 以下表的排序规则不是 utf8mb4_0900_ai_ci：" >&2
    echo "$drifted" >&2
    FAILED=1
  fi
  echo "==> 幂等性复跑一遍（重复执行必须同样成功）"
  for src in "${SQL_FILES[@]}"; do
    name="$(basename "$src")"
    sed "s/\`trip_planner\`/\`$VERIFY_DB\`/g" "$src" > "$TMP_DIR/rerun_$name"
    if ! run_sql_file "$TMP_DIR/rerun_$name"; then
      echo "ERROR: $name 重复执行失败，说明仍存在非幂等 DDL。" >&2
      FAILED=1
      break
    fi
  done
fi

run_sql "DROP DATABASE IF EXISTS \`$VERIFY_DB\`;"

# ==========================================================
# 第 3 段：存量漂移库（ISSUE-037）
#
# 04_migration_20260926.sql 的职责不只是「全新库幂等」，更要能把线上那种
# 缺表 / 缺 version 列 / poi_location 是 POINT 且已有坐标数据的漂移态收敛回来。
# 这里在另一个一次性库上人为制造该漂移，只跑 04 migration，断言收敛结果。
# ==========================================================
if [[ "$FAILED" -eq 0 ]]; then
  echo "==> 存量漂移库演练：重建 \`$DRIFT_DB\` 并制造 ISSUE-037 的漂移态"
  run_sql "DROP DATABASE IF EXISTS \`$DRIFT_DB\`; CREATE DATABASE \`$DRIFT_DB\` DEFAULT CHARACTER SET utf8mb4 DEFAULT COLLATE utf8mb4_0900_ai_ci;"

  PRE_01="$TMP_DIR/drift_01_schema.sql"
  PRE_02="$TMP_DIR/drift_02_indexes.sql"
  PRE_03="$TMP_DIR/drift_03_test_data.sql"
  PRE_04="$TMP_DIR/drift_04_migration_20260926.sql"
  # 03 已移出自动初始化层（ISSUE-053：演示账号是弱口令，不能随建库自动灌入），
  # 但漂移库基线需要它的数据行来断言 04 migration 的坐标收敛，故从 manual/ 取。
  for pre in "$INIT_DIR"/01_*.sql "$INIT_DIR"/02_*.sql "$INIT_DIR"/manual/03_*.sql "$INIT_DIR"/04_*.sql; do
    [[ -f "$pre" ]] || continue
    sed "s/\`trip_planner\`/\`$DRIFT_DB\`/g" "$pre" > "$TMP_DIR/drift_$(basename "$pre")"
  done

  # 先用修复后的 01/02/manual-03 建出一个「干净但旧形态」的库，再把 ISSUE-037 描述
  # 的漂移原样施加回去：丢两张表、抽掉 3 个 version 列、几何列改回 POINT 且塞入
  # 既有坐标数据（这条最狠 —— POINT 二进制转 VARCHAR 是被 MySQL 直接拒绝的，
  # 04 migration 必须显式 ST_AsText() 才保得住数据）
  for pre in "$PRE_01" "$PRE_02" "$PRE_03"; do
    if ! run_sql_file "$pre"; then
      echo "ERROR: 漂移库基线初始化失败（$(basename "$pre")）。" >&2
      FAILED=1
      break
    fi
  done
fi

if [[ "$FAILED" -eq 0 ]]; then
  run_sql "USE \`$DRIFT_DB\`;
DROP TABLE IF EXISTS \`notifications\`;
DROP TABLE IF EXISTS \`geocode_cache\`;
ALTER TABLE \`users\` DROP COLUMN \`version\`;
ALTER TABLE \`trips\` DROP COLUMN \`version\`;
ALTER TABLE \`trip_versions\` DROP COLUMN \`version\`;
ALTER TABLE \`activities\` ADD COLUMN \`pl_tmp\` POINT SRID 4326 AFTER \`poi_category\`;
UPDATE \`activities\` SET \`pl_tmp\` = ST_GeomFromText(CONCAT('POINT(', '30.244752 120.153576', ')'), 4326);
ALTER TABLE \`activities\` DROP COLUMN \`poi_location\`, CHANGE COLUMN \`pl_tmp\` \`poi_location\` POINT SRID 4326;
ALTER TABLE \`user_preferences\` MODIFY COLUMN \`home_location\` POINT NULL SRID 4326;
ALTER TABLE \`user_preferences\` MODIFY COLUMN \`work_location\` POINT NULL SRID 4326;
"
fi

if [[ "$FAILED" -eq 0 ]]; then
  echo "==> 用 04_migration 收敛漂移库"
  if ! run_sql_file "$PRE_04"; then
    echo "ERROR: 04_migration 在漂移库上执行失败。" >&2
    FAILED=1
  fi
fi

if [[ "$FAILED" -eq 0 ]]; then
  # 期望值：11 张表 / 两张新表补上 / 7 张表的 version 均为 bigint /
  # 三个几何列均为 varchar / 原 POINT 数据被 ST_AsText 转成 WKT 保留
  actual="$(run_sql "
SELECT
  (SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='$DRIFT_DB'),
  (SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='$DRIFT_DB'
     AND TABLE_NAME IN ('notifications','geocode_cache')),
  (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='$DRIFT_DB'
     AND COLUMN_NAME='version' AND DATA_TYPE='bigint'),
  (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='$DRIFT_DB'
     AND COLUMN_NAME IN ('poi_location','home_location','work_location') AND DATA_TYPE='varchar'),
  (SELECT IFNULL(poi_location,'(null)') FROM \`$DRIFT_DB\`.\`activities\` WHERE id='act2');
" | tail -1)"
  echo "==> 收敛结果（表数/新表/version(bigint)/WKT列/样例坐标）= $actual"
  # 最后一项是坐标"语义"是否保住：worker 的 PlanningOrchestrator#parseLocation
  # 是按逗号切 [lat,lng] 的，所以迁移必须产出 "30.244752,120.153576"。
  # 若退化成 WKT（POINT(30.24 120.15)），parseLocation 会返回 null、坐标静默丢失，
  # 迁移却照样"成功" —— 这一条就是防那种假成功的。
  if [[ "$actual" != "$(printf '11\t2\t7\t3\t30.244752,120.153576')" ]]; then
    echo "ERROR: 漂移库未被正确收敛，期望 11/2/7/3/30.244752,120.153576。" >&2
    FAILED=1
  fi

  echo "==> 漂移库上幂等复跑 04_migration"
  if ! run_sql_file "$PRE_04"; then
    echo "ERROR: 04_migration 在漂移库上重复执行失败。" >&2
    FAILED=1
  fi
fi

run_sql "DROP DATABASE IF EXISTS \`$DRIFT_DB\`;"

if [[ "$FAILED" -eq 0 ]]; then
  echo "==> init-sql 全新环境初始化 + 幂等复跑 + 存量漂移收敛 均通过 ✅"
  exit 0
fi
echo "==> init-sql 验证失败 ❌"
exit 1
