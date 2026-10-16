#!/usr/bin/env bash
# ============================================================================
#  TripForge · 一键启动脚本（Linux / macOS）
#
#  与 Windows 版 start-all.ps1 能力对齐：
#      基础设施检查 → 构建（缺 jar 时）→ 分层启动 6 个服务 → 健康检查 → 打开浏览器
#
#  用法：
#      ./start-all.sh                      启动（缺 jar 自动构建）
#      ./start-all.sh --frontend --build   改了前后端，先全量构建再启动
#      ./start-all.sh --action status      只看状态
#      ./start-all.sh --action stop        停止
#      ./start-all.sh --action restart     重启
#      ./start-all.sh --action logs --service plan-service
#
#  设计约定（与 Windows 版一致，改动前先看注释）：
#    · 就绪只认 /actuator/health 且正文含 "status":"UP"，绝不回退到别的路径
#      —— gateway 的 SPA fallback 对任何路径都回 200，回退等于把故障判成健康
#    · 密钥走【进程环境变量】注入子进程，不进 java 命令行（ps 能看到完整命令行）
#    · 启动按依赖分 4 层，每层真的 UP 才启动下一层
#    · 重启不删旧日志，按时间戳归档到 logs/archive/
#    · 构建先离线、失败再联网：首次 package 必须联网一次补齐 spring-boot 插件依赖
#      （`mvn test` 不走 repackage，所以"测试全绿"不代表能打包）
# ============================================================================

set -o pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JAR_SUFFIX='-1.0.0-SNAPSHOT.jar'
LOG_DIR="$ROOT/logs"
ENV_FILE="$ROOT/.env"

# ---------------------------------------------------------------- 参数
ACTION='start'
SERVICE=''
DO_BUILD=0
DO_FRONTEND=0
SKIP_INFRA=0
NO_BROWSER=0
WAIT_SECONDS=180
LINES=80

usage() {
    sed -n '2,20p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
    exit 0
}

while [ $# -gt 0 ]; do
    case "$1" in
        -a|--action)   ACTION="${2:-}"; shift 2 ;;
        --action=*)    ACTION="${1#*=}"; shift ;;
        --service)     SERVICE="${2:-}"; shift 2 ;;
        --service=*)   SERVICE="${1#*=}"; shift ;;
        --wait)        WAIT_SECONDS="${2:-180}"; shift 2 ;;
        --lines)       LINES="${2:-80}"; shift 2 ;;
        --build|-b)    DO_BUILD=1; shift ;;
        --frontend)    DO_FRONTEND=1; DO_BUILD=1; shift ;;
        --skip-infra)  SKIP_INFRA=1; shift ;;
        --no-browser)  NO_BROWSER=1; shift ;;
        -h|--help)     usage ;;
        *) echo "未知参数: $1（--help 查看用法）" >&2; exit 2 ;;
    esac
done

case "$ACTION" in
    start|stop|restart|status|logs|tail) ;;
    *) echo "未知 action: $ACTION（可选 start|stop|restart|status|logs）" >&2; exit 2 ;;
esac

# ---------------------------------------------------------------- 服务清单
# 名称:端口:是否独占 LLM Key   顺序即依赖分层顺序
SERVICES=(
    "auth-service:8081:0"
    "trip-service:8082:0"
    "plan-service:8083:1"
    "planning-worker:8084:0"
    "notification-service:8085:0"
    "gateway:8086:0"
)
TIERS=(
    "auth-service"
    "trip-service plan-service"
    "planning-worker notification-service"
    "gateway"
)
# Kafka 由 Docker 托管；compose 里的 mysql/redis 映射的是 3307/6380，
# 本机跑的是系统 MySQL / Redis（3306/6379），所以绝不一起 up，免得搞混两套实例。
KAFKA_CONTAINERS=('trip-planner-zookeeper' 'trip-planner-kafka')

# Redis 是否要求口令：由实际探测（PING 是否回 -NOAUTH）决定，不能看 .env 里有没有写。
# 本机 Redis 默认无 requirepass，而 compose 里的 redis 带 --requirepass ——
# 写死任何一边都会让另一边的服务连不上 Redis。
REDIS_NEEDS_PASSWORD=0
REDIS_PROBED=0

svc_port() { local n; n=$(printf '%s\n' "${SERVICES[@]}" | grep "^$1:" | cut -d: -f2); echo "$n"; }
svc_llm()  { local n; n=$(printf '%s\n' "${SERVICES[@]}" | grep "^$1:" | cut -d: -f3); echo "$n"; }

