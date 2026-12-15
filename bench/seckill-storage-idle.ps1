
#Requires -Version 7.5
param(
    [Parameter(Mandatory)][ValidatePattern('^localmind-jmeter-[a-z0-9-]+$')][string]$Project,
    [Parameter(Mandatory)][string]$EnvFile,
    [Parameter(Mandatory)][string]$OutputDir,
    [ValidateRange(20, 240)][int]$Samples = 60
)
$ErrorActionPreference = 'Stop'
$compose = Join-Path (Split-Path -Parent $PSScriptRoot) 'compose.yaml'
$EnvFile = (Resolve-Path -LiteralPath $EnvFile).Path
$OutputDir = [IO.Path]::GetFullPath($OutputDir)
if (Test-Path -LiteralPath $OutputDir) { throw 'Idle control output directory already exists' }
[IO.Directory]::CreateDirectory($OutputDir) | Out-Null

function Invoke-Compose {
    & docker compose --env-file $EnvFile -p $Project -f $compose @args
    if ($LASTEXITCODE -ne 0) { throw "Benchmark Docker Compose exited with code $LASTEXITCODE" }
}

. (Join-Path $PSScriptRoot 'seckill-storage-monitor.ps1')
$monitor = Start-StorageMonitor
$path = Join-Path $OutputDir ([Guid]::NewGuid().ToString('N') + '.scratch')
try {
    $stream = [IO.FileStream]::new($path, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write)
    try {
        $bytes = [byte[]]::new(4096)
        [Array]::Fill[byte]($bytes, 65)
        Set-Content -LiteralPath (Join-Path $OutputDir 'windows-native-sync.csv') -Value 'epoch_us,flush_us,write_us' -Encoding utf8
        Start-Sleep -Milliseconds 250
        for ($i = 0; $i -lt $Samples; $i++) {
            $timer = [Diagnostics.Stopwatch]::StartNew()
            $stream.Write($bytes, 0, $bytes.Length)
            $writeUs = $timer.Elapsed.TotalMicroseconds
            $epochUs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()*1000
            $timer.Restart()
            $stream.Flush($true)
            $flushUs = $timer.Elapsed.TotalMicroseconds
            '{0},{1:F3},{2:F3}' -f $epochUs,$flushUs,$writeUs |
                Add-Content -LiteralPath (Join-Path $OutputDir 'windows-native-sync.csv') -Encoding utf8
            Start-Sleep -Milliseconds 500
        }
    } finally {
        $stream.Dispose()
    }
} finally {
    if (Test-Path -LiteralPath $path) { Remove-Item -LiteralPath $path }
    Stop-StorageMonitor $monitor
}
