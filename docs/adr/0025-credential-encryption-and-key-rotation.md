# ADR-0025: 源/目标凭据落库加密与密钥轮换

- 状态：Accepted
- 日期：2026-12-17
- 关联：ADR-0005（告警通道与 `AlertSecretCipher`）、ADR-0014（主机发行包）、ADR-0020（响应 DTO 与审计脱敏）、ADR-0022（编号迁移）、ADR-0024（执行快照）

> **对既有 ADR 的修订声明**：
> - **部分取代 ADR-0005**：取消“未配置 `ALERT_SECRET_KEY` 时从 `JWT_SECRET` 派生加密密钥并继续运行”的新增写入规则；全平台凭据加密改为统一主密钥与启动期 fail-closed，`JWT_SECRET` 仅保留对存量 `v1:` 告警通道记录的只读兼容解密能力，直至全部迁移完成。
> - **修订 ADR-0020**：`SourceView` 与 `EtlTargetView` 的所有读/写响应均不再返回密码字段或 `PASS_SENTINEL`（`**UNCHANGED**`），统一改为只读布尔字段 `hasStoredPassword`；`**UNCHANGED**` 严格收敛为前端 → 后端的写/测试请求协议值，绝不出现在服务端响应或用户可见 UI 中。
> - **部分取代 ADR-0022**：取消“迁移须向后兼容一个版本以支持集群滚动升级混跑”的约束；本版本沿用 `V0009` / `v4.6.0` / `v4.7.0` 不可逆停机升级先例，禁止新旧版本节点混跑。
> - **修订 ADR-0024**：`etl_execution.job_snapshot` 改为落库前递归脱敏，`job_digest` 统一基于脱敏后的任务 JSON 计算，因而不再对源/目标密码变更或密钥轮换敏感；`GET /tables/{tableId}/addax-job` 升级为带显式 `kind`（`snapshot` | `template`）的结构化响应以严格区分执行快照与任务模板。

## 背景

当前代码库中，仅告警通道配置（`alert_channel.config_ciphertext`）通过 `AlertSecretCipher` 落库加密；其余凭据存在以下安全与运维缺口：

1. **源端密码明文落库且列宽不足**：`etl_source.pass` 为 `varchar(64)`，明文存储 RDBMS、MongoDB、Elasticsearch 采集源密码/AccessKey（非 JDBC 源的 `etl_source.connect_config` 已由 `MongoConnectConfig` / `EsConnectConfig` 禁止写入密码）。AES-256-GCM 密文长度远超 64 字符，落库加密前必须扩列并重建依赖视图 `vw_etl_table_with_source`。
2. **目标端密码明文落库且管理接口未脱敏、源端表单暴露裸 sentinel**：`etl_target.connect_config`（`text` JSON）内 `password` 字段（覆盖 RDBMS、Doris、HDFS/Hive）以明文存储，当前 `EtlTargetService.toView` 对 `admin` 直接返回原始 `connect_config`，`POST /targets`、`PUT /targets/{id}` 直接返回 `EtlTarget` 实体；同时现网 `AddSource.vue` 直接将 `SourceView.pass`（`**UNCHANGED**`）绑定进密码输入框，点击眼睛图标会直接向用户暴露裸 sentinel 字符串，且 `POST /sources/test-connect` 存在通过替换连接地址配合 sentinel 探测已保存密码的隐患。
3. **作业模板、执行快照与临时文件同步暴露明文密码**：`JobContentService` 生成并缓存到 `etl_job.job` 的任务 JSON、ADR-0024 写入 `etl_execution.job_snapshot`（供 `GET /tables/{id}/addax-job` 与 `GET /tables/{id}/executions/{executionId}/job` 查看）均内嵌明文源/目标密码；且 `EtlExecutionPipeline.writeTempJobFile()` 写入的 `job/<date>/*.json` 执行后未清理、`TargetHealthCheckService` 的 HDFS 冒烟临时文件未显式收口文件权限。若只加密 `etl_source` / `etl_target` 而放任这些路径继续保留明文，脱库或宿主机文件泄露仍会直接暴露全部连接密码。
4. **缺少密钥版本与双密钥轮换能力**：现有 `AlertSecretCipher` 的 `v1:<iv>:<ct>` 格式不含密钥标识，只支持单密钥，且在未设 `ALERT_SECRET_KEY` 时回退派生自 `JWT_SECRET`，导致 JWT 签名密钥与静态凭据加密密钥强耦合、修改任一密钥均缺少无损轮换路径。

## 决策

### 1. 统一加密范围与凭据边界

提取通用加密组件 `SecretCipher`，统一承载 `etl_source`、`etl_target` 与 `alert_channel` 的静态凭据加密；同时在 R1 内同步消除 `etl_job`、`etl_execution.job_snapshot` 中的库内明文密码，并收口运行期临时文件生命周期。

| 存储对象 | 涉及字段 | R1 定案处理策略 | 是否参与密钥轮换 |
|---|---|---|---|
| `etl_source` | `pass` | 经 `V0013` 扩列为 `text` 后以 `enc:v2:<keyFp>:...` 加密落库；`connect_config`（jsonb）保持无密约束 | 是 |
| `etl_target` | `connect_config` 内 `password` | 原地加密 JSON 中 `password` 字段值为 `enc:v2:<keyFp>:...`，保留其余结构化字段可读可查 | 是 |
| `alert_channel` | `config_ciphertext` | 统一收归 `SecretCipher`：新写/轮换统一输出 `enc:v2:<keyFp>:...`，只读兼容存量 `v1:<iv>:<ct>` | 是 |
| `etl_job` | `job` | **占位符延迟注入（库内零明文）**：持久化模板仅保留密码占位符，并在校验与合并阶段拦截自定义 plugin config 中的敏感键；真实密码仅在所有配置合并完成后、写临时文件前于内存中按 **JSON AST 节点赋值** 注入 | 否（库内无密文） |
| `etl_execution` | `job_snapshot` | **落库前递归脱敏**：按与 `AuditSanitizer.isSensitiveKey` 同口径递归遍历 JSON 节点，将全部敏感键替换为 `"[REDACTED]"` 得到 `redactedJobJson`，统一基于该份 `redactedJobJson` 计算 `job_digest` 并落库；历史存量快照通过 CLI `--scrub-job-snapshots` 可选幂等清洗 | 否（库内无密文） |
| 运行期临时文件 | `job/<date>/*.json` 与 HDFS 冒烟临时文件 | **执行期临时明文，严格权限与生命周期闭环**：Addax 子进程原生读取可运行 JSON；写盘时强制 `0600` POSIX 权限，子进程退出或启动失败后在 `finally` 块立即删除，同时配合启动/定时清理任务回收异常崩溃残留文件 | 否 |

#### 1.1 `etl_job.job` 延迟绑定与 `reader_plugin_config` / `writer_plugin_config` 敏感键治理

经核查代码库，`JobContentService.buildJob()` 的现有执行顺序为：`StringSubstitutor` 替换主模板 → `mergeReaderPluginConfig` / `mergePluginConfigIntoJob` 合并自定义 `reader_plugin_config` / `writer_plugin_config` → `saveJob()` 落库。现有三个 `SourceAdapter`（`RdbmsSourceAdapter`、`MongoSourceAdapter`、`EsSourceAdapter`）及 `JobContentService` 中，`reader_plugin_config` / `writer_plugin_config` 均用于查询与调优参数（如 `fetchSize`、`query`、`search`、`batchSize`、`preSql`、`postSql`），不存在合法的明文凭据配置需求。若允许自定义插件配置写入 `password` / `accessKey` 等敏感键，则会覆盖占位符并原样落库。

为此定案双层防线：

1. **写入拦截 + 前端前置校验（拦截新保存请求）**：
   - 在采集表创建/更新接口递归检查 `reader_plugin_config` 与 `writer_plugin_config` 所有 JSON 键名；凡命中敏感键集合（与 `AuditSanitizer.isSensitiveKey` 同口径，覆盖 `password`、`passwd`、`pwd`、`pass`、`accessKey`、`secretKey`、`secret`、`token`、`privateKey`、`credential`、`authorization` 等），直接拒绝并返回 `400 Bad Request`。
   - `400` 响应必须明确指出**具体违规键路径**（如 `writer_plugin_config.password`、`reader_plugin_config.accessKey`）并提示「密码等敏感凭据只能填在采集源或目标端配置中」。
   - **保存被拒时数据库保持原状**：原库记录不做任何修改，用户移除敏感键重新保存后才覆盖旧配置。
   - **前端前置校验**：表配置编辑页在保存前执行同口径前置校验并对违规键高亮提示。
   - 该校验仅拦截新保存请求；升级前已落库或经回填/导入残留的历史敏感键由下方渲染兜底与状态页观测共同收口。
