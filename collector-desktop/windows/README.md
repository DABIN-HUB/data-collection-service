# Windows x64 候选构建和安装维护（P26）

**用途：隔离环境中的未签名候选，不是正式发行。** 默认只安装 Electron 客户端。可选本地后端分为普通用户申请、运维独立批准的离线程序安装、另行批准的服务维护。向导不提权，不启动程序，不创建或替换 Windows 服务，不读写业务数据。没有可信 WinSW 构件及授权材料时，服务维护仍为 `BLOCKED`。

## 构建与追溯

仅经批准后，由维护者在 `master` 手动选择 `.github/workflows/windows-candidate.yml`，填写与本次运行一致的完整提交 SHA。没有 push、PR、标签或定时触发。来源作业仅有 `actions: read`，要求本仓库同提交最近一次 `master` push 普通 CI 已成功，编号和尝试次数记在 `payload.json` 的 `run.ci`。候选作业仅有 `contents: read`，不持久化检出凭据；候选只上传 Actions Artifact，保留 7 天。不要把运行权限、仓库可见范围或临时 Artifact 当成再分发许可。正式签名、发布、安装与服务操作各需独立批准。

1. 使用原生 Windows x64 干净检出；先查目标生成目录不存在。必须包含 P45 的 `collector-desktop/scripts/record-build-origin.mjs`、`.github/record-candidate.py` 及原有 `.github/verify-web-jar.py`、ASAR 审计脚本、依赖锁和许可文件。不能把本地未提交版本当作远端源码。
2. 手动选择 `variant`，若要重新执行须重跑整个工作流，不能复用旧尝试的普通 CI 核对结果。两种候选均保留配置秘密扫描、锁定依赖安装、类型检查、脚本编码与语法检查。`desktop-only`（默认）仅 `build:renderer` 和 `build:electron`，本作业不要求 Java、Maven、Python 或现成 JAR，不同步 Web。`with-backend` 执行一次 `build:web` 再 `build:electron`，用 Java 17 构建唯一 Boot JAR，跳过测试编译和运行。两者都要求同提交普通 CI 成功；后端构建失败不得降级为纯桌面成功。
3. 专用入口 `npm --prefix collector-desktop run candidate:windows` 复用原 `package.json` 的 `build` 配置，先产出 `win-unpacked`，校验 ASAR 中 main、CJS preload 和全部 renderer 字节，再以这个目录作为 `prepackaged` 输入交给 `windows/candidate.nsi`。含后端时另核对 JAR 入口、同一份 Web 资源、迁移与 P45 外置清单。两步均不发布。原 `pack`、`dist` 不能替代本路径。
4. 取同一运行的 `windows-x64-candidate-<variant>-<SHA>-<run_id>-<attempt>`。对应 `collector-desktop/release/windows-candidate/delivery/`，包括 `client/` 目录包、`collector-<桌面版本>-<提交前12位>-x64-<variant>-candidate.exe`、说明及许可、`payload.json` 和 `candidate.json`。只有 `with-backend` 增加独立 `collector.jar`、`Install-Backend.ps1` 和向导内的本地申请选项。桌面版本不等于 Maven 内部版本或 Linux 标签。

**运行前先验来源。** 从可信工作流记录独立核对仓库、提交、类型、运行编号、清单及安装器 SHA-256；不能只相信与 EXE 一起收到的 JSON。用 `Get-FileHash -Algorithm SHA256 -LiteralPath <文件>` 核对字节。`candidate.json` 含最终安装器、客户端 EXE、ASAR 和 `payload.json` 等摘要，以及构建环境和资源；`artifacts` 以文件名为键。`payload.json` 逐文件列出客户端、许可和可选 JAR 的安装相对路径及摘要，另记打包脚本与工具身份。含后端时另记 JAR 摘要及迁移版本，独立 JAR 在申请槽中对应 `server/collector.jar`；纯桌面的 `server`、`jarSha256` 和 `schema` 均为 `null`。安装器不包含自身的最终摘要。任何缺失、不一致、来源不明或无分发授权均停止。

## 安装、升级和恢复

只在已获授权的隔离环境，以普通用户交互打开核验过的安装器。需要 Windows x64、系统 64 位 Windows PowerShell 5.1、允许该脚本的执行策略、私有同卷临时目录和足够的解压空间。禁止管理员运行、静默模式、执行策略绕过或以任意目录覆盖目标。目录固定为 `%LOCALAPPDATA%\Programs\WangbinCollector-Candidates\<payload.json SHA-256 前20位>\A`，也可选择同级 `B`。目录名只是定位符，维护操作仍核对完整摘要。

