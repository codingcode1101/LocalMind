
function Start-StorageMonitor {
    $db = @(Invoke-Compose ps -q db)
    if ($db.Count -ne 1) { throw 'Expected exactly one dedicated MySQL container' }
    $volume = & docker inspect --format '{{range .Mounts}}{{if eq .Destination "/var/lib/mysql"}}{{.Name}}{{end}}{{end}}' $db[0]
    if ($LASTEXITCODE -ne 0 -or $volume -ne ($Project + '_mysql-data')) {
        throw 'Storage sampling requires the dedicated named volume from the benchmark project.'
    }
    $device = Invoke-Compose exec -T db sh -ec 'mkdir -p /var/lib/mysql/.localmind-storage-probe; awk ''$5 == "/var/lib/mysql" {print $3;exit}'' /proc/self/mountinfo'
    if ($device -notmatch '^\d+:\d+$') { throw 'MySQL volume device was not found' }
    $id = [Guid]::NewGuid().ToString('N')
    $name = "$Project-probe-$($id.Substring(0,8))"
    $timeline = Join-Path $OutputDir 'docker-volume-sync.csv'
    $stop = Join-Path $OutputDir 'host-disk-stop'
    $diskPath = Join-Path $OutputDir 'host-physical-disk.csv'
    $hostError = Join-Path $OutputDir 'host-disk-status.txt'
    $sentinelSource = Join-Path $PSScriptRoot 'storage-sentinel.cjs'
    $job = Start-Job -ArgumentList $name,$volume,$id,$device,$timeline,$sentinelSource -ScriptBlock {
        param($name,$volume,$id,$device,$timeline,$sentinelSource)
        $mount = "type=volume,source=$volume,target=/probe,volume-subpath=.localmind-storage-probe"
        $writer = [IO.StreamWriter]::new($timeline, $false, [Text.UTF8Encoding]::new($false))
        $writer.AutoFlush = $true
        try {
            Get-Content -LiteralPath $sentinelSource -Raw |
                & docker run --rm -i --init --network none --name $name --mount $mount node:22-alpine node - $id $device |
                ForEach-Object { $writer.WriteLine($_) }
            if ($LASTEXITCODE -ne 0) { throw "Docker volume sentinel failed with exit code $LASTEXITCODE" }
        } finally {
            $writer.Dispose()
        }
    }
    $hostJob = Start-Job -ArgumentList $stop,$diskPath,$hostError -ScriptBlock {
        param($stop,$diskPath,$hostError)
        try {
            Set-Content -LiteralPath $diskPath -Value 'epoch_us,name,timestamp,freq,writes_raw,write_time_raw,write_base,queue_length' -Encoding utf8
            while (-not (Test-Path -LiteralPath $stop)) {
                $time = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()*1000
                $rows = @(Get-CimInstance -ClassName Win32_PerfRawData_PerfDisk_PhysicalDisk -ErrorAction Stop)
                foreach ($row in $rows) {
                    $name = '"' + $row.Name.Replace('"','""') + '"'
                    "$time,$name,$($row.Timestamp_PerfTime),$($row.Frequency_PerfTime),$($row.DiskWritesPersec),$($row.AvgDisksecPerWrite),$($row.AvgDisksecPerWrite_Base),$($row.CurrentDiskQueueLength)" |
                        Add-Content -LiteralPath $diskPath -Encoding utf8
                }
                Start-Sleep -Milliseconds 850
            }
            Set-Content -LiteralPath $hostError -Value 'CIM physical disk counters captured.' -Encoding utf8
        } catch {
            Set-Content -LiteralPath $hostError -Value ("CIM physical disk counters unavailable: " + $_.Exception.Message) -Encoding utf8
        }
    }
    $monitor = @{name=$name;job=$job;hostJob=$hostJob;stop=$stop}
    try {
        $deadline = [DateTime]::UtcNow.AddSeconds(20)
        do {
            if ($job.State -in 'Failed','Completed','Stopped') {
                Receive-Job -Job $job -Keep -ErrorAction Stop
                throw 'The Docker volume sentinel stopped before supplying data'
            }
            if ((Test-Path -LiteralPath $timeline) -and @(Get-Content -LiteralPath $timeline -TotalCount 2).Count -ge 2) {
                return $monitor
            }
            Start-Sleep -Milliseconds 250
        } while ([DateTime]::UtcNow -lt $deadline)
        throw 'Docker volume sentinel did not become ready'
    } catch {
        Stop-StorageMonitor $monitor
        throw
    }
}

function Stop-StorageMonitor($Monitor) {
    if (-not $Monitor) { return }
    Set-Content -LiteralPath $Monitor.stop -Value 'done'
    if ($Monitor.job.State -eq 'Running') {
        & docker stop --time 5 $Monitor.name | Out-Null
    }
    foreach ($job in @($Monitor.job,$Monitor.hostJob)) {
        if (-not (Wait-Job -Job $job -Timeout 12)) { Stop-Job -Job $job }
    }
    try {
        Receive-Job -Job $Monitor.job -ErrorAction Stop
        if ($Monitor.job.State -ne 'Completed') { throw 'Docker volume sentinel did not finish cleanly' }
    } finally {
        Remove-Job -Job $Monitor.job,$Monitor.hostJob
        Remove-Item -LiteralPath $Monitor.stop -ErrorAction SilentlyContinue
    }
}
