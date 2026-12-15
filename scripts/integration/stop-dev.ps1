$ErrorActionPreference = 'Stop'
$root = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../../..'))
$backend = Join-Path $root 'ordering-qr-system-architecture'
$local = Join-Path $root '.local'
$state = Join-Path $local 'dastor-dev.processes.json'
$config = Join-Path $local 'dastor-dev.env'

if (Test-Path -LiteralPath $state) {
    foreach ($entry in (Get-Content -LiteralPath $state -Raw | ConvertFrom-Json)) {
        $process = Get-Process -Id $entry.Id -ErrorAction SilentlyContinue
        if ($process -and $process.StartTime.ToUniversalTime().Ticks -eq [long]$entry.Started) {
            if ($entry.Tree) {
                taskkill.exe /PID $process.Id /T /F | Out-Null
                if ($LASTEXITCODE -ne 0) { throw 'Could not stop the tracked Gateway development launcher.' }
            } else {
                $process.Kill()
            }
        }
    }
    Remove-Item -LiteralPath $state
}
if (Test-Path -LiteralPath $config) {
    docker.exe compose --project-directory $backend --project-name dastor-local-dev --env-file $config `
        -f (Join-Path $backend 'compose.yml') -f (Join-Path $backend 'compose.local.yml') stop postgres
    if ($LASTEXITCODE -ne 0) { throw 'Could not stop dedicated development PostgreSQL.' }
}
