#Requires -Version 7.0
param(
    [Parameter(Mandatory)][string[]]$Results
)
$ErrorActionPreference = 'Stop'
foreach ($result in $Results) {
    $rows = @(Import-Csv -LiteralPath $result)
    if ($rows.Count -eq 0) { throw "No samples in $result" }
    $times = @($rows | ForEach-Object { [int]$_.elapsed } | Sort-Object)
    $first = ($rows | ForEach-Object { [long]$_.timeStamp } | Measure-Object -Minimum).Minimum
    $last = ($rows | ForEach-Object { [long]$_.timeStamp + [int]$_.elapsed } | Measure-Object -Maximum).Maximum
    $failed = @($rows | Where-Object { $_.success -ne 'true' }).Count
    [pscustomobject]@{
        Run = Split-Path -Leaf (Split-Path -Parent $result)
        Endpoint = $rows[0].label
        Samples = $rows.Count
        Failed = $failed
        RatePerSecond = [Math]::Round($rows.Count * 1000.0 / [Math]::Max(1, $last - $first), 2)
        P95Ms = $times[[int][Math]::Ceiling($rows.Count * .95) - 1]
        ErrorPercent = [Math]::Round($failed * 100.0 / $rows.Count, 2)
    }
}
