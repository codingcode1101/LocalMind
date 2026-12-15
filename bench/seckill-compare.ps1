#Requires -Version 7.0
param(
    [Parameter(Mandatory)][Alias("BaselineJar")][string]$Jar01,
    [Parameter(Mandatory)][Alias("CandidateJar")][string]$Jar02,
    [Parameter(Mandatory)][string]$JMeter,
    [Parameter(Mandatory)][string]$MySqlBinlog,
    [Parameter(Mandatory)][string]$EnvFile,
    [Parameter(Mandatory)][string]$OutputDir,
    [ValidatePattern('^localmind-jmeter-[a-z0-9-]+$')][string]$Project = 'localmind-jmeter-021',
    [switch]$Pilot,
    [switch]$CompareOutbox,
    [switch]$CompareConsumer,
    [switch]$ConsumerProbe,
    [switch]$LockProbe,
    [switch]$CompareLockPrefetch,
    [switch]$TransactionProbe,
    [switch]$CompareTransactions,
    [switch]$CommitTrace,
    [switch]$CompareStorage,
    [ValidateRange(1, 8)][int]$CandidateConsumers = 4
)

$ErrorActionPreference = 'Stop'
$transactionMeasurement = $TransactionProbe -or $CompareTransactions
if ($CommitTrace -and -not $transactionMeasurement) { throw 'CommitTrace requires transaction comparison or probe mode.' }
if ($CompareStorage -and -not ($CommitTrace -and $CompareTransactions)) { throw 'CompareStorage requires transaction comparison with COMMIT tracing.' }
$lockMeasurement = $LockProbe -or $CompareLockPrefetch -or $transactionMeasurement
$modes = @($CompareOutbox, $CompareConsumer, $ConsumerProbe, $LockProbe, $CompareLockPrefetch, $TransactionProbe, $CompareTransactions | Where-Object { $_ })
if ($modes.Count -gt 1 -or ($Pilot -and $lockMeasurement)) {
    throw 'Select one comparison mode. Lock measurements use the 20/60 workload.'
}
$source = Split-Path -Parent $PSScriptRoot
$compose = Join-Path $source 'compose.yaml'
$java = (Get-Command java.exe).Source
$Jar01 = (Resolve-Path -LiteralPath $Jar01).Path
$Jar02 = (Resolve-Path -LiteralPath $Jar02).Path
$JMeter = (Resolve-Path -LiteralPath $JMeter).Path
$MySqlBinlog = (Resolve-Path -LiteralPath $MySqlBinlog).Path
$EnvFile = (Resolve-Path -LiteralPath $EnvFile).Path
$OutputDir = [IO.Path]::GetFullPath($OutputDir)
if (Test-Path -LiteralPath $OutputDir) { throw "Output directory exists: $OutputDir" }
[IO.Directory]::CreateDirectory($OutputDir) | Out-Null

$config = ConvertFrom-StringData (Get-Content -LiteralPath $EnvFile -Raw)
if (-not $config.LOCALMIND_DB_PASSWORD -or -not $config.LOCALMIND_RABBIT_PASSWORD) {
    throw 'Expected database and broker passwords in the isolated Compose environment file.'
}
$env:LOCALMIND_DB_USER = 'localmind'
$env:LOCALMIND_DB_PASSWORD = $config.LOCALMIND_DB_PASSWORD
$env:LOCALMIND_DB_URL = 'jdbc:mysql://127.0.0.1:33306/localmind?connectionTimeZone=%2B08:00&connectTimeout=3000&socketTimeout=5000&allowPublicKeyRetrieval=true'
$env:LOCALMIND_REDIS_HOST = '127.0.0.1'
$env:LOCALMIND_REDIS_PORT = '36379'
$env:LOCALMIND_REDIS_PASSWORD = ''
$env:LOCALMIND_RABBIT_HOST = '127.0.0.1'
$env:LOCALMIND_RABBIT_PORT = '35672'
$env:LOCALMIND_RABBIT_USER = if ($config.LOCALMIND_RABBIT_USER) { $config.LOCALMIND_RABBIT_USER } else { 'localmind' }
$env:LOCALMIND_RABBIT_PASSWORD = $config.LOCALMIND_RABBIT_PASSWORD
$env:LOCALMIND_PORT = '0'
$env:LOCALMIND_BIND = '127.0.0.1'
$env:LOCALMIND_CHAT_PROVIDER = 'none'
$env:LOCALMIND_ORDER_CONSUMER = 'true'
$env:LOCALMIND_MQ_LISTENERS = 'true'
$env:LOCALMIND_MQ_SCHEDULER = 'true'
$leftVersion = if ($CompareOutbox) { 'v02-base' } else { 'v01' }
$rightVersion = if ($CompareOutbox) { 'v02-opt' } else { 'v02' }
if ($CompareConsumer -or $ConsumerProbe) {
    if ($CompareOutbox -or $Pilot) { throw 'Consumer timing uses the full 20/60 workload.' }
    $leftVersion = 'consumer-base'
    $rightVersion = 'consumer-opt'
    $env:LOCALMIND_ORDER_TIMING = 'true'
    $env:SPRING_RABBITMQ_LISTENER_SIMPLE_PREFETCH = '8'
}
if ($CompareOutbox) {
    $env:LOCALMIND_ORDER_OUTBOX_POLL_MS = '100'
    $env:LOCALMIND_ORDER_OUTBOX_BATCH_SIZE = '32'
}

