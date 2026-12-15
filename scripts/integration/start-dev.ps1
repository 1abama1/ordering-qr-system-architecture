[CmdletBinding()]
param([string]$JdkHome = $env:JAVA_HOME, [switch]$StartGateway)

$ErrorActionPreference = 'Stop'
$root = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../../..'))
$backend = Join-Path $root 'ordering-qr-system-architecture'
$frontend = Join-Path $root 'ordering-qr-system-front'
$gateway = Join-Path $root 'ordering-qr-system-gateway'
$local = Join-Path $root '.local'
$config = Join-Path $local 'dastor-dev.env'
$state = Join-Path $local 'dastor-dev.processes.json'
$compose = @('compose', '--project-directory', $backend, '--project-name', 'dastor-local-dev',
    '--env-file', $config, '-f', (Join-Path $backend 'compose.yml'),
    '-f', (Join-Path $backend 'compose.local.yml'))

$docker = (Get-Command docker.exe).Source
$node = (Get-Command node.exe).Source
$java = if ($JdkHome) { Join-Path $JdkHome 'bin/java.exe' } else { (Get-Command java.exe).Source }
if (!(Test-Path -LiteralPath $java)) { throw 'Set JAVA_HOME or pass -JdkHome for Java 21.' }
if (Test-Path -LiteralPath $state) { throw 'Use stop-dev.ps1 before starting another instance.' }
$vite = Join-Path $frontend 'node_modules/vite/bin/vite.js'
if (!(Test-Path -LiteralPath $vite)) { throw 'Run npm.cmd ci in ordering-qr-system-front.' }
$tauri = Join-Path $gateway 'node_modules/@tauri-apps/cli/tauri.js'
if ($StartGateway -and !(Test-Path -LiteralPath $tauri)) { throw 'Run npm.cmd ci in ordering-qr-system-gateway.' }
$jar = Join-Path $backend 'target/ordering-1.0.0-SNAPSHOT.jar'
if (!(Test-Path -LiteralPath $jar)) { throw 'Build the backend JAR with .\mvnw.cmd package first.' }

function New-LocalSecret {
    $bytes = New-Object byte[] 32
    $generator = [Security.Cryptography.RandomNumberGenerator]::Create()
    try { $generator.GetBytes($bytes) } finally { $generator.Dispose() }
    return [BitConverter]::ToString($bytes).Replace('-', '').ToLowerInvariant()
}

New-Item -ItemType Directory -Path $local -Force | Out-Null
if (!(Test-Path -LiteralPath $config)) {
    @(
        'DASTOR_DB_PORT=55438'
        ('DB_PASSWORD=' + (New-LocalSecret))
        ('JWT_SECRET=' + (New-LocalSecret))
        ('QR_SECRET=' + (New-LocalSecret))
        ('DEVICE_JWT_SECRET=' + (New-LocalSecret))
        'BOOTSTRAP_ADMIN_USERNAME=dastor-local-admin'
        ('BOOTSTRAP_ADMIN_PASSWORD=' + (New-LocalSecret))
        'ALLOWED_ORIGINS=http://localhost:5173,http://127.0.0.1:5173'
        'GUEST_MENU_URL=http://localhost:5173/menu'
    ) | Set-Content -Encoding ascii -LiteralPath $config
}
$variables = @{}
foreach ($line in (Get-Content -LiteralPath $config)) {
    if ($line -match '^([A-Z_]+)=(.*)$') { $variables[$Matches[1]] = $Matches[2] }
}
$variables.DB_URL = 'jdbc:postgresql://127.0.0.1:' + $variables.DASTOR_DB_PORT + '/ordering'
$variables.DB_USERNAME = 'ordering'
$variables.SPRING_PROFILES_ACTIVE = 'dev'