2. **历史数据渲染兜底（防静默换密、拒复用旧缓存）与 AST 延迟注入**：
   - `JobContentService.buildJob()` 在合并历史 `reader_plugin_config` / `writer_plugin_config` 时，若检测到遗留敏感键，经单一凭据入口读取实际生效的源/目标端密码，在内存中做**完整字符串精确相等**比较（常量时间 `MessageDigest.isEqual`，不 trim、不忽略大小写、不模糊匹配），比对过程**零副作用**（不写回插件配置、不写日志）：
     - **值与源/目标有效密码严格一致**（冗余副本）：忽略该敏感键、统一走占位符注入，同时输出脱敏 `WARN` 日志（绝不输出原值、不写入任务模板）。
     - **值与源/目标有效密码不一致，或无对应受管凭据**：**严禁静默忽略回退**（避免“能跑但连错账号/口令”的静默漂移）；该表**拒绝渲染且绝不调用 `saveJob()`**（避免留下半成品模板），记录失败事实/执行错误，并将用户可见报错透出至**执行记录与表详情界面**（展示失败原因、具体违规键路径如 `writer_plugin_config.password`、表/对象名及修复步骤「到采集源/目标端确认密码 → 移除该键 → 重新保存」，并注明仅影响该表、其他表照常调度），同时输出脱敏 `WARN`（绝不输出原值）。
   - **拒绝复用含旧明文的缓存模板**：`EtlExecutionPipeline.resolveJobContent()` 命中 `etl_job.job` 缓存前，执行确定性校验——缓存必须非空、所有受管凭据槽位均为预期占位符、且不包含任何违规敏感键（无需模糊猜测是否来自旧版本）；凡不满足则**绝不回退复用旧缓存**，直接触发重渲染或按上述规则拒绝渲染并记录失败事实，向执行记录与表详情界面输出明确动作提示「到采集表重新保存一次以重建模板（或清除该键后保存）」（仅影响该表、其他表照常调度）。
   - 正常源/目标密码槽位在 `etl_job.job` 中始终写入保留占位符（如 `${__ADDAX_SOURCE_PASSWORD__}` / `${__ADDAX_TARGET_PASSWORD__}`）。
   - 真实凭据注入严格发生在 **`EtlExecutionPipeline` 所有配置合并与日期冻结之后、写临时文件之前**，必须解析为 Jackson `ObjectNode` 后按 **JSON AST 节点赋值**（`parameter.put("password", plain)` / `parameter.put("accessKey", plain)`），**严禁使用字符串替换（如 `StringSubstitutor` 或 `String.replace`）**，防止密码中含 `${...}`、双引号 `"` 或反斜杠 `\` 引发二次变量替换或破坏 JSON 结构。
   - **存量 `etl_job` 明文确定性清理与防空白兜底**：`V0013` 升级迁移直接执行 `DELETE FROM public.etl_job;` 彻底清除含停用/低频表在内的全部历史缓存行（见 §10）；同时 `rotate-secrets` 的 `--dry-run` 计数与 `--apply` 亦扫描并清理任何残留的非占位符 `etl_job` 缓存行。清缓存后，已执行过且存在 `job_snapshot` 的表继续优先返回最新执行快照（ADR-0024）；针对 `TableController.getAddaxJob()`（`GET /tables/{tableId}/addax-job`）现状在“无快照且 `getJobContent()` 为空”时会返回 `400 "No job content found"` 的行为，R1 定案**直接复用与执行路径（`resolveJobContent()`）同一套按需渲染与敏感键校验逻辑**（前端请求期间展示加载态，绝不呈现空白）：
     - 渲染成功：写回**仅含占位符（绝不含真实凭据）**的 `etl_job.job` 缓存并直接返回展示；
     - 敏感键冲突被拒：返回带具体键路径与修复步骤的可操作错误（不再返回 `400 "No job content found"`），绝不写回 `etl_job`；
     - 渲染过程本身失败（如连接目标端取 `MAX` 位点失败）：绝不把半成品写回 `etl_job`，返回可读失败原因。

#### 1.2 `etl_execution.job_snapshot` 递归脱敏与 `job_digest` 唯一口径

- 落库前对最终可执行 JSON 进行一次**递归 JSON AST 脱敏**：遍历全部对象与数组节点，凡键名命中 `AuditSanitizer.isSensitiveKey`（含任意插件参数带来的嵌套敏感键），均将其值替换为 `"[REDACTED]"`，生成唯一一份 `redactedJobJson`。
- 核查 `EtlExecutionService.start()` 与 `buildSnapshot()` 原本会各自调用一次 `sha256(job)`；R1 改为**先脱敏得到 `redactedJobJson`，再统一基于这份 `redactedJobJson` 计算一次 `digest = sha256(redactedJobJson)`**，同时写入 `etl_execution.job_digest` 与 `config_snapshot.execution.jobDigest`，并持久化 `etl_execution.job_snapshot = redactedJobJson`。
- 存量历史快照在执行 CLI `--scrub-job-snapshots --apply` 清洗时，同样基于脱敏后的 `redactedJobJson` 同步重算并更新 `etl_execution.job_digest` 与 `config_snapshot.execution.jobDigest`，彻底消除“含明文密码 JSON 的 SHA-256”残留风险，使新旧执行摘要口径完全统一（仓库内仅 `EtlExecutionService` 落库写入、前端 `ExecutionHistory.vue` 仅截断展示，无外部校验依赖）。
- **模板 JSON 与执行快照严格语义分离**：
  - **「采集任务配置（模板）」（`etl_job.job`）**：密码位置存占位符 `${__ADDAX_SOURCE_PASSWORD__}` / `${__ADDAX_TARGET_PASSWORD__}`，代表需运行时注入，不代表实际值；
  - **执行快照（`etl_execution.job_snapshot` / 最近执行任务）**：密码位置存 `[REDACTED]`，**绝不用占位符**（代表“那次执行实际用了什么”的不可变事实记录，不可直接执行，仅供排障与审计）；
  - `GET /tables/{tableId}/addax-job` 升级为结构化响应 `{ "kind": "snapshot" | "template", "job": "<json-string>" }`（同步更新 `AddaxJob.vue` 与单测），由服务端显式标明类型，前端不靠猜、不混展示（详见 §8.3）。
- 由此，`GET /tables/{id}/addax-job` 与 `GET /tables/{id}/executions/{executionId}/job` 彻底不再回显任何明文密码。

#### 1.3 运行期明文临时文件生命周期闭环

- **`EtlExecutionPipeline.writeTempJobFile()`**：写入 `job/<yyyy-MM-dd>/<targetDb>.<targetTable>_<bizDateStr>.json` 时以 `PosixFilePermissions.fromString("rw-------")`（`0600`）创建；在 `runPipelineSteps` 调用 `addaxProcessRunner.run(...)` 的外层 **`finally` 块中立即删除该临时文件**（无论执行成功、失败、租约失效或启动异常）。同时在后端启动阶段及每日切日清理中扫描回收超过最大运行时长或历史日期目录中因 JVM 异常崩溃残留的 `job/` 临时文件。
- **`TargetHealthCheckService.checkHdfsWrite()`**：HDFS 写入冒烟探针通过 `Files.createTempFile("addax-target-check", ".json")` 生成的临时作业文件同样含目标连接参数；统一收口至单一目标解密入口，创建时显式传入 `PosixFilePermissions.asFileAttribute(rw-------)`（`0600`），并维持既有 `finally` 块中的 `Files.deleteIfExists(jobFile)` 清理。

#### 1.4 否定性决策：不采用 Addax 原生 `${enc:...}`，且不提供可执行作业导出

经源码核实与产品拍板，明确以下三项边界结论：

1. **不采用 Addax 原生 `${enc:...}`（无论用于数据库落库还是执行临时文件）**，基于四项源码实测事实：
   - **硬编码密钥与盐值**：`Addax/core/.../EncryptUtil.java`（L72–131）中的 `SECRET_KEY` 与 `SALT` 硬编码在开源源码中，任何拿到密文的人均可直接解开；
   - **固定 IV 暴露密码复用**：AES-GCM IV 固定取 `SECRET_KEY` 前 12 字节（固定 Key + 固定 IV），相同密码产生恒等密文，直接暴露跨源/目标密码复用且破坏 GCM 安全性；
   - **无法纳入平台密钥治理**：不受 `ADDAX_SECRET_KEY` 管控，无法参与双密钥轮换；
   - **非全局解密、会破坏非 RDBMS 插件**：解密逻辑不在 Addax `core` 层，仅存在于 `lib/addax-rdbms` 的 `OriginalConfPretreatmentUtil` 中；`doriswriter`（`DorisKey.java` L117/167）、`mongodbreader`（`MongoUtil.java` L84）与 `elasticsearchreader`（`ESReader.java` L97）均直接透传原值、不解密 `${enc:...}`。
2. **不提供任何含凭据（含明文或 `${enc:...}`）的可执行作业导出按钮或接口**（不保留相关后续 PR）：管理员或维护人员如需手工运行 Addax 作业，直接复制任务配置中的占位符 JSON，人工向相关人员获取密码替换占位符后执行即可。
3. **坚持库内仅存占位符 + 执行期短命临时文件**：数据库 `etl_job.job` 仅存占位符；执行临时文件由后端在内存中按 JSON AST 节点注入真实密码，以 `0600` 权限写盘，Addax 进程结束后在 `finally` 块立即删除并辅以崩溃残留回收。

### 2. 统一加密引擎与密文格式（`SecretCipher`）

新增 `com.wgzhao.addax.admin.security.SecretCipher` 作为唯一加解密内核；原 `AlertSecretCipher` 保留为 JSON 序列化薄封装并委托 `SecretCipher`，不再独立实现密码学逻辑。

- **算法**：`AES/GCM/NoPadding`，256-bit 密钥，12-byte（96-bit）`SecureRandom` 随机 IV，128-bit 认证标签。
- **密文信封格式**：

  ```text
  enc:v2:<keyFp>:<iv_base64>:<ciphertext_with_tag_base64>
  ```

  - **密钥派生**：`DK = SHA-256("addax-secret:v2:" || UTF8(trimmedRawKey))`（32 字节，纯 JDK 21 标准库，零外部依赖，域隔离）。
  - **密钥指纹 `<keyFp>`**：定案采用 **8 位小写十六进制（32-bit）**，公式为 `hex(SHA-256("addax-key-fp:v2:" || DK))[0..8)`。确定性、不可逆、不泄露密钥内容，简洁适配日志、错误定位、Redis 心跳与系统状态页。`<keyFp>` 仅作密钥候选路由提示（集群同时至多加载 2 把密钥，碰撞概率 $2^{-32}$；即便理论上发生碰撞，AES-GCM 128-bit 认证标签校验仍会 fail-closed，绝不会错解出错误明文）。
  - **AAD（附加认证数据）**：`UTF8("enc:v2:" + keyFp)`。对版本前缀与密钥指纹做完整性绑定，防止降级或前缀篡改；不绑定自增主键 `id`，确保新建源/目标在 `INSERT` 落库前即可完成加密（相关残留风险见「影响与安全边界」）。

- **读取路径解析规则（确定性，绝不静默降级）**：
  1. `null` 或空串 `""`：视为空凭据，原样返回，不加密也不报错。
  2. 以 `enc:v2:` 开头：按 `<keyFp>` 精确路由至 `activeKey` 或 `previousKey`；未命中直接抛出 `KEY_MISMATCH`；命中后解码或 GCM 验签失败抛出 `CIPHERTEXT_CORRUPTED`。
  3. 以 `enc:` 开头但不符合 `enc:v2:<8hex>:<b64>:<b64>`：按 `CIPHERTEXT_CORRUPTED` fail-closed 拒绝，绝不当作明文透传。
  4. 以 `v1:` 开头（仅 `alert_channel` 历史密文通道）：只读兼容历史 `AlertSecretCipher` 派生公式 `SHA-256("addax-alert-config:" || legacyKey)`，按顺序尝试 `ALERT_SECRET_KEY`（若已配置），未配置时仅在 `JWT_SECRET` 环境变量显式存在时尝试只读解密并输出 `WARN` 提示执行 `rotate-secrets` 迁移至 `enc:v2`。
  5. 其他无前缀非空字符串（`etl_source.pass` / `etl_target.connect_config.password`）：识别为升级前历史明文，兼容读取；**任何写入操作一律无条件加密为 `enc:v2:<activeKeyFp>:...`**（即便用户输入明文恰好包含 `enc:` 字样，写入侧仍强制封装，不跳过加密）。

### 3. 单一解密入口与全链路调用点收口

新增领域服务 `CredentialCipherService`（配合 `SourceCredentialResolver` / `TargetCredentialResolver`），作为业务层读写源/目标凭据的**唯一合法入口**；禁止控制器、适配器和调度链路直接拿 `EtlSource.getPass()`、`VwEtlTableWithSource.getPass()` 或 `EtlTarget.getConnectConfig()` 原始值建连或拼装作业。

经全仓审计，实现阶段必须全部收口至单一入口的调用点如下：

- **采集源（`etl_source.pass`）**：
  - `SourceRef.of(EtlSource)` 与 `SourceRef.of(VwEtlTableWithSource)`：统一服务 `RdbmsSourceAdapter`、`MongoSourceAdapter`（`MongoClientFactory`）、`EsSourceAdapter`（`EsClientFactory`）的连通性测试、元数据探测与大小写策略探针；
  - `SourceController.testConnect`（`POST /sources/test-connect`）：处理 `sourceId + PASS_SENTINEL` 回查分支并改走单一解密入口；同时执行受管连接字段一致性校验（详见 §8.2）；
  - `SourceController.updateSource` / `SourceService.save`：受管连接字段一致性校验、缺省/空串/sentinel 保留既有密文、新密码加密落库，以及语义级 `passwordChanged` / `connectionChanged` 比对；
  - `RdbmsTargetAdapter`（MySQL 源表 `information_schema.columns` 直连查询，`etlTable.getPass()`）：容易遗漏的跨适配器读源路径，必须改走统一源凭据入口；
  - `JobContentService` / `EtlExecutionPipeline`：模板持久化写入占位符，执行写盘前经单一入口解密并通过 JSON AST 注入。
- **目标端（`etl_target.connect_config.password`）**：
  - `JdbcTargetSupport.resolveTargetConnection`：服务 `RdbmsTargetAdapter`（建表/变更 DDL、元数据、增量 `MAX` 查询）；
  - `RdbmsTargetAdapter.parseConnect`：移除重复 JSON 解析，统一收口到 `JdbcTargetSupport`；
  - `DorisTargetSettings.from`：服务 `DorisTargetAdapter`（JDBC 建表/测试连接与 Stream Load writer 渲染）；
  - `HdfsTargetSettings.from`：服务 `HdfsConnectionManager.openNew`（HiveServer2 JDBC 测试/建表/分区）与 `HdfsTargetAdapter`；
  - `AbstractTargetAdapter.fillConnectionPlaceholders`：RDBMS writer 占位符渲染（模板期写入密码占位符、执行期经 AST 注入明文）；
  - `TargetController` / `EtlTargetService` / `TargetHealthCheckService`：读接口剔除 `password` 并返回 `hasStoredPassword`、人工表单写/测/健康检查入口的受管连接字段一致性校验与 sentinel 回查还原（含 HDFS 冒烟探针）。
- **告警通道（`alert_channel.config_ciphertext`）**：
  - `AlertChannelService`（`create`、`update`、`test`、`decryptConfig`、`toDto`）通过薄封装 `AlertSecretCipher` 委托 `SecretCipher`。

### 4. 密钥来源、启动期 Fail-Closed 与多环境注入

#### 4.1 环境变量定义（定案）

采用平台级独立密钥环境变量，语义覆盖采集源、目标端与告警通道；`ALERT_SECRET_KEY` 仅保留作为存量 `v1:` 告警通道只读迁移过渡变量。

| 环境变量 | Spring 配置项 | 必填 | 默认值 | 用途 |
|---|---|---|---|---|
| `ADDAX_SECRET_KEY` | `addax.secret.key` | **是** | 无（严禁默认值） | 平台主加密密钥，所有新写与轮换均使用该密钥生成 `enc:v2:<activeKeyFp>:...` |
| `ADDAX_SECRET_KEY_PREVIOUS` | `addax.secret.previous-key` | 否 | 空 | 上一代密钥，仅用于密钥轮换过渡期双密钥解密 |
| `ADDAX_SECRET_AUTO_MIGRATE` | `addax.secret.auto-migrate-on-startup` | 否 | **`false`** | 启动期自动迁移开关（默认关闭，见第 6 节） |
| `ALERT_SECRET_KEY` | `ALERT_SECRET_KEY` | 否（废弃） | 空 | 仅用于存量 `v1:` 告警通道的只读兼容解密与 `rotate-secrets` 迁移，不再用于新写入 |

#### 4.2 全局配置错误：启动期 Fail-Closed 与强度校验

应用启动初始化 `SecretCipher` 时执行严格校验；以下任一情形属于**全局密钥配置错误**，必须**立即中止启动并非零退出**（绝不以默认密钥、空密钥、占位符或降级明文启动）：

1. `ADDAX_SECRET_KEY` 未设置或去首尾空白后为空；
2. `ADDAX_SECRET_KEY` 命中占位符模式（如 `CHANGE_ME`、`REPLACE_ME`、`YOUR_SECRET_KEY`、`EXAMPLE`、`<...>` 等，忽略大小写）；
3. `ADDAX_SECRET_KEY` 去首尾空白后长度 `< 32` 字符（推荐 `openssl rand -base64 32` 生成 44 字符 / 256-bit 熵，或 `openssl rand -hex 32` 生成 64 位 hex）；
4. `ADDAX_SECRET_KEY` 为明显低熵弱值（例如：全相同字符如 `aaaa...`、短周期纯重复模式如 `12341234...` / `abcdabcd...`，或去重后不同字符数 `< 10`）；
5. `ADDAX_SECRET_KEY_PREVIOUS` 非空但未通过上述占位符/长度/弱值校验，或与 `ADDAX_SECRET_KEY` 派生结果相同（指纹冲突）。

启动拒绝日志必须包含：
- 所需环境变量名（`ADDAX_SECRET_KEY`）；
- 生成命令示例（`openssl rand -base64 32` 或 `openssl rand -hex 32`）；
- 配置与升级文档路径（`docs/manual/install/04-config.md`、`docs/manual/install/05-upgrade.md`）；
- **绝不输出**非法或缺失变量的实际值。

#### 4.3 多环境密钥注入矩阵

> **代码库核查提示**：当前 `backend/src/main/resources/application.properties` 第 1 行默认 `spring.profiles.active=dev`。因此**绝不能**在 `backend/src/main/resources/` 下的任何 `application*.properties`（含 `application-dev.properties`）中内置默认密钥，否则未显式传 `SPRING_PROFILES_ACTIVE=prod` 的生产实例会静默命中内置密钥。

| 场景 | 密钥注入方式 | 安全约束 |
|---|---|---|
| **生产首次部署（Docker Compose）** | `.env.example` 仅放占位符（如 `ADDAX_SECRET_KEY=CHANGE_ME_RUN_openssl_rand_-base64_32`）与生成命令注释；`docker-compose.yml` 透传 `ADDAX_SECRET_KEY: ${ADDAX_SECRET_KEY:-}` 与 `ADDAX_SECRET_KEY_PREVIOUS: ${ADDAX_SECRET_KEY_PREVIOUS:-}` | 不设默认值；直接用 `.env.example` 启动触发占位符拦截 fail-closed |
| **生产首次部署（主机发行包）** | `scripts/bundle/host/install.sh` 首次安装自动以 `openssl rand -base64 32`（无 `openssl` 时回退 `/dev/urandom`）生成 `ADDAX_SECRET_KEY` 写入 `config/env.sh`，并将文件权限收口为 `0600`；`backend/config/env.template.sh` 同步文档化占位注释 | 重复执行 `install.sh` 升级时不覆盖已有 `config/env.sh` |
| **已有环境升级** | 运维在升级前按指引独立生成并注入 `ADDAX_SECRET_KEY`（Docker `.env` 或主机 `config/env.sh`），保留原 `ALERT_SECRET_KEY` 直至存量 `v1:` 告警通道迁移完成；主机已有 `config/env.sh` 若缺少 `ADDAX_SECRET_KEY`，`install.sh` 强提醒且启动时直接 fail-closed | 升级前备份 DB 与配置；主机补写命令示例见下方 |
| **本地开发与 CI / E2E 测试** | Maven 单元/集成测试通过 `backend/src/test/resources/application.properties`（仅测试 classpath，不打入生产 JAR）或 CI workflow 环境变量注入固定测试密钥；本地 `mvn spring-boot:run` / E2E 通过本地未入库 `.env` 或启动命令环境变量注入仅限开发/测试的固定密钥 | 绝不进入生产 JAR、`.env.example` 与 `docker-compose.yml` 默认值 |
| **Demo 环境（R2 配套）** | 独立 Demo 编排文件/脚本注入带显式 `DEMO_ONLY` 声明的演示密钥 | 与生产 `docker-compose.yml` / `.env.example` 物理隔离，文档明示禁止用于生产 |

**已有主机环境补写 `config/env.sh` 安全命令示例**（先确认未配置，生成随机密钥追加并收口权限 `0600`）：

```bash
ENV_FILE=/opt/app/addax-admin/config/env.sh
if ! grep -q '^export ADDAX_SECRET_KEY=' "$ENV_FILE"; then
  SECRET="$(openssl rand -base64 32)"
  printf "\n# Platform credential encryption key (keep backed up separately from DB dumps)\nexport ADDAX_SECRET_KEY='%s'\n" "$SECRET" >> "$ENV_FILE"
  unset SECRET
  chmod 600 "$ENV_FILE"
