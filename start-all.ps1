<#
.SYNOPSIS
    TripForge 一键启动脚本（Windows / PowerShell 5.1+）

.DESCRIPTION
    一条命令把整个项目跑起来：
        基础设施检查 → 构建（缺 jar 时）→ 分层启动 6 个服务 → 健康检查 → 打开浏览器

    设计约定（每条都是踩过坑才写死的，改动前先看注释）：
      · 就绪只认 /actuator/health 且正文含 "status":"UP"，绝不回退到别的路径
        —— gateway 的 SPA fallback 对任何路径都回 200，回退等于把故障判成健康
      · 密钥走【进程环境变量】注入子进程，不进 java.exe 命令行
        —— 命令行任何本地用户都能通过任务管理器 / WMI 读到明文
      · 启动按依赖分 4 层，每层真的 UP 才启动下一层
      · 重启不删旧日志，按时间戳归档到 logs\archive\
      · 构建先离线、失败再联网：离线失败几乎唯一的原因就是本地仓库缺插件依赖，
        联网补一次之后再跑仍走离线（首次 package 必须联网一次，之后全离线）

.PARAMETER Action
    start   基础设施 + 构建 + 分层启动 + 健康检查（默认）
    stop    只停本项目的 Java 进程
    restart stop 后重新 start
    status  只看 6 个服务状态，不做任何变更
    logs    按 UTF-8 查看服务日志（配合 -Service），tail 是它的别名

.PARAMETER Service
    配合 -Action logs：只看指定服务（如 plan-service）；缺省看全部

.PARAMETER Build
    强制重新打包后端（jar 缺失时本来就会自动构建，一般不需要）

.PARAMETER BuildFrontend
    构建前端并把 dist 镜像同步到 gateway/src/main/resources/static（改了前端才需要）

.PARAMETER SkipInfra
    跳过基础设施检查 —— 只有在"故意不带数据库跑"时才用

.PARAMETER NoBrowser
    启动完成后不自动打开浏览器

.PARAMETER WaitSeconds
    启动等待总预算（默认 180 秒，按依赖层分配，被依赖方卡住不会吃光后面的预算）

.PARAMETER Lines
    配合 -Action logs：每个服务显示末尾多少行（默认 80）

.EXAMPLE
    .\start-all.ps1
    .\start-all.ps1 -BuildFrontend -Build
    .\start-all.ps1 -Action status
    .\start-all.ps1 -Action logs -Service plan-service
#>
[CmdletBinding()]
param(
    [ValidateSet('start', 'stop', 'restart', 'status', 'logs', 'tail')]
    [string]$Action = 'start',

    [string]$Service = '',

    [switch]$Build,
    [switch]$BuildFrontend,
    [switch]$SkipInfra,
    [switch]$NoBrowser,

    [int]$WaitSeconds = 180,
    [int]$Lines = 80
)

$Root      = Split-Path -Parent $MyInvocation.MyCommand.Path
$JarSuffix = '-1.0.0-SNAPSHOT.jar'
$LogDir    = Join-Path $Root 'logs'
$EnvFile   = Join-Path $Root '.env'

# 服务清单：端口与后端 application.yml 的 --server.port 保持一致
$Services = @(
    @{ Name = 'auth-service';         Port = 8081; Llm = $false },
    @{ Name = 'trip-service';         Port = 8082; Llm = $false },
    @{ Name = 'plan-service';         Port = 8083; Llm = $true  },
    @{ Name = 'planning-worker';      Port = 8084; Llm = $false },
    @{ Name = 'notification-service'; Port = 8085; Llm = $false },
    @{ Name = 'gateway';              Port = 8086; Llm = $false }
)

# 启动分层：被依赖方必须先真的 UP，才启动依赖方。
# 6 个服务一起丢出去时，下游还没起来上游就开始注册/拉路由/建连接池，
# 失败信息互相掩盖 —— 谁先崩全看运气。
# auth 最先（其它服务都要拿它的公钥验签）→ trip/plan → worker/notification → gateway 收口。
$StartTiers = @(
    @('auth-service'),
    @('trip-service', 'plan-service'),
    @('planning-worker', 'notification-service'),
    @('gateway')
)

# Kafka 由 Docker 托管；compose 里的 mysql/redis 映射的是 3307/6380，
# 本机跑的是系统的 MySQL80 / Redis 服务（3306/6379），所以绝不一起 up，免得搞混两套实例。
$KafkaContainers = @('trip-planner-zookeeper', 'trip-planner-kafka')

# Redis 是否要求口令：由实际探测（PING 是否回 -NOAUTH）决定，不能看 .env 里有没有写。
# 本机 Windows Redis 服务默认无 requirepass，而 compose 里的 redis 带 --requirepass ——
# 两边都可能出现，写死任何一边都会让另一边的服务连不上 Redis。
$RedisNeedsPassword = $false
$RedisProbed = $false

# ============================================================ 密钥装载
#
# 密钥一律走【进程环境变量】注入子进程，绝不出现在命令行里。
# .env 不入库；白名单只取服务真正会读的密钥，避免把上百个无关配置灌进进程环境。
$allowedEnvKeys = @(
    'AMAP_API_KEY', 'AMAP_API_SECRET',
    'BAIDU_API_KEY', 'BAIDU_API_SECRET',
    'ZHIPU_API_KEY', 'LLM_API_KEY',
    'MYSQL_PASSWORD', 'GATEWAY_INTERNAL_TOKEN', 'REDIS_PASSWORD'
)
# 智谱 Key 只给 plan-service，其余服务拿不到
$llmOnlyKeys = @('ZHIPU_API_KEY', 'LLM_API_KEY')

