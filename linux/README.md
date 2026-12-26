# WangbinCollector Linux __RELEASE_VERSION__

本包包含 Compose 文件、脚本、`LICENSE` 和 `THIRD-PARTY-NOTICES.md`，不包含源码、JRE、Electron、真实凭据或用户数据。需要 Ubuntu 22.04/24.04 x86_64（amd64 包）或 aarch64（arm64 包）、Docker Engine、Compose 插件、`curl`、`sha256sum` 和 `openssl`；首次启动需联网拉取 GHCR 和 Docker Hub 镜像。不同架构的包不能交叉部署；32 位 ARM 不受支持。

## 首次安装（不是升级）

只在获得安装授权后使用。先从可信渠道核对正式标签、提交、架构及压缩包 SHA-256；同目录的校验文件本身不是签名。在空的专属路径解包，禁止把新包覆盖到已有安装。使用非 root 账号、`flock` 和本机默认 Docker 上下文及套接字，登记 `.install-pin`；已有安装、残缺凭据、同名项目或卷应先核实归属，不能删证据重试。

```bash
tar -xzf WangbinCollector-__RELEASE_VERSION__-linux-amd64.tar.gz  # aarch64 主机改用 arm64 包
cd WangbinCollector
bash deploy.sh
```

首装若指定 `COLLECTOR_PORT`，实际端口会写入 `.env`，后续访问须改用该端口。只使用发行包的 `compose.yaml` 和原 `.env` 三项，不接受额外覆盖。尚未进入维护窗口时，`bash stop.sh` 核对目录、首装清单及两个容器后，按完整 ID 依次停止 app、Redis；`timeout` 对每次操作只等待 120 秒，超时不代表引擎已取消停止，先只读核对。原目录再次运行 `bash deploy.sh` 只启动已核实的同版容器，不重建，不是升级入口。

默认只在 `127.0.0.1:9090` 监听；网页地址为 `http://127.0.0.1:9090/collector/desktop/index.html`。远程访问请自行配置鉴权及 HTTPS 反向代理，不要直接暴露 HTTP。首次运行在 `config/ops-token` 生成随机令牌（`X-Collector-Token`），该文件与 `config/application-release.yml` 权限均为 0600；仅在可信终端读取令牌，切勿上传、贴入工单或提交 Git。内置开发令牌在发行配置中被置为空描述，不能登录。

发行目录 `data/` 由当前非 root 用户拥有，权限 0700；容器使用相同 UID/GID。部署时从固定摘要的镜像生成 `config/passwd` 账号映射，使 Java 可按实际 UID 核验 SQLite 所有者；该文件不含令牌，权限 0644，已有映射不自动覆盖。首次安装后应有 `data/data/collector.db` 和 `data/data.wangbin-installation/`；内层目录必须由应用首次创建，禁止提前创建。已有数据库缺失时保留证据并停止，不会自动清库或重建。`stop.sh` 仅停止本项目的 Compose 服务；Redis 使用独立持久化卷、不发布宿主机 Redis 端口。升级不使用整组停止脚本。请按下文在停写窗口取得 SQLite 一致备份，并单独核对 Redis 的持久化与恢复方案；不要直接复制活跃库或正在写入的卷。

```bash
bash logs.sh
bash stop.sh
```

Docker Compose 镜像由发布工作流固定到包含 amd64 和 arm64 的 GHCR 索引摘要；仅正式 Release 包可部署。构建验证上传的候选包携带无法部署的镜像占位符，用于检查文件结构，不是可安装发行版。两个包的 `BUILD-MANIFEST` 分别记录目标平台，但可引用同一索引摘要。普通 `/health` 可以在没有运行设备时显示 `DOWN`，启动就绪应查看 `/collector/actuator/health/readiness` 与网页入口；设备仍需手动 START。TDengine 默认关闭。

部署出错时不要清理 `data/`、Redis 卷或安装保护目录。需要修改运维配置时停止容器、备份文件并确保权限维持 0600；更换账号前先规划数据库目录所有权，不要递归 chown 旧数据。ARM64 GitHub Runner 验收与甲骨文真实服务器、现场工业协议验收分别记录；未经明确授权不得连接或部署真实服务器。此包不代表商业发布批准、硬件全面认证或 Redis 构件再分发许可。

## 升级前：核实安装与发行来源

`maintain` 是本机命令行向导，不接收网页命令。需要系统 Python 3.10+（含 sqlite3、JSON 函数、Linux OFD 锁）、`/usr/bin/docker`、系统 Compose 插件及已授权的本机默认套接字。**从可信的新正式包运行，不从新目录部署**。原目录始终作为 Compose 工作目录，沿用首次安装的项目名、数据、日志、令牌、端口和 Redis 卷。新目录和证据目录均独立保留。继续升级时，同时提供 `--previous` 和 `--previous-pin` 指定当前程序包，不把原目录 VERSION 当运行版本。

