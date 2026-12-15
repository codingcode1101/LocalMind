#Requires -Version 7.0
param(
    [Parameter(Mandatory)][string]$InputDir,
    [string]$MySqlBinlog,
    [switch]$FromExport
)

$ErrorActionPreference = 'Stop'
$InputDir = (Resolve-Path -LiteralPath $InputDir).Path
$runs = @(Get-ChildItem -LiteralPath $InputDir -Directory -Filter 'pair-*' | Sort-Object Name)
if (-not $runs.Count) { throw 'No measured rounds' }
$metas = @{}
$vouchers = [Collections.Generic.HashSet[long]]::new()
foreach ($run in $runs) {
    $meta = Get-Content -LiteralPath (Join-Path $run.FullName 'round.json') -Raw | ConvertFrom-Json
    $metas[$run.Name] = $meta
    $ids = if ($meta.vouchers) { $meta.vouchers } else { @($meta.voucher) }
    foreach ($id in $ids) { [void]$vouchers.Add([long]$id) }
}

function Get-CommitRows {
    param([System.IO.FileInfo[]]$Files)
    foreach ($file in $Files) {
        $original = 0L
        $immediate = 0L
        $xid = 0L
        $row = $null
        $orders = [Collections.Generic.List[object]]::new()
        & $MySqlBinlog --verify-binlog-checksum --base64-output=DECODE-ROWS -vv $file.FullName |
            ForEach-Object {
                $line = $_
                if ($line -match '^# original_commit_timestamp=(\d+)') {
                    $original = [long]$Matches[1]
                    $immediate = 0L
                    $xid = 0L
                    $orders.Clear()
                    $row = $null
                } elseif ($line -match '^# immediate_commit_timestamp=(\d+)') {
                    $immediate = [long]$Matches[1]
                } elseif ($line -match '\bXid = (\d+)') {
                    $xid = [long]$Matches[1]
                } elseif ($line -match '^### INSERT INTO [\x60]localmind[\x60]\.[\x60]tb_voucher_order[\x60]$') {
                    $row = @{}
                } elseif ($null -ne $row -and $line -match '^###\s+@([123])=(\d+)(\s|$)') {
                    $row[[int]$Matches[1]] = [long]$Matches[2]
                    if ($row.Count -eq 3) {
                        if ($vouchers.Contains($row[3])) {
                            $orders.Add([pscustomobject]@{order_id=$row[1]; buyer_id=$row[2]; voucher_id=$row[3]})
                        }
                        $row = $null
                    }
                } elseif ($line -match '^COMMIT(?:/|;|$)') {
                    foreach ($order in $orders) {
                        if ($original -le 0 -or $immediate -le 0 -or $xid -le 0) {
                            throw 'Missing commit timestamp or XID in a measured order transaction.'
                        }
                        [pscustomobject]@{
                            order_id=$order.order_id; buyer_id=$order.buyer_id; voucher_id=$order.voucher_id
                            binlog=$file.Name; xid=$xid; original_commit_us=$original; immediate_commit_us=$immediate
                        }
                    }
                    $orders.Clear()
                    $row = $null
                }
            }
        if ($LASTEXITCODE -ne 0) { throw "mysqlbinlog failed for $($file.Name)" }
    }
}

function Best-Probe([string]$Path) {
    $samples = foreach ($p in (Import-Csv -LiteralPath $Path)) {
        $start = [long]$p.hostBeforeUs
        $end = [long]$p.hostAfterUs
        $midpoint = $start + ($end - $start) / 2.0
        [pscustomobject]@{hostUs=$midpoint; offsetUs=([long]$p.databaseUs - $midpoint); rttUs=($end - $start)}
    }
    $samples | Where-Object rttUs -GT 0 | Sort-Object rttUs | Select-Object -First 1
}

function P95([double[]]$Samples) {
    if (-not $Samples.Count) { return $null }
    $sorted = @($Samples | Sort-Object)
    [Math]::Round($sorted[[int][Math]::Ceiling($sorted.Count * .95) - 1], 2)
}

function Mean([double[]]$Samples) {
    if (-not $Samples.Count) { return $null }
    [Math]::Round(($Samples | Measure-Object -Average).Average, 2)
}

