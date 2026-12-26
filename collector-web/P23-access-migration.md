# P23 运维权限迁移与调用契约

## 交给值班人员：先对人，再对服务和目标

1. 参照[现场手册第 1 节](../collector-desktop/FIELD-GUIDE.md)确认服务归属、基址、证书、客户端和后端版本。工作台是令牌连接，不是用户名密码注册。把 Windows 安装用户、管理员、服务虚拟账号、Linux 执行账号、工作台操作者、签名调用方分开登记，任何一种身份都不能代替另一种批准。
2. 在[现场实施单表](../docs/field-delivery/field-sheet.md)按人或调用方逐行记非秘密标签、站点、渠道编号、所需与实授范围、目标限制、有效窗口、签发人、接收人和撤销责任人。秘密只经批准的渠道单独交接，表中不留值、片段、截图或可还原材料。有效窗口由签发方管理，不能假定令牌到期自动失效。
3. 领用人分别在 Web 和 Electron 的“连接采集服务”页填入核准的服务地址与自己的令牌。共享终端不记住。点“测试连接”会应用输入；登录后在受保护面板“核对权限”，由有权人员比对下文预检的主体、完整范围和目标读取结果。核对不符、权限过宽、预检不支持或仅有旧会话时停止。禁止用真实控制、告警确认或下发命令试权。
4. 换班前核对未完成动作与审计，按原始授权范围复核并导出需留存的脱敏报告，退出并清除记住的凭据。临时调试、控制、恢复授权到期由签发人按变更流程撤回并复核生效；仅退出客户端不会吊销旧令牌。接班人独立重登、重读目标和代次，不继承旧确认或重复提交未知操作。

## 先识别主体，再按职责授权

`collector.auth.ops-tokens` 的实际方向是 **令牌 → 非秘密标签**，不是反向。由受控部署配置注入令牌，不在仓库、业务配置、URL、命令历史或日志中填写。每个独立操作者使用独立标签；相同标签共享授权和审计身份。标签和服务 ID 不能为空、包含控制字符、首尾空白、超过 128 个字符或复用运维令牌。不要把凭据或密钥版本当作标签。生产校验按令牌键校验，不在异常中拼接键。

`collector.auth.ops-scopes` 使用标签为键，值为完整范围列表，不和默认列表合并。已绑定的空列表不授予任何范围；**撤销身份时应移除或轮换令牌**，不要依赖不同配置源对空列表的绑定。未匹配标签沿用 `default-ops-scopes` 的旧范围；默认列表即使误加新范围也不会授出。原随包配置的默认范围宽于查看角色，部署前应显式收紧并逐个迁移原调用方。以下只展示权限段，不含令牌映射，示例标签应替换为受控配置中的真实非秘密标签：

```yaml
collector:
  auth:
    enabled: true
    default-ops-scopes: [VIEW]
    ops-scopes:
      site-viewer: [VIEW]
      site-implementer: [VIEW, CONFIG_MANAGE]
      site-operator: [VIEW, DEVICE_CONTROL, ALARM_ACK]
      site-manager: [VIEW, SECURITY_MANAGE, AUDIT_VIEW]
```

这是查看、实施、运维、管理四种起始模板，不是内置账户或自动继承关系。按工单额外授权：隔离调试 `DEVICE_DEBUG`、实际写/命令 `DEVICE_WRITE`、受控恢复 `CONFIG_RESTORE`、审计读取 `AUDIT_VIEW`。例如仅写入的工作台主体授 `[VIEW, DEVICE_WRITE]`，不授启停。管理角色本身不能写设备、执行恢复、确认告警或操作云端。新范围声明不等于对应业务入口已经上线。

服务调用沿用 `collector.auth.service-clients.<服务标识>.scopes` 与既有 HMAC 签名、时间戳、随机数防重放；指定的密钥版本必须存在。只有签名核验成功的服务才可使用显式新范围。无签名服务头、IP 白名单、IP 降级身份最多获得已配置的旧范围，不得通过这些方式授予新范围。禁用不需要的弱身份入口。运维请求默认仅传 `X-Collector-Token` 请求头；不要混传服务身份头，服务认证优先。Web 和 Electron 共用 renderer，后者由主进程加入凭据；权限快照不落盘。浏览器原有“记住令牌”使用独立的本地存储键，共享终端不要记住，退出时清除。

## 路由与迁移差异

路径相对应用上下文。站点 `access-rules` 继续按方法和 Ant 路径首条匹配，未匹配取 `default-required-scope`（通常 `VIEW`）。配置命中不替代 MVC 实际操作所需权限；原始路径和解码后的目标路径都受检查。对某台设备或某类操作有额外要求时，具体规则放在宽泛规则之前。跨设备批量请求的业务目标校验仍由对应业务入口负责；权限快照不是设备清单或点位授权证明。

