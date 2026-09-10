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

$device = & $adb devices -l | Where-Object { $_ -match "^$([regex]::Escape($Serial))\s+device\b" }
if (-not $device) {
    throw "Authorized device $Serial is not connected"
}

$sinceEpoch = [double]((& $adb -s $Serial shell date '+%s').Trim())
& $adb -s $Serial shell am force-stop $package
& $adb -s $Serial shell am start -W -n "$package/$activity" | Out-Null
Start-Sleep -Milliseconds 800
& $adb -s $Serial shell input tap 945 2190
Start-Sleep -Milliseconds 600
& $adb -s $Serial shell input tap 540 910
Start-Sleep -Milliseconds 600
& $adb -s $Serial shell input tap 245 1110
Start-Sleep -Seconds 4

$appPid = ((& $adb -s $Serial shell pidof $package) | Out-String).Trim()
$recent = & $adb -s $Serial logcat -d -v epoch -t 2000
$log = ($recent | Where-Object {
        if ($_ -match '^\s*(\d+(?:\.\d+)?)\s') {
            return [double]$Matches[1] -ge $sinceEpoch
        }
        return $false
    } | Out-String)
$crashed = $log -match 'panic: no safe place found to store log state' -or
    $log -match 'Fatal signal 6 .*\.t\.remote\.debug' -or
    $log -match "Process $([regex]::Escape($package)).*has died"

if ($crashed -or -not $appPid) {
    Write-Error 'FAIL: embedded Tailnet start crashed the app process'
    exit 1
}

Write-Output "PASS: embedded Tailnet start kept $package alive (pid=$appPid)"