$commitExport = Join-Path $InputDir 'db-commit-events.csv'
if ($FromExport) {
    $commits = @(Import-Csv -LiteralPath $commitExport)
} else {
    if (-not $MySqlBinlog) { throw 'Supply -MySqlBinlog to read binary logs or use -FromExport.' }
    $binlogDir = Join-Path $InputDir 'binlog-work'
    $bins = @(Get-ChildItem -LiteralPath $binlogDir -File -Filter 'binlog.*' | Sort-Object Name)
    if (-not $bins.Count) { throw 'No binary logs captured' }
    $commits = @(Get-CommitRows -Files $bins)
    $commits | Export-Csv -LiteralPath $commitExport -Encoding utf8
}
if (-not $commits.Count) { throw 'No measured order COMMIT entries found.' }
$evidence = [Collections.Generic.List[object]]::new()
$roundResults = foreach ($run in $runs) {
    $meta = $metas[$run.Name]
    $startProbe = Best-Probe (Join-Path $run.FullName 'clock-before.csv')
    $endProbe = Best-Probe (Join-Path $run.FullName 'clock-after.csv')
    if (-not $startProbe -or -not $endProbe -or $endProbe.hostUs -le $startProbe.hostUs) {
        throw "Missing valid clock probe for $($run.Name)"
    }

    $byOrder = @{}
    $ids = if ($meta.vouchers) { $meta.vouchers } else { @($meta.voucher) }
    $voucherCommits = @($commits | Where-Object { $_.voucher_id -in $ids })
    foreach ($commit in $voucherCommits) {
        if ($byOrder.ContainsKey([string]$commit.order_id)) { throw "Duplicate commit samples for $($commit.order_id)" }
        $byOrder[[string]$commit.order_id] = $commit
    }
    $rows = @(Import-Csv -LiteralPath (Join-Path $run.FullName 'http.jtl'))
    $http = @($rows | ForEach-Object { [double]$_.elapsed })
    $accepted = @($rows | Where-Object success -EQ 'true').Count
    $first = ($rows | ForEach-Object { [long]$_.timeStamp } | Measure-Object -Minimum).Minimum
    $lastHttp = ($rows | ForEach-Object { [long]$_.timeStamp + [int]$_.elapsed } | Measure-Object -Maximum).Maximum
    $matched = 0
    $endDb = [double]$first
    $orderTimes = [Collections.Generic.List[double]]::new()
    $afterHttpTimes = [Collections.Generic.List[double]]::new()
    $joined = [Collections.Generic.HashSet[string]]::new()
    foreach ($sample in $rows) {
        $commit = if ($sample.order_id) { $byOrder[$sample.order_id] }
        $dbMs = $null
        $offset = $null
        $endToEnd = $null
        if ($sample.success -eq 'true' -and $commit -and $commit.buyer_id -eq [long]$sample.buyer_id -and
                (-not $sample.voucher_id -or $commit.voucher_id -eq [long]$sample.voucher_id) -and
                $joined.Add($sample.order_id)) {
            $fraction = ([long]$sample.timeStamp * 1000 - $startProbe.hostUs) / ($endProbe.hostUs - $startProbe.hostUs)
            $fraction = [Math]::Clamp([double]$fraction, 0.0, 1.0)
            $offset = $startProbe.offsetUs + $fraction * ($endProbe.offsetUs - $startProbe.offsetUs)
            $dbMs = ([double]$commit.immediate_commit_us - $offset) / 1000
            $endToEnd = $dbMs - [long]$sample.timeStamp
            $orderTimes.Add($endToEnd)
            $afterHttpTimes.Add($endToEnd - [double]$sample.elapsed)
            $matched++
            $endDb = [Math]::Max($endDb, $dbMs)
        }
        $evidence.Add([pscustomobject]@{
            round=$run.Name; buyer_id=$sample.buyer_id; order_id=$sample.order_id; http_success=$sample.success
            http_started_ms=$sample.timeStamp; http_elapsed_ms=$sample.elapsed
            mysql_commit_us=$commit.immediate_commit_us; estimated_mysql_clock_offset_us=$offset
            request_to_commit_ms=if ($null -ne $endToEnd) { [Math]::Round($endToEnd, 3) }
            http_end_to_commit_ms=if ($null -ne $endToEnd) { [Math]::Round($endToEnd - [double]$sample.elapsed, 3) }
        })
    }
    $isBalanced = ($rows.Count -eq ($meta.threads * $meta.loops) -and $matched -eq $accepted -and
        $matched -eq $voucherCommits.Count -and $matched -eq $meta.mysqlOrders -and $matched -eq $meta.uniqueBuyers -and
        $matched -eq $meta.uniqueOrders -and $meta.initialMysqlStock - $meta.mysqlStock -eq $matched -and
        $meta.initialRedisStock - $meta.redisStock -eq $matched -and -not $meta.drainTimedOut)
    foreach ($coupon in $meta.inventory) {
        $routed = @($rows | Where-Object voucher_id -EQ $coupon.voucher).Count
        $committedForVoucher = @($voucherCommits | Where-Object voucher_id -EQ $coupon.voucher).Count
        $isBalanced = $isBalanced -and $routed -eq $coupon.initialStock -and $routed -eq $committedForVoucher -and
            $routed -eq $coupon.orders -and $routed -eq $coupon.uniqueBuyers -and $routed -eq $coupon.uniqueOrders -and
            $coupon.mysqlStock -eq 0 -and $coupon.redisStock -eq 0
    }
    $httpSpan = [Math]::Max(1, $lastHttp - $first)
    $orderSpan = [Math]::Max(1, $endDb - $first)
    [pscustomobject]@{
        round=$run.Name; version=$meta.version; pair=$meta.pair; threads=$meta.threads; initialStock=$meta.initialMysqlStock
        requests=$rows.Count; accepted=$accepted; committed=$matched
        httpMeanMs=(Mean $http); httpP95Ms=(P95 $http)
        httpRps=[Math]::Round(1000.0*$rows.Count/$httpSpan,2)
        httpErrorPct=[Math]::Round(100.0*($rows.Count-$accepted)/$rows.Count,2)
        orderMeanMs=(Mean $orderTimes.ToArray()); orderP95Ms=(P95 $orderTimes.ToArray())
        afterHttpMeanMs=(Mean $afterHttpTimes.ToArray()); afterHttpP95Ms=(P95 $afterHttpTimes.ToArray())
        commitsBeforeHttpEnd=@($afterHttpTimes | Where-Object { $_ -lt 0 }).Count
        ordersPerSecond=if ($matched) { [Math]::Round(1000.0*$matched/$orderSpan,2) }
        orderErrorPct=if ($accepted) { [Math]::Round(100.0*($accepted-$matched)/$accepted,2) }
        httpWindowMs=$httpSpan; orderWindowMs=[Math]::Round($orderSpan,3)
        afterHttpDrainMs=[Math]::Round([Math]::Max(0,$endDb-$lastHttp),3)
        mysqlStock=$meta.mysqlStock; redisStock=$meta.redisStock; uniqueBuyers=$meta.uniqueBuyers; uniqueOrders=$meta.uniqueOrders
        clockBeforeRttUs=$startProbe.rttUs; clockAfterRttUs=$endProbe.rttUs
        clockOffsetBeforeUs=$startProbe.offsetUs; clockOffsetAfterUs=$endProbe.offsetUs
        reconciled=$isBalanced
    }
}