1. 交付人核对标签、同提交 CI、正式附件和两种原生平台验收；先核对压缩包，再从独立核验的原件取得各 `SHA256SUMS` 文件本身的 SHA-256，不能临时对待验副本自签。`BUILD-MANIFEST` 记录 P45 证据与结构版本，不是发行签名。目标必须为更高正式版本、结构 V003，候选占位符不可用。早期 V001 只按标签对应提交与确切包布局识别：0.1.0（仅 amd64）、0.1.1 不带许可文件，0.1.2、0.1.3 带许可文件但没有 P45 证据。此项仅为旧包识别，不能代替外部来源核实。V002、V003 必须明确携带匹配的 P45 证据。标签、内部版本、结构有歧义时停止。
2. 经授权预置原版、目标和 Redis 的固定镜像，不由向导联网拉取。证据目录放 `previous.index`、`target.index`（各自 GHCR 双架构原始索引）、`previous.child`、`target.child`（对应本机的原始镜像清单），每份不超过 1 MiB，不重排 JSON 或追加换行。仅旧 0.1.0 的单清单直接核对 `previous.child`。校验链为发行清单 → 索引 → 原生子清单 → 本地配置摘要及 OCI 来源标签；回退镜像须留存。
3. 只支持原发行模板生成的配置、原 `.env` 三项和单独项目网络。路径均用规范绝对路径，目录归当前非 root 账号，祖先不得由其他普通账号写入；禁止软链、文件硬链及共享写目录。数据、日志、证据和备份目录 0700，敏感文件 0600。另行核对 Docker 存储、容器层和 Redis 卷所在分区的空间及 inode，不以本地数据库分区的余量代替。

`INSTALL` 是首次安装目录，`TARGET` 是新正式包目录（均指解包后的 `WangbinCollector`），`PROOF` 是独立证据目录。`INSTALL_PIN` 和 `TARGET_PIN` 分别是上述清单文件的可信摘要，不是压缩包摘要。**运行前**先对照可信原件核验向导本身和两包成员；不能依赖已启动的脚本证明自身可信。以下 Bash 示例只展示查看和预览；所有动作都用同一组基础参数，不填令牌。

```bash
wizard=(python3 -I -B "$TARGET/maintain" --install "$INSTALL" --install-pin "$INSTALL_PIN" --target-pin "$TARGET_PIN" --proof "$PROOF")
# 若当前程序不是首装版本，取消下一行注释，提供升级前实际程序对应的独立正式包和清单摘要：
# wizard+=(--previous "$PREVIOUS" --previous-pin "$PREVIOUS_PIN")
"${wizard[@]}" status
```

`status` 只核对发行来源、配置和运行身份，不代表已停写或可以回退。未通过时不要停机。版本每段至多 9 位、无前导零。旧镜像 0.1.0 仅在固定摘要直接对应原生单清单时适用；若实际是索引，不得把子清单摘要改填进发行清单。自定义配置、目录或端口与实际绑定不一致时须另行评审，不能改写原件来通过预检。

## 停写、备份与升级

- 停写前记录设备与稳定点位、修订、启停意图、最后采样、积压和下游确认状态。安排独占窗口，隔离写请求，禁止并行部署、外部写入或自动拉起；只在另获授权后由运维按已核实的完整容器 ID 优雅停止 app，保持同一 Redis 健康运行。**不要用 `stop.sh` 代替这一步**。再次用 `status` 核对同一 app 为 `exited`、同一 Redis 为 `healthy`；另外核实退出码 0 或 143、非 OOM、无引擎错误及排空结果。若异常退出、数据库缺失或附属文件残留，保留证据，单独处理，不删除 WAL/SHM、清理保护目录或创建空库。
- `"${wizard[@]}" backup` 预览。核实范围与敏感配置备份授权后才可在相同命令追加 `--confirm "$SCOPE"`。使用停写锁和 SQLite Backup API，核对结构、安装归属、外键、完整性与配置内容，重开隔离副本。`SCHEMA-SHA256` 由打包时的迁移资源生成，仅包含指纹。容量为单库 512 MiB、最多 12 位（中断也占位）；预留三倍库空间加 64 MiB、至少 32 个空闲 inode。备份存于原目录 `.maintenance/<编号>/`，不在容器绑定目录内；单独保管返回的 `编号:回执摘要`，禁止上传数据库或敏感配置。此备份不是异地容灾。
- `"${wizard[@]}" verify --snapshot "$SNAPSHOT"` 复核 `receipt.json`、`configuration.db` 与 `rehearsal/collector.db`。`"${wizard[@]}" upgrade --snapshot "$SNAPSHOT"` 预览切换；停写后源文件、容器、挂载、卷或配置变化均须重新评审。预览通过不等于获得批准。
- `upgrade`、`restore`、`recover`、`rollback`、`resume-rollback`、`start` 均要求同样的 `--snapshot`，各自先预览，取得**该动作**的范围摘要，审批完备后才可对相同命令追加 `--confirm "$SCOPE" --approval "$APPROVAL_SHA256"`。缺任一前置证明均不能执行。`upgrade` 只重建 app，不构建、不拉取、不改 Redis；SQLite 顺序迁移由应用负责。自备份创建 `.maintenance/` 起，即使中断、尚无 `.managed`，本版 `deploy.sh`、`stop.sh` 也会拒绝操作。旧发行脚本不识别此保护，必须由运维禁用其调用，禁止直接执行旧 Compose 或再次首装。