| 操作 | 实际效果 |
|---|---|
| 仅安装客户端（默认） | 解出 `client/` 和许可文件；不要求本地 Java 或 Redis。不会自动运行。另获启动许可后从 `client\数据采集工作台.exe` 进入，使用原连接设置确认服务地址和上下文，令牌仍由 Electron Main 管理。不要在带有现役 Electron 用户资料的账号上试运行。 |
| 客户端与本地后端安装申请 | 核对下节输入，交付相同客户端、`server\collector.jar` 和 `server\backend-request.txt`。申请绑定候选、槽位、用户 SID、批准单摘要、探测方式及 JAR 摘要。普通用户可改写申请，不能将它当授权或把该槽的代码交给特权进程。 |
| 恢复前只读核对 | 用原安装器选中原位置，核对当前用户 SID、安装模式、完整清单、文件摘要、目录与权限。不能以此认定备份可恢复或服务已就绪。 |
| 仅卸载用户槽 | 先正常退出该客户端，再用**同一安装器**选择相应位置并二次确认。完整核验且文件可独占打开后，先将该槽同卷改名为 `A.removing` 或 `B.removing`，再次核验，逐项删除程序，最后删除清单和归属记录并逐层移除空目录。中断后不复用或续删该槽，改用另一空槽恢复。不提供删用户资料选项，不使用系统级卸载注册表。 |
| 卸载并另存后端移除申请 | 仅本地申请槽可选。先在槽位同级独占写 `remove-A.txt` 或 `remove-B.txt`，内容为 `REMOVE_OFFLINE\|` 加原始申请，再移除用户槽。普通卸载不会产生此申请。中途失败先核查现场，不能将文件存在当成卸载成功或运维授权。 |

客户端升级只允许并排安装新候选；保留旧目录，不自动切换。新槽已存在、缺件、多件、修改、归属不明、其他主体可写、路径重解析或占用时拒绝覆盖或强删。失败时记录选项、位置、清单摘要与首个错误；发生部分移除时保留现场待人工核对，不反复重试。需要恢复程序时，先用旧候选安装器核对旧槽；无法核对时从可信原件向另一个空槽重新安装，原槽不动。新旧程序共用原 Electron 用户资料，切换前须另核实资料兼容性和备份，不允许同时运行来验证隔离。

程序回退不等于配置恢复。服务升级、停写、一致性备份、旧程序与结构兼容、切换、重启及恢复需要独立 P25 审核；有新写入时禁止自动恢复覆盖。禁止用旧 JAR 直接打开升级后的 SQLite。安装与卸载不触及 `%ProgramData%\WangbinCollector\data\collector.db`、安装保护目录、WAL/SHM、Redis 持久化、日志、Electron `userData` 或凭据。

## 可选本地后端的受控输入（仅 `with-backend`）

