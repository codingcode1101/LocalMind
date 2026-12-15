
#Requires -Version 7.5
param([Parameter(Mandatory)][string]$InputDir)

$ErrorActionPreference = 'Stop'
$InputDir = (Resolve-Path -LiteralPath $InputDir).Path
$orders = @(Import-Csv -LiteralPath (Join-Path $InputDir 'mysql-transaction-orders.csv'))

function WindowSyncMs($Events, [long]$Start, [long]$End, [string]$ExcludeThread = '') {
    [long]$overlap = 0
    [long]$coveredUntil = $Start
    foreach ($event in $Events) {
        if ($event.start -ge $End) { break }
        if ($event.end -le $coveredUntil -or $event.thread -eq $ExcludeThread) { continue }
        $overlap += [Math]::Min($event.end, $End) - [Math]::Max($event.start, $coveredUntil)
        $coveredUntil = [Math]::Min($event.end, $End)
    }
    $overlap / 1000000000.0
}

function Read-Counters([string]$Path) {
    $values = @{}
    foreach ($line in Get-Content -LiteralPath $Path) {
        $key,$value = $line.Split([char]9, 2)
        $values[$key] = [long]$value
    }
    $values
}

function Percentile95($Values) {
    $sorted = @($Values | Sort-Object)
    if ($sorted.Count) {
        [Math]::Round([double]$sorted[[int][Math]::Ceiling($sorted.Count * .95) - 1], 3)
    }
}

function RoundedMean($Rows, [string]$Field) {
    if ($Rows.Count) { [Math]::Round(($Rows | Measure-Object -Property $Field -Average).Average, 3) }
}

