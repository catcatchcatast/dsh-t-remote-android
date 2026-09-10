[CmdletBinding()]
param(
    [switch]$SkipTests,
    [string]$AndroidSdk = $env:ANDROID_SDK_ROOT,
    [string]$AndroidNdk = $env:ANDROID_NDK_HOME
)

$ErrorActionPreference = 'Stop'
$BridgeRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
$OutputDir = Join-Path $BridgeRoot 'build'
$OutputAar = Join-Path $OutputDir 'dsh-tsnet.aar'
$RequiredNdkVersion = '27.3.13750724'

function Stop-WithError([string]$Message) {
    throw "dsh-tsnet AAR build: $Message"
}

$GoCommand = Get-Command go -ErrorAction SilentlyContinue
if ($null -eq $GoCommand) {
    Stop-WithError 'Go was not found on PATH'
}
$GoExe = $GoCommand.Source

if ([string]::IsNullOrWhiteSpace($AndroidSdk)) {
    $AndroidSdk = $env:ANDROID_HOME
}
if ([string]::IsNullOrWhiteSpace($AndroidSdk) -or
    -not (Test-Path -LiteralPath $AndroidSdk -PathType Container)) {
    Stop-WithError 'set ANDROID_SDK_ROOT or ANDROID_HOME to an Android SDK directory'
}
if ([string]::IsNullOrWhiteSpace($AndroidNdk)) {
    $AndroidNdk = Join-Path $AndroidSdk "ndk\$RequiredNdkVersion"
}
if (-not (Test-Path -LiteralPath $AndroidNdk -PathType Container)) {
    Stop-WithError "install NDK $RequiredNdkVersion or set ANDROID_NDK_HOME"
}

$env:ANDROID_HOME = $AndroidSdk
$env:ANDROID_SDK_ROOT = $AndroidSdk
$env:ANDROID_NDK_HOME = $AndroidNdk
$env:NDK_HOME = $AndroidNdk
$env:CGO_ENABLED = '1'

Write-Host "Go:     $GoExe"
Write-Host "SDK:    $AndroidSdk"
Write-Host "NDK:    $AndroidNdk"
Write-Host "Output: $OutputAar"

Push-Location $BridgeRoot
try {
    if (-not $SkipTests) {
        & $GoExe test ./...
        if ($LASTEXITCODE -ne 0) {
            Stop-WithError "go test failed with exit code $LASTEXITCODE"
        }
    }

    New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null
    if (Test-Path -LiteralPath $OutputAar) {
        Remove-Item -LiteralPath $OutputAar -Force
    }

    & $GoExe tool gomobile bind `
        -target=android `
        -androidapi=26 `
        -trimpath `
        -ldflags='-s -w' `
        -o $OutputAar `
        .
    if ($LASTEXITCODE -ne 0) {
        Stop-WithError "gomobile bind failed with exit code $LASTEXITCODE"
    }
    if (-not (Test-Path -LiteralPath $OutputAar -PathType Leaf)) {
        Stop-WithError "gomobile bind completed without producing $OutputAar"
    }
    Write-Host "Built $OutputAar"
}
finally {
    Pop-Location
}
