# 系统配置

配置分为三层：

1. **环境变量**：部署时注入，适合数据库、Redis、日志目录、JWT 密钥等基础设施参数。
2. **`application.properties`**：后端默认配置，环境变量可以覆盖其中同名占位符。
3. **管理界面「系统配置」**：运行期业务参数，保存在数据库中，修改后即时或重启后生效。

> 临时验证配置时优先使用环境变量覆盖，不要直接修改 `.env` 或 `application.properties`。

## 后端环境变量

配置文件：`backend/src/main/resources/application.properties`

| 变量              | 默认值            | 说明                                                               |
| ----------------- | ----------------- | ------------------------------------------------------------------ |
| `DB_HOST`         | `localhost`       | PostgreSQL 地址                                                    |
| `DB_PORT`         | `5432`            | PostgreSQL 端口                                                    |
| `DB_NAME`         | `addax_admin`     | 数据库名                                                           |
| `DB_USERNAME`     | `addax_admin`     | 数据库用户                                                         |
| `DB_PASSWORD`     | `addax_admin@123` | 数据库密码                                                         |
| `REDIS_HOST`      | `localhost`       | Redis 地址                                                         |
| `REDIS_PORT`      | `6379`            | Redis 端口                                                         |
| `REDIS_PASSWORD`  | 空                | Redis 密码                                                         |
| `REDIS_DB`        | `0`               | Redis 数据库编号                                                   |
| `SERVER_PORT`     | `50601`           | 后端监听端口                                                       |
| `LOG_DIR`         | `./logs`          | 日志目录                                                           |
| `WEIGHT`          | `1.0`             | 节点默认并发权重（回退值），映射到 `node.concurrency.weight`，取值 `0.0` - `1.0` |
| `ADDAX_SECRET_KEY` | **无默认值（必填）** | 统一凭据落库加密主密钥（AES-256-GCM，至少 32 字符高熵随机值）；缺失、占位符或弱值时应用 fail-closed 拒绝启动 |
| `ADDAX_SECRET_KEY_PREVIOUS` | 空      | 密钥轮换期旧主密钥；用于双密钥窗口期解密旧密文，执行 `rotate-secrets --apply` 后应清空 |
| `ADDAX_SECRET_AUTO_MIGRATE` | `false` | 启动时是否自动迁移存量明文与旧密文；默认关闭，推荐通过离线 CLI `rotate-secrets --apply` 执行 |
| `ALERT_SECRET_KEY` | 空               | **[已废弃]** 仅用于存量 `v1:` 告警通道密文只读解密迁移；新写入统一使用 `ADDAX_SECRET_KEY` |
| `JWT_SECRET`      | 内置默认值        | JWT 签名密钥，生产环境必须覆盖；不再作为新写入告警通道的默认回退加密密钥 |

### 凭据落库加密密钥（`ADDAX_SECRET_KEY`）

采集源密码（`etl_source.pass`）、目标端连接密码（`etl_target.connect_config.password`）与告警通道敏感配置（`alert_channel.config_ciphertext`）统一通过 `ADDAX_SECRET_KEY` 使用 AES-256-GCM 加密落库；作业模板仅存密码占位符，执行快照落库前自动递归脱敏。

生成与配置方式：

```bash
export ADDAX_SECRET_KEY="$(openssl rand -base64 32)"
```

