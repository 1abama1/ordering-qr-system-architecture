param([int]$Port=55439)
$ErrorActionPreference='Stop'
if($Port -lt 54000 -or $Port -gt 56000){throw 'Use a dedicated test port between 54000 and 56000'}
$testRoot=[IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../.local'))
$testBin=Join-Path $testRoot 'tools/postgresql/pgsql/bin'
$testData=Join-Path $testRoot 'hardware-test-pg'
$testMarker=Join-Path $testRoot 'hardware-test-cluster.marker'
$testPasswordFile=Join-Path $testRoot 'hardware-test-password'
if(!(Test-Path -LiteralPath (Join-Path $testBin 'initdb.exe'))){throw 'Download official PostgreSQL Windows binaries under .local/tools/postgresql first'}
if((Test-Path -LiteralPath (Join-Path $testData 'PG_VERSION')) -and !(Test-Path -LiteralPath $testMarker)){throw 'Existing cluster is not marked as a dedicated hardware test cluster; refusing to use it'}
if(!(Test-Path -LiteralPath (Join-Path $testData 'PG_VERSION'))){
    $testPassword=[Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(24))
    [IO.File]::WriteAllText($testPasswordFile,$testPassword)
    & (Join-Path $testBin 'initdb.exe') -D $testData -U hardware_test --encoding=UTF8 --locale=C --auth-host=scram-sha-256 --auth-local=trust "--pwfile=$testPasswordFile"
    if($LASTEXITCODE -ne 0){throw 'initdb failed'}
    [IO.File]::WriteAllText($testMarker,'Dedicated local hardware test cluster; no production data')
}
& (Join-Path $testBin 'pg_ctl.exe') -D $testData status
if($LASTEXITCODE -ne 0){
    & (Join-Path $testBin 'pg_ctl.exe') -D $testData -l (Join-Path $testRoot 'hardware-test-postgres.log') -o "-h 127.0.0.1 -p $Port" -w -t 30 start
    if($LASTEXITCODE -ne 0){throw 'Dedicated test PostgreSQL could not start'}
}
$testPidLines=Get-Content -LiteralPath (Join-Path $testData 'postmaster.pid')
if([int]$testPidLines[3] -ne $Port){throw 'Dedicated cluster is running on a different port; refusing to use another server'}
Write-Output "Dedicated test PostgreSQL ready on 127.0.0.1:$Port"
