#Requires -Version 7.5
param([Parameter(Mandatory)][string]$InputDir, [switch]$RebuildEvents)

$ErrorActionPreference = 'Stop'
$InputDir = (Resolve-Path -LiteralPath $InputDir).Path
$samplePath = Join-Path $InputDir 'consumer-timing-events.csv'
if ((Test-Path -LiteralPath $samplePath) -and -not $RebuildEvents) {
    $timings = @(Import-Csv -LiteralPath $samplePath)
} else {
    $rounds = @{}
    foreach ($dir in (Get-ChildItem -LiteralPath $InputDir -Directory -Filter 'pair-*')) {
        $rounds[$dir.Name] = Get-Content -LiteralPath (Join-Path $dir.FullName 'round.json') -Raw | ConvertFrom-Json
    }
    $committed = @{}
    foreach ($sample in (Import-Csv -LiteralPath (Join-Path $InputDir 'joined-order-samples.csv'))) {
        if ($sample.order_id -and $sample.request_to_commit_ms) { $committed[$sample.order_id] = $sample }
    }

    $timings = foreach ($app in ($rounds.Values | Group-Object pair,version)) {
        $meta = $app.Group[0]
        $publish = @{}
        $receive = @{}
        $confirm = @{}
        $listeners = [Collections.Generic.List[object]]::new()
        $log = Join-Path $InputDir "app-$($meta.pair)-$($meta.version).log"
        foreach ($line in (Get-Content -LiteralPath $log -Encoding UTF8)) {
            if ($line -notmatch '"message":"(?:rabbit_publish|order_wire_publish|order_wire_delivery|order_consumer_timing)"') { continue }
            $event = $line | ConvertFrom-Json -DateKind String
            if (-not $event.timingAttempt) { continue }
            $attempt = $event.timingAttempt
            switch ($event.message) {
                'order_wire_publish' { $publish[$attempt] = $event }
                'order_wire_delivery' {
                    $receiveKey = "$attempt/$($event.deliveryTag)"
                    if (-not $receive.ContainsKey($receiveKey)) { $receive[$receiveKey] = [Collections.Generic.List[object]]::new() }
                    $receive[$receiveKey].Add($event)
                }
                'rabbit_publish' {
                    if ($event.state -eq 'CONFIRMED') { $confirm[$attempt] = $event }
                }
                'order_consumer_timing' {
                    if ($event.acked -and $event.outcome -eq 'SUCCESS' -and $event.stockUpdateEndNs -gt $event.stockUpdateStartNs) {
                        $listeners.Add($event)
                    }
                }
            }
        }

        foreach ($handler in $listeners) {
            $attempt = $handler.timingAttempt
            $txPub = $publish[$attempt]
            $ack = $confirm[$attempt]
            if (-not $txPub -or -not $ack -or $txPub.messageId -notmatch '^order:([1-9][0-9]+)$') { continue }
            $id = $Matches[1]
            $db = $committed[$id]
            if (-not $db) { continue }
            $received = $receive["$attempt/$($handler.deliveryTag)"] |
                Where-Object wireNs -LE $handler.listenerStartNs | Sort-Object wireNs -Descending | Select-Object -First 1
            if (-not $received) { continue }
            $waitingBroker = ($received.wireNs - $txPub.wireNs) / 1000000.0
            $waitingClient = ($handler.listenerStartNs - $received.wireNs) / 1000000.0
            $beforeTx = ($handler.transactionStartNs - $handler.listenerStartNs) / 1000000.0
            $tx = ($handler.transactionEndNs - $handler.transactionStartNs) / 1000000.0
            $afterTx = ($handler.listenerEndNs - $handler.transactionEndNs) / 1000000.0
            $hotStock = ($handler.stockUpdateEndNs - $handler.stockUpdateStartNs) / 1000000.0
            if ($waitingBroker -lt 0 -or $waitingClient -lt 0 -or $beforeTx -lt 0 -or $tx -le 0 -or $afterTx -lt 0) {
                throw "Non-monotonic phases for order $id"
            }
            $round = $rounds[$db.round]
            [pscustomobject]@{
                round=$db.round; version=$round.version; threads=$round.threads; order_id=$id; attempt_id=$attempt
                delivery_tag=$handler.deliveryTag; tries=$handler.tries; mysql_binlog_commit_us=$db.mysql_commit_us
                worker_thread=$handler.process.thread.name
                confirm_wall_ms=$ack.outcomeAtMs
                publish_wire_ns=$txPub.wireNs; confirm_ns=$ack.confirmNs; delivery_wire_ns=$received.wireNs
                listener_start_ns=$handler.listenerStartNs; transaction_start_ns=$handler.transactionStartNs
                stock_sql_start_ns=$handler.stockUpdateStartNs; stock_sql_end_ns=$handler.stockUpdateEndNs
                transaction_return_ns=$handler.transactionEndNs; redis_settle_end_ns=$handler.settlementEndNs
                ack_return_ns=$handler.listenerEndNs
                publish_to_wire_delivery_ms=$waitingBroker
                confirm_to_wire_delivery_ms=($received.wireNs - $ack.confirmNs) / 1000000.0
                client_prefetch_wait_ms=$waitingClient; handler_before_tx_ms=$beforeTx
                mysql_transaction_ms=$tx; mysql_hot_stock_sql_ms=$hotStock
                handler_after_tx_ms=$afterTx; handler_outside_tx_ms=($beforeTx + $afterTx)
                handler_total_ms=($beforeTx + $tx + $afterTx)
                confirm_to_transaction_return_ms=($handler.transactionEndNs - $ack.confirmNs) / 1000000.0
                confirm_to_binlog_commit_ms=([long]$db.http_started_ms - [long]$ack.outcomeAtMs + [double]$db.request_to_commit_ms)
            }
        }
    }

    if ($timings.Count -ne $committed.Count -or @($timings | Group-Object order_id).Count -ne $committed.Count) {
        throw "Expected one timing row per committed order. Matched $($timings.Count) of $($committed.Count)."
    }
    $timings | Sort-Object round,order_id | Export-Csv -LiteralPath $samplePath -Encoding utf8
}

function Bucket([object[]]$Rows, [string]$Metric) {
    $numbers = @($Rows | ForEach-Object { [double]$_.$Metric } | Sort-Object)
    [pscustomobject]@{
        mean = [Math]::Round(($numbers | Measure-Object -Average).Average, 2)
        p95 = [Math]::Round($numbers[[int][Math]::Ceiling($numbers.Count * .95) - 1], 2)
    }
}

$phaseFields = @(
    'publish_to_wire_delivery_ms','confirm_to_wire_delivery_ms','client_prefetch_wait_ms','handler_before_tx_ms',
    'mysql_transaction_ms','mysql_hot_stock_sql_ms','handler_after_tx_ms','handler_outside_tx_ms',
    'handler_total_ms','confirm_to_transaction_return_ms','confirm_to_binlog_commit_ms'
)
$report = foreach ($group in ($timings | Group-Object version,threads | Sort-Object Name)) {
    $first = $group.Group[0]
    $workers = @($group.Group | Select-Object -ExpandProperty worker_thread -Unique).Count
    foreach ($field in $phaseFields) {
        $stats = Bucket -Rows $group.Group -Metric $field
        [pscustomobject]@{version=$first.version;threads=$first.threads;workers=$workers;samples=$group.Count;phase=$field;meanMs=$stats.mean;p95Ms=$stats.p95}
    }
}
$report | Export-Csv -LiteralPath (Join-Path $InputDir 'consumer-stage.csv') -Encoding utf8
$report | Format-Table