由运维在独立授权下预置 **64 位 Program Files** 下的 `WangbinCollector\Java17\`（非用户可写）。向导不下载、不捆绑、不执行 Java。运维从独立可信渠道提供该目录 `approval.json` 原始字节的 64 位十六进制 SHA-256；只在本地后端选项输入此摘要。不要把密码、令牌或命令写入批准单。批准单为 UTF-8 JSON 对象，最多 16 KiB，字段如下：

| 字段 | 约束 |
|---|---|
| `format`、`payloadSha256` | 数字 `1`、本次 `payload.json` 完整小写 SHA-256；每一新候选重新批准。 |
| `sourceId`、`approvalId` | 可查回来源、许可与运维审批原件的非敏感编号，各 1～100 个英文字母、数字、点、下划线或连字符。 |
| `releaseSha256`、`javaSha256`、`jvmSha256`、`modulesSha256`、`licenseSha256` | 分别为 `release`、`bin\java.exe`、`bin\server\jvm.dll`、`lib\modules`、`LICENSE.txt` 的真实 SHA-256。后者为本发行物批准的许可证据。不能从未验证现场反向生成可信摘要。 |
| `redisAddress`、`redisPort` | 已授权的单个外接 Redis 规范 IPv4 字符串和 1～65535 整数端口。若存在本产品 Redis 服务注册或无法排除冲突，停止申请。 |
| `redisProbe`（可选） | 缺省或 `TCP_ONLY` 仅连接 TCP。仅明确批准明文 `PING` 时发送一次固定、无凭据的 PING 并要求 `+PONG`；共用 3 秒预算，失败不降级。不执行 AUTH、写入或生命周期命令。 |

批准单只允许表列字段，键不能重复或转义，文件摘要均为小写十六进制。需满足 Java 17 Windows x64 发行标识和两个 PE 架构检查，本机 9090 无监听。TCP 可达或 PONG 不证明 Redis 身份、鉴权或业务就绪；空闲端口也不证明没有服务。以上校验不是对 Java 完整依赖树的安全认证。批准单及批准依据由运维留存，不作为服务激活令牌。

向导显示子进程错误码：`11` 身份、平台或清单；`12` 批准单、Java 或许可；`13` 端口或外接连接；`14` 路径、权限、成员、归属或落盘；`15` 卸载占用或移除失败。其余非零值或无法启动子进程先查系统策略与环境，禁止关闭安全策略重试。向导失败统一返回非零。

向导只有收到与动作、位置和清单一致的成功回执且进程退出码为零才确认完成。链接、未登记的数据流或文件均阻断；不要删除安全标记或用户文件来通过检查。卸载不删除运维离线程序，亦不撤销已交出的申请，须单独通知运维核对处置。

## 运维离线安装（仅 `with-backend` 的独立入口）

1. 单独获得本次管理员操作授权。由运维从可信工作流核对 `candidate.json` 外部摘要，再核对 `artifacts` 中各文件，**执行之前**核对 `Install-Backend.ps1` 原件。仅使用固定本机 NTFS 卷、系统受控的 `%ProgramFiles%\WangbinCollector\BackendInbox`，目录及文件不得由普通用户写入。不得就地运行下载件、从用户槽导入可执行文件、链接目录或绕过系统策略。
2. 收件目录预置同一交付件的 `Install-Backend.ps1`、`candidate.json`、`payload.json`、`collector.jar`、`LICENSE`、`THIRD-PARTY-NOTICES.md`。另由运维独立核实申请人、审批、外部服务及运行库，接收核过原始字节的 `backend-request.txt`（最多 512 字节）。申请不是系统可信回执，也不是 Redis 实例身份依据。
3. `offline.json` 为独立审批人签发的 UTF-8 扁平 JSON（最多 16 KiB）。首装仅含 `action`（`INSTALL_OFFLINE`）、`operatorSid`（本次管理员 SID）、`machine`（本机名）、`expires`（未来 24 小时内的 Unix 秒整数）、`payloadSha256`、`candidateSha256`、`requestSha256`（分别绑定上述两个清单和申请原件）。摘要均为完整小写 SHA-256，不传令牌、口令或命令。审批单原件摘要由独立可信渠道提供，不能从待验目录自签。
4. 在已授权的 64 位 Windows PowerShell 5.1 中，从收件目录以 `-NoProfile -NonInteractive -File .\Install-Backend.ps1 -ApprovalSha256 <独立审批单摘要>` 预览。确认所有前置条件后，另行获批才能追加 `-ConfirmPayload <payload.json 完整摘要>`。`INSTALL_OFFLINE` 不请求提权、不联网、不操作服务。它只新建同级 `Backend-<完整摘要>.pending`，逐项复核后改名为 `Backend-<完整摘要>` 并读回，不覆盖或切换旧版。预览成功不会落盘，不能当成安装成功。
5. 错误码 `21` 身份或授权、`22` 来源或材料、`23` 冲突或确认、`24` 落盘或读回未确认。中断时保留两侧及回执，禁止自动重试、覆盖或启动。向导不能删除该目录；离线程序移除、服务切换和数据恢复需另行核实归属和审批。

**离线中断处置：** 首装在受控目录以 `ownership.txt` 绑定候选、首装批准单、外置清单和申请的摘要。先独立审计中断现场。核对或恢复均须新签 `offline.json`，保留原件和申请的绑定，额外提供 `originalApprovalSha256`（首装批准单原始字节的 SHA-256），并使用新批准单摘要调用同一入口：

- `VERIFY_OFFLINE` 仅核对唯一已落盘的 `Backend-<完整摘要>`，不得传 `-ConfirmPayload`。适用于改名后未收到成功回执。
- `RESUME_OFFLINE` 仅接受唯一且已完整写入的 `.pending`，先预览，再独立确认 `-ConfirmPayload`。重新核对权限、归属、全部文件和依赖，冲突检查通过后只改名并读回，不补写缺件、不覆盖目标。
- 旧版无归属记录、缺件、多件、两侧并存、权限或任一摘要不匹配均停止，交运维复核，不能代替服务恢复或数据库恢复。

## 独立批准的维护入口

所有动作沿用上述受控收件目录、原始交付件、原申请和当前目标版本的 Java 批准单。每个动作都须新签 `offline.json`，使用首装字段，改 `action` 并增加 `originalApprovalSha256` 绑定**目标版本**首装原件，按下文追加字段。附加批准文件与批准单同为严格扁平 UTF-8 JSON、最多 16 KiB。文件摘要均为完整小写 SHA-256。先仅传 `-ApprovalSha256` 预览；服务变更和程序移除须同时追加 `-ConfirmPayload <目标摘要> -ConfirmAction <本次动作>`。单机互斥，写操作用 `Used-<审批单摘要>` 独占认领这次授权，失败不重用。不得以操作人自行计算的现场摘要代替独立审批。

**移除离线程序（不依赖 WinSW）：** 确认对应客户端已完成卸载，运维核对用户、槽位和移除意图，将交接文件原字节放到收件目录 `backend-removal.txt`。`REMOVE_OFFLINE` 追加 `removalSha256` 绑定该文件，与原始申请逐项匹配。只有后端服务和宿主均不存在、无关联进程、9090 空闲且程序属主、成员、摘要及独占打开全部通过，才同卷改名 `.removing` 后逐文件移除该版程序。不删除 Java、授权材料、备份、配置或业务目录；不自动清理中断现场。

### 服务能力与外部材料

- `desktop-only` 和未填 `service_policy_sha256` 的 `with-backend` 均为 `serviceActivation=BLOCKED`，不交付服务脚本。仅 `with-backend` 显式输入并匹配审核方预置的仓库变量 `WINDOWS_BACKEND_POLICY_SHA256` 才生成 `APPROVAL_REQUIRED`，将策略摘要记入 `payload.json`，将 `Backend-Service.ps1` 纳入来源与交付摘要。指定不匹配则构建失败，不降级。该变量由独立审核方维护，不能随手动构建自批。CI 不接收运行时秘密，不打包 WinSW，不操作 SCM。
- `APPROVAL_REQUIRED` 不是可运行证明。服务动作必须将可信原件 `Backend-Service.ps1` 一并放入收件目录，使用经独立核对的 `Install-Backend.ps1` 导入，禁止直接运行辅助文件。`offline.json` 增加 `policySha256`（须等于随包策略摘要）、`configSha256`（本机受限配置摘要）；除注册外还须 `activeXmlSha256`（已核实活动宿主 XML 完整摘要）。
- `%ProgramFiles%\WangbinCollector\WinSW` 只放 `service-policy.json`、`WinSW.exe`、`LICENSE.txt`、`NOTICE.txt`、`authorization.txt`。策略原件含 `format` 数字 1、`version` 字符串 `2.12.0`、`use` 为 `APPROVED_BACKEND_SERVICE`、`sourceId`、`approvalId` 及 `winSwSha256`、`licenseSha256`、`noticeSha256`、`authorizationSha256` 分别绑定该 Windows x64 包装器和真实许可、通知、本用途授权原件。独立审核须涵盖准确来源、版本、运行依赖及分发范围。无合法材料不得填占位文件，不继承历史原型授权。
- 同一策略的 `javaLicenseSha256` 须匹配 Java 批准单。`javaTreeSha256` 为 Java17 全部文件（只排除根下 `approval.json`）按相对路径 Ordinal 排序，逐行 `路径<TAB>小写 SHA-256<LF>` 拼接的 UTF-8 无 BOM 字节摘要，路径用 `/`。受控代码只允许系统、管理员或 TrustedInstaller 写入，服务只需读取和执行。禁止从用户槽或 PATH 取运行库、包装器或 JAR。
- 运维须单独批准并预置同卷 `%ProgramData%\WangbinCollector-Backend`、其下 `backend.properties`、`work`、`logs`，均为受保护独立 DACL，所有者 SYSTEM 或 Administrators。只允许这两者完全控制和 `NT SERVICE\WangbinCollector-Backend` 对根目录读取执行、配置只读、工作和日志目录修改。仅工作和日志目录三条 ACE 向文件和子目录继承。拒绝链接、额外主体和权限漂移，不自动放宽。首次仅准备空的工作与日志目录；不预建 `work\sqlite` 和安装守卫。保留数据再次接入须先独立确认归属、兼容和备份，不能把已有目录当空安装。
- 受限配置由运维审查并提供 `prod` 所需的独立运维令牌、Redis 和数据源凭据以及部署参数。不得包含改向外部配置源、替换已批 Redis 端点或另开管理监听的覆盖项；同时核对主机环境。固定回环 `127.0.0.1:9090/collector`、已批准的外接 Redis、`work\sqlite\collector.db`。安装器不管理 Redis；获准启动的应用会按业务配置使用 Redis，不等同于安装前无凭据探测。

### 服务操作顺序

1. `REGISTER_SERVICE` 只接受无冲突现场，向固定 `BackendHost` 部署核过的包装器和生成的 XML，注册手动启动的 `WangbinCollector-Backend`，仅虚拟服务账号运行，无外接服务依赖。核对注册完整命令、账号、SID、服务 DACL、启停方式及归属。注册不启动。保存回执中的 `activeXmlSha256`，另核对原件。`VERIFY_SERVICE` 只读，不接受写确认。
2. `START_SERVICE` 只从已核实的停止状态启动；在有界等待内核对宿主和 Java 身份、父子关系、创建时间、命令、监听 PID 及回环 readiness，失败不自动强停、换版或还原数据库。`STOP_SERVICE` 即使服务未监听，也仅在 SCM、宿主及 Java 身份可证明、监听查询成功且没有冲突时才可提交；只向本服务发送一次停止请求，读回服务状态、原进程退出和端口释放。不按 PID 强停；缺少 Java 子进程或归属不明时交由运维核对。重启需要分开授权的停止与启动。不得把进程退出当成停写备份或业务验收。
3. 升级先用旧版材料停服，按 P25 核对停写和一致性备份，再用新版向导申请、并排 `INSTALL_OFFLINE`。切换使用**目标版**整套收件材料与 Java 批准单，`UPGRADE_SERVICE` 或 `ROLLBACK_SERVICE` 另带 `transitionSha256` 绑定收件目录 `transition.json`。字段为 `action`、`fromPayload`、`toPayload`、`activeXmlSha256`、`backupSha256`、`writeState=FROZEN_NO_NEW_WRITES`、`compatibility=SAME_SCHEMA_APPROVED`。停写、备份可用性和无新写入是独立审核事实，脚本不会打开业务库推断。须同策略、端点、配置、结构和逐项迁移摘要；回退仅指向直接前版。跨结构、环境变化或存在新写入时不得出票。
4. 切换只原子替换已停止服务的 XML，保留 `Previous-<审批单摘要>.xml` 和两个程序版本，读回成功仍保持停止。另签 `START_SERVICE`。若切换或启动失败，先只读核对实际 XML、进程和两版程序；不能假设旧版仍活动。仅在重新确认无新写入且相容后申请程序回退，绝不自动恢复、覆盖或删除数据。只有活动版 JAR 仍归属明确、可完整读取却摘要不符时，才可在 `ROLLBACK_SERVICE` 的 `transition.json` 额外写入经独立核对批准的 `damagedActiveJarSha256`。活动版缺件、访问失败、仍在运行或前版不完整均不允许切换。目标前版候选必须自身包含并固定支持该字段的维护入口，不得覆盖旧候选脚本或修改旧清单。
5. 服务卸载依次单独授权 `STOP_SERVICE`（已停则跳过）、`UNINSTALL_SERVICE`。注销后核对服务缺席才移除已验证宿主。若还需删除对应离线程序，另走上面的 `REMOVE_OFFLINE`。缺少可信 WinSW 材料不能跳过任一服务门禁，也不能绕过服务直接删程序。错误码 `25` 服务材料或数据权限、`26` 服务身份或切换前置、`27` 服务变更或读回未确认、`28` 离线移除未确认。任何中断保留现场并另行审核。

## 外部限制与待验收项

- 本候选不包含 Java 运行库、WinSW、Redis 原生发行包或 TDengine。源码中的条件入口不代表上述原件、许可、权限或实际运行已获确认。历史 `tools/windows-service-prototype` 不是正式 Java 安装入口。
- 托管 Redis 仍由 `tools/windows-service-management` 独占管理，仅限归属已证明的 `WangbinCollector-Redis`。另需获批的完整 Redis Windows x64 MSYS2 ZIP、WinSW、各自来源、版本、SHA-256、依赖和许可证据，及当前主机 SCM、账号、Service SID、ACL、marker、进程树和监听 PID 核对。本向导不调用其生命周期命令，不接管外部服务。
- 自有代码许可与第三方再分发授权分开审核；保留 `LICENSE`、`THIRD-PARTY-NOTICES.md` 及 Electron 自带声明。发布前按实际 JAR、ASAR 和原生成员逐项核对许可与通知，不能以锁文件、哈希或历史服务验收代替。
- P26.V 待独立记录：目录包、NSIS 编译和安装、桌面启动及凭据边界、真实 SCM、升级、重启、程序回退、恢复、保留数据卸载。各项记录同一提交与构件摘要、环境、日期、授权范围、退出码和脱敏证据。未执行项标 `NOT_TESTED`，缺少授权或输入标 `BLOCKED`。不因构建成功声明正式交付。