function Invoke-Compose {
    & docker compose --env-file $EnvFile -p $Project -f $compose @args
    if ($LASTEXITCODE -ne 0) { throw "Docker Compose exited with code $LASTEXITCODE." }
}

function Query-Db([string]$Sql) {
    $client = 'export MYSQL_PWD="$MYSQL_PASSWORD"; exec mysql --batch --raw -N -u "$MYSQL_USER" "$MYSQL_DATABASE" -e "$1"'
    Invoke-Compose exec -T db sh -ec $client _ $Sql
}

$lockConfigs = [ordered]@{
    'workers4-prefetch8' = @(4, 8)
    'workers4-prefetch2' = @(4, 2)
    'workers2-prefetch8' = @(2, 8)
    'workers2-prefetch2' = @(2, 2)
}
if ($lockMeasurement) {
    $env:LOCALMIND_ORDER_TIMING = 'true'
    $env:LOCALMIND_ORDER_OUTBOX_POLL_MS = '100'
    $env:LOCALMIND_ORDER_OUTBOX_BATCH_SIZE = '32'
    if ($LockProbe) {
        Query-Db 'SELECT COUNT(*) FROM performance_schema.data_lock_waits; SELECT COUNT(*) FROM performance_schema.data_locks' | Out-Null
    }
}
if ($transactionMeasurement) {
    $leftVersion = 'transaction-base'
    $rightVersion = 'transaction-opt'
    $lockConfigs[$leftVersion] = @(4, 8)
    $lockConfigs[$rightVersion] = @(4, 8)
    if ($CompareStorage) { $lockConfigs['transaction-opt-multi'] = @(4, 8) }
    $statementHistory = @(Query-Db 'SELECT @@performance_schema_events_statements_history_long_size, COUNT(*) FROM performance_schema.events_statements_history_long')
    if ($statementHistory.Count -ne 1 -or $statementHistory[0] -notmatch '^20000\t[1-9][0-9]*$') {
        throw 'Start the dedicated database with the transaction observer Compose override.'
    }
    $statementQuery = Get-Content -LiteralPath (Join-Path $PSScriptRoot 'mysql-transaction-sample.sql') -Raw
}
if ($CommitTrace) {
    $durability = @(Query-Db 'SELECT @@sync_binlog,@@innodb_flush_log_at_trx_commit,@@binlog_group_commit_sync_delay,@@binlog_group_commit_sync_no_delay_count,@@binlog_order_commits,@@innodb_log_writer_threads')
    if ($durability.Count -ne 1 -or $durability[0] -notmatch '^1\t1\t0\t0\t1\t1$') {
        throw "Unexpected durability or group commit configuration: $durability"
    }
    $traceConsumers = @(Query-Db "SELECT NAME,ENABLED FROM performance_schema.setup_consumers WHERE NAME IN ('events_stages_history_long','events_waits_history_long') ORDER BY NAME")
    if ($traceConsumers.Count -ne 2 -or @($traceConsumers | Where-Object { $_ -notmatch '\tYES$' }).Count) {
        throw 'Start the benchmark database with the COMMIT observer Compose override.'
    }
    $commitWaitQuery = Get-Content -LiteralPath (Join-Path $PSScriptRoot 'mysql-commit-waits.sql') -Raw
    $commitStageQuery = Get-Content -LiteralPath (Join-Path $PSScriptRoot 'mysql-commit-stages.sql') -Raw
    Query-Db "SELECT NAME,ENABLED,TIMED FROM performance_schema.setup_instruments WHERE NAME LIKE 'wait/synch/%/sql/MYSQL_BIN_LOG%' OR NAME LIKE 'wait/synch/%/innodb/log%' OR NAME LIKE 'wait/io/file/innodb/%log%file%' OR NAME='wait/io/file/sql/binlog' OR NAME LIKE 'stage/sql/%commit%' ORDER BY NAME" |
        Set-Content -LiteralPath (Join-Path $OutputDir 'commit-instruments.tsv') -Encoding utf8
}

