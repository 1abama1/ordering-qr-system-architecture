[CmdletBinding()]
param([switch]$RealE2E)

$ErrorActionPreference = 'Stop'
$root = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../../..'))
function Invoke-Check([string]$Repository, [string]$Command, [string[]]$Arguments) {
    Push-Location (Join-Path $root $Repository)
    try {
        & $Command @Arguments
        if ($LASTEXITCODE -ne 0) { throw "$Repository failed $Command $($Arguments -join ' ')" }
    } finally { Pop-Location }
}

$backend = 'ordering-qr-system-architecture'
$frontend = 'ordering-qr-system-front'
$gateway = 'ordering-qr-system-gateway'
Invoke-Check $backend '.\mvnw.cmd' @('clean', 'verify')
foreach ($script in 'typecheck', 'lint', 'test:run', 'test:e2e') {
    Invoke-Check $frontend 'npm.cmd' @('run', $script)
}
Invoke-Check $gateway 'cargo' @('fmt', '--all', '--', '--check')
Invoke-Check $gateway 'cargo' @('clippy', '--workspace', '--all-targets', '--locked', '--', '-D', 'warnings')
Invoke-Check $gateway 'cargo' @('test', '--workspace', '--locked')
Invoke-Check $gateway 'npm.cmd' @('test')
if ($RealE2E) {
    & (Join-Path $root "$frontend/scripts/test-hardware-local.ps1") -UseDevDocker
}
