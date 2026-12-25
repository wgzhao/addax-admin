# Changelog

## 4.12.2

### Fixed

- 修复 ClickHouse JDBC 客户端 v2 连接超时属性名错误（#226）：`jdbc:clickhouse:` 连接由 V1 的 `connect_timeout` 改为 client-v2 的 `connection_timeout`（`socket_timeout` 通用保留），避免新驱动因不识别旧属性抛出 `ClientMisconfigurationException`；旧版 V1 驱动仍可正常使用。
- 修复 ClickHouse 元数据浏览命名空间映射错误（#226）：改为通过 `schemas` 列举数据库，并在列/主键/表提示查询中用所选 schema 限定，同时兼容 V1 驱动的 `database` 术语，解决驱动 v2 下列表为空或元数据查询错库的问题。
- 修复编辑采集表时旧表单整行覆盖服务端字段的问题（#227）：更新表时保留 `status`、`retryCnt`、`startTime`、`endTime`、`duration`、`createdAt`、`updatedAt`、退役字段及已有的 `targetSchemaFingerprint` 等运行时与审计字段，防止页面打开期间完成的任务被回写为运行中并清空耗时。

## 4.12.1

### Security

- 修复 JWT 未受限 JWE 解压内存耗尽高危漏洞（CVE-2026-142242，#124 / #225）：移除 `io.jsonwebtoken:jjwt-impl` 与 `jjwt-jackson`，迁移至 `com.nimbusds:nimbus-jose-jwt` 10.11.1；重构 `JwtService` 为严格 JWS-only HMAC-SHA 校验（限制 16 KB 最大令牌长度、拒绝 5 段式 JWE、`alg=none`、算法不匹配及 `zip` 压缩头、先验签再解析载荷），保持与已签发 `HS256`/`HS384`/`HS512` 旧令牌完全向后兼容，并移除间接引入的 Jackson 2 依赖。

### Fixed

- 修复采集源/目标端快捷创建抽屉在路由监听触发时被意外关闭的问题，并将采集源编辑抽屉设为始终 `persistent` 防止误触遮罩丢失编辑内容（#224）。

### Changed

- 升级后端依赖与构建插件（#223）：Spring Boot 升级至 4.2.1、`springdoc-openapi` 升级至 3.3.0、PostgreSQL JDBC 驱动升级至 42.7.15、`maven-surefire-plugin` 升级至 3.7.0。
- 升级前端运行时与工具链依赖（#223）：Vue 3.5.48、Vuetify 4.4.2、Vue Router 5.7.6、Vite 8.4.5、Vitest 5.1.2、TypeScript 6.0.3 等，并移除 `frontend/tsconfig.json` 中已废弃的 `baseUrl`。

## 4.12.0

### Added

- 统一凭据落库加密（ADR-0025，#221/#222）：新增 `SecretCipher`（AES-256-GCM、`enc:v2:<keyFp>:<iv>:<ct>`、AAD 绑定、fail-closed 启动强校验与双密钥解密），采集源密码、目标端连接密码及告警通道密文统一由主密钥 `ADDAX_SECRET_KEY` 加密落库，旧版 `v1:` 告警密文保持只读兼容。
- 作业占位符延迟注入与执行快照脱敏（#222）：`etl_job` 模板仅存密码占位符，不再持久化明文凭据；实际执行前通过 Jackson AST 在内存注入密文解密结果，写入 `0600` 权限临时作业文件并在 `finally` 中清理（配套 `TempJobFileCleaner` 兜底清理过期文件并保护活跃运行租约）；`etl_execution.job_snapshot` 自动递归脱敏，`job_digest` 改基于脱敏 JSON 计算。
- 离线密钥轮换与迁移工具 `rotate-secrets`（#222）：新增 `--rotate-secrets` CLI（`scripts/service.sh rotate-secrets`、Docker 镜像内 `addax-rotate-secrets`），默认 `--dry-run` 零写库演练，支持 `--apply` 幂等迁移明文/`v1:`/旧密钥（带 CAS 并发保护与脱敏审计）、`--scope`、`--json` 及可选 `--scrub-job-snapshots` 清理历史执行快照明文；退出码严格区分 `0`（成功）、`1`（部分失败）、`2`（参数错误）、`3`（密钥/DB 异常）。
- 凭据加密状态监控与插件敏感键治理（#222）：新增管理员专属 `GET /system/encryption-status`（30s TTL 缓存 + 写后主动失效、零解密统计）与集群节点 `secretKeyFingerprint`/`secretCipherVersion` 心跳上报；前端「系统状态」页新增「凭据加密状态」卡片，展示待迁移计数、多节点指纹漂移告警、一键复制 `rotate-secrets` 命令及遗留敏感键采集表筛选入口（`GET /tables?hasLegacyPluginSecret=true`）；自定义插件配置保存前与服务端同步拦截敏感键（HTTP 400）。
- 部署与运维支持（#222）：`.env.example`、`docker-compose.yml`、`backend/config/env.template.sh`、`scripts/bundle/host/install.sh` 与双语安装/升级/配置/排障手册全面接入 `ADDAX_SECRET_KEY`、`ADDAX_SECRET_KEY_PREVIOUS` 与 `ADDAX_SECRET_AUTO_MIGRATE`；主机安装脚本首次安装自动生成高熵密钥并设 `0600` 权限，升级缺少密钥时输出强警告。

### Changed

