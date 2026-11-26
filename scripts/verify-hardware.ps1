param([int]$Port=55439,[string]$JdkHome=$env:JAVA_HOME,[string]$IntegrationTests='')
$ErrorActionPreference='Stop'
if(!$JdkHome -or !(Test-Path -LiteralPath (Join-Path $JdkHome 'bin/javac.exe'))){throw 'Set JAVA_HOME or pass -JdkHome pointing to JDK 21'}
& (Join-Path $PSScriptRoot 'start-hardware-test-db.ps1') -Port $Port
$testRoot=[IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../.local'))
$testBin=Join-Path $testRoot 'tools/postgresql/pgsql/bin'
$testPassword=[IO.File]::ReadAllText((Join-Path $testRoot 'hardware-test-password'))
$env:PGPASSWORD=$testPassword
$testPrefix='hw_'+[DateTime]::UtcNow.ToString('yyyyMMddHHmmss')+'_'+[guid]::NewGuid().ToString('N').Substring(0,6)+'_'
foreach($testSuffix in 'ordering_integration','ordering_production','ordering_hardware'){
    $testDatabase=$testPrefix+$testSuffix
    if($testDatabase -notmatch '^[a-z0-9_]{1,63}$'){throw 'Invalid generated test database name'}
    & (Join-Path $testBin 'psql.exe') -h 127.0.0.1 -p $Port -U hardware_test -d postgres -v ON_ERROR_STOP=1 -c "CREATE DATABASE $testDatabase;"
    if($LASTEXITCODE -ne 0){throw 'Could not create a fresh test database'}
}
$env:IT_DB_SERVER="jdbc:postgresql://127.0.0.1:$Port"
$env:IT_DB_USERNAME='hardware_test'
$env:IT_DB_PASSWORD=$testPassword
$env:IT_DB_PREFIX=$testPrefix
$env:JAVA_HOME=$JdkHome
$testArgs=@('-B','-ntp','verify')
if($IntegrationTests){$testArgs+=('-Dit.test='+$IntegrationTests)}
Push-Location (Join-Path $PSScriptRoot '..')
try{& ./mvnw.cmd @testArgs;$testExit=$LASTEXITCODE}finally{Pop-Location;Remove-Item Env:PGPASSWORD -ErrorAction SilentlyContinue}
Write-Output "Fresh test databases retained with prefix $testPrefix; no database was deleted."
if($testExit -ne 0){throw "Maven verify failed with exit code $testExit"}