$secrets = @{}
if (Test-Path $EnvFile) {
    # .env 是 GBK 编码，PS 5.1 的 Get-Content 缺省按 ANSI 解码正好匹配；键值都是 ASCII，取值不受影响
    foreach ($line in Get-Content $EnvFile) {
        if ($line -match '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$' -and $allowedEnvKeys -contains $Matches[1]) {
            $secrets[$Matches[1]] = $Matches[2].Trim()
        }
    }
}
# 智谱 Key 在 plan-service 里有两个别名（llm.api-key / zhipu.api-key），
# .env 常只写一个 —— 双向补齐，否则 AI 规划因 Key 为空直接失败
if (-not $secrets['LLM_API_KEY']   -and $secrets['ZHIPU_API_KEY']) { $secrets['LLM_API_KEY']   = $secrets['ZHIPU_API_KEY'] }
if (-not $secrets['ZHIPU_API_KEY'] -and $secrets['LLM_API_KEY'])   { $secrets['ZHIPU_API_KEY'] = $secrets['LLM_API_KEY'] }

# 注入前的原值：脚本结束时还原，免得在交互式会话里跑完留下一堆明文环境变量
$injectedEnv = [ordered]@{}
function Set-InjectedEnv([string]$Name, [string]$Value) {
    if (-not $injectedEnv.Contains($Name)) {
        $injectedEnv[$Name] = [Environment]::GetEnvironmentVariable($Name, 'Process')
    }
    # 空值一律按"摘掉这个变量"处理：传 "" 会把空串真的写进环境，
    # 而 Spring 侧 ${XXX:} 占位符对"空串"和"不存在"并不总等价
    if ([string]::IsNullOrEmpty($Value)) { $Value = $null }
    [Environment]::SetEnvironmentVariable($Name, $Value, 'Process')
}
function Restore-InjectedEnv {
    param([string[]]$Name = @())
    $keys = if ($Name.Count -gt 0) { $Name } else { @($injectedEnv.Keys) }
    foreach ($k in $keys) {
        if (-not $injectedEnv.Contains($k)) { continue }
        # 原本不存在的变量还原成 $null，等效于删除
        [Environment]::SetEnvironmentVariable($k, $injectedEnv[$k], 'Process')
    }
    if ($Name.Count -eq 0) { $injectedEnv.Clear() }
}

# ============================================================ 环境自愈
#
# 环境块里若存在【仅大小写不同的重复变量】（典型来源：不同工具把 http_proxy 与
# HTTP_PROXY 各写了一次），PowerShell 的 env: 驱动器会整体抛"已添加了具有相同键的项"，
# 而 Start-Process 创建子进程时需要克隆环境 → 直接一个子进程都建不起来。
# 现象是 6 个服务全都不启动，报错却只说"已添加项"，完全看不出是环境问题。
#
# 修复只作用于【本进程】：同名只保留一份，系统 / 用户级设置一概不动。
function Get-EnvDuplicateNames {
    # 绕开坏掉的 env: 驱动器，直接从 Win32 拿进程原始环境块里的变量名
    if (-not ('TripForge.EnvProbe' -as [type])) {
        Add-Type -Namespace TripForge -Name EnvProbe -MemberDefinition @'
[DllImport("kernel32.dll", SetLastError = true)]
public static extern IntPtr GetEnvironmentStringsW();
[DllImport("kernel32.dll", SetLastError = true)]
public static extern bool FreeEnvironmentStringsW(IntPtr block);
'@
    }
    $block = [TripForge.EnvProbe]::GetEnvironmentStringsW()
    if ($block -eq [IntPtr]::Zero) { return @() }

    $names = New-Object 'System.Collections.Generic.List[string]'
    try {
        $p = $block
        while ($true) {
            $s = [Runtime.InteropServices.Marshal]::PtrToStringUni($p)
            if ([string]::IsNullOrEmpty($s)) { break }
            $names.Add(($s -split '=', 2)[0])
            $p = [IntPtr]::Add($p, ($s.Length + 1) * 2)
        }
    } finally {
        [TripForge.EnvProbe]::FreeEnvironmentStringsW($block) | Out-Null
    }
    return @($names | Group-Object { $_.ToLowerInvariant() } | Where-Object { $_.Count -gt 1 } | ForEach-Object { $_.Group })
}

function Repair-ProcessEnv {
    try { $null = Get-ChildItem env: -ErrorAction Stop; return $true } catch { }

    Write-Warn2 '环境块里存在仅大小写不同的重复变量（会导致子进程无法创建），正在修复'
    $dupes = @(Get-EnvDuplicateNames)
    Write-Note ('重复变量: ' + (($dupes | Sort-Object) -join ', '))

    $values = @{}
    foreach ($name in $dupes) {
        $lower = $name.ToLowerInvariant()
        # 删除前先留一份值，免得把工具链依赖的代理设置整个丢掉
        if (-not $values.ContainsKey($lower)) { $values[$lower] = [Environment]::GetEnvironmentVariable($name, 'Process') }
        [Environment]::SetEnvironmentVariable($name, $null, 'Process')
    }
    foreach ($lower in $values.Keys) {
        if ($null -ne $values[$lower]) { [Environment]::SetEnvironmentVariable($lower.ToUpperInvariant(), $values[$lower], 'Process') }
    }

    try { $null = Get-ChildItem env: -ErrorAction Stop }
    catch {
        Write-Bad '环境修复失败，子进程仍然无法创建 —— 请在新终端里重跑本脚本'
        return $false
    }
    Write-Ok '环境已修复（仅本次运行）'
    return $true
}