- **密码与作业接口契约变更**（#222）：
  - `SourceView` 与 `EtlTargetView` 不再返回 `pass`/`password` 字段与 `**UNCHANGED**` 哨兵值，改为按角色裁剪的布尔字段 `hasStoredPassword`；新建采集源/目标端允许空密码并拒绝 `**UNCHANGED**` 哨兵（HTTP 400），MongoDB/Elasticsearch 校验用户名与密码成对填写。
  - 修改受管连接字段（如连接地址、用户名、HDFS `hadoopConfig` 等）时，所有角色均须重新输入非空密码，防止通过改连外部地址窃取已存凭据；接口测试连接与表单健康检查同步执行该护栏。
  - `GET /tables/{id}/addax-job` 响应结构升级为 `AddaxJobView`（`{ kind: "snapshot" | "template", job: string }`），前端作业查看页严格区分执行快照与占位符模板横幅，不提供可执行作业导出。
- 告警通道加密 `AlertSecretCipher` 委托统一 `SecretCipher`，`ALERT_SECRET_KEY` 标记为已废弃（仅作旧 `v1:` 密文只读兼容）；`AuditSanitizer.isSensitiveKey` 统一收口敏感键脱敏口径。

### Fixed

- 修复存量历史表最新执行缺少 `job_snapshot` 时打开「采集作业配置」页返回 404 的问题：改为回退渲染占位符模板，并保证模板渲染失败与执行作业 404 均返回中文可操作提示（#222）。
- 修复模板渲染路径在干净插件配置上多余触发解密的问题，改为惰性解密（#222）。

### 升级提示

- **强制停机升级（禁止滚动升级与新旧版本混跑）**：本版本新增数据库迁移 `V0013`（删除 `vw_etl_table_with_source` → 将 `etl_source.pass` 扩宽为 `text` → 清空旧 `etl_job` 明文模板缓存 → 同事务重建视图），旧节点无法解析 `enc:v2:` 密文与新 API 契约。升级必须严格执行：**备份数据库 → 停止全部旧节点 → 所有节点配置相同的 `ADDAX_SECRET_KEY` → 全量升级并启动新节点 → 执行 `rotate-secrets` 演练与 `--apply` 迁移存量凭据**。
- **必填环境变量 `ADDAX_SECRET_KEY`（fail-closed）**：应用启动强制校验 `ADDAX_SECRET_KEY`（至少 32 字符高熵随机值，推荐使用 `openssl rand -base64 32`），缺失、使用占位符或低熵弱值时**直接拒绝启动**；多节点必须配置完全相同的密钥。
- **密钥与备份安全保管**：`ADDAX_SECRET_KEY` 必须独立于数据库备份妥善保管（丢失将导致已加密凭据永久无法解密）；升级前的 `pg_dump` 备份仍包含历史明文，确认升级稳定且超出回滚窗口后请按保留策略销毁。
- **存量凭据与历史快照处理**：`ADDAX_SECRET_AUTO_MIGRATE` 默认为 `false`，启动后存量明文与旧 `v1:` 告警密文保持只读兼容（若有 `v1:` 告警通道请保留原 `ALERT_SECRET_KEY` 直至迁移完成）；请执行 `bin/service.sh rotate-secrets --apply`（Docker 为 `docker compose exec app addax-rotate-secrets --apply`）完成全量加密迁移。如需原地清洗近 30 条历史 `etl_execution.job_snapshot` 明文，可执行 `rotate-secrets --scrub-job-snapshots --apply`（**不可逆**，会同步重算更新历史 `job_digest`）。
- **API 不兼容变更**：`SourceView` / `EtlTargetView` 移除明文密码与 `**UNCHANGED**` 哨兵、新增 `hasStoredPassword`；`GET /tables/{id}/addax-job` 返回 `{kind, job}`；外部集成脚本需同步适配。
- **回滚顺序**：必须遵循「停新版本 → 确认旧 `JWT_SECRET`/`ALERT_SECRET_KEY` 可用 → 恢复升级前数据库备份与旧配置 → 启动旧版本」，切勿只回退代码而不恢复数据库。详见 `docs/manual/install/05-upgrade.md`。

## 4.11.0

### Added

- 默认密码首次登录强制轮换（#218）：`admin / admin123`、`user / user123` 等内置默认账号登录后必须先在「修改初始密码」页完成改密；后端 `JwtFilter` 仅放行 `GET /users/me`、`POST /auth/change-password`、`POST /auth/logout`、`POST /auth/login` 与 `OPTIONS`，其余业务接口返回 HTTP 403 `PASSWORD_CHANGE_REQUIRED`（按用户 60s 节流写审计）。改密禁止与当前密码相同或设为任一内置默认密码，成功后刷新 JWT；新增 `POST /auth/logout`；登录与用户信息接口新增 `mustChangePassword` 字段。
- 应急 CLI 重置密码（#209）：`--reset-password` / `reset-password`（`scripts/service.sh reset-password`、Docker 镜像内 `addax-reset-password`），直接对配置数据库重置密码、重新启用账号并递增 `auth_version`，不启动 Spring/Redis/调度器；同时禁止降级、停用或删除最后一个启用的管理员账号。
- 节点并发权重迁入系统配置（#216）：`NODE_WEIGHTS` 以「心跳主机名 → 权重」JSON 映射存于系统配置，系统设置页可编辑在线节点与已配置主机权重（0–1），保存或修改 `CONCURRENT_LIMIT` 后实时重算有效并发并立即刷新心跳；未登记主机继续回退到 `WEIGHT` 环境变量。
- 后端核心回归测试（#219）：补充队列租约/重试与容量账本、RDBMS/Doris DDL 与标识符策略、源级授权与缓存、告警路由/静默/加密/派发、对账与数据质量、日历业务日期与覆盖度等单元测试。
- 前端质量门禁（#217/#220）：CI 新增 `format:check`、Vitest 单测与 Maven 测试；根 `package.json` 移除 Yarn workspaces 声明，确保 CI 与本地使用 `frontend/yarn.lock` 冻结安装。

### Changed

