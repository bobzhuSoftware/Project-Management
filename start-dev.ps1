param(
  [int]$BackendPort = 8090,
  [int]$FrontendPort = 5180,
  [switch]$StopExisting = $false,
  # Skip the "Press Enter to close" prompt shown on failure in an interactive console.
  [switch]$NoPause = $false
)

$ErrorActionPreference = 'Stop'

$scriptRoot = Split-Path -Parent $MyInvocation.MyCommand.Path

# -- Logging -------------------------------------------------------------------
# Every run writes three files under logs\dev (gitignored):
#   start-dev-<ts>.log  full console transcript of this script
#   backend-<ts>.log    raw output of `mvn spring-boot:run`
#   frontend-<ts>.log   raw output of `npm install` / `npx vite`
# They survive even if the window closes, so startup failures can be inspected.
$logDir = Join-Path $scriptRoot 'logs\dev'
New-Item -ItemType Directory -Force -Path $logDir | Out-Null
Get-ChildItem -Path $logDir -Filter '*.log' -ErrorAction SilentlyContinue |
  Where-Object { $_.LastWriteTime -lt (Get-Date).AddDays(-14) } |
  Remove-Item -Force -ErrorAction SilentlyContinue

$runStamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$transcriptLog = Join-Path $logDir "start-dev-$runStamp.log"
$backendLog = Join-Path $logDir "backend-$runStamp.log"
$frontendLog = Join-Path $logDir "frontend-$runStamp.log"

$transcriptStarted = $false
try { Start-Transcript -Path $transcriptLog -Force | Out-Null; $transcriptStarted = $true }
catch { Write-Host "[start-dev] Could not start transcript: $($_.Exception.Message)" }

function Write-Info { param([string]$Message) Write-Host "[start-dev] $Message" }

function Stop-ListeningProcessByPort {
  param([int]$Port)
  $connections = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue
  if (-not $connections) { Write-Host "No listening process on port $Port"; return }
  $processIds = $connections | Select-Object -ExpandProperty OwningProcess -Unique
  foreach ($processId in $processIds) {
    try { Stop-Process -Id $processId -Force -ErrorAction Stop; Write-Host "Stopped process $processId on port $Port" }
    catch { Write-Host "Failed to stop process $processId on port ${Port}: $($_.Exception.Message)" }
  }
}

function Test-PortFree {
  param([int]$Port)
  $conn = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
  return [bool](-not $conn)
}

function Get-FreePort {
  param([int]$StartPort, [int]$MaxTries = 50)
  for ($i = 0; $i -lt $MaxTries; $i++) {
    $candidate = $StartPort + $i
    if (Test-PortFree -Port $candidate) { return $candidate }
  }
  throw "No free port found in range $StartPort..$($StartPort + $MaxTries - 1)"
}

# Print pending job output. Job error records are converted to text so they can
# never terminate this script under $ErrorActionPreference = 'Stop'.
function Write-JobOutput {
  param($Job, [string]$Prefix)
  if (-not $Job) { return }
  Receive-Job -Job $Job -ErrorAction Continue 2>&1 | ForEach-Object { Write-Host "$Prefix $_" }
}

function Test-JobAlive {
  param($Job)
  return ($Job -and ($Job.State -eq 'Running' -or $Job.State -eq 'NotStarted'))
}

function Write-JobFailure {
  param($Job, [string]$Name, [string]$LogFile)
  Write-Host ''
  Write-Host "[start-dev] $Name stopped unexpectedly (job state: $($Job.State))." -ForegroundColor Red
  if ($Job.ChildJobs -and $Job.ChildJobs[0].JobStateInfo.Reason) {
    Write-Host "[start-dev] Reason: $($Job.ChildJobs[0].JobStateInfo.Reason.Message)" -ForegroundColor Red
  }
  Write-Host "[start-dev] Last lines of ${LogFile}:" -ForegroundColor Yellow
  if (Test-Path $LogFile) {
    Get-Content -Path $LogFile -Tail 40 -Encoding UTF8 | ForEach-Object { Write-Host "    $_" }
  } else {
    Write-Host '    (log file was not created)'
  }
}

# Shared by both jobs: runs $Body, tees every line (stdout + stderr) into
# $LogFile as UTF-8 and returns it to the parent. Never throws.
$jobBootstrap = {
  param([string]$LogFile, [string]$BodyText, [object[]]$BodyArgs)
  $ErrorActionPreference = 'Continue'
  # Scriptblocks are serialized to text when passed into a job; rebuild it here.
  $Body = [scriptblock]::Create($BodyText)
  $writer = New-Object System.IO.StreamWriter($LogFile, $true, (New-Object System.Text.UTF8Encoding($false)))
  $writer.AutoFlush = $true
  function Out-Log {
    param([Parameter(ValueFromPipeline = $true)]$Line)
    process { $text = "$Line"; $writer.WriteLine($text); $text }
  }
  try {
    & $Body @BodyArgs 2>&1 | Out-Log
  } catch {
    "[start-dev] ERROR: $($_.Exception.Message)" | Out-Log
    "$($_.ScriptStackTrace)" | Out-Log
  } finally {
    $writer.Dispose()
  }
}