function Wait-LocalHttp([string]$Url, [System.Diagnostics.Process]$Process, [switch]$Health) {
    $deadline = [DateTime]::UtcNow.AddSeconds(60)
    do {
        if ($Process.HasExited) { throw "Process $($Process.Id) exited before $Url responded. See $local." }
        try {
            $response = Invoke-RestMethod -Uri $Url -TimeoutSec 2
            if (!$Health -or $response.status -eq 'UP') { return }
        } catch { }
        Start-Sleep -Seconds 1
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "$Url failed its readiness check. See $local."
}

$requiredPorts = @(@(8080, 'Backend'), @(5173, 'Frontend'))
if ($StartGateway) { $requiredPorts += ,@(1420, 'Gateway UI') }
foreach ($part in $requiredPorts) {
    $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, $part[0])
    try { $listener.Start() } catch { throw "$($part[1]) port $($part[0]) is already in use." } finally { $listener.Stop() }
}

$previous = @{}
$processes = @()
$desktop = $null
try {
    foreach ($key in $variables.Keys) {
        $previous[$key] = [Environment]::GetEnvironmentVariable($key, 'Process')
        [Environment]::SetEnvironmentVariable($key, $variables[$key], 'Process')
    }
    & $docker @compose up -d --wait --wait-timeout 60 postgres
    if ($LASTEXITCODE -ne 0) { throw 'Dedicated development PostgreSQL startup failed.' }
    $service = Start-Process -PassThru -WindowStyle Hidden -FilePath $java -WorkingDirectory $backend `
        -ArgumentList @('-jar', ('"' + $jar + '"'), '--server.address=127.0.0.1', '--server.port=8080') `
        -RedirectStandardOutput (Join-Path $local 'backend.log') -RedirectStandardError (Join-Path $local 'backend.err.log')
    $processes += $service
    Wait-LocalHttp 'http://127.0.0.1:8080/actuator/health' $service -Health
    foreach ($key in $variables.Keys) { [Environment]::SetEnvironmentVariable($key, $previous[$key], 'Process') }
    $web = Start-Process -PassThru -WindowStyle Hidden -FilePath $node -WorkingDirectory $frontend `
        -ArgumentList @(('"' + $vite + '"'), '--host', '127.0.0.1') `
        -RedirectStandardOutput (Join-Path $local 'frontend.log') -RedirectStandardError (Join-Path $local 'frontend.err.log')
    $processes += $web
    Wait-LocalHttp 'http://127.0.0.1:5173/' $web
    if ($StartGateway) {
        $desktop = Start-Process -PassThru -WindowStyle Hidden -FilePath $node -WorkingDirectory $gateway `
            -ArgumentList @(('"' + $tauri + '"'), 'dev', '--config', 'src-tauri/tauri.local.conf.json') `
            -RedirectStandardOutput (Join-Path $local 'gateway.log') -RedirectStandardError (Join-Path $local 'gateway.err.log')
        $processes += $desktop
        Wait-LocalHttp 'http://127.0.0.1:1420/' $desktop
    }
    ConvertTo-Json -InputObject @($processes | ForEach-Object {
        @{ Id = $_.Id; Started = $_.StartTime.ToUniversalTime().Ticks; Tree = $_ -eq $desktop }
    }) | Set-Content -Encoding ascii -LiteralPath $state
} catch {
    foreach ($process in $processes) {
        if ($process.HasExited) { continue }
        if ($process -eq $desktop) { taskkill.exe /PID $process.Id /T /F | Out-Null } else { $process.Kill() }
    }
    throw
} finally {
    foreach ($key in $previous.Keys) { [Environment]::SetEnvironmentVariable($key, $previous[$key], 'Process') }
}

Write-Output 'Backend http://127.0.0.1:8080/actuator/health'
Write-Output 'Frontend http://127.0.0.1:5173'
Write-Output "Local administrator credentials are stored in $config."
if ($StartGateway) {
    Write-Output "Gateway Vite is ready at http://127.0.0.1:1420. Native startup is logged under $local."
} else {
    Write-Output 'Launch the local Gateway from its repo with npm.cmd run desktop:dev -- --config src-tauri/tauri.local.conf.json'
}
