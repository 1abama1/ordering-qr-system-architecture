[CmdletBinding()]
param(
    [ValidatePattern('^COM[1-9][0-9]*$')][string]$Port,
    [ValidateRange(0, 300)][int]$ListenSeconds = 0,
    [switch]$NoReset
)

$ErrorActionPreference = 'Stop'
$ports = @([System.IO.Ports.SerialPort]::GetPortNames() | Sort-Object)
if (!$Port) {
    pnputil.exe /enum-devices /connected /class Ports
    Write-Output ('Windows serial ports: ' + ($ports -join ', '))
    Write-Output 'Pass -Port COMx after identifying the Arduino USB adapter.'
    return
}
if ($Port -notin $ports) { throw "$Port is unavailable. Run without -Port to list devices." }

$serial = [System.IO.Ports.SerialPort]::new($Port, 115200, 'None', 8, 'One')
$serial.DtrEnable = !$NoReset
$serial.ReadTimeout = 100
$serial.WriteTimeout = 500
$serial.NewLine = "`n"
$line = [System.Text.StringBuilder]::new(256)
$discarding = $false
$buttons = @('UP', 'DOWN', 'LEFT', 'RIGHT', 'YES', 'NO')
$counts = @{}
foreach ($button in $buttons) { $counts[$button] = @{ PRESS = 0; RELEASE = 0 } }
$nonce = [guid]::NewGuid().ToString('N')
$clock = [System.Diagnostics.Stopwatch]::StartNew()
$hello = $false
$pong = $false
$state = $false
$lastSequence = 0L
$invalid = 0
$seqGaps = 0L

try {
    try { $serial.Open() } catch { throw "Could not open ${Port}: $($_.Exception.GetBaseException().Message)" }
    Start-Sleep -Milliseconds 1800
    $serial.DiscardInBuffer()
    $serial.WriteLine(('{"v":1,"t":"HELLO","nonce":"' + $nonce + '"}'))
    $deadline = $clock.ElapsedMilliseconds + 4000
    $pingAt = 0

    while ($clock.ElapsedMilliseconds -lt $deadline) {
        if ($hello -and $clock.ElapsedMilliseconds -ge $pingAt) {
            $serial.WriteLine('{"v":1,"t":"PING"}')
            $pingAt = $clock.ElapsedMilliseconds + 1000
        }
        try { $byte = $serial.ReadByte() } catch [System.TimeoutException] { continue }
        if ($byte -ne 10) {
            if (!$discarding -and $byte -ne 13) {
                if ($line.Length -eq 256) {
                    $discarding = $true
                    $invalid++
                } else {
                    [void]$line.Append([char]$byte)
                }
            }
            continue
        }
        $raw = $line.ToString()
        [void]$line.Clear()
        if ($discarding) { $discarding = $false; continue }
        if (!$raw) { continue }
        try { $frame = ConvertFrom-Json -InputObject $raw -ErrorAction Stop } catch { $invalid++; continue }
        if (!$frame -or $frame.v -cne 1) { $invalid++; continue }

        if (!$hello) {
            if ($frame.t -cne 'HELLO_ACK' -or $frame.nonce -cne $nonce) { continue }
            if ($frame.fw -cnotmatch '^1\.0\.[0-9]+$' -or 'BUTTONS' -cnotin $frame.cap) {
                throw "${Port}: incompatible HELLO_ACK. Firmware '$($frame.fw)', capabilities '$($frame.cap -join ',')'."
            }
            $hello = $true
            $deadline = $clock.ElapsedMilliseconds + [Math]::Max(3000, $ListenSeconds * 1000)
            $serial.WriteLine('{"v":1,"t":"STATUS"}')
            Write-Output "$Port HELLO_ACK fw=$($frame.fw) cap=$($frame.cap -join ',')"
            if ($ListenSeconds) { Write-Output 'Press and release UP, DOWN, LEFT, RIGHT, YES, NO in order.' }
            continue
        }

        switch -CaseSensitive ($frame.t) {
            'PONG' { if (!$pong) { Write-Output $raw }; $pong = $true }
            'STATE' { $state = $true; Write-Output $raw }
            'FAULT' { Write-Output $raw }
            'BTN' {
                $sequence = 0L
                if (![long]::TryParse([string]$frame.seq, [ref]$sequence) -or $sequence -le $lastSequence -or
                    $sequence -gt [uint32]::MaxValue -or $frame.b -cnotin $buttons -or
                    $frame.edge -cnotin @('PRESS', 'RELEASE')) { $invalid++; break }
                $seqGaps += $sequence - $lastSequence - 1
                $lastSequence = $sequence
                $counts[$frame.b][$frame.edge]++
                Write-Output $raw
            }
        }
        if (!$ListenSeconds -and $state -and $pong) { break }
    }
} finally {
    $serial.Dispose()
}

if (!$hello) { throw "${Port}: HELLO_ACK timed out ($invalid malformed or unsupported lines at 115200 baud)." }
if (!$pong -or !$state) { throw "${Port}: HELLO_ACK received, PONG=$pong and STATE=$state." }
if ($ListenSeconds) {
    foreach ($button in $buttons) {
        Write-Output "$button PRESS=$($counts[$button].PRESS) RELEASE=$($counts[$button].RELEASE)"
    }
    Write-Output "Malformed frames: $invalid. Missing sequence numbers: $seqGaps."
    $untested = @($buttons | Where-Object { !$counts[$_].PRESS -or !$counts[$_].RELEASE })
    if ($untested.Count) { throw ('Both edges were not observed for: ' + ($untested -join ', ')) }
}