fi
```

### 5. 报错语义、单条故障隔离与脱敏红线

严格区分两类故障边界：

- **全局配置错误（启动期 fail-closed）**：密钥缺失、占位符、弱长度/低熵、主旧密钥重复 → 拒绝启动应用或拒绝执行 CLI（退出码 `3`）。
- **单条记录密文故障（运行期隔离）**：某条记录密文损坏或密钥指纹不匹配 → **仅影响涉及该记录的操作**（该源/目标的连接、元数据、采集或单条告警通道发送），**绝不阻塞应用启动，也不拖垮其他正常源、目标与采集表**。

所有运行期与 CLI 报错统一使用结构化错误分类，向用户与日志同时给出**包含人类可读对象名**的可操作定位信息：

| 错误类型 | 触发条件 | 必填定位信息 | 下一步可操作指引 |
|---|---|---|---|
| `KEY_NOT_CONFIGURED` / `KEY_INVALID` | 启动或 CLI 缺少有效 `ADDAX_SECRET_KEY` | 环境变量名、校验失败类别（缺失/占位符/长度不足/弱熵） | 使用 `openssl rand -base64 32` 生成并注入环境变量，参照 `04-config.md` |
| `KEY_MISMATCH` | 密文 `enc:v2:<fp>` 中的 `<fp>` 既不等于 `activeKeyFp` 也不等于 `previousKeyFp`（或历史 `v1:` 未命中 `ALERT_SECRET_KEY`） | 资源类型、ID 与人类可读名称（如 `ETL_SOURCE#12 (核心交易库)`、`ETL_TARGET#3 (ODS-Doris)`、`ALERT_CHANNEL#5 (运维企微群)`）、密文版本与指纹（`v2 / keyFp=a1b2c3d4`）、当前已加载指纹 | 核对 `ADDAX_SECRET_KEY` / 补配 `ADDAX_SECRET_KEY_PREVIOUS` 后执行 `rotate-secrets --apply`，或在界面重新保存密码 |
| `CIPHERTEXT_CORRUPTED` | `enc:*` 格式非法、Base64 损坏或 AES-GCM 认证标签校验失败 | 资源类型、ID 与人类可读名称、密文版本前缀（不含密文主体） | 检查该记录是否被手工篡改，可在界面重新填写保存密码或按回滚流程从备份恢复 |

