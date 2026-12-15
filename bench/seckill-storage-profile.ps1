
#Requires -Version 7.5
param([Parameter(Mandatory)][string]$InputDir)

$ErrorActionPreference = 'Stop'
$InputDir = (Resolve-Path -LiteralPath $InputDir).Path

function Percentile($Values, [double]$Fraction) {
    $sorted = @($Values | Where-Object { $null -ne $_ } | ForEach-Object {[double]$_} | Sort-Object)
    if ($sorted.Count) { [Math]::Round($sorted[[int][Math]::Ceiling($sorted.Count * $Fraction) - 1], 3) }
}
function Mean($Values) {
    $items = @($Values | ForEach-Object {[double]$_})
    if ($items.Count) { [Math]::Round(($items | Measure-Object -Average).Average, 3) }
}
function Correlation($Rows) {
    if ($Rows.Count -lt 4) { return }
    $mx = ($Rows | Measure-Object -Property probeSyncMs -Average).Average
    $my = ($Rows | Measure-Object -Property binlogMeanMs -Average).Average
    $sumX = $sumY = $sumXY = 0.0
    foreach ($row in $Rows) {
        $dx = $row.probeSyncMs - $mx
        $dy = $row.binlogMeanMs - $my
        $sumXY += $dx * $dy
        $sumX += $dx * $dx
        $sumY += $dy * $dy
    }
    if ($sumX -gt 0 -and $sumY -gt 0) {
        [Math]::Round($sumXY / [Math]::Sqrt($sumX * $sumY), 3)
    }
}

$windows = @(Import-Csv -LiteralPath (Join-Path $InputDir 'innodb-rounds.csv'))
$roundResults = @(Import-Csv -LiteralPath (Join-Path $InputDir 'round-metrics.csv'))
$counts = @(Import-Csv -LiteralPath (Join-Path $InputDir 'mysql-commit-rounds.csv'))
$timings = @(Import-Csv -LiteralPath (Join-Path $InputDir 'mysql-commit-round-distributions.csv'))
$traces = Import-Csv -LiteralPath (Join-Path $InputDir 'mysql-commit-orders.csv') | Group-Object round -AsHashTable -AsString
$serverOrders = @{}
foreach ($order in Import-Csv -LiteralPath (Join-Path $InputDir 'mysql-transaction-orders.csv')) {
    $serverOrders[$order.order_id] = [long]$order.binlog_commit_us
}
$files = Import-Csv -LiteralPath (Join-Path $InputDir 'mysql-commit-file-events.csv') | Group-Object round -AsHashTable -AsString
$volume = @(foreach ($p in Import-Csv -LiteralPath (Join-Path $InputDir 'docker-volume-sync.csv')) {
    [pscustomobject]@{epoch=[long]$p.epoch_us; syncMs=[double]$p.sync_us/1000.0; writeMs=[double]$p.write_us/1000.0
        device=$p.device; flushes=[long]$p.flushes_completed; flushMs=[long]$p.flush_ms}
})
if ($volume.Count -lt 2) { throw 'Docker volume sentinel samples are missing' }

$disk = @(Import-Csv -LiteralPath (Join-Path $InputDir 'host-physical-disk.csv'))
$hostIntervals = foreach ($diskGroup in ($disk | Where-Object name -ne '_Total' | Group-Object name | Sort-Object Name)) {
    $series = @($diskGroup.Group | Sort-Object {[long]$_.epoch_us})
    for ($i = 1; $i -lt $series.Count; $i++) {
        $previous = $series[$i - 1]
        $current = $series[$i]
        [long]$start = $previous.epoch_us
        [long]$end = $current.epoch_us
        $writes = [long]$current.write_base - [long]$previous.write_base
        $duration = [long]$current.write_time_raw - [long]$previous.write_time_raw
        [long]$freq = $current.freq
        if ($end -le $start -or $writes -lt 0 -or $duration -lt 0 -or $freq -le 0) { continue }
        [pscustomobject]@{disk=$diskGroup.Name; startUs=$start; endUs=$end
            midUs=$start+[long](($end-$start)/2); writes=$writes; queue=[int]$current.queue_length
            writeAvgMs=if ($writes) { [Math]::Round(1000.0*$duration/$freq/$writes, 6) }}
    }
}

