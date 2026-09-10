param(
    [Parameter(Mandatory)]
    [string]$Serial
)

$ErrorActionPreference = 'Stop'
$adbCommand = Get-Command adb -ErrorAction SilentlyContinue
if ($null -eq $adbCommand) {
    throw 'Official adb was not found on PATH'
}
$adb = $adbCommand.Source
$package = 'com.dsh.t.remote.debug'
$activity = 'org.connectbot.ui.MainActivity'
$remoteDump = '/sdcard/Download/dsh-tailnet-running-check.xml'
$localDump = Join-Path $PSScriptRoot 'dsh-tailnet-running-check.xml'

$device = & $adb devices -l | Where-Object { $_ -match "^$([regex]::Escape($Serial))\s+device\b" }
if (-not $device) {
    throw "Authorized device $Serial is not connected"
}

& $adb -s $Serial shell am force-stop $package
& $adb -s $Serial shell am start -W -n "$package/$activity" | Out-Null
Start-Sleep -Seconds 2
& $adb -s $Serial shell input tap 945 2190
Start-Sleep -Milliseconds 700
& $adb -s $Serial shell input tap 540 910
Start-Sleep -Seconds 12
& $adb -s $Serial shell input tap 997 184
Start-Sleep -Seconds 3
& $adb -s $Serial shell uiautomator dump $remoteDump | Out-Null
& $adb -s $Serial pull $remoteDump $localDump | Out-Null
$xml = Get-Content -Raw $localDump

if ($xml -notmatch 'text="状态：Running"') {
    Write-Error 'FAIL: embedded Tailnet did not reach Running after authorized restart'
    exit 1
}

Write-Output 'PASS: embedded Tailnet reached Running after authorized restart'