$databaseInfo = @(Query-Db 'SELECT VERSION(), @@log_bin, @@binlog_format, @@sync_binlog, @@innodb_flush_log_at_trx_commit')
if ($databaseInfo.Count -ne 1 -or $databaseInfo[0] -notmatch "^([^\t]+)\t1\tROW\t") {
    throw "Benchmark needs server-side ROW binary logs. Observed: $databaseInfo"
}
$redisInfo = @(Invoke-Compose exec -T redis redis-cli INFO server)
$rabbitVersion = @(Invoke-Compose exec -T rabbitmq rabbitmqctl -q version)
$serverVersion = & docker version --format '{{.Server.Version}}'
if ($LASTEXITCODE -ne 0) { throw 'Cannot identify Docker server' }
$binary = [IO.Compression.ZipFile]::OpenRead($Jar02)
try {
    $entry = $binary.Entries | Where-Object FullName -Match '^BOOT-INF/lib/mysql-connector-j-[^/]+\.jar$' | Select-Object -First 1
    if (-not $entry) { throw 'MySQL JDBC driver missing in the 0.2 JAR' }
    $driver = Join-Path $OutputDir $entry.Name
    [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $driver)
} finally {
    $binary.Dispose()
}

$properties = [ordered]@{
    measuredAt = [DateTimeOffset]::Now.ToString('o')
    project = $Project
    host = [Environment]::OSVersion.VersionString
    logicalCpu = [Environment]::ProcessorCount
    java = (& $java --version | Select-Object -First 1)
    mysql = $databaseInfo[0].Split([char]9)[0]
    mysqlVariables = ($databaseInfo[0] -replace '\t', ' ')
    redis = (($redisInfo | Where-Object { $_ -match '^redis_version:' }) -replace '^redis_version:','').Trim()
    rabbit = $rabbitVersion[0]
    docker = $serverVersion
    mysqlBinlog = (& $MySqlBinlog --version | Select-Object -First 1)
    jar01Sha256 = (Get-FileHash -LiteralPath $Jar01).Hash
    jar02Sha256 = (Get-FileHash -LiteralPath $Jar02).Hash
    jvm = '-Xms256m -Xmx512m'
    baselineVersion = if ($LockProbe -or $CompareLockPrefetch) { 'workers4-prefetch8' } else { $leftVersion }
    candidateVersion = if (-not ($LockProbe -or $CompareLockPrefetch -or $TransactionProbe)) { $rightVersion }
    optimizedOrderPollMs = if ($CompareOutbox -or $lockMeasurement) { 100 }
    optimizedOrderBatchSize = if ($CompareOutbox -or $lockMeasurement) { 32 }
    consumerTiming = [bool]($CompareConsumer -or $ConsumerProbe -or $lockMeasurement)
    lockCounters = [bool]$lockMeasurement
    lockGraphProbe = [bool]$LockProbe
    lockMatrix = if ($CompareLockPrefetch) { $lockConfigs }
    mysqlStatementHistory = if ($transactionMeasurement) { $statementHistory[0] }
    commitTracing = [bool]$CommitTrace
    storageWorkloads = if ($CompareStorage) { [ordered]@{'transaction-base'=1;'transaction-opt'=1;'transaction-opt-multi'=4} }
    mysqlDurabilityAndGroupCommit = if ($CommitTrace) {
        $keys = 'sync_binlog','innodb_flush_log_at_trx_commit','binlog_group_commit_sync_delay',
            'binlog_group_commit_sync_no_delay_count','binlog_order_commits','innodb_log_writer_threads'
        $values = $durability[0].Split([char]9)
        $settings = [ordered]@{}
        for ($i = 0; $i -lt $keys.Count; $i++) { $settings[$keys[$i]] = [int]$values[$i] }
        $settings
    }
    baselineConsumers = if ($CompareConsumer -or $ConsumerProbe) { 1 } elseif ($transactionMeasurement) { 4 }
    candidateConsumers = if ($CompareConsumer) { $CandidateConsumers } elseif ($CompareTransactions) { 4 }
    consumerPrefetch = if ($CompareConsumer -or $ConsumerProbe -or $transactionMeasurement) { 8 }
    pilot = [bool]$Pilot
}
$properties | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $OutputDir 'environment.json') -Encoding utf8