- **启动期 fail-closed**：缺失、留空、保留 `CHANGE_ME*` 占位符、长度不足 32 字符、弱值/低熵模式或 `ADDAX_SECRET_KEY_PREVIOUS` 与主密钥相同，均会导致服务拒绝启动并在日志给出配置指引（绝不回显密钥值）。
- **独立保管与集群一致**：请将 `ADDAX_SECRET_KEY` 独立于数据库备份离线保管；多节点部署时，所有节点必须配置完全相同的 `ADDAX_SECRET_KEY`（否则「系统状态」页会报 HA 指纹漂移）。
- **废弃说明**：`ALERT_SECRET_KEY` 与 `JWT_SECRET` 回退派生机制不再用于新增或更新写入，仅在读取历史 `v1:` 告警通道密文时保持只读兼容；完成 `rotate-secrets --apply` 后，所有告警通道均已重加密为 `enc:v2:`，可移除旧 `ALERT_SECRET_KEY`。
- 完整升级与五步轮换流程见 [升级与迁移](05-upgrade.md#凭据落库加密与密钥轮换升级说明)。

### JWT 密钥

生产环境必须设置独立的 `JWT_SECRET`，否则所有环境共用默认密钥：

```bash
export JWT_SECRET="$(openssl rand -hex 32)"
```

修改密钥后，已有登录令牌会全部失效，需要重新登录。

### 节点权重

节点权重乘以节点最大并发得到该节点的实际并发（至少保留 1 个 slot），用于让性能不同的节点承担不同
比例的负载：

- `1.0`：不缩减
- `0.5`：承担约一半并发
- `0.0`：压到最小并发

多节点部署时，推荐登录后在「系统配置 → 执行并发 → 节点权重」按主机名（与「系统状态」页面显示的节点
主机名一致）设置每个节点的权重，保存后实时生效，无需重启节点或修改配置文件。系统配置中的主机权重
优先于 `WEIGHT` 环境变量；未在系统配置中登记的主机回退到 `WEIGHT`，默认 `1.0`。

## 前端环境变量

前端构建或开发时读取：

| 变量                | 示例                     | 说明                                          |
| ------------------- | ------------------------ | --------------------------------------------- |
| `VITE_API_BASE_URL` | `/api`                   | 前端请求的 API 前缀，默认通过 Vite/Nginx 代理 |
| `VITE_API_HOST`     | `http://localhost:50601` | 开发服务器代理的后端地址                      |

开发模式示例：

```bash
cd frontend
VITE_API_HOST=http://localhost:50601 yarn dev
```

生产镜像中，Nginx 已把 `/api` 反向代理到同容器内的后端，通常不需要额外设置。

## 管理界面系统配置

登录后进入「系统配置」，修改后点击保存。部分参数需要重启后端节点。

### 运行基础

| 配置项         | 示例             | 说明                                                    |
| -------------- | ---------------- | ------------------------------------------------------- |
| Addax 程序目录 | `/opt/app/addax` | 调度进程优先调用 `<目录>/bin/addax`，否则回退 `<目录>/bin/addax.sh`，并读取 `<目录>/log/` |
| 切日时间       | `16:30`          | 切日之前启动的任务仍计入上一业务日                      |
| 表结构刷新超时 | `600`            | 源表结构刷新作业的超时上限（秒）                        |

Addax 程序目录必须是后端进程所在文件系统内的路径。Docker 部署时要在 `app` 容器内可见，不能指向另一个容器。

除了程序目录，Addax 自身的 `conf/core.json` 还要把上报地址（旧版 `core.server.address`，Go 版为顶层
`server.address`）指向上报接口，例如 `http://127.0.0.1:50601/api/v1/log/job-report`。两项均为空时任务仍能执行，但读取/写入行数、
对账结果和完成事件不会回传后端。后端用户还必须对 Addax 目录的 `log/` 有写权限。保存后可用「系统配置」
里的「校验」做冒烟检查。

### 执行并发

| 配置项       | 示例  | 说明                                                      |
| ------------ | ----- | --------------------------------------------------------- |
| 节点最大并发 | `30`  | 集群总并发约为该值 × 在线节点数，修改后需重启所有后端节点 |

### 目标端连接

HiveServer2 地址、HDFS 目录前缀、`defaultFS`、存储/压缩格式都属于**目标端**，不再出现在系统配置：

- 进入「目标端管理」，新增或编辑 `HDFS` 目标端；
- 在「连接信息」填写 HiveServer2 JDBC 地址、用户名、密码；
- 在「HDFS / Hive 设置」填写 `defaultFS`、HDFS 目录前缀、`hdfsSitePath`、存储与压缩格式；
- 保存后点击「测试连接」确认。

Doris 目标端是独立的 `DORIS` 类型（writer 模板键 `wD`），不复用 MySQL 方言：

- 「连接信息」的 JDBC URL 使用 FE 的 MySQL 协议端口（通常 `jdbc:mysql://fe:9030/db`）；
- 「Doris Stream Load 设置」填写 `loadUrl`（HTTP 端点，通常为 FE 的 8030 端口，每行一个 `host:port`，
  不要带 `http://` 前缀）、`batchSize`、`flushInterval`、`flushQueueLength` 与 `loadProps`；
- `loadUrl` 与 JDBC 地址是两条独立通路，Addax 执行节点必须同时可达。

Doris 目标表支持两种结构模式：

- **平台创建并维护（MANAGED）**：平台生成 Doris DDL（`ENGINE=OLAP`），为表显式指定数据模型、键列、分桶，
  可选动态日期分区；需要 Doris 2.0 及以上。目标库不存在时会先执行 `CREATE DATABASE IF NOT EXISTS`。
  创建后平台只会补加缺失的值列或放宽值列类型，键列、键模型、分桶和分区不会自动修改。
- **目标表已存在（EXTERNAL）**：目标表由数仓/DBA 创建，平台只做契约校验与 Stream Load 写入。

表级选项位于采集表的「抽取与存储配置」：

| 配置项     | 默认   | 说明                                                                 |
| ---------- | ------ | -------------------------------------------------------------------- |
| 数据模型   | 自动   | 自动：有源端主键（或显式键列）用 `UNIQUE`，否则 `DUPLICATE`。`AGGREGATE` 暂不支持 |
| 键列       | 源端主键 | 多个用逗号分隔；键列会在建表时排到最前并声明 `NOT NULL`             |
| 分桶方式   | HASH   | `HASH` 按键列分桶；`RANDOM` 仅限 `DUPLICATE`                          |
| 分桶数     | AUTO   | `AUTO` 需要 Doris 2.0+；动态分区必须填显式数字                       |
| 副本数     | 空     | 留空使用 Doris 默认值；小集群（BE 少于 3 个）通常需要显式设为 1      |
| 分区方式   | 不分区 | `DYNAMIC` 动态日期分区，必须指定一个映射为 DATE/DATETIME 的目标字段  |

快照业务日期列是 `varchar(8)`，默认不进入键列，也不能作为 Doris 分区列；如果需要按天分区，请在字段映射中
把源端的日期字段映射为 `datetime`，并把它选为动态分区列（它会自动加入键列）。动态分区会按「保留天数」
创建历史分区，因此 T+1 装载前一天的快照不会落在分区外。

Hive JDBC 驱动与 MySQL/PostgreSQL/SQL Server 驱动一样，放在后端节点的 `${APP_HOME}/drivers` 目录（Docker 为 `/app/drivers`），重启后自动加载。该驱动只供 addax-admin 建表/读取元数据使用，Addax 自身的 `hdfswriter` 不需要。

平台用**隔离类加载器**加载 `drivers/`，不会把驱动 jar 加入应用主类路径。因此 HDP/Cloudera 的 Hive
"standalone" jar（自带 SLF4J/Tomcat）也可以直接放入，不会导致应用启动失败；某个驱动损坏时只在
对应连接上报错。若驱动 jar 放在其他路径，可在目标端的「驱动 jar 路径（可选）」中单独指定。

### 作业模板

系统配置中维护以下 Addax 作业模板：

- RDBMS→HDFS 主模板 `R2H`
- RDBMS→RDBMS 主模板 `R2R`
- RDBMS 读取模板 `rR`
- HDFS 写入模板 `wH`
- RDBMS 写入模板 `wR`
- Doris Stream Load 写入模板 `wD`

模板由平台在创建或更新采集任务时渲染。除非明确了解模板变量含义，否则不要修改。模板编辑器中可以看到当前 JSON 内容，保存前请先备份。

模板中的 `${...}` 占位符是任务生成的契约：渲染时按这些固定的名字替换。改名、删除或新增占位符都会让生成的
job 残留未被替换的字面量，因此保存时会校验每个模板的占位符集合必须与内置默认模板完全一致，不一致直接拒绝。
可以自由调整 JSON 里的普通值（如 `batchSize`、`writeMode`），但占位符名字不可增删改。

## 相关文档

- [Docker 部署](01-docker.md)
- [源码构建与本地开发](03-source.md)
- [升级与迁移](05-upgrade.md)