$evidence | Export-Csv -LiteralPath (Join-Path $InputDir 'joined-order-samples.csv') -Encoding utf8
$roundResults | Export-Csv -LiteralPath (Join-Path $InputDir 'round-metrics.csv') -Encoding utf8
$summary = foreach ($group in ($roundResults | Group-Object version,threads)) {
    $groupRuns = @($group.Group | ForEach-Object round)
    $samples = @($evidence | Where-Object round -In $groupRuns)
    $http = @($samples | ForEach-Object { [double]$_.http_elapsed_ms })
    $times = @($samples | Where-Object { $null -ne $_.request_to_commit_ms } |
        ForEach-Object { [double]$_.request_to_commit_ms })
    $afterHttp = @($samples | Where-Object { $null -ne $_.http_end_to_commit_ms } |
        ForEach-Object { [double]$_.http_end_to_commit_ms })
    $accepted = ($group.Group | Measure-Object -Property accepted -Sum).Sum
    $committed = ($group.Group | Measure-Object -Property committed -Sum).Sum
    $httpSpan = ($group.Group | Measure-Object -Property httpWindowMs -Sum).Sum
    $orderSpan = ($group.Group | Measure-Object -Property orderWindowMs -Sum).Sum
    [pscustomobject]@{
        version=$group.Group[0].version; threads=$group.Group[0].threads; rounds=$group.Count
        stockPerRound=$group.Group[0].initialStock; requests=$http.Count; accepted=$accepted; committed=$committed
        httpMeanMs=(Mean $http); httpP95Ms=(P95 $http)
        httpRps=[Math]::Round(1000.0*$http.Count/$httpSpan,2)
        httpErrorPct=[Math]::Round(100.0*($http.Count-$accepted)/$http.Count,2)
        orderMeanMs=(Mean $times); orderP95Ms=(P95 $times)
        afterHttpMeanMs=(Mean $afterHttp); afterHttpP95Ms=(P95 $afterHttp)
        commitsBeforeHttpEnd=@($afterHttp | Where-Object { $_ -lt 0 }).Count
        ordersPerSecond=if ($committed) { [Math]::Round(1000.0*$committed/$orderSpan,2) }
        orderErrorPct=if ($accepted) { [Math]::Round(100.0*($accepted-$committed)/$accepted,2) }
        allRoundsReconciled=(@($group.Group | Where-Object reconciled -EQ $false).Count -eq 0)
    }
}
$summary | Export-Csv -LiteralPath (Join-Path $InputDir 'summary.csv') -Encoding utf8
$summary | Format-Table -AutoSize