- 系统配置移除 `QUEUE_SIZE`（#215）：手动重置队列改为全量入队，不再按 40 张表截断；系统设置页移除该字段（V0010 删除配置行）。
- 系统设置页移除冗余侧栏，改为单列区块布局，作业模板计数移入卡片标题（#214）。
- 前端现代 Web 审计修复（#211–#213）：`EmptyState` 改为纯文本渲染消除 `v-html` XSS 面；命令面板处理输入法组合输入并补齐 combobox ARIA；登录/账号页新增密码可见切换、表单焦点与自动填充属性；深色模式同步 `color-scheme`；`window.confirm` 替换为确认对话框；系统设置滚动监听改 IntersectionObserver；补充 `prefers-reduced-motion`、图表无障碍与 Forced-Colors 焦点轮廓；Vite 8 拆分 vendor chunk（入口包约 482 kB 降至 116 kB）；移除无用组件 `AppRegister.vue`。
- 前端统一使用 Prettier 格式化并通过 CI 校验；`AppBreadcrumb` 补齐类型并兼容空路由元数据（#217/#220）。

### Fixed

- 修复改密后立即请求 `/users/me` 可能命中尚未同步 `auth_version` 的节点而误登出的问题；403 `PASSWORD_CHANGE_REQUIRED` 跳转保留原路由的 `?redirect=`（#218）。
- 修复默认密码黑名单遗漏跨账号默认密码的问题，并限制被锁账号反复访问业务接口时的审计写入频率（#218）。
- 修复 CI 中 `frontend/yarn.lock` 被根 workspaces 忽略、依赖漂移的问题（#217）。

### 升级提示

- 新增迁移 V0010（删除 `QUEUE_SIZE` 配置行）、V0011（写入 `NODE_WEIGHTS` 空映射 `{}`）、V0012（`users.must_change_password` 默认 `false`，仅标记仍未修改的 V0002 种子密码哈希）。迁移随启动自动执行，无需手工操作。
- **行为变更**：仍在使用 `admin / admin123` 或 `user / user123` 默认密码的账号，升级后首次登录会被强制要求改密，改密前调用业务接口返回 403 `PASSWORD_CHANGE_REQUIRED`；请提前改密或改用非默认密码账号，自动化脚本/API 客户端需相应调整。
- 新增 API 字段与接口：`POST /auth/login`、`GET /users/me`、用户管理响应新增 `mustChangePassword`；`POST /auth/change-password` 响应新增刷新后的 `token` 与 `mustChangePassword: false`；新增 `POST /auth/logout`。
- 删除 `QUEUE_SIZE` 配置项；节点权重可在「系统设置 → 执行并发」按主机名编辑，`WEIGHT` 环境变量继续作为未登记主机的回退值。
- 前端要求 ES2024 浏览器基线：Chrome/Edge 119+、Firefox 121+、Safari 17.4+。
- 回滚到旧版 jar 兼容：旧版会忽略 `must_change_password` 列，并在 `QUEUE_SIZE` 缺失时使用默认值 100。

## 4.10.2

### Changed

- 日志列表改为轻量投影：`GET /log/addax` 不再返回 `log` 正文，`pageSize=-1` 上限 200；新增 `GET /log/addax/{id}/content` 按需读取正文，前端日志列表改为「查看」按钮（原内联最近 10 行预览下线）。
- 鉴权与审计热路径优化：JWT 只验签一次，账号状态按 10s TTL 缓存（账号变更即时失效并广播到其他节点），401 不再创建 HttpSession；审计的失败/拒绝事件改为有界队列批量异步写入，队列满时丢弃并记录。
- 维护与保留任务改为 master-only 并按批自动提交；新增已解决告警事件的保留清理。
- 切日刷新轮次内复用 JDBC 连接（线程内按端点复用，轮次外保持原行为），并为 PostgreSQL、SQL Server、ClickHouse、Oracle 补充连接/读取超时。
- 调度分池：派发、租约/心跳维护与租约续期使用独立线程池，阻塞的进程/管道 IO 迁移到虚拟线程；移除无效的 PostgreSQL LISTEN 长连接。
- 后端结构性重构（不改变接口与行为）：拆分任务队列、任务服务、日志上报三个大类为 `MasterJobDispatcher`、`WorkerJobRunner`、`EtlExecutionPipeline`、`AddaxProcessRunner`、`JobReportService`、`FillbackService`、`DayCutRefreshService`；收敛目标端适配器/调度器/DDL 骨架；清理死代码与未使用 Maven 依赖。
- 后端日志统一为 ASCII 英文并补充定位上下文（tid、db.table、method/uri、instanceId）；用户可见的 API 响应、告警与 `etl_jour` 文案仍为中文。

### Fixed

- 修复 issue #192 确认的九个后端缺陷：`@Async` 自调用失效、分区 Hive 表指纹漂移、23:59 业务日期回退、配置保存的字符串引用比较与 null NPE、Redis 缺失 `SWITCH_TIME`/`BIZ_DATE` 时的 NPE、`resetQueue` 读取不存在的 `queueSize`、启动时未对账 `EtlTableView` 视图定义、Hive 表注释 DDL 未转义、Java 21 HttpClient 线程与 cacerts 泄漏。
- Hive 字符串字面量与注释改用反斜杠转义（Hive 不识别 ANSI 双写单引号，会静默丢失撇号）。
- Oracle 采集源按 schema/OWNER 列出命名空间并按所选 schema 读取列，修复源库列表为空、无法新增采集表。
- 执行结束时保留 `report_received_at`，避免完成后报告 token 可再次重放，同时不再重写大字段快照。
- 修复 P0 N+1：派发循环预载表 sid 与源并发、采集路由快照单次查询、类型映射 60s 缓存并通过 Redis 广播失效、PostgreSQL/Oracle/DB2/ClickHouse 表元数据单次查询。
- 数据洞察查询瘦身：视图只 join 一次，源耗时按最近业务日期窗口收敛；补齐 `etl_statistic`、`addax_log`、`etl_jour`、`etl_execution`、`etl_failure`、`audit_event`、`alert_delivery` 的索引并删除冗余索引（V0008）。
- 首页「今日运行」时间线跟随分钟刷新，跨标签页/路由返回自动同步，修复刷新后时间线与进度冻结。
- 单表结构刷新显示格式化结果（不再渲染原始 JSON），超时提升到 600s，行内 loading 防重复点击；通知宽度自适应 320–560px。