$volumeSamples = [Collections.Generic.List[object]]::new()
$hostSamples = [Collections.Generic.List[object]]::new()
$matchedBins = [Collections.Generic.List[object]]::new()
$result = foreach ($w in ($windows | Sort-Object round)) {
    $round = $w.round
    $commitCounts = $counts | Where-Object round -eq $round
    $commitStats = $timings | Where-Object round -eq $round
    $metric = $roundResults | Where-Object round -eq $round
    $meta = Get-Content -LiteralPath (Join-Path $InputDir "$round/round.json") -Raw | ConvertFrom-Json
    [long]$a = $w.fromDbUs
    [long]$b = $w.throughDbUs
    $sentinels = @($volume | Where-Object { $_.epoch -ge $a -and $_.epoch -le $b })
    if ($sentinels.Count -lt 3) { throw "Storage probe did not cover $round" }
    $binlog = @($files[$round] | Where-Object operation -eq 'binlog_sync')
    $followerCount = @($traces[$round] | Where-Object {[double]$_.group_follower_ms -gt 0}).Count
    $ownSync = @($traces[$round] | Where-Object {[double]$_.binlog_sync_ms -gt 0})
    if ($binlog.Count -ne [int]$commitCounts.binlog_syncs -or $binlog.Count -eq 0) { throw "Incomplete binlog sample count for $round" }
    [long]$firstSync = ($binlog | ForEach-Object { [long]$_.start_ps } | Measure-Object -Minimum).Minimum
    [long]$lastSync = ($binlog | ForEach-Object { [long]$_.end_ps } | Measure-Object -Maximum).Maximum
    $syncSpan = ($lastSync-$firstSync)/1000000000000.0

    for ($i = 0; $i -lt $sentinels.Count; $i++) {
        $probe = $sentinels[$i]
        $deltaFlushMs = $null
        if ($i -gt 0) {
            $prev = $sentinels[$i-1]
            $flushCount = $probe.flushes - $prev.flushes
            if ($flushCount -gt 0 -and $probe.flushMs -ge $prev.flushMs) {
                $deltaFlushMs = [Math]::Round(($probe.flushMs-$prev.flushMs)/$flushCount, 6)
            }
        }
        $volumeSamples.Add([pscustomobject]@{round=$round;version=$w.version;threads=$w.threads; epochUs=$probe.epoch
            device=$probe.device; syncMs=$probe.syncMs; writeMs=$probe.writeMs; vmBlockFlushAvgMs=$deltaFlushMs})
    }

    $hostStart = $a - [long][Math]::Round([double]$metric.clockOffsetBeforeUs)
    $hostEnd = $b - [long][Math]::Round([double]$metric.clockOffsetAfterUs)
    foreach ($h in ($hostIntervals | Where-Object {$_.midUs -ge $hostStart -and $_.midUs -le $hostEnd})) {
        $hostSamples.Add([pscustomobject]@{round=$round;version=$w.version;threads=$w.threads;disk=$h.disk;startUs=$h.startUs
            endUs=$h.endUs;writes=$h.writes;writeAvgMs=$h.writeAvgMs;queue=$h.queue})
    }

    $nearby = @{}
    foreach ($order in $ownSync) {
        $time = $serverOrders[$order.order_id]
        $best = $null
        [long]$distance = 350001
        foreach ($probe in $sentinels) {
            $d = [Math]::Abs($probe.epoch - $time)
            if ($d -lt $distance) { $distance = $d; $best = $probe }
        }
        if (-not $best) { continue }
        if (-not $nearby.ContainsKey($best.epoch)) {
            $nearby[$best.epoch] = [Collections.Generic.List[double]]::new()
        }
        $nearby[$best.epoch].Add([double]$order.binlog_sync_ms)
    }
    foreach ($probe in $sentinels) {
        if ($nearby.ContainsKey($probe.epoch)) {
            $matchedBins.Add([pscustomobject]@{round=$round;version=$w.version;threads=$w.threads
                epochUs=$probe.epoch;probeSyncMs=$probe.syncMs;leaders=$nearby[$probe.epoch].Count
                binlogMeanMs=(Mean $nearby[$probe.epoch]);binlogP95Ms=(Percentile $nearby[$probe.epoch] .95)})
        }
    }

    [pscustomobject]@{round=$round;version=$w.version;threads=$w.threads;vouchers=@($meta.vouchers).Count;committed=$w.committed
        binlogSyncs=$binlog.Count; ownSyncOrders=$ownSync.Count; followerOrders=$followerCount
        binlogSyncSpanSeconds=$syncSpan
        syncsPer100Orders=[Math]::Round($binlog.Count*100.0/[int]$w.committed, 2)
        observedSyncMsPerOrder=[Math]::Round(($binlog | Measure-Object elapsed_ms -Sum).Sum/[int]$w.committed, 3)
        binlogSyncP95Ms=$commitStats.binlog_sync_p95_ms;commitP95Ms=$commitStats.commit_p95_ms
        sentinelSamples=$sentinels.Count;sentinelP50Ms=(Percentile $sentinels.syncMs .5);sentinelP95Ms=(Percentile $sentinels.syncMs .95)}
}
$result | Export-Csv -LiteralPath (Join-Path $InputDir 'storage-rounds.csv') -Encoding utf8
$volumeSamples | Export-Csv -LiteralPath (Join-Path $InputDir 'storage-volume-windows.csv') -Encoding utf8
$hostSamples | Export-Csv -LiteralPath (Join-Path $InputDir 'storage-host-windows.csv') -Encoding utf8
$matchedBins | Export-Csv -LiteralPath (Join-Path $InputDir 'storage-binlog-probe-windows.csv') -Encoding utf8

