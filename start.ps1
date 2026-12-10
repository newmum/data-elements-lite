param([switch]$Production)
$ErrorActionPreference = 'Stop'
$projectRoot = [IO.Path]::GetFullPath($PSScriptRoot)
$runtimeHome = Join-Path $env:USERPROFILE '.data-elements-lite\runtime'
New-Item -ItemType Directory -Path $runtimeHome -Force | Out-Null
$stateFile = Join-Path $runtimeHome 'instances.json'
$state = @{ root = $projectRoot }
if (Test-Path -LiteralPath $stateFile) {
    $saved = Get-Content -LiteralPath $stateFile -Raw | ConvertFrom-Json
    if ($saved.root -ne $projectRoot) { throw '运行记录属于其他工程。' }
    foreach ($property in $saved.PSObject.Properties) { $state[$property.Name] = $property.Value }
}
function Save-State { $state | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath $stateFile -Encoding UTF8 }
function Has-OwnedListener([int]$Port, [string]$Key) {
    $listener = Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue | Select-Object -First 1
    if (-not $listener) { return $false }
    $entry = $state[$Key]
    if (-not $entry -or $entry.pid -ne $listener.OwningProcess) { throw "端口 $Port 已被其他实例占用。" }
    $process = Get-Process -Id $entry.pid
    if ($process.StartTime.ToUniversalTime().Ticks -ne $entry.started) { throw '实例记录已过期。' }
    $command = (Get-CimInstance Win32_Process -Filter "ProcessId=$($entry.pid)").CommandLine
    $expected = if ($Key -eq 'backend') { $entry.jar } else { $entry.script }
    if (-not $command.Contains($expected)) { throw '实例路径不匹配。' }
    return $true
}
function Wait-Ready([string]$Url, [bool]$Backend = $false) {
    $deadline = [DateTime]::UtcNow.AddMinutes(15)
    $lastNotice = [DateTime]::UtcNow
    while ([DateTime]::UtcNow -lt $deadline) {
        if ($Backend -and $state.backend -and -not (Get-Process -Id $state.backend.pid -ErrorAction SilentlyContinue)) {
            throw "后端进程已退出，请检查 $runtimeHome 中的运行日志。"
        }
        try {
            $response = Invoke-WebRequest -Uri $Url -TimeoutSec 3 -UseBasicParsing
            if ($response.StatusCode -eq 200) {
                if (-not $Backend) { return }
                $body = $response.Content | ConvertFrom-Json
                if ($body.code -eq 0 -and $body.data.systemCode -eq 'LITE') { return }
            }
        } catch { }
        if (([DateTime]::UtcNow - $lastNotice).TotalSeconds -ge 30) {
            Write-Host "正在等待服务就绪：$Url"
            $lastNotice = [DateTime]::UtcNow
        }
        Start-Sleep -Milliseconds 800
    }
    throw "服务未就绪，请检查 $runtimeHome 中的运行日志。"
}
$backendRoot = Join-Path $projectRoot 'backend'
$jar = Join-Path $backendRoot 'target\data-elements-lite.jar'
if (-not (Test-Path -LiteralPath $jar)) {
    Push-Location $backendRoot
    try {
        $buildOutput = Join-Path $projectRoot '.runtime\maven-build'
        & mvn package "-Dlite.build.directory=$buildOutput"
        if ($LASTEXITCODE -ne 0) { throw '后端构建失败。' }
        New-Item -ItemType Directory -Path (Split-Path $jar) -Force | Out-Null
        Copy-Item -LiteralPath (Join-Path $buildOutput 'data-elements-lite.jar') -Destination $jar -Force
    }
    finally { Pop-Location }
}
if (-not (Has-OwnedListener 8091 'backend')) {
    $java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\java.exe' } else { (Get-Command java -ErrorAction Stop).Source }
    $hash = (Get-FileHash -LiteralPath $jar -Algorithm SHA256).Hash.ToLowerInvariant()
    $snapshotHome = Join-Path $runtimeHome "app\$hash"
    New-Item -ItemType Directory -Path $snapshotHome -Force | Out-Null
    $snapshot = Join-Path $snapshotHome 'data-elements-lite.jar'
    if (-not (Test-Path -LiteralPath $snapshot)) { Copy-Item -LiteralPath $jar -Destination $snapshot }
    $drivers = Join-Path $backendRoot 'drivers'
    $env:LITE_DRIVER_DIRECTORY = $drivers
    $backendArgs = @('-Xms128m','-Xmx768m','-XX:ActiveProcessorCount=4',('-Dloader.path="'+$drivers+'/"'),'-cp',('"'+$snapshot+'"'),'org.springframework.boot.loader.launch.PropertiesLauncher')
    $backend = Start-Process -FilePath $java -ArgumentList $backendArgs -WorkingDirectory $backendRoot -WindowStyle Hidden -RedirectStandardOutput (Join-Path $runtimeHome 'backend.log') -RedirectStandardError (Join-Path $runtimeHome 'backend-error.log') -PassThru
    $state.backend = @{ pid=$backend.Id; started=$backend.StartTime.ToUniversalTime().Ticks; jar=$snapshot; sha256=$hash }
    Save-State
}
Wait-Ready 'http://127.0.0.1:8091/portal/main/home/index' $true
if (-not (Has-OwnedListener 3010 'frontend')) {
    $frontendRoot = Join-Path $projectRoot 'frontend'
    $vite = Join-Path $frontendRoot 'node_modules\vite\bin\vite.js'
    if (-not (Test-Path -LiteralPath $vite)) {
        & pnpm --dir $frontendRoot install --frozen-lockfile
        if ($LASTEXITCODE -ne 0) { throw '前端依赖安装失败。' }
    }
    if ($Production -and -not (Test-Path -LiteralPath (Join-Path $frontendRoot 'dist\index.html'))) { throw '请先运行 .\build.ps1 生成前端产物。' }
    $node = (Get-Command node -ErrorAction Stop).Source
    $frontendArgs = @(('"'+$vite+'"'))
    if ($Production) { $frontendArgs += 'preview' }
    $frontendArgs += @('--host','127.0.0.1','--port','3010','--strictPort')
    $frontend = Start-Process -FilePath $node -ArgumentList $frontendArgs -WorkingDirectory $frontendRoot -WindowStyle Hidden -RedirectStandardOutput (Join-Path $runtimeHome 'frontend.log') -RedirectStandardError (Join-Path $runtimeHome 'frontend-error.log') -PassThru
    $state.frontend = @{ pid=$frontend.Id; started=$frontend.StartTime.ToUniversalTime().Ticks; script=$vite }
    Save-State
}
Wait-Ready 'http://127.0.0.1:3010/'
Write-Host '前端：http://localhost:3010/'
Write-Host '后端：http://localhost:8091/'
Write-Host '停止：.\stop.ps1'
