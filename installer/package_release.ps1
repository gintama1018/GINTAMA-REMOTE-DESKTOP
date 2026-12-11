<#
.SYNOPSIS
  Packages a portable release ZIP + SHA256SUMS.txt under dist/ for GitHub Releases.
#>
param(
  [switch]$SkipNativeBuild
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$distDir = Join-Path $root "dist"
$stageDir = Join-Path $distDir "BridgeRemote-win64"

if (Test-Path $stageDir) { Remove-Item -Path $stageDir -Recurse -Force }
New-Item -ItemType Directory -Force -Path $stageDir | Out-Null

if (-not $SkipNativeBuild) {
  & cmd.exe /c "`"$root\desktop\build_native.bat`""
  if ($LASTEXITCODE -ne 0) { throw "Native binary build failed" }
}

New-Item -ItemType Directory -Force -Path (Join-Path $stageDir "desktop") | Out-Null
New-Item -ItemType Directory -Force -Path (Join-Path $stageDir "installer") | Out-Null

Get-ChildItem (Join-Path $root "desktop") -File | ForEach-Object {
  Copy-Item -Path $_.FullName -Destination (Join-Path $stageDir "desktop") -Force
}
Copy-Item -Path (Join-Path $root "installer\*") -Destination (Join-Path $stageDir "installer") -Force
Copy-Item -Path (Join-Path $root "start_bridge_silent.vbs") -Destination $stageDir -Force
Copy-Item -Path (Join-Path $root "stop_bridge.bat") -Destination $stageDir -Force
Copy-Item -Path (Join-Path $root "bridge.config.example.json") -Destination $stageDir -Force
Copy-Item -Path (Join-Path $root "README.md") -Destination $stageDir -Force

$zipPath = Join-Path $distDir "BridgeRemote-win64.zip"
if (Test-Path $zipPath) { Remove-Item -Path $zipPath -Force }
Compress-Archive -Path $stageDir -DestinationPath $zipPath

$sums = @()
$zipHash = (Get-FileHash -Path $zipPath -Algorithm SHA256).Hash.ToLower()
$sums += "$zipHash  BridgeRemote-win64.zip"
$apkPath = Join-Path $root "android\app\build\outputs\apk\release\app-release.apk"
if (-not (Test-Path $apkPath)) {
  $apkPath = Join-Path $root "android\app\build\outputs\apk\release\app-release-unsigned.apk"
}
if (Test-Path $apkPath) {
  Copy-Item -Path $apkPath -Destination (Join-Path $distDir "BridgeRemote-release.apk") -Force
  $apkHash = (Get-FileHash -Path (Join-Path $distDir "BridgeRemote-release.apk") -Algorithm SHA256).Hash.ToLower()
  $sums += "$apkHash  BridgeRemote-release.apk"
}

$sums | Set-Content -Path (Join-Path $distDir "SHA256SUMS.txt") -Encoding utf8
Write-Host "[OK] Release bundle written to $distDir" -ForegroundColor Green
Get-Content (Join-Path $distDir "SHA256SUMS.txt")
