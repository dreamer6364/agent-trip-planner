<#
.SYNOPSIS
    检查 src/main/java 中是否新增了 AGENTS.md 禁止的代码模式。

.DESCRIPTION
    历史代码里已有大量 @SuppressWarnings / Thread.sleep，一次性清理成本过高。
    本脚本采用「棘轮」策略：把当前存量写入 baseline，之后任何新增的违规行都会让 CI 失败，
    存量必须逐步清理，不允许继续增加。

    - 扫描范围：所有模块 **/src/main/java/**/*.java（不含测试与脚本）
    - 禁止模式：System.out.println、@SuppressWarnings、Thread.sleep(
    - 用法：
        pwsh scripts/check-forbidden-patterns.ps1
        pwsh scripts/check-forbidden-patterns.ps1 -UpdateBaseline   # 谨慎更新基线
#>
[CmdletBinding()]
param(
    [switch]$UpdateBaseline
)

$ErrorActionPreference = 'Stop'

$repoRoot = Split-Path -Parent $PSScriptRoot
$baselineFile = Join-Path $PSScriptRoot 'forbidden-patterns-baseline.txt'
$forbidden = 'System\.out\.println|@SuppressWarnings|Thread\.sleep\('

$javaFiles = Get-ChildItem -Path $repoRoot -Recurse -File -Filter '*.java' |
    Where-Object { $_.FullName -match '\\src\\main\\java\\' }

$current = @(
    foreach ($file in $javaFiles) {
        $matches = Select-String -Path $file.FullName -Pattern $forbidden
        foreach ($m in $matches) {
            $relative = $file.FullName.Substring($repoRoot.Length + 1).Replace('\', '/')
            "$relative|$($m.Line.Trim())"
        }
    }
) | Sort-Object -Unique

if ($UpdateBaseline) {
    $current | Set-Content -Path $baselineFile -Encoding utf8
    Write-Host "baseline-updated count=$($current.Count)"
    exit 0
}

if (-not (Test-Path -LiteralPath $baselineFile)) {
    Write-Error "缺少基线文件：$baselineFile。请先执行 -UpdateBaseline 生成。"
    exit 1
}

$baseline = @(Get-Content -LiteralPath $baselineFile -Encoding utf8)
$baselineSet = [System.Collections.Generic.HashSet[string]]::new([string[]]$baseline)
$violations = @($current | Where-Object { -not $baselineSet.Contains($_) })

if ($violations.Count -gt 0) {
    Write-Host "发现 $($violations.Count) 处新增的禁止模式："
    $violations | ForEach-Object { Write-Host "  $_" }
    exit 1
}

Write-Host "forbidden-patterns-ok baseline=$($baseline.Count) current=$($current.Count)"