function Read-Clock([string]$Path) {
    & $java --class-path $driver (Join-Path $PSScriptRoot 'commit-clock.java') |
        Set-Content -LiteralPath $Path -Encoding utf8
    if ($LASTEXITCODE -ne 0 -or @(Import-Csv -LiteralPath $Path).Count -ne 15) {
        throw 'MySQL clock probe failed'
    }
}

function Write-LockSnapshot([string]$Path) {
    $status = @(Query-Db "SELECT 'database_epoch_us',CAST(UNIX_TIMESTAMP(NOW(6))*1000000 AS UNSIGNED); SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_row_lock_waits','Innodb_row_lock_time','Innodb_row_lock_current_waits')")
    if ($status.Count -ne 4) { throw 'Incomplete MySQL row lock status' }
    $status | Set-Content -LiteralPath $Path -Encoding utf8
}

function Write-CommitSnapshot([string]$Path) {
    $sql = "SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_os_log_fsyncs','Innodb_os_log_written',
        'Innodb_log_waits','Innodb_log_writes','Innodb_redo_log_current_lsn','Innodb_redo_log_flushed_to_disk_lsn',
        'Com_commit','Binlog_cache_use')"
    Query-Db $sql | Set-Content -LiteralPath $Path -Encoding utf8
}

function Start-LockGraph([string]$Path) {
    $query = (Get-Content -LiteralPath (Join-Path $PSScriptRoot 'mysql-lock-sample.sql') -Raw).Trim()
    Start-Job -ArgumentList $EnvFile,$Project,$compose,$query,$Path -ScriptBlock {
        param($envFile,$project,$compose,$query,$path)
        $columns = 'database_us','waiting_trx','blocking_trx','object_name','index_name','lock_type','lock_data',
            'requested_mode','blocking_mode','blocking_status'
        Set-Content -LiteralPath $path -Value ($columns -join [char]9) -Encoding utf8
        $client = 'export MYSQL_PWD="$MYSQL_PASSWORD"; exec mysql --batch --raw -N -u "$MYSQL_USER" "$MYSQL_DATABASE"'
        1..650 | ForEach-Object { "$query; DO SLEEP(0.020);" } |
            & docker compose --env-file $envFile -p $project -f $compose exec -T db sh -ec $client |
            Add-Content -LiteralPath $path -Encoding utf8
        if ($LASTEXITCODE -ne 0) { throw "MySQL lock graph collector exited $LASTEXITCODE" }
    }
}

function Check-Order([long[]]$Voucher) {
    $ids = $Voucher -join ','
    $rows = @(Query-Db "SELECT s.voucher_id,s.stock,COUNT(o.id),COUNT(DISTINCT o.user_id),COUNT(DISTINCT o.id) FROM tb_seckill_voucher s LEFT JOIN tb_voucher_order o ON o.voucher_id=s.voucher_id WHERE s.voucher_id IN ($ids) GROUP BY s.voucher_id,s.stock")
    if ($rows.Count -ne $Voucher.Length) { throw "Missing stock rows for vouchers $ids" }
    $details = @{}
    $stock = $orders = $buyers = $unique = 0
    foreach ($row in $rows) {
        $values = ([string]$row).Split([char]9)
        if ($values.Count -ne 5) { throw "Unexpected inventory row for vouchers $ids" }
        $details[[long]$values[0]] = @{mysqlStock=[int]$values[1]; orders=[int]$values[2]; uniqueBuyers=[int]$values[3]; uniqueOrders=[int]$values[4]}
        $stock += [int]$values[1]
        $orders += [int]$values[2]
        $buyers += [int]$values[3]
        $unique += [int]$values[4]
    }
    @{mysqlStock=$stock; orders=$orders; uniqueBuyers=$buyers; uniqueOrders=$unique; vouchers=$details}
}

