$ErrorActionPreference = 'Continue'

# Stops the resident tray app started by start-tray.cmd (same as tray -> Quit).
# Uses the port/PID the running instance recorded in backend\data\pm-tray.json.

$scriptRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
$infoFile = Join-Path $scriptRoot 'backend\data\pm-tray.json'

if (-not (Test-Path $infoFile)) {
  Write-Host "Project Management (tray) is not running."
  exit 0
}

try {
  $info = Get-Content $infoFile -Raw | ConvertFrom-Json
} catch {
  Write-Host "Unreadable $infoFile : $($_.Exception.Message)"
  exit 1
}

$trayPid = [int]$info.pid
$proc = Get-Process -Id $trayPid -ErrorAction SilentlyContinue
if (-not $proc -or $proc.ProcessName -notmatch '^javaw?$') {
  Write-Host "Project Management (tray) is not running (stale PID $trayPid)."
  Remove-Item $infoFile -ErrorAction SilentlyContinue
  exit 0
}

$trayHost = if ($info.host) { $info.host } else { '127.0.0.1' }

# 1) Graceful: kills managed child projects and removes the tray icon.
try {
  Write-Host "Requesting graceful shutdown of PID $trayPid on port $($info.port)..."
  Invoke-RestMethod -Uri "http://$($trayHost):$($info.port)/api/_internal/shutdown" -Method Post -TimeoutSec 5 | Out-Null
  if (-not $proc.WaitForExit(15000)) { Write-Host "Still running after 15s." }
} catch {
  Write-Host "Graceful shutdown not reachable: $($_.Exception.Message)"
}

# 2) Force-kill if it's still alive.
if (-not $proc.HasExited) {
  try { Stop-Process -Id $trayPid -Force -ErrorAction Stop; Write-Host "Force-stopped PID $trayPid." }
  catch { Write-Host "Failed to stop PID ${trayPid}: $($_.Exception.Message)" }
  Remove-Item $infoFile -ErrorAction SilentlyContinue
} else {
  Write-Host "Project Management (tray) stopped."
}
