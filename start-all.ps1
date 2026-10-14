<#
.SYNOPSIS
    TripForge 一键启动/停止脚本（整个项目）

.DESCRIPTION
    1) 检查基础设施：Windows 服务 MySQL80 / Redis，Docker 容器 zookeeper / kafka
    2) 校验基础设施（MySQL 真实连通 + 库表、Redis PING），未就绪则中止启动
    3) （可选）构建后端 jar 与前端静态资源
    4) 停掉本项目已有的 Java 进程，再按依赖分层启动 6 个服务
       auth → trip/plan → worker/notification → gateway，每层等真的 UP 才继续
       - 统一注入 UTF-8 编码
       - 密钥（高德 / 智谱 / MySQL / Redis / 内部令牌）走进程环境变量注入，
         不出现在 java.exe 命令行里；智谱 Key 只给 plan-service
       - 进程独立于当前控制台，关掉本窗口服务不会被杀
       - 日志写入 logs\<服务名>.log / .err.log / -spring.log，
         重启时旧日志按时间戳归档到 logs\archive\（不删除，保留排障证据）
    5) 轮询 /actuator/health 并要求 status=UP，输出各服务状态并打开浏览器

.PARAMETER Action
    start   启动（默认）
    stop    停止本项目全部 Java 服务
    restart 停止后重新启动
    status  只查看状态
    tail    按 UTF-8 正确解码查看服务日志（配合 -Service，默认全部服务 spring 日志末 60 行）

.PARAMETER Service
    配合 -Action tail 使用：只查看指定服务（如 plan-service）；缺省查全部

.PARAMETER Build
    启动前构建后端（mvn -o package -DskipTests）；jar 缺失时会自动构建，无需该参数

.PARAMETER BuildFrontend
    构建前端并镜像同步到 gateway/src/main/resources/static（改了前端源码后需要）

.PARAMETER NoBrowser
    启动完成后不自动打开浏览器

.PARAMETER SkipInfra
    跳过基础设施检查（MySQL 连通性/库表、Redis PING、Docker 容器）。
    基础设施未就绪时脚本默认中止启动 —— 那是 6 个服务连锁失败的开端，
    只有在确认"故意不带数据库跑"时才用本开关强制启动

.EXAMPLE
    .\start-all.ps1
    .\start-all.ps1 -Build -BuildFrontend
    .\start-all.ps1 -Action restart
    .\start-all.ps1 -Action status
#>
[CmdletBinding()]
param(
    [ValidateSet('start', 'stop', 'restart', 'status', 'tail')]
    [string]$Action = 'start',

    [string]$Service = '',

    [switch]$Build,
    [switch]$BuildFrontend,
    [switch]$NoBrowser,
    [switch]$SkipInfra,

    [int]$WaitSeconds = 150
)

$Root      = Split-Path -Parent $MyInvocation.MyCommand.Path
$JarSuffix = '-1.0.0-SNAPSHOT.jar'
$LogDir    = Join-Path $Root 'logs'

# ---------------------------------------------------------------- 密钥装载
#
# 密钥一律走【进程环境变量】注入子进程，绝不出现在命令行里：
#   -D 参数会进入 java.exe 的完整命令行，任何本地用户都能用任务管理器、
#   Get-CimInstance Win32_Process、wmic 读到明文；而进程环境变量是 CreateProcess
#   时给子进程复制走的一份快照，不进命令行、不落盘。
#   Start-Process 默认让子进程继承本进程环境，所以放进 Process 作用域即可。
#
# .env 不入库（见 .gitignore）；白名单只取服务真正会读的密钥，避免把 .env 里
# 上百个无关配置一并灌进进程环境。
$envFile = Join-Path $Root '.env'
# REDIS_PASSWORD 必须在此列表内：docker-compose 的 redis 带 --requirepass 启动，
# 而服务侧的 spring.data.redis.password 取自该环境变量，没注入就连不上。
$allowedEnvKeys = @(
    'AMAP_API_KEY', 'AMAP_API_SECRET',
    'BAIDU_API_KEY', 'BAIDU_API_SECRET',
    'ZHIPU_API_KEY', 'LLM_API_KEY',
    'MYSQL_PASSWORD', 'GATEWAY_INTERNAL_TOKEN', 'REDIS_PASSWORD'
)
# 智谱 Key 只给 plan-service（见 Start-Services 里的按服务注入），其余服务无从泄露
$llmOnlyKeys = @('ZHIPU_API_KEY', 'LLM_API_KEY')

# 注入前的原值：脚本结束时还原，避免在交互式会话里跑完后留下明文
$injectedEnv = [ordered]@{}
function Set-InjectedEnv([string]$Name, [string]$Value) {
    if (-not $injectedEnv.Contains($Name)) {
        $injectedEnv[$Name] = [Environment]::GetEnvironmentVariable($Name, 'Process')
    }
    [Environment]::SetEnvironmentVariable($Name, $Value, 'Process')
}
function Restore-InjectedEnv {
    param([string[]]$Name = @())
    $keys = if ($Name.Count -gt 0) { $Name } else { @($injectedEnv.Keys) }
    foreach ($k in $keys) {
        if (-not $injectedEnv.Contains($k)) { continue }
        # 还原为注入前的值；原本不存在则传 $null，等效于删除该环境变量
        [Environment]::SetEnvironmentVariable($k, $injectedEnv[$k], 'Process')
    }
    if ($Name.Count -eq 0) { $injectedEnv.Clear() }
}

