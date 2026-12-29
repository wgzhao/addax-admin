# 故障排查

先确定问题属于哪一层：容器与进程、数据库、Redis、Addax 引擎、目标端契约、调度队列或前端代理。日志通常能直接定位层级。

## 容器与部署

### 拉取镜像失败 / registry-1.docker.io 超时

国内网络常见问题。按优先级尝试：

1. 为 Docker 配置镜像加速器并重启 Docker daemon。
2. 改用 Quay 备用源：

   ```bash
   echo "DOCKER_REGISTRY=quay.io/wgzhao" >> .env
   docker compose pull
   docker compose up -d
   ```

3. 使用源码构建：

   ```bash
   git clone https://github.com/wgzhao/addax-admin.git
   cd addax-admin
   docker compose up -d --build
   ```

### 报错 `failed to read dockerfile: open Dockerfile: no such file or directory`

只下载了 `docker-compose.yml`，没有下载 `Dockerfile`，镜像拉取失败后 Compose 回退到本地构建。先解决镜像拉取问题，或改用源码构建。

### 启动时报 `column s.code does not exist` / 视图创建失败

v4.6.0 之前，PostgreSQL 容器是用宿主机挂载的 `scripts/schema.sql` 初始化的。部署文件如果来自 `master`，数据库结构就会比镜像新，镜像重建视图时找不到自己的列，启动失败。v4.6.0 起 `schema.sql` 和 `data.sql` 打包在镜像内，空库由应用自己初始化，不再依赖宿主机文件；当前版本已改为打包在镜像内的编号迁移链 `db/migration/V*.sql`。

旧版本的恢复方式：换用与镜像一致的 Release tag，或升级到 v4.6.0 及以后。上面这次失败的初始化不包含业务数据，可以清空数据卷后重新初始化；已有数据时不要使用 `down -v`，新版本启动时会自动迁移已有库。

```bash
docker compose down -v            # 首次安装且无数据时才可加 -v
docker compose pull
docker compose up -d
```

### 服务启动失败

```bash
docker compose logs app
docker compose logs postgres
docker compose ps
```

检查端口占用：

```bash
lsof -i :50080
```

清理并重启：

```bash
docker compose down
docker compose up -d
```

### 健康检查失败（容器反复重启）

```bash
docker inspect addax-admin | grep -A 10 Health
docker compose logs app | tail -100
```

重点检查数据库和 Redis 是否已就绪，以及 `DB_*`、`REDIS_*` 环境变量是否正确。

## 数据库

### 应用无法连接数据库

1. 等待 PostgreSQL 完全启动：

   ```bash
   docker compose logs postgres | grep "ready to accept connections"
   ```

2. 手动测试连接：

   ```bash
   docker compose exec postgres psql -U addax_admin -d addax_admin -c "SELECT 1;"
   ```

3. 检查 `DB_HOST`、`DB_PORT`、`DB_NAME`、`DB_USERNAME`、`DB_PASSWORD`。
4. 确认数据库为空时应用有建表权限（v4.6.0 起由应用首次启动自动初始化）；手工部署时确认 `db/migration/V*.sql` 已按版本顺序执行。

### 数据库权限不足

升级迁移需要 `ALTER TABLE` 和 `CREATE OR REPLACE VIEW` 权限。如果日志中出现迁移失败，检查数据库用户权限，修复后重启。

## Redis

### Redis 连接失败

检查：

- `REDIS_HOST`、`REDIS_PORT`、`REDIS_PASSWORD`、`REDIS_DB`
- 容器网络是否互通
- Redis 是否已启动

```bash
docker compose exec redis redis-cli ping
```

应返回 `PONG`。

### 集群没有 Master / 任务不分配

检查所有节点的 Redis 配置是否一致。Master 通过 Redis 选举产生；如果节点使用了不同的 Redis 数据库或地址，会各自看到不同的集群状态。

## Addax 引擎

### 提交任务失败，找不到 `bin/addax` 或 `bin/addax.sh`

说明系统配置中的“Addax 程序目录”不正确，或 Addax 没有挂载进容器。