$roundReport = [Collections.Generic.List[object]]::new()
$fileReport = [Collections.Generic.List[object]]::new()
$records = foreach ($round in ($orders | Group-Object round | Sort-Object Name)) {
    $dir = Join-Path $InputDir $round.Name
    $first = $round.Group[0]
    $before = Read-Counters (Join-Path $dir 'commit-status-before.tsv')
    $after = Read-Counters (Join-Path $dir 'commit-status-after.tsv')
    $commitKeys = [Collections.Generic.HashSet[string]]::new()
    foreach ($order in $round.Group) { [void]$commitKeys.Add("$($order.mysql_thread)/$($order.commit_event)") }
    $stages = @{}
    foreach ($s in (Import-Csv -LiteralPath (Join-Path $dir 'mysql-commit-stages.tsv') -Delimiter ([char]9))) {
        if ($s.nesting_event_type -eq 'STATEMENT') {
            $stages["$($s.thread_id)/$($s.event_id)"] = $s.nesting_event_id
        }
    }
    $events = @(foreach ($e in (Import-Csv -LiteralPath (Join-Path $dir 'mysql-commit-waits.tsv') -Delimiter ([char]9))) {
        [long]$start = $e.start_ps
        [long]$end = $e.end_ps
        if ($end -le $start) { continue }
        $kind = switch -Regex ($e.instrument) {
            '^wait/io/file/sql/binlog$' { if ($e.operation -eq 'sync') {'binlog_sync'} elseif ($e.operation -eq 'write') {'binlog_write'}; break }
            '^wait/io/file/innodb/innodb_log_file$' { if ($e.operation -eq 'sync') {'redo_sync'} elseif ($e.operation -eq 'write') {'redo_write'}; break }
            '^wait/synch/cond/sql/MYSQL_BIN_LOG::COND_done$' { 'group_follower'; break }
            '^wait/synch/.+/sql/MYSQL_BIN_LOG' { 'other_binlog_wait'; break }
            '^wait/synch/.+/innodb/log' { 'redo_latch'; break }
        }
        if (-not $kind) { continue }
        $parent = if ($e.nesting_event_type -eq 'STATEMENT') {
            $e.nesting_event_id
        } elseif ($e.nesting_event_type -eq 'STAGE') {
            $stages["$($e.thread_id)/$($e.nesting_event_id)"]
        }
        [pscustomobject]@{thread=$e.thread_id; event=$e.event_id
            start=$start; end=$end; kind=$kind; threadName=$e.thread_name; commitKey="$($e.thread_id)/$parent"}
    })
    # SQL/stage and wait timers have separate clock domains. Join by event ancestry.
    $linked = @($events | Where-Object { $commitKeys.Contains($_.commitKey) } | Sort-Object start,end)
    $byCommit = $linked | Group-Object commitKey -AsHashTable -AsString
    if ($byCommit.Count -ne $commitKeys.Count) { throw "Incomplete COMMIT child wait history in $($round.Name)" }
    [long]$firstStart = $linked[0].start
    [long]$lastEnd = ($linked | Measure-Object end -Maximum).Maximum
    $events = @($events | Where-Object { $_.end -gt $firstStart -and $_.start -lt $lastEnd } | Sort-Object start,end)
    $binlogSync = @($events | Where-Object kind -eq 'binlog_sync')
    $redoSync = @($events | Where-Object kind -eq 'redo_sync')
    if (-not $binlogSync.Count -or -not $redoSync.Count) { throw "Missing captured log sync events for $($round.Name)" }

    foreach ($event in $events | Where-Object kind -in 'binlog_sync','redo_sync','binlog_write','redo_write') {
        $fileReport.Add([pscustomobject]@{round=$round.Name;version=$first.version;threads=$first.threads
            first_observed_wait_ps=$firstStart;last_observed_wait_end_ps=$lastEnd;thread_id=$event.thread;event_id=$event.event
            thread_name=$event.threadName;operation=$event.kind;start_ps=$event.start;end_ps=$event.end
            elapsed_ms=($event.end-$event.start)/1000000000.0})
    }
    $roundReport.Add([pscustomobject]@{round=$round.Name;version=$first.version;threads=$first.threads
        committed=$round.Count;binlog_syncs=$binlogSync.Count;redo_syncs=$redoSync.Count
        redo_fsync_status_delta=if ($after.ContainsKey('Innodb_os_log_fsyncs')) {$after.Innodb_os_log_fsyncs-$before.Innodb_os_log_fsyncs}
        redo_log_waits_delta=if ($after.ContainsKey('Innodb_log_waits')) {$after.Innodb_log_waits-$before.Innodb_log_waits}
        redo_bytes_delta=if ($after.ContainsKey('Innodb_os_log_written')) {$after.Innodb_os_log_written-$before.Innodb_os_log_written}
        orders_per_binlog_sync_proxy=[Math]::Round($round.Count/$binlogSync.Count, 3)
    })
    foreach ($order in $round.Group) {
            $thread = $order.mysql_thread
            $local = @($byCommit["$thread/$($order.commit_event)"])
            [long]$start = $order.commit_start_ps
            [long]$end = $order.commit_end_ps
            [long]$waitStart = $local[0].start
            [long]$waitEnd = ($local | Measure-Object end -Maximum).Maximum
            $found = @{binlog_sync=0L;binlog_write=0L;redo_sync=0L;redo_write=0L
                group_follower=0L;other_binlog_wait=0L;redo_latch=0L}
            $followers = [Collections.Generic.List[object]]::new()
            [long]$firstOwnWrite = 0
            [long]$firstOwnSync = 0
            [long]$lastOwnSyncEnd = 0
            foreach ($e in $local) {
                [long]$from = $e.start
                [long]$to = $e.end
                $found[$e.kind] += $to-$from
                if ($e.kind -eq 'group_follower') {
                    $followers.Add(@($from,$to))
                } elseif ($e.kind -eq 'binlog_write') {
                    if (-not $firstOwnWrite) { $firstOwnWrite = $from }
                } elseif ($e.kind -eq 'binlog_sync') {
                    if (-not $firstOwnSync) { $firstOwnSync = $from }
                    $lastOwnSyncEnd = $to
                }
            }
            if (-not ($firstOwnSync -or $followers.Count)) {
                throw "Missing both binlog sync and group follower evidence for $($order.order_id)"
            }
            $followerBinlogOverlap = 0.0
            $followerRedoOverlap = 0.0
            foreach ($follower in $followers) {
                $followerBinlogOverlap += WindowSyncMs $binlogSync $follower[0] $follower[1] $thread
                $followerRedoOverlap += WindowSyncMs $redoSync $follower[0] $follower[1] $thread
            }
            [long]$total = $end-$start
            [long]$captured = 0
            foreach ($duration in $found.Values) { $captured += $duration }
            if ($captured -gt $total + 50000000) { throw "Overlapping own-thread wait scopes for $($order.order_id)" }
            [pscustomobject]@{round=$round.Name;version=$first.version;threads=$first.threads;order_id=$order.order_id
                mysql_thread=$thread;commit_event=$order.commit_event;commit_start_ps=$start;commit_end_ps=$end
                first_wait_start_ps=$waitStart;last_wait_end_ps=$waitEnd
                commit_ms=$total/1000000000.0;binlog_sync_ms=$found.binlog_sync/1000000000.0;binlog_write_ms=$found.binlog_write/1000000000.0
                redo_sync_direct_ms=$found.redo_sync/1000000000.0;redo_write_direct_ms=$found.redo_write/1000000000.0
                group_follower_ms=$found.group_follower/1000000000.0;other_binlog_coordination_ms=$found.other_binlog_wait/1000000000.0
                redo_latch_ms=$found.redo_latch/1000000000.0;unattributed_ms=[Math]::Max(0L, $total-$captured)/1000000000.0
                redo_sync_overlap_ms=(WindowSyncMs $redoSync $waitStart $waitEnd $thread)
                redo_overlap_before_own_binlog_write_ms=if ($firstOwnWrite) {WindowSyncMs $redoSync $waitStart $firstOwnWrite $thread}
                follower_binlog_sync_overlap_ms=$followerBinlogOverlap;follower_redo_sync_overlap_ms=$followerRedoOverlap
                first_wait_to_own_binlog_write_ms=if ($firstOwnWrite) {($firstOwnWrite-$waitStart)/1000000000.0}
                own_binlog_write_to_sync_start_ms=if ($firstOwnWrite -and $firstOwnSync) {($firstOwnSync-$firstOwnWrite)/1000000000.0}
                first_wait_to_own_binlog_sync_ms=if ($firstOwnSync) {($firstOwnSync-$waitStart)/1000000000.0}
                own_binlog_sync_end_to_last_wait_ms=if ($lastOwnSyncEnd) {($waitEnd-$lastOwnSyncEnd)/1000000000.0}
                waits_linked_by_parent=$local.Count}
    }
}