# 先只读成字典，暂不写进进程环境 —— 写入时机由 Start-Services 控制
$secrets = @{}
if (Test-Path $envFile) {
    foreach ($line in Get-Content $envFile) {
        if ($line -match '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$' -and $allowedEnvKeys -contains $Matches[1]) {
            $secrets[$Matches[1]] = $Matches[2].Trim()
        }
    }
}
# 智谱 Key 在 plan-service 里有两个别名（llm.api-key 与 zhipu.api-key 各读一个），
# .env 经常只写其中一个 —— 双向补齐，否则 AI 规划会因 Key 为空直接失败
if (-not $secrets['LLM_API_KEY']   -and $secrets['ZHIPU_API_KEY']) { $secrets['LLM_API_KEY']   = $secrets['ZHIPU_API_KEY'] }
if (-not $secrets['ZHIPU_API_KEY'] -and $secrets['LLM_API_KEY'])   { $secrets['ZHIPU_API_KEY'] = $secrets['LLM_API_KEY'] }

function Test-Secret([string]$Name) {
    if ($secrets.ContainsKey($Name) -and $secrets[$Name]) { return $true }
    # 也认用户在会话里/系统里预先设好的同名环境变量
    return [bool][Environment]::GetEnvironmentVariable($Name, 'Process')
}
if (-not (Test-Secret 'AMAP_API_KEY')) {
    Write-Warning '.env is missing AMAP_API_KEY - geocoding / routing / POI search will come back empty'
}
if (-not (Test-Secret 'LLM_API_KEY')) {
    Write-Warning '.env is missing LLM_API_KEY / ZHIPU_API_KEY - plan-service AI planning will fail'
}
if (-not (Test-Secret 'MYSQL_PASSWORD')) {
    Write-Warning '.env is missing MYSQL_PASSWORD - services will fail to connect to MySQL (application.yml has no password default)'
}
if (-not (Test-Secret 'GATEWAY_INTERNAL_TOKEN')) {
    Write-Warning '.env is missing GATEWAY_INTERNAL_TOKEN - downstream services will reject X-User-* identity headers (fail-closed, authenticated APIs return 401)'
}

$Services = @(
    @{ Name = 'auth-service';         Port = 8081; Llm = $false },
    @{ Name = 'trip-service';         Port = 8082; Llm = $false },
    @{ Name = 'plan-service';         Port = 8083; Llm = $true  },
    @{ Name = 'planning-worker';      Port = 8084; Llm = $false },
    @{ Name = 'notification-service'; Port = 8085; Llm = $false },
    @{ Name = 'gateway';              Port = 8086; Llm = $false }
)

# 启动分层：被依赖方必须先真的 UP，才启动依赖方。
#
# ISSUE-041：原来 6 个服务只隔 700ms 一起丢出去，谁先崩全看运气 —— 下游还没起来，
# 上游已经开始注册、拉路由、建连接池，失败信息互相掩盖。
# auth 先起（其它服务都要拿它的公钥验签）→ trip/plan → worker/notification → gateway 最后。
$StartTiers = @(
    @('auth-service'),
    @('trip-service', 'plan-service'),
    @('planning-worker', 'notification-service'),
    @('gateway')
)

$CoreContainers = @('trip-planner-zookeeper', 'trip-planner-kafka')

# MySQL 连接参数与 application.yml 的占位符保持一致（${MYSQL_HOST:localhost} 等）
$MySqlHost = if ($env:MYSQL_HOST)     { $env:MYSQL_HOST }     else { 'localhost' }
$MySqlPort = if ($env:MYSQL_PORT)     { [int]$env:MYSQL_PORT } else { 3306 }
$MySqlDb   = if ($env:MYSQL_DATABASE) { $env:MYSQL_DATABASE } else { 'trip_planner' }
$MySqlUser = if ($env:MYSQL_USER)     { $env:MYSQL_USER }     else { 'root' }
$RedisHost = if ($env:REDIS_HOST)     { $env:REDIS_HOST }     else { '127.0.0.1' }
$RedisPort = if ($env:REDIS_PORT)     { [int]$env:REDIS_PORT } else { 6379 }

# ---------------------------------------------------------------- 输出辅助
function Write-Info([string]$Msg) { Write-Host $Msg -ForegroundColor Cyan }
function Write-Ok([string]$Msg)   { Write-Host ("  [OK] " + $Msg) -ForegroundColor Green }
function Write-Note([string]$Msg) { Write-Host ("  [--] " + $Msg) -ForegroundColor DarkGray }
function Write-Warn2([string]$Msg){ Write-Host ("  [!!] " + $Msg) -ForegroundColor Yellow }
function Write-Bad([string]$Msg)  { Write-Host ("  [XX] " + $Msg) -ForegroundColor Red }

function Write-Title([string]$Msg) {
    Write-Host ""
    Write-Host ("===== " + $Msg + " =====") -ForegroundColor White
}

# ---------------------------------------------------------------- 基础探测
function Get-JavaExe {
    if ($env:JAVA_HOME) {
        $p = Join-Path $env:JAVA_HOME 'bin\java.exe'
        if (Test-Path $p) { return $p }
    }
    $cmd = Get-Command java -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    foreach ($base in @('C:\Program Files\Java', 'C:\Program Files\Eclipse Adoptium', 'C:\Program Files\Microsoft')) {
        if (-not (Test-Path $base)) { continue }
        $hit = Get-ChildItem $base -Directory -ErrorAction SilentlyContinue |
            Sort-Object Name -Descending |
            ForEach-Object { Join-Path $_.FullName 'bin\java.exe' } |
            Where-Object { Test-Path $_ } |
            Select-Object -First 1
        if ($hit) { return $hit }
    }
    return $null
}

function Test-Port([int]$Port) {
    $c = Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue
    return ($null -ne $c)
}

function Get-PortPid([int]$Port) {
    $c = Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($c) { return $c.OwningProcess }
    return $null
}

