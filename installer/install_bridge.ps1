<#
.SYNOPSIS
  Per-user Windows installer for Bridge Remote Desktop Companion.
.DESCRIPTION
  Stops any running Bridge processes cleanly, copies desktop/ + launcher files to
  %LOCALAPPDATA%\BridgeApp, creates Start Menu + Startup shortcuts for BridgeTray.exe,
  and registers Add/Remove Programs uninstall metadata in HKCU (no admin required).
#>
param(
  [string]$SourceRoot = (Split-Path -Parent $PSScriptRoot),
  [string]$InstallDir = (Join-Path $env:LOCALAPPDATA "BridgeApp"),
  [switch]$NoAutostart
)

$ErrorActionPreference = "Stop"

Write-Host "=== Bridge Remote Desktop Installer ===" -ForegroundColor Cyan

# Ensure native EXEs exist; build if missing
$trayExe = Join-Path $SourceRoot "desktop\BridgeTray.exe"
if (-not (Test-Path $trayExe)) {
  Write-Host "Compiling native Windows helpers..."
  & cmd.exe /c "`"$SourceRoot\desktop\build_native.bat`""
  if ($LASTEXITCODE -ne 0) { throw "build_native.bat failed" }
}

# Stop running processes gracefully before overwriting
Get-Process BridgeTray -ErrorAction SilentlyContinue | Stop-Process -Force
Get-Process BridgeMonitor -ErrorAction SilentlyContinue | Stop-Process -Force
Get-Process BridgeDropZone -ErrorAction SilentlyContinue | Stop-Process -Force
Get-NetTCPConnection -LocalPort 48484 -State Listen -ErrorAction SilentlyContinue |
  ForEach-Object { Stop-Process -Id $_.OwningProcess -Force -ErrorAction SilentlyContinue }
Start-Sleep -Milliseconds 350

New-Item -ItemType Directory -Force -Path $InstallDir | Out-Null
New-Item -ItemType Directory -Force -Path (Join-Path $InstallDir "desktop") | Out-Null
New-Item -ItemType Directory -Force -Path (Join-Path $InstallDir "installer") | Out-Null

# Copy desktop scripts, compiled helpers, package manifests, and node_modules if present
Copy-Item -Path (Join-Path $SourceRoot "desktop\*") -Destination (Join-Path $InstallDir "desktop") -Recurse -Force
Copy-Item -Path (Join-Path $SourceRoot "start_bridge_silent.vbs") -Destination $InstallDir -Force
Copy-Item -Path (Join-Path $SourceRoot "stop_bridge.bat") -Destination $InstallDir -Force
Copy-Item -Path (Join-Path $SourceRoot "installer\uninstall_bridge.ps1") -Destination (Join-Path $InstallDir "installer") -Force

if (-not (Test-Path (Join-Path $InstallDir "desktop\node_modules"))) {
  Write-Host "Installing desktop Node dependencies..."
  Push-Location (Join-Path $InstallDir "desktop")
  try {
    & npm ci --omit=dev
  } finally {
    Pop-Location
  }
}

# Start Menu shortcut
$startMenuDir = Join-Path $env:APPDATA "Microsoft\Windows\Start Menu\Programs\Bridge Remote"
New-Item -ItemType Directory -Force -Path $startMenuDir | Out-Null
$wsh = New-Object -ComObject WScript.Shell

$mainLink = $wsh.CreateShortcut((Join-Path $startMenuDir "Bridge Remote.lnk"))
$mainLink.TargetPath = Join-Path $InstallDir "desktop\BridgeTray.exe"
$mainLink.WorkingDirectory = $InstallDir
$mainLink.Description = "Bridge Remote Tray Supervisor"
$mainLink.Save()

if (-not $NoAutostart) {
  $startupLinkPath = Join-Path $env:APPDATA "Microsoft\Windows\Start Menu\Programs\Startup\BridgeRemote.lnk"
  $startupLink = $wsh.CreateShortcut($startupLinkPath)
  $startupLink.TargetPath = "wscript.exe"
  $startupLink.Arguments = "`"$(Join-Path $InstallDir 'start_bridge_silent.vbs')`""
  $startupLink.WorkingDirectory = $InstallDir
  $startupLink.Description = "Bridge Remote Tray Supervisor"
  $startupLink.Save()
}

# Register per-user Add/Remove Programs uninstaller
$regPath = "HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\BridgeRemote"
New-Item -Path $regPath -Force | Out-Null
Set-ItemProperty -Path $regPath -Name "DisplayName" -Value "Bridge Remote Desktop Companion"
Set-ItemProperty -Path $regPath -Name "Publisher" -Value "Bridge Remote"
Set-ItemProperty -Path $regPath -Name "DisplayVersion" -Value "1.2.0"
Set-ItemProperty -Path $regPath -Name "InstallLocation" -Value $InstallDir
Set-ItemProperty -Path $regPath -Name "UninstallString" -Value "powershell.exe -NoProfile -ExecutionPolicy Bypass -File `"$(Join-Path $InstallDir 'installer\uninstall_bridge.ps1')`""
Set-ItemProperty -Path $regPath -Name "NoModify" -Value 1 -Type DWord
Set-ItemProperty -Path $regPath -Name "NoRepair" -Value 1 -Type DWord

Write-Host "`n[OK] Installed Bridge Remote to $InstallDir" -ForegroundColor Green
Write-Host "Launch from Start Menu -> Bridge Remote, or run: $(Join-Path $InstallDir 'desktop\BridgeTray.exe')"