if ($records.Count -ne $orders.Count) { throw 'COMMIT trace does not cover all reconciled orders' }
$records | Sort-Object round,order_id | Export-Csv -LiteralPath (Join-Path $InputDir 'mysql-commit-orders.csv') -Encoding utf8
$fileReport | Export-Csv -LiteralPath (Join-Path $InputDir 'mysql-commit-file-events.csv') -Encoding utf8
$roundReport | Export-Csv -LiteralPath (Join-Path $InputDir 'mysql-commit-rounds.csv') -Encoding utf8
$distributions = foreach ($group in ($records | Group-Object round | Sort-Object Name)) {
    $first = $group.Group[0]
    $io = @($fileReport | Where-Object round -eq $first.round)
    $redo = @($io | Where-Object operation -eq 'redo_sync')
    $binlog = @($io | Where-Object operation -eq 'binlog_sync')
    $leaders = @($group.Group | Where-Object binlog_sync_ms -gt 0)
    [pscustomobject]@{round=$first.round;version=$first.version;threads=$first.threads;orders=$group.Count
        commit_p95_ms=(Percentile95 $group.Group.commit_ms);binlog_sync_p95_ms=(Percentile95 $binlog.elapsed_ms)
        redo_sync_p95_ms=(Percentile95 $redo.elapsed_ms)
        own_binlog_sync_orders=$leaders.Count;follower_orders=@($group.Group | Where-Object group_follower_ms -gt 0).Count
        first_wait_to_own_binlog_write_p95_ms=(Percentile95 $leaders.first_wait_to_own_binlog_write_ms)
        own_binlog_sync_end_to_last_wait_p95_ms=(Percentile95 $leaders.own_binlog_sync_end_to_last_wait_ms)}
}
$distributions | Export-Csv -LiteralPath (Join-Path $InputDir 'mysql-commit-round-distributions.csv') -Encoding utf8