# 就绪判定：只认 /actuator/health，且必须解析出 "status":"UP"。
#
# ISSUE-041：这里原来是依次试 /actuator/health 与 / 两个路径，只要拿到 2xx/3xx 就判 UP。
# gateway 的 spaFallbackFilter 对任意非 /api|/ws|/actuator 路径恒返回 200 + index.html，
# 于是 /actuator/health 返回 503（DOWN）后会回退到 / 拿到 200 —— 熔断开路、下游全挂时
# gateway 照样被判 UP。故障被脚本 exit 0 掩盖，是最难排的那种"看起来一切正常"。
#
# 因此：不回退到任何其它路径；状态码非 200 直接 DOWN；body 里没有 UP 也直接 DOWN。
function Get-Health([int]$Port, [int]$TimeoutSec = 3) {
    try {
        # 5xx / 连接被拒 / 超时都会抛异常 —— 一律按未就绪处理，绝不再试别的路径
        $r = Invoke-WebRequest -Uri ("http://localhost:" + $Port + "/actuator/health") `
            -UseBasicParsing -TimeoutSec $TimeoutSec
    } catch {
        return [pscustomobject]@{ Up = $false; Status = 'DOWN' }
    }
    if ($r.StatusCode -ne 200) {
        return [pscustomobject]@{ Up = $false; Status = ('HTTP' + $r.StatusCode) }
    }
    $m = [regex]::Match([string]$r.Content, '"status"\s*:\s*"([A-Za-z_]+)"')
    if (-not $m.Success) {
        # 拿不到 status 字段说明返回的不是 Actuator 健康文档（例如被 SPA fallback 顶掉）
        return [pscustomobject]@{ Up = $false; Status = 'NO_STATUS' }
    }
    $st = $m.Groups[1].Value
    return [pscustomobject]@{ Up = ($st -eq 'UP'); Status = $st }
}

function Test-HttpUp([int]$Port, [int]$TimeoutSec = 3) {
    return (Get-Health -Port $Port -TimeoutSec $TimeoutSec).Up
}

# ISSUE-041：端口在 Listen 不等于端口是"我们的"服务在 Listen。
# 8082 上跑着别的 Java 应用时，脚本会把别人的进程当成 trip-service 判 UP。
# 只用于状态展示，不用于启动闸门 —— CIM 查询偶发失败时不该把启动卡死。
# 返回 $true/$false 表示"确定是/不是本项目服务"，返回 $null 表示查不出来（CIM 失败等），
# 查不出来时不能当成"不是我们的"—— 那样会在状态表里误报占用。
function Test-PortIsOurs([int]$Port) {
    $owner = Get-PortPid $Port
    if (-not $owner) { return $null }
    try {
        $proc = Get-CimInstance Win32_Process -Filter ("ProcessId=" + $owner) -ErrorAction SilentlyContinue
    } catch { return $null }
    if (-not $proc -or -not $proc.CommandLine) { return $null }
    return ($proc.CommandLine -like '*-jar*' -and $proc.CommandLine -like ('*' + $Root + '*'))
}

# 只返回“本项目”的 Java 进程（命令行里带本项目根路径 + -jar），避免误杀其他应用
function Get-OurJava {
    try {
        $procs = Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue
    } catch { return @() }
    $rootPattern = '*' + $Root + '*'
    @($procs | Where-Object {
        $_.CommandLine -and ($_.CommandLine -like $rootPattern) -and ($_.CommandLine -like '*-jar*')
    })
}

# ---------------------------------------------------------------- 真实连通性探测
#
# ISSUE-041：基础设施此前只做 Test-Port（端口是否在 Listen）。MySQL 在 crash-recovery
# 期间端口已监听但拒绝连接，脚本却照样把 6 个服务丢出去（每个仅隔 700ms），
# 于是 6 个服务各自报"连不上数据库"，真正的错误淹没在噪音里。
function Get-MySqlExe {
    $cmd = Get-Command mysql -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    foreach ($base in @('C:\Program Files\MySQL', 'C:\Program Files (x86)\MySQL')) {
        if (-not (Test-Path $base)) { continue }
        $hit = Get-ChildItem $base -Recurse -Filter 'mysql.exe' -ErrorAction SilentlyContinue |
            Where-Object { $_.FullName -like '*\bin\mysql.exe' } |
            Select-Object -First 1 -ExpandProperty FullName
        if ($hit) { return $hit }
    }
    return $null
}

<#
    执行一条 MySQL 查询，返回非空行数组；连不上 / 没有客户端时返回 $null。
    口令经 MYSQL_PWD 进程环境变量传递，绝不写进命令行（与 ISSUE-040 同一原则：
    -p<口令> 会完整出现在命令行里，任务管理器 / WMI 都能读到）。
#>
function Invoke-MySqlRows([string]$Sql) {
    $exe = Get-MySqlExe
    if (-not $exe) { return $null }
    $pwd = if ($secrets.ContainsKey('MYSQL_PASSWORD')) { $secrets['MYSQL_PASSWORD'] }
           else { [Environment]::GetEnvironmentVariable('MYSQL_PASSWORD', 'Process') }
    # 空口令就删掉该变量（mysql 会按"不使用口令"连接），置空反而会带上一个空口令
    Set-InjectedEnv 'MYSQL_PWD' $(if ($pwd) { $pwd } else { $null })
    try {
        $raw = & $exe -h $MySqlHost -P $MySqlPort -u $MySqlUser --connect-timeout=5 -N -B -e $Sql 2>$null
        if ($LASTEXITCODE -ne 0) { return $null }
        $rows = @($raw | Where-Object { $_ -ne $null -and $_ -ne '' } | ForEach-Object { ([string]$_).Trim() })
        # 一元逗号不可省：PowerShell 会把数组"拆包"后逐元素写进输出流，
        # 单元素数组落到调用方手里就成了标量字符串，$rows[0] 取到的是首字符 't'
        # 而不是 'trip_planner' —— 数据库明明存在却报"不存在"，就是这么来的。
        return ,$rows
    } catch {
        return $null
    } finally {
        Restore-InjectedEnv -Name @('MYSQL_PWD')
    }
}

function Wait-MySqlReady {
    param([int]$TimeoutSec = 90)
    $exe = Get-MySqlExe
    if (-not $exe) {
        Write-Warn2 '未找到 mysql 客户端，无法做真实连通校验（退化为端口监听判断）'
        return (Test-Port $MySqlPort)
    }
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        $rows = Invoke-MySqlRows 'SELECT 1'
        if ($rows -and $rows[0] -eq '1') { return $true }
        Start-Sleep -Seconds 3
    }
    return $false
}

<#
    校验库与表是否存在。期望的表直接从 init-sql/01_schema.sql 解析，
    表结构演进时不用同步改脚本；缺失只告警不阻断 —— 缺表会在运行期报错，
    而"数据库根本连不上"才是会引发连锁启动失败的那一个，已由 Wait-MySqlReady 拦住。
#>
function Test-MySqlSchema {
    $db = ($MySqlDb -replace '[^A-Za-z0-9_]', '')
    $rows = Invoke-MySqlRows ("SELECT SCHEMA_NAME FROM information_schema.schemata WHERE SCHEMA_NAME = '" + $db + "'")
    if (-not $rows -or $rows[0] -ne $db) {
        Write-Bad ("数据库不存在: " + $db + "  （先执行 init-sql\01_schema.sql）")
        return $false
    }
    Write-Ok ("数据库存在: " + $db)

    $expected = @()
    $schemaFile = Join-Path $Root 'init-sql\01_schema.sql'
    if (Test-Path $schemaFile) {
        foreach ($line in Get-Content $schemaFile) {
            if ($line -match '(?i)CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?[`"\[]?([A-Za-z0-9_]+)') {
                $expected += $Matches[1]
            }
        }
    }
    if ($expected.Count -eq 0) { return $true }

    $have = Invoke-MySqlRows ("SELECT TABLE_NAME FROM information_schema.tables WHERE TABLE_SCHEMA = '" + $db + "'")
    if ($null -eq $have) { Write-Warn2 '无法读取表清单，跳过表校验'; return $true }
    $missing = @($expected | Where-Object { $have -notcontains $_ } | Sort-Object)
    if ($missing.Count -eq 0) {
        Write-Ok ("表齐全: " + $expected.Count + " 张")
    } else {
        Write-Warn2 ("缺少 " + $missing.Count + "/" + $expected.Count + " 张表: " + ($missing -join ', '))
        Write-Note '  执行 init-sql\01_schema.sql + 02_indexes.sql 补齐（缺表不会阻止启动，但相关接口会报 500）'
    }
    return $true
}

