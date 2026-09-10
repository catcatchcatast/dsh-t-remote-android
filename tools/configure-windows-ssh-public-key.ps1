# Copyright 2026 Kenny Root
# SPDX-License-Identifier: Apache-2.0

[CmdletBinding()]
param(
    [string]$PublicKeySource = "$env:USERPROFILE\.ssh\authorized_keys",
    [string]$PublicKeyComment = "dsh-mobile"
)

$ErrorActionPreference = "Stop"

$identity = [Security.Principal.WindowsIdentity]::GetCurrent()
$principal = [Security.Principal.WindowsPrincipal]::new($identity)
$administrator = [Security.Principal.WindowsBuiltInRole]::Administrator
if (-not $principal.IsInRole($administrator)) {
    throw "Run this script from an elevated PowerShell window."
}

if (-not (Test-Path -LiteralPath $PublicKeySource -PathType Leaf)) {
    throw "Public key source does not exist: $PublicKeySource"
}

$escapedComment = [Regex]::Escape($PublicKeyComment)
$matches = @(
    Get-Content -LiteralPath $PublicKeySource |
        Where-Object { $_ -match "\s$escapedComment\s*$" }
)
if ($matches.Count -ne 1) {
    throw "Expected exactly one public key with comment '$PublicKeyComment', found $($matches.Count)."
}

$target = Join-Path $env:ProgramData "ssh\administrators_authorized_keys"
if (-not (Test-Path -LiteralPath $target)) {
    New-Item -ItemType File -Path $target -Force | Out-Null
}

$existing = @(Get-Content -LiteralPath $target -ErrorAction SilentlyContinue)
if ($existing -notcontains $matches[0]) {
    Add-Content -LiteralPath $target -Value $matches[0] -Encoding ascii
}

# OpenSSH for Windows rejects this file when ordinary users can modify it.
& takeown.exe /F $target /A | Out-Null
& icacls.exe $target /inheritance:r /grant "*S-1-5-18:(F)" "*S-1-5-32-544:(F)" | Out-Null
if ($LASTEXITCODE -ne 0) {
    throw "Failed to apply the required ACL to $target"
}

$fingerprint = & ssh-keygen.exe -lf $target | Select-String $PublicKeyComment | Select-Object -First 1
if (-not $fingerprint) {
    throw "The public key was not found after updating $target"
}

Write-Output "Configured $target"
Write-Output $fingerprint.Line