| 操作 | 服务端最低范围及旧调用影响 |
|---|---|
| `POST /api/control/device/{deviceId}/point/{pointRef}`、`/points`、`/command`（后两项与第一项共用设备前缀） | `DEVICE_WRITE`。只有旧 `DEVICE_CONTROL`、配置编辑或管理权限一律不能写入或执行命令 |
| `POST /api/device/{deviceId}/start`、`start-local`、`stop`，`POST /api/device/reload`，重置自适应，写/清除影子 desired | 仍为 `DEVICE_CONTROL`，不由 `DEVICE_WRITE` 反向授予 |
| `POST /api/ops/alarms/{alarmId}/acknowledge` | `ALARM_ACK`，旧启停权限不再足够；`POST /api/ops/alarms/acknowledgements/query` 只查询确认状态，需 `VIEW` |
| 配置新旧写路径、校验、同步、导入以及 `GET /api/config/export` | `CONFIG_MANAGE`；逻辑导入导出不等同于物理恢复，也不授权设备写入 |
| `POST /api/ops/network/diagnose` | `SECURITY_MANAGE`；不等同于设备协议调试 |
| `POST /api/edge/telemetry` | `EDGE_INGEST`，不能再依靠兜底 `VIEW`；未专配路径时默认规则还要求 `VIEW` |
| 云端重放、刷新、测试 | `CLOUD_OPERATE`，不包含在管理模板内 |
| 已登记的普通查询 | `VIEW`；原健康检查、静态资源和显式放行的旧 GET 读取语义保留 |

仅对旧随包 `DEVICE_CONTROL` 规则的两种**完整形态**进行兼容迁移：`methods: [POST, PUT, PATCH, DELETE]` 且 `paths: [/api/control/**]` 的 POST 改查 `DEVICE_WRITE`；`methods: [POST]` 且 `paths: [/api/ops/alarms/*/acknowledge]` 的 POST 改查 `ALARM_ACK`。自定义的其它方法排列、路径组合及更严格范围仍叠加，可能要求两个范围。建议外部配置把两条规则明确改为新范围；覆盖 Spring 列表时保留原有其它规则和顺序，不只提供局部片段。若确需同时要求启停权，添加优先匹配的专用目标路径规则，而非复用上述旧模板。

### 实施任务所需的组合权限

以下路径供核对权限和审计，**不是直接执行清单**。工作台先具备 `VIEW`，再按任务叠加所列范围；站点规则可能更严。重启、服务安装、故障演练、数据交换均不由这些范围授权。

| 任务与相对路径 | 在查看基础上核对 | 必须停下的情形 |
|---|---|---|
| 项目分组、模板 `/api/config/catalog/...`；`POST /api/protocols/{protocol}/address-plan`；版本列表、差异及 `POST /api/config/device/{deviceId}/changes/preview`、`commit` | `CONFIG_MANAGE`；版本恢复 `kind=RESTORE` 的预览和提交还需 `CONFIG_RESTORE`；请求同时启动还需 `DEVICE_CONTROL` | 仅读取协议字段不等于有权规划或保存。验收报告与容量观察还依赖目录、目标和配置读取，不能只核主机接口 |
| `POST /api/device-debug/submit`、`progress`、`cancel` | `DEVICE_DEBUG`；编辑草稿另核配置权限，服务端须匹配 `collector.device-debug` 的操作者、独立非独占目标及点表 | 未启用、身份不符、目标忙或未清理时不继续。空授权点表不能试读 |
| 本地创建或更新带 `startAfterSave=true`；`GET /api/device/batch`、`POST /api/device/{deviceId}/batch/{action}` | 前者 `CONFIG_MANAGE` 加 `DEVICE_CONTROL`，后者 `DEVICE_CONTROL`。恢复中心的批量刷新和单台 `POST /api/config/device/{deviceId}/refresh`（`CONFIG_MANAGE`）不是同一入口 | 分开核对保存回读和本代首采；单独的配置权不允许借保存启动 |
| 设备控制前缀下的点、批量、命令预览及 `check`、`cancel`、提交 | `DEVICE_WRITE`；另核站点 `collector.control` 授权、精确目标、修订、代次、单次确认和独立控制许可 | 缺任一条件不发；检查票据或预览不等于执行。超时、撤权或状态不明先查审计与设备，不重发 |
| `POST /api/alarms/maintenance` 维护抑制或撤销 | `ALARM_ACK` **和** `CONFIG_MANAGE`；确认告警仍单独核 `ALARM_ACK` | 缺规则、依据、期限或维护修订不一致则重读。抑制不等于确认或恢复 |
| `GET /api/ops/audit`；`GET /api/ops/diagnostics/{deviceId}/timeline`；同设备前缀下 `POST .../preview`、`.../download` | 审计 `AUDIT_VIEW`；时间线为查看；诊断包预览和下载 `SECURITY_MANAGE` | 非原主体、窗口或摘要变化须重做预览，不能把完整日志交客户 |
| `GET /api/ops/config-archives`、`POST /api/ops/config-archives` 及 `POST` 子路径 `/inspect`、`/rehearse` | `CONFIG_RESTORE`；核暂停写入或仅隔离演练的对应确认 | 不授予下载数据库、指定路径或替换现役库。`ARCHIVE_NOT_CONFIRMED` 回读清单，不重复创建 |
| `GET /api/cloud/results/reconciliation`；`POST /api/cloud/outbox/{messageId}/replay`、`/api/cloud/flush`、`/api/cloud/test` | 前者查看；后三者 `CLOUD_OPERATE`，另核启用状态、目标和重复投递风险 | 只读对账不需要重放。缺业务 ACK 不直接重发 |