# Redis：端口在 Listen 不代表能应答。真正发一个 PING 读回包。
# +PONG = 正常；-NOAUTH = 活着但要求口令（docker-compose 的 redis 带 --requirepass），
# 也算就绪 —— 服务侧配了 REDIS_PASSWORD，鉴权失败是配置问题不是可用性问题。
function Test-RedisPing {
    try {
        $client = New-Object System.Net.Sockets.TcpClient
        $async  = $client.BeginConnect($RedisHost, $RedisPort, $null, $null)
        if (-not $async.AsyncWaitHandle.WaitOne(3000)) { $client.Close(); return $false }
        $client.EndConnect($async) | Out-Null
        $stream = $client.GetStream()
        $stream.ReadTimeout = 3000
        $bytes = [Text.Encoding]::ASCII.GetBytes("PING`r`n")
        $stream.Write($bytes, 0, $bytes.Length)
        $buf = New-Object byte[] 128
        $n = $stream.Read($buf, 0, 128)
        $client.Close()
        $resp = [Text.Encoding]::ASCII.GetString($buf, 0, $n)
        return ($resp -match '\+PONG' -or $resp -match 'NOAUTH')
    } catch { return $false }
}

# ---------------------------------------------------------------- 基础设施
function Ensure-Infra {
    Write-Title '检查基础设施'
    $infraOk = $true

    # 1) Windows 服务（应用实际连的是 3306 的本机 MySQL 与 6379 的本机 Redis）
    foreach ($svcName in @('MySQL80', 'MySQL', 'Redis')) {
        $svc = Get-Service -Name $svcName -ErrorAction SilentlyContinue
        if ($null -eq $svc) { continue }
        if ($svc.Status -ne 'Running') {
            try {
                Start-Service -Name $svcName -ErrorAction Stop
                Write-Ok ("Windows 服务已启动: " + $svcName)
            } catch {
                Write-Warn2 ("无法启动 Windows 服务 " + $svcName + " : " + $_.Exception.Message)
            }
        } else {
            Write-Ok ("Windows 服务运行中: " + $svcName)
        }
    }

    # 1a) MySQL：必须真的能建连接并查出结果，而不是端口在 Listen
    #     （crash-recovery 期间端口已 Listen 但拒绝连接，光看端口会放行）
    if (Wait-MySqlReady -TimeoutSec 90) {
        Write-Ok ("MySQL 可连接: " + $MySqlHost + ':' + $MySqlPort)
        if (-not (Test-MySqlSchema)) { $infraOk = $false }
    } else {
        Write-Bad ("MySQL 不可连接: " + $MySqlHost + ':' + $MySqlPort +
                   '（端口可能已在 Listen 但仍拒绝连接，常见于 crash-recovery）')
        $infraOk = $false
    }

    # 1b) Redis：真实 PING 回包
    if (Test-RedisPing) { Write-Ok ('Redis 可应答: ' + $RedisHost + ':' + $RedisPort) }
    else { Write-Warn2 ('Redis 无 PONG: ' + $RedisHost + ':' + $RedisPort + '（缓存/黑名单不可用，但不阻止启动）') }

    # 2) Docker（Kafka 规划任务队列必需）
    $docker = Get-Command docker -ErrorAction SilentlyContinue
    if (-not $docker) {
        Write-Warn2 '未找到 docker 命令，跳过容器检查（Kafka 需自行确认 :9092）'
        return $infraOk
    }

    $running = @()
    try { $running = @(docker ps --format '{{.Names}}') } catch { $running = @() }
    $missing = @($CoreContainers | Where-Object { $running -notcontains $_ })

    if ($missing.Count -eq 0) {
        Write-Ok 'Docker 容器运行中: zookeeper, kafka'
    } else {
        Write-Info ("启动 Docker 容器: " + ($missing -join ', '))
        Push-Location $Root
        try { docker compose up -d mysql redis zookeeper kafka | Out-Null } catch { Write-Warn2 $_.Exception.Message }
        Pop-Location
        $deadline = (Get-Date).AddSeconds(90)
        do {
            Start-Sleep -Seconds 3
            try { $running = @(docker ps --format '{{.Names}}') } catch { $running = @() }
            $missing = @($CoreContainers | Where-Object { $running -notcontains $_ })
        } while ($missing.Count -gt 0 -and (Get-Date) -lt $deadline)

        if ($missing.Count -eq 0) { Write-Ok 'Docker 依赖容器已就绪' }
        else { Write-Warn2 ("容器未就绪: " + ($missing -join ', ')) }
    }

    $kafkaDeadline = (Get-Date).AddSeconds(60)
    while (-not (Test-Port 9092) -and (Get-Date) -lt $kafkaDeadline) { Start-Sleep -Seconds 3 }
    if (Test-Port 9092) { Write-Ok 'Kafka 已监听 :9092' } else { Write-Warn2 'Kafka 未监听 :9092' }
    return $infraOk
}

