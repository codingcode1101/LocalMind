
#Requires -Version 7.5
param([Parameter(Mandatory)][string]$InputDir)

$ErrorActionPreference = 'Stop'
$InputDir = (Resolve-Path -LiteralPath $InputDir).Path
$commits = Import-Csv -LiteralPath (Join-Path $InputDir 'db-commit-events.csv')
$clockAnomalies = [Collections.Generic.List[object]]::new()

function Milliseconds([long]$From, [long]$To) {
    ($To - $From) / 1000000000.0
}

$report = foreach ($dir in Get-ChildItem -LiteralPath $InputDir -Directory -Filter 'pair-*' | Sort-Object Name) {
    $meta = Get-Content -LiteralPath (Join-Path $dir.FullName 'round.json') -Raw | ConvertFrom-Json
    $expected = @{}
    $ids = if ($meta.vouchers) { $meta.vouchers } else { @($meta.voucher) }
    foreach ($row in $commits | Where-Object { $_.voucher_id -in $ids }) {
        $expected[$row.order_id] = $row
    }
    $seen = [Collections.Generic.HashSet[string]]::new()
    foreach ($thread in (Import-Csv -LiteralPath (Join-Path $dir.FullName 'mysql-statements.tsv') -Delimiter ([char]9) | Group-Object thread_id)) {
        $tx = [Collections.Generic.List[object]]::new()
        foreach ($event in ($thread.Group | Sort-Object { [long]$_.event_id })) {
            if ($event.operation -notin 'COMMIT','ROLLBACK') {
                $tx.Add($event)
                continue
            }
            if ($event.operation -ne 'COMMIT') {
                $tx.Clear()
                continue
            }
            $matching = @($tx | Where-Object { $_.operation -eq 'ORDER_INSERT' -and $expected.ContainsKey($_.order_id) })
            if ($matching.Count) {
                $insert = $matching[0]
                $stock = @($tx | Where-Object operation -eq 'STOCK')
                $decision = @($tx | Where-Object operation -eq 'DECISION')
                if ($matching.Count -ne 1 -or $stock.Count -ne 1 -or $decision.Count -ne 1 -or
                    $stock[0].voucher_id -ne [string]$expected[$insert.order_id].voucher_id -or $decision[0].order_id -ne $insert.order_id -or
                    @($insert,$stock[0],$decision[0] | Where-Object rows_affected -ne '1').Count -or
                    -not $seen.Add($insert.order_id)) {
                    throw "Inconsistent statement sequence for $($dir.Name) order $($insert.order_id)"
                }

                $isBaseline = $meta.version -eq 'transaction-base'
                $stock = $stock[0]
                $decision = $decision[0]
                if ($isBaseline) {
                    $chain = @($stock, $insert, $decision, $event)
                } else {
                    $chain = @($insert, $decision, $stock, $event)
                }
                $monotonic = $true
                for ($i = 1; $i -lt $chain.Count; $i++) {
                    $previous = $chain[$i-1]
                    $next = $chain[$i]
                    if ([long]$next.event_id -le [long]$previous.event_id) {
                        throw "Unexpected statement execution order for $($insert.order_id) in $($dir.Name)"
                    }
                    if ([long]$next.start_ps -lt [long]$previous.end_ps) {
                        $monotonic = $false
                        $clockAnomalies.Add([pscustomobject]@{round=$dir.Name;order_id=$insert.order_id;thread=$thread.Name
                            previous_event=$previous.event_id;previous_operation=$previous.operation;previous_end_ps=$previous.end_ps
                            next_event=$next.event_id;next_operation=$next.operation;next_start_ps=$next.start_ps})
                    }
                }

                [pscustomobject]@{
                    round=$dir.Name; version=$meta.version; threads=$meta.threads; order_id=$insert.order_id
                    voucher_id=$expected[$insert.order_id].voucher_id; mysql_thread=$thread.Name; binlog_commit_us=$expected[$insert.order_id].immediate_commit_us
                    stock_event=$stock.event_id; stock_start_ps=$stock.start_ps; stock_end_ps=$stock.end_ps
                    insert_event=$insert.event_id; insert_start_ps=$insert.start_ps; insert_end_ps=$insert.end_ps
                    decision_event=$decision.event_id; decision_start_ps=$decision.start_ps; decision_end_ps=$decision.end_ps
                    commit_event=$event.event_id; commit_start_ps=$event.start_ps; commit_end_ps=$event.end_ps
                    stock_sql_ms=(Milliseconds $stock.start_ps $stock.end_ps)
                    order_insert_sql_ms=(Milliseconds $insert.start_ps $insert.end_ps)
                    decision_sql_ms=(Milliseconds $decision.start_ps $decision.end_ps)
                    stock_end_to_insert_end_ms=if ($monotonic) { Milliseconds $stock.end_ps $insert.end_ps }
                    stock_end_to_decision_end_ms=if ($monotonic) { Milliseconds $stock.end_ps $decision.end_ps }
                    last_write_to_commit_start_ms=if ($monotonic) { Milliseconds $chain[2].end_ps $event.start_ps }
                    stock_end_to_commit_start_ms=if ($monotonic) { Milliseconds $stock.end_ps $event.start_ps }
                    commit_sql_ms=(Milliseconds $event.start_ps $event.end_ps)
                    stock_end_to_commit_end_ms=if ($monotonic) { Milliseconds $stock.end_ps $event.end_ps }
                }
            }
            $tx.Clear()
        }
    }
    if ($seen.Count -ne $expected.Count -or $seen.Count -ne $meta.mysqlOrders) {
        throw "Only $($seen.Count) of $($expected.Count) committed orders had full MySQL statement samples in $($dir.Name)"
    }
}

$report | Sort-Object round,order_id | Export-Csv -LiteralPath (Join-Path $InputDir 'mysql-transaction-orders.csv') -Encoding utf8
if ($clockAnomalies.Count) {
    $clockAnomalies | Sort-Object round,order_id,previous_event |
        Export-Csv -LiteralPath (Join-Path $InputDir 'mysql-statement-clock-anomalies.csv') -Encoding utf8
}

$fields = 'stock_sql_ms','order_insert_sql_ms','decision_sql_ms','stock_end_to_insert_end_ms',
    'stock_end_to_decision_end_ms','last_write_to_commit_start_ms','stock_end_to_commit_start_ms','commit_sql_ms',
    'stock_end_to_commit_end_ms'
$groups = foreach ($group in ($report | Group-Object version,threads | Sort-Object Name)) {
    $first = $group.Group[0]
    foreach ($field in $fields) {
        $values = @($group.Group | Where-Object { $null -ne $_.$field } | ForEach-Object {[double]$_.$field} | Sort-Object)
        if (-not $values.Count) { throw "No valid samples for $field in $($group.Name)" }
        [pscustomobject]@{
            version=$first.version; threads=$first.threads; samples=$values.Count; phase=$field
            meanMs=[math]::Round(($values | Measure-Object -Average).Average, 3)
            p95Ms=[math]::Round($values[[int][math]::Ceiling($values.Count * .95) - 1], 3)
        }
    }
}
$groups | Export-Csv -LiteralPath (Join-Path $InputDir 'mysql-transaction-stages.csv') -Encoding utf8
$groups | Format-Table