function Read-RedisStock([long[]]$Vouchers) {
    $keys = @($Vouchers | ForEach-Object { "seckill:stock:$_" })
    $levels = @(Invoke-Compose exec -T redis redis-cli --raw MGET @keys)
    if ($levels.Count -ne $Vouchers.Count -or @($levels | Where-Object { $_ -notmatch '^[0-9]+$' }).Count) {
        throw 'Missing inventory key in Redis'
    }
    $levels | ForEach-Object { [int]$_ }
}

function Wait-Quiet([string]$Version) {
    $limit = [DateTime]::UtcNow.AddSeconds(22)
    do {
        if ($Version -eq 'v01') {
            $pending = @(Invoke-Compose exec -T redis redis-cli XPENDING stream.orders g1)
            if ($pending.Count -gt 0 -and $pending[0] -eq '0') { return }
        } else {
            if ((Invoke-Compose exec -T redis redis-cli ZCARD localmind:order:outbox:due) -eq '0') { return }
        }
        Start-Sleep -Milliseconds 500
    } while ([DateTime]::UtcNow -lt $limit)
    throw "The $Version worker still has pending work."
}

function Invoke-Round([string]$Version, [int]$Pair, [int]$Port, [int]$Threads, [int]$Loops, [switch]$Warm) {
    $stock = $Threads * $Loops
    $label = 'pair-{0:00}-{1}-c{2:00}' -f $Pair,$Version,$Threads
    if ($Warm) { $label = 'warm-' + $label }
    $target = Join-Path $OutputDir $label
    [IO.Directory]::CreateDirectory($target) | Out-Null
    $voucherClock = [DateTimeOffset]::UtcNow.ToOffset([TimeSpan]::FromHours(8))
    $voucherCount = if (-not $Warm -and $Version -eq 'transaction-opt-multi') { 4 } else { 1 }
    if ($stock % $voucherCount) { throw 'The round stock cannot be divided evenly among its vouchers' }
    $stockPerVoucher = [int]($stock / $voucherCount)
    [long[]]$vouchers = @(for ($i = 1; $i -le $voucherCount; $i++) {
        $voucherJson = @{
            shopId=1; title="JMeter benchmark $label voucher $i"; payValue=100; actualValue=200; type=1; status=1
            stock=$stockPerVoucher; beginTime=$voucherClock.AddMinutes(-1).ToString("yyyy-MM-dd'T'HH:mm:ss")
            endTime=$voucherClock.AddMinutes(20).ToString("yyyy-MM-dd'T'HH:mm:ss")
        } | ConvertTo-Json -Compress
        $fixture = Invoke-RestMethod -Uri "http://127.0.0.1:$Port/voucher/seckill" -Method Post -ContentType 'application/json' -Body $voucherJson -TimeoutSec 12
        if (-not $fixture.success -or $fixture.data -notmatch '^[1-9][0-9]*$') { throw 'Cannot create test voucher' }
        [long]$fixture.data
    })
    $initial = Check-Order $vouchers
    $redisBefore = @(Read-RedisStock $vouchers)
    for ($i = 0; $i -lt $voucherCount; $i++) {
        $original = $initial.vouchers[$vouchers[$i]]
        if ($original.mysqlStock -ne $stockPerVoucher -or $original.orders -ne 0 -or $redisBefore[$i] -ne $stockPerVoucher) {
            throw "Initial stock mismatch in $label"
        }
    }

    $tokens = Join-Path $target 'tokens.csv'
    $jtl = Join-Path $target 'http.jtl'
    $tempKeys = [Collections.Generic.List[string]]::new()
    $fixtureLines = [Collections.Generic.List[string]]::new()
    $commands = [Collections.Generic.List[string]]::new()
    $fixtureLines.Add('token,buyer_id,voucher_id')
    for ($i = 1; $i -le $stock; $i++) {
        $user = 910000 + $i
        $token = [Guid]::NewGuid().ToString('N')
        $key = "login:token:$token"
        $tempKeys.Add($key)
        $targetVoucher = $vouchers[($i-1) % $voucherCount]
        $fixtureLines.Add("$token,$user,$targetVoucher")
        $commands.Add("HSET $key id $user")
        $commands.Add("EXPIRE $key 600")
    }
    Set-Content -LiteralPath $tokens -Value $fixtureLines -Encoding utf8NoBOM
    $lockJob = $null
    try {
        $commands | & docker compose --env-file $EnvFile -p $Project -f $compose exec -T redis redis-cli | Out-Null
        if ($LASTEXITCODE -ne 0) { throw 'Cannot seed synthetic users' }
        if (-not $Warm) {
            Read-Clock (Join-Path $target 'clock-before.csv')
            if ($lockMeasurement) { Write-LockSnapshot (Join-Path $target 'innodb-before.tsv') }
            if ($LockProbe) { $lockJob = Start-LockGraph (Join-Path $target 'row-lock-graph.tsv') }
            if ($CommitTrace) {
                Write-CommitSnapshot (Join-Path $target 'commit-status-before.tsv')
                $commitMarker = Query-Db "DO 260001; SELECT MAX(TIMER_END) FROM performance_schema.events_statements_history_long WHERE SQL_TEXT='DO 260001'"
                if ($commitMarker -notmatch '^[1-9][0-9]+$') { throw 'COMMIT trace time marker not found.' }
                $commitWaitMarker = Query-Db 'SELECT MAX(TIMER_END) FROM performance_schema.events_waits_history_long'
                if ($commitWaitMarker -notmatch '^[1-9][0-9]+$') { throw 'COMMIT wait time marker not found.' }
            }
        }
        $options = @(
            '-n', '-t', (Join-Path $PSScriptRoot 'seckill-compare.jmx'), '-l', $jtl,
            '-j', (Join-Path $target 'jmeter.log'), "-Jport=$Port", "-Jvoucher=$($vouchers[0])", "-Jtokens=$tokens",
            "-Jthreads=$Threads", "-Jloops=$Loops", '-Jsample_variables=buyer_id,order_id,voucher_id',
            '-Jjmeter.save.saveservice.timestamp_format=ms', '-Jsampleresult.timestamp.start=true'
        )
        & $JMeter @options | Out-Host
        if ($LASTEXITCODE -ne 0) { throw "JMeter exited with code $LASTEXITCODE" }
        $rows = @(Import-Csv -LiteralPath $jtl)
        if (-not $rows.Count -or 'order_id' -notin $rows[0].PSObject.Properties.Name) { throw 'Missing order IDs in JTL' }
        $accepted = @($rows | Where-Object success -EQ 'true').Count

        $limit = [DateTime]::UtcNow.AddSeconds(120)
        do {
            $counts = Check-Order $vouchers
            if ($counts.orders -ge $accepted) { break }
            Start-Sleep -Milliseconds 800
        } while ([DateTime]::UtcNow -lt $limit)
        if (-not $Warm) {
            if ($lockMeasurement) { Write-LockSnapshot (Join-Path $target 'innodb-after.tsv') }
            if ($CommitTrace) {
                Write-CommitSnapshot (Join-Path $target 'commit-status-after.tsv')
                $waitColumns = 'thread_id','event_id','nesting_event_id','nesting_event_type','start_ps','end_ps',
                    'instrument','operation','bytes','thread_name'
                $stageColumns = 'thread_id','event_id','nesting_event_id','nesting_event_type','start_ps','end_ps','instrument'
                (@($waitColumns -join [char]9) + @(Query-Db ($commitWaitQuery.Replace('/*round_start*/ 0', $commitWaitMarker)))) |
                    Set-Content -LiteralPath (Join-Path $target 'mysql-commit-waits.tsv') -Encoding utf8
                (@($stageColumns -join [char]9) + @(Query-Db ($commitStageQuery.Replace('/*round_start*/ 0', $commitMarker)))) |
                    Set-Content -LiteralPath (Join-Path $target 'mysql-commit-stages.tsv') -Encoding utf8
            }
            if ($transactionMeasurement) {
                $columns = 'thread_id','event_id','start_ps','end_ps','operation','rows_affected','order_id','voucher_id'
                $statementEvents = @($columns -join [char]9) + @(Query-Db $statementQuery)
                $statementEvents | Set-Content -LiteralPath (Join-Path $target 'mysql-statements.tsv') -Encoding utf8
            }
            Read-Clock (Join-Path $target 'clock-after.csv')
            if ($lockJob) {
                if (-not (Wait-Job -Job $lockJob -Timeout 30)) { throw 'MySQL lock graph sampler timed out' }
                Receive-Job -Job $lockJob -ErrorAction Stop
                if ($lockJob.State -ne 'Completed') { throw 'MySQL lock graph sampler failed' }
            }
        }
        $redisAfter = @(Read-RedisStock $vouchers)
        $inventory = @(for ($i = 0; $i -lt $voucherCount; $i++) {
            $line = $counts.vouchers[$vouchers[$i]]
            [ordered]@{voucher=$vouchers[$i]; initialStock=$stockPerVoucher; mysqlStock=$line.mysqlStock
                redisStock=$redisAfter[$i]; orders=$line.orders; uniqueBuyers=$line.uniqueBuyers; uniqueOrders=$line.uniqueOrders}
        })
        $meta = [ordered]@{
            label=$label; version=$Version; pair=$Pair; warm=[bool]$Warm; voucher=$vouchers[0]; threads=$Threads; loops=$Loops
            initialMysqlStock=$initial.mysqlStock; initialRedisStock=[int]($redisBefore | Measure-Object -Sum).Sum
            requests=$rows.Count; accepted=$accepted; mysqlStock=$counts.mysqlStock; redisStock=[int]($redisAfter | Measure-Object -Sum).Sum
            mysqlOrders=$counts.orders; uniqueBuyers=$counts.uniqueBuyers; uniqueOrders=$counts.uniqueOrders
            drainTimedOut=($counts.orders -lt $accepted)
        }
        if ($CompareStorage) { $meta.vouchers = $vouchers; $meta.inventory = $inventory }
        if ($lockMeasurement) {
            $meta.consumers, $meta.prefetch = $lockConfigs[$Version]
        }
        if ($CommitTrace -and -not $Warm) {
            $meta.commitTraceStartPs = [long]$commitMarker
            $meta.commitWaitTraceStartPs = [long]$commitWaitMarker
        }
        $meta | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $target 'round.json') -Encoding utf8
        Write-Host "$label accepted=$accepted orders=$($counts.orders) MySQL stock=$($counts.mysqlStock) Redis stock=$($meta.redisStock)"
        Wait-Quiet $Version
    } finally {
        if ($lockJob) {
            if ($lockJob.State -eq 'Running') { Stop-Job -Job $lockJob }
            Remove-Job -Job $lockJob
        }
        $tempKeys | ForEach-Object { "DEL $_" } |
            & docker compose --env-file $EnvFile -p $Project -f $compose exec -T redis redis-cli | Out-Null
        Remove-Item -LiteralPath $tokens -ErrorAction SilentlyContinue
    }
}