# ---------------------------------------------------------------- 输出
if [ -t 1 ]; then
    C_CYAN=$'\033[36m'; C_GREEN=$'\033[32m'; C_GRAY=$'\033[90m'
    C_YELLOW=$'\033[33m'; C_RED=$'\033[31m'; C_WHITE=$'\033[97m'; C_OFF=$'\033[0m'
else
    C_CYAN=''; C_GREEN=''; C_GRAY=''; C_YELLOW=''; C_RED=''; C_WHITE=''; C_OFF=''
fi
info()  { printf '%s%s%s\n' "$C_CYAN"   "$*" "$C_OFF"; }
ok()    { printf '%s  [OK] %s%s\n' "$C_GREEN"  "$*" "$C_OFF"; }
note()  { printf '%s  [--] %s%s\n' "$C_GRAY"   "$*" "$C_OFF"; }
warn2() { printf '%s  [!!] %s%s\n' "$C_YELLOW" "$*" "$C_OFF"; }
bad()   { printf '%s  [XX] %s%s\n' "$C_RED"    "$*" "$C_OFF"; }
title() { printf '\n%s===== %s =====%s\n' "$C_WHITE" "$*" "$C_OFF"; }

# ---------------------------------------------------------------- 密钥装载
# 白名单：只取服务真正会读的密钥，避免把 .env 里上百个无关配置灌进进程环境
ALLOWED_KEYS=(
    AMAP_API_KEY AMAP_API_SECRET BAIDU_API_KEY BAIDU_API_SECRET
    ZHIPU_API_KEY LLM_API_KEY MYSQL_PASSWORD GATEWAY_INTERNAL_TOKEN
)
# REDIS_PASSWORD 故意不在此列：是否注入由 Redis 实际探测结果决定（见 redis_state / start_services）
LLM_ONLY_KEYS=(ZHIPU_API_KEY LLM_API_KEY)

get_secret() {   # .env 可能是 Windows 存的（CRLF / GBK），只按行首键名取 ASCII 值
    [ -f "$ENV_FILE" ] || return 0
    sed -n "s/^[[:space:]]*$1[[:space:]]*=[[:space:]]*//p" "$ENV_FILE" | head -n1 | tr -d '\r' | sed 's/[[:space:]]*$//'
}

load_secrets() {
    local k v
    for k in "${ALLOWED_KEYS[@]}"; do
        v="$(get_secret "$k")"
        [ -n "$v" ] && export "$k=$v"
    done
    # 智谱 Key 在 plan-service 里有两个别名，.env 常只写一个 —— 双向补齐
    if [ -z "${LLM_API_KEY:-}" ] && [ -n "${ZHIPU_API_KEY:-}" ]; then export LLM_API_KEY="$ZHIPU_API_KEY"; fi
    if [ -z "${ZHIPU_API_KEY:-}" ] && [ -n "${LLM_API_KEY:-}" ]; then export ZHIPU_API_KEY="$LLM_API_KEY"; fi
}

# ---------------------------------------------------------------- 探测
port_open() { (echo > "/dev/tcp/127.0.0.1/$1") >/dev/null 2>&1; }

# 就绪判定：只认 /actuator/health 且必须解析出 "status":"UP"（见文件头注释）
health_status() {
    local port="$1" resp code body
    # --noproxy '*'：机器上存在 http_proxy / HTTPS_PROXY 时，curl 会把 localhost 的
    # 请求也发给代理，于是"服务明明 UP、脚本一路判 DOWN"
    resp="$(curl -s -m 3 --noproxy '*' -w '|%{http_code}' "http://localhost:$port/actuator/health" 2>/dev/null)" || { echo 'DOWN'; return; }
    code="${resp##*|}"; body="${resp%|*}"
    [ "$code" = '200' ] || { echo 'DOWN'; return; }
    if printf '%s' "$body" | grep -q '"status"[[:space:]]*:[[:space:]]*"UP"'; then
        echo 'UP'
    elif printf '%s' "$body" | grep -q '"status"'; then
        echo "$(printf '%s' "$body" | sed -n 's/.*"status"[[:space:]]*:[[:space:]]*"\([A-Za-z_]*\)".*/\1/p' | head -n1)"
    else
        echo 'NO_STATUS'   # 返回的不是 Actuator 健康文档（例如被 SPA fallback 顶掉）
    fi
}

