$ErrorActionPreference = 'Stop'
$backendRoot = Join-Path $PSScriptRoot 'backend'
$jar = Join-Path $backendRoot 'target\data-elements-lite.jar'
if (-not (Test-Path -LiteralPath $jar)) { throw '请先运行 .\build.ps1。' }
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\java.exe' } else { (Get-Command java -ErrorAction Stop).Source }
$env:LITE_DRIVER_DIRECTORY = Join-Path $backendRoot 'drivers'
Push-Location $backendRoot
try { & $java '-Xms128m' '-Xmx768m' ('-Dloader.path='+$env:LITE_DRIVER_DIRECTORY+'/') '-cp' $jar 'org.springframework.boot.loader.launch.PropertiesLauncher'; exit $LASTEXITCODE }
finally { Pop-Location }