# ============================================================ 输出
function Write-Info([string]$Msg)  { Write-Host $Msg -ForegroundColor Cyan }
function Write-Ok([string]$Msg)    { Write-Host ('  [OK] ' + $Msg) -ForegroundColor Green }
function Write-Note([string]$Msg)  { Write-Host ('  [--] ' + $Msg) -ForegroundColor DarkGray }
function Write-Warn2([string]$Msg) { Write-Host ('  [!!] ' + $Msg) -ForegroundColor Yellow }
function Write-Bad([string]$Msg)   { Write-Host ('  [XX] ' + $Msg) -ForegroundColor Red }
function Write-Title([string]$Msg) { Write-Host ''; Write-Host ('===== ' + $Msg + ' =====') -ForegroundColor White }

# ============================================================ 基础探测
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
            Where-Object { Test-Path $_ } | Select-Object -First 1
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

<#
    就绪判定：只认 /actuator/health，且必须解析出 "status":"UP"。

    不能"拿不到 health 就试别的路径"：gateway 的 spaFallbackFilter 对任意非
    /api|/ws|/actuator 路径恒返回 200 + index.html，于是 health 返回 503（DOWN）后
    回退到 / 拿到 200 —— 熔断开路、下游全挂时 gateway 照样被判 UP，
    故障被 exit 0 掩盖，是最难排的那种"看起来一切正常"。
#>
function Get-Health([int]$Port, [int]$TimeoutSec = 3) {
    $url = 'http://localhost:' + $Port + '/actuator/health'
    try {
        # 必须显式 $req.Proxy = $null：机器上只要存在 http_proxy / HTTPS_PROXY，
        # Invoke-WebRequest 及默认 WebProxy 会把 localhost 的请求也发给代理，
        # 于是"服务明明 UP、脚本一路判 DOWN"（本机 curl 同样要 --noproxy '*' 才通）
        $req = [System.Net.HttpWebRequest]::Create($url)
        $req.Proxy = $null
        $req.Timeout = $TimeoutSec * 1000
        $req.ReadWriteTimeout = $TimeoutSec * 1000
        $resp = $req.GetResponse()
        $code = [int]$resp.StatusCode
        $body = (New-Object IO.StreamReader($resp.GetResponseStream())).ReadToEnd()
        $resp.Close()
    } catch [System.Net.WebException] {
        $r = $_.Exception.Response
        if ($r) { return [pscustomobject]@{ Up = $false; Status = ('HTTP' + [int]$r.StatusCode) } }
        return [pscustomobject]@{ Up = $false; Status = 'DOWN' }
    } catch {
        return [pscustomobject]@{ Up = $false; Status = 'DOWN' }
    }
    if ($code -ne 200) { return [pscustomobject]@{ Up = $false; Status = ('HTTP' + $code) } }
    $m = [regex]::Match($body, '"status"\s*:\s*"([A-Za-z_]+)"')
    # 拿不到 status 说明返回的不是 Actuator 健康文档（例如被 SPA fallback 顶掉）
    if (-not $m.Success) { return [pscustomobject]@{ Up = $false; Status = 'NO_STATUS' } }
    $st = $m.Groups[1].Value
    return [pscustomobject]@{ Up = ($st -eq 'UP'); Status = $st }
}

# 端口在 Listen ≠ 端口上跑的是"我们的"服务。只用于状态展示，不用于启动闸门
# （CIM 查询偶发失败，不该把启动卡死）。返回 $null 表示查不出来，此时不能当成"不是我们的"。
function Test-PortIsOurs([int]$Port) {
    $owner = Get-PortPid $Port
    if (-not $owner) { return $null }
    try { $proc = Get-CimInstance Win32_Process -Filter ('ProcessId=' + $owner) -ErrorAction SilentlyContinue } catch { return $null }
    if (-not $proc -or -not $proc.CommandLine) { return $null }
    return ($proc.CommandLine -like '*-jar*' -and $proc.CommandLine -like ('*' + $Root + '*'))
}

# 只认"命令行里带本项目根路径 + -jar"的 java 进程，避免误杀别的应用
function Get-OurJava {
    try { $procs = Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue } catch { return @() }
    $rootPattern = '*' + $Root + '*'
    return @($procs | Where-Object {
        $_.CommandLine -and ($_.CommandLine -like $rootPattern) -and ($_.CommandLine -like '*-jar*')
    })
}

# ============================================================ 基础设施
$MySqlHost = if ($env:MYSQL_HOST)     { $env:MYSQL_HOST }     else { 'localhost' }
$MySqlPort = if ($env:MYSQL_PORT)     { [int]$env:MYSQL_PORT } else { 3306 }
$MySqlDb   = if ($env:MYSQL_DATABASE) { $env:MYSQL_DATABASE } else { 'trip_planner' }
$MySqlUser = if ($env:MYSQL_USER)     { $env:MYSQL_USER }     else { 'root' }
$RedisHost = if ($env:REDIS_HOST)     { $env:REDIS_HOST }     else { '127.0.0.1' }
$RedisPort = if ($env:REDIS_PORT)     { [int]$env:REDIS_PORT } else { 6379 }

function Get-MySqlExe {
    $cmd = Get-Command mysql -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    foreach ($base in @('C:\Program Files\MySQL', 'C:\Program Files (x86)\MySQL')) {
        if (-not (Test-Path $base)) { continue }
        $hit = Get-ChildItem $base -Recurse -Filter 'mysql.exe' -ErrorAction SilentlyContinue |
            Where-Object { $_.FullName -like '*\bin\mysql.exe' } | Select-Object -First 1 -ExpandProperty FullName
        if ($hit) { return $hit }
    }
    return $null
}