### 升级提示

- 新增迁移 V0008（索引）与 V0009（删除 `leader_election`、`notification`、`groups`、`group_authorities`、`group_members` 及 4 个序列）。V0009 不可逆，升级前请备份数据库，迁移在应用启动时自动执行。
- V0008 的索引在迁移事务内构建，表较大时启动会变慢，升级窗口请避开采集高峰。
- `GET /log/addax` 响应不再包含 `log` 字段，列表页大小上限 200；需要正文请调用 `GET /log/addax/{id}/content`。
- 遗留的 5 个 `/monitor/insight/*` 与 9 个 `/dashboard/*` 接口返回 404；前端已不再调用，如有外部脚本请迁移到 `/monitor/insights`。
- 后端日志改为英文关键字，日志采集/告警规则如按中文匹配需调整。
- 无破坏性 API 变更；升级后端 jar 与前端静态资源即可。

## 4.10.1

### Fixed

- 采集任务进度：`GET /tasks/status` 的 `progress` 改为返回连续浮点值（0–99），并新增 `overdue` 标记；超过历史预估时长的运行不再停在 100%，前端以琥珀色进度条与「已超时」提示，进度条按轮询间隔线性推进。
- 首页与外壳布局优化：健康总览上移、同级卡片等高并统一阴影，页脚回到正常文档流，账号菜单与顶部导航细节调整。
- 深色模式图表：坐标轴刻度、标题与图例改用 `on-surface-variant` 并补充暗色回退，切换主题时图表重新挂载。
- `dompurify` 升级到 3.5.1，修复 `SAFE_FOR_TEMPLATES` 绕过（GHSA-hrxw-jjj6-2g2j、GHSA-qm7q-q8h9-jg8q）。
- `cross-spawn` 升级到 7.1.2，修复 Windows 下命令注入（CVE-2026-137199，仅开发/构建工具链）。

### Changed

- `GET /tasks/status` 的 `progress` 由整数百分比变为浮点数，新增布尔字段 `overdue`；其他字段与语义不变。

### 升级提示

- 本版本无数据库迁移，替换 jar 与前端静态资源即可升级。
- 如有外部脚本或报表按整数解析 `progress`，请改为按浮点处理。

## 4.10.0

### Added

- 数据洞察重建（ADR-0023）：一个报告接口、一个业务日期窗口，支持按采集源、目标端、目标库、采集日历、源库类型、异常类型、静态天数与自定义区间筛选，服务端排序分页；同一张表的六类异常合并为一行，缺采优先。
- 洞察处置能力：确认/忽略（按表与异常类型，带到期业务日期，可提前取消）、批量停采与立即撤销、按源健康度排行、响应耗时趋势、对账失败清单与下钻、导出全部（按筛选逐页拉取）。
- 洞察阈值归属采集源（V0005）：低变化率、高变化率、耗时变动率与最少记录天数存入 `etl_source.insight_config`，空值使用平台默认 2% / 40% / 40% / 2 天。
- 补采记录：新增提交历史与重复检测，已提交日期再次勾选时提示确认；支持只重试失败日期。
- 运行日期上下文与执行快照（ADR-0024）：每张表按自身采集日历计算业务日期，`etl_job` 记录模板生成日期与日历（V0006），`etl_execution` 保存实际执行的 addax JSON 原文（V0007）；新增 `GET /tables/{id}/executions/{executionId}/job`，「采集作业配置」展示最近一次执行的任务 JSON。
- 模板占位符新增 `${nature_*}`/`${work_*}`/`${trade_*}`，分区绑定新增 `NATURAL_DATE`/`WORK_DATE`/`TRADE_DATE`。
- 筛选或字段映射变更导致作业模板过期时，界面提示需要重新生成。

### Changed

- 补采不再回填上一批日期到选择器；补采永远现场渲染且不写 `etl_job`，历史补采不再覆盖当前周期的模板。
- **接口不兼容**：删除 `PUT /tables/{id}/addax-job`，手工编辑任务 JSON 下线，可编辑的唯一来源回到采集表定义；`GET /tables/{id}/addax-job` 改为返回最近一次执行内容。
- 洞察报告查询合并扫描并去除冗余排序，降低大数据量下的响应耗时；数据洞察页拆分为组件与 composable，行为不变。
- 旧 `/monitor/insight/*` 接口保留一个版本供兼容，前端已切换到 `GET /monitor/insights`。

### Fixed

- SWRR 调度仅在成功派发时结算信用，避免失败重试造成节点偏斜。
- 权限解析完成后保留采集表详情 `?tab=` 深链。
- 任务模板缓存校验、writer 时钟与作业回退在跨业务日期时的错配。
- `glob` 升级到 14.0.7、`minimatch` 升级到 11.0.10，修复依赖安全告警。

### 升级提示