**脱敏红线**：任何异常消息、HTTP 响应、日志、审计记录（`audit_event`）、系统状态页与 CLI 输出，**严禁回显明文密码、密钥原文或密文主体**（仅允许输出版本号与 8 位十六进制 `keyFp`）。

### 6. 滚动升级边界、存量兼容与回滚策略

#### 6.1 禁止新旧节点混跑与统一升级顺序

旧版本二进制无法识别 `enc:v2:...` 前缀，会把整串密文直接当作数据库密码发起认证，导致源/目标大面积认证失败甚至数据库账号被锁定；同时 `V0013` 需要变更 `etl_source.pass` 列类型并重建 `vw_etl_table_with_source`。

本决策**显式取代 ADR-0022 关于“迁移须向后兼容一个版本以支持滚动升级混跑”的约束**（沿用 `V0009`、`v4.6.0`、`v4.7.0` 不可逆停机升级先例）：**禁止新旧节点混跑，必须在停机窗口统一升级**。

**既定统一升级顺序**：

```text
停全部旧节点 → 备份数据库与配置 → 确认密钥可用 → 启动新版本 → 执行迁移 CLI → 验证 → 上线
```

> 说明：新版本启动后兼容读取尚未迁移的存量明文与历史 `v1:` 告警密文，因此可在新版本启动并核对健康状态后执行 `rotate-secrets --apply`；因 CLI 支持不启动 Web 容器独立离线运行（见第 7 节），运维亦可在启动新版本前离线执行，两种方式均满足「迁移写入前零旧节点在线」。

#### 6.2 启动自动迁移默认关闭与混跑防护

- `ADDAX_SECRET_AUTO_MIGRATE`（`addax.secret.auto-migrate-on-startup`）**默认关闭（`false`）**。
- **默认关闭时**：应用启动仅执行**基于列前缀的只读统计（零解密）**。若检测到存量明文或历史 `v1:` 密文，启动正常完成，并在启动日志（`WARN`）与系统状态页强提示待迁移数量及 `bin/service.sh rotate-secrets --apply` 命令，**绝不自动改写数据库**。
- **显式开启时（`true`）**：与 CLI `rotate-secrets --apply` **共用同一幂等迁移核心**，但在写库前必须同时满足两道防线：
  1. **Redis 活跃节点混跑防护**：扫描 `WorkerHeartbeatService` 的活跃节点心跳（`addax:worker:*`），校验非本节点的在线节点均携带新版本能力字段（`secretCipherVersion >= 2`）；若检测到任意旧版本节点在线（缺少该字段）或 Redis 不可达无法确认，**立即拒绝执行自动迁移并输出 `ERROR` 告警**，应用维持只读兼容模式继续启动，由运维停净旧节点后执行 CLI。
  2. **PostgreSQL 咨询锁**：复用与 `SchemaMigrationRunner` 同类的 PostgreSQL advisory lock，确保多节点同时启动时仅有一个节点执行迁移。

#### 6.3 单向升级、密钥独立保管与唯一回滚路径