## 预检、错误和复用

- `GET /api/ops/access`：无请求体、无主体参数，需 `VIEW` 及站点附加要求。成功 HTTP 200、`Cache-Control: no-store`，标准 `ApiResult.data` 为 `{ actorId: string, scopes: string[] }`。`actorId` 为 `OPS_TOKEN:<标签>`、`SERVICE:<服务标识>` 或 `IP:ip-allowlist`，不返回凭据、密钥版本或来源地址。`scopes` 为去重后按枚举声明顺序排列的有效范围，不是特定目标的最终许可。
- 无有效主体为 HTTP 401 `AUTH_REQUIRED`；缺少范围为 HTTP 403 `PERMISSION_DENIED`，`data.requiredScope` 给出缺少的一项；未登记且无声明的受管操作返回 403，不推断为只读；无效目标路径可返回 400 `INVALID_PATH`。通用过滤器关闭或路径被免过滤时没有已认证主体，受保护操作不会因此放行，即使附带令牌也应先恢复过滤器并移除该豁免。
- 新 MVC 入口使用 `com.wangbin.collector.api.filter.RequireScope` 和 `com.wangbin.collector.api.filter.config.AuthScope`，例如 `@RequireScope(AuthScope.CONFIG_RESTORE)`。类与方法的声明、已有操作下限、站点规则同时生效。非 GET 新操作不要依赖类级 `VIEW`。审计可用 `AuthFilter.currentPrincipal(request)`（未认证为 `null`）或 `@RequestAttribute(AuthFilter.ATTR_PRINCIPAL) AuthFilter.AuthPrincipal principal`，从 `principal.getActorId()` 取得同一非凭据标识，禁止降级为客户端传入的操作者或管理员。
- 前端 `@/stores/access.store` 的 `useAccessStore()`：`await access.refresh()` 返回本次有效快照或 `null`；`access.can('CONFIG_RESTORE')` 等只查当前有效范围，未加载、失败、会话切换或刷新时为假。`access.generation` 可用于绑定确认和异步回写。控制页按 `DEVICE_WRITE` 挂载执行面板；令牌、服务、授权刷新及当前会话的 401/403 会撤销旧确认。服务端每个操作重验；没有服务器推送；窗口重新获得焦点时通过 `access.recheck()` 复核已有快照，主体或范围改变、核对失败时撤销确认。外部授权变动在下一次核对或拒绝时反映到页面。不会自动重发写入或取消已发出的操作。

## 上线核对顺序

1. 列出 Web、桌面、脚本和服务身份使用的非秘密标签、原范围及实际调用，重点排查共享标签、默认权限、路径豁免和仅凭启停权执行写入或确认的客户端。单独审核写入、恢复、调试和审计名单。
2. 在受控外部配置中按最小模板逐项赋权；应用启动时绑定配置，变更需按运维流程重启服务。不得把新枚举配置直接交给旧版本。回退时先隔离控制入口，配套恢复兼容配置，注意旧版本会重新合并启停与写入权。
3. 在获准隔离环境用同一主体分别核对 Web、桌面和直接请求的预检结果及 401/403；用只读、仅启停、仅写入和附加目标限制主体核对拒绝边界，重新授权后必须重新确认。不得以真实设备写入作权限探针。
4. 先由平台负责人核对[安装与回退约束](../docs/field-delivery/README.md)。Linux 正式维护向导要求原发行配置形态，不直接粘贴上面的 YAML，不改写随包文件或校验清单；W3 的受限配置受审批摘要绑定，不沿用变更前的审批。若当前安装形态不能提供所需范围，阻断对应步骤，交授权与发行负责人评审兼容方案，不借用别人的身份。
5. 新旧版本混用时，无法获取预检信息的控制端保持不可执行。旧令牌切换后，核对旧授权已失效、原签名调用方仍按所批范围工作，留存脱敏审计。配置与代码检查不等于已迁移、已重启或已完成现场验收。