- 新增迁移 V0004（`etl_insight_ack`）、V0005（`etl_source.insight_config`）、V0006（`etl_job.generated_for_date`/`generated_calendar`）、V0007（`etl_execution.job_snapshot`），存量库启动时自动应用；升级前请备份数据库。
- 升级后首次执行会因模板缺少生成日期而重新渲染一次，属于预期行为。
- `job_snapshot` 按表保留最近 30 条；更早的执行只清空 JSON 原文，不删除执行记录。
- 删除 `PUT /tables/{id}/addax-job`；如有外部脚本调用，需改为修改采集表定义或读取新的执行快照接口。
- 洞察阈值默认 2% / 40% / 40% / 2 天，可在采集源配置中覆盖；确认/忽略只隐藏提醒，不改变采集状态。

## 4.9.0

### Added

- Doris 目标端（ADR-0015）：新增目标类型 `DORIS` 与写入模板 `wD`（Stream Load）。连接配置增加 `loadUrl`、`batchSize`、`flushInterval`、`flushQueueLength`、`loadProps`；支持 EXTERNAL 契约校验与 MANAGED 建表/演化（键模型、分桶、动态分区），已在 Doris 4.0.4 测试集群完成 54 项 E2E。
- 采集表高级筛选（ADR-0017）与精简面板（ADR-0018）：目标端、采集源、写入模式、结构管理、耗时区间与创建/更新/结束时间；筛选状态与 URL 双向同步，支持 chips 清除、服务端排序白名单与 LIKE 转义。
- 告警扩展：新增 `SCHEDULE`（切日阶段）与 `DAILY`（每日批次汇总）事件；切日硬失败/部分失败事件、切日恢复通知、每日汇总（订阅制，未订阅时只记录不投递），以及集群状态一致性巡检（`SYSTEM:STATE:CONSISTENCY`）。
- 账号自助页 `/account`：资料、授权来源、改密与主题（浅色/深色/跟随系统）；新增 `PUT /users/me`，移除 `/change-password`（重定向到 `/account`）。
- 控制台改版：导航分组标题调整为「运行监控」「系统配置」，首页风险队列/今日脉搏布局调整并移除新手清单；采集源与目标端改为右侧抽屉编辑。
- 首页「今日脉搏」显示每个采集源的批次耗时；慢表条形可直接打开采集表详情。

### Changed

- 采集路由唯一性落库（ADR-0021）：`etl_table` 新增 `source_route_key`/`target_slot_key` 与两个活动行部分唯一索引；创建、编辑、恢复时同步计算，目标端类型或写入模板变更时在同一事务重写该目标的键（冲突回滚），启动后回填历史行。
- 编号迁移链（ADR-0022）：`schema.sql`/`data.sql` 改为 classpath 下的 `V0001` 基线、`V0002` 种子与 `V0003` 历史升级步骤，新增 `schema_migration`（版本、描述、校验和、耗时、是否 baseline）；空库顺序重放、存量库收养基线、已应用校验和不符则拒绝启动。
- 增量水位语义（PR #174）：单 key、只进不退；既无水位也无分区数据时置 `U` 并拒绝提交；`__max__` 表拒绝补采；结构刷新按轮复用 Hive 会话并输出阶段耗时，源不可达时短路本轮剩余表。
- MySQL 目标端建表不再强制 `utf8mb4`（ADR-0016）：继承目标库的字符集与排序规则，平台自动建库仍用 `utf8mb4`，非 Unicode 表字符集记录服务日志告警。
- 响应 DTO 与审计脱敏（ADR-0020）：`/sources`、`/tables` 返回显式 DTO，连接账号与结构化配置仅对 OPERATE 可见（连接串仍作为地址返回）；审计 metadata、资源名与失败摘要统一脱敏。
- 任务报告鉴权（ADR-0019）：执行记录新增 `report_token`/`report_received_at`，报告需匹配执行与 token 并持久化防重放（24 小时窗口）；`GET /log/addax/{tid}` 改为 OPERATE。
- `risk_log` 退役：不再写入，纯告警改走服务日志；新库不再建表，遗留库保留历史数据但应用不再引用。
- 队列管理与 Schema 初始化拆分为内部单元（`TaskQueueManagerV2Impl` 1818→1545 行，DDL 拆成 13 个单元），无接口与行为变化。
- 主机发行包 CI：`release: published` 仅在缺少发行包时构建，tag push 仍无条件构建。

### Fixed

- 目标端准备失败重复记账（ADR-0009 修正）：一次逻辑失败只记录一条事实，分区流水关联执行 ID。
- 采集表详情深链 `?tab=logs`、`?tab=job`、`?tab=fillback` 在详情返回前被重置到 `info`。
- 批量新增向导不再单独提供退役表的恢复入口：恢复后表会从流程中消失，改为一行说明并把恢复统一到采集表列表的「已退役」范围（#176）。
- 修改采集源连接后作业模板未落库（`@Async` 自调用与 afterCommit 事务问题）；采集源标识符策略缓存未及时失效；失败摘要与审计自由文本脱敏。
- 批量新增把分区默认值注入非分区 Hive 表的目标选项（#164）。
- 容量计数在丢租约或提前退出时可能变负、任务报告可重放、登录跳转丢失 `redirect` 等 P0 问题。

### 升级提示