$backendJob = $null
$frontendJob = $null
$exitCode = 0

try {
  Write-Info "Logs for this run: $logDir (*-$runStamp.log)"

  $backendDir = Join-Path $scriptRoot 'backend'
  $frontendDir = Join-Path $scriptRoot 'frontend'

  if (-not (Test-Path $backendDir)) { throw "Backend directory not found: $backendDir" }
  if (-not (Test-Path $frontendDir)) { throw "Frontend directory not found: $frontendDir" }

  # -- Java override (optional) ------------------------------------------------
  # Create .java-home in the project root with a single line containing the JDK
  # path. The file is gitignored, so each machine can have its own setting.
  # Example:  C:\Users\bob.zhu\jdk-17.0.19+10
  $javaHomeFile = Join-Path $scriptRoot '.java-home'
  if (Test-Path $javaHomeFile) {
    $jh = (Get-Content $javaHomeFile -Raw).Trim()
    if ($jh) {
      $env:JAVA_HOME = $jh
      $env:Path = "$jh\bin;$env:Path"
      Write-Host "[java] JAVA_HOME -> $jh"
    }
  }

  # -- Node override (optional) ------------------------------------------------
  # Create .node-home in the project root with a single line containing the
  # Node.js installation directory. The file is gitignored, so each machine can
  # have its own setting.
  # Example:  C:\Program Files\nodejs
  $nodeHomeFile = Join-Path $scriptRoot '.node-home'
  if (Test-Path $nodeHomeFile) {
    $nh = (Get-Content $nodeHomeFile -Raw).Trim()
    if ($nh) {
      $env:NODE_HOME = $nh
      $env:Path = "$nh;$env:Path"
      Write-Host "[node] NODE_HOME -> $nh"
    }
  }

  # Fail fast with a clear message instead of a job dying silently later.
  foreach ($tool in @('mvn', 'npm', 'npx')) {
    $cmd = Get-Command $tool -ErrorAction SilentlyContinue
    if (-not $cmd) { throw "'$tool' was not found on PATH. Install it or configure .java-home / .node-home." }
    Write-Info "$tool -> $($cmd.Source)"
  }

  if ($StopExisting) {
    Stop-ListeningProcessByPort -Port $BackendPort
    Stop-ListeningProcessByPort -Port $FrontendPort
  }

  # Auto-pick a free port if the preferred one is busy.
  $resolvedBackendPort = Get-FreePort -StartPort $BackendPort
  if ($resolvedBackendPort -ne $BackendPort) {
    Write-Host "Backend port $BackendPort is in use, falling back to $resolvedBackendPort"
    $BackendPort = $resolvedBackendPort
  }
  $resolvedFrontendPort = Get-FreePort -StartPort $FrontendPort
  if ($resolvedFrontendPort -ne $FrontendPort) {
    Write-Host "Frontend port $FrontendPort is in use, falling back to $resolvedFrontendPort"
    $FrontendPort = $resolvedFrontendPort
  }

  # Persist resolved ports so stop-dev.ps1 can target the right ones.
  $stateFile = Join-Path $scriptRoot '.pm-dev-state.json'
  @{ backendPort = $BackendPort; frontendPort = $FrontendPort; startedAt = (Get-Date).ToString('o') } |
    ConvertTo-Json | Set-Content -Path $stateFile -Encoding UTF8

  Write-Host "Starting Project Management backend on port $BackendPort..."
  $backendBody = {
    param([string]$Dir, [int]$Port, [string]$JavaHome, [int]$UiPort)
    Set-Location $Dir
    $env:SERVER_PORT = "$Port"
    $env:SPRING_PROFILES_ACTIVE = 'dev'
    $env:PM_CORS_ALLOWED_ORIGINS = "http://localhost:$UiPort,http://127.0.0.1:$UiPort"
    if ($JavaHome) {
      $env:JAVA_HOME = $JavaHome
      $env:Path = "$JavaHome\bin;$env:Path"
    }
    "[start-dev] > mvn spring-boot:run (cwd=$Dir, port=$Port)"
    & mvn spring-boot:run 2>&1
    "[start-dev] mvn exited with code $LASTEXITCODE"
  }
  $backendJob = Start-Job -Name 'pm-backend' -ScriptBlock $jobBootstrap -ArgumentList $backendLog, $backendBody.ToString(), @($backendDir, $BackendPort, $env:JAVA_HOME, $FrontendPort)

  Write-Host "Waiting for backend to be ready on port $BackendPort (log: $backendLog)..."
  $maxWait = 180
  $elapsed = 0
  $backendReady = $false
  while ($elapsed -lt $maxWait) {
    Write-JobOutput -Job $backendJob -Prefix '[backend]'
    if (-not (Test-JobAlive $backendJob)) {
      Write-JobOutput -Job $backendJob -Prefix '[backend]'
      Write-JobFailure -Job $backendJob -Name 'Backend' -LogFile $backendLog
      throw 'Backend exited before it became ready.'
    }
    try {
      $resp = Invoke-WebRequest -Uri "http://127.0.0.1:$BackendPort/api/projects" -UseBasicParsing -TimeoutSec 2 -ErrorAction Stop
      if ($resp.StatusCode -ge 200 -and $resp.StatusCode -lt 500) { $backendReady = $true; break }
    } catch { }
    Start-Sleep -Seconds 2
    $elapsed += 2
  }
  Write-JobOutput -Job $backendJob -Prefix '[backend]'
  if ($backendReady) {
    Write-Info "Backend is ready after ~$elapsed seconds."
  } else {
    Write-Warning "Backend did not become ready within $maxWait seconds. Continuing anyway (see $backendLog)."
  }

  Write-Host "Starting frontend on port $FrontendPort..."
  $frontendBody = {
    param([string]$Dir, [int]$Port, [int]$ApiPort, [string]$NodeHome)
    Set-Location $Dir
    $env:BACKEND_PORT = "$ApiPort"
    $env:PM_FRONTEND_PORT = "$Port"
    if ($NodeHome) {
      $env:NODE_HOME = $NodeHome
      $env:Path = "$NodeHome;$env:Path"
    }
    if (-not (Test-Path 'node_modules')) {
      '[start-dev] > npm install'
      & npm install 2>&1
      "[start-dev] npm install exited with code $LASTEXITCODE"
      if ($LASTEXITCODE -ne 0) { throw "npm install failed with exit code $LASTEXITCODE" }
    }
    "[start-dev] > npx vite --port $Port --strictPort"
    & npx vite --port $Port --strictPort 2>&1
    "[start-dev] vite exited with code $LASTEXITCODE"
  }
  $frontendJob = Start-Job -Name 'pm-frontend' -ScriptBlock $jobBootstrap -ArgumentList $frontendLog, $frontendBody.ToString(), @($frontendDir, $FrontendPort, $BackendPort, $env:NODE_HOME)

  Write-Host ''
  Write-Host '==============================================='
  Write-Host ' Project Management running'
  Write-Host "   Backend  : http://127.0.0.1:$BackendPort"
  Write-Host "   Frontend : http://127.0.0.1:$FrontendPort"
  Write-Host "   H2 Console: http://127.0.0.1:$BackendPort/h2-console"
  Write-Host " Logs:"
  Write-Host "   $transcriptLog"
  Write-Host "   $backendLog"
  Write-Host "   $frontendLog"
  Write-Host ' Press Ctrl+C to stop backend and frontend.'
  Write-Host '==============================================='
  Write-Host ''

  while ($true) {
    Write-JobOutput -Job $backendJob -Prefix '[backend]'
    Write-JobOutput -Job $frontendJob -Prefix '[frontend]'
    if (-not (Test-JobAlive $backendJob)) {
      Write-JobOutput -Job $backendJob -Prefix '[backend]'
      Write-JobFailure -Job $backendJob -Name 'Backend' -LogFile $backendLog
      throw 'Backend stopped.'
    }
    if (-not (Test-JobAlive $frontendJob)) {
      Write-JobOutput -Job $frontendJob -Prefix '[frontend]'
      Write-JobFailure -Job $frontendJob -Name 'Frontend' -LogFile $frontendLog
      throw 'Frontend stopped.'
    }
    Start-Sleep -Milliseconds 500
  }
} catch {
  $exitCode = 1
  Write-Host ''
  Write-Host "[start-dev] FAILED: $($_.Exception.Message)" -ForegroundColor Red
  if ($_.InvocationInfo -and $_.InvocationInfo.PositionMessage) {
    Write-Host $_.InvocationInfo.PositionMessage -ForegroundColor DarkGray
  }
} finally {
  # Runs on failure and on Ctrl+C. Jobs die with this PowerShell process anyway,
  # but the JVM spawned by Maven would be orphaned and keep holding the port, so
  # shut everything down explicitly.
  if ($backendJob -or $frontendJob) {
    Write-Info 'Stopping backend and frontend...'
    try { & (Join-Path $scriptRoot 'stop-dev.ps1') } catch { Write-Info "stop-dev.ps1 failed: $($_.Exception.Message)" }
    foreach ($job in @($backendJob, $frontendJob)) {
      if ($job) {
        Stop-Job -Job $job -ErrorAction SilentlyContinue
        Remove-Job -Job $job -Force -ErrorAction SilentlyContinue
      }
    }
  }
  Write-Info "Logs: $logDir (*-$runStamp.log)"
  if ($transcriptStarted) { try { Stop-Transcript | Out-Null } catch { } }
}

# Keep the window open on failure when started by double-click, but never block
# when launched by another tool (stdin/stdout redirected, e.g. PM's own supervisor).
if ($exitCode -ne 0 -and -not $NoPause -and [Environment]::UserInteractive -and
    -not [Console]::IsInputRedirected -and -not [Console]::IsOutputRedirected) {
  Read-Host 'Press Enter to close' | Out-Null
}
exit $exitCode