# ---------------------------------------------------------------- 构建
function Get-MvnExe {
    if ($env:MVN_CMD -and (Test-Path $env:MVN_CMD)) { return @{ Kind = 'mvn'; Path = $env:MVN_CMD } }
    $cmd = Get-Command mvn.cmd -ErrorAction SilentlyContinue
    if ($cmd) { return @{ Kind = 'mvn'; Path = $cmd.Source } }

    # 目录结构: ~/.m2/wrapper/dists/<dist>/<hash>/apache-maven-x.y.z/bin/mvn.cmd
    $dist = Get-ChildItem (Join-Path $env:USERPROFILE '.m2\wrapper\dists') -Recurse -Filter 'mvn.cmd' -ErrorAction SilentlyContinue |
        Select-Object -First 1 -ExpandProperty FullName
    if ($dist) { return @{ Kind = 'mvn'; Path = $dist } }

    $wrapper = Join-Path $Root '.mvn\wrapper\maven-wrapper.jar'
    if (Test-Path $wrapper) { return @{ Kind = 'wrapper'; Path = $wrapper } }
    return $null
}

function Get-WrapperJar {
    return (Join-Path $Root '.mvn\wrapper\maven-wrapper.jar')
}

function Build-Backend {
    Write-Title '构建后端 (mvn -o package -DskipTests)'
    $mvn = Get-MvnExe
    $java = Get-JavaExe
    $wrapperJar = Get-WrapperJar

    # ISSUE-055：系统没有 Maven 时只剩 wrapper 这条路，而 wrapper 的引导 jar 是随仓库
    # 分发的（.gitignore 里为它开了例外）。旧逻辑在这里直接 `java -cp <jar>`，jar 一旦
    # 缺失只会得到一句 "Could not find or load main class" —— 用户根本无从判断该去装
    # Maven 还是仓库不完整。先把路堵死在明处。
    if (-not $mvn -or $mvn.Kind -ne 'mvn') {
        if (-not (Test-Path $wrapperJar)) {
            Write-Bad '未找到可用的 Maven，也未找到 .mvn\wrapper\maven-wrapper.jar'
            Write-Info '二选一即可：'
            Write-Info '  1) 安装 Maven 3.8+（mvn 进入 PATH），或先设置 $env:MVN_CMD 指向 mvn.cmd'
            Write-Info ('  2) 恢复仓库自带的引导 jar：git checkout -- .mvn\wrapper\maven-wrapper.jar')
            Write-Info '     （该 jar 应随仓库分发；若 clone 后就不存在，说明 .gitignore 又把它排除了）'
            Restore-InjectedEnv
            exit 1
        }
        if (-not $java) {
            Write-Bad '找不到 Java，无法用 Maven Wrapper 构建，请先安装 JDK 21'
            Restore-InjectedEnv
            exit 1
        }
    }

    Push-Location $Root
    try {
        if ($mvn -and $mvn.Kind -eq 'mvn') {
            Write-Info ("使用 Maven: " + $mvn.Path)
            & $mvn.Path -o -q package -DskipTests
        } else {
            Write-Info ("使用 Maven Wrapper: " + $wrapperJar)
            # -D 参数必须整体加引号，否则 PowerShell 会把它拆成多个参数
            & $java "-Dmaven.multiModuleProjectDirectory=$Root" -cp $wrapperJar org.apache.maven.wrapper.MavenWrapperMain -o -q package -DskipTests
        }
        if ($LASTEXITCODE -eq 0) { Write-Ok '后端构建完成' }
        else { Write-Bad ("后端构建失败，exit=" + $LASTEXITCODE); Restore-InjectedEnv; exit 1 }
    } finally {
        Pop-Location
    }
}

function Build-Frontend {
    Write-Title '构建前端 (npm run build → gateway static)'
    $feDir = Join-Path $Root 'frontend-new'
    Push-Location $feDir
    try {
        npm run build
        if ($LASTEXITCODE -ne 0) { Write-Bad '前端构建失败'; Restore-InjectedEnv; exit 1 }
    } finally { Pop-Location }

    $dist   = Join-Path $Root 'frontend-new\dist'
    $static = Join-Path $Root 'gateway\src\main\resources\static'
    # 注意：本机 robocopy 不支持 /NJW（会报“无效参数 #8”并以 16 退出）
    robocopy $dist $static /MIR /NFL /NDL /NJH /NJS /NP | Out-Null
    if ($LASTEXITCODE -ge 8) { Write-Bad ('robocopy 失败 exit=' + $LASTEXITCODE); Restore-InjectedEnv; exit 1 }
    Write-Ok '前端静态资源已同步到 gateway/static'
}