- 确认目录中包含可读且可执行的 `bin/addax`（Go 版本）或 `bin/addax.sh`（旧版脚本）；两者都存在时优先使用 `bin/addax`。
- Docker 部署时确认挂载路径与配置一致，例如 `/opt/app/addax`。
- 修改配置后重新发起任务。

### 任务启动但没有日志

检查：

- Addax 程序目录下的 `log/` 是否存在且可写。
- 后端 `LOG_DIR` 是否可写。
- 任务是否真正进入运行状态，而不是仍在排队。

### Addax 执行失败

在采集详情中查看“采集日志”和“采集任务配置”，确认：

- Reader/Writer 插件配置是否正确
- 源端和目标端连接是否可用
- 目标表结构是否满足契约
- 过滤条件是否符合源端 SQL 语法

## 目标端与字段映射

### `EXTERNAL` 模式提示目标表不存在

外部管理模式要求目标表在创建采集定义前已经存在。先在目标端建表，或改用 `MANAGED`。

### 类型不兼容或必填字段未映射

按“字段比较”中的阻断项处理：

- 补充目标字段
- 调整字段映射
- 修正目标字段类型
- 重新预览并提交

### 预览后目标结构发生变化

平台会在提交前重新读取目标元数据。如果目标结构在预览后变化，该表会被阻断并要求重新预览。重新执行预览即可，其他表不受影响。

### 目标表重复数据

检查：

- 是否关闭了“按源端主键在目标表建主键”
- `writeMode` 是否为 `overwrite` 或 `update`
- 是否配置了 `preSql` 先清理当日数据
- 目标表是否有主键或唯一键

关系型数据库目标没有主键/唯一键时，目标表结构同步会向服务日志写入警告。

### 补数被跳过

没有日期维度的表不支持补数：

- HDFS 非分区表
- 未配置业务日期列的关系型目标表

补多个日期会互相覆盖，因此提交时会被跳过，原因会返回在提交结果里。

## 调度与队列

### 到了采集时间没有触发

检查：

- 采集源是否启用
- 采集时间格式是否为 `HH:mm` 或 `HH:mm:ss`
- 采集日历是否允许当天采集
- 表级 `start_at` 是否覆盖了源级时间
- 表是否处于停采（`X`）或已退役状态
- 当前节点是否为 Master

### 任务一直排队

检查：

- 节点并发是否已满
- 源级最大并发是否已满
- 节点心跳是否正常
- 是否存在长时间运行的任务占用 slot

### 任务卡在运行中

执行期间 Worker 每 20 秒续租。节点崩溃后，租约过期才会重新分配。可以通过日志确认：

- 租约续期是否失败
- Addax 子进程是否仍在运行
- 节点是否在线

不要手工修改 `running` 状态，除非确认旧进程已经停止；否则可能导致重复写入。

### `__max__` 回退为全量

如果取不到最大值或字段类型不兼容，系统会回退为 `1=1` 并向服务日志写入一条 WARN。检查目标端上一业务日期分区、字段类型和字段名。

## 凭据加密与密钥轮换

### 启动失败：缺少或弱 `ADDAX_SECRET_KEY`（Fail-Closed）

应用启动时会强制校验 `ADDAX_SECRET_KEY`（必填、非占位符、至少 32 字符、非低熵弱值，且不能与 `ADDAX_SECRET_KEY_PREVIOUS` 相同）。处理方式：

1. 使用 `openssl rand -base64 32` 生成强随机密钥（切勿使用示例中的 `CHANGE_ME*` 或重复字符）。
2. 写入 `.env`（Docker）或 `config/env.sh`（主机部署，并 `chmod 600 config/env.sh`），多节点保持一致。
3. 妥善独立于数据库备份保管密钥，然后重启服务。

### 「系统状态」页提示 HA 多节点密钥指纹漂移

当「系统状态 → 凭据加密状态」卡片或「集群节点」表出现「指纹漂移」告警，说明在线节点的 `ADDAX_SECRET_KEY` 不一致：

1. 检查每个节点的 `.env` / `config/env.sh` 中 `ADDAX_SECRET_KEY`（以及轮换期的 `ADDAX_SECRET_KEY_PREVIOUS`）是否完全一致。
2. 统一配置后重启落后的节点，确认「系统状态」页所有在线节点显示相同的 8 位指纹。
3. 在全集群指纹一致后再执行 `rotate-secrets --apply`。

