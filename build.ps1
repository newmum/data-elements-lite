param([switch]$SkipInstall)
$ErrorActionPreference = 'Stop'
Push-Location (Join-Path $PSScriptRoot 'frontend')
try {
    if (-not $SkipInstall) { & pnpm install --frozen-lockfile; if ($LASTEXITCODE -ne 0) { throw '前端依赖安装失败。' } }
    & pnpm run build
    if ($LASTEXITCODE -ne 0) { throw '前端构建失败。' }
} finally { Pop-Location }
# Keep the packaged first-boot data identical to the committed initialization SQL.
$initialization = [IO.File]::ReadAllText((Join-Path $PSScriptRoot 'db\mysql\init.sql'))
$beginMarker = 'START TRANSACTION;'
$begin = $initialization.IndexOf($beginMarker, [StringComparison]::Ordinal)
$end = $initialization.LastIndexOf('COMMIT;', [StringComparison]::Ordinal)
$introEnd = $initialization.IndexOf('SET NAMES utf8mb4;', [StringComparison]::Ordinal)
if ($begin -lt 0 -or $end -le $begin -or $introEnd -lt 0) { throw 'MySQL 初始化脚本缺少完整的初始数据事务。' }
$seed = $initialization.Substring(0, $introEnd) + $initialization.Substring($begin + $beginMarker.Length, $end - $begin - $beginMarker.Length).TrimStart([char[]]"`r`n")
$sqlResources = Join-Path $PSScriptRoot 'backend\src\main\resources\sql'
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'db\schema.sql') -Destination (Join-Path $sqlResources 'schema.sql') -Force
[IO.File]::WriteAllText((Join-Path $sqlResources 'seed.sql'), $seed, [Text.UTF8Encoding]::new($false))
Push-Location (Join-Path $PSScriptRoot 'backend')
try {
    $buildOutput = Join-Path $PSScriptRoot '.runtime\maven-build'
    & mvn clean package "-Dlite.build.directory=$buildOutput"
    if ($LASTEXITCODE -ne 0) { throw '后端构建失败。' }
    New-Item -ItemType Directory -Path (Join-Path $PSScriptRoot 'backend\target') -Force | Out-Null
    Copy-Item -LiteralPath (Join-Path $buildOutput 'data-elements-lite.jar') -Destination (Join-Path $PSScriptRoot 'backend\target\data-elements-lite.jar') -Force
} finally { Pop-Location }
Write-Host '已生成 frontend/dist 和 backend/target/data-elements-lite.jar。'
