<#
.SYNOPSIS
  Uninstaller for Bridge Remote Desktop Companion.
#>
param(
  [string]$InstallDir = (Join-Path $env:LOCALAPPDATA "BridgeApp"),
  [switch]$PurgeState
)

$ErrorActionPreference = "SilentlyContinue"
Write-Host "=== Uninstalling Bridge Remote ===" -ForegroundColor Yellow

Get-Process BridgeTray | Stop-Process -Force
Get-Process BridgeMonitor | Stop-Process -Force
Get-Process BridgeDropZone | Stop-Process -Force
Get-NetTCPConnection -LocalPort 48484 -State Listen |
  ForEach-Object { Stop-Process -Id $_.OwningProcess -Force }
Start-Sleep -Milliseconds 350

Remove-Item -Path (Join-Path $env:APPDATA "Microsoft\Windows\Start Menu\Programs\Startup\BridgeRemote.lnk") -Force
Remove-Item -Path (Join-Path $env:APPDATA "Microsoft\Windows\Start Menu\Programs\Bridge Remote") -Recurse -Force
Remove-Item -Path "HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\BridgeRemote" -Force

if (Test-Path $InstallDir) {
  Remove-Item -Path $InstallDir -Recurse -Force
}

if ($PurgeState) {
  $stateDir = Join-Path $env:LOCALAPPDATA "Bridge"
  if (Test-Path $stateDir) {
    Remove-Item -Path $stateDir -Recurse -Force
  }
}

Write-Host "[OK] Bridge Remote uninstalled cleanly." -ForegroundColor Green