# ---------------------------------------------------------------- 启停
function Stop-OurServices {
    Write-Title '停止本项目 Java 服务'
    $procs = Get-OurJava
    if ($procs.Count -eq 0) {
        Write-Ok '没有正在运行的 TripForge Java 进程'
        return
    }
    foreach ($p in $procs) {
        try {
            Stop-Process -Id $p.ProcessId -Force -ErrorAction Stop
            Write-Ok ('已停止 PID ' + $p.ProcessId + ' : ' + (($p.CommandLine -split '--server\.port=')[1] -split '\s')[0])
        } catch {
            Write-Warn2 ('停止 PID ' + $p.ProcessId + ' 失败: ' + $_.Exception.Message)
        }
    }

    $deadline = (Get-Date).AddSeconds(25)
    foreach ($s in $Services) {
        while ((Test-Port $s.Port) -and (Get-Date) -lt $deadline) { Start-Sleep -Milliseconds 500 }
        if (Test-Port $s.Port) { Write-Warn2 ('端口仍被占用: ' + $s.Port) }
    }
    Write-Ok '停止完成'
}

# ---------------------------------------------------------------- 日志归档
#
# ISSUE-041：原来启动前 Remove-Item 直接删掉上次的 stdout / stderr / spring 日志，
# 而"上次为什么崩"恰好就写在里面 —— 每次重启都把唯一的证据抹掉。
# 改成按时间戳归档到 logs\archive\，并只保留最近几份，避免无限增长。
function Archive-Log([string]$Path) {
    if (-not (Test-Path $Path)) { return }
    $arcDir = Join-Path $LogDir 'archive'
    if (-not (Test-Path $arcDir)) { New-Item -ItemType Directory -Path $arcDir | Out-Null }
    $base   = [IO.Path]::GetFileNameWithoutExtension($Path)
    $ext    = [IO.Path]::GetExtension($Path)
    $stamp  = (Get-Item $Path).LastWriteTime.ToString('yyyyMMdd-HHmmss')
    $dest   = Join-Path $arcDir ($base + '-' + $stamp + $ext)
    # 同一秒内重复归档加序号 —— 直接覆盖又变成"删证据"了
    $n = 1
    while (Test-Path $dest) { $dest = Join-Path $arcDir ($base + '-' + $stamp + '-' + $n + $ext); $n++ }
    try { Move-Item $Path $dest -Force -ErrorAction Stop } catch { }
}

function Prune-Archives([int]$Keep = 5) {
    $arcDir = Join-Path $LogDir 'archive'
    if (-not (Test-Path $arcDir)) { return }
    Get-ChildItem $arcDir -File | Group-Object { ($_.Name -replace '-\d{8}-\d{6}(-\d+)?', '') } |
        ForEach-Object {
            $_.Group | Sort-Object LastWriteTime -Descending | Select-Object -Skip $Keep |
                ForEach-Object { Remove-Item $_.FullName -Force -ErrorAction SilentlyContinue }
        }
}