- **单向升级**：一旦任意凭据以 `enc:v2:` 落库，不支持直接降级回旧版本二进制包；**升级前数据库与配置备份是唯一回滚手段**。
- **密钥独立保管**：`ADDAX_SECRET_KEY`（以及迁移期旧 `ALERT_SECRET_KEY`）必须**独立于数据库备份文件**单独保管与交接（如密钥管理服务、密码保险库或独立离线加密介质），禁止与 `pg_dump` 文件存放在同一备份包中，避免备份泄露同时暴露密文与密钥。
- **固定回滚顺序**：

  ```text
  停新版本 → 确认密钥可用 → 恢复数据库与配置 → 启动旧版本
  ```

  （其中「确认密钥可用」指确认升级前归档的 `env.sh` / `.env` 及旧 `ALERT_SECRET_KEY`、`JWT_SECRET` 完整可用，确保回退后历史告警通道与会话配置可恢复。）

#### 6.4 单条原子迁移与失败原地止损

迁移与轮换核心按**单条记录独立事务**更新：

- 任一条记录因配置 JSON 非法、密文损坏或密钥不匹配而失败时，**该条事务立即回滚保持原状**（绝不产生半损坏数据），记录资源类型、ID、名称、密文版本/指纹及脱敏原因，不阻塞其余正常记录的读取与采集；
- 成功记录已提交，修复失败记录（或在界面重存密码 / 补配旧密钥）后重新执行 `rotate-secrets --apply` 即可幂等续跑。

### 7. 离线迁移与密钥轮换 CLI 及五步轮换流程

#### 7.1 CLI 规格（参照 `PasswordResetCli`，全仓统一命名为 `rotate-secrets`）

在 `AdminApplication.main` 入口拦截 `--rotate-secrets`（别名 `rotate-secrets`），并由 `scripts/service.sh rotate-secrets [...]` 透传；参照 `PasswordResetCli`，不启动 Spring Web 容器、Redis、Flyway 或定时调度，直接复用 `StandardEnvironment` 读取外部 `application.properties`、`config/env.sh` 与环境变量，支持停机离线独立运行，也支持在线运行（共用同一 PostgreSQL advisory lock 互斥）。

- **保守默认（默认 dry-run）**：不传 `--apply` 时默认仅做只读扫描与可解密性演练，输出各表待迁移/待轮换/已最新/失败数量及失败记录定位（含对象类型、ID、名称），**绝不写库**。
- **命令行参数表**：

  | 参数 | 默认值 | 语义 |
  |---|---|---|
  | `--dry-run` | 开启（默认行为） | 显式声明只读演练，不修改任何数据库记录；输出各表待迁移/待轮换/已最新/失败计数及残留非占位符 `etl_job` 缓存条数 |
  | `--apply` | 关闭 | 显式确认写入数据库（加密明文、迁移 `v1:`、将旧 `keyFp` 重加密为当前 `activeKeyFp`，并扫描删除任何残留的非占位符 `etl_job` 缓存行） |
  | `--json` | 关闭 | 以结构化 JSON 输出各表统计、活跃/旧指纹与失败明细，便于脚本与 CI 解析 |
  | `--scope=all\|source\|target\|alert` | `all` | 限定凭据加密/轮换对象范围，便于定位后定向重试 |
  | `--scrub-job-snapshots` | 关闭 | 显式开启对历史 `etl_execution.job_snapshot`（近 30 条未清空记录）执行幂等递归脱敏（与 `AuditSanitizer.isSensitiveKey` 同口径）；默认不执行。配合 `--dry-run` 时先输出待清理的历史快照条数；配合 `--apply` 时按单条原子事务原地写回脱敏后的 `redactedJobJson`，**并同步基于该 `redactedJobJson` 重算并更新 `etl_execution.job_digest`（及 `config_snapshot.execution.jobDigest`）**，消除库内残留“含明文密码 JSON 的 SHA-256”被离线爆破弱口令的风险（历史记录的 `job_digest` 将随之更新并与 §1.2 新执行口径完全一致；仓库内仅 `EtlExecutionService` 落库写入、无外部契约依赖）。文档、CLI `--help` 与 `--apply` 输出均须显式提示「**历史快照脱敏不可逆（原明文密码无法通过重跑恢复）**」及「升级前 `pg_dump` 备份仍保留历史明文，需按组织备份保留期限一并清理或过期销毁」 |
  | `-h`, `--help` | — | 打印用法与参数说明 |

- **幂等与断点重跑**：目标字段已是 `enc:v2:<activeKeyFp>:...` 的记录（及已完成脱敏的历史 `job_snapshot`）自动判为 `SKIPPED_CURRENT` 跳过；重复执行或修复单条失败后重跑结果完全幂等。
- **审计记录**：`--apply` 结束后参照 `PasswordResetCli` 以 best-effort 写入一条 `audit_event`（`actor_type='SYSTEM'`、`actor_username='cli'`、`action='SECRETS_ROTATED'`、`severity='CRITICAL'`），`metadata` 仅含 `activeKeyFp`、各表处理计数、是否开启 `scrubJobSnapshots` 与失败计数，严禁含凭据或密钥。
- **退出码**：
  - `0`：全部成功（dry-run 零失败，或 `--apply` 全部待处理记录——含可选 `--scrub-job-snapshots`——成功/已最新）；
  - `1`：部分记录失败（已完成可用记录，失败记录保持原状并已输出对象类型、ID、名称与脱敏原因，可修复后幂等重跑）；
  - `2`：CLI 参数错误；
  - `3`：全局配置、密钥校验失败或数据库连接错误。

#### 7.2 上线后密钥轮换标准五步流程

适用于单节点与多节点 HA 集群；任一步失败均不破坏现有凭据可读性：

1. **备份**：备份 PostgreSQL 数据库与所有节点当前配置文件（`env.sh` / `.env`），密钥与 DB 备份分开保管。
2. **配新旧密钥**：生成新主密钥作为 `ADDAX_SECRET_KEY`，将原主密钥移至 `ADDAX_SECRET_KEY_PREVIOUS`；全集群节点同步更新环境变量并重启（此阶段所有节点均以新密钥写、新旧双密钥读；在「系统状态」页核对所有在线节点 `activeKeyFingerprint` 已全部切换为新指纹）。
3. **重写数据**：先执行 `bin/service.sh rotate-secrets`（默认 dry-run）核对待轮换条数且零解码失败；再执行 `bin/service.sh rotate-secrets --apply` 将全部旧指纹密文（及残留明文/`v1:`）重写为新指纹。若返回退出码 `1`，按输出定位修复单条记录后幂等重跑。
4. **验证**：再次执行 `bin/service.sh rotate-secrets`（dry-run）确认待轮换数与失败数均为 `0`；在「系统状态」页确认活跃指纹为新值、旧指纹记录数为 `0`；抽检采集源测试连接、目标端测试连接与告警通道测试发送。
5. **移除旧密钥**：清除所有节点的 `ADDAX_SECRET_KEY_PREVIOUS` 并重启；确认「系统状态」页显示无旧密钥且各节点指纹一致。

### 8. 接口契约、密码栏交互与模板/快照展示规范（修订 ADR-0020 / ADR-0024）

#### 8.1 读/写接口契约：响应零密码零 sentinel，统一返回 `hasStoredPassword`

**总原则**：已保存密码永不回传前端、永不渲染；`PASS_SENTINEL`（`**UNCHANGED**`）严格只作为**前端 → 后端的写/测试请求协议值**，任何服务端响应与任何用户可见 UI 均**绝不出现**密码明文、密文或 `**UNCHANGED**`。

- **所有读接口与写接口返回值**：
  - **采集源（`SourceView`，覆盖 `GET /sources`、`GET /sources/enabled`、`GET /sources/{id}` 及 `POST /sources` 等返回值）**：彻底删除 `pass` 字段，改为返回只读布尔 `hasStoredPassword`（`true` 表示库内已存非空密码，`false` 表示无密码如免密库）。列表接口绝不返回任何密码字段。
  - **目标端（`EtlTargetView`，覆盖 `GET /targets`、`GET /targets/{id}` 及 `POST /targets`、`PUT /targets/{id}` 返回值）**：直接从 `connect_config` JSON 中**省略 `password` 键**（不返回明文、密文或 sentinel），同时补充只读布尔 `hasStoredPassword`；非 `admin` 维持现有 `PUBLIC_CONNECT_KEYS` 白名单裁剪。列表接口同样绝不返回任何密码字段。