- 本版首次引入编号迁移链：存量库启动时把 `V0001`/`V0002` 记为 baseline（不执行），执行 `V0003` 历史升级步骤。已应用的迁移文件不可再修改，校验和不符会拒绝启动；升级前请备份数据库。
- 启动迁移会新增 `etl_execution.report_token`/`report_received_at`、`etl_table.source_route_key`/`target_slot_key`、两个部分唯一索引与 `schema_migration`。建议仍按 worker → master 顺序逐台重启完成。
- 采集路由回填：历史重复路由无法加键，会保留为空并在日志记录 ERROR，需要人工核对后编辑或退役其中一条。
- 增量水位：没有水位且上一业务日目标分区无数据的表会被置 `U`，首次切日后请检查日切告警与 `U` 表名单；`__max__` 表不再允许补采。
- MySQL 目标端新表继承目标库字符集与排序规则，已有表不变；目标库为非 Unicode 字符集时会在服务日志告警。
- 告警新增 `SCHEDULE`/`DAILY` 事件；`DAILY` 需要显式创建订阅规则，否则事件只记录不投递。
- UI：`/change-password` 重定向到 `/account`；导航分组标题与首页布局调整；采集源/目标端编辑改为右侧抽屉。
- Doris 目标端需要 Addax `doriswriter` 插件以及可用的 Doris FE/BE；EXTERNAL 模式需先自建表，MANAGED 模式由平台建表与演化。

## 4.8.0

### Added

- 数据治理新增「表结构变更」页（`/schema-changes`）：按关键词、变更类型与日期筛选，服务端排序分页，可直接跳转采集表详情；后端新增 `/schema-changes` 接口。
- 前端表格层 `AppDataTable`：统一客户端、服务端与虚拟滚动三种数据源、加载/错误/空状态、首列吸附与紧凑空态，23 处表格实例完成迁移。
- 主机发行包安装脚本支持 `--user <account>` 指定服务运行账号（同时是 Addax 作业账号）：安装时打印并确认账号，复用已有账号，缺失时警告后创建系统账号，拒绝 `--user root`，非 root 执行时忽略并提示；所有权变更改用账号主组，不再假设组名与用户名相同。
- 英文版 README（`README_en.md`）与语言切换；README 截图改为 WebP，图片体积下降 64%。
- 连续可用性测试报告（`docs/testing/continuous-availability.md`）：覆盖采集进行中重启后端、kill -9 单表与多表场景。
- E2E：表结构变更、缺采日历（真实数据库，含工作日/交易日日历、节假日与调休）、洞察日期格式、排版与 AppDataTable。

### Changed

- 运行监控页下线：`/monitor` 书签重定向首页，菜单移除；「表结构变更」迁入数据治理。后端保留 `/monitor/accomplish`（首页今日时间线）与 `/monitor/insight/*`，移除 special-task、reject-task、sys-risk、sms-detail、no-table-change 及旧通知/告警读取接口，未知路径返回 404。无需数据库迁移；`risk_log` 仍写入但已无读取方。
- 全站排版与表格视觉统一：启用此前未生效的 Vuetify SASS 配置，中文标签零字距并启用 `text-autospace`，替换已移除的 MD2 `text-h*` 类，圆角 token 统一为 6/10/14，表格改为 hover 而非斑马纹。
- 业务日期响应统一为 `yyyy-MM-dd`：数据洞察五个查询与首页最近 5 天图表不再返回带时区的 UTC 时间戳。
- README 截图迁到 `docs/assets/screenshots/*.webp`，旧的 `screenshots/*.png` 原始链接失效。

### Fixed

- 后端重启中断采集：关闭 JPA/Redis 前等待 worker 写入队列与执行的终态，重启后按 30s 退避重试而不是等 120s 租约清扫；master 租约清扫时对账孤儿 `running` 执行；master 锁改在 `ContextClosedEvent` 释放，避免 Redis 连接关闭后锁残留 30s 延迟重新选举。
- 缺采日历按各采集源日历判定：工作日/交易日采集源在休息日不再被计为缺采（生产此前周末显示 356 张缺失），无期望的日期显示为空心格。
- 缺采日历前端按周行渲染并改为三态配色（无期望 / 无缺失 / 缺失严重度），表头与日期对齐。
- 洞察表与首页图表的业务日期不再因 UTC 偏移显示为前一天并附带时间。

### 升级提示

- 本轮**没有数据库迁移**，可直接滚动升级，不需要像 4.7.0 那样停止所有节点；升级前仍建议备份数据库。
- **接口不兼容**：`/monitor` 书签跳转首页；special-task、reject-task、sys-risk、sms-detail、no-table-change 与旧通知/告警读取接口已移除并返回 404。
- 全站排版与表格样式改变，功能不变；如做截图比对，以本版本截图为准。
- 主机安装可传 `--user <account>` 更换服务账号（HDFS 需要 `hive` 写入时）；默认仍为 `addax`，升级时传该参数会重新 chown `app`/`web` 目录并重写 systemd 单元。

## 4.7.0

### Added

- 主机部署发行包（ADR-0014）：每个 tag 同时发布 `addax-admin-<version>-host.tar.gz` 与 `.sha256`，内含预编译后端 jar、前端静态文件、`deploy/install.sh`、Nginx 与 systemd 示例，以及 `BUILD-INFO`（版本、commit、构建时间）。重复执行安装脚本即为升级，保留 `config/`、`drivers/`、`job/`、`logs/`，旧 jar 备份为 `.before-<时间戳>`。
- 顶级导航按采集生命周期重组（PR #135）：采集配置（采集源/目标端/采集表/类型映射/采集日历）、采集运行（任务/运行监控/错误中心/系统状态/日志/告警配置）、数据治理（洞察/血缘）与管理员可见的系统管理；两个全库「更新表信息」动作移入采集表管理页的「结构更新」菜单，帮助中心加入账号菜单。
- 命令面板改为从导航树生成（PR #136），与菜单的分组、命名和角色过滤保持一致。

### Changed