function Start-Services {
    Write-Title '启动服务'

    if (-not (Test-Path $LogDir)) { New-Item -ItemType Directory -Path $LogDir | Out-Null }

    $java = Get-JavaExe
    if (-not $java) {
        Write-Bad '未找到 Java 21，请设置 JAVA_HOME'
        Restore-InjectedEnv
        exit 1
    }
    Write-Info ('Java: ' + $java)

    # 除智谱 Key 外的密钥写进本进程环境：后面每次 Start-Process 创建子进程时，
    # 子进程会继承走一份环境快照（不进命令行）
    foreach ($k in $allowedEnvKeys) {
        if ($llmOnlyKeys -contains $k) { continue }
        if (-not $secrets.ContainsKey($k)) { continue }
        Set-InjectedEnv $k $secrets[$k]
    }

    # 每层一个等待预算：总额仍是 $WaitSeconds，但被依赖方卡住时不会把后面的预算吃光
    $tierTimeout = [Math]::Max(45, [int]($WaitSeconds / $StartTiers.Count))
    $allOk = $true

    foreach ($tier in $StartTiers) {
        Write-Info ('启动层: ' + ($tier -join ', '))
        $launched = @()

        foreach ($s in @($Services | Where-Object { $tier -contains $_.Name })) {
            $moduleDir = Join-Path $Root $s.Name
            $jar       = Join-Path $moduleDir ('target\' + $s.Name + $JarSuffix)

            if (-not (Test-Path $jar)) {
                Write-Bad ($s.Name + ' jar 不存在: ' + $jar + '  （加 -Build 先构建）')
                $allOk = $false
                continue
            }
            if (Test-Port $s.Port) {
                Write-Warn2 ($s.Name + ' 端口 ' + $s.Port + ' 已在监听，跳过（如需重启请用 -Action restart）')
                continue
            }

            # 智谱 Key 只在这个服务的启动窗口内注入，用完立刻撤 —— 其它服务拿不到，
            # 即便它们被攻破也读不到这个 Key（原来用 -D 传时同样只有 plan-service 拿到）
            if ($s.Llm) {
                foreach ($k in $llmOnlyKeys) {
                    if ($secrets.ContainsKey($k)) { Set-InjectedEnv $k $secrets[$k] }
                }
            }

            # Spring 自身日志单独落盘，便于事后排查（stdout 文件可能因块缓冲延迟出现）
            # 注意：JVM 参数必须放在 -jar 之前，否则会被当成程序参数被 Spring 忽略
            # 密钥【不在这里传】：-D 会进入 java.exe 完整命令行，任务管理器 / WMI /
            # wmic 都能读到明文；一律改为上面的进程环境变量注入。
            $springLog = Join-Path $LogDir ($s.Name + '-spring.log')
            if ($springLog -match '\s') {
                $logArg = ('-Dlogging.file.name="' + $springLog + '"')
            } else {
                $logArg = ('-Dlogging.file.name=' + $springLog)
            }

            $jvmArgs = @(
                '-Dfile.encoding=UTF-8',
                '-Dsun.jnu.encoding=UTF-8',
                $logArg
            )
            $javaArgs = $jvmArgs + @('-jar', $jar, ('--server.port=' + $s.Port))

            $outLog = Join-Path $LogDir ($s.Name + '.log')
            $errLog = Join-Path $LogDir ($s.Name + '.err.log')
            # 归档而不是删除：上一轮为什么崩，就写在这三个文件里
            Archive-Log $outLog
            Archive-Log $errLog
            Archive-Log $springLog

            try {
                Start-Process -FilePath $java -ArgumentList $javaArgs `
                    -WorkingDirectory $moduleDir `
                    -WindowStyle Hidden `
                    -RedirectStandardOutput $outLog `
                    -RedirectStandardError $errLog -ErrorAction Stop | Out-Null
                Write-Ok ($s.Name + ' 已启动 → http://localhost:' + $s.Port + '   日志: logs\' + $s.Name + '-spring.log')
                $launched += $s.Name
            } catch {
                Write-Bad ($s.Name + ' 启动失败: ' + $_.Exception.Message)
                $allOk = $false
            }
            # 子进程已在 Start-Process 创建时复制走环境快照，此后再改本进程环境不影响它
            if ($s.Llm) { Restore-InjectedEnv -Name $llmOnlyKeys }
            Start-Sleep -Milliseconds 700
        }

        # 本层必须真的就绪才进入下一层（ISSUE-041：原来只 sleep 700ms 就往下丢下一个）
        if ($launched.Count -eq 0) { continue }
        $pending = Wait-Health -Timeout $tierTimeout -Names $launched `
            -Label ('等待 ' + ($launched -join ', ') + ' 就绪')
        if ($pending.Count -gt 0) {
            Write-Bad ('以下服务未在 ' + $tierTimeout + ' 秒内就绪，停止启动后续依赖层: ' + ($pending -join ', '))
            $allOk = $false
            break
        }
    }

    Prune-Archives
    return $allOk
}

function Wait-Health {
    param([int]$Timeout, [string[]]$Names = @(), [string]$Label = '')
    $targets = if ($Names.Count -gt 0) { @($Services | Where-Object { $Names -contains $_.Name }) } else { $Services }
    Write-Title (($(if ($Label) { $Label } else { '等待服务就绪' })) + ' (最多 ' + $Timeout + ' 秒)')

    $deadline = (Get-Date).AddSeconds($Timeout)
    $pending  = @{}
    foreach ($s in $targets) { $pending[$s.Name] = $true }
    $tick = 0

    while ($pending.Count -gt 0 -and (Get-Date) -lt $deadline) {
        foreach ($s in $targets) {
            if (-not $pending.ContainsKey($s.Name)) { continue }
            if ((Test-Port $s.Port) -and (Test-HttpUp $s.Port)) {
                $pending.Remove($s.Name)
                Write-Ok ($s.Name + '  UP  :' + $s.Port)
            }
        }
        if ($pending.Count -eq 0) { break }
        $tick++
        if ($tick % 3 -eq 0) {
            $names = ($pending.Keys | Sort-Object) -join ', '
            Write-Note ('等待中 (' + [int]((Get-Date) - $deadline.AddSeconds(-$Timeout)).TotalSeconds + 's): ' + $names)
        }
        Start-Sleep -Seconds 3
    }

    # 超时后把"实际拿到的状态"报出来，而不是只说一句"未就绪" ——
    # 端口在 Listen 但 /actuator/health 回 DOWN，与端口根本没起，是两种完全不同的故障
    foreach ($n in @($pending.Keys | Sort-Object)) {
        $s = $targets | Where-Object { $_.Name -eq $n } | Select-Object -First 1
        $listening = Test-Port $s.Port
        $st = if ($listening) { '监听中，health=' + (Get-Health $s.Port).Status } else { '端口未监听' }
        Write-Bad ($n + ' :' + $s.Port + ' 未就绪（' + $st + '）')
    }
    return @($pending.Keys)
}

function Show-Status {
    Write-Title '服务状态'
    $allUp = $true
    $rows = @()
    $foreign = @()
    foreach ($s in $Services) {
        $listening = Test-Port $s.Port
        $health    = if ($listening) { Get-Health $s.Port } else { $null }
        $http      = ($health -and $health.Up)
        $ours      = if ($listening) { Test-PortIsOurs $s.Port } else { $null }
        $pid2      = if ($listening) { Get-PortPid $s.Port } else { $null }

        # 就绪（health 端点说 UP）与归属（端口是不是我们的进程）是两件事，分开呈现：
        # 合成一个字段时，CIM 查询偶发失败会把健康的服务误判成"被占用"
        $state = if ($http) {
            if ($ours -eq $false) { 'UP(端口归属可疑)' } else { 'UP' }
        } elseif ($listening) {
            'LISTEN(health=' + $health.Status + ')'
        } else {
            'DOWN'
        }
        if (-not $http) { $allUp = $false }
        if ($ours -eq $false) { $foreign += ($s.Name + ':' + $s.Port) }
        $rows += [pscustomobject]@{
            服务 = $s.Name
            端口 = $s.Port
            PID  = $pid2
            状态 = $state
        }
    }
    $rows | Format-Table -AutoSize | Out-String | Write-Host
    if ($foreign.Count -gt 0) {
        Write-Warn2 ('以下端口上跑的不是本项目的进程（可能是残留或别的应用占用）: ' + ($foreign -join ', '))
    }
    if ($allUp) { Write-Ok '全部服务正常' } else { Write-Warn2 '存在未就绪的服务' }
    return $allUp
}

function Open-Browser {
    if ($NoBrowser) { return }
    try { Start-Process 'http://localhost:8086' } catch { Write-Warn2 ('打开浏览器失败: ' + $_.Exception.Message) }
}

function Show-Summary {
    Write-Host ""
    Write-Host '===== 完成 =====' -ForegroundColor White
    Write-Host '  前端(网关) : http://localhost:8086'
    Write-Host '  Auth       : http://localhost:8081'
    Write-Host '  Trip       : http://localhost:8082'
    Write-Host '  Plan       : http://localhost:8083'
    Write-Host '  Worker     : http://localhost:8084'
    Write-Host '  Notification: http://localhost:8085'
    Write-Host '  日志目录    : ' $LogDir
    Write-Host '  停止服务    : .\start-all.ps1 -Action stop' -ForegroundColor DarkGray
    Write-Host ""
}

# 日志文件为 UTF-8（JVM 已带 -Dfile.encoding=UTF-8），PS5.1 的 Get-Content 缺省按 ANSI 解码会产生乱码，这里强制 UTF-8
function Show-Tail {
    param([int]$Lines = 60)
    $names = if ($Service) { @($Service) } else { @($Services | ForEach-Object { $_.Name }) }
    foreach ($n in $names) {
        $springLog = Join-Path $LogDir ($n + '-spring.log')
        $outLog    = Join-Path $LogDir ($n + '.log')
        $path = if (Test-Path $springLog) { $springLog } elseif (Test-Path $outLog) { $outLog } else { $null }
        if (-not $path) { Write-Warn2 ($n + ': 无日志文件'); continue }
        Write-Host ('===== ' + (Split-Path $path -Leaf) + ' (末 ' + $Lines + ' 行) =====') -ForegroundColor Cyan
        Get-Content -Path $path -Encoding UTF8 -Tail $Lines | Write-Host
    }
}

# ---------------------------------------------------------------- 主流程
$sw = [System.Diagnostics.Stopwatch]::StartNew()

# 单一出口：所有分支只决定 $exitCode，密钥还原统一在最后做（提前 exit 会漏掉还原）
$exitCode = 0

switch ($Action) {
    'status' {
        $ok = Show-Status
        $exitCode = if ($ok) { 0 } else { 1 }
    }

    'tail' {
        Show-Tail -Lines 60
        $exitCode = 0
    }

    'stop' {
        Stop-OurServices
        Show-Status | Out-Null
        $exitCode = 0
    }

    'restart' {
        Stop-OurServices
        # 与 start 相同的构建顺序：前端 → 同步 static → 打包后端
        if ($BuildFrontend) { Build-Frontend }
        if ($Build -or $BuildFrontend) { Build-Backend }

        # ISSUE-041：基础设施未就绪时不再硬着头皮启动 —— 那是 6 个服务连锁失败的开端
        $infraOk = $true
        if (-not $SkipInfra) { $infraOk = Ensure-Infra } else { Write-Note '已跳过基础设施检查 (-SkipInfra)' }
        if (-not $infraOk) {
            Write-Bad '基础设施未就绪，已中止启动（确认无碍后可用 -SkipInfra 强制启动）'
            $exitCode = 1
        } else {
            # Start-Services 内部已按依赖分层、每层等到真的 UP 才继续
            Start-Services | Out-Null
            $pending = Wait-Health -Timeout 30 -Label '复核全部服务'
            $ok = Show-Status
            if ($pending.Count -gt 0) { Write-Warn2 ('未就绪: ' + ($pending -join ', ') + '，可查看 logs\*.log 与 logs\*.err.log') }
            Show-Summary
            if ($ok) { Open-Browser }
            $exitCode = if ($ok) { 0 } else { 1 }
        }
    }

    default {
        # ---- start ----
        $missingJar = @($Services | Where-Object {
            -not (Test-Path (Join-Path $Root ($_.Name + '\target\' + $_.Name + $JarSuffix)))
        })
        $needBackend = $Build -or $BuildFrontend -or ($missingJar.Count -gt 0)

        # jar 正在被运行中的服务占用会导致打包失败（Unable to rename *.jar），先停再建
        if ($needBackend -and (Get-OurJava).Count -gt 0) {
            Write-Note '构建前先停止本项目服务（避免 jar 被占用导致打包失败）'
            Stop-OurServices
        }
        if ($missingJar.Count -gt 0 -and -not $Build) {
            Write-Note ('jar 缺失: ' + (($missingJar | ForEach-Object { $_.Name }) -join ', ') + ' → 自动构建')
        }

        # 顺序固定：前端构建 → 同步 static → 打包后端，新静态资源才会进 gateway jar
        if ($BuildFrontend) { Build-Frontend }
        if ($needBackend) { Build-Backend }

        # ISSUE-041：基础设施未就绪时不再硬着头皮启动 —— 数据库连不上就批量起 6 个服务，
        # 只会得到 6 份"连不上数据库"的日志，真正的故障被噪音淹没
        $infraOk = $true
        if (-not $SkipInfra) { $infraOk = Ensure-Infra } else { Write-Note '已跳过基础设施检查 (-SkipInfra)' }
        if (-not $infraOk) {
            Write-Bad '基础设施未就绪，已中止启动（确认无碍后可用 -SkipInfra 强制启动）'
            $exitCode = 1
        } else {
            # Start-Services 内部已按依赖分层、每层等到真的 UP 才继续
            Start-Services | Out-Null
            $pending = Wait-Health -Timeout 30 -Label '复核全部服务'
            $ok = Show-Status
            if ($pending.Count -gt 0) {
                Write-Warn2 ('未就绪: ' + ($pending -join ', '))
                Write-Note ('查看日志: logs\' + (($pending | Select-Object -First 1) + '.err.log'))
            }
            Show-Summary
            Write-Host ('  耗时 ' + [int]$sw.Elapsed.TotalSeconds + ' 秒') -ForegroundColor DarkGray
            if ($ok) { Open-Browser }
            $exitCode = if ($ok) { 0 } else { 1 }
        }
    }
}

# 密钥用完即撤：还原成注入前的值（子进程各持一份环境快照，不受影响）
Restore-InjectedEnv
exit $exitCode