- **写入语义契约表**：

  | 操作 | 提交的密码值 | 后端语义 |
  |---|---|---|
  | **新增**（`POST /sources`、`POST /targets`） | `**UNCHANGED**`（sentinel） | 一律返回 `400 Bad Request`，提示「新建时必须填写密码」 |
  | **新增**（`POST /sources`、`POST /targets`） | 缺省、`null` 或空串 `""` | **所有源/目标类型统一视为无密码（合法）**（支持 trust-auth PostgreSQL、免密 Doris/Hive/Mongo/ES 及本地开发环境），落库后 `hasStoredPassword = false`；注：MongoDB / Elasticsearch 源既有的引擎认证配对约束（`MongoConnectConfig.validate` / `EsConnectConfig.validate` 及前端 `AddSource.vue` 同口径前置校验：「用户名与密码必须同时填写或同时留空」）不受影响 |
  | **新增**（`POST /sources`、`POST /targets`） | 非空新密码 | 加密为 `enc:v2:<activeKeyFp>:...` 落库 |
  | **更新**（`PUT /sources/{id}`、`PUT /targets/{id}`） | 缺省、`null`、空串 `""` 或 `**UNCHANGED**` | 若受管连接字段未变更（或库中原 `hasStoredPassword = false`），一律按**保留原库值**处理（本表单不支持把已有密码改为空，也不因空串误清空）；若库中原 `hasStoredPassword = true` 且任一受管连接字段变更，直接返回 `400`（见 §8.2） |
  | **更新**（`PUT /sources/{id}`、`PUT /targets/{id}`） | 非空新密码 | 重新加密为 `enc:v2:<activeKeyFp>:...` 落库；与解密后的现存明文比对计算语义级 `passwordChanged` / `connectionChanged`（避免 AES-GCM 随机 IV 导致误判） |

- **`alert_channel`**：保持现有 `AlertConfigMasker`（`******`）与 `toDto` 中单条 `_decryptError` 隔离行为；`_decryptError` 文案升级为结构化可操作提示（含通道 ID、通道名称、版本/指纹与处理指引）。

#### 8.2 受管连接字段变更拦截与测试连接契约（全角色统一禁止改址复用旧密码）

为彻底封堵借测试连接、健康检查或保存操作将已保存密码外泄至任意外部主机的风险，**全角色（含 `admin`）统一执行以下防线**：当库中原记录 `hasStoredPassword = true` 时，只要请求中的任一「受管连接字段」与库内已保存记录不一致，**一律禁止复用已保存密码**，必须重新输入非空新密码（库中原为空密码 `hasStoredPassword = false` 的免密源/目标修改地址不触发）。

- **按源/目标类型的受管连接字段清单**：

  | 类型 | 受管连接字段（任一变更且原 `hasStoredPassword = true` 时须重输密码） | 典型非受管字段（变更不触发重输密码） |
  |---|---|---|
  | 采集源 · RDBMS（`etl_source`） | `url`、`username` | `name`、`startAt`、`calendar`、`maxConcurrency`、`prerequisite`、`preScript`、`insightConfig`、`remark`、`enabled` |
  | 采集源 · MongoDB（`etl_source`） | `url`、`username`、`connect_config.address`、`connect_config.authDb` | `connect_config.options`、`connect_config.database` 及上述非连接字段 |
  | 采集源 · Elasticsearch（`etl_source`） | `url`、`username`、`connect_config.endpoints` | `connect_config.options`（如 `scroll`、`searchType`）及上述非连接字段 |
  | 目标端 · RDBMS（`etl_target`） | `connect_config.url`、`connect_config.username` | `name`、`code`、`remark`、`enabled`、`isDefault` |
  | 目标端 · Doris（`etl_target`） | `connect_config.url`（及派生 `serverUrl`）、`connect_config.loadUrl`、`connect_config.username` | `batchSize`、`flushInterval`、`flushQueueLength`、`loadProps`、`remark` |
  | 目标端 · HDFS / Hive（`etl_target`） | `connect_config.url`（HiveServer2 JDBC URL）、`connect_config.username`、`connect_config.defaultFS`、`connect_config.enableKerberos` 及 `connect_config.hadoopConfig` 中指向主机或认证身份的键（如 `principal`、`kerberosPrincipal`、`hadoop.security.authentication` 等） | `storageFormat`、`compressFormat`、`hdfsPrefix`、`hdfsSitePath`、`driverClassName`、`driverPath`、`remark` |

- **后端拦截范围（严格区分人工表单入口 vs 后台/无表单路径）**：
  - **人工表单写/测入口（全部强制拦截）**：
    - `PUT /sources/{id}`、`PUT /targets/{id}`
    - `POST /sources/test-connect`、`POST /targets/test-connect`
    - `POST /targets/health-check`、`POST /targets/health-check/plan`、`POST /targets/health-check/items/{key}`（`TargetController` 全部 3 个携带前端表单 payload 的健康检查入口）
    - 拦截规则：当库中原记录 `hasStoredPassword = true`、任一受管连接字段与库内不一致且密码未提交非空新值（缺省、`null`、`""` 或 `PASS_SENTINEL`）时，直接返回 `400 Bad Request` 及提示「地址或账号已变更，请重新输入密码后再保存/测试」；新建无 `id` 请求提交 `PASS_SENTINEL` 一律返回 `400` 提示「新建时必须填写密码」。
  - **非表单路径（不重复校验）**：`POST /targets/{id}/test-connect`（无表单 payload，直接按 ID 读库测试）与后台定时健康检查/采集探测（直接读库中已保存配置，写入入口已完成拦截），避免误报 `400`。
- **测试连接 4 种状态与凭据来源文案**（后端保持原有返回类型 `Boolean` / `204`，凭据来源文案由前端按当前表单状态展示）：
  1. **新建且已填密码**：使用表单密码测试（新建提交 sentinel 返回 `400` 提示「新建时必须填写密码」）；
  2. **编辑、受管连接字段未变更且密码留空（`hasStoredPassword = true`）**：前端发送 `sourceId`（或 `targetId`）+ `PASS_SENTINEL`，后端按 ID 经单一解密入口取库内已保存密码测试，界面明确提示「将使用已保存的密码测试连接」；
  3. **编辑且已输入新密码**：直接使用新密码测试、不读库内密码，测试成功提示「使用当前输入的新密码测试成功，保存后生效」；
  4. **编辑、任一受管连接字段已变更且密码留空（`hasStoredPassword = true`）**：前端直接禁用测试/健康检查与保存按钮并提示，后端同步拦截返回 `400`。
- **前端 `AddSource.vue` 与 `target.vue` 统一密码栏交互契约**（修复 `AddSource.vue` 将 `**UNCHANGED**` 绑进输入框且点眼睛可见的缺陷，`target.vue` 对齐同口径）：
  1. **初始空值与精准文案**：打开编辑表单时密码输入框初始为空串 `""`；根据 `hasStoredPassword` 渲染 placeholder：`true` 显示「已保存密码，留空表示不修改」，`false` 显示「未设置密码，留空则无需填写」；新建表单统一显示「请输入密码（无密码可留空）」；下方固定 hint 为「出于安全考虑不回显已保存密码」。MongoDB / Elasticsearch 源表单保持与后端同口径的认证配对前置校验（「用户名与密码必须同时填写或同时留空」，编辑态未触发改址重输且 `hasStoredPassword = true` 时视为已有密码）。
  2. **眼睛 icon**：输入框为空时隐藏或禁用；仅用户输入新密码后可切换显示，且**只显示本次新输入内容**；保存、取消或重新打开表单时复位为隐藏。
  3. **修改、清空与撤销**：输入非空新密码视为修改，同时提供「撤销修改」按钮；清空输入框（含删掉刚输入的新密码或点击「撤销修改」）回到“未修改、保留原密码”状态，绝不清空库中密码。
  4. **实时防呆与精确解除条件**：编辑表单记录初始受管连接字段；当 `hasStoredPassword = true`、任一受管连接字段变更且密码框为空时，立即在密码框下方显示「地址或账号已变更，请重新输入密码后才能保存或测试」，并**同时置灰禁用保存与测试/健康检查按钮**；**解除条件定死为“密码框输入了非空新值”**（严禁仅因“获得焦点”就解除禁用与提示）；若用户输入后又清空，立即恢复提示与置灰禁用。

#### 8.3 模板 JSON 与执行快照展示分离（`AddaxJob.vue`）

- `GET /tables/{tableId}/addax-job` 返回结构化对象 `{ "kind": "snapshot" | "template", "job": "<json-string>" }`，由服务端显式标明来源，前端 `AddaxJob.vue` 不再猜测类型：
  - `kind == "snapshot"`：面板标题与语义标签展示为「最近执行快照（不可直接执行）」，密码位置为 `[REDACTED]`，标注仅供排障与审计；
  - `kind == "template"`：面板标题与语义标签展示为「采集任务配置（模板）」，密码位置为 `${__ADDAX_SOURCE_PASSWORD__}` / `${__ADDAX_TARGET_PASSWORD__}`，提示手工执行前需替换占位符。
- 模板面板与快照面板顶部固定提示统一为：「密码不会出现在任何页面、复制内容和执行快照中；如需手工执行，请复制任务配置，把占位符替换为实际密码后使用」。
- 保留现有「复制」按钮，仅复制当前 `kind` 对应的脱敏或占位符文本（绝不含凭据）；**不提供任何含凭据的可执行作业导出按钮或接口**。

### 9. 可观测性与系统状态页（零解密开销）

