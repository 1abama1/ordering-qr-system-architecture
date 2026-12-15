$ErrorActionPreference = 'Stop'
$root = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../../..'))
$backend = Join-Path $root 'ordering-qr-system-architecture'
$config = Join-Path $root '.local/dastor-dev.env'

$health = Invoke-RestMethod 'http://127.0.0.1:8080/actuator/health' -TimeoutSec 5
if ($health.status -ne 'UP') { throw 'Backend health is not UP.' }
$front = Invoke-WebRequest 'http://127.0.0.1:5173/' -UseBasicParsing -TimeoutSec 5
$null = Invoke-RestMethod 'http://127.0.0.1:5173/api/menu' -TimeoutSec 5
Write-Output "Backend $($health.status), Frontend HTTP $($front.StatusCode), Vite /api proxy OK"

docker.exe compose --project-directory $backend --project-name dastor-local-dev --env-file $config `
    -f (Join-Path $backend 'compose.yml') exec -T postgres psql -U ordering -d ordering `
    -v ON_ERROR_STOP=1 -c 'SELECT version, description, success FROM flyway_schema_history ORDER BY installed_rank;'
if ($LASTEXITCODE -ne 0) { throw 'PostgreSQL or Flyway query failed.' }

$socket = [Net.WebSockets.ClientWebSocket]::new()
$timeout = [Threading.CancellationTokenSource]::new([TimeSpan]::FromSeconds(5))
try {
    $socket.Options.AddSubProtocol('v12.stomp')
    $null = $socket.ConnectAsync([uri]'ws://127.0.0.1:5173/ws', $timeout.Token).GetAwaiter().GetResult()
    Write-Output "Vite /ws upgrade $($socket.State)"
} finally {
    $socket.Dispose()
    $timeout.Dispose()
}

Get-Process -Name dastor-gateway -ErrorAction SilentlyContinue | Select-Object Id, MainWindowTitle, Path
Write-Output ('COM ports: ' + ([System.IO.Ports.SerialPort]::GetPortNames() -join ', '))
Write-Output 'For firmware and heartbeat, check the connected Gateway. Disconnect its Serial before diagnose-arduino.ps1.'
