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
# 依赖：mysql 客户端（或 USE_DOCKER=1 时的 docker compose）
# ==========================================================
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
INIT_DIR="$ROOT/init-sql"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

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
  local sql="$1"
  if [[ "$USE_DOCKER" == "1" ]]; then
    docker compose -f "$ROOT/docker-compose.yml" exec -T mysql \
      mysql --default-character-set=utf8mb4 -uroot -p"$MYSQL_ROOT_PASSWORD" -e "$sql"
  else
    mysql --default-character-set=utf8mb4 \
      -h "$MYSQL_HOST" -P "$MYSQL_PORT" -uroot -p"$MYSQL_ROOT_PASSWORD" -e "$sql"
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

if [[ "$FAILED" -eq 0 ]]; then
  echo "==> init-sql 全新环境初始化 + 重复执行 均通过 ✅"
  exit 0
fi
echo "==> init-sql 验证失败 ❌"
exit 1