$lockRuns = @(
    @('workers4-prefetch8', 'workers2-prefetch2', 'workers2-prefetch8', 'workers4-prefetch2'),
    @('workers4-prefetch2', 'workers2-prefetch8', 'workers2-prefetch2', 'workers4-prefetch8'),
    @('workers2-prefetch8', 'workers4-prefetch8', 'workers4-prefetch2', 'workers2-prefetch2')
)
$storageRuns = @(
    @('transaction-base','transaction-opt','transaction-opt-multi'),
    @('transaction-opt-multi','transaction-base','transaction-opt'),
    @('transaction-opt','transaction-opt-multi','transaction-base')
)
$pairCount = if ($Pilot -or $ConsumerProbe -or $LockProbe -or $TransactionProbe) { 1 } else { 3 }
$storageMonitor = $null
if ($CompareStorage) {
    . (Join-Path $PSScriptRoot 'seckill-storage-monitor.ps1')
    $storageMonitor = Start-StorageMonitor
}
try {
    for ($pair = 1; $pair -le $pairCount; $pair++) {
        $versions = if ($LockProbe) {
            @('workers4-prefetch8')
        } elseif ($CompareLockPrefetch) {
            $lockRuns[$pair - 1]
        } elseif ($CompareStorage) {
            $storageRuns[$pair - 1]
        } elseif ($ConsumerProbe -or $TransactionProbe) {
            @($leftVersion)
        } elseif ($pair % 2 -eq 1) {
            @($leftVersion,$rightVersion)
        } else {
            @($rightVersion,$leftVersion)
        }
        foreach ($version in $versions) {
            if ($CompareConsumer -or $ConsumerProbe) {
                $env:LOCALMIND_ORDER_CONSUMERS = if ($version -eq $leftVersion) { '1' } else { [string]$CandidateConsumers }
            }
            if ($lockMeasurement) {
                $consumers, $prefetch = $lockConfigs[$version]
                $env:LOCALMIND_ORDER_CONSUMERS = [string]$consumers
                $env:SPRING_RABBITMQ_LISTENER_SIMPLE_PREFETCH = [string]$prefetch
            }
            $jar = if ($version -eq $leftVersion) { $Jar01 } else { $Jar02 }
            $prefix = Join-Path $OutputDir "app-$pair-$version"
            $app = Start-Process -FilePath $java -ArgumentList @('-Xms256m','-Xmx512m','-jar',('"{0}"' -f $jar)) -PassThru -WindowStyle Hidden -RedirectStandardOutput "$prefix.log" -RedirectStandardError "$prefix.err"
            try {
                $port = 0
                $limit = [DateTime]::UtcNow.AddSeconds(45)
                do {
                    $raw = Get-Content -LiteralPath "$prefix.log" -Raw -Encoding UTF8
                    if ($raw -and $raw -match 'Tomcat started on port (\d+)') {
                        $port = [int]$Matches[1]
                        break
                    }
                    Start-Sleep -Milliseconds 500
                } while ([DateTime]::UtcNow -lt $limit -and -not $app.HasExited)
                if (-not $port) { throw "$version did not start. Read $prefix.log" }
                Wait-Quiet $version
                Invoke-Round $version $pair $port 10 2 -Warm
                if ($CompareLockPrefetch -or $transactionMeasurement) {
                    $settings = @(Invoke-Compose exec -T rabbitmq rabbitmqctl -q list_consumers --no-table-headers queue_name ack_required prefetch_count |
                        Where-Object { $_ -match '^localmind\.order\.seckill\.queue\t' })
                    $expected = "localmind.order.seckill.queue`ttrue`t$prefetch"
                    if ($settings.Count -ne $consumers -or @($settings | Where-Object { $_.TrimEnd() -ne $expected }).Count) {
                        throw "Unexpected broker consumer or prefetch settings for $version. Observed: $settings"
                    }
                    (@("queue`tack_required`tprefetch_count") + $settings) |
                        Set-Content -LiteralPath (Join-Path $OutputDir "broker-$pair-$version.tsv") -Encoding utf8
                }
                if ($Pilot) {
                    Invoke-Round $version $pair $port 8 2
                } else {
                    Invoke-Round $version $pair $port 20 5
                    Invoke-Round $version $pair $port 60 5
                }
            } finally {
                if (-not $app.HasExited) {
                    Stop-Process -InputObject $app -ErrorAction SilentlyContinue
                    $app.WaitForExit(10000) | Out-Null
                }
            }
        }
    }
} finally {
    if ($storageMonitor) { Stop-StorageMonitor $storageMonitor }
}