# 口令经 MYSQL_PWD 环境变量传递，不写进命令行（-p<口令> 会被任务管理器 / WMI 读到）
function Invoke-MySqlRows([string]$Sql) {
    $exe = Get-MySqlExe
    if (-not $exe) { return $null }
    $pwd = if ($secrets.ContainsKey('MYSQL_PASSWORD')) { $secrets['MYSQL_PASSWORD'] }
           else { [Environment]::GetEnvironmentVariable('MYSQL_PASSWORD', 'Process') }
    # 空口令要删掉该变量（mysql 会按"不使用口令"连接），置空反而带上一个空口令
    Set-InjectedEnv 'MYSQL_PWD' $(if ($pwd) { $pwd } else { $null })
    try {
        $raw = & $exe -h $MySqlHost -P $MySqlPort -u $MySqlUser --connect-timeout=5 -N -B -e $Sql 2>$null
        if ($LASTEXITCODE -ne 0) { return $null }
        $rows = @($raw | Where-Object { $_ -ne $null -and $_ -ne '' } | ForEach-Object { ([string]$_).Trim() })
        # 一元逗号不可省：PowerShell 会把数组拆包，单元素数组落到调用方手里
        # 就成了首字符串，$rows[0] 取到 'trip_planner' 的第一个字符 ——
        # 数据库明明存在却报"不存在"，就是这么来的
        return ,$rows
    } catch {
        return $null
    } finally {
        Restore-InjectedEnv -Name @('MYSQL_PWD')
    }
}

