#Requires -Version 7.5
param(
    [Parameter(Mandatory)][string]$InputDir
)

$ErrorActionPreference = 'Stop'
$InputDir = (Resolve-Path -LiteralPath $InputDir).Path

function P50([double[]]$Values) {
    if ($Values.Count) {
        $sorted = @($Values | Sort-Object)
        return [Math]::Round($sorted[[int][Math]::Ceiling($sorted.Count * .5) - 1], 2)
    }
}

function P95([double[]]$Values) {
    if ($Values.Count) {
        $sorted = @($Values | Sort-Object)
        return [Math]::Round($sorted[[int][Math]::Ceiling($sorted.Count * .95) - 1], 2)
    }
}

$eventsPath = Join-Path $InputDir 'publish-events.csv'
if (Test-Path -LiteralPath $eventsPath) {
    # The published dataset can be analyzed from just the extracted order-level log fields.
    $events = @(Import-Csv -LiteralPath $eventsPath)
} else {
    $rounds = @{}
    foreach ($file in (Get-ChildItem -LiteralPath $InputDir -Directory -Filter 'pair-*' | Sort-Object Name)) {
        $meta = Get-Content -LiteralPath (Join-Path $file.FullName 'round.json') -Raw | ConvertFrom-Json
        $rounds[$file.Name] = $meta
    }
    $samples = @{}
    foreach ($sample in (Import-Csv -LiteralPath (Join-Path $InputDir 'joined-order-samples.csv'))) {
        if ($sample.order_id) { $samples[$sample.order_id] = $sample }
    }
    $events = foreach ($group in ($rounds.Values | Group-Object pair,version)) {
        $app = $group.Group[0]
        $logfile = Join-Path $InputDir "app-$($app.pair)-$($app.version).log"
        foreach ($line in (Get-Content -LiteralPath $logfile -Encoding UTF8)) {
            if ($line -notmatch '"message":"rabbit_publish"') { continue }
            $row = $line | ConvertFrom-Json -DateKind String
            if ($row.eventId -notmatch '^order:([1-9][0-9]+)$') { continue }
            $id = $Matches[1]
            $sample = $samples[$id]
            if (-not $sample) { continue }
            $meta = $rounds[$sample.round]
            if ($meta.version -ne $app.version -or $meta.pair -ne $app.pair) {
                throw "Order $id does not match the application run"
            }
            $logged = [DateTimeOffset]::Parse($row.'@timestamp').ToUnixTimeMilliseconds()
            $outcomeAt = if ($null -ne $row.outcomeAtMs) { [long]$row.outcomeAtMs } else { $logged }
            $start = [long]$sample.http_started_ms
            [pscustomobject]@{
                round=$sample.round; version=$meta.version; threads=$meta.threads; order_id=$id; state=$row.state
                observed_at_ms=$outcomeAt; logged_at_ms=$logged; publish_elapsed_us=$row.publishElapsedUs
                http_end_to_outcome_ms=($outcomeAt-$start-[int]$sample.http_elapsed_ms)
                outcome_to_mysql_commit_ms=if ($sample.request_to_commit_ms) {
                    [Math]::Round(([double]$sample.request_to_commit_ms - ($outcomeAt - $start)), 3)
                }
            }
        }
    }
    $events | Export-Csv -LiteralPath $eventsPath -Encoding utf8
}
if (-not $events.Count) { throw 'No order publish events matched the HTTP and MySQL samples' }

$report = foreach ($group in ($events | Group-Object version,threads | Sort-Object Name)) {
    $confirms = @($group.Group | Where-Object state -EQ 'CONFIRMED' | Group-Object order_id |
        ForEach-Object { $_.Group | Sort-Object {[long]$_.observed_at_ms} | Select-Object -First 1 })
    $gaps = foreach ($round in ($confirms | Group-Object round)) {
        $timestamps = @($round.Group | ForEach-Object { [long]$_.observed_at_ms } | Sort-Object)
        for ($index=1; $index -lt $timestamps.Count; $index++) {
            $timestamps[$index] - $timestamps[$index-1]
        }
    }
    $longGaps = @($gaps | Where-Object { $_ -ge 700 })
    $shortGaps = @($gaps | Where-Object { $_ -lt 700 })
    $elapsed = @($confirms | Where-Object { -not [string]::IsNullOrWhiteSpace([string]$_.publish_elapsed_us) -and [long]$_.publish_elapsed_us -ge 0 } |
        ForEach-Object { [double]$_.publish_elapsed_us / 1000 })
    [pscustomobject]@{
        version=$group.Group[0].version; threads=$group.Group[0].threads
        attempts=$group.Count; confirmedOrders=$confirms.Count
        shortGapCount=$shortGaps.Count; shortGapP50Ms=(P50 $shortGaps)
        gapAtLeast700MsCount=$longGaps.Count; longGapP50Ms=(P50 $longGaps)
        publishStartToConfirmP95Ms=(P95 $elapsed)
        afterHttpToConfirmP95Ms=(P95 @($confirms | ForEach-Object { [double]$_.http_end_to_outcome_ms }))
        confirmToCommitP95Ms=(P95 @($confirms | Where-Object { -not [string]::IsNullOrWhiteSpace([string]$_.outcome_to_mysql_commit_ms) } |
            ForEach-Object { [double]$_.outcome_to_mysql_commit_ms }))
    }
}
$report | Export-Csv -LiteralPath (Join-Path $InputDir 'publish-stage.csv') -Encoding utf8
$report | Format-Table