- `spring.jpa.show-sql` 默认改为关闭，本地开发使用 `SPRING_JPA_SHOW_SQL=true` 覆盖；发行包升级不会覆盖已有的 `config/application.properties`，新模板写到同目录 `.new` 文件。
- 采集源列表改为固定像素列宽，连接串是唯一弹性列；1280 及更窄视口横向滚动并把操作列固定在右端。
- 停采表（状态 `X`）的手工执行与补数只记录起止时间、耗用与结果，不再改写为 `R`/`Y`/`E`，也不消耗自动重试预算；文档明确停采表保持停采直到手工恢复。
- 移除 `etl_table.kind`：该字段从未参与调度，所有表都按采集源日历自动采集，「只手工采集」一直由停采状态 `X` 表达。启动迁移删除该列并重建 `vw_etl_table_with_source`，采集表接口不再返回该字段，新执行快照 `snapshotVersion` 为 3。
- PostgreSQL JDBC 驱动升级到 42.7.12（GHSA-j92g-9f8w-j867 / CVE-2026-54291），minimatch 固定到 11.0.1（GHSA-g3hv-75wg-m249）。
- 删除未使用的根目录 `package-lock.json`、`bun.lock`，`frontend/yarn.lock` 为唯一锁文件。
- Docker 镜像只在推送 tag 时构建，发布 GitHub Release 不再重复触发。

### Fixed

- 表格详情深链 `?tab=logs`、`?tab=job`、`?tab=fillback` 在详情接口返回前被重置到 `info`，导致日志、作业与补数标签无法通过链接直达。
- 采集状态矩阵与过期单测仍断言旧的状态码文案和通知 store 结构，已与当前界面和 store 对齐。

### 升级提示

- **破坏性变更**：启动迁移删除 `etl_table.kind`，旧版本节点仍映射该列，必须停止所有节点后统一升级，不支持滚动升级；回退只能恢复升级前备份。
- 历史上被手工执行悄悄解除停采的表无法自动识别，升级后需要人工复查停采名单。
- 主机部署推荐使用发行包：`deploy/install.sh` 幂等，重复执行即升级；如需回滚，把 `lib/addax-admin-*.jar.before-<时间戳>` 改回原名并重启（若已执行数据库迁移，需同时恢复备份）。
- `show-sql` 默认值变化只影响新安装；已有安装保留原 `config/application.properties`。
- Docker 与发行包由同一个 tag 构建；发布 Release 前确认 tag 已推送。

## 4.6.0

### Added

- 采集对账（ADR-0010）：新增 `etl_reconcile` 事实表，按「写入 = 读取 - 错误行数」判定 PASS/FAIL，差异记入 `RECONCILE` 失败事实并触发告警；表详情新增「对账」tab，支持按业务日期手动补对账（`POST /reconciles/run`）。
- 字段级血缘搜索：`GET /lineage/columns` 基于 `etl_column_mapping` 跨采集表搜索字段来源与去向，新增「数据血缘」页面，零迁移。
- ODS 主动数据质量：以近 7 天非零采集量为基线，0 行判空采、不足基线 5% 判漏采，命中记 `DATA_QUALITY` 失败事实。
- 采集完成信号外发：`COLLECTION_COMPLETE_WEBHOOK_URL` 启用后，job-report 到达时向下游 POST `collection_complete` 事件，复用告警的 SSRF 防护，失败只记日志。
- 持久化失败事实：新增 `etl_failure`（阶段、分类、指纹、摘要/详情、执行与日志关联），`FailureRecorder` 覆盖采集、schema、分区、作业模板、目标契约、准备与队列失败；状态列失败抽屉、表详情「失败记录」tab、全局错误中心（筛选、指纹聚合、CSV 导出、管理员清理），并一次性回填近 365 天 `etl_jour` 失败。
- 目标端健康校验：`POST /targets/health-check` 系列接口按项执行 Addax 目录、hdfswriter 插件、wH 模板、HiveServer2 与真实写入探针；HDFS 目标端弹窗内以渐进式清单逐项展示，编辑配置即重置。
- Addax 程序目录校验：`POST /settings/addax-validate` 检查目录、`bin/addax.sh` 与 `conf/core.json` 上报地址，并跑一次 stream→stream 冒烟作业；系统设置新增「校验」按钮。
- 采集日历与类型映射专用管理页（ADR-0011 阶段 1）：覆盖情况、按年日期维护、批量生成、年度交易日刷新与源类型→ODS 类型映射 CRUD。
- 目标方言由 JDBC URL 推导：新增 `POST /targets/detect-dialect`，目标端只选 HDFS/RDBMS 族，方言只读展示。
- 作业模板占位符契约：五个模板由 Java 常量播种，保存时校验占位符集合与 JSON 合法性，前端锁定占位符 chips。
- 仓库品牌刷新：README 重写、社交预览图与生成脚本、六边形 Logo，新增 CONTRIBUTING、SECURITY、issue forms 与 PR 模板。
- E2E：新增对账、血缘、数据质量、完成信号、Addax 目录校验、空库初始化等脚本。

### Changed

- 后端升级到 Spring Boot 4.1.2 / Hibernate 7.4 / Jackson 3 / springdoc 3.2；PostgreSQL 与 MongoDB 驱动按要求保持旧版。
- 前端依赖升级到 Vue 3.5.45 / Vuetify 4.3.2 / Vite 8.3.8 / Pinia 4.1 / ESLint 10 / Prettier 3，移除未使用依赖；TypeScript 受 typescript-eslint 上限约束留在 5.9。
- 移除 `etl_source.code`：启动迁移删除该列与依赖视图，采集源按 `id` 与名称标识，`/sources/check-code` 一并删除。
- 退役通用字典维护：移除 `/dicts`、`/param` 接口与前端字典编辑页，改为采集日历、类型映射与系统配置；启动迁移清理废弃字典项。
- 数据库初始化改由应用负责（ADR-0013）：镜像内置 `schema.sql` / `data.sql`，空库首次启动自动建表，docker-compose 不再挂载 initdb 脚本。
- 失败详情抽屉改为视口自适应宽度（85vw，上限 920px）并固定头尾。
- 顶栏搜索、主题、通知与账号移入右侧工具区；账号管理移入系统管理菜单，页脚精简。
- 新增 `SMOKE_TEST_TID`（-1）与健康检查保留 tid（-2），job-report 接受保留负数 tid 并跳过对账/质量/信号副作用。