$binlogDir = Join-Path $OutputDir 'binlog-work'
[IO.Directory]::CreateDirectory($binlogDir) | Out-Null
foreach ($name in (Invoke-Compose exec -T db sh -c 'cd /var/lib/mysql && ls -1 binlog.[0-9]*')) {
    if ($name -notmatch '^binlog\.\d+$') { throw "Unexpected binlog filename: $name" }
    Invoke-Compose cp "db:/var/lib/mysql/$name" (Join-Path $binlogDir $name)
}
& (Join-Path $PSScriptRoot 'seckill-summary.ps1') -InputDir $OutputDir -MySqlBinlog $MySqlBinlog
if ($CompareOutbox) { & (Join-Path $PSScriptRoot 'seckill-outbox-profile.ps1') -InputDir $OutputDir }
if ($CompareConsumer -or $ConsumerProbe -or $lockMeasurement) {
    & (Join-Path $PSScriptRoot 'seckill-consumer-profile.ps1') -InputDir $OutputDir
}
if ($lockMeasurement) {
    & (Join-Path $PSScriptRoot 'seckill-lock-profile.ps1') -InputDir $OutputDir
}
if ($transactionMeasurement) {
    & (Join-Path $PSScriptRoot 'seckill-transaction-profile.ps1') -InputDir $OutputDir
}
if ($CommitTrace) {
    & (Join-Path $PSScriptRoot 'seckill-commit-profile.ps1') -InputDir $OutputDir
}
if ($CompareStorage) {
    & (Join-Path $PSScriptRoot 'seckill-storage-profile.ps1') -InputDir $OutputDir
}
