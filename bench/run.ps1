#Requires -Version 7.0
param(
    [Parameter(Mandatory)][string]$JMeter,
    [Parameter(Mandatory)][string]$OutputDir,
    [Parameter(Mandatory)][ValidatePattern('^[a-z0-9-]+$')][string]$Label,
    [ValidatePattern('^[a-z0-9-]+$')][string]$Project = 'localmind',
    [ValidateRange(1, 65535)][int]$Port = 8081,
    [ValidateRange(1, 80)][int]$Threads = 20,
    [ValidateRange(1, 100)][int]$ShopLoops = 30
)

$ErrorActionPreference = 'Stop'
$target = Join-Path $OutputDir $Label
if (Test-Path -LiteralPath $target) {
    throw "Output for label $Label already exists."
}
[System.IO.Directory]::CreateDirectory($target) | Out-Null
$repo = Split-Path -Parent $PSScriptRoot
$plan = Join-Path $PSScriptRoot 'http.jmx'
$tokenFile = Join-Path $target 'tokens.csv'
$timestamp = [DateTimeOffset]::Now.ToOffset([TimeSpan]::FromHours(8))
$base = "http://127.0.0.1:$Port"
$compose = Join-Path $repo 'compose.yaml'

function Invoke-Plan($name, $path, $method, $header, $iterations) {
    $result = Join-Path $target "$name.jtl"
    $log = Join-Path $target "$name.log"
    $options = @(
        '-n', '-t', $plan, '-j', $log, '-l', $result, "-Jlabel=$name", "-Jport=$Port",
        "-Jpath=$path", "-Jmethod=$method", "-JauthHeader=$header", "-Jthreads=$Threads",
        "-Jloops=$iterations", "-Jtokens=$tokenFile", '-Jramp=1'
    )
    & $JMeter @options
    if ($LASTEXITCODE -ne 0) { throw "JMeter failed for $name." }
}

# These identities are fixtures for an isolated Redis instance.
$lines = [Collections.Generic.List[string]]::new()
$lines.Add('token')
$redisCommands = [Collections.Generic.List[string]]::new()
$redisKeys = [Collections.Generic.List[string]]::new()
for ($i = 0; $i -lt $Threads; $i++) {
    $token = [Guid]::NewGuid().ToString('N')
    $id = 900000 + $i
    $lines.Add($token)
    $redisKeys.Add("login:token:$token")
    $redisCommands.Add("HSET login:token:$token id $id")
    $redisCommands.Add("EXPIRE login:token:$token 300")
}
Set-Content -LiteralPath $tokenFile -Value $lines -Encoding utf8NoBOM
try {
    $redisCommands | docker compose -f $compose -p $Project exec -T redis redis-cli | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Redis fixture setup failed.' }
    $shop = Invoke-RestMethod "$base/shop/8"
    if (-not $shop.success -or $shop.data.id -ne 8) {
        throw 'Shop 8 is not available. Seed its logical cache for an upstream hot-read comparison.'
    }
    1..50 | ForEach-Object { Invoke-RestMethod "$base/shop/8" | Out-Null }

    $fixture = @{
        shopId=1; title='LocalMind JMeter 测试券'; payValue=100; actualValue=200; type=1; status=1
        stock=$Threads; beginTime=$timestamp.AddMinutes(-1).ToString("yyyy-MM-dd'T'HH:mm:ss")
        endTime=$timestamp.AddMinutes(10).ToString("yyyy-MM-dd'T'HH:mm:ss")
    }
    $body = ConvertTo-Json -InputObject $fixture -Compress
    $voucher = Invoke-RestMethod -Uri "$base/voucher/seckill" -Method Post -ContentType 'application/json' -Body $body
    if (-not $voucher.success -or $voucher.data -notmatch '^\d+$') { throw 'Voucher fixture setup failed.' }
    Set-Content -LiteralPath (Join-Path $target 'voucher-id.txt') -Value $voucher.data
    Invoke-Plan 'shop' '/shop/8' 'GET' 'X-Bench-Token' $ShopLoops
    Invoke-Plan 'seckill' "/voucher-order/seckill/$($voucher.data)" 'POST' 'Authorization' 1
} finally {
    $cleanup = $redisKeys | ForEach-Object { "DEL $_" }
    $cleanup | docker compose -f $compose -p $Project exec -T redis redis-cli | Out-Null
    Remove-Item -LiteralPath $tokenFile -ErrorAction SilentlyContinue
}