# 必须真的建连接并查出结果：crash-recovery 期间端口已 Listen 但拒绝连接，
# 只看端口会把 6 个服务放出去，各自报"连不上数据库"，真正的错误淹没在噪音里
function Wait-MySqlReady([int]$TimeoutSec = 90) {
    if (-not (Get-MySqlExe)) {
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

# 校验库与表：期望的表直接从 init-sql\01_schema.sql 解析，表结构演进时不用同步改脚本。
# 缺表只告警不阻断 —— "数据库根本连不上"才是会引发连锁失败的那一个，已由 Wait-MySqlReady 拦住。
function Test-MySqlSchema {
    $db = ($MySqlDb -replace '[^A-Za-z0-9_]', '')
    $rows = Invoke-MySqlRows ("SELECT SCHEMA_NAME FROM information_schema.schemata WHERE SCHEMA_NAME = '" + $db + "'")
    if (-not $rows -or $rows[0] -ne $db) {
        Write-Bad ('数据库不存在: ' + $db + '  （先执行 init-sql\01_schema.sql）')
        return $false
    }
    Write-Ok ('数据库存在: ' + $db)

    $expected = @()
    $schemaFile = Join-Path $Root 'init-sql\01_schema.sql'
    if (Test-Path $schemaFile) {
        foreach ($line in Get-Content $schemaFile) {
            if ($line -match '(?i)CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?[`"\[]?([A-Za-z0-9_]+)') { $expected += $Matches[1] }
        }
    }
    if ($expected.Count -eq 0) { return $true }

    $have = Invoke-MySqlRows ("SELECT TABLE_NAME FROM information_schema.tables WHERE TABLE_SCHEMA = '" + $db + "'")
    if ($null -eq $have) { Write-Warn2 '无法读取表清单，跳过表校验'; return $true }
    $missing = @($expected | Where-Object { $have -notcontains $_ } | Sort-Object)
    if ($missing.Count -eq 0) { Write-Ok ('表齐全: ' + $expected.Count + ' 张') }
    else {
        Write-Warn2 ('缺少 ' + $missing.Count + '/' + $expected.Count + ' 张表: ' + ($missing -join ', '))
        Write-Note '  执行 init-sql\01_schema.sql + 02_indexes.sql 补齐（缺表不阻止启动，但相关接口会 500）'
    }
    return $true
}

# Redis：端口在 Listen 不代表能应答，真发一个 PING 读回包。
#   +PONG   → 活着且不需要口令（本机 Windows Redis 服务的默认状态）
#   -NOAUTH → 活着但要求口令（docker-compose 的 redis 带 --requirepass）
#   其它    → 连不上
function Get-RedisState {
    try {
        $client = New-Object System.Net.Sockets.TcpClient
        $async  = $client.BeginConnect($RedisHost, $RedisPort, $null, $null)
        if (-not $async.AsyncWaitHandle.WaitOne(3000)) { $client.Close(); return 'DOWN' }
        $client.EndConnect($async) | Out-Null
        $stream = $client.GetStream()
        $stream.ReadTimeout = 3000
        $bytes = [Text.Encoding]::ASCII.GetBytes("PING`r`n")
        $stream.Write($bytes, 0, $bytes.Length)
        $buf = New-Object byte[] 128
        $n = $stream.Read($buf, 0, 128)
        $client.Close()
        $resp = [Text.Encoding]::ASCII.GetString($buf, 0, $n)
        if ($resp -match '\+PONG')   { return 'PONG' }
        if ($resp -match 'NOAUTH')   { return 'NOAUTH' }
        return 'DOWN'
    } catch { return 'DOWN' }
}

function Test-RedisPing { return ((Get-RedisState) -ne 'DOWN') }

function Ensure-Infra {
    Write-Title '检查基础设施'
    $infraOk = $true

    # 1) 本机 Windows 服务（服务实际连的就是 3306 的 MySQL 与 6379 的 Redis）
    foreach ($n in @('MySQL80', 'MySQL', 'Redis')) {
        $svc = Get-Service -Name $n -ErrorAction SilentlyContinue
        if ($null -eq $svc) { continue }
        if ($svc.Status -eq 'Running') { Write-Ok ('Windows 服务运行中: ' + $n) }
        else {
            try { Start-Service -Name $n -ErrorAction Stop; Write-Ok ('已启动 Windows 服务: ' + $n) }
            catch { Write-Warn2 ('无法启动 Windows 服务 ' + $n + ' : ' + $_.Exception.Message) }
        }
    }

    # 2) MySQL 真实连通
    if (Wait-MySqlReady -TimeoutSec 90) {
        Write-Ok ('MySQL 可连接: ' + $MySqlHost + ':' + $MySqlPort)
        Test-MySqlSchema | Out-Null
    } else {
        Write-Bad ('MySQL 不可连接: ' + $MySqlHost + ':' + $MySqlPort + '（端口可能已 Listen 但仍拒连，常见于 crash-recovery）')
        $infraOk = $false
    }

    # 3) Redis 真实应答（挂了不影响启动，只影响缓存/黑名单）
    $redisState = Get-RedisState
    $script:RedisProbed = $true
    $script:RedisNeedsPassword = ($redisState -eq 'NOAUTH')
    switch ($redisState) {
        'PONG'   { Write-Ok ('Redis 可应答: ' + $RedisHost + ':' + $RedisPort + '（未要求口令）') }
        'NOAUTH' { Write-Ok ('Redis 可应答: ' + $RedisHost + ':' + $RedisPort + '（要求口令 → 启动时注入 REDIS_PASSWORD）') }
        default  { Write-Warn2 ('Redis 无应答: ' + $RedisHost + ':' + $RedisPort + '（不阻止启动，但缓存/黑名单不可用）') }
    }

    # 4) Kafka：规划任务队列必需，由 Docker 托管
    if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
        if (Test-Port 9092) { Write-Ok 'Kafka 已监听 :9092（非 Docker 托管）' }
        else { Write-Warn2 '未找到 docker 且 :9092 未监听 —— 规划任务无法投递' }
        return $infraOk
    }

    $running = @()
    try { $running = @(& docker ps --format '{{.Names}}' 2>$null) } catch { $running = @() }
    $missing = @($KafkaContainers | Where-Object { $running -notcontains $_ })
    if ($missing.Count -eq 0) {
        Write-Ok 'Docker 容器运行中: zookeeper, kafka'
    } else {
        Write-Info ('拉起 Docker 容器: ' + ($missing -join ', '))
        Push-Location $Root
        try { & docker compose up -d zookeeper kafka *>$null } catch { Write-Warn2 $_.Exception.Message }
        Pop-Location
    }

    # 容器 Running ≠ broker 就绪：cp-kafka 起来要十几秒，等真的监听 9092
    $deadline = (Get-Date).AddSeconds(90)
    while (-not (Test-Port 9092) -and (Get-Date) -lt $deadline) { Start-Sleep -Seconds 3 }
    if (Test-Port 9092) { Write-Ok 'Kafka 已监听 :9092' }
    else { Write-Warn2 'Kafka 未监听 :9092（规划任务无法投递；可查 docker logs trip-planner-kafka）' }
    return $infraOk
}

# ============================================================ 构建
function Get-Mvn {
    # 仓库自带的 wrapper 优先：Maven 版本固定，不依赖 PATH 里装没装
    $w = Join-Path $Root 'mvnw.cmd'
    if (Test-Path $w) { return $w }
    if ($env:MVN_CMD -and (Test-Path $env:MVN_CMD)) { return $env:MVN_CMD }
    $c = Get-Command mvn.cmd -ErrorAction SilentlyContinue
    if ($c) { return $c.Source }
    return $null
}

function Invoke-BackendBuild {
    Write-Title '构建后端（package -DskipTests）'
    $mvn = Get-Mvn
    if (-not $mvn) {
        Write-Bad '没找到 mvnw.cmd，也没在 PATH 找到 mvn'
        Write-Info '二选一：1) 恢复仓库自带入口 git checkout -- mvnw.cmd mvnw .mvn/'
        Write-Info '          2) 安装 Maven 3.8+ 并加入 PATH'
        return $false
    }
    if (-not (Test-Path $LogDir)) { New-Item -ItemType Directory -Path $LogDir | Out-Null }
    $log = Join-Path $LogDir 'build-backend.log'

    Push-Location $Root
    try {
        Write-Info ('使用 ' + $mvn)

        Write-Note '第 1 次：离线打包（-o），本地仓库齐全时最快'
        & $mvn -o -B package -DskipTests *> $log
        if ($LASTEXITCODE -eq 0) { Write-Ok '后端构建完成（离线）'; return $true }

        # 离线失败几乎只有一个原因：本地仓库缺插件依赖。最典型的是首次 package 时
        # spring-boot-maven-plugin 的 repackage 依赖（buildpack-platform / loader-tools /
        # commons-compress / commons-codec）从没下载过 —— 而 `mvn test` 不走 repackage，
        # 所以"全仓测试全绿"完全不代表能打包。联网补一次，此后仍走离线分支。
        Write-Warn2 '离线构建失败（本地仓库缺依赖？），改为联网重试一次'
        & $mvn -B package -DskipTests *> $log
        if ($LASTEXITCODE -eq 0) { Write-Ok '后端构建完成（已联网补齐依赖，后续可离线）'; return $true }

        Write-Bad ('后端构建失败，完整日志: ' + $log)
        Get-Content $log -Encoding UTF8 -Tail 25 | Write-Host
        return $false
    } finally {
        Pop-Location
    }
}

function Invoke-FrontendBuild {
    Write-Title '构建前端 → 同步到 gateway static'
    $feDir  = Join-Path $Root 'frontend-new'
    $dist   = Join-Path $feDir 'dist'
    $static = Join-Path $Root 'gateway\src\main\resources\static'

    Push-Location $feDir
    try {
        & npm run build
        if ($LASTEXITCODE -ne 0) { Write-Bad '前端构建失败'; return $false }
    } finally {
        Pop-Location
    }

    # robocopy 不能带 /COPYALL：本机缺"管理审核"权限会直接以 16 退出（0~7 都算成功）
    & robocopy $dist $static /MIR /NFL /NDL /NJH /NJS /NP | Out-Null
    if ($LASTEXITCODE -ge 8) { Write-Bad ('robocopy 失败 exit=' + $LASTEXITCODE); return $false }
    Write-Ok '静态资源已同步到 gateway/src/main/resources/static'
    return $true
}

# ============================================================ 日志归档
#
# 重启时不要直接删旧的 stdout / stderr / spring 日志 —— "上次为什么崩"恰好写在里面。
# 按时间戳归档到 logs\archive\，每类只留最近 5 份。
function Archive-Log([string]$Path) {
    if (-not (Test-Path $Path)) { return }
    $arcDir = Join-Path $LogDir 'archive'
    if (-not (Test-Path $arcDir)) { New-Item -ItemType Directory -Path $arcDir | Out-Null }
    $base  = [IO.Path]::GetFileNameWithoutExtension($Path)
    $ext   = [IO.Path]::GetExtension($Path)
    $stamp = (Get-Item $Path).LastWriteTime.ToString('yyyyMMdd-HHmmss')
    $dest  = Join-Path $arcDir ($base + '-' + $stamp + $ext)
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

# ============================================================ 启停
function Stop-Services {
    Write-Title '停止本项目 Java 服务'
    $procs = @(Get-OurJava)
    if ($procs.Count -eq 0) { Write-Ok '没有正在运行的 TripForge Java 进程'; return }

    foreach ($p in $procs) {
        try {
            Stop-Process -Id $p.ProcessId -Force -ErrorAction Stop
            Write-Ok ('已停止 PID ' + $p.ProcessId)
        } catch {
            Write-Warn2 ('停止 PID ' + $p.ProcessId + ' 失败: ' + $_.Exception.Message)
        }
    }

    $deadline = (Get-Date).AddSeconds(25)
    foreach ($s in $Services) {
        while ((Test-Port $s.Port) -and (Get-Date) -lt $deadline) { Start-Sleep -Milliseconds 500 }
        if (Test-Port $s.Port) { Write-Warn2 ('端口仍被占用: ' + $s.Port + '（可能不是本项目进程）') }
    }
    Write-Ok '停止完成'
}

function Wait-Health {
    param([int]$Timeout, [string[]]$Names = @(), [string]$Label = '', [hashtable]$Pids = @{})
    $targets = if ($Names.Count -gt 0) { @($Services | Where-Object { $Names -contains $_.Name }) } else { $Services }
    Write-Title ($(if ($Label) { $Label } else { '等待服务就绪' }) + '（最多 ' + $Timeout + ' 秒）')

    $deadline = (Get-Date).AddSeconds($Timeout)
    $pending  = @{}
    $dead     = @()
    foreach ($s in $targets) { $pending[$s.Name] = $true }
    $tick = 0

    while ($pending.Count -gt 0 -and (Get-Date) -lt $deadline) {
        foreach ($s in $targets) {
            if (-not $pending.ContainsKey($s.Name)) { continue }
            if ((Test-Port $s.Port) -and (Get-Health $s.Port).Up) {
                $pending.Remove($s.Name)
                Write-Ok ($s.Name + ' UP  :' + $s.Port)
                continue
            }
            # JVM 已经退出（启动即崩）时它永远不会 UP，没必要把整层超时等满 ——
            # 早 5 秒拿到"进程没了 + 去看哪个日志"，比等满 45 秒再报"未就绪"有用得多
            if ($Pids.ContainsKey($s.Name) -and -not (Get-Process -Id $Pids[$s.Name] -ErrorAction SilentlyContinue)) {
                $pending.Remove($s.Name)
                $dead += $s.Name
            }
        }
        if ($pending.Count -eq 0) { break }
        $tick++
        if ($tick % 3 -eq 0) { Write-Note ('等待中: ' + (($pending.Keys | Sort-Object) -join ', ')) }
        Start-Sleep -Seconds 3
    }

    foreach ($n in $dead) {
        Write-Bad ($n + ' 的 JVM 已退出（启动即崩）—— 不是超时，直接看日志: logs\' + $n + '.log')
    }
    # 超时后报"实际拿到的状态"：端口在 Listen 但 health=DOWN，与端口根本没起，
    # 是两种完全不同的故障，不能都只说一句"未就绪"
    foreach ($n in @($pending.Keys | Sort-Object)) {
        $s = $targets | Where-Object { $_.Name -eq $n } | Select-Object -First 1
        $state = if (Test-Port $s.Port) { '监听中，health=' + (Get-Health $s.Port).Status } else { '端口未监听' }
        Write-Bad ($n + ' :' + $s.Port + ' 未就绪（' + $state + '）')
    }
    return @($pending.Keys) + @($dead)
}

function Start-Services {
    Write-Title '启动服务'

    if (-not (Test-Path $LogDir)) { New-Item -ItemType Directory -Path $LogDir | Out-Null }

    $java = Get-JavaExe
    if (-not $java) { Write-Bad '未找到 Java，请安装 JDK 21 或设置 JAVA_HOME'; return $false }
    Write-Info ('Java: ' + $java)

    # 除智谱 Key 外的密钥写进本进程环境：随后每次 Start-Process 创建子进程，
    # 子进程继承一份环境快照（不进命令行）。
    # REDIS_PASSWORD 例外（单独处理）：本机 Redis 常常没设 requirepass，此时注入口令
    # 会让服务发出 AUTH 被拒（ERR Client sent AUTH, but no password is set），
    # health 直接 DOWN —— 端口明明是通的，报错却指向 Redis，极难对上号。
    foreach ($k in $allowedEnvKeys) {
        if ($llmOnlyKeys -contains $k) { continue }
        if ($k -eq 'REDIS_PASSWORD') { continue }
        if (-not $secrets.ContainsKey($k)) { continue }
        Set-InjectedEnv $k $secrets[$k]
    }

    # -SkipInfra 时没探测过，这里补一次：Redis 明确回 -NOAUTH 才注入口令
    if (-not $script:RedisProbed) {
        $script:RedisNeedsPassword = ((Get-RedisState) -eq 'NOAUTH')
    }
    if ($script:RedisNeedsPassword) {
        if ($secrets.ContainsKey('REDIS_PASSWORD') -and $secrets['REDIS_PASSWORD']) {
            Set-InjectedEnv 'REDIS_PASSWORD' $secrets['REDIS_PASSWORD']
            Write-Note 'Redis 要求口令，已注入 REDIS_PASSWORD'
        } else {
            Write-Warn2 'Redis 要求口令，但 .env 里没有 REDIS_PASSWORD —— 服务会连不上 Redis'
        }
    } else {
        # 连"环境里原本就有"的一份也要摘掉，否则一样会被发出去
        Set-InjectedEnv 'REDIS_PASSWORD' $null
        Write-Note 'Redis 未要求口令，不注入 REDIS_PASSWORD'
    }

    # 每层一个等待预算：总额仍是 $WaitSeconds，但被依赖方卡住时不会把后面的预算吃光
    $tierTimeout = [Math]::Max(45, [int]($WaitSeconds / $StartTiers.Count))
    $allOk = $true
    $pids = @{}

    foreach ($tier in $StartTiers) {
        Write-Info ('启动层: ' + ($tier -join ', '))
        $launched = @()

        foreach ($s in @($Services | Where-Object { $tier -contains $_.Name })) {
            $moduleDir = Join-Path $Root $s.Name
            $jar       = Join-Path $moduleDir ('target\' + $s.Name + $JarSuffix)

            if (-not (Test-Path $jar)) {
                Write-Bad ($s.Name + ' 的 jar 不存在: ' + $jar)
                $allOk = $false
                continue
            }
            if (Test-Port $s.Port) {
                Write-Warn2 ($s.Name + ' 端口 ' + $s.Port + ' 已在监听，跳过（要重启请用 -Action restart）')
                continue
            }

            # 智谱 Key 只在这个服务的启动窗口内注入，用完立刻撤 —— 其它服务拿不到
            if ($s.Llm) {
                foreach ($k in $llmOnlyKeys) { if ($secrets.ContainsKey($k)) { Set-InjectedEnv $k $secrets[$k] } }
            }

            # Spring 自身日志单独落盘（stdout 文件可能因块缓冲延迟出现）。
            # JVM 参数必须在 -jar 之前，否则会被当成程序参数被 Spring 忽略。
            # 密钥【不在这里传】：-D 会进入完整命令行，一律用上面的环境变量注入。
            $springLog = Join-Path $LogDir ($s.Name + '-spring.log')
            $logArg = if ($springLog -match '\s') { '-Dlogging.file.name="' + $springLog + '"' } else { '-Dlogging.file.name=' + $springLog }

            $javaArgs = @('-Dfile.encoding=UTF-8', '-Dsun.jnu.encoding=UTF-8', $logArg,
                          '-jar', $jar, ('--server.port=' + $s.Port))

            $outLog = Join-Path $LogDir ($s.Name + '.log')
            $errLog = Join-Path $LogDir ($s.Name + '.err.log')
            Archive-Log $outLog; Archive-Log $errLog; Archive-Log $springLog

            try {
                $proc = Start-Process -FilePath $java -ArgumentList $javaArgs `
                    -WorkingDirectory $moduleDir -WindowStyle Hidden `
                    -RedirectStandardOutput $outLog -RedirectStandardError $errLog -ErrorAction Stop -PassThru
                $pids[$s.Name] = $proc.Id
                Write-Ok ($s.Name + ' 已启动 → http://localhost:' + $s.Port + '   日志: logs\' + $s.Name + '-spring.log')
                $launched += $s.Name
            } catch {
                Write-Bad ($s.Name + ' 启动失败: ' + $_.Exception.Message)
                $allOk = $false
            }
            # 子进程创建时已复制走环境快照，此后改本进程环境不影响它
            if ($s.Llm) { Restore-InjectedEnv -Name $llmOnlyKeys }
            Start-Sleep -Milliseconds 700
        }

        # 本层必须真的就绪才进入下一层
        if ($launched.Count -eq 0) { continue }
        $pending = Wait-Health -Timeout $tierTimeout -Names $launched -Pids $pids -Label ('等待 ' + ($launched -join ', ') + ' 就绪')
        if ($pending.Count -gt 0) {
            Write-Bad ('以下服务未在 ' + $tierTimeout + ' 秒内就绪，停止启动后续依赖层: ' + ($pending -join ', '))
            $allOk = $false
            break
        }
    }

    Prune-Archives
    return $allOk
}

# ============================================================ 展示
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
        $ownerPid  = if ($listening) { Get-PortPid $s.Port } else { $null }

        # 就绪（health 说 UP）与归属（端口是不是我们的进程）分开呈现：
        # 合成一个字段时，CIM 查询偶发失败会把健康服务误判成"被占用"
        $state = if ($http) {
            if ($ours -eq $false) { 'UP(端口归属可疑)' } else { 'UP' }
        } elseif ($listening) {
            'LISTEN(health=' + $health.Status + ')'
        } else { 'DOWN' }

        if (-not $http) { $allUp = $false }
        if ($ours -eq $false) { $foreign += ($s.Name + ':' + $s.Port) }

        $rows += [pscustomobject]@{ 服务 = $s.Name; 端口 = $s.Port; PID = $ownerPid; 状态 = $state }
    }

    $rows | Format-Table -AutoSize | Out-String | Write-Host
    if ($foreign.Count -gt 0) { Write-Warn2 ('以下端口上跑的不是本项目进程: ' + ($foreign -join ', ')) }
    if ($allUp) { Write-Ok '全部服务正常' } else { Write-Warn2 '存在未就绪的服务' }
    return $allUp
}

# 日志是 UTF-8（JVM 已带 -Dfile.encoding=UTF-8），PS 5.1 的 Get-Content 缺省按 ANSI 解码会乱码
function Show-Logs {
    param([int]$Lines = 80)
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

function Open-Browser {
    if ($NoBrowser) { return }
    try { Start-Process 'http://localhost:8086' } catch { Write-Warn2 ('打开浏览器失败: ' + $_.Exception.Message) }
}

function Show-Summary {
    Write-Host ''
    Write-Host '===== 完成 =====' -ForegroundColor White
    Write-Host '  前端(网关)   : http://localhost:8086'
    Write-Host '  Auth         : http://localhost:8081'
    Write-Host '  Trip         : http://localhost:8082'
    Write-Host '  Plan         : http://localhost:8083'
    Write-Host '  Worker       : http://localhost:8084'
    Write-Host '  Notification : http://localhost:8085'
    Write-Host '  演示账号     : admin@tripplanner.com / Admin@123456'
    Write-Host ('  日志目录     : ' + $LogDir)
    Write-Host '  停止 / 状态  : .\start-all.ps1 -Action stop | status' -ForegroundColor DarkGray
    Write-Host ''
}

function Invoke-Start {
    $missing = @($Services | Where-Object { -not (Test-Path (Join-Path $Root ($_.Name + '\target\' + $_.Name + $JarSuffix))) })
    $needBackend = $Build -or $BuildFrontend -or ($missing.Count -gt 0)
    if ($missing.Count -gt 0 -and -not $Build) {
        Write-Note ('jar 缺失 → 自动构建: ' + (($missing | ForEach-Object { $_.Name }) -join ', '))
    }

    # 运行中的服务占着 jar 会导致 repackage 失败（Unable to rename *.jar），先停再建
    if ($needBackend -and @(Get-OurJava).Count -gt 0) {
        Write-Note '构建前先停掉本项目服务（避免 jar 被占用导致打包失败）'
        Stop-Services
    }

    # 顺序固定：前端构建 → 同步 static → 打包后端，新静态资源才会进 gateway jar
    if ($BuildFrontend -and -not (Invoke-FrontendBuild)) { return 1 }
    if ($needBackend   -and -not (Invoke-BackendBuild))  { return 1 }

    $infraOk = $true
    if ($SkipInfra) {
        Write-Note '已跳过基础设施检查 (-SkipInfra)'
    } else {
        $infraOk = Ensure-Infra
    }
    if (-not $infraOk) {
        Write-Bad '基础设施未就绪，已中止启动（确认无碍可加 -SkipInfra 强制启动）'
        return 1
    }

    Start-Services | Out-Null
    $pending = Wait-Health -Timeout 30 -Label '复核全部服务'
    $allUp = Show-Status
    if ($pending.Count -gt 0) {
        Write-Warn2 ('未就绪: ' + ($pending -join ', '))
        Write-Note ('看日志: .\start-all.ps1 -Action logs -Service ' + ($pending | Select-Object -First 1))
    }
    Show-Summary
    Write-Host ('  耗时 ' + [int]$sw.Elapsed.TotalSeconds + ' 秒') -ForegroundColor DarkGray
    if ($allUp) { Open-Browser }
    if ($allUp) { return 0 } else { return 1 }
}

# ============================================================ 主流程
$sw = [System.Diagnostics.Stopwatch]::StartNew()
$exitCode = 0

try {
    # 先修环境：环境块坏掉时后面所有 Start-Process 都会失败，且报错极难定位
    Repair-ProcessEnv | Out-Null

    if (-not (Test-Path $EnvFile)) {
        Write-Warn2 '.env 不存在 —— 服务会缺 MySQL 口令 / 高德 Key / 智谱 Key（cp .env.example .env 后填写）'
    }
    foreach ($k in @('AMAP_API_KEY', 'LLM_API_KEY', 'MYSQL_PASSWORD', 'GATEWAY_INTERNAL_TOKEN')) {
        if ($secrets.ContainsKey($k) -and $secrets[$k]) { continue }
        if ([Environment]::GetEnvironmentVariable($k, 'Process')) { continue }
        Write-Warn2 ('.env 缺少 ' + $k)
    }

    switch ($Action) {
        'status' {
            if (Show-Status) { $exitCode = 0 } else { $exitCode = 1 }
        }
        'logs' {
            Show-Logs -Lines $Lines
            $exitCode = 0
        }
        'tail' {
            Show-Logs -Lines $Lines
            $exitCode = 0
        }
        'stop' {
            Stop-Services
            Show-Status | Out-Null
            $exitCode = 0
        }
        'restart' {
            Stop-Services
            $exitCode = Invoke-Start
        }
        default {
            $exitCode = Invoke-Start
        }
    }
} finally {
    # 密钥用完即撤（子进程各持一份环境快照，不受影响）
    Restore-InjectedEnv
}

exit $exitCode