$summary = foreach ($group in ($records | Group-Object version,threads | Sort-Object Name)) {
    $first = $group.Group[0]
    $files = @($fileReport | Where-Object {$_.version -eq $first.version -and $_.threads -eq $first.threads})
    $redo = @($files | Where-Object operation -eq 'redo_sync')
    $binlog = @($files | Where-Object operation -eq 'binlog_sync')
    $tailSize = [Math]::Ceiling($group.Count * .05)
    $tail = @($group.Group | Sort-Object @{Expression='commit_ms';Descending=$true},order_id | Select-Object -First $tailSize)
    $follower = @($group.Group | Where-Object group_follower_ms -gt 0)
    $tailFollower = @($tail | Where-Object group_follower_ms -gt 0)
    $tailDirect = @($tail | Where-Object binlog_sync_ms -gt 0)
    [pscustomobject]@{version=$first.version;threads=$first.threads;orders=$group.Count
        commit_p95_ms=(Percentile95 $group.Group.commit_ms);commit_mean_ms=(RoundedMean $group.Group commit_ms)
        binlog_sync_events=$binlog.Count;binlog_sync_p95_ms=(Percentile95 $binlog.elapsed_ms)
        binlog_sync_mean_ms=(RoundedMean $binlog elapsed_ms)
        redo_sync_events=$redo.Count;redo_sync_p95_ms=(Percentile95 $redo.elapsed_ms)
        redo_sync_mean_ms=(RoundedMean $redo elapsed_ms)
        followers=$follower.Count;follower_wait_p95_ms=(Percentile95 $follower.group_follower_ms)
        group_coordination_p95_ms=(Percentile95 $group.Group.other_binlog_coordination_ms)
        tail_orders=$tail.Count;tail_commit_mean_ms=(RoundedMean $tail commit_ms)
        tail_with_direct_binlog_sync=$tailDirect.Count;tail_with_follower_wait=$tailFollower.Count
        tail_own_binlog_sync_mean_ms=(RoundedMean $tail binlog_sync_ms)
        tail_first_wait_to_own_binlog_write_mean_ms=(RoundedMean @($tail | Where-Object { $null -ne $_.first_wait_to_own_binlog_write_ms }) first_wait_to_own_binlog_write_ms)
        tail_own_binlog_write_to_sync_mean_ms=(RoundedMean @($tail | Where-Object { $null -ne $_.own_binlog_write_to_sync_start_ms }) own_binlog_write_to_sync_start_ms)
        tail_own_binlog_sync_end_to_last_wait_mean_ms=(RoundedMean $tailDirect own_binlog_sync_end_to_last_wait_ms)
        tail_follower_mean_ms=(RoundedMean $tail group_follower_ms)
        tail_other_binlog_coordination_mean_ms=(RoundedMean $tail other_binlog_coordination_ms)
        tail_unattributed_mean_ms=(RoundedMean $tail unattributed_ms)
        tail_redo_overlap_mean_ms=(RoundedMean $tail redo_sync_overlap_ms)
        tail_redo_overlap_before_binlog_write_mean_ms=(RoundedMean @($tail | Where-Object { $null -ne $_.redo_overlap_before_own_binlog_write_ms }) redo_overlap_before_own_binlog_write_ms)
        tail_follower_binlog_overlap_mean_ms=(RoundedMean $tail follower_binlog_sync_overlap_ms)
        tail_follower_redo_overlap_mean_ms=(RoundedMean $tail follower_redo_sync_overlap_ms)
        waits_linked_by_parent=($group.Group | Measure-Object waits_linked_by_parent -Sum).Sum}
}
$summary | Export-Csv -LiteralPath (Join-Path $InputDir 'mysql-commit-summary.csv') -Encoding utf8
$summary | Format-Table version,threads,commit_p95_ms,binlog_sync_p95_ms,redo_sync_p95_ms,followers,follower_wait_p95_ms
