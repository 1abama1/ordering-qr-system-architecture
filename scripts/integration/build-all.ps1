[CmdletBinding()]
param([switch]$Desktop)

$ErrorActionPreference = 'Stop'
$root = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../../..'))
function Invoke-Build([string]$Repository, [string]$Command, [string[]]$Arguments) {
    Push-Location (Join-Path $root $Repository)
    try {
        & $Command @Arguments
        if ($LASTEXITCODE -ne 0) { throw "$Repository failed $Command $($Arguments -join ' ')" }
    } finally { Pop-Location }
}

$gateway = 'ordering-qr-system-gateway'
Invoke-Build 'ordering-qr-system-architecture' '.\mvnw.cmd' @('package')
Invoke-Build 'ordering-qr-system-front' 'npm.cmd' @('run', 'build')
$target = if ($Desktop) { 'desktop:build' } else { 'build' }
Invoke-Build $gateway 'npm.cmd' @('run', $target)
Invoke-Build $gateway '.\artifacts\tools\arduino-cli\arduino-cli.exe' @('--config-file',
    'artifacts/arduino-cli.yaml', 'compile', '--fqbn', 'arduino:avr:uno', '--warnings', 'default',
    '--build-property', 'compiler.cpp.extra_flags=-DDASTOR_REAL_HARDWARE=0',
    '--output-dir', 'artifacts/firmware/usb-only', 'firmware/arduino/gateway')