### 独立审批材料（没有证据则停止）

审批人核对 P14 修订历史与新增写入、P22 一致快照与演练、P43 排空与未完成任务处置、P45 正式来源与退回构件，以及 `linux-amd64`、`linux-arm64` 各自原生结果。按这六个标识分别提供 `<标识>.evidence`（脱敏原始依据，非空、至多 16 MiB）和 `<标识>.json`（固定字段 `gate` 为标识、`scope` 为范围摘要、`result` 仅接受真实通过的 `PASS`、`evidence` 为对应依据 SHA-256）。不能用手写成功值代替未完成的 P14/P43 或现场验收。

`approval.json` 只含 `action`、`scope`、`uid`（执行账号整数）、`expires`（未来 24 小时内的 Unix 秒整数）、`gates`（六个标识到各 JSON 原始文件 SHA-256 的映射）。所有 JSON 为 UTF-8、无重复键，摘要均为小写十六进制；审批和门禁文件均为 0600。独立审批方另行在 `/etc/wangbin-collector/maintenance/<范围摘要>.sha256` 登记 `approval.json` 的 SHA-256 加一个 LF，文件及祖先属 root，组及其他用户不可写，执行账号可读。向导不提权、不签发批准、不推断证据业务真实性。

## 失败处置、回退与重新接入

| 情况 | 操作与边界 |
|---|---|
| 预检拒绝或未提交 | 保留原容器、原库和回执，核对原因。已有有效备份且原容器和结构相容时，预览 `start --snapshot "$SNAPSHOT"`，另行审批后仅启动原 app。备份中断、没有有效回执时不能用 `start`，交运维独立处置，不删除维护目录。 |
| 已写 `.intent` 但缺失 `.result`，或启动失败 | 先用 `status` 与独立只读证据核对容器、运行版本、库结构和迁移是否已提交。意图不证明已执行，禁止盲重试、重置令牌或自动回退。 |
| 升级重建失败且 app 缺失 | 仅在向导已登记本次 `RECREATE_FAILED_APP_MISSING` 时，按下文单独审批 `rollback` 创建上版 app。不可用 `start`、`deploy.sh` 或重新升级替代。 |
| 回退已核验创建上版 app，但未提交启动 | 仅有同一回退的 `.created` 且无 `.start` 或其它未决动作时，才可按原 ID 单独审批 `resume-rollback`。不能重新创建或认领任意同镜像容器。 |
| 仅程序回退 | 重新停写后预览 `rollback`，仅允许从本次目标换回已固定的上版应用。结构相容时保留当前配置及新增写入，绝不逆向迁移。 |
| 已提交跨结构迁移 | 旧程序不能直接打开新库。`restore` 比对原库身份、修订、内容和管理表变化，有新增写入或无法证明安全时拒绝。只建立一次 `isolated/collector.db` 并重开核对，**不替换现役库**。需要切换时按下文独立审批 `recover`，切换后再独立审批 `rollback`。 |
| Redis、历史、云任务 | 分开核对 Redis 持久卷与 Stream、历史库和待补写、Outbox、业务 ACK 与影子提交。向导不备份或恢复这些资源，不删键、不自动重放。配置备份也不含外部凭据、证书及日志，须由各自责任人另行保管。 |

结果 `READY_WEB_JAR_ONLY` 仅代表容器身份、JAR、就绪与网页检查，旧版缺 Web 摘要时只核对入口可读。请用原地址重新连接 Web/Electron，重新鉴权。新版在诊断页「服务端随包版本」对照网页入口与交付清单；在线配置备份不是向导所需的离线备份。核对设备配置、点位顺序、修订和运行清单；只对另行批准的设备手动 START，复核新鲜值、质量及时间推进。不得从连通性推断现场采集或业务 ACK 成功。

新版启停权 `DEVICE_CONTROL` 不再授予写入或命令执行权 `DEVICE_WRITE`。回退到旧授权模型前先隔离设备控制入口并复核原令牌权限；旧版可能重新合并两种权限。不能确认权限兼容时禁止重接控制端。

