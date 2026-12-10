$ErrorActionPreference = 'Stop'
$projectRoot = [IO.Path]::GetFullPath($PSScriptRoot)
$stateFile = Join-Path $env:USERPROFILE '.data-elements-lite\runtime\instances.json'
if (-not (Test-Path -LiteralPath $stateFile)) { Write-Host '没有本工程运行记录。'; return }
$saved = Get-Content -LiteralPath $stateFile -Raw | ConvertFrom-Json
if ($saved.root -ne $projectRoot) { throw '运行记录属于其他工程。' }
$state = @{ root=$projectRoot }
foreach ($key in @('frontend','backend')) {
    $entry = $saved.$key
    if (-not $entry) { continue }
    $owned = Get-Process -Id $entry.pid -ErrorAction SilentlyContinue
    if ($owned) {
        if ($owned.StartTime.ToUniversalTime().Ticks -ne $entry.started) { throw '实例记录已过期。' }
        $command = (Get-CimInstance Win32_Process -Filter "ProcessId=$($entry.pid)").CommandLine
        $expected = if ($key -eq 'backend') { $entry.jar } else { $entry.script }
        if (-not $command.Contains($expected)) { throw '实例路径不匹配。' }
        Stop-Process -Id $entry.pid
        Wait-Process -Id $entry.pid -Timeout 25 -ErrorAction SilentlyContinue
    }
}
$state | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $stateFile -Encoding UTF8
Write-Host 'Lite 前端与后端已停止。'
