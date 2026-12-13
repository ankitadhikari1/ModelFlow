# ModelFlow launcher for Windows (macOS and Linux: use ModelFlow.command).
# Starts Ollama and the Laya service if they are not running, builds the Spring Boot app,
# and runs the chat in this window. Services started here are stopped when you exit.
# Run it by double-clicking ModelFlow.cmd, or from PowerShell: .\ModelFlow.ps1
#
# Options (environment variables):
#   FORCE_BUILD=1      always rebuild the JAR even if sources have not changed
#   CHATBOT_HOME=...   use a different project folder
#   SPRING_PROFILES_ACTIVE=remote   also start the browser companion

# 'Continue': under Windows PowerShell 5.1, 'Stop' turns any stderr output of ollama/mvnw into a fatal error.
$ErrorActionPreference = 'Continue'
Set-StrictMode -Version 2.0
[Console]::OutputEncoding = [Text.Encoding]::UTF8

$Project = if ($env:CHATBOT_HOME) { $env:CHATBOT_HOME } else { $PSScriptRoot }
# Running from the repository keeps chats, memory and .env in the project folder (the installed
# `modelflow` command uses ~/.modelflow instead).
if (-not $env:MODELFLOW_HOME) { $env:MODELFLOW_HOME = $Project }
$LayaPort = 8001
$Model = 'qwen3.5:4b'
$LogDir = Join-Path $Project 'logs'
$Jar = Join-Path $Project 'target\modelflow-0.0.1-SNAPSHOT.jar'

$script:StartedOllama = $null
$script:StartedLaya = $null
$script:RunDir = $null

function Write-Step([string]$Symbol, [string]$Name, [string]$Detail, [ConsoleColor]$Color) {
    Write-Host ('  {0}  ' -f $Symbol) -ForegroundColor $Color -NoNewline
    Write-Host ('{0,-9} ' -f $Name) -NoNewline
    Write-Host $Detail -ForegroundColor DarkGray
}
function Step-Ok([string]$Name, [string]$Detail) { Write-Step '+' $Name $Detail Green }
function Step-Warn([string]$Name, [string]$Detail) { Write-Step '!' $Name $Detail Yellow }
function Step-Fail([string]$Name, [string]$Detail) { Write-Step 'x' $Name $Detail Red }
function Hint([string]$Text) { Write-Host ('     ' + $Text) -ForegroundColor DarkGray }

function Show-LogTail([string]$Path) {
    if (Test-Path $Path) {
        Write-Host ''
        Hint ('Last lines of ' + (Split-Path $Path -Leaf) + ':')
        Get-Content $Path -Tail 6 | ForEach-Object { Hint ('  | ' + $_) }
    }
}

function Test-Url([string]$Url, [string]$Contains = '') {
    try {
        $response = Invoke-WebRequest -Uri $Url -UseBasicParsing -TimeoutSec 2
        return ($Contains -eq '' -or $response.Content -like "*$Contains*")
    } catch {
        return $false
    }
}

function Wait-Url([string]$Url, [int]$Seconds, $Process, [string]$Contains = '') {
    $deadline = (Get-Date).AddSeconds($Seconds)
    while ((Get-Date) -lt $deadline) {
        if (Test-Url $Url $Contains) { return $true }
        if ($Process -and $Process.HasExited) { return $false }
        Start-Sleep -Milliseconds 500
    }
    return $false
}

function Stop-Started {
    if ($script:StartedLaya -and -not $script:StartedLaya.HasExited) {
        Stop-Process -Id $script:StartedLaya.Id -Force -ErrorAction SilentlyContinue
        Step-Ok 'Laya' 'stopped'
    }
    if ($script:StartedOllama -and -not $script:StartedOllama.HasExited) {
        Stop-Process -Id $script:StartedOllama.Id -Force -ErrorAction SilentlyContinue
        Step-Ok 'Ollama' 'stopped'
    }
    if ($script:RunDir -and (Test-Path $script:RunDir)) {
        Remove-Item -Recurse -Force $script:RunDir -ErrorAction SilentlyContinue
    }
}

function Fail-And-Exit {
    # The finally block at the end stops anything started here.
    exit 1
}