### 单条凭据解密失败三类错误定位与修复

单条密文异常被隔离在记录级别，不会导致整个应用崩溃。日志与接口会返回资源类型、ID、对象名称与 8 位密文指纹（绝不输出明文、密钥或密文主体）：

| 错误类别 | 典型原因 | 修复步骤 |
| --- | --- | --- |
| `KEY_MISMATCH`（未知密钥指纹） | 密钥被意外更换、误删 `ADDAX_SECRET_KEY_PREVIOUS`，或恢复了其他环境的数据库备份 | 核对报错中的 8 位指纹，找回对应旧密钥填入 `ADDAX_SECRET_KEY_PREVIOUS` 后执行 `rotate-secrets --apply`；若旧密钥已永久丢失，请在管理界面重新输入该源/目标/告警通道密码并保存覆盖 |
| `CIPHERTEXT_CORRUPTED`（密文损坏或认证失败） | 数据库手工改写截断密文，或密文前缀/载荷被篡改 | 通过报错中的对象类型与 ID 打开对应采集源、目标端或告警通道编辑页，重新输入正确密码并保存覆盖（保存时会安全覆盖损坏密文） |
| `UNSUPPORTED_CIPHER_VERSION`（未知密文版本） | 低版本节点尝试读取高版本写入的 `enc:vN:` 密文（如误操作新旧混跑） | 立即停止低版本节点并统一升级到目标版本，禁止新旧版本节点混跑 |

### 插件配置含敏感键导致采集表渲染失败

自本版本起，`reader_plugin_config` 与 `writer_plugin_config` 禁止包含 `password`、`accessKey`、`secretKey`、`token` 等敏感凭据键：

- **保存时被拦截（HTTP 400）**：前端与后端会列出具体违规键路径（如 `writer_plugin_config.password`）。请删除插件配置中的敏感键，将密码统一填写到「采集源」或「目标端」的密码栏。
- **历史表渲染被拒（仅影响该表）**：若历史表在升级前已写入与源/目标当前密码不同的敏感键，任务渲染会拒绝生成并保留清晰错误指引（不会污染其他表）。可在「系统状态 → 凭据加密状态」卡片点击「查看含敏感键的采集表」直达受影响列表，逐表移除违规键后重试。

### 执行 `--scrub-job-snapshots --apply` 后历史执行 `jobDigest` 发生变化

执行 `rotate-secrets --scrub-job-snapshots --apply` 会不可逆地脱敏历史 `etl_execution.job_snapshot`，并基于脱敏后的 JSON 同步重算更新 `job_digest` 与 `config_snapshot.execution.jobDigest`（以消除旧明文哈希被离线爆破的风险）。因此，**清洗完成后历史执行记录的 `jobDigest` 与清洗前不同属于预期行为，并非作业被篡改**。

## 认证与前端

### JWT 认证错误

检查：

- `JWT_SECRET` 是否在升级或迁移后被改变
- 令牌是否过期
- 多节点是否使用相同的 `JWT_SECRET`

修改 `JWT_SECRET` 后所有旧令牌失效，需要重新登录。

### 前端 API 跨域或代理异常

开发模式检查：

- `VITE_API_BASE_URL`
- `VITE_API_HOST`
- `vite.config.ts` 的 proxy 配置

生产模式检查 Nginx 是否把 `/api` 反向代理到后端 `50601`。

### 端口冲突

默认端口：

- 前端：`3030`（开发）、`50080`（Docker）
- 后端：`50601`

确认端口未被其他进程占用。

## 日志位置

- 后端日志：`LOG_DIR`，默认 `./logs`，Docker 中为 `/app/logs`
- 后端日志配置：`backend/src/main/resources/logback-spring.xml`
- Addax 日志：`<Addax 程序目录>/log/`
- 容器日志：`docker compose logs -f app`

## 相关文档

- [执行监控与日志](01-monitoring.md)
- [常见问题](03-faq.md)
- [系统配置](../install/04-config.md)
- [升级与迁移](../install/05-upgrade.md)
