<#
.SYNOPSIS
  Generates a local Android release signing keystore (never committed to git)
  under %LOCALAPPDATA%\Bridge and writes gitignored android/keystore.properties.
#>
param(
  [string]$KeystorePath = (Join-Path $env:LOCALAPPDATA "Bridge\release-keystore.jks"),
  [string]$KeyAlias = "bridge_release"
)

$ErrorActionPreference = "Stop"

$propsPath = Join-Path $PSScriptRoot "keystore.properties"
if ((Test-Path $KeystorePath) -and (Test-Path $propsPath)) {
  Write-Host "[OK] Release keystore and keystore.properties already exist at $KeystorePath" -ForegroundColor Green
  exit 0
}

$dir = Split-Path -Parent $KeystorePath
if (-not (Test-Path $dir)) {
  New-Item -ItemType Directory -Force -Path $dir | Out-Null
}

# Generate cryptographically random 24-char alphanumeric password
$bytes = New-Object byte[] 18
[System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
$pw = [Convert]::ToBase64String($bytes).Replace('+', 'A').Replace('/', 'B').Replace('=', 'C')

if (-not (Test-Path $KeystorePath)) {
  Write-Host "Generating RSA 2048 release keystore at $KeystorePath..."
  & keytool -genkeypair -v `
    -keystore $KeystorePath `
    -storetype PKCS12 `
    -alias $KeyAlias `
    -keyalg RSA `
    -keysize 2048 `
    -validity 3650 `
    -storepass $pw `
    -keypass $pw `
    -dname "CN=Bridge Remote, OU=Engineering, O=Bridge, L=Local, ST=NA, C=IN"
  if ($LASTEXITCODE -ne 0) {
    throw "keytool failed to generate release keystore"
  }
}

$safePath = $KeystorePath.Replace('\', '/')
@(
  "storeFile=$safePath",
  "storePassword=$pw",
  "keyAlias=$KeyAlias",
  "keyPassword=$pw"
) | Set-Content -Path $propsPath -Encoding ascii

Write-Host "[OK] Created gitignored $propsPath pointing to $safePath" -ForegroundColor Green
Write-Host "Keep %LOCALAPPDATA%\Bridge\release-keystore.jks backed up safely; updates require the same signing key."
