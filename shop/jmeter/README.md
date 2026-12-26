# 用 JMeter 验证秒杀接口

[flash-sale.jmx](flash-sale.jmx) 使用 Apache JMeter 5.6.3 的 HTTP Request 采样器。准备阶段创建测试活动，买家线程发送抢购请求，结束后调用项目的 Java 对账程序，逐笔检查订单、支付和库存，再核对 Redis 与 MySQL。准备和对账流量均不计入 HTTP 样本。

**只在独立的本地测试环境执行。** 每次会重设 SKU-2001 的可售数量。不要并行执行两轮，也不要对共享开发库或线上库执行。计划固定访问 127.0.0.1。

## 运行

1. 准备 JDK 21、Docker 和 [Apache JMeter 5.6.3](https://jmeter.apache.org/download_jmeter.cgi)。无需插件。按[隔离运行](../../docs/flash-sale-validation.md#隔离运行)构建并启动三个服务，端口 28091–28093，管理端口 28191–28193。修改 Java 代码后重新运行 `./gradlew :shop:load-generator:installDist`。
2. 在项目根目录另开 PowerShell，将 `JMETER_HOME` 指向解压目录。下面的五轮使用同一批服务，每轮开一个新活动。目录名称需要唯一，重复执行可改名或省略 `-Name` 让脚本按时间命名。

```powershell
$env:JMETER_HOME = 'C:\tools\apache-jmeter-5.6.3'
.\shop\jmeter\run.ps1 -Name warmup   -Rate 25  -Seconds 6  -Stock 500  -DuplicateRate 0.05 -DeclineRate 0.05
.\shop\jmeter\run.ps1 -Name sold-out -Rate 200 -Seconds 8  -Stock 60   -DuplicateRate 0.05 -DeclineRate 0.05
.\shop\jmeter\run.ps1 -Name steady   -Rate 50  -Seconds 60 -Stock 5000
.\shop\jmeter\run.ps1 -Name overload -Rate 250 -Seconds 15 -Stock 5000 -DuplicateRate 0.05 -DeclineRate 0.05
.\shop\jmeter\run.ps1 -Name recovery -Rate 30  -Seconds 15 -Stock 5000
```

默认使用 PATH 中的 `java`，可传 `-Java 'C:\path\to\jdk-21\bin\java.exe'`。默认从 `flashcheck-mysql-1` 读取行锁计数，其他 Compose 项目可指定 `-MysqlContainer`。读不到计数时该项留空，交易核对仍通过服务接口完成。

| 参数 | 含义 |
|---|---|
| `-Rate` | 每秒 HTTP 请求目标数，含重复请求。脚本换算为每分钟请求数，所有买家线程共享 Constant Throughput Timer。计时精度、启动和响应时间均会影响实际速率 |
| `-Threads` | 默认 32 个 JMeter 工作线程，1 秒内启动。线程数与实际在途请求数不同 |
| `-Seconds` / `-Stock` | 发送时长和活动可售量。另留 120 秒等待结算，再查订单、支付和库存 |
| `-DuplicateRate` | 正常支付令牌收到 202 后，该线程下一次复用同一买家和令牌的概率。必须返回同一个订单号。交易取消后允许重购，因此模拟拒付的订单不参与重复发送 |
| `-DeclineRate` | 新买家使用拒付令牌的概率。若请求在入口被拒，它不会触发支付 |
| `-MinPaidPercent` | 可选的成交率下限，范围 0 到 100。默认 0，允许专门验证过载、售罄或拒付。完成对账后按未四舍五入的比例判定，未达到时脚本报错，保留原始报告 |

脚本以非 GUI 模式运行，将项目的 Jackson 依赖放在 JMeter 自带版本之前。可用 JMeter GUI 查看计划。单独打开 JMX 时没有应用依赖和新的 `shop.report` 目标路径，需按脚本配置后才能执行。

## 按成交率验证容量

容量测试使用充足库存，不主动注入拒付或重试。先预热，再在同一速率跑至少两轮，每轮使用不同的活动。以下示例的 99% 是本项目的测试目标。

```powershell
.\shop\jmeter\run.ps1 -Name capacity-a -Rate 91 -Seconds 120 -Stock 30000 -MinPaidPercent 99
.\shop\jmeter\run.ps1 -Name capacity-b -Rate 91 -Seconds 120 -Stock 30000 -MinPaidPercent 99
.\shop\jmeter\verify.ps1 -Directory runs/jmeter/capacity-a -MinPaidPercent 99
```

脚本会输出 `Paid rate`，等于最终支付完成的订单数除以原始买家数。429、售罄、取消都会降低这个比例，重复请求不增加买家数。HTTP Throughput 仍计入所有请求。定速器按毫秒调度，实发 QPS 以报告为准。

成交率达标后还需检查队列趋势和完成耗时。按秒采集订单服务的 `shop_flash_sale_queue_outstanding`，对照发送前段和尾段的平均积压。若尾段持续增加，即使两分钟内尚未触发 429，也要延长测试或降一档复测。入口回执 P95 无法替代支付与库存确认的耗时。

### 复核成交速度和延迟

独立压测库还在时，可用 [settlement.sql](settlement.sql) 复核。以下 PowerShell 示例从 JTL 取首个请求开始和最后一个回执完成的时间，从对账记录取活动编号与原始买家数。请使用启动测试库时指定的 Compose 项目名。

```powershell
$dir = 'runs/jmeter/capacity-a'
$result = Get-Content "$dir/check.json" -Raw -Encoding UTF8 | ConvertFrom-Json
$sale = [guid]$result.flash_sale.sale_id
$buyers = [long]$result.requests.original
$jtl = Import-Csv "$dir/samples.jtl"
$first = ($jtl | ForEach-Object { [long]$_.timeStamp } | Measure-Object -Minimum).Minimum
$last = ($jtl | ForEach-Object { [long]$_.timeStamp + [long]$_.elapsed } | Measure-Object -Maximum).Maximum
if (!$result.ok -or $buyers -le 0 -or !$first -or $last -lt $first) { throw 'Invalid test run' }
$sql = "SET @sale_id='$sale', @buyers=$buyers, @first_ms=$first, @last_ms=$last;`n" + (Get-Content shop/jmeter/settlement.sql -Raw -Encoding UTF8)
$sql | docker compose -p flashcheck -f deploy/shop/compose.yaml exec -T mysql sh -c 'export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"; mysql -uroot -B'
```

只统计订单、支付、库存状态都已成功且金额、币种和买家一致的记录。`completed`、`buyers_paid` 应与对账记录的支付数一致。`completed_tps` 以第一条请求开始至最后一笔库存确认任务完成为计时区间，包含最后一个 HTTP 回执到最后一笔库存确认完成的时间（`drain_ms`，毫秒）。P95 和 P99 从生成 UUIDv7 订单号算起，包含排队，要求服务和数据库时钟对齐。零成交时延迟和成交速度为空。这份单活动统计用于核查成功订单，失败补偿仍由前面的逐单对账检查。

## 读结果

每轮生成独立的 `runs/jmeter/<名称>/`，不覆盖历史文件。可直接打开 `html/index.html`，复制报告时保留整个 `html` 目录。命令行 `summary` 可能包含准备和收尾等待，速率使用 Dashboard 中 Total 的 Throughput。

| 采样标签 | 含义 |
|---|---|
| `202 QUEUED` | 受理并返回订单号。此行 P95 衡量入口延迟，成交需看对账结果 |
| `200 REPLAY` | 同一活动和买家重试，订单号一致 |
| `409 SOLD_OUT` | 名额售罄 |
| `429 FLASH_SALE_BUSY` | 队列已满，未占用名额 |
| `ERROR` | 网络异常、其他 HTTP 响应、缺失订单号或重试订单号不一致等 |

只有符合业务协议的响应才算预期结果，因此 **Error % 为零仍可能存在大量限流**。比较容量时要同时报告限流数、受理量、支付量和排队时间。并发顺序会影响固定随机种子的结果。

- `samples.jtl` 包含每次 HTTP 请求的耗时、响应码和标签。HTML 的延迟分位数采用 JMeter 算法。
- `check.json` 包含原始请求、重试、取消原因、结算等待、逐单核对和资源采样。延迟分位数按全体原始请求的最近秩计算，可按 `latency_ms_by_outcome.QUEUED` 单独查看受理请求。
- `jmeter.log` 记录计划执行问题。运行脚本会验证日志、JTL、Dashboard 统计与对账结果。JMeter 自身退出码为 0 仍可能缺失对账结果。
- 已有目录可以单独复核，无需启动服务或重新发请求。

```powershell
.\shop\jmeter\verify.ps1 -Directory runs/jmeter/overload
```

检查通过表示样本、订单和账目能互相核对。是否达到预期吞吐和业务成功率还取决于场景。参见[本地实测及限制](../../docs/flash-sale-validation.md)、[按成交率验证的各轮数据](../../docs/benchmarks/jmeter-goodput-20261222.csv)和[历史五轮数据](../../docs/benchmarks/jmeter-20261221.csv)。