# Redis：端口在 Listen 不代表能应答，真发一个 PING 读回包
#   +PONG   → 活着且不需要口令（本机 Redis 的默认状态）
#   -NOAUTH → 活着但要求口令（compose 里的 redis 带 --requirepass）
redis_state() {   # 输出 PONG / NOAUTH / DOWN
    local h="$1" p="$2" out=''
    exec 3<>"/dev/tcp/$h/$p" 2>/dev/null || { echo 'DOWN'; return; }
    printf 'PING\r\n' >&3
    IFS= read -r -t 3 out <&3 || true
    exec 3<&- 2>/dev/null; exec 3>&- 2>/dev/null
    case "$out" in
        *PONG*)   echo 'PONG' ;;
        *NOAUTH*) echo 'NOAUTH' ;;
        *)        echo 'DOWN' ;;
    esac
}

redis_ping() { [ "$(redis_state "$1" "$2")" != 'DOWN' ]; }

mysql_ready() {
    command -v mysql >/dev/null 2>&1 || return 2   # 2 = 没客户端，退化为端口判断
    local out
    out="$(MYSQL_PWD="${MYSQL_PASSWORD:-}" mysql -h "${MYSQL_HOST:-localhost}" -P "${MYSQL_PORT:-3306}" \
            -u "${MYSQL_USER:-root}" --connect-timeout=5 -N -B -e 'SELECT 1' 2>/dev/null)" || return 1
    [ "$out" = '1' ]
}