1. **启动日志**：启动成功时打印一行非敏感摘要（`activeKeyFp`、`previousKeyFp`、`autoMigrateEnabled` 以及各表按前缀统计的已加密/旧密钥/历史 `v1`/明文/格式异常数量）；若存在未迁移项，附带 `bin/service.sh rotate-secrets --apply` 命令提示。
2. **系统状态页只读接口与鉴权规则顺序**：
   - 新增 `GET /system/encryption-status`，仅限 `admin` 访问。
   - **关键配置位置**：在 `SecurityConfiguration` 中，`.requestMatchers(HttpMethod.GET, "/system/encryption-status").hasAuthority("admin")` **必须配置在**宽泛规则 `.requestMatchers(HttpMethod.GET, "/**").authenticated()` **之前**（与现有 `/audit-events` 规则保持一致，遵循 first-match-wins；注：本仓库使用 `.hasAuthority("admin")` 而非 `hasRole("ADMIN")`）。
   - 前端 `frontend/src/views/status.vue` 按管理员角色条件渲染「凭据加密状态」卡片，非管理员不发起该请求。
3. **严格零解密开销与一键复制命令**：
   - 状态接口**绝不调用任何 `Cipher.doFinal()` 解密操作**，仅读取内存中的 `activeKeyFp` / `previousKeyFp` 与数据库列前缀分布统计（通过 SQL 或纯字符串前缀解析 `enc:v2:<fp>:` / `v1:` / 非空无前缀 / 非法 `enc:*`），返回：
     - `activeKeyFingerprint`、`previousKeyConfigured`、`previousKeyFingerprint`、`autoMigrateEnabled`；
     - 按 `etl_source`、`etl_target`、`alert_channel` 分组的：`totalWithSecret`、`currentKeyCount`、`previousKeyCount`、`otherKeyCount`（未知指纹）、`legacyV1Count`、`plaintextCount`、`invalidFormatCount`；
     - **`legacyPluginSecretTableCount`**：递归静态解析 `etl_table.reader_plugin_config` 与 `writer_plugin_config` 的 JSON 键名（含嵌套对象内的敏感键，同 `AuditSanitizer.isSensitiveKey` 口径），统计“仍含敏感键的表数”（零解密、仅 `admin` 可见）；计数 `> 0` 时，同一「凭据加密状态」卡片直接提供**带筛选条件的直达入口**，跳转到对应含敏感键的采集表列表，方便管理员逐表查看并移除敏感键（无需新增页面）；
     - 若本次进程内执行过自动迁移，附带非敏感摘要（时间、成功数、失败数及失败记录定位列表，含 ID 与对象名称）；
   - 当存在待迁移明文、历史 `v1`、旧/未知指纹或异常记录时，状态页卡片高亮提醒并直接展示**可一键复制**的 `rotate-secrets` 命令（如主机 `bin/service.sh rotate-secrets --apply` / Docker 对应执行命令）与文档指引。
4. **多节点 HA 指纹一致性（仅 `admin` 可见，定案）**：
   - 在 `WorkerHeartbeatService.WorkerInfo` 中新增非敏感字段 `secretCipherVersion`（`int`）与 `secretKeyFingerprint`（8 位十六进制）。
   - `GET /cluster/nodes` 保持全员登录可读，但在 `ClusterController` 组装返回 DTO 时显式按 `authzService.isAdmin()` 裁剪：仅对 `admin` 输出 `secretKeyFingerprint` 与 `secretCipherVersion`，非管理员响应中**直接不输出（省略这两个字段）**，确保接口验收断言稳定。
   - 当系统状态页检测到在线节点指纹不一致时，向管理员标红提示轮换尚未全集群同步。

### 10. 数据库迁移（ADR-0022）

经核查当前 `master` 分支迁移链最新文件为 `V0012__user_password_change_required.sql`（`V0011` 为 `V0011__node_concurrency_weights.sql`），因此本特性顺序编号为 **`V0013`**，保持 `V0001__baseline.sql` 不可变。

经核查 `SchemaMigrationRunner.java`（L91–L146），整个编号迁移链与末尾的 `EtlTableView.reconcile(connection, statement)` 在**同一个 PostgreSQL 事务**及同一 `pg_advisory_xact_lock` 锁内执行；视图被 `DROP` 后其注释查询返回 `null`，`reconcile` 必然在提交前重建视图并写回最新指纹注释。

因此 `V0013` 定案为**纯 SQL 迁移文件** `backend/src/main/resources/db/migration/V0013__widen_source_pass_for_encryption.sql`：

```sql
-- Widen etl_source.pass from varchar(64) to text so AES-256-GCM ciphertexts fit.
-- Drop dependent view first; SchemaMigrationRunner invokes EtlTableView.reconcile()
-- in the same transaction right after versioned migrations to recreate it.
drop view if exists public.vw_etl_table_with_source;
alter table public.etl_source alter column pass type text;

-- Deterministically purge legacy cached job templates containing plaintext credentials
-- (including disabled/low-frequency tables). etl_job.job is NOT NULL and no table holds
-- an inbound foreign key referencing etl_job; active tables re-render placeholder
-- templates lazily on next refresh or execution.
delete from public.etl_job;
```

> **清空 `etl_job` 选型说明**：经核查 `V0001__baseline.sql`（L307–310、L2105），`public.etl_job.job` 约束为 `NOT NULL`（故不可 `SET job = NULL`），且全库没有任何表的外键指向 `etl_job`；同时 `JobContentService.isCacheValid`、`saveJob` 与 `EtlExecutionPipeline.resolveJobContent` 均已原生支持 `etl_job` 行缺失时现场渲染并新建缓存。因此 `DELETE FROM public.etl_job;` 是最安全且彻底的确定性清理方案，杜绝停用或低频表长期在库内残留明文密码。

配套同步更新 `EtlSource.java` 中 `@Column(name = "pass", columnDefinition = "text")`（移除 `length = 64`）。`etl_target.connect_config` 与 `alert_channel.config_ciphertext` 均已为 `text`，无需扩列。

### 11. 文档交付清单（中英双语同步）

R1 实现 PR 必须同步更新以下中英文安装、升级与运维文档，覆盖四类场景（生产首次部署、已有环境升级、本地开发、Demo 环境）及独立密钥保管、停机升级顺序、回滚顺序与五步轮换流程（全文统一使用 `rotate-secrets` 命令名）：

- `README.md` 与 `README_en.md`（安全特性说明与快速启动必填环境变量提示）
- `.env.example`、`docker-compose.yml`、`backend/config/env.template.sh`、`scripts/bundle/host/install.sh`、`scripts/service.sh`
- `docs/manual/install/01-docker.md`（Docker 密钥生成、注入与 fail-closed 行为）
- `docs/manual/install/02-host.md` 与 `scripts/bundle/host/README.md`（主机首次安装自动生成、已有升级补写 `config/env.sh` 命令、权限 `0600`、`bin/service.sh rotate-secrets`）
- `docs/manual/install/03-source.md`（本地开发与源码构建密钥配置，说明与生产隔离）
- `docs/manual/install/04-config.md`（`ADDAX_SECRET_KEY`、`ADDAX_SECRET_KEY_PREVIOUS`、`ADDAX_SECRET_AUTO_MIGRATE` 及 `ALERT_SECRET_KEY`/`JWT_SECRET` 废弃说明）
- `docs/manual/install/05-upgrade.md`（升级前备份提醒；**密钥独立于 DB 备份保管**与**升级前 `pg_dump` 备份仍含历史明文、需按组织备份保留期限妥善清理或过期销毁**并列说明；禁止混跑与统一升级顺序；单向升级与固定回滚顺序；上线后五步轮换手册；`--scrub-job-snapshots` 不可逆说明及**清洗后历史执行 `jobDigest` 变化属预期行为**提示）
- `docs/manual/operations/01-monitoring.md` 与中英文 `docs/manual/operations/02-troubleshooting.md`（系统状态页凭据加密卡片解读、多节点指纹漂移排查、三类错误定位与修复步骤，并与中英文 `05-upgrade.md` 并列说明 **`--scrub-job-snapshots --apply` 后历史执行 `jobDigest` 变化属预期行为、非作业被篡改**）
- `docs/demo/demo-script.md`（Demo 环境独立密钥说明，与 R2 衔接）

### 12. 测试与验收矩阵

