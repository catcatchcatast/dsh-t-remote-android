[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [string]$ArchivePath
)

$ErrorActionPreference = 'Stop'
$ExpectedName = 'dsh-mobile-session-sync-0.3.2.tgz'
$ExpectedSha256 = '7ec00b3fb4b8127d714c35d6ae9affabff2dd6105a2f0ce70d672efed37dd02b'
$Source = (Resolve-Path -LiteralPath $ArchivePath).Path

if ((Split-Path -Leaf $Source) -ne $ExpectedName) {
    throw "Expected $ExpectedName"
}
if ((Get-FileHash -LiteralPath $Source -Algorithm SHA256).Hash.ToLowerInvariant() -ne $ExpectedSha256) {
    throw 'Plugin archive SHA-256 mismatch'
}

$Destination = Join-Path $PSScriptRoot "../app/src/main/res/raw/dsh_mobile_session_sync_0_3_2.tgz"
Copy-Item -LiteralPath $Source -Destination $Destination -Force
Write-Host "Prepared $Destination"
