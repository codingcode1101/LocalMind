
#Requires -Version 7.5
param([Parameter(Mandatory)][string]$InputDir)

$ErrorActionPreference = 'Stop'
$InputDir = (Resolve-Path -LiteralPath $InputDir).Path
$metrics = @(Import-Csv -LiteralPath (Join-Path $InputDir 'round-metrics.csv'))
$phases = @(Import-Csv -LiteralPath (Join-Path $InputDir 'consumer-stage.csv'))
$commitEvents = @(Import-Csv -LiteralPath (Join-Path $InputDir 'db-commit-events.csv'))

function Read-LockStatus([string]$Path) {
    $values = @{}
    foreach ($line in (Get-Content -LiteralPath $Path)) {
        $name, $value = $line.Split([char]9, 2)
        $values[$name] = [long]$value
    }
    foreach ($field in 'database_epoch_us','Innodb_row_lock_waits','Innodb_row_lock_time','Innodb_row_lock_current_waits') {
        if (-not $values.ContainsKey($field)) { throw "Missing $field in $Path" }
    }
    $values
}

$graphReport = [Collections.Generic.List[object]]::new()
$roundReport = foreach ($metric in $metrics) {
    $dir = Join-Path $InputDir $metric.round
    $meta = Get-Content -LiteralPath (Join-Path $dir 'round.json') -Raw | ConvertFrom-Json
    $before = Read-LockStatus (Join-Path $dir 'innodb-before.tsv')
    $after = Read-LockStatus (Join-Path $dir 'innodb-after.tsv')
    $waits = $after.Innodb_row_lock_waits - $before.Innodb_row_lock_waits
    $totalMs = $after.Innodb_row_lock_time - $before.Innodb_row_lock_time
    if ($waits -lt 0 -or $totalMs -lt 0 -or $after.database_epoch_us -le $before.database_epoch_us) {
        throw "Counters reset during $($metric.round)"
    }
    if ($before.Innodb_row_lock_current_waits -ne 0 -or $after.Innodb_row_lock_current_waits -ne 0) {
        throw "Row locks pending at a round boundary: $($metric.round)"
    }
    $graphPath = Join-Path $dir 'row-lock-graph.tsv'
    if (Test-Path -LiteralPath $graphPath) {
        $samples = @(Import-Csv -LiteralPath $graphPath -Delimiter ([char]9))
        $ticks = @($samples | Select-Object -ExpandProperty database_us -Unique | ForEach-Object {[long]$_} | Sort-Object)
        if ($ticks.Count -lt 2) { throw "Missing graph sample timestamps in $graphPath" }
        $active = @($samples | Where-Object waiting_trx -ne 'NULL')
        $stock = @($active | Where-Object {
            $_.object_name -eq 'tb_seckill_voucher' -and $_.index_name -eq 'PRIMARY' -and
            $_.lock_type -eq 'RECORD' -and $_.lock_data -eq [string]$meta.voucher
        })
        $confirmedStock = @($stock | Where-Object blocking_status -eq 'GRANTED')
        $matchingCommits = @($commitEvents | Where-Object voucher_id -eq ([string]$meta.voucher) |
            ForEach-Object {[long]$_.immediate_commit_us} | Sort-Object)
        if (-not $matchingCommits.Count) { throw "Missing DB commit times for $($metric.round)" }
        $graphReport.Add([pscustomobject]@{
            round=$metric.round; threads=$metric.threads; voucher=$meta.voucher
            ticks=$ticks.Count; firstTickUs=$ticks[0]; lastTickUs=$ticks[-1]
            firstCommitUs=$matchingCommits[0]; lastCommitUs=$matchingCommits[-1]
            stockWaitingEdges=$stock.Count; otherWaitingEdges=($active.Count - $stock.Count)
            stockGrantedBlockerEdges=$confirmedStock.Count
            stockWaitingTicks=@($stock | Select-Object -ExpandProperty database_us -Unique).Count
            stockWaitingTransactions=@($stock | Select-Object -ExpandProperty waiting_trx -Unique).Count
        })
    }

    [pscustomobject]@{
        round=$metric.round; version=$metric.version; threads=$metric.threads; consumers=$meta.consumers; prefetch=$meta.prefetch
        requests=$metric.requests; committed=$metric.committed
        lockWaits=$waits; lockWaitMs=$totalMs
        lockWaitMsPerWait=if ($waits) { [Math]::Round($totalMs / $waits, 2) }
        lockWaitMsPerOrder=if ([int]$metric.committed) { [Math]::Round($totalMs / [int]$metric.committed, 2) }
        fromDbUs=$before.database_epoch_us; throughDbUs=$after.database_epoch_us
    }
}
$roundReport | Export-Csv -LiteralPath (Join-Path $InputDir 'innodb-rounds.csv') -Encoding utf8
if ($graphReport.Count) { $graphReport | Export-Csv -LiteralPath (Join-Path $InputDir 'row-lock-graph-summary.csv') -Encoding utf8 }

function Sum-Field($Group, [string]$Field) {
    [long]($Group | Measure-Object -Property $Field -Sum).Sum
}

$groupReport = foreach ($set in ($roundReport | Group-Object version,threads | Sort-Object Name)) {
    $match = $set.Group[0]
    $orders = Sum-Field $set.Group committed
    $waits = Sum-Field $set.Group lockWaits
    $ms = Sum-Field $set.Group lockWaitMs
    $timing = @{}
    foreach ($phase in ($phases | Where-Object { $_.threads -eq $match.threads -and $_.version -eq $match.version })) {
        if ([int]$phase.workers -ne $match.consumers -or [int]$phase.samples -ne $orders) {
            throw "Consumer sample coverage differs from $($match.version)/$($match.threads)"
        }
        $timing[$phase.phase] = $phase.p95Ms
    }
    if (-not $timing.Count) { throw "Missing consumer profile for $($match.version)/$($match.threads)" }
    [pscustomobject]@{
        version=$match.version; threads=$match.threads; consumers=$match.consumers; prefetch=$match.prefetch
        rounds=$set.Count; committed=$orders; lockWaits=$waits; lockWaitMs=$ms
        lockWaitMsPerWait=if ($waits) { [Math]::Round($ms / $waits, 2) }
        lockWaitMsPerOrder=if ($orders) { [Math]::Round($ms / $orders, 2) }
        confirmToDeliveryP95Ms=$timing.confirm_to_wire_delivery_ms; clientPrefetchP95Ms=$timing.client_prefetch_wait_ms
        stockSqlP95Ms=$timing.mysql_hot_stock_sql_ms; mysqlTransactionP95Ms=$timing.mysql_transaction_ms
        confirmToCommitP95Ms=$timing.confirm_to_binlog_commit_ms
    }
}
$groupReport | Export-Csv -LiteralPath (Join-Path $InputDir 'innodb-summary.csv') -Encoding utf8
$groupReport | Format-Table threads,consumers,prefetch,lockWaits,lockWaitMs,lockWaitMsPerOrder,clientPrefetchP95Ms,confirmToCommitP95Ms