# ---------------------------------------------------------------- 基础设施
ensure_infra() {
    title '检查基础设施'
    local okflag=0

    # MySQL 必须真的建连接并查出结果：crash-recovery 期间端口已 Listen 但拒绝连接
    local i
    for i in $(seq 1 30); do
        mysql_ready; local rc=$?
        [ $rc -eq 0 ] && break
        [ $rc -eq 2 ] && break
        sleep 3
    done
    case $rc in
        0) ok "MySQL 可连接: ${MYSQL_HOST:-localhost}:${MYSQL_PORT:-3306}" ;;
        2) warn2 '未找到 mysql 客户端，无法做真实连通校验（退化为端口判断）'
           port_open "${MYSQL_PORT:-3306}" && ok 'MySQL 端口可连接' || { bad "MySQL 不可连接: ${MYSQL_PORT:-3306}"; okflag=1; } ;;
        *) bad "MySQL 不可连接: ${MYSQL_HOST:-localhost}:${MYSQL_PORT:-3306}（端口可能已 Listen 但仍拒连）"; okflag=1 ;;
    esac

    local rs; rs="$(redis_state "${REDIS_HOST:-127.0.0.1}" "${REDIS_PORT:-6379}")"
    REDIS_PROBED=1
    case "$rs" in
        PONG)   REDIS_NEEDS_PASSWORD=0; ok "Redis 可应答: ${REDIS_HOST:-127.0.0.1}:${REDIS_PORT:-6379}（未要求口令）" ;;
        NOAUTH) REDIS_NEEDS_PASSWORD=1; ok "Redis 可应答: ${REDIS_HOST:-127.0.0.1}:${REDIS_PORT:-6379}（要求口令 → 启动时注入 REDIS_PASSWORD）" ;;
        *)      REDIS_NEEDS_PASSWORD=0; warn2 "Redis 无应答: ${REDIS_PORT:-6379}（不阻止启动，但缓存/黑名单不可用）" ;;
    esac

    # Kafka：规划任务队列必需，由 Docker 托管
    if ! command -v docker >/dev/null 2>&1; then
        if port_open 9092; then ok 'Kafka 已监听 :9092（非 Docker 托管）'
        else warn2 '未找到 docker 且 :9092 未监听 —— 规划任务无法投递'; fi
        return $okflag
    fi

    local running missing=()
    running="$(docker ps --format '{{.Names}}' 2>/dev/null || true)"
    local c
    for c in "${KAFKA_CONTAINERS[@]}"; do
        printf '%s\n' "$running" | grep -qx "$c" || missing+=("$c")
    done

    if [ ${#missing[@]} -eq 0 ]; then
        ok 'Docker 容器运行中: zookeeper, kafka'
    else
        info "拉起 Docker 容器: ${missing[*]}"
        ( cd "$ROOT" && docker compose up -d zookeeper kafka >/dev/null 2>&1 ) || warn2 'docker compose up 失败，请手动确认'
    fi

    # 容器 Running ≠ broker 就绪：cp-kafka 起来要十几秒，等真的监听 9092
    i=0
    while [ $i -lt 30 ] && ! port_open 9092; do sleep 3; i=$((i+1)); done
    if port_open 9092; then ok 'Kafka 已监听 :9092'
    else warn2 'Kafka 未监听 :9092（可查 docker logs trip-planner-kafka）'; fi
    return $okflag
}

# ---------------------------------------------------------------- 构建
find_mvn() {
    if [ -x "$ROOT/mvnw" ]; then echo "$ROOT/mvnw"; return; fi
    command -v mvn >/dev/null 2>&1 && { command -v mvn; return; }
}

build_backend() {
    title '构建后端（package -DskipTests）'
    local mvn; mvn="$(find_mvn)"
    if [ -z "$mvn" ]; then
        bad '没找到 ./mvnw，也没在 PATH 找到 mvn'
        info '二选一：1) 恢复仓库自带入口 git checkout -- mvnw mvnw.cmd .mvn/'
        info '          2) 安装 Maven 3.8+ 并加入 PATH'
        return 1
    fi
    mkdir -p "$LOG_DIR"
    local log="$LOG_DIR/build-backend.log"
    info "使用 $mvn"

    note '第 1 次：离线打包（-o），本地仓库齐全时最快'
    if ( cd "$ROOT" && "$mvn" -o -B package -DskipTests ) >"$log" 2>&1; then
        ok '后端构建完成（离线）'; return 0
    fi

    # 离线失败几乎只有一个原因：本地仓库缺插件依赖（首次 package 时
    # spring-boot-maven-plugin 的 repackage 依赖还没下载过）。联网补一次即可。
    warn2 '离线构建失败（本地仓库缺依赖？），改为联网重试一次'
    if ( cd "$ROOT" && "$mvn" -B package -DskipTests ) >"$log" 2>&1; then
        ok '后端构建完成（已联网补齐依赖，后续可离线）'; return 0
    fi

    bad "后端构建失败，完整日志: $log"
    tail -n 25 "$log"
    return 1
}

build_frontend() {
    title '构建前端 → 同步到 gateway static'
    local dist="$ROOT/frontend-new/dist" static="$ROOT/gateway/src/main/resources/static"
    ( cd "$ROOT/frontend-new" && npm run build ) || { bad '前端构建失败'; return 1; }
    # 先清再拷：rm -rf 的 target 是构建产物目录，不是用户数据，安全
    rm -rf "$static"; mkdir -p "$static"
    cp -R "$dist/." "$static/" || { bad '同步静态资源失败'; return 1; }
    ok '静态资源已同步到 gateway/src/main/resources/static'
    return 0
}

# ---------------------------------------------------------------- 日志归档
# 不删旧的 stdout / spring 日志 —— "上次为什么崩"恰好写在里面
archive_log() {
    local path="$1"
    [ -f "$path" ] || return 0
    local arc="$LOG_DIR/archive"; mkdir -p "$arc"
    local base ext stamp dest n
    base="$(basename "$path")"; ext="${base##*.}"; base="${base%.*}"
    stamp="$(date +%Y%m%d-%H%M%S)"
    dest="$arc/$base-$stamp.$ext"; n=1
    while [ -e "$dest" ]; do dest="$arc/$base-$stamp-$n.$ext"; n=$((n+1)); done
    mv "$path" "$dest" 2>/dev/null || true
}

prune_archives() {
    local arc="$LOG_DIR/archive"; [ -d "$arc" ] || return 0
    local key f
    for key in $(ls "$arc" 2>/dev/null | sed 's/-[0-9]\{8\}-[0-9]\{6\}\(-[0-9]\+\)\?\(\.[a-z]*\)$//' | sort -u); do
        ls -1t "$arc/$key"-* 2>/dev/null | tail -n +6 | while IFS= read -r f; do rm -f "$f"; done
    done
}

# ---------------------------------------------------------------- 启停
stop_services() {
    title '停止本项目 Java 服务'
    local stopped=0 pid

    for pid_file in "$LOG_DIR"/*.pid; do
        [ -e "$pid_file" ] || continue
        pid="$(cat "$pid_file" 2>/dev/null || echo '')"
        if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
            kill "$pid" 2>/dev/null && ok "已停止 $(basename "$pid_file" .pid) (PID $pid)"
            stopped=1
        fi
        rm -f "$pid_file"
    done

    # 兜底：没有 pid 文件时按命令行特征找（只认本项目根路径 + -jar，避免误杀别的应用）
    if command -v pgrep >/dev/null 2>&1; then
        for pid in $(pgrep -f "$ROOT/.*-1\.0\.0-SNAPSHOT\.jar" 2>/dev/null || true); do
            kill "$pid" 2>/dev/null && ok "已停止残留进程 PID $pid"
            stopped=1
        done
    fi

    [ $stopped -eq 0 ] && ok '没有正在运行的 TripForge Java 进程'

    local name port waited
    for entry in "${SERVICES[@]}"; do
        name="${entry%%:*}"; port="$(svc_port "$name")"
        waited=0
        while port_open "$port" && [ $waited -lt 25 ]; do sleep 1; waited=$((waited+1)); done
        port_open "$port" && warn2 "端口仍被占用: $port（可能不是本项目进程）"
    done
    ok '停止完成'
}

wait_health() {   # $1=timeout $2...=服务名；返回未就绪的服务名
    local timeout="$1"; shift
    local targets=("$@")
    title "等待 ${targets[*]} 就绪（最多 $timeout 秒）"

    local deadline=$(( $(date +%s) + timeout ))
    local pending=("${targets[@]}") still=() dead=() name port tick=0 pidf p
    while [ ${#pending[@]} -gt 0 ] && [ "$(date +%s)" -lt $deadline ]; do
        still=()
        for name in "${pending[@]}"; do
            port="$(svc_port "$name")"
            if port_open "$port" && [ "$(health_status "$port")" = 'UP' ]; then
                ok "$name UP  :$port"
                continue
            fi
            # JVM 已经退出（启动即崩）时它永远不会 UP，没必要把整层超时等满 ——
            # 早几秒拿到"进程没了 + 去看哪个日志"，比等满超时再报"未就绪"有用得多
            pidf="$LOG_DIR/$name.pid"
            if [ -f "$pidf" ]; then
                p="$(cat "$pidf" 2>/dev/null || echo '')"
                if [ -n "$p" ] && ! kill -0 "$p" 2>/dev/null; then
                    dead+=("$name")
                    continue
                fi
            fi
            still+=("$name")
        done
        pending=("${still[@]}")
        [ ${#pending[@]} -eq 0 ] && break
        tick=$((tick+1))
        [ $((tick % 3)) -eq 0 ] && note "等待中: ${pending[*]}"
        sleep 3
    done

    if [ ${#dead[@]} -gt 0 ]; then
        for name in "${dead[@]}"; do
            bad "$name 的 JVM 已退出（启动即崩）—— 不是超时，直接看日志: logs/$name.log"
        done
    fi

    # 超时后报"实际拿到的状态"：端口在 Listen 但 health=DOWN 与端口根本没起是两种故障
    if [ ${#pending[@]} -gt 0 ]; then
        for name in "${pending[@]}"; do
            port="$(svc_port "$name")"
            if port_open "$port"; then
                bad "$name :$port 未就绪（监听中，health=$(health_status "$port")）"
            else
                bad "$name :$port 未就绪（端口未监听）"
            fi
        done
        # 空行保护：空数组直接 printf 会吐一个空行，调用方 $(...) 拿到非空串 →
        # 把"全部就绪"误判成"有服务未就绪"
        printf '%s\n' "${pending[@]}"
    fi
}

start_services() {
    title '启动服务'
    mkdir -p "$LOG_DIR"

    local java="${JAVA_HOME:+$JAVA_HOME/bin/java}"
    [ -x "${java:-}" ] || java="$(command -v java || true)"
    if [ -z "$java" ]; then bad '未找到 Java，请安装 JDK 21 或设置 JAVA_HOME'; return 1; fi
    info "Java: $java"

    # REDIS_PASSWORD 单独处理：本机 Redis 常常没设 requirepass，此时注入口令会让服务发出
    # AUTH 被拒（ERR Client sent AUTH, but no password is set），health 直接 DOWN ——
    # 端口明明是通的，报错却指向 Redis，极难对上号。--skip-infra 时没探测过，这里补一次。
    if [ "$REDIS_PROBED" != '1' ]; then
        [ "$(redis_state "${REDIS_HOST:-127.0.0.1}" "${REDIS_PORT:-6379}")" = 'NOAUTH' ] && REDIS_NEEDS_PASSWORD=1
    fi
    if [ "$REDIS_NEEDS_PASSWORD" = '1' ]; then
        local rpwd; rpwd="$(get_secret REDIS_PASSWORD)"
        if [ -n "$rpwd" ]; then
            export REDIS_PASSWORD="$rpwd"
            note 'Redis 要求口令，已注入 REDIS_PASSWORD'
        else
            warn2 'Redis 要求口令，但 .env 里没有 REDIS_PASSWORD —— 服务会连不上 Redis'
        fi
    else
        unset REDIS_PASSWORD
        note 'Redis 未要求口令，不注入 REDIS_PASSWORD'
    fi

    local tier_timeout=$(( WAIT_SECONDS / 4 )); [ $tier_timeout -lt 45 ] && tier_timeout=45
    local all_ok=0

    for tier in "${TIERS[@]}"; do
        info "启动层: $tier"
        local launched=() name port entry module_dir jar spring_log out_log pid_file
        for name in $tier; do
            port="$(svc_port "$name")"
            module_dir="$ROOT/$name"
            jar="$module_dir/target/$name$JAR_SUFFIX"

            if [ ! -f "$jar" ]; then bad "$name 的 jar 不存在: $jar"; all_ok=1; continue; fi
            if port_open "$port"; then warn2 "$name 端口 $port 已在监听，跳过（要重启请用 --action restart）"; continue; fi

            # 智谱 Key 只在这个服务的启动窗口内注入，用完立刻撤
            if [ "$(svc_llm "$name")" = '1' ]; then
                local k
                for k in "${LLM_ONLY_KEYS[@]}"; do
                    [ -n "$(get_secret "$k")" ] && export "$k=$(get_secret "$k")"
                done
            fi

            spring_log="$LOG_DIR/$name-spring.log"
            out_log="$LOG_DIR/$name.log"
            pid_file="$LOG_DIR/$name.pid"
            archive_log "$out_log"; archive_log "$spring_log"; archive_log "$LOG_DIR/$name.err.log"

            ( cd "$module_dir" && nohup "$java" \
                -Dfile.encoding=UTF-8 -Dsun.jnu.encoding=UTF-8 \
                "-Dlogging.file.name=$spring_log" \
                -jar "$jar" "--server.port=$port" >>"$out_log" 2>&1 & echo $! >"$pid_file" )

            ok "$name 已启动 → http://localhost:$port   日志: logs/$name-spring.log"
            launched+=("$name")

            if [ "$(svc_llm "$name")" = '1' ]; then
                local k; for k in "${LLM_ONLY_KEYS[@]}"; do unset "$k"; done
            fi
            sleep 1
        done

        [ ${#launched[@]} -eq 0 ] && continue
        local pending; pending="$(wait_health "$tier_timeout" "${launched[@]}")"
        if [ -n "$pending" ]; then
            bad "以下服务未在 $tier_timeout 秒内就绪，停止启动后续依赖层: $(echo "$pending" | tr '\n' ' ')"
            all_ok=1
            break
        fi
    done

    prune_archives
    return $all_ok
}

# ---------------------------------------------------------------- 展示
show_status() {
    title '服务状态'
    printf '%-22s %-6s %-8s %s\n' '服务' '端口' 'PID' '状态'
    local all_up=0 name port pid state
    for entry in "${SERVICES[@]}"; do
        name="${entry%%:*}"; port="$(svc_port "$name")"
        pid='-'; state='DOWN'
        if port_open "$port"; then
            if command -v lsof >/dev/null 2>&1; then pid="$(lsof -ti :"$port" -sTCP:LISTEN 2>/dev/null | head -n1 || echo '-')"; fi
            [ -z "$pid" ] && pid='-'
            local st; st="$(health_status "$port")"
            if [ "$st" = 'UP' ]; then state='UP' else state="LISTEN(health=$st)"; all_up=1; fi
        else
            all_up=1
        fi
        printf '%-22s %-6s %-8s %s\n' "$name" "$port" "$pid" "$state"
    done

    if [ $all_up -eq 0 ]; then ok '全部服务正常'; else warn2 '存在未就绪的服务'; fi
    return $all_up
}

show_logs() {
    local names name path
    if [ -n "$SERVICE" ]; then names=("$SERVICE"); else
        names=(); for entry in "${SERVICES[@]}"; do names+=("${entry%%:*}"); done
    fi
    for name in "${names[@]}"; do
        path="$LOG_DIR/$name-spring.log"; [ -f "$path" ] || path="$LOG_DIR/$name.log"
        if [ ! -f "$path" ]; then warn2 "$name: 无日志文件"; continue; fi
        printf '%s===== %s (末 %s 行) =====%s\n' "$C_CYAN" "$(basename "$path")" "$LINES" "$C_OFF"
        tail -n "$LINES" "$path"
    done
}

open_browser() {
    [ $NO_BROWSER -eq 1 ] && return 0
    if command -v xdg-open >/dev/null 2>&1; then xdg-open 'http://localhost:8086' >/dev/null 2>&1 &
    elif command -v open >/dev/null 2>&1; then open 'http://localhost:8086' >/dev/null 2>&1
    else note '请手动打开 http://localhost:8086'; fi
}

show_summary() {
    printf '\n%s===== 完成 =====%s\n' "$C_WHITE" "$C_OFF"
    printf '  前端(网关)   : http://localhost:8086\n'
    printf '  Auth         : http://localhost:8081\n'
    printf '  Trip         : http://localhost:8082\n'
    printf '  Plan         : http://localhost:8083\n'
    printf '  Worker       : http://localhost:8084\n'
    printf '  Notification : http://localhost:8085\n'
    printf '  演示账号     : admin@tripplanner.com / Admin@123456\n'
    printf '  日志目录     : %s\n' "$LOG_DIR"
    printf '%s  停止 / 状态  : ./start-all.sh --action stop | status%s\n\n' "$C_GRAY" "$C_OFF"
}

do_start() {
    local missing=() entry name
    for entry in "${SERVICES[@]}"; do
        name="${entry%%:*}"
        [ -f "$ROOT/$name/target/$name$JAR_SUFFIX" ] || missing+=("$name")
    done
    local need_backend=0
    { [ $DO_BUILD -eq 1 ] || [ ${#missing[@]} -gt 0 ]; } && need_backend=1
    [ ${#missing[@]} -gt 0 ] && note "jar 缺失 → 自动构建: ${missing[*]}"

    # 运行中的服务占着 jar 会导致打包失败，先停再建
    if [ $need_backend -eq 1 ] && pgrep -f "$ROOT/.*-1\.0\.0-SNAPSHOT\.jar" >/dev/null 2>&1; then
        note '构建前先停掉本项目服务（避免 jar 被占用导致打包失败）'
        stop_services
    fi

    if [ $DO_FRONTEND -eq 1 ] && ! build_frontend; then return 1; fi
    if [ $need_backend -eq 1 ] && ! build_backend; then return 1; fi

    if [ $SKIP_INFRA -eq 1 ]; then
        note '已跳过基础设施检查 (--skip-infra)'
    elif ! ensure_infra; then
        bad '基础设施未就绪，已中止启动（确认无碍可加 --skip-infra 强制启动）'
        return 1
    fi

    start_services
    local pending; pending="$(wait_health 30 auth-service trip-service plan-service planning-worker notification-service gateway)"
    local all_up=0; show_status || all_up=1
    if [ -n "$pending" ]; then
        warn2 "未就绪: $(echo "$pending" | tr '\n' ' ')"
        note "看日志: ./start-all.sh --action logs --service $(echo "$pending" | head -n1)"
    fi
    show_summary
    [ $all_up -eq 0 ] && open_browser
    return $all_up
}

# ---------------------------------------------------------------- 主流程
main() {
    load_secrets

    if [ ! -f "$ENV_FILE" ]; then
        warn2 '.env 不存在 —— 服务会缺 MySQL 口令 / 高德 Key / 智谱 Key（cp .env.example .env 后填写）'
    fi
    local k
    for k in AMAP_API_KEY LLM_API_KEY MYSQL_PASSWORD GATEWAY_INTERNAL_TOKEN; do
        [ -n "$(get_secret "$k")" ] || warn2 ".env 缺少 $k"
    done

    case "$ACTION" in
        status)  show_status ;;
        logs|tail) show_logs ;;
        # 停止后服务本就该是 DOWN，此时状态表返回非 0 不代表 stop 失败
        stop)    stop_services; show_status >/dev/null; return 0 ;;
        restart) stop_services; do_start ;;
        start)   do_start ;;
    esac
}

main
exit $?