### 升级重建失败，仅剩原 Redis

1. 保持独占停写，独立确认没有在途操作。只有 `upgrade` 的 Compose 重建明确返回失败，且复查仅剩同一健康 Redis、原卷和原网络，向导才会在原备份位写入 `<升级范围>.failed`。只有 `.intent`、超时、中断、查询失败或旧现场无失败回执时，保留现场另行处理，不补造回执。
2. 沿用本次版本对、发行摘要和原备份，依次查看 `status` 和 `verify --snapshot "$SNAPSHOT"`。目标镜像已从本机清除时，仍必须核对它的离线索引、子清单及原备份记录；Docker 查询失败不能当作缺失，上版镜像仍须在本机完整验证，不自动拉取镜像。`missing` 不代表已确认归属。保留原升级审批锚点、`.managed`、升级意图和失败回执；有其他动作、结果、同名容器、配置漂移、库已替换或有新写入时停止。
3. 用 `"${wizard[@]}" rollback --snapshot "$SNAPSHOT"` 预览，核对原 app ID、升级范围和未变的停写原库。按新范围取得六项证明和独立回退审批后才可确认。先只创建并核验上版 app，落盘 `<回退范围>.created`，随后写入 `<回退范围>.start` 才按 ID 提交一次启动。不交换数据库、不改 Redis。再核对结果回执并按上文重新接入；未获确认时不重复提交。
4. 若仅完成核验创建且没有 `.start`，独立登记原 `.created` 的 SHA-256，用 `"${wizard[@]}" resume-rollback --snapshot "$SNAPSHOT" --created-receipt "$CREATED_RECEIPT"` 预览。再次核对原备份、回退审批锚点、原库、Redis 和未启动的完整容器 ID，按新的范围重新审批。无 `.created`、已写 `.start`（即使未确认提交）、已有其他动作或身份漂移时只读核对，禁止普通 `start`、继续创建或重试。

### 离线恢复：三个动作不得合并授权

仅适用于本向导已提交同槽升级意图、V001/V002 已迁到 V003、目标 app 已正常退出且持续停写的现场。先独立排除新写入及任何自动拉起；不得靠删除审计、删除附属文件或放宽目录权限消除阻断。已有本次动作意图或结果回执时禁止重复提交。需本机 libc 和文件系统支持同卷原子交换，预览只能核对接口，不能证明文件系统可用。以下为分别预览的命令，不能连续执行代替审批。

1. `"${wizard[@]}" restore --snapshot "$SNAPSHOT"`：批准执行后，另存隔离恢复结果的 SHA-256 为 `ISOLATED_RESULT`。不要移动、编辑或打开隔离副本。
2. `"${wizard[@]}" recover --snapshot "$SNAPSHOT" --isolated-result "$ISOLATED_RESULT"`：使用新范围、新的六项证据及单独审批。只有相同现场、同卷、两库均可独占且无附属文件时才可用 `renameat2(RENAME_EXCHANGE)` 原子交换，不能降级成覆盖、删除或分步改名。原配置路径改为核验过的升级前备份副本，**迁移后库保留在该槽 `isolated/collector.db`**。`configuration.db`、`rehearsal/collector.db` 及保护目录不动。交换不会启动程序。中断或缺 `CONFIGURATION_EXCHANGED` 结果、`exchange.json` 时，不能根据路径推断库版本；保持停写，独立核对两侧身份和摘要，不重试。
3. `"${wizard[@]}" rollback --snapshot "$SNAPSHOT"`：重新确认原程序、恢复后的旧结构、迁移后保留库和回执，再申请程序回退。未迁移的原库可直接按程序回退流程审批。任一步出现新写入或身份不符时保留两侧，由运维另作迁移和对账评审。

### 交付人核对记录（逐平台分别填写）

`linux-amd64`、`linux-arm64` 分别留存原生证据。两包应使用同一源码、JAR 和镜像索引，原生子清单分别核对。打包时能加载向导帮助、普通 CI 成功或首装通过，均不能代替独立副本的升级与回退验收。

- 交付人、复核人、审批编号、UTC 窗口、主机及原生架构：____
- 标签、源码 SHA、附件及清单摘要、原版和目标 JAR、索引与原生子清单摘要：____
- 原项目、app/Redis 身份、挂载及卷、数据库版本与修订、空间余量、停写依据、备份编号及回执摘要：____
- 各门禁依据、动作范围与意图/结果回执、失败及保留数据、重连和手动恢复记录、未验收事项：____
- 本平台独立副本结果及证据位置：首装____、升级____、重启____、程序回退____、缺库拒绝____、升级后新增配置或审计时拒绝恢复且原数据保留____
