# 隔离模拟负载和恢复观测

这里生成模拟点值，走 Spring Boot、遥测后处理、Redis、TDengine 与独立 MQTT 应答桥。不是现场设备、生产云 ACK 或正式容量证明。须先满足制作及对应验证准入。需要 Python 3.10+、Java 17、Maven、已核验的本机 Docker Compose 环境和独立的受限工作目录；同一检出目录串行使用。只允许专用离线实验环境，禁止现役中间件、远端 Docker 和共享卷。旧地址、密码、容器名参数不再接受。

## 先核准，再由获授权的操作者建立环境

1. 冻结源码、资源上限、时窗、停止线和依赖版本，选择未占用的三个不同本机高端口（10240 至 65535）。生成全新运行号，记录本次操作人和授权范围。下例端口需按现场确认，项目、容器、卷均不得已存在。运行前检查 Docker 上下文、镜像来源、工作目录权限和 Compose 展开结果，不使用隐式 `.env`。

```powershell
$env:SOAK_RUN_ID = [guid]::NewGuid().ToString('N')
$env:SOAK_REDIS_PORT = '26379'
$env:SOAK_TDENGINE_PORT = '26041'
$env:SOAK_MQTT_PORT = '21883'
$env:COMPOSE_DISABLE_ENV_FILE = '1'
$project = "wb-soak-$env:SOAK_RUN_ID"
docker compose -p $project -f docker-compose-soak.yml config --quiet
```

2. 单独获准创建后执行 `docker compose -p $project -f docker-compose-soak.yml up -d`。确认三项依赖实际就绪、只绑定回环并隔离其他客户端；容器端口依次为 6379、6041、1883。通过批准渠道向启动进程注入仅本次有效的 `TDENGINE_USERNAME`、`TDENGINE_PASSWORD`，不写命令行、仓库或报告。经批准后由操作者设置 `SOAK_APPROVED_RUN` 等于此次运行号；此值只是防误操作校验，不是授权文件。
3. 脚本核项目、运行标签、唯一容器 ID、端口、挂载与卷独占。SQLite 仅在全新输出目录内由安装逻辑创建 `sqlite/collector.db`，不预建内层目录。Redis 为本轮独占实例，初始前缀 `collector:soak:<运行号>`，运行中以 `run-info.json` 的 `redisNamespace` 为准。TDengine 使用 `soak_<运行号>`。仅在该 MQTT 实例订阅 `/sys/+/+/thing/#` 并按用例回 `_reply`。不能把命名空间当成物理隔离。

## 执行与观测

两个启动器默认使用 `runtime`，只有此模式产生 `runtimeReadPointsItems`，供 Java 用例核对调度负载偏差。显式 `point`、`batch` 仅用于直接注入诊断，不支持故障操作，不能通过调度容量判据；不得以提交量替代调度读取量。正式测量相邻样本或末段缺口超过两个采样周期时，入口拒绝连续回执；更严的现场限值仍须独立核对。

在仓库根执行 `./scripts/soak/run-soak.ps1 -Points 1000 -Devices 5 -DurationSeconds 120 -CollectionIntervalMs 1000`。Bash 对应 `POINTS=1000 DEVICES=5 DURATION_SECONDS=120 COLLECTION_INTERVAL_MS=1000 bash scripts/soak/run-soak.sh`。后续每档重新分配项目、运行号、端口和授权：10 台 / 10000 点 / 1800 秒，50 台 / 50000 点 / 7200 秒，100 台 / 100000 点 / 7200 秒。先核资源保护线，不自动升档。`Devices` 为 0 时按每千点一台向下取整，最少一台。

`IngressMode`（`INGRESS_MODE`）取 `point`、`batch` 或 `runtime`，分别表示逐点、批处理和调度入口；`SpreadWithinInterval`（`SPREAD_WITHIN_INTERVAL`）默认开启。`HistoryCoreSize`、`HistoryMaxSize`、`HistoryQueueCapacity` 为 0 时沿用默认。`MetricsOutput`（`METRICS_OUTPUT`）只接受新目录，默认仓库 `target/soak-results/<运行号>`，不与其他运行共用，不提交、不外发。保存 `isolation.json`、`run-info.json`、`metrics.csv`、`summary.json` 和对应模块 Surefire XML，独立复核提交、实测窗口、样本连续性、有效吞吐、P50/P95、错误、丢弃、下游对账及恢复后的残余积压。退出码为零不代表验收通过。

## 故障和退出

仅在另获故障操作授权后，令 `SOAK_FAULT_RUN` 等于本轮号并显式指定 `-AllowServiceControl`（Bash：`ALLOW_SERVICE_CONTROL=1`）。`Scenario`（`SCENARIO`）默认 `normal`，其他取 `redis-outage`、`tdengine-outage`、`cloud-outage`、`redis-tdengine-outage`、`tdengine-cloud-outage`、`triple-outage`。`OutageStartSeconds` 和 `OutageDurationSeconds` 默认 60、120，须留恢复窗口。由 `metrics.csv` 首个测量样本起算，达到偏移且已提交负载、末样本不超过 10 秒才允许注入。`run-info.json` 可能早于预热，不代表测量开始。核对 `launcher.jsonl`、`outage.json` 与实际测量、排空时窗，容器恢复运行不等于业务恢复。

只对重新核实的本轮容器 ID 停止并反序恢复，异常、中断或归属不明时先核对保留的 ID 和上下文，禁止按名称补停或清理。结束后清除本次进程授权及凭据，单独授权复核时仅释放本次已证明归属的资源。脚本不自动删除容器、卷、数据或日志。中途换代、重启或证据不全必须另起一轮，不能拼接时长。