### Fixed

- 采集状态图标只读最新 `etl_jour` 错误且失败路径无记录的问题（改由失败事实承载）。
- Docker 镜像与宿主机初始化脚本版本错配导致的启动失败 `column s.code does not exist`（issue #125）。
- 失败抽屉固定 560px 导致内容与操作按钮超出视口。
- 顶栏账号按钮样式与导航项不一致、工具区全部挤在左侧。
- Hive `TEXTFILE` 存储格式未映射为 addax 的 `TEXT` writer 格式，textfile 目标端运行期才失败。

### 升级提示

- **破坏性变更**：`etl_source.code` 由启动迁移删除，旧节点仍会查询该列，必须停止所有节点后再升级，不支持滚动升级；回退只能恢复升级前备份。
- 首次启动自动创建 `etl_failure`、`etl_reconcile`、`app_migration`，并回填近 365 天失败事实、清理废弃字典项（日志可见 `Purged N deprecated sys_item ...`）。
- 目标端 `target_type` 现存族名（HDFS/RDBMS），历史 `MYSQL`/`POSTGRESQL`/`SQLSERVER` 仍兼容。
- 作业模板只允许修改非占位符部分，占位符名不可变更。
- 采集完成信号默认关闭，需要时设置 `COLLECTION_COMPLETE_WEBHOOK_URL`（内网地址需同时设置 `COLLECTION_COMPLETE_WEBHOOK_ALLOW_PRIVATE_NETWORK`）。
- Docker 部署请使用与本版本一致的 `docker-compose.yml`，旧 compose 的 initdb 挂载不再使用。

## 4.5.0

### Added

- 新增 MongoDB 采集源：源端适配器 SPI、确定性字段采样、手动字段、`mongodbreader` 作业生成与增量过滤。
- 新增 Elasticsearch 采集源：索引/别名、mapping 与文档采样、Query DSL 过滤、`_source` 与脚本限制。
- 新增告警中心：企业微信、钉钉、飞书、Webhook 与邮件（SMTP）通道，规则路由、投递重试、静默窗口与通道配置加密。
- 采集表详情新增补数 tab：按日期选择、批次进度、逐日状态与错误。
- 新增源级授权：admin / user / guest 三角色与 `user_source_grant` 的 OPERATE 授权，按采集源控制写操作与日志查看。
- 账号资料：姓名、邮箱、备注、创建时间、最后登录与改密时间。
- 经营总览首页，包含健康度、KPI、风险队列、采集量趋势、数据源贡献与规模价值。
- 通知中心入口、首次使用引导、空环境引导与演示环境横幅。
- 系统状态页：集群节点、队列与调度、运行概况、服务信息。
- 品牌外壳与客户白标配置：产品名、副标题、Logo、公司名、支持与文档链接。
- E2E 覆盖：MongoDB/Elasticsearch 表单、告警配置、经营总览、品牌外壳、通知中心、状态页与权限门禁。

### Changed

- `drivers/` 改为隔离类加载器加载（移除 `-Dloader.path`，新增 `-Daddax.drivers.dir`）；HDP/Cloudera standalone Hive JDBC jar 可直接放入，驱动损坏不再阻止应用启动。
- HiveServer2 连接、HDFS 前缀、`defaultFS`、存储/压缩格式下沉到目标端，系统配置不再维护 Hive/HDFS 全局项；目标端无法解析时不再回退 HDFS。
- 新建采集表的存储/压缩默认值来自所选目标端；目标端被删除或被引用时显式报错。
- 采集源身份以 `id` 为准：调度任务 id 使用 `source-<id>`，源级统计按 `sid` 分组，`etl_source.code` 保留为兼容字段。
- 日期变量在作业生成时冻结：`biz_*` 与 `curr_*` 都写入作业 JSON，`addax.sh` 不再注入日期变量；补数按目标日期重新生成。
- 集群页并入系统状态，`/cluster` 重定向到 `/status`。
- 默认主题改为浅色优先，深色保留为一等公民。
- 图表统一为单轴、状态色与分类色分离，并采用通过校验的色板；采集表状态由单字母改为「图标 + 文字 + 颜色」。
- 监控/洞察页失败可见，图表补齐 loading / empty / error 状态。
- 非管理员权限收窄：user 仅可操作被授权的采集源，guest 只读且不能查看日志和作业内容。

### Fixed

- 修复 `/dashboard/fail-top-tables` 查询缺少 `execution_id` 导致的 500。
- 修复 PostgreSQL `int4` 目标端 id 读取错误导致所有调度失败的问题。
- 修复横向柱状图把分类标签格式化成耗时的问题。
- 修复页脚固定定位遮挡页面内容、favicon 指向 `#`、路由标题不更新与重复 `/help` `/dict` 路由。
- 修复通知中心、告警通道按钮换行、代码面板主题与状态标签显示。
- 修复数据源贡献接口返回已格式化数值而非原始行的问题。

### 升级提示

- 首次启动自动创建 `alert_*`、`user_source_grant` 表，并补齐 `users`、`etl_source`、`etl_column`、`etl_execution` 的新列；无需手工迁移。
- 创建告警通道前应设置 `ALERT_SECRET_KEY`；`WECOM_ROBOT_KEY` 与 `alert.wechat.*` 不再读取。
- 现有非管理员账号保持只读，需要管理员在「账号管理 → 授权」中按采集源授予「可操作」。
- `guest` 账号将无法查看采集日志和作业内容。
