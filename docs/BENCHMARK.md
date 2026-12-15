# LocalMind 秒杀链路 JMeter 对照

## 0.2.3 Binlog 同步与多券对照

### 同条件试验

在同一台 Windows 主机、同一套 Docker Desktop WSL2 容器和 MySQL 8.4.13 数据卷上，对照 **0.2.2 单券、0.2.3 单券、0.2.3 四券**。每组做三轮，每轮先预热 20 单，再以 20 线程独占总库存 100、60 线程独占总库存 300 各跑一次。每个线程请求 5 次，爬升 1 秒。三组轮换启动位置，订单消费者 4 个、prefetch 8、Outbox 100 ms / 32 条。四券按 CSV 轮转，库存分别为每券 25、75。两版保持 `sync_binlog=1`、`innodb_flush_log_at_trx_commit=1`、ROW binlog 和默认零组提交延时。 [环境和 JAR 哈希](results/order-storage-023-retest/environment.json) · [物理盘映射](results/order-storage-023-retest/storage-path.json)

用 MySQL Performance Schema 的父事件 ID 定位每笔 COMMIT 自行执行的 binlog `sync` 和组提交的 `COND_done`。刷盘次数与成功提交数衡量**刷盘摊销**，单次同步分布衡量**调用耗时**。组提交在同一同步阶段持久化一组事务。平均每单同步耗时由同步调用总耗时除以提交数计算，仅用于比较写盘开销。 [MySQL 组提交流程](https://dev.mysql.com/doc/dev/mysql-server/8.4.13/group__Binary__Log.html)

- **Docker 数据卷同步。** 同一 ext4 数据卷上的独立子目录每约 500 ms 追加 4 KiB 并调用一次 `fdatasync`，分别记录写入和同步时长。各组全程沿用同一探针。探针自身有低频写入，因此本轮绝对值与无探针历史轮次会有差异。
- **宿主机与 VM 磁盘。** MySQL 数据卷对应 WSL2 的 `/dev/sdd`，其数据虚拟盘文件位于 `D:\DockerData\disk\docker_data.vhdx`，Windows 对应物理盘 0。Windows CIM 记录每约 1 秒的物理盘平均写入时延与队列，容器记录同一时段的 `/proc/diskstats` 写入及同步累计量。Windows 计数覆盖整盘，VM 设备计数也可以包含其他容器的 I/O。 [Docker Desktop WSL2 存储](https://docs.docker.com/desktop/features/wsl/) · [Linux 块设备计数器](https://docs.kernel.org/admin-guide/iostats.html)
- **存储对齐。** 按 binlog 的 UTC 提交时间，向前或向后不超过 350 ms 匹配最近的同卷探针。每个探针时点对其匹配到的 binlog 同步取均值。该统计以时窗为粒度，无法识别某次 MySQL 同步在 Windows、VHDX、ext4 和物理盘内分别花了多久。

### 刷盘频率与单次开销

| 线程 / 总库存 | 组别 | 提交数 | Binlog sync 次数 | 等待组提交的订单数 | 平均订单/次同步 | 单次 sync P50 / P95（ms） | 折合每单同步耗时（ms） |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 20 / 100 | 0.2.2 单券 | 300 | 300 | 0 | 1.000 | 6.63 / 12.04 | 7.32 |
| 20 / 100 | 0.2.3 单券 | 300 | 300 | 0 | 1.000 | 8.31 / 14.15 | 8.87 |
| 20 / 100 | 0.2.3 四券 | 300 | 276 | 24 | 1.087 | 8.55 / 16.74 | 8.91 |
| 60 / 300 | 0.2.2 单券 | 900 | 900 | 0 | 1.000 | 7.61 / 14.00 | 8.68 |
| 60 / 300 | 0.2.3 单券 | 900 | 900 | 0 | 1.000 | 9.23 / 17.51 | 10.05 |
| 60 / 300 | 0.2.3 四券 | 900 | 839 | 61 | 1.073 | 9.15 / 15.85 | 9.15 |

两版单券的每个 20 线程档都是 300 单 / 300 次同步，每个 60 线程档都是 900 单 / 900 次同步，所有订单均无组提交成员等待。单券库存行贯穿扣减至提交，把可进入同步阶段的同券事务串开。0.2.3 单券的单次 sync P95 在 60 线程下由 0.2.2 的 14.00 ms 增至 17.51 ms，两版的同步次数相同。

四券验证了组提交的摊销。0.2.3 在 20 线程下的同步由 300 次降至 276 次，降幅 8.0%，出现 24 单成员等待。该档的单次同步变慢，折合每单同步耗时由 8.87 ms 升至 8.91 ms。60 线程下同步由 900 次降至 839 次，降幅 6.8%，出现 61 单成员等待，折合每单同步耗时由 10.05 ms 降至 9.15 ms。该档 0.2.3 的每单 InnoDB 行锁等待由单券的 21.94 ms 降到四券的 2.52 ms。

### 存储路径对照

| 线程 | 组别 | Binlog sync 次/秒 | Docker 同卷探针样本数 | 探针 sync P50 / P95（ms） | VM 设备同步窗口 P95（ms） | D 盘写入窗口 P95（ms） | 同卷探针与 binlog 的时窗相关系数 |
| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 20 | 0.2.2 单券 | 31.53 | 43 | 10.02 / 19.12 | 2.69 | 2.49 | 0.363（21 个） |
| 20 | 0.2.3 单券 | 35.15 | 38 | 12.22 / 23.51 | 3.00 | 2.54 | 0.125（19 个） |
| 20 | 0.2.3 四券 | 33.47 | 38 | 9.05 / 18.04 | 2.65 | 3.36 | 0.546（18 个） |
| 60 | 0.2.2 单券 | 41.66 | 64 | 10.12 / 19.85 | 3.58 | 4.10 | 0.547（46 个） |
| 60 | 0.2.3 单券 | 47.23 | 57 | 9.98 / 33.01 | 3.50 | 2.99 | 0.328（40 个） |
| 60 | 0.2.3 四券 | 48.00 | 55 | 11.28 / 44.24 | 3.45 | 1.94 | 0.090（33 个） |

60 线程单券下，0.2.3 的同步密度从 41.66 升到 47.23 次/秒，同卷探针 P95 也从 19.85 升到 33.01 ms，D 盘约一秒窗口的平均写入 P95 则由 4.10 降到 2.99 ms。0.2.3 单券的 binlog sync 与同卷探针时窗相关系数为 0.328。两版提交数及刷盘数相同，观测到的差别在单次同步和卷路径尾部。宿主机整盘写入均值没有出现同方向变化。该结果支持 **WSL2 数据卷及底层 I/O 路径存在波动**，无法单独确认 Windows 物理盘、VHDX、Linux 文件系统或调度各贡献多少。

无 JMeter 流量的同盘对照中，Windows D 盘原生文件与 Docker ext4 文件各取 60 笔 4 KiB 追加加同步。Windows `FileStream.Flush(true)` 路径的 P50 / P95 为 5.42 / 14.30 ms，同一物理盘上的 Docker `fdatasync` 路径为 17.12 / 19.59 ms。两种接口与文件系统不同，差值不能直接视为虚拟化的开销。 [Windows 文件同步定义](https://learn.microsoft.com/en-us/dotnet/api/system.io.filestream.flush) · [空载对照汇总](results/order-storage-023-retest/storage-idle/idle-path-summary.csv) · [Windows 原始空载样本](results/order-storage-023-retest/storage-idle/windows-native-sync.csv) · [Docker 原始空载样本](results/order-storage-023-retest/storage-idle/docker-volume-sync.csv)

多券 60 线程的 COMMIT P95 由 28.07 ms 升至 33.39 ms，组提交成员等待 P95 为 38.44 ms。该档请求到提交的 P95 从 4,135.54 降到 3,683.36 ms，落库吞吐从 45.30 升到 49.81 单/秒。同步开销的摊销和热行等待下降，均可与单笔 COMMIT 等待增加同时发生。

| 线程 / 总库存 | 组别 | COMMIT P95（ms） | Confirm → 提交 P95（ms） | 请求 → 提交 P95（ms） | 落库订单/秒 | HTTP P95（ms） / 请求每秒 |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 20 / 100 | 0.2.2 单券 | 21.58 | 899.75 | 1,983.41 | 29.33 | 60 / 69.09 |
| 20 / 100 | 0.2.3 单券 | 23.79 | 431.28 | 1,601.24 | 32.78 | 65 / 67.51 |
| 20 / 100 | 0.2.3 四券 | 30.65 | 436.67 | 1,502.57 | 33.77 | 69 / 68.97 |
| 60 / 300 | 0.2.2 单券 | 24.61 | 1,687.71 | 4,930.15 | 40.24 | 210 / 125.61 |
| 60 / 300 | 0.2.3 单券 | 28.07 | 673.95 | 4,135.54 | 45.30 | 317 / 120.11 |
| 60 / 300 | 0.2.3 四券 | 33.39 | 347.47 | 3,683.36 | 49.81 | 240 / 132.51 |

18 轮共受理并提交 3,600 单，HTTP 和落库错误率均为 0%。每轮及每张券的初始库存都等于唯一买家和订单数，Redis 与 MySQL 最终库存均为 0。一个事务的语句时间戳出现倒序，原始记录已经保留，受影响的跨语句间隔未纳入统计，独立 COMMIT 与同步事件继续纳入。两版应用包及持久化参数均按已交付配置运行。 [时钟异常原始字段](results/order-storage-023-retest/mysql-statement-clock-anomalies.csv) [原始 Docker 同步探针](results/order-storage-023-retest/docker-volume-sync.csv) · [原始宿主机磁盘计数](results/order-storage-023-retest/host-physical-disk.csv) · [存储与组提交汇总](results/order-storage-023-retest/storage-summary.csv) · [文件同步逐事件](results/order-storage-023-retest/mysql-commit-file-events.csv) · [逐单 COMMIT](results/order-storage-023-retest/mysql-commit-orders.csv) · [时窗匹配](results/order-storage-023-retest/storage-binlog-probe-windows.csv) · [逐轮与库存核对](results/order-storage-023-retest/round-metrics.csv)

- 第 1 轮 0.2.2 单券 [20 线程](results/order-storage-023-retest/pair-01-transaction-base-c20/http.jtl) · [60 线程](results/order-storage-023-retest/pair-01-transaction-base-c60/http.jtl)　|　0.2.3 单券 [20 线程](results/order-storage-023-retest/pair-01-transaction-opt-c20/http.jtl) · [60 线程](results/order-storage-023-retest/pair-01-transaction-opt-c60/http.jtl)　|　0.2.3 四券 [20 线程](results/order-storage-023-retest/pair-01-transaction-opt-multi-c20/http.jtl) · [60 线程](results/order-storage-023-retest/pair-01-transaction-opt-multi-c60/http.jtl)
- 第 2 轮 0.2.2 单券 [20 线程](results/order-storage-023-retest/pair-02-transaction-base-c20/http.jtl) · [60 线程](results/order-storage-023-retest/pair-02-transaction-base-c60/http.jtl)　|　0.2.3 单券 [20 线程](results/order-storage-023-retest/pair-02-transaction-opt-c20/http.jtl) · [60 线程](results/order-storage-023-retest/pair-02-transaction-opt-c60/http.jtl)　|　0.2.3 四券 [20 线程](results/order-storage-023-retest/pair-02-transaction-opt-multi-c20/http.jtl) · [60 线程](results/order-storage-023-retest/pair-02-transaction-opt-multi-c60/http.jtl)
- 第 3 轮 0.2.2 单券 [20 线程](results/order-storage-023-retest/pair-03-transaction-base-c20/http.jtl) · [60 线程](results/order-storage-023-retest/pair-03-transaction-base-c60/http.jtl)　|　0.2.3 单券 [20 线程](results/order-storage-023-retest/pair-03-transaction-opt-c20/http.jtl) · [60 线程](results/order-storage-023-retest/pair-03-transaction-opt-c60/http.jtl)　|　0.2.3 四券 [20 线程](results/order-storage-023-retest/pair-03-transaction-opt-multi-c20/http.jtl) · [60 线程](results/order-storage-023-retest/pair-03-transaction-opt-multi-c60/http.jtl)

### 复现与复算

在 RabbitMQ 项目根目录使用 PowerShell 7.5 或以上。需要 JDK 17、JMeter 5.6.3、MySQL 8.4 `mysqlbinlog.exe` 和 Docker 镜像 `node:22-alpine`。宿主计数需要能读 Windows 物理盘性能计数器。专用 MySQL 数据卷上的探针仅访问其独立子目录。

```powershell
$stamp = Get-Date -Format yyyyMMdd-HHmmss
$project = "localmind-jmeter-storage-$stamp"
$work = "D:\codex\LocalMind\work\seckill-storage-$stamp"
New-Item -ItemType Directory -Path $work | Out-Null
$envFile = Join-Path $work "compose.env"
@(
    "LOCALMIND_DB_PASSWORD=$([Guid]::NewGuid().ToString('N'))"
    "LOCALMIND_RABBIT_PASSWORD=$([Guid]::NewGuid().ToString('N'))"
) | Set-Content -LiteralPath $envFile -Encoding utf8
docker compose --env-file $envFile -p $project -f compose.yaml -f bench/mysql-commit-observer.compose.yaml up -d --wait
$run = @{
    Jar01 = ".\outputs\localmind-0.2.2-SNAPSHOT.jar"
    Jar02 = ".\outputs\localmind-0.2.3-SNAPSHOT.jar"
    JMeter = "D:\codex\LocalMind\work\apache-jmeter-5.6.3\bin\jmeter.bat"
    MySqlBinlog = "C:\Program Files\MySQL\MySQL Server 8.4\bin\mysqlbinlog.exe"
    EnvFile = $envFile
    Project = $project
    OutputDir = (Join-Path $work "storage-formal")
}
.\bench\seckill-compare.ps1 @run -CompareTransactions -CommitTrace -CompareStorage
.\bench\seckill-storage-idle.ps1 -Project $project -EnvFile $envFile -OutputDir (Join-Path $work "storage-idle")
docker compose --env-file $envFile -p $project -f compose.yaml -f bench/mysql-commit-observer.compose.yaml stop
```

```powershell
$dataset = ".\docs\results\order-storage-023-retest"
.\bench\seckill-summary.ps1 -InputDir $dataset -FromExport
.\bench\seckill-consumer-profile.ps1 -InputDir $dataset
.\bench\seckill-lock-profile.ps1 -InputDir $dataset
.\bench\seckill-transaction-profile.ps1 -InputDir $dataset
.\bench\seckill-commit-profile.ps1 -InputDir $dataset
.\bench\seckill-storage-profile.ps1 -InputDir $dataset
```

[JMeter 计划](../bench/seckill-compare.jmx) · [同卷同步探针](../bench/storage-sentinel.cjs) · [存储统计](../bench/seckill-storage-profile.ps1)

## 0.2.3 COMMIT 尾延迟复测

### 口径与条件

上一轮 60 线程下，0.2.2 与 0.2.3 的 COMMIT P95 分别为 21.61 ms 和 25.74 ms。上一轮的六个单轮 P95 也均保存在逐单语句样本中。该轮只记录了 COMMIT 总耗时。本轮用两份原 JAR 重跑，补采日志 I/O 与组提交事件。 [上一轮逐单样本](results/order-transaction-023-retest/mysql-transaction-orders.csv) · [本轮环境与哈希](results/order-commit-023-retest/environment.json)

2026-12-15 复用同一 Windows 主机、MySQL 8.4.13、Redis 7.4.12、RabbitMQ 4.2.9 与 JMeter 5.6.3。两档为 20 线程 / 100 库存、60 线程 / 300 库存，每线程 5 次、1 秒爬升，每档三对轮次交替启动。每个进程先预热 20 单。订单消费者为 4、prefetch 8、Outbox 为 100 ms / 32 条。数据库保持 `innodb_flush_log_at_trx_commit=1`、`sync_binlog=1`、ROW binlog、`binlog_order_commits=1`，组提交的主动延时为 0。

- **逐笔 COMMIT。** 按同一 MySQL 连接的 `EVENT_ID` 与 `NESTING_EVENT_ID` 关联 COMMIT、stage 和等待，订单 ID 通过 INSERT 与 binlog 提交核对。语句/阶段与 I/O 等待使用不同计时器，即使都显示为皮秒也会产生漂移。各自用同一计时器算时长，父子关系由事件 ID 确认。 [MySQL Performance Schema 计时](https://dev.mysql.com/doc/refman/8.4/en/performance-schema-timing.html)
- **Binlog 刷盘与组提交。** `wait/io/file/sql/binlog` 的 `sync` 是 MySQL 观测到的文件同步调用耗时。用同一 COMMIT 的 `MYSQL_BIN_LOG::COND_done` 检查成员是否等待组提交带头线程，另列其他 binlog 同步原语的等待。 [MySQL 8.4 提交流程](https://dev.mysql.com/doc/dev/mysql-server/8.4.13/group__Binary__Log.html) · [组提交成员条件](https://dev.mysql.com/doc/dev/mysql-server/8.4.13/classCommit__stage__manager.html)
- **Redo 刷盘。** `wait/io/file/innodb/innodb_log_file` 的 `sync` 记录实际文件同步，多数由后台 flusher 执行。报告其独立分布、与 COMMIT 已关联等待区间的重叠以及其中发生于 binlog write 前的部分。重叠时间可能包含其他事务的 redo，不能解释为该订单的 redo 等待。 [InnoDB redo log 线程](https://dev.mysql.com/doc/dev/mysql-server/8.4.13/PAGE_INNODB_REDO_LOG_THREADS.html)

专用实例在每轮排空后导出语句、阶段和等待事件。文件同步分布统计发生在该轮第一笔至最后一笔已关联等待区间内的调用。未归类的 COMMIT 耗时包含语句执行、引擎等待及调度。操作系统和虚拟盘各层耗时未单独采集。 [生效的观测项](results/order-commit-023-retest/commit-instruments.tsv) · [逐单事件](results/order-commit-023-retest/mysql-commit-orders.csv) · [文件事件](results/order-commit-023-retest/mysql-commit-file-events.csv)

复现脚本分别以语句计时器和等待计时器的边界筛选采集窗口。用原版 JAR 在 20、60 线程下另核对了 400 单，全部关联到各自的 binlog 同步。这两个轮次用于采集自检，正式比较只采用下表的三对轮次。 [采集自检逐单样本](results/order-commit-023-retest/capture-check/mysql-commit-orders.csv)

### 结果与归因

| 线程 | 版本 | COMMIT 均值 / P95（ms） | Binlog sync P95（ms） | Redo sync P95（ms） | Binlog sync 次数 / 订单 | 组提交成员等待订单数 |
| ---: | --- | ---: | ---: | ---: | ---: | ---: |
| 20 | 0.2.2 | 13.02 / 18.47 | 10.45 | 5.85 | 300 / 300 | 0 |
| 20 | 0.2.3 | 13.42 / 21.26 | 13.62 | 6.20 | 300 / 300 | 0 |
| 60 | 0.2.2 | 14.48 / 21.74 | 11.70 | 6.23 | 900 / 900 | 0 |
| 60 | 0.2.3 | 16.87 / 30.41 | 19.07 | 8.34 | 900 / 900 | 0 |

**本轮确认，60 线程下主要增加的是每笔 COMMIT 自己执行的 binlog 文件同步。** 三对轮次的 COMMIT P95 分别为 21.32 → 38.40、21.02 → 23.76 和 22.13 → 32.02 ms。三对都复现了 0.2.3 尾部更长的方向，增幅随轮次波动。合并样本的 COMMIT P95 由 21.74 升至 30.41 ms，binlog sync P95 由 11.70 升至 19.07 ms。两项 P95 独立排序，因此用同一批尾部订单核对耗时构成。

| 60 线程各版最慢 5%（各 45 笔） | 0.2.2 平均（ms） | 0.2.3 平均（ms） |
| --- | ---: | ---: |
| COMMIT 总耗时 | 45.11 | 50.89 |
| 本连接的 binlog sync | 19.49 | 29.82 |
| 本连接其他 binlog 协调等待 | 0.005 | 0.005 |
| 第一个已关联等待 → binlog write | 24.58 | 20.45 |
| 上述区间与后台 redo sync 的重叠 | 24.34 | 20.26 |

0.2.3 的尾部订单里，binlog sync 平均多用 10.34 ms，进入 binlog write 前的可见区间平均少用 4.13 ms。每笔订单都关联到本连接的一次 binlog sync，2,400 笔均未观测到组提交成员的 `COND_done` 等待。60 线程下其他组协调等待的 P95 约 0.006–0.007 ms。单券热行串行提交的结果只代表本次负载。

后台 redo sync 的 P95 从 6.23 升到 8.34 ms，60 线程的同步事件数从 4,039 降到 2,948。两版全部轮次都没有 `Innodb_log_waits` 增量。慢单在 binlog write 前与 redo sync 重叠的时间缩短，因此当前证据指向 binlog 同步耗时增加。MySQL 文件计时无法进一步区分物理盘、虚拟化和操作系统调度。上一轮 21.61 → 25.74 ms 的原始样本没有文件等待明细，其 4.13 ms 差额无法逐笔回拆。

| 线程 / 库存 | 版本 | 请求 → 提交 P95（ms） | Confirm → 提交 P95（ms） | 落库订单/秒 | HTTP P95（ms） / 请求每秒 |
| --- | --- | ---: | ---: | ---: | ---: |
| 20 / 100 | 0.2.2 | 1,717.80 | 638.09 | 30.72 | 64 / 66.64 |
| 20 / 100 | 0.2.3 | 1,385.93 | 422.78 | 35.63 | 51 / 70.99 |
| 60 / 300 | 0.2.2 | 4,578.32 | 1,564.91 | 44.54 | 186 / 150.20 |
| 60 / 300 | 0.2.3 | 4,100.97 | 674.95 | 46.22 | 195 / 124.09 |

12 轮共 2,400 单全部受理并提交，HTTP 与落库错误率均为 0%，唯一订单和每轮买家数与初始库存一致，Redis 和 MySQL 每轮均归零。逐单 COMMIT 与 binlog 同步通过父事件关联。Maven 回归 30 项通过，其中真实容器 RabbitMQ 集成测试 13 项，另有 6 项按配置跳过。本轮仅新增压测观测和复算，业务包与持久化参数沿用已交付版本。 [逐轮指标与库存对账](results/order-commit-023-retest/round-metrics.csv) · [提交与安全配置](results/order-commit-023-retest/environment.json) · [每轮 COMMIT 分布](results/order-commit-023-retest/mysql-commit-round-distributions.csv) · [回归明细](results/order-commit-023-retest/build-tests.csv)

每个轮次保留 JTL、库存核对、语句及等待事件原始字段、提交状态快照和时钟探针。原始等待只包含仪器名、时点、线程及事件关系，复算根据本轮订单选取对应事件。

- 第 1 对 [0.2.2 · 20 线程](results/order-commit-023-retest/pair-01-transaction-base-c20/http.jtl) · [0.2.3 · 20 线程](results/order-commit-023-retest/pair-01-transaction-opt-c20/http.jtl) · [0.2.2 · 60 线程](results/order-commit-023-retest/pair-01-transaction-base-c60/http.jtl) · [0.2.3 · 60 线程](results/order-commit-023-retest/pair-01-transaction-opt-c60/http.jtl)
- 第 2 对 [0.2.2 · 20 线程](results/order-commit-023-retest/pair-02-transaction-base-c20/http.jtl) · [0.2.3 · 20 线程](results/order-commit-023-retest/pair-02-transaction-opt-c20/http.jtl) · [0.2.2 · 60 线程](results/order-commit-023-retest/pair-02-transaction-base-c60/http.jtl) · [0.2.3 · 60 线程](results/order-commit-023-retest/pair-02-transaction-opt-c60/http.jtl)
- 第 3 对 [0.2.2 · 20 线程](results/order-commit-023-retest/pair-03-transaction-base-c20/http.jtl) · [0.2.3 · 20 线程](results/order-commit-023-retest/pair-03-transaction-opt-c20/http.jtl) · [0.2.2 · 60 线程](results/order-commit-023-retest/pair-03-transaction-base-c60/http.jtl) · [0.2.3 · 60 线程](results/order-commit-023-retest/pair-03-transaction-opt-c60/http.jtl)

### 复现与复算

在 RabbitMQ 项目根目录使用 PowerShell 7.5 或以上。需要 JDK 17、JMeter 5.6.3 和 MySQL 8.4 `mysqlbinlog.exe`。覆盖文件仅用于新建专用压测实例，初始化向测试账号授予必要的 Performance Schema 只读权限。

```powershell
$runStamp = Get-Date -Format yyyyMMdd-HHmmss
$project = "localmind-jmeter-commit-$runStamp"
$work = "D:\codex\LocalMind\work\seckill-commit-$runStamp"
New-Item -ItemType Directory -Path $work | Out-Null
$envFile = Join-Path $work "compose.env"
@(
    "LOCALMIND_DB_PASSWORD=$([Guid]::NewGuid().ToString('N'))"
    "LOCALMIND_RABBIT_PASSWORD=$([Guid]::NewGuid().ToString('N'))"
) | Set-Content -LiteralPath $envFile -Encoding utf8

docker compose --env-file $envFile -p $project -f compose.yaml -f bench/mysql-commit-observer.compose.yaml up -d --wait
$run = @{
    Jar01 = ".\outputs\localmind-0.2.2-SNAPSHOT.jar"
    Jar02 = ".\outputs\localmind-0.2.3-SNAPSHOT.jar"
    JMeter = "D:\codex\LocalMind\work\apache-jmeter-5.6.3\bin\jmeter.bat"
    MySqlBinlog = "C:\Program Files\MySQL\MySQL Server 8.4\bin\mysqlbinlog.exe"
    EnvFile = $envFile
    Project = $project
    OutputDir = (Join-Path $work "commit-retest")
}
.\bench\seckill-compare.ps1 @run -CompareTransactions -CommitTrace
docker compose --env-file $envFile -p $project -f compose.yaml -f bench/mysql-commit-observer.compose.yaml stop
```

```powershell
$dataset = ".\docs\results\order-commit-023-retest"
.\bench\seckill-summary.ps1 -InputDir $dataset -FromExport
.\bench\seckill-consumer-profile.ps1 -InputDir $dataset
.\bench\seckill-lock-profile.ps1 -InputDir $dataset
.\bench\seckill-transaction-profile.ps1 -InputDir $dataset
.\bench\seckill-commit-profile.ps1 -InputDir $dataset
```

[JMeter 计划](../bench/seckill-compare.jmx) · [等待采样 SQL](../bench/mysql-commit-waits.sql) · [阶段采样 SQL](../bench/mysql-commit-stages.sql) · [复算脚本](../bench/seckill-commit-profile.ps1)

## 0.2.3 热库存锁持有区间复测

### 先用 MySQL 测原顺序

沿用 4 个订单消费者、prefetch 8，用 0.2.2 原包分别试跑 20 线程 / 100 库存和 60 线程 / 300 库存。MySQL Performance Schema 记录库存 UPDATE、订单 INSERT、成功裁决 UPDATE 和 COMMIT 的起止时点。先按数据库连接和事务结束语句分组，再用业务订单 ID 和 binlog 提交记录核对。采集在各轮落库完成后读取专用实例的语句历史，未在交易 SQL 中插入探针。 [MySQL 语句历史](https://dev.mysql.com/doc/refman/8.4/en/performance-schema-events-statements-history-long-table.html) · [探针逐单样本](results/order-transaction-023-retest/probe/mysql-transaction-orders.csv)

| 线程 / 库存 | UPDATE 结束 → INSERT 结束 P95（ms） | UPDATE 结束 → 裁决 UPDATE 结束 P95（ms） | UPDATE 结束 → COMMIT 开始 P95（ms） | COMMIT 语句 P95（ms） | UPDATE 结束 → COMMIT 结束 P95（ms） |
| --- | ---: | ---: | ---: | ---: | ---: |
| 20 / 100 | 9.46 | 14.20 | 16.29 | 20.50 | 35.59 |
| 60 / 300 | 8.15 | 12.89 | 15.60 | 30.92 | 49.16 |

库存语句在获得排他锁后才能成功。数据从 UPDATE 语句结束起计量，到 COMMIT 语句结束为止，用于比较持锁尾段。锁的真正获得发生在 UPDATE 语句内部，释放发生在 COMMIT 语句内部，语句边界无法给出内部锁的精确时点。跨语句时间包含应用调度及 SQL 往返，单条 SQL 的时间使用服务器计时。各段 P95 独立计算。 [MySQL 计时口径](https://dev.mysql.com/doc/refman/8.4/en/performance-schema-timing.html)

### 事务顺序改动

基线 60 线程下，库存 UPDATE 后到写完订单和裁决分别为 8.15 ms 和 12.89 ms P95，COMMIT 语句本身也有 30.92 ms P95。把订单及裁决提前，使库存 UPDATE 成为提交前最后一次业务写入。先取得订单任务行锁并完成判重，再设保存点，写入暂定订单与成功裁决，最后条件扣减库存。如果扣减影响 0 行，回滚两笔暂写并在同一任务行锁下提交失败裁决。SQL 异常仍回滚整个事务，进入既有重试和死信流程。Redis 收尾与手动 ACK 仍由原流程在 MySQL 提交后执行。 [源码](../hm-dianping/src/main/java/com/hmdp/messaging/order/OrderWorkflow.java) · [MySQL 保存点](https://dev.mysql.com/doc/refman/8.4/en/savepoint.html)

### 同条件复测

2026-12-15 使用与前一轮相同的主机和 MySQL、Redis、RabbitMQ、JMeter 版本。两包共用专用数据库及同样的 Performance Schema 语句历史配置。两档各三对轮次，交替顺序。每次先预热 20 单。正式轮次分别为 20 线程 / 100 库存和 60 线程 / 300 库存，每线程 5 次，1 秒爬升。消费者并发 4、prefetch 8、Outbox 100 ms / 32 条，均由测量配置固定。 [实测环境及 JAR SHA-256](results/order-transaction-023-retest/environment.json) · [RabbitMQ 生效配置](results/order-transaction-023-retest/broker-1-transaction-opt.tsv)

| 线程 | 版本 | 库存 UPDATE 本身 P95（ms） | UPDATE 结束 → INSERT 结束 P95（ms） | UPDATE 结束 → 裁决结束 P95（ms） | UPDATE 结束 → COMMIT 开始 P95（ms） | COMMIT 本身 P95（ms） | UPDATE 结束 → COMMIT 结束平均 / P95（ms） |
| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 20 | 0.2.2 | 58.78 | 6.20 | 9.57 | 12.34 | 19.86 | 22.24 / 30.65 |
| 20 | 0.2.3 | 35.67 | -5.88 | -2.76 | 2.62 | 21.90 | 16.04 / 24.32 |
| 60 | 0.2.2 | 69.02 | 6.16 | 9.93 | 12.56 | 21.61 | 22.86 / 34.79 |
| 60 | 0.2.3 | 38.41 | -12.43 | -10.00 | 2.31 | 25.74 | 16.84 / 27.61 |

带负号的偏移表示该写入已在库存 UPDATE 结束前完成。库存 UPDATE 自身还包含等待获得锁的时间。InnoDB 等待均值按正式轮次的总等待时间除以提交订单数，覆盖该轮独立数据库。

| 线程 / 库存 | 版本 | InnoDB 每单等待（ms） | Confirm → 入库 P95（ms） | 请求 → 入库 P95（ms） | 落库订单/秒 | HTTP 平均 / P95（ms） | HTTP 请求/秒 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 20 / 100 | 0.2.2 | 38.39 | 761.77 | 1,969.44 | 29.74 | 37.19 / 63 | 68.98 |
| 20 / 100 | 0.2.3 | 18.02 | 412.20 | 1,434.42 | 33.34 | 38.96 / 58 | 65.29 |
| 60 / 300 | 0.2.2 | 47.13 | 1,582.31 | 4,728.32 | 42.04 | 68.65 / 210 | 135.36 |
| 60 / 300 | 0.2.3 | 21.23 | 559.13 | 3,762.08 | 48.90 | 75.13 / 158 | 132.20 |

60 线程下，UPDATE 结束后到 COMMIT 开始的 P95 缩短 81.6%，从 12.56 降至 2.31 ms。库存 UPDATE 到 COMMIT 结束的 P95 从 34.79 降至 27.61 ms。COMMIT 本身的 P95 从 21.61 升至 25.74 ms。缩短的是进入 COMMIT 前的持锁区间。20 线程下，库存 UPDATE 到 COMMIT 结束的 P95 从 30.65 降到 24.32 ms。两档的 InnoDB 每单锁等待分别下降 53.1% 和 55.0%。

60 线程落库吞吐从 42.04 升至 48.90 单/秒，Confirm 到提交 P95 从 1,582.31 降到 559.13 ms，请求到提交 P95 从 4,728.32 降到 3,762.08 ms。20 线程的请求到提交 P95 从 1,969.44 降到 1,434.42 ms。HTTP 请求吞吐在两档分别从 68.98 降至 65.29、从 135.36 降至 132.20 请求/秒。以上是在单券热行、短时并发负载下的对照。

12 轮共受理并提交 2,400 单，HTTP 和落库错误率均为 0%。每笔 HTTP、Confirm、MySQL 语句及 binlog 提交均匹配，每轮唯一买家数和订单数都等于初始库存，MySQL 与 Redis 最终库存均为 0。基线探针另核对 400 单。Maven 打包通过，30 项测试通过，其中 13 项为 RabbitMQ 集成测试，另有 6 项上游手工实验按配置跳过。实测覆盖数据库库存不足时的保存点回滚、最终库存 SQL 异常、死信回补、重复投递及提交后 ACK 前退出。 [逐轮指标与库存对账](results/order-transaction-023-retest/round-metrics.csv) · [逐单数据库语句原始计时与偏移](results/order-transaction-023-retest/mysql-transaction-orders.csv) · [语句分段汇总](results/order-transaction-023-retest/mysql-transaction-stages.csv) · [InnoDB 等待差值](results/order-transaction-023-retest/innodb-rounds.csv) · [原始 binlog 提取字段](results/order-transaction-023-retest/db-commit-events.csv) · [Maven 回归明细](results/order-transaction-023-retest/build-tests.csv)

每个正式轮次保留 JTL、MySQL 语句事件、两端库存及锁计数快照、时钟探针和轮次元数据。语句事件文件保留当时的历史快照，复算按本轮券 ID、已提交订单和连接上的事务边界筛选。

- 第 1 对 [0.2.2 · 20 线程](results/order-transaction-023-retest/pair-01-transaction-base-c20/http.jtl) · [0.2.3 · 20 线程](results/order-transaction-023-retest/pair-01-transaction-opt-c20/http.jtl) · [0.2.2 · 60 线程](results/order-transaction-023-retest/pair-01-transaction-base-c60/http.jtl) · [0.2.3 · 60 线程](results/order-transaction-023-retest/pair-01-transaction-opt-c60/http.jtl)
- 第 2 对 [0.2.2 · 20 线程](results/order-transaction-023-retest/pair-02-transaction-base-c20/http.jtl) · [0.2.3 · 20 线程](results/order-transaction-023-retest/pair-02-transaction-opt-c20/http.jtl) · [0.2.2 · 60 线程](results/order-transaction-023-retest/pair-02-transaction-base-c60/http.jtl) · [0.2.3 · 60 线程](results/order-transaction-023-retest/pair-02-transaction-opt-c60/http.jtl)
- 第 3 对 [0.2.2 · 20 线程](results/order-transaction-023-retest/pair-03-transaction-base-c20/http.jtl) · [0.2.3 · 20 线程](results/order-transaction-023-retest/pair-03-transaction-opt-c20/http.jtl) · [0.2.2 · 60 线程](results/order-transaction-023-retest/pair-03-transaction-base-c60/http.jtl) · [0.2.3 · 60 线程](results/order-transaction-023-retest/pair-03-transaction-opt-c60/http.jtl)

### 复现与复算

在 RabbitMQ 项目根目录使用 PowerShell 7.5 或以上。需要 JDK 17、JMeter 5.6.3 和 MySQL 8.4 `mysqlbinlog.exe`。用全新的专用 Compose 项目，数据库初始化仅为测试账号授予语句历史只读权限。

```powershell
$runStamp = Get-Date -Format yyyyMMdd-HHmmss
$project = "localmind-jmeter-txn-$runStamp"
$work = "D:\codex\LocalMind\work\seckill-txn-$runStamp"
New-Item -ItemType Directory -Path $work | Out-Null
$envFile = Join-Path $work "compose.env"
@(
    "LOCALMIND_DB_PASSWORD=$([Guid]::NewGuid().ToString('N'))"
    "LOCALMIND_RABBIT_PASSWORD=$([Guid]::NewGuid().ToString('N'))"
) | Set-Content -LiteralPath $envFile -Encoding utf8

docker compose --env-file $envFile -p $project -f compose.yaml -f bench/mysql-transaction-observer.compose.yaml up -d --wait
$baseline = ".\outputs\localmind-0.2.2-SNAPSHOT.jar"
$run = @{
    Jar01 = $baseline
    Jar02 = $baseline
    JMeter = "D:\codex\LocalMind\work\apache-jmeter-5.6.3\bin\jmeter.bat"
    MySqlBinlog = "C:\Program Files\MySQL\MySQL Server 8.4\bin\mysqlbinlog.exe"
    EnvFile = $envFile
    Project = $project
    OutputDir = (Join-Path $work "txn-probe")
}
.\bench\seckill-compare.ps1 @run -TransactionProbe
$run.Jar02 = ".\outputs\localmind-0.2.3-SNAPSHOT.jar"
$run.OutputDir = Join-Path $work "txn-retest"
.\bench\seckill-compare.ps1 @run -CompareTransactions
docker compose --env-file $envFile -p $project -f compose.yaml -f bench/mysql-transaction-observer.compose.yaml stop
```

把 `$dataset` 指向结果主目录或其 `probe` 子目录，离线复算。

```powershell
$dataset = ".\docs\results\order-transaction-023-retest"
.\bench\seckill-summary.ps1 -InputDir $dataset -FromExport
.\bench\seckill-consumer-profile.ps1 -InputDir $dataset
.\bench\seckill-lock-profile.ps1 -InputDir $dataset
.\bench\seckill-transaction-profile.ps1 -InputDir $dataset
```

[JMeter 计划](../bench/seckill-compare.jmx) · [对照脚本](../bench/seckill-compare.ps1) · [语句采样 SQL](../bench/mysql-transaction-sample.sql) · [语句分段脚本](../bench/seckill-transaction-profile.ps1)

## 0.2.2 热库存锁等待与 prefetch 对照

### MySQL 行锁实测

用 4 个消费者、prefetch 8 做诊断，每档只跑一轮。独立 MySQL 实例在发压前和最后一笔订单提交后各读一次 `Innodb_row_lock_waits` 与 `Innodb_row_lock_time`。两次读取的差值分别是该轮的行锁等待次数与累计等待毫秒。累计等待对并行事务分别计时，因此可以超过该轮的实际运行时间。 [MySQL 状态变量](https://dev.mysql.com/doc/refman/8.4/en/server-status-variables.html)

| 线程 / 初始库存 | InnoDB 等待次数 | 累计等待（ms） | 每次等待平均（ms） | 采样中看到的热行等待事务 |
| --- | ---: | ---: | ---: | ---: |
| 20 / 100 | 93 | 3,711 | 39.90 | 90 |
| 60 / 300 | 298 | 13,214 | 44.34 | 296 |

同时用 Performance Schema 每次查询后等待约 20 ms，记录 `data_lock_waits` 的请求事务、阻塞事务及锁模式。两档各采集 650 个时点，覆盖各自的首次到末次 MySQL 提交。60 线程轮次的 871 条热行等待关系中，575 条关联到当时状态为 `GRANTED` 的阻塞锁。请求锁和持有锁均可观察到 `X,REC_NOT_GAP`，对应 `tb_seckill_voucher.PRIMARY` 上当前活动券的记录。库存 UPDATE 获得这把锁后，同一个事务继续写订单和成功裁决，到提交时才释放。采样会重复看见同一等待，也可能漏掉两次采样之间结束的短等待。探针中与基准库关联的等待关系都指向该券库存行。60 线程的累计锁等待折合每单 44.05 ms，同轮库存 UPDATE 的 JDBC 平均往返为 46.07 ms。 [MySQL 锁等待关系](https://dev.mysql.com/doc/refman/8.4/en/performance-schema-data-lock-waits-table.html) · [探针锁摘要](results/order-lock-prefetch-02-retest/probe/row-lock-graph-summary.csv) · [60 线程原始锁快照](results/order-lock-prefetch-02-retest/probe/pair-01-workers4-prefetch8-c60/row-lock-graph.tsv)

### 正式对照

2026-12-15 在与前轮相同的 Windows 主机和中间件版本上运行同一份 **0.2.2 JAR**。四组为 2、4 个消费者分别配 prefetch 2、8。发布端保持 100 ms / 32 条，每个应用进程先预热 20 单，再测 20 线程 / 100 库存和 60 线程 / 300 库存。每线程 5 次，1 秒爬升，每档和每配置各三轮。配置间轮换顺序，broker 在预热后记录实际消费者数、ACK 要求和预取额度。矩阵以启动环境变量覆盖 Spring AMQP 的 simple prefetch，压测期间只向秒杀链路施压。

所有正式轮次只在两端读取 InnoDB 计数，不运行连续锁图采样。MySQL 的锁时间按等待次数或提交订单数归一化，范围是该轮专用实例。客户端和数据库事务分别按原有单调时钟计时，提交时点仍用 MySQL binlog。分段 P95 各自排序。 [环境和配置](results/order-lock-prefetch-02-retest/environment.json) · [RabbitMQ 生效配置示例](results/order-lock-prefetch-02-retest/broker-1-workers4-prefetch2.tsv)

| 线程 | 消费者 | Prefetch | InnoDB 等待次数 / 提交 | 累计锁等待（ms） | 每单锁等待（ms） | 热库存 SQL P95（ms） | MySQL 事务 P95（ms） |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 20 | 4 | 8 | 280 / 300 | 11,032 | 36.77 | 58.72 | 97.68 |
| 20 | 4 | 2 | 280 / 300 | 11,028 | 36.76 | 59.03 | 102.01 |
| 20 | 2 | 8 | 140 / 300 | 612 | 2.04 | 14.98 | 54.77 |
| 20 | 2 | 2 | 144 / 300 | 661 | 2.20 | 15.53 | 57.10 |
| 60 | 4 | 8 | 896 / 900 | 39,463 | 43.85 | 70.18 | 119.48 |
| 60 | 4 | 2 | 895 / 900 | 40,539 | 45.04 | 73.33 | 124.00 |
| 60 | 2 | 8 | 566 / 900 | 2,673 | 2.97 | 9.66 | 53.01 |
| 60 | 2 | 2 | 603 / 900 | 2,042 | 2.27 | 9.53 | 58.15 |

| 线程 | 消费者 | Prefetch | Confirm → AMQP 入站 P95（ms） | 客户端预取等待 P95（ms） | Confirm → 提交 P95（ms） | 请求 → 提交 P95（ms） | 落库订单/秒 | HTTP P95（ms） / 请求每秒 |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 20 | 4 | 8 | 99.89 | 569.02 | 712.71 | 1,796.58 | 31.14 | 57 / 71.06 |
| 20 | 4 | 2 | 583.17 | 97.08 | 723.94 | 1,792.22 | 30.53 | 59 / 68.03 |
| 20 | 2 | 8 | 438.52 | 331.68 | 738.23 | 1,839.95 | 29.96 | 64 / 68.78 |
| 20 | 2 | 2 | 759.52 | 56.60 | 812.86 | 1,869.58 | 29.54 | 77 / 67.89 |
| 60 | 4 | 8 | 946.31 | 610.47 | 1,528.41 | 4,689.01 | 42.98 | 202 / 138.82 |
| 60 | 4 | 2 | 1,462.46 | 114.32 | 1,585.80 | 4,639.76 | 43.04 | 178 / 137.59 |
| 60 | 2 | 8 | 1,367.85 | 373.38 | 1,652.88 | 4,800.19 | 42.68 | 218 / 144.60 |
| 60 | 2 | 2 | 1,527.87 | 54.26 | 1,586.88 | 4,676.16 | 42.59 | 196 / 137.40 |

**减少消费者可以大幅减轻热行争用。** 同为 prefetch 8，60 线程从 4 个消费者降至 2 个时，每单 InnoDB 等待从 43.85 降到 2.97 ms，库存 UPDATE P95 从 70.18 降到 9.66 ms，事务 P95 从 119.48 降到 53.01 ms。Confirm 到 AMQP 入站 P95 从 946.31 升至 1,367.85 ms，Confirm 到提交 P95 从 1,528.41 升至 1,652.88 ms。20 线程下，每单锁等待也从 36.77 降至 2.04 ms，Confirm 到提交 P95 从 712.71 升至 738.23 ms。

**降低 prefetch 主要改变排队位置。** 固定 4 个消费者，60 线程从 prefetch 8 降为 2 时，客户端等待 P95 从 610.47 降到 114.32 ms，Confirm 到 AMQP 入站 P95 从 946.31 升到 1,462.46 ms，锁等待仍约为 44–45 ms/单。Confirm 到提交 P95 从 1,528.41 升到 1,585.80 ms，请求到提交 P95 则从 4,689.01 降到 4,639.76 ms，落库吞吐几乎持平。20 线程也出现相同的排队转移。

继续使用 **4 消费者、prefetch 8** 作为默认配置。它在两档都有最低的 Confirm 到提交 P95。矩阵各组的 60 线程落库吞吐为 42.59–43.04 单/秒。这次同券短时负载中，2 消费者、prefetch 2 降低了库内锁等待，60 线程的请求到提交 P95 为 4,676.16 ms，接近默认的 4,689.01 ms。该配置保留为可复现的低争用对照。

24 个正式轮次共受理并提交 4,800 单，每笔 HTTP 样本、Confirm 和提交逐笔关联，HTTP / 落库错误率均为 0%，每轮 Redis 与 MySQL 剩余库存均为 0，订单 ID 和每轮买家唯一数全部对账一致。两档探针另有 400 单。2 消费者、prefetch 2 的真实容器回归通过 29 项，其中 RabbitMQ 集成测试 12 项，另有 6 项上游手工实验按配置跳过。验证包含重复投递、事务提交后 ACK 前退出、事务失败回补与迟到消息拦截。 [逐轮对账与 HTTP 指标](results/order-lock-prefetch-02-retest/round-metrics.csv) · [逐轮锁状态差值](results/order-lock-prefetch-02-retest/innodb-rounds.csv) · [行锁与消费分段合表](results/order-lock-prefetch-02-retest/innodb-summary.csv) · [逐单计时](results/order-lock-prefetch-02-retest/consumer-timing-events.csv) · [MySQL 提交样本](results/order-lock-prefetch-02-retest/db-commit-events.csv) · [Maven 回归明细](results/order-lock-prefetch-02-retest/build-tests.csv)

每个正式轮次保留原始 JTL、时钟探针、InnoDB 两端快照和库存核对。下列链接按重复批次列出，配置名为消费者数和每消费者 prefetch。

- 第 1 轮 4 / 8 [20 线程](results/order-lock-prefetch-02-retest/pair-01-workers4-prefetch8-c20/http.jtl) · [60 线程](results/order-lock-prefetch-02-retest/pair-01-workers4-prefetch8-c60/http.jtl)　|　4 / 2 [20 线程](results/order-lock-prefetch-02-retest/pair-01-workers4-prefetch2-c20/http.jtl) · [60 线程](results/order-lock-prefetch-02-retest/pair-01-workers4-prefetch2-c60/http.jtl)　|　2 / 8 [20 线程](results/order-lock-prefetch-02-retest/pair-01-workers2-prefetch8-c20/http.jtl) · [60 线程](results/order-lock-prefetch-02-retest/pair-01-workers2-prefetch8-c60/http.jtl)　|　2 / 2 [20 线程](results/order-lock-prefetch-02-retest/pair-01-workers2-prefetch2-c20/http.jtl) · [60 线程](results/order-lock-prefetch-02-retest/pair-01-workers2-prefetch2-c60/http.jtl)
- 第 2 轮 4 / 8 [20 线程](results/order-lock-prefetch-02-retest/pair-02-workers4-prefetch8-c20/http.jtl) · [60 线程](results/order-lock-prefetch-02-retest/pair-02-workers4-prefetch8-c60/http.jtl)　|　4 / 2 [20 线程](results/order-lock-prefetch-02-retest/pair-02-workers4-prefetch2-c20/http.jtl) · [60 线程](results/order-lock-prefetch-02-retest/pair-02-workers4-prefetch2-c60/http.jtl)　|　2 / 8 [20 线程](results/order-lock-prefetch-02-retest/pair-02-workers2-prefetch8-c20/http.jtl) · [60 线程](results/order-lock-prefetch-02-retest/pair-02-workers2-prefetch8-c60/http.jtl)　|　2 / 2 [20 线程](results/order-lock-prefetch-02-retest/pair-02-workers2-prefetch2-c20/http.jtl) · [60 线程](results/order-lock-prefetch-02-retest/pair-02-workers2-prefetch2-c60/http.jtl)
- 第 3 轮 4 / 8 [20 线程](results/order-lock-prefetch-02-retest/pair-03-workers4-prefetch8-c20/http.jtl) · [60 线程](results/order-lock-prefetch-02-retest/pair-03-workers4-prefetch8-c60/http.jtl)　|　4 / 2 [20 线程](results/order-lock-prefetch-02-retest/pair-03-workers4-prefetch2-c20/http.jtl) · [60 线程](results/order-lock-prefetch-02-retest/pair-03-workers4-prefetch2-c60/http.jtl)　|　2 / 8 [20 线程](results/order-lock-prefetch-02-retest/pair-03-workers2-prefetch8-c20/http.jtl) · [60 线程](results/order-lock-prefetch-02-retest/pair-03-workers2-prefetch8-c60/http.jtl)　|　2 / 2 [20 线程](results/order-lock-prefetch-02-retest/pair-03-workers2-prefetch2-c20/http.jtl) · [60 线程](results/order-lock-prefetch-02-retest/pair-03-workers2-prefetch2-c60/http.jtl)

### 复现与复算

在 RabbitMQ 项目根目录用 PowerShell 7.5 或以上运行。需要 JDK 17、JMeter 5.6.3 和 MySQL 8.4 `mysqlbinlog.exe`。覆盖文件只在全新专用数据库初始化时赋予测试账号两个锁视图的只读权限。现有应用账号配置无需修改。

```powershell
$runStamp = Get-Date -Format yyyyMMdd-HHmmss
$project = "localmind-jmeter-locks-$runStamp"
$work = "D:\codex\LocalMind\work\seckill-locks-$runStamp"
New-Item -ItemType Directory -Path $work | Out-Null
$envFile = Join-Path $work "compose.env"
@(
    "LOCALMIND_DB_PASSWORD=$([Guid]::NewGuid().ToString('N'))"
    "LOCALMIND_RABBIT_PASSWORD=$([Guid]::NewGuid().ToString('N'))"
) | Set-Content -LiteralPath $envFile -Encoding utf8

docker compose --env-file $envFile -p $project -f compose.yaml -f bench/mysql-lock-observer.compose.yaml up -d --wait
$jar = ".\outputs\localmind-0.2.2-SNAPSHOT.jar"
$run = @{
    Jar01 = $jar
    Jar02 = $jar
    JMeter = "D:\codex\LocalMind\work\apache-jmeter-5.6.3\bin\jmeter.bat"
    MySqlBinlog = "C:\Program Files\MySQL\MySQL Server 8.4\bin\mysqlbinlog.exe"
    EnvFile = $envFile
    Project = $project
    OutputDir = (Join-Path $work "lock-probe")
}
.\bench\seckill-compare.ps1 @run -LockProbe
$run.OutputDir = Join-Path $work "lock-matrix"
.\bench\seckill-compare.ps1 @run -CompareLockPrefetch
docker compose --env-file $envFile -p $project -f compose.yaml -f bench/mysql-lock-observer.compose.yaml stop
```

把 `$dataset` 指向结果主目录或其中的 `probe` 目录，可从交付样本离线复算。

```powershell
$dataset = ".\docs\results\order-lock-prefetch-02-retest"
.\bench\seckill-summary.ps1 -InputDir $dataset -FromExport
.\bench\seckill-consumer-profile.ps1 -InputDir $dataset
.\bench\seckill-lock-profile.ps1 -InputDir $dataset
```

[JMeter 计划](../bench/seckill-compare.jmx) · [矩阵脚本](../bench/seckill-compare.ps1) · [库存锁采样 SQL](../bench/mysql-lock-sample.sql) · [行锁汇总脚本](../bench/seckill-lock-profile.ps1)

## 0.2.2 消费分段与并发复测

### 先定位，再调整

先使用 1 个订单消费者、每消费者 prefetch 8，分别试测 20 线程 / 100 库存和 60 线程 / 300 库存。60 线程探针中，Confirm 到 AMQP 入站 P95 为 **5,178.67 ms**，入站到监听器为 **446.88 ms**，MySQL 事务为 **48.09 ms**。扣库存 SQL 的 P95 为 **2.98 ms**。大部分等待发生在 Confirm 后、交付进客户端前。监听器内执行一次需要几十毫秒，而单个消费者一次只处理一笔。 [探针分段结果](results/order-consumer-02-retest/probe/consumer-stage.csv)

因此将订单消费者由 1 个调到 **4 个**，每消费者的 prefetch 保持 **8**。RabbitMQ 按消费者计算 credit，单实例订单入口最多可有 32 条在途未 ACK 消息。订单唯一约束、同一事务内的订单裁决与条件库存扣减，以及 MySQL 提交和 Redis 收尾后的手动 ACK 继续保护并发消费。回补仍需先取得 MySQL 的终态裁决。 [订单监听器](../hm-dianping/src/main/java/com/hmdp/messaging/order/OrderRabbitListener.java) · [RabbitMQ prefetch 说明](https://www.rabbitmq.com/docs/4.2/consumer-prefetch)

### 测量口径

- **RabbitMQ 排队近似**使用同一 JVM 的 AMQP `basic.publish` 出站到 `basic.deliver` 完整入站，包含 broker 路由、排队、派发与本机回环传输。为拆解原先的 6 秒，另记录从 Confirm 到完整入站的有符号间隔。消息可以先交付再发 Confirm。
- **客户端预取等待**从完整入站到 `@RabbitListener` 方法入口，包含 Java 客户端、Spring 容器调度和本地预取队列。**消费者处理**从监听器开始到 ACK 调用返回，另列扣除 MySQL 事务后的耗时。
- **MySQL 事务**从调用 `TransactionTemplate` 到它返回，含事务开始、SQL、连接开销及提交往返。热库存 SQL 另计。用于端到端统计的落库时点仍是按订单 ID 关联的 MySQL binlog 提交时间。ACK 返回时点用于观察提交后的 Redis 收尾及向客户端提交 ACK 的开销。分段 P95 各自计算。
- 发布和消费记录用每次发送的尝试 ID 与 Delivery Tag 关联。AMQP 和监听器阶段使用同一 JVM 单调时钟。binlog 时点按每轮的 MySQL 时钟探针校准。两组使用同一份带埋点 JAR，测量时同时启用埋点。 [AMQP 观测代码](../hm-dianping/src/main/java/com/hmdp/messaging/order/OrderTiming.java) · [RabbitMQ Java 客户端 Traffic Listener](https://rabbitmq.github.io/rabbitmq-java-client/api/current/com/rabbitmq/client/TrafficListener.html)

### 正式复测

2026-12-14 使用与前轮相同的 Windows 主机、JMeter 5.6.3、JDK 17.0.20.1、MySQL 8.4.13、Redis 7.4.12 和 RabbitMQ 4.2.9。每档三对轮次，交替启动 1 个和 4 个消费者。每次启动先预热 20 单，正式轮次分别为 20 线程 / 100 库存、60 线程 / 300 库存，各线程 5 次、1 秒爬升。两组采用同一 0.2.2 JAR、100 ms / 32 条的发布端配置和 prefetch 8。 [环境与 JAR 哈希](results/order-consumer-02-retest/environment.json)

| 线程 | 初始库存 / 轮 | 消费者 | 样本 | HTTP 平均 / P95（ms） | HTTP 请求/秒 | 请求到落库平均 / P95（ms） | 落库订单/秒 | HTTP / 落库错误率 |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 20 | 100 | 1 | 300 | 39.39 / 63 | 64.47 | 1,490.88 / 2,922.52 | 21.83 | 0% / 0% |
| 20 | 100 | 4 | 300 | 35.22 / 51 | 70.96 | 995.54 / 1,979.70 | 30.52 | 0% / 0% |
| 60 | 300 | 1 | 900 | 96.76 / 212 | 149.90 | 4,849.47 / 9,430.24 | 27.00 | 0% / 0% |
| 60 | 300 | 4 | 900 | 68.17 / 206 | 137.57 | 2,549.42 / 4,945.98 | 42.30 | 0% / 0% |

| 分段 P95（ms） | 20 线程 · 1 消费者 | 20 线程 · 4 消费者 | 60 线程 · 1 消费者 | 60 线程 · 4 消费者 |
| --- | ---: | ---: | ---: | ---: |
| AMQP 出站 → 完整入站（排队近似） | 1,664.95 | 137.85 | 6,083.57 | 1,097.73 |
| Confirm → AMQP 完整入站 | 1,647.84 | 116.30 | 6,066.20 | 1,080.34 |
| AMQP 完整入站 → 监听器入口（客户端预取等待） | 335.22 | 687.41 | 350.42 | 739.65 |
| 监听器入口 → 事务开始 | 6.64 | 7.04 | 5.35 | 6.81 |
| 监听器处理总耗时（至 ACK 调用返回） | 60.06 | 122.89 | 52.57 | 136.36 |
| 监听器处理耗时（扣除 MySQL 事务） | 10.01 | 11.15 | 8.39 | 11.10 |
| MySQL 事务（至 JDBC 提交返回） | 50.66 | 113.95 | 42.88 | 125.83 |
| 其中热库存 UPDATE 往返 | 3.13 | 63.51 | 2.55 | 74.90 |
| 事务返回 → ACK 调用返回 | 3.55 | 3.99 | 3.17 | 3.86 |
| Confirm → JDBC 事务返回 | 1,911.49 | 863.86 | 6,331.12 | 1,691.94 |
| Confirm → MySQL binlog 提交 | 1,905.84 | 855.57 | 6,324.26 | 1,680.91 |

60 线程下，单消费者组的 Confirm 到提交 P95 为 6,324.26 ms，与上一轮 6,059.16 ms 接近。Confirm 后完整入站前的 P95 为 6,066.20 ms，客户端预取等待为 350.42 ms，MySQL 事务为 42.88 ms。单消费者的处理速率限制了 broker 派发。调为 4 个消费者后，相同负载的 Confirm 到提交 P95 降至 1,680.91 ms（下降 73.4%），请求到落库 P95 从 9,430.24 ms 降至 4,945.98 ms，落库吞吐从 27.00 升至 42.30 单/秒。HTTP 吞吐在同档从 149.90 降至 137.57 请求/秒。

并行消费将部分等待移到客户端和 MySQL。60 线程下客户端预取等待 P95 从 350.42 增至 739.65 ms，MySQL 事务从 42.88 增至 125.83 ms，其中同一张券的库存 UPDATE 往返从 2.55 增至 74.90 ms。测试券共用一行库存，结果符合并发扣减竞争。SQL 往返包含数据库执行、等待和连接传输，本次未单独采集数据库锁等待。20 线程下 Confirm 到提交 P95 从 1,905.84 降至 855.57 ms，落库吞吐从 21.83 升至 30.52 单/秒。这是同机短时对照，4 是本轮实测配置。

12 轮共成功受理并提交 2,400 单，每笔 JTL、Confirm 与 MySQL 提交均匹配，每轮唯一买家数及唯一订单数都等于初始库存，Redis 和 MySQL 每轮剩余库存均为 0。正式压测均为首次消费成功，异常路径由真实容器回归覆盖。Maven 回归通过 29 项，其中 RabbitMQ 集成测试 12 项，另有 6 项上游手工实验按配置跳过。 [逐轮指标与库存对账](results/order-consumer-02-retest/round-metrics.csv) · [每单原始时间戳](results/order-consumer-02-retest/consumer-timing-events.csv) · [MySQL 提交事件](results/order-consumer-02-retest/db-commit-events.csv) · [均值与 P95 的完整分段表](results/order-consumer-02-retest/consumer-stage.csv) · [Maven 回归明细](results/order-consumer-02-retest/build-tests.csv)

正式样本逐轮保留原始 JTL、两端时钟探针和库存核对。探针另保留 [20 线程 JTL](results/order-consumer-02-retest/probe/pair-01-consumer-base-c20/http.jtl) 与 [60 线程 JTL](results/order-consumer-02-retest/probe/pair-01-consumer-base-c60/http.jtl)。

- 第 1 对 [1 消费者 20 线程](results/order-consumer-02-retest/pair-01-consumer-base-c20/http.jtl) · [4 消费者 20 线程](results/order-consumer-02-retest/pair-01-consumer-opt-c20/http.jtl) · [1 消费者 60 线程](results/order-consumer-02-retest/pair-01-consumer-base-c60/http.jtl) · [4 消费者 60 线程](results/order-consumer-02-retest/pair-01-consumer-opt-c60/http.jtl)
- 第 2 对 [1 消费者 20 线程](results/order-consumer-02-retest/pair-02-consumer-base-c20/http.jtl) · [4 消费者 20 线程](results/order-consumer-02-retest/pair-02-consumer-opt-c20/http.jtl) · [1 消费者 60 线程](results/order-consumer-02-retest/pair-02-consumer-base-c60/http.jtl) · [4 消费者 60 线程](results/order-consumer-02-retest/pair-02-consumer-opt-c60/http.jtl)
- 第 3 对 [1 消费者 20 线程](results/order-consumer-02-retest/pair-03-consumer-base-c20/http.jtl) · [4 消费者 20 线程](results/order-consumer-02-retest/pair-03-consumer-opt-c20/http.jtl) · [1 消费者 60 线程](results/order-consumer-02-retest/pair-03-consumer-base-c60/http.jtl) · [4 消费者 60 线程](results/order-consumer-02-retest/pair-03-consumer-opt-c60/http.jtl)

### 复现与复算

在 RabbitMQ 项目根目录用 PowerShell 7.5 或以上执行。需要 JDK 17、JMeter 5.6.3 和 MySQL 8.4 的 `mysqlbinlog.exe`。命令会在专用 Compose 项目内创建临时测试券和身份，每次使用新的输出目录。

```powershell
$runStamp = Get-Date -Format yyyyMMdd-HHmmss
$project = "localmind-jmeter-consumer-$runStamp"
$work = "D:\codex\LocalMind\work\seckill-consumer-$runStamp"
New-Item -ItemType Directory -Path $work | Out-Null
$envFile = Join-Path $work "compose.env"
@(
    "LOCALMIND_DB_PASSWORD=$([Guid]::NewGuid().ToString('N'))"
    "LOCALMIND_RABBIT_PASSWORD=$([Guid]::NewGuid().ToString('N'))"
) | Set-Content -LiteralPath $envFile -Encoding utf8

$jar = ".\outputs\localmind-0.2.2-SNAPSHOT.jar"
$run = @{
    Jar01 = $jar
    Jar02 = $jar
    JMeter = "D:\codex\LocalMind\work\apache-jmeter-5.6.3\bin\jmeter.bat"
    MySqlBinlog = "C:\Program Files\MySQL\MySQL Server 8.4\bin\mysqlbinlog.exe"
    EnvFile = $envFile
    Project = $project
    OutputDir = (Join-Path $work "consumer-retest")
}
docker compose --env-file $envFile -p $project up -d --wait
.\bench\seckill-compare.ps1 @run -CompareConsumer -CandidateConsumers 4
docker compose --env-file $envFile -p $project stop
```

预先定位时，每档只测一个单消费者轮次。实际探针使用调整并发默认值之前的同一套计时代码。用交付 JAR 可通过 `-ConsumerProbe` 指定 1 个消费者复现该配置。

```powershell
$run.OutputDir = (Join-Path $work "consumer-probe")
docker compose --env-file $envFile -p $project up -d --wait
.\bench\seckill-compare.ps1 @run -ConsumerProbe
docker compose --env-file $envFile -p $project stop

$dataset = ".\docs\results\order-consumer-02-retest"  # 也可使用 .\docs\results\order-consumer-02-retest\probe
.\bench\seckill-summary.ps1 -InputDir $dataset -FromExport
.\bench\seckill-consumer-profile.ps1 -InputDir $dataset
```

[JMeter 计划](../bench/seckill-compare.jmx) · [对照脚本](../bench/seckill-compare.ps1) · [分段统计脚本](../bench/seckill-consumer-profile.ps1)

## 0.2 Outbox 优化复测

### 定位与改动

上一轮 0.2 的 60 线程日志里，批内相邻 Confirm 记录的间隔中位数为 17 ms，批间为 780 ms。每次扫描最多领取 8 条，任务跑完再等 750 ms，忽略执行开销时积压下的调度上限为 10.67 条/秒。旧版逐条等待 Confirm，发送、Redis/MySQL 读写和确认耗时都增加了批内间隔。下面的复测同时重新运行了原版，便于核对这一现象。

0.2.1 将默认调度改为执行完成后等待 100 ms，每批最多 32 条。在同一个 RabbitTemplate 作用域通道提交这一批消息，再按各消息独立的 CorrelationData 收集结果，每条的等待上限仍为 2 秒。Return 优先于 Confirm 判定，超时按结果未知处理，Redis 租约过期可接管。消费提交后 ACK、失败裁决与库存回补仍由原来的 MySQL 事务和 Redis Lua 保护。 [投递调度](../hm-dianping/src/main/java/com/hmdp/messaging/MessageRecoveryJobs.java) · [Outbox](../hm-dianping/src/main/java/com/hmdp/messaging/order/OrderOutbox.java) · [Confirm 实现](../hm-dianping/src/main/java/com/hmdp/messaging/ConfirmedPublisher.java) · [RabbitMQ Confirm 文档](https://www.rabbitmq.com/docs/confirms)

### 同环境复测

2026-12-14 使用上一轮同一物理主机与同一套专用容器，JMeter 5.6.3、JDK 17.0.20.1、MySQL 8.4.13、Redis 7.4.12、RabbitMQ 4.2.9。原版为已交付的 0.2.0 JAR，候选版为 0.2.1 JAR。每档做三对轮次，交替版本顺序。每次启动先预热 20 单，正式轮次使用原来的 20 线程 / 100 库存和 60 线程 / 300 库存，每线程 5 次、1 秒爬升、每轮新券和唯一测试买家。HTTP 受理、MySQL 提交时间、吞吐、错误率和 P95 口径与下节一致。 [本轮环境与 JAR 哈希](results/rabbit-outbox-02-retest/environment.json)

| 线程 | 初始库存 / 轮 | 版本 | 样本 | HTTP 平均 / P95（ms） | HTTP 请求/秒 | HTTP 错误率 | 请求到落库平均 / P95（ms） | 落库订单/秒 | 落库错误率 |
| ---: | ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 20 | 100 | 0.2.0 原版 | 300 | 42.62 / 64 | 67.39 | 0% | 5,003.42 / 9,763.57 | 8.47 | 0% |
| 20 | 100 | 0.2.1 优化版 | 300 | 39.52 / 59 | 62.47 | 0% | 1,530.3 / 3,114.66 | 20.89 | 0% |
| 60 | 300 | 0.2.0 原版 | 900 | 101.51 / 256 | 135.73 | 0% | 16,326.01 / 31,070.86 | 8.60 | 0% |
| 60 | 300 | 0.2.1 优化版 | 900 | 81.6 / 243 | 126.30 | 0% | 4,942.04 / 8,820.75 | 26.04 | 0% |

20 线程下，落库 P95 从 9.76 秒降到 3.11 秒，落库吞吐从 8.47 升到 20.89 单/秒。60 线程下，落库 P95 从 31.07 秒降到 8.82 秒，约缩短 71.6%，落库吞吐从 8.60 升到 26.04 单/秒。两档的 HTTP 请求吞吐在本次复测中分别从 67.39 降到 62.47，从 135.73 降到 126.30 请求/秒。

### Confirm 与落库分段

| 线程 | 版本 | HTTP 响应结束到 Confirm P95（ms） | Confirm 到 MySQL 提交 P95（ms） | 发送开始到 Confirm P95（ms） | 相邻确认间隔 ≥700 ms 次数 |
| ---: | --- | ---: | ---: | ---: | ---: |
| 20 | 0.2.0 原版 | 9,576 | 204.62 | 未采集 | 36 |
| 20 | 0.2.1 优化版 | 947 | 2,145.68 | 23.79 | 2 |
| 60 | 0.2.0 原版 | 30,887 | 175.9 | 未采集 | 111 |
| 60 | 0.2.1 优化版 | 2,757 | 6,059.16 | 37.17 | 3 |

原版以结构化发布日志时间近似 Confirm 到达时点，优化版使用回调记录的时点。发送开始到 Confirm 只在新增埋点的优化版直接采集。相邻间隔按每一轮内的 Confirm 时点排序计算。Confirm 到提交包含消费排队和业务执行，属于同一个观察区间。各段 P95 独立排序。 [发布事件原始摘录](results/rabbit-outbox-02-retest/publish-events.csv) · [分段汇总](results/rabbit-outbox-02-retest/publish-stage.csv)

本轮原版 60 线程的批内相邻 Confirm 间隔中位数为 18 ms，至少 700 ms 的间隔出现 111 次，其中位数为 783 ms。优化后这类长间隔只出现 3 次，HTTP 响应结束到 Confirm 的 P95 从 30.89 秒降到 2.76 秒。与此同时，Confirm 到 MySQL 提交的 P95 由 0.18 秒增至 6.06 秒。剩余等待主要落在消息确认后的消费区间，该段包含队列等待、业务事务和落库，当前采样粒度到此为止。

12 轮共受理 2,400 单，逐笔匹配到 2,400 个 Confirm 和 2,400 条 MySQL 提交。订单 ID 全局唯一，每轮买家 ID 唯一，MySQL 和 Redis 库存每轮均为 0。Maven 完整打包通过，29 项测试通过，6 项上游手工实验按配置跳过。 [逐轮指标与库存](results/rabbit-outbox-02-retest/round-metrics.csv) · [逐单提交与 HTTP 关联](results/rabbit-outbox-02-retest/joined-order-samples.csv) · [原始 MySQL 提交事件字段](results/rabbit-outbox-02-retest/db-commit-events.csv) · [Maven 测试明细](results/rabbit-outbox-02-retest/build-tests.csv)

- 第 1 对 [原版 20 线程](results/rabbit-outbox-02-retest/pair-01-v02-base-c20/http.jtl) · [原版 60 线程](results/rabbit-outbox-02-retest/pair-01-v02-base-c60/http.jtl) · [优化版 20 线程](results/rabbit-outbox-02-retest/pair-01-v02-opt-c20/http.jtl) · [优化版 60 线程](results/rabbit-outbox-02-retest/pair-01-v02-opt-c60/http.jtl)
- 第 2 对 [原版 20 线程](results/rabbit-outbox-02-retest/pair-02-v02-base-c20/http.jtl) · [原版 60 线程](results/rabbit-outbox-02-retest/pair-02-v02-base-c60/http.jtl) · [优化版 20 线程](results/rabbit-outbox-02-retest/pair-02-v02-opt-c20/http.jtl) · [优化版 60 线程](results/rabbit-outbox-02-retest/pair-02-v02-opt-c60/http.jtl)
- 第 3 对 [原版 20 线程](results/rabbit-outbox-02-retest/pair-03-v02-base-c20/http.jtl) · [原版 60 线程](results/rabbit-outbox-02-retest/pair-03-v02-base-c60/http.jtl) · [优化版 20 线程](results/rabbit-outbox-02-retest/pair-03-v02-opt-c20/http.jtl) · [优化版 60 线程](results/rabbit-outbox-02-retest/pair-03-v02-opt-c60/http.jtl)

### 复现与离线复算

复用下节的 Compose 启动步骤和 `$run` 参数，预留新的输出目录。PowerShell 7.5 或以上可解析日志里的原始时间戳。使用两份同环境 JAR 启动对照。

```powershell
$run.Jar01 = ".\outputs\localmind-0.2.0-SNAPSHOT.jar"
$run.Jar02 = ".\outputs\localmind-0.2.1-SNAPSHOT.jar"
$run.OutputDir = (Join-Path $work "outbox-retest")
.\bench\seckill-compare.ps1 @run -CompareOutbox
```

用交付的 JTL、数据库提交记录和 Confirm 日志摘录离线复算。

```powershell
$dataset = ".\docs\results\rabbit-outbox-02-retest"
.\bench\seckill-summary.ps1 -InputDir $dataset -FromExport
.\bench\seckill-outbox-profile.ps1 -InputDir $dataset
```

[JMeter 复用计划](../bench/seckill-compare.jmx) · [对照脚本](../bench/seckill-compare.ps1) · [Confirm 分段脚本](../bench/seckill-outbox-profile.ps1)


## 0.1 Redis Stream 与 0.2 RabbitMQ

2026-12-14 在同一台 Windows 10 19045 主机上顺序启动两版已交付 JAR。主机为 AMD Ryzen 7 4800H、16 个逻辑处理器，应用使用 JDK 17.0.20.1 和 `-Xms256m -Xmx512m`。JMeter 5.6.3 CLI 通过本机回环调用。两版共享同一套专用容器，Docker Engine 29.8.2，MySQL 8.4.13、Redis 7.4.12、RabbitMQ 4.2.9。MySQL 使用 ROW binlog，`sync_binlog=1`、`innodb_flush_log_at_trx_commit=1`。应用与中间件参数沿用各版本的发布配置，模型服务关闭。JAR 校验值在环境快照中。 [环境快照](results/seckill-01-vs-02/environment.json)

每档做三对轮次。版本顺序依次为 0.1→0.2、0.2→0.1、0.1→0.2。每次应用启动先用 10 线程、20 库存预热，然后分别运行 20 线程、100 库存和 60 线程、300 库存。正式轮次的每个线程发送五次，统一爬升 1 秒。每轮创建新券，初始 MySQL 与 Redis 库存均等于请求数，每次请求使用唯一测试买家。试跑及预热不计入结果。

### 受理与落库结果

| 配置线程 | 每轮初始库存 | 版本 | 样本 | HTTP 平均 / P95（ms） | HTTP 请求/秒 | HTTP 错误率 | 请求到落库平均 / P95（ms） | 落库订单/秒 | 落库错误率 |
| ---: | ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 20 | 100 | 0.1 Redis Stream | 300 | 38.83 / 69 | 70.13 | 0% | 1,121.32 / 2,387.11 | 25.94 | 0% |
| 20 | 100 | 0.2 RabbitMQ | 300 | 36.83 / 60 | 78.10 | 0% | 4,922.33 / 9,578.2 | 8.65 | 0% |
| 60 | 300 | 0.1 Redis Stream | 900 | 103.3 / 231 | 149.23 | 0% | 3,875.34 / 7,176.62 | 31.79 | 0% |
| 60 | 300 | 0.2 RabbitMQ | 900 | 72.37 / 171 | 164.56 | 0% | 16,249.49 / 30,933.04 | 8.72 | 0% |

| 配置线程 | 版本 | HTTP 响应结束到提交平均 / P95（ms） | 在 HTTP 响应结束前已提交 |
| ---: | --- | ---: | ---: |
| 20 | 0.1 Redis Stream | 1,082.48 / 2,359.11 | 0 |
| 20 | 0.2 RabbitMQ | 4,885.49 / 9,554.2 | 0 |
| 60 | 0.1 Redis Stream | 3,772.04 / 7,065.6 | 0 |
| 60 | 0.2 RabbitMQ | 16,177.12 / 30,890.98 | 0 |

60 线程下，0.2 的 HTTP P95 为 171 ms，0.1 为 231 ms。订单提交 P95 由 7.18 秒增至 30.93 秒，落库吞吐由 31.79 降至 8.72 单/秒。0.2 的订单投递任务每次执行结束后等待 750 ms 再调度，每次最多领取 8 条并逐条等待发布确认。本次测量包含这个调度方式和数据库事务的开销。 [订单投递源码](../hm-dianping/src/main/java/com/hmdp/messaging/order/OrderOutbox.java) · [定时任务配置](../hm-dianping/src/main/java/com/hmdp/messaging/MessageRecoveryJobs.java)

每轮核对初始库存、Redis 剩余库存、MySQL 剩余库存、订单数、唯一订单数和唯一买家数。12 轮共受理并提交 2,400 单，两版各 1,200 单。所有提交与 JMeter 样本逐笔匹配，订单 ID 及每轮买家 ID 均唯一，每轮两套库存均归零。 [逐轮指标与库存核对](results/seckill-01-vs-02/round-metrics.csv) · [汇总原表](results/seckill-01-vs-02/summary.csv)

### 统计口径

- **HTTP 受理**使用 JMeter 的 `elapsed`，覆盖请求开始到完整响应结束。成功断言要求 HTTP 200、`success=true` 和合法的订单 ID。HTTP 错误率用失败请求数除以全部采样请求数。
- **订单落库**使用 MySQL binlog 的 `immediate_commit_timestamp`。用 `mysqlbinlog 8.4.11` 解码订单表 INSERT 与事务 COMMIT，按订单 ID、买家 ID、券 ID 关联 JTL；采样起终点为 JMeter 请求开始与数据库提交。另保留 HTTP 响应结束到提交的有符号时间差，负值说明数据库已在 HTTP 响应结束前提交。 [MySQL binlog 提交时间定义](https://dev.mysql.com/doc/refman/8.4/en/replication-delayed.html)
- 每轮在负载前和队列落库后各做 15 次 JDBC 时钟采样，取两端各自往返耗时最短的记录估计容器时钟偏移，再线性插值。正式轮次选中探测的 RTT 范围是 0.998–1.994 ms。时钟折算与 JMeter 毫秒分辨率会影响亚毫秒精度，原始微秒记录保留供复算。
- 平均值和 P95 使用三轮合并的样本，P95 使用最近秩。HTTP 吞吐为各轮请求数总和除以各轮 HTTP 采样窗口总和；订单吞吐的窗口从首个请求开始延伸到最后一笔提交，包含异步积压清理。落库错误率以 HTTP 已受理订单为分母，将截至每轮最多 120 秒的落库等待结束仍无法匹配提交的订单计为错误。结果描述本地短时负载。

### 原始样本与复算

[每笔请求与提交的关联记录](results/seckill-01-vs-02/joined-order-samples.csv) · [原始 MySQL 提交事件字段](results/seckill-01-vs-02/db-commit-events.csv)

- 第 1 对 [0.1 20 线程](results/seckill-01-vs-02/pair-01-v01-c20/http.jtl) · [0.1 60 线程](results/seckill-01-vs-02/pair-01-v01-c60/http.jtl) · [0.2 20 线程](results/seckill-01-vs-02/pair-01-v02-c20/http.jtl) · [0.2 60 线程](results/seckill-01-vs-02/pair-01-v02-c60/http.jtl)
- 第 2 对 [0.1 20 线程](results/seckill-01-vs-02/pair-02-v01-c20/http.jtl) · [0.1 60 线程](results/seckill-01-vs-02/pair-02-v01-c60/http.jtl) · [0.2 20 线程](results/seckill-01-vs-02/pair-02-v02-c20/http.jtl) · [0.2 60 线程](results/seckill-01-vs-02/pair-02-v02-c60/http.jtl)
- 第 3 对 [0.1 20 线程](results/seckill-01-vs-02/pair-03-v01-c20/http.jtl) · [0.1 60 线程](results/seckill-01-vs-02/pair-03-v01-c60/http.jtl) · [0.2 20 线程](results/seckill-01-vs-02/pair-03-v02-c20/http.jtl) · [0.2 60 线程](results/seckill-01-vs-02/pair-03-v02-c60/http.jtl)

每轮目录还保留时钟探测 CSV、初始与最终库存及订单核对 `round.json`。交付的 JTL 保留 JMeter 原样，包含合成买家 ID 和订单 ID。完整的专用库 binlog 副本在本机运行工作目录，交付目录包含从中提取的测量事务字段。用下列命令可从交付样本复算衍生报表。

```powershell
.\bench\seckill-summary.ps1 -InputDir .\docs\results\seckill-01-vs-02 -FromExport
```

### 复现命令

在 RabbitMQ 版项目根目录，用专用的 Compose 项目和全新数据卷复跑。以下命令在 Windows PowerShell 7 执行，需要 JDK 17、JMeter 5.6.3、MySQL 8.4 的 `mysqlbinlog.exe` 和两版已交付 JAR。测试会创建临时登录身份和活动券。

```powershell
$project = "localmind-jmeter-repro"
$work = "D:\codex\LocalMind\work\seckill-021-repro"
New-Item -ItemType Directory -Force -Path $work | Out-Null
$envFile = Join-Path $work "compose.env"
if (-not (Test-Path -LiteralPath $envFile)) {
    @(
        "LOCALMIND_DB_PASSWORD=$([Guid]::NewGuid().ToString('N'))"
        "LOCALMIND_RABBIT_PASSWORD=$([Guid]::NewGuid().ToString('N'))"
    ) | Set-Content -LiteralPath $envFile -Encoding utf8
}
docker compose --env-file $envFile -p $project up -d --wait
$run = @{
    Jar01 = "D:\ChatGPT文件\LocalMind\outputs\localmind-0.1.0-SNAPSHOT.jar"
    Jar02 = ".\outputs\localmind-0.2.0-SNAPSHOT.jar"
    JMeter = "D:\codex\LocalMind\work\apache-jmeter-5.6.3\bin\jmeter.bat"
    MySqlBinlog = "C:\Program Files\MySQL\MySQL Server 8.4\bin\mysqlbinlog.exe"
    EnvFile = $envFile
    OutputDir = (Join-Path $work "measurement")
    Project = $project
}
.\bench\seckill-compare.ps1 @run
docker compose --env-file $envFile -p $project stop
```

[JMeter 计划](../bench/seckill-compare.jmx) · [运行脚本](../bench/seckill-compare.ps1) · [离线统计脚本](../bench/seckill-summary.ps1) · [JMeter CLI](https://jmeter.apache.org/usermanual/get-started.html#non_gui)

## 历史记录（黑马点评上游与 LocalMind 0.1）

下列数据属于早前的上游对照，只覆盖 HTTP 受理。


2026-12-14 在同一台 Windows 10 19045 主机测量，16 个逻辑处理器，JDK 17.0.20.1，两个版本的 Java 应用均使用 `-Xms256m -Xmx512m`。Docker Engine 29.8.2 运行 MySQL 8.4.13 和 Redis 7.4.12。JMeter 5.6.3 CLI 和应用均在本机，通过回环地址访问。测试期间无真实模型调用。

上游对照使用提交 `b2e5809b1680e6f5e29c711254150d7cd13b59ab`。临时对照副本的 `RedissonConfig` 改为连接 `redis://127.0.0.1:36379` 并移除旧测试口令，用环境变量指定同一数据库与 Redis，并使用 `INFO` 日志。上游业务代码保持原样。先测 LocalMind，再测试上游。两个版本的商铺热读都访问已预热的 8 号商铺逻辑缓存。秒杀每版重新创建一张库存为 20 的活动券，使用 20 个不同的临时测试身份。

### 历史数据

| 入口 | 版本 | 线程 | 样本 | 吞吐（请求/秒） | P95 | 错误率 |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 商铺详情热读 | 上游 | 20 | 600 | 574.71 | 13 ms | 0% |
| 商铺详情热读 | LocalMind | 20 | 600 | 634.25 | 11 ms | 0% |
| 秒杀受理 | 上游 | 20 | 20 | 23.64 | 134 ms | 0% |
| 秒杀受理 | LocalMind | 20 | 20 | 24.75 | 125 ms | 0% |

商铺按每线程 30 次执行，先在 JMeter 外预热 50 次。秒杀按每线程一次执行。爬升时间统一为 1 秒。断言包含 HTTP 成功以及业务 `success=true` 和非空 `data`。两场秒杀随后各查到 20 条数据库订单，数据库剩余库存均为 0。秒杀时延只计到 HTTP 受理返回。

吞吐按 JTL 首个采样开始至最后一个采样结束计算，P95 用最近秩，错误率使用失败断言及 HTTP 错误数除以总请求数。JMeter 控制台汇总还计入部分启动耗时，其吞吐行与上表的统计窗口不同。每组仅执行了一轮短测试，数据适合留作本地对照记录，不能代表稳定容量或生产性能。上游冷读 7 号商铺返回空，LocalMind 冷读由实库集成测试验证，热读表不包含该冷读请求。

[汇总 CSV](results/jmeter-summary.csv) · [上游商铺 JTL](results/upstream-shop.jtl) · [上游秒杀 JTL](results/upstream-seckill.jtl) · [LocalMind 商铺 JTL](results/changed-shop.jtl) · [LocalMind 秒杀 JTL](results/changed-seckill.jtl)

### 历史复现方式

启动专用 Compose 环境，按 README 构建并运行 LocalMind。在 PowerShell 7 切换到项目根目录，数据库密码沿用启动环境。项目名默认 `localmind`，若用了其他 Compose 项目名则通过 `-Project` 传入。脚本会写入专用测试库并生成临时 Redis 身份。

```powershell
$jmeter = "D:\codex\LocalMind\work\apache-jmeter-5.6.3\bin\jmeter.bat"
$work = "D:\codex\LocalMind\work"
.\bench\run.ps1 -JMeter $jmeter -OutputDir $work -Label localmind-repeat -Port 8081
.\bench\summary.ps1 -Results @("$work\localmind-repeat\shop.jtl", "$work\localmind-repeat\seckill.jtl")
```

复现上游对照时，用独立的源码副本检出基线提交，调整上述 Redisson 配置，使用 Maven 打包上游 `hm-dianping`。指定 `SPRING_DATASOURCE_URL`、`SPRING_DATASOURCE_USERNAME`、`SPRING_DATASOURCE_PASSWORD`、`SPRING_REDIS_HOST`、`SPRING_REDIS_PORT`，启用 `INFO` 日志。先让 LocalMind 生成 8 号商铺缓存，再停止应用并启动上游，使两个消费者不会共享同一个活跃消费组。用不同输出标签调用相同的 `run.ps1`。检查对应活动券的 `tb_voucher_order` 和 `tb_seckill_voucher`，确认订单条数与剩余库存。

[JMeter CLI 文档](https://jmeter.apache.org/usermanual/get-started.html#non_gui)