$summary = foreach ($group in ($result | Group-Object version,threads | Sort-Object Name)) {
    $first = $group.Group[0]
    $groupOrders = ($group.Group | Measure-Object committed -Sum).Sum
    $groupFiles = @($group.Group | ForEach-Object { $files[$_.round] } | Where-Object operation -eq 'binlog_sync')
    $cohort = @($volumeSamples | Where-Object { $_.version -eq $first.version -and $_.threads -eq $first.threads })
    $bins = @($matchedBins | Where-Object { $_.version -eq $first.version -and $_.threads -eq $first.threads })
    $syncSpan = ($group.Group | Measure-Object binlogSyncSpanSeconds -Sum).Sum
    [pscustomobject]@{version=$first.version;threads=$first.threads;vouchers=$first.vouchers;rounds=$group.Count;committed=$groupOrders
        binlogSyncs=$groupFiles.Count;syncsPer100Orders=[Math]::Round($groupFiles.Count*100.0/$groupOrders,2)
        ordersPerSync=[Math]::Round($groupOrders/$groupFiles.Count,3)
        binlogSyncsPerSecond=[Math]::Round($groupFiles.Count/$syncSpan,2)
        followerOrders=($group.Group | Measure-Object followerOrders -Sum).Sum
        binlogSyncP50Ms=(Percentile $groupFiles.elapsed_ms .5);binlogSyncP95Ms=(Percentile $groupFiles.elapsed_ms .95)
        observedSyncMsPerOrder=[Math]::Round(($groupFiles | Measure-Object elapsed_ms -Sum).Sum/$groupOrders,3)
        sentinelSamples=$cohort.Count;sentinelP50Ms=(Percentile $cohort.syncMs .5);sentinelP95Ms=(Percentile $cohort.syncMs .95)
        vmBlockFlushWindowP95Ms=(Percentile $cohort.vmBlockFlushAvgMs .95)
        comparableSentinelBins=$bins.Count;binlogSentinelPearson=(Correlation $bins)}
}
$summary | Export-Csv -LiteralPath (Join-Path $InputDir 'storage-summary.csv') -Encoding utf8
$hostSummary = foreach ($group in ($hostSamples | Group-Object version,threads,disk | Sort-Object Name)) {
    $first = $group.Group[0]
    $active = @($group.Group | Where-Object writes -gt 0)
    [pscustomobject]@{version=$first.version;threads=$first.threads;disk=$first.disk;windows=$group.Count
        windowsWithWrites=$active.Count;hostWriteAvgP50Ms=(Percentile $active.writeAvgMs .5)
        hostWriteAvgP95Ms=(Percentile $active.writeAvgMs .95);queueP95=(Percentile $group.Group.queue .95)}
}
$hostSummary | Export-Csv -LiteralPath (Join-Path $InputDir 'storage-host-summary.csv') -Encoding utf8
$summary | Format-Table version,threads,committed,ordersPerSync,followerOrders,binlogSyncP95Ms,sentinelP95Ms,binlogSentinelPearson