| 类别 | 关键验收用例 |
|---|---|
| 加解密与信封格式 | `enc:v2:<keyFp>` 加解密往返；每次加密生成新随机 IV；修改 `<keyFp>`（AAD 校验失败）或密文任意字节触发 `CIPHERTEXT_CORRUPTED`；未知 `enc:v9:...` fail-closed；空串/`null` 原样透传；历史明文兼容读；历史 `v1:` 告警通道兼容读（`ALERT_SECRET_KEY` 及显式 `JWT_SECRET` 回退告警） |
| 启动期 Fail-Closed | 缺失 `ADDAX_SECRET_KEY`、占位符、长度 `< 32`、全相同/重复模式/低熵弱值、`PREVIOUS == ACTIVE` 均拒绝启动且日志给出环境变量名、生成命令与文档路径，绝不打印密钥值 |
| 单一解密入口覆盖 | RDBMS/Mongo/ES 采集源测试连接、列库表、建作业；`RdbmsTargetAdapter` MySQL 源元信息直连；RDBMS/Doris/HDFS 目标测试连接、健康检查（含 HDFS 冒烟探针）、DDL、`MAX` 位点、建作业；`AlertChannelService` CRUD 与测试发送 |
| 接口脱敏、密码栏 UX 与测试连接防线 | `GET /sources`、`GET /sources/{id}`、`GET /targets`、`GET /targets/{id}` 及 `POST/PUT` 响应均不返回密码字段或 `**UNCHANGED**`，仅返回按 ADR-0020 角色裁剪的只读布尔 `hasStoredPassword`；`AddSource.vue` 与 `target.vue` 密码框初始为空、新建显示「请输入密码（无密码可留空）」、编辑按 `hasStoredPassword` 显示精准 placeholder 与固定 hint，空值时眼睛隐藏/禁用、输入新密码后可切换显示且提供「撤销修改」、保存/取消/重开复位隐藏，任何页面不出现 `**UNCHANGED**` 或 `enc:` 密文；所有源/目标类型新建提交缺省/`null`/空串均合法且 `hasStoredPassword = false`（保留 Mongo/ES 既有的「用户名与密码必须同时填写或同时留空」前后端同口径配对校验），新建提交 sentinel 返回 `400` 提示「新建时必须填写密码」；`PUT` 留空/缺省/sentinel 保留原密码且不清空库中密码；测试连接 4 种状态全部通过（未修改留空用已保存密码并提示、输入新密用新密码并提示保存后生效、清空/撤销回到已保存密码、受管连接字段变更且原 `hasStoredPassword = true` 时留空在前端置灰禁用保存与测试/健康检查按钮且仅输入非空新值才解除，后端 `PUT /sources/{id}`、`PUT /targets/{id}`、`POST /sources/test-connect`、`POST /targets/test-connect`、`POST /targets/health-check`、`/health-check/plan`、`/health-check/items/{key}` 全部拦截返回 `400`，全角色无例外，原免密记录改址与非表单后台/ID 测试不误报）；`SourceController` 与 `TargetController` 语义级 `passwordChanged` 准确且审计快照无明文 |
| 作业模板、快照与临时文件 | `reader_plugin_config`/`writer_plugin_config` 含敏感键时保存返回 `400`（含具体键路径如 `writer_plugin_config.password`）且原库记录保持原状，前端前置校验高亮提示；历史遗留敏感键在内存中与源/目标有效密码做常量时间完整字符串精确相等比对（不 trim、不忽略大小写、零副作用），一致时忽略并输出脱敏 `WARN`，不一致时拒绝渲染且绝不调用 `saveJob()`，将键路径与修复步骤透出到表详情与执行记录界面（不影响其他表）；`resolveJobContent()` 校验缓存非空、凭据槽位均为预期占位符且无违规敏感键，不满足时绝不复用旧缓存并输出明确重建提示；`GET /tables/{tableId}/addax-job` 返回 `{kind, job}` 结构化响应，`AddaxJob.vue` 严格区分模板（仅含占位符）与执行快照（仅含 `[REDACTED]`）且不混展示，面板顶部展示固定提示、复制内容不含凭据；确认无任何含凭据的可执行作业导出按钮或接口；含 `${...}` / `"` / `\` 的特殊密码经 JSON AST 注入后 JSON 仍合法；`EtlExecutionPipeline` 与 HDFS 冒烟临时文件权限均为 `0600`、不写 `${enc:...}` 并在 `finally` 立即删除；`etl_execution.job_snapshot` 递归脱敏覆盖任意嵌套敏感键；`job_digest` 与 `config_snapshot.execution.jobDigest` 严格一致且来自同一份 `redactedJobJson` |
| 单条故障隔离 | 人为损坏单条 `etl_source` 或 `etl_target` 密文：应用正常启动，其他源/表/目标照常运行，仅该条报错并返回资源类型+ID+对象名称+密文指纹+处理指引，不泄露密文/密钥/明文 |
| 离线 CLI 与幂等轮换 | `rotate-secrets` 默认 `--dry-run` 零写库（并统计残留非占位符 `etl_job` 条数）；`--apply` 迁移明文+`v1:`+旧 `keyFp` 全部转为当前 `keyFp` 并清理残留非占位符 `etl_job` 行；二次执行全量跳过（幂等）；`--scrub-job-snapshots` 默认不执行、`--dry-run` 报待清理条数、`--apply` 幂等脱敏历史快照并同步基于 `redactedJobJson` 重算更新 `job_digest`（及 `config_snapshot.execution.jobDigest`），`--help` 与 `--apply` 输出含不可逆提示与旧备份销毁提醒；单条损坏 JSON/密文回滚保持原状并返回退出码 `1`、其余成功记录保留；修复后重跑退出码 `0`；`--json` 结构合法；错误参数退出码 `2`；缺失密钥/DB 不可达退出码 `3`；`audit_event` 记录脱敏审计 |
| 自动迁移开关与混跑防护 | 默认 `auto-migrate=false` 启动不改写明文，仅日志与状态页提醒；开启 `auto-migrate=true` 且 Redis 存在旧版本心跳时拒绝迁移并告警；无旧节点时正常幂等迁移 |
| 可观测性与权限裁剪 | `GET /system/encryption-status` 位于 `GET /**` 之前且仅 `admin` 可访问（非 admin 返回 403）；验证执行过程零次调用 `SecretCipher.decrypt`；准确统计各类前缀计数与递归键名统计的 `legacyPluginSecretTableCount`（计数 `> 0` 时状态页提供带筛选直达采集表列表入口）；`/cluster/nodes` 仅向 `admin` 输出 `secretKeyFingerprint` 与 `secretCipherVersion`，非 admin 响应直接省略这两个字段；状态页展示一键复制的 `rotate-secrets` 命令 |
| 数据库迁移 | 全新库与模拟存量库（含 `vw_etl_table_with_source`、64 字符内历史明文与存量 `etl_job` 行）执行纯 SQL 迁移 `V0013` 后由 `EtlTableView.reconcile` 在同事务内重建视图，存量 `etl_job` 已清空且扩列后可写入 >200 字符密文；未执行过的表首次访问 `TableController.getAddaxJob()` 复用 `resolveJobContent()` 按需渲染并写回占位符模板（不返回 400 `"No job content found"` 或空白；敏感键冲突或取 `MAX` 位点失败时返回可读错误且不写半成品），已执行过的表仍优先返回最新 `job_snapshot` |

## 影响与安全边界

- **Schema**：新增纯 SQL 迁移 `V0013__widen_source_pass_for_encryption.sql` 扩宽 `etl_source.pass` 为 `text`、清空历史 `etl_job` 明文缓存，并由 `SchemaMigrationRunner` 同事务重建 `vw_etl_table_with_source`；无新增业务表。
- **对 ADR-0020 的接口契约修订**：`SourceView` 删除 `pass` 字段、`EtlTargetView` 从 `connect_config` 省略 `password` 键，所有读/写接口响应均不再返回密码或 `**UNCHANGED**`，统一改为只读布尔 `hasStoredPassword`；并通过受管连接字段变更强制重输密码（覆盖保存、测试连接与人工健康检查全部入口，全角色无例外），彻底关闭借 `test-connect` 或修改地址外泄库内已保存密码的风险。
- **对 ADR-0022 的兼容边界**：本次为单向不可逆停机升级，禁止新旧节点混跑；升级后向后兼容读取存量明文与历史 `v1:` 告警通道，直至 `rotate-secrets --apply` 完成全量迁移。
- **对 ADR-0024 的语义修订**：`etl_execution.job_snapshot` 改为落库前递归脱敏，`job_digest` 基于脱敏后的任务 JSON 计算，因而不再对源/目标密码或加密密钥轮换敏感；执行 `--scrub-job-snapshots --apply` 清洗历史快照时同步基于 `redactedJobJson` 重算更新历史 `job_digest`（及 `config_snapshot.execution.jobDigest`），消除库内残留明文哈希离线爆破风险（前端 `ExecutionHistory.vue` 仅截断展示，无校验依赖）；`GET /tables/{tableId}/addax-job` 升级为 `{kind, job}` 结构化响应，严格分离执行快照与模板展示，且不提供任何含凭据的可执行作业导出功能。
- **AAD 与密文互换残留风险**：为支持 `INSERT` 落库前加密（尚未生成自增 `id`），GCM AAD 仅绑定 `enc:v2:<keyFp>` 而不绑定 `(table, row_id)`。因此，已获得数据库写权限的攻击者理论上可将一条记录的密文复制到另一条记录（但拥有 DB 写权限本即可直接篡改 `url`/`username` 或注入恶意目标端，属于可接受残留风险）。
- **配置与前端**：生产环境首次部署或升级必须提供高熵 `ADDAX_SECRET_KEY`，不再允许无密钥静默降级或复用 `JWT_SECRET` 做新写入；`AddSource.vue` 与 `target.vue` 对齐无裸 sentinel、按 `hasStoredPassword` 提示与受管连接字段变更防呆交互；`AddaxJob.vue` 按服务端 `kind` 严格区分模板与执行快照；`status.vue` 新增管理员可见的「凭据加密状态」卡片、一键复制命令、递归敏感键表数直达筛选入口与节点指纹一致性提示。