try {
    Write-Host ''
    Write-Host '  ModelFlow' -ForegroundColor Cyan
    Write-Host '  Local & cloud AI' -ForegroundColor DarkGray
    Write-Host ''
    Write-Host '  Starting services'
    Write-Host ''

    if (-not (Test-Path $Project)) {
        Step-Fail 'Project' 'folder not found'
        Hint $Project
        Fail-And-Exit
    }
    New-Item -ItemType Directory -Force -Path $LogDir | Out-Null

    # 1. Ollama (local model runtime)
    $ollamaUrl = 'http://localhost:11434/api/tags'
    $ollama = Get-Command ollama -ErrorAction SilentlyContinue
    $ollamaExe = if ($ollama) { $ollama.Source } else { Join-Path $env:LOCALAPPDATA 'Programs\Ollama\ollama.exe' }
    if (Test-Url $ollamaUrl) {
        Step-Ok 'Ollama' 'local model runtime - already running'
    } else {
        if (-not (Test-Path $ollamaExe)) {
            Step-Fail 'Ollama' 'not installed'
            Hint 'Get it from https://ollama.com'
            Fail-And-Exit
        }
        $script:StartedOllama = Start-Process -FilePath $ollamaExe -ArgumentList 'serve' -WindowStyle Hidden -PassThru `
            -RedirectStandardOutput (Join-Path $LogDir 'ollama.log') -RedirectStandardError (Join-Path $LogDir 'ollama.err.log')
        if (Wait-Url $ollamaUrl 30 $script:StartedOllama) {
            Step-Ok 'Ollama' 'local model runtime - started'
        } else {
            Step-Fail 'Ollama' 'did not start'
            Show-LogTail (Join-Path $LogDir 'ollama.err.log')
            Fail-And-Exit
        }
    }

    # 2. Local model
    $models = & $ollamaExe list 2>$null | Out-String
    if ($models -like "*$Model*") {
        Step-Ok 'Model' "$Model - ready"
    } else {
        Write-Host "  .  Model     downloading $Model (first run only)..." -ForegroundColor DarkGray
        & $ollamaExe pull $Model *>> (Join-Path $LogDir 'ollama.log')
        if ($LASTEXITCODE -eq 0) { Step-Ok 'Model' "$Model - downloaded" }
        else { Step-Warn 'Model' "could not download $Model, the local model may be unavailable" }
    }

    # 3. Laya (routing service)
    $layaHealth = "http://localhost:$LayaPort/health"
    if (Test-Url $layaHealth 'UP') {
        Step-Ok 'Laya' 'routing service - already running'
    } else {
        $python = Join-Path $Project 'laya-service\venv\Scripts\python.exe'
        if (-not (Test-Path $python)) {
            Step-Fail 'Laya' 'virtual environment not found'
            Hint 'Create it: py -3 -m venv laya-service\venv'
            Hint '           laya-service\venv\Scripts\python -m pip install -r laya-service\requirements.txt'
            Fail-And-Exit
        }
        $script:StartedLaya = Start-Process -FilePath $python -WindowStyle Hidden -PassThru `
            -ArgumentList '-m', 'uvicorn', 'app:app', '--host', '127.0.0.1', '--port', "$LayaPort" `
            -WorkingDirectory (Join-Path $Project 'laya-service') `
            -RedirectStandardOutput (Join-Path $LogDir 'laya.log') -RedirectStandardError (Join-Path $LogDir 'laya.err.log')
        if (Wait-Url $layaHealth 90 $script:StartedLaya 'UP') {
            Step-Ok 'Laya' 'routing service - started'
        } else {
            Step-Fail 'Laya' 'did not start'
            Show-LogTail (Join-Path $LogDir 'laya.err.log')
            Fail-And-Exit
        }
    }

    # 4. Java
    $java = if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\java.exe'))) {
        Join-Path $env:JAVA_HOME 'bin\java.exe'
    } else {
        $found = Get-Command java -ErrorAction SilentlyContinue
        if ($found) { $found.Source } else { $null }
    }
    if (-not $java) {
        Step-Fail 'ModelFlow' 'Java not found'
        Hint 'Install JDK 21 or later (https://adoptium.net) and try again.'
        Fail-And-Exit
    }

    # 5. Build when sources changed
    $needsBuild = ($env:FORCE_BUILD -eq '1') -or -not (Test-Path $Jar)
    if (-not $needsBuild) {
        $built = (Get-Item $Jar).LastWriteTime
        $needsBuild = ((Get-Item (Join-Path $Project 'pom.xml')).LastWriteTime -gt $built) -or
            [bool](Get-ChildItem -Path (Join-Path $Project 'src') -Recurse -File |
                Where-Object { $_.LastWriteTime -gt $built } | Select-Object -First 1)
    }
    if ($needsBuild) {
        Write-Host '  .  ModelFlow building application...' -ForegroundColor DarkGray
        $buildLog = Join-Path $LogDir 'build.log'
        Push-Location $Project
        try {
            & cmd.exe /d /c "mvnw.cmd -q -B -DskipTests package > `"$buildLog`" 2>&1"
            $buildExit = $LASTEXITCODE
        } finally {
            Pop-Location
        }
        if ($buildExit -ne 0 -or -not (Test-Path $Jar)) {
            Step-Fail 'ModelFlow' 'build failed'
            Show-LogTail $buildLog
            Fail-And-Exit
        }
        Step-Ok 'ModelFlow' 'application - built'
    } else {
        Step-Ok 'ModelFlow' 'application - up to date'
    }

    # Keep this JVM on its own copy of the JAR, so a rebuild cannot change it while it runs.
    $script:RunDir = Join-Path ([IO.Path]::GetTempPath()) ('modelflow-run-' + [Guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Path $script:RunDir | Out-Null
    $runJar = Join-Path $script:RunDir (Split-Path $Jar -Leaf)
    Copy-Item $Jar $runJar

    Write-Host ''
    Write-Host '  All systems ready' -ForegroundColor Green
    Write-Host ''

    Push-Location $Project
    try {
        & $java --enable-native-access=ALL-UNNAMED '-Dstdout.encoding=UTF-8' '-Dstderr.encoding=UTF-8' -jar $runJar
    } finally {
        Pop-Location
    }
} finally {
    Write-Host ''
    Stop-Started
    Write-Host '  Goodbye!'
    Write-Host ''
}
