# 升级与迁移

升级前先完成数据库备份和版本记录。数据库结构由服务启动时的幂等迁移维护，但版本回退仍需要恢复备份。

## 升级前检查

1. 记录当前版本：

   ```bash
   docker compose images app
   ```

2. 备份数据库：

   ```bash
   docker compose exec postgres pg_dump -U addax_admin addax_admin > backup-$(date +%F).sql
   ```

3. 确认当前没有大量任务正在排队或执行，避免升级窗口内任务状态难以解释。
4. 阅读目标版本的 Release Notes，确认配置项和数据库变更。

## Docker 升级

拉取镜像方式：

```bash
docker compose pull
docker compose up -d
```

源码构建方式：

```bash
git pull
docker compose up -d --build
```

v4.6.0 起 `schema.sql` 和 `data.sql` 打包在镜像内：空库由应用启动时自动初始化，已有数据库仍由启动迁移向前升级，不需要手工执行 SQL。旧 compose 文件里的 `docker-entrypoint-initdb.d` 挂载只在数据卷为空时生效，可以保留，也可以删除。

升级后检查：

```bash
docker compose ps
docker compose logs -f app
```

确认前端可以登录、采集表列表可以打开、调度和任务中心正常。

## 发行包升级

下载新版本发行包，校验后直接重复执行安装脚本：

```bash
VERSION=<new-version>
wget "https://github.com/wgzhao/addax-admin/releases/download/v${VERSION}/addax-admin-${VERSION}-host.tar.gz"
wget "https://github.com/wgzhao/addax-admin/releases/download/v${VERSION}/addax-admin-${VERSION}-host.tar.gz.sha256"
sha256sum -c "addax-admin-${VERSION}-host.tar.gz.sha256"
tar xzf "addax-admin-${VERSION}-host.tar.gz"
cd "addax-admin-${VERSION}"
sudo sh deploy/install.sh
sudo systemctl restart addax-admin    # 或 /opt/app/addax-admin/bin/service.sh restart
```

`install.sh` 会替换 jar 与前端文件，保留 `config/env.sh`、`config/application.properties`、`drivers/`、
`job/` 与 `logs/`；旧 jar 备份为 `lib/addax-admin-*.jar.before-<时间戳>`，回滚时改回原文件名并重启即可。
如果新版本已执行数据库迁移，回滚需要同时恢复升级前的备份。

升级默认沿用已安装的运行账号。需要更换账号（例如 HDFS 改由 `hive` 写入）时，加 `--user <account>`：
脚本会重新设置应用目录与前端目录的属主并重写 systemd 单元，然后重启服务。

## 源码升级

```bash
git pull
cd backend
mvn clean package
```

然后按现有部署方式替换 `lib/addax-admin-<version>.jar` 并重启服务。前端需要重新构建：

```bash
cd frontend
yarn install
yarn build
```

## 凭据落库加密与密钥轮换升级说明

本版本引入统一凭据落库加密（`ADDAX_SECRET_KEY`、AES-256-GCM `enc:v2:`）、数据库迁移 `V0013`（扩宽 `etl_source.pass` 为 `text`、清空旧 `etl_job` 明文缓存并重建 `vw_etl_table_with_source`）、作业占位符延迟注入、执行快照自动脱敏，以及离线工具 `rotate-secrets`。

### 1. 强制停机升级顺序（禁止新旧版本混跑）

本版本为**单向不可逆停机升级**，旧版本节点无法解析 `enc:v2:` 密文与新接口契约，严禁滚动升级或新旧节点混跑。所有节点必须按以下顺序操作：

1. **备份数据库**：先停止全部节点的调度或等待运行中任务结束，执行 `pg_dump` 完整备份：

   ```bash
   # Docker
   docker compose exec postgres pg_dump -U addax_admin addax_admin > backup-pre-enc-$(date +%F).sql
   ```

   > **关键安全提醒（并列落实）**：
   > - **密钥必须独立于数据库备份保管**：请将生成的 `ADDAX_SECRET_KEY` 保存在独立密钥库/密码管理器中，严禁与数据库备份存放在同一位置；丢失密钥将导致加密凭据永久无法解密。
   > - **升级前 `pg_dump` 备份仍含历史明文**：升级前导出的逻辑备份文件中仍包含存量明文密码与旧执行快照，请在确认升级稳定且超出回滚窗口后，按组织备份保留期限妥善清理或过期销毁。

2. **停止全部旧版本节点**（单节点与多节点均需全部停止）。
3. **注入统一主密钥 `ADDAX_SECRET_KEY`**（至少 32 字符高熵随机值；多节点必须配置**完全相同**的密钥；若存量库有旧 `v1:` 告警通道，请保留原 `ALERT_SECRET_KEY` 直至第 6 步迁移完成）：
   - **Docker 部署**：在 `.env` 中设置 `ADDAX_SECRET_KEY` 并收口权限：

     ```bash
     printf "\nADDAX_SECRET_KEY=%s\nADDAX_SECRET_AUTO_MIGRATE=false\n" "$(openssl rand -base64 32)" >> .env
     chmod 600 .env
     ```

   - **主机发行包 / 源码部署**：`install.sh` 升级不会覆盖既有 `config/env.sh`，需手工补写并设置 `0600` 权限：

     ```bash
     printf "\nexport ADDAX_SECRET_KEY='%s'\nexport ADDAX_SECRET_AUTO_MIGRATE='false'\n" "$(openssl rand -base64 32)" >> /opt/app/addax-admin/config/env.sh
     chmod 600 /opt/app/addax-admin/config/env.sh
     ```

4. **升级全部节点镜像/发行包与前端并统一启动**：
   - 首个启动的新节点会在单事务内自动执行 `V0013`（扩列、清空旧 `etl_job`、重建视图）；
   - 此时存量明文源/目标密码与 `v1:` 告警密文保持只读兼容，不会阻塞业务。
5. **离线演练与加密迁移存量凭据**（默认 `--dry-run` 不写库，确认计数后再 `--apply`）：

   ```bash
   # 主机部署
   sudo -u <service-user> /opt/app/addax-admin/bin/service.sh rotate-secrets
   sudo -u <service-user> /opt/app/addax-admin/bin/service.sh rotate-secrets --apply

   # Docker 部署
   docker compose exec app addax-rotate-secrets
   docker compose exec app addax-rotate-secrets --apply
   ```

6. **登录「系统状态」页核验**：使用 `admin` 账号打开「系统状态 → 凭据加密状态」卡片，确认待迁移明文、历史 `v1:` 告警与旧密钥计数均为 `0`，多节点指纹一致。若卡片提示「含敏感键的采集表 > 0」，点击直达筛选入口逐表移除自定义插件配置中的敏感键。
7. （可选）**清理历史执行快照明文**：新执行快照会自动递归脱敏；历史存量 `etl_execution.job_snapshot` 默认保持只读，如需原地脱敏清洗，可执行：

   ```bash
   # 先演练查看受影响的历史快照条数
   sudo -u <service-user> /opt/app/addax-admin/bin/service.sh rotate-secrets --scrub-job-snapshots
   # 确认已备份并理解不可逆影响后执行落库清洗
   sudo -u <service-user> /opt/app/addax-admin/bin/service.sh rotate-secrets --scrub-job-snapshots --apply
   ```

   > **不可逆与摘要变化提示**：`--scrub-job-snapshots --apply` 会**不可逆地**将历史快照中的敏感键值替换为 `"[REDACTED]"`，并基于脱敏后的 JSON 同步重算更新 `job_digest` 与 `config_snapshot.execution.jobDigest`（消除明文哈希离线爆破风险）。**清洗后历史执行 `jobDigest` 发生变化属于预期行为，并非作业被篡改**。若历史 `pg_dump` 仍留存明文，同样需按保留期限销毁。

### 2. 固定回滚顺序

若升级后需要回退到旧版本，必须严格按 ADR-0025 固定顺序操作（旧版本无法解密 `enc:v2:`，切勿只回退代码而不恢复数据库）：

```text
停新版本 → 确认密钥可用 → 恢复数据库与配置 → 启动旧版本
```

1. **停新版本**：停止全部新版本节点。
2. **确认密钥可用**：核对升级前归档的旧 `config/env.sh` 或 `.env` 完整可用，尤其确认原有的 `JWT_SECRET` 与存量 `v1:` 告警通道使用的 `ALERT_SECRET_KEY` 未丢失，确保回退后历史告警通道与会话配置可恢复。
3. **恢复数据库与配置**：将应用镜像/jar、前端静态文件与归档的旧配置文件切回旧版本，并使用升级前备份恢复数据库（`psql < backup-pre-enc-YYYY-MM-DD.sql`）。
4. **启动旧版本**：启动旧版本节点并核对日志、告警通道与业务状态。

### 3. 密钥轮换五步标准流程

日常定期轮换或怀疑密钥泄露时，使用双密钥无损轮换（全程幂等，建议在维护窗口或无采集源/目标端/告警通道配置变更期间执行 `rotate-secrets --apply`；如轮换期间发生在线并发写，CAS 检测会安全跳过该条并返回退出码 `1`，重新执行命令即可幂等收敛）：

1. **备份与生成新主密钥**：备份 PostgreSQL 数据库与所有节点当前配置文件（`config/env.sh` / `.env`），通过 `openssl rand -base64 32` 生成新主密钥并独立于数据库备份妥善保管。
2. **双密钥配置同步到全部节点**：把原主密钥移入 `ADDAX_SECRET_KEY_PREVIOUS`，把新主密钥填入 `ADDAX_SECRET_KEY`，全集群节点统一更新环境变量并重启（此阶段所有节点均以新密钥写入、以新旧双密钥解密读取）。
3. **验证集群指纹一致**：在「系统状态」页确认所有在线节点的 `secretKeyFingerprint` 均已切换为新指纹、无「指纹漂移」告警。
4. **执行离线重加密**：在维护窗口或无配置变更期间，于任一节点先演练后落库执行全量重加密：

   ```bash
   # 主机部署（Docker 替换为 docker compose exec app addax-rotate-secrets）
   sudo -u <service-user> /opt/app/addax-admin/bin/service.sh rotate-secrets
   sudo -u <service-user> /opt/app/addax-admin/bin/service.sh rotate-secrets --apply
   ```

   确认退出码为 `0`、再次演练待轮换与失败计数均为 `0`，并抽检采集源测试连接、目标端测试连接与告警通道测试发送。
5. **下线旧密钥**：清除所有节点的 `ADDAX_SECRET_KEY_PREVIOUS` 并统一重启节点，在「系统状态」页确认「旧密钥未配置」且全部节点指纹一致。

## v4.8.0 升级说明

### 无数据库迁移

本轮版本没有结构变更，替换 jar 与前端文件后重启即可，可直接滚动升级；仍建议升级前备份数据库。

### 运行监控页与相关接口已移除

运行监控页的功能已由总览、错误中心与系统状态覆盖，页面与菜单移除，`/monitor` 书签重定向首页；「表结构变更」迁入数据治理（`/schema-changes`）。后端保留 `/monitor/accomplish` 与 `/monitor/insight/*`，以下接口移除并返回 404：special-task、reject-task、sys-risk、sms-detail、no-table-change，以及旧版通知与告警读取接口。

### 界面排版变化

全站排版、表格样式与圆角 token 统一，功能与数据不变。

## v4.7.0 升级说明

### `etl_table.kind` 已移除

`kind` 从未参与调度：无论值为 A/M/R，表都按采集源日历自动采集；「只手工采集、不进入自动调度」一直由停采状态 `X` 表达。为避免保留一个看似可配、实际不生效的开关，本次升级删除该字段：

- 首次启动的幂等迁移会删除 `etl_table.kind` 列并重建 `vw_etl_table_with_source`，无需手工执行 SQL；
- 采集表列表、详情与导入接口不再返回该字段，旧客户端多传会被忽略；
- 新执行快照的 `snapshotVersion` 为 3，`config_snapshot.table` 不再包含 `kind`，历史快照保持原样；
- 旧版本节点仍映射该列，升级时所有节点必须同时停止后统一部署，**不支持新旧版本混跑**；回退只能恢复升级前备份。

## v4.6.0 升级说明

### 破坏性变更：先停止所有节点

启动迁移会删除 `etl_source.code` 列及其依赖视图，采集源身份改由 `id` 与名称标识。旧版本节点仍会查询该列，因此必须停止所有节点后再启动新版本，**不支持滚动升级**；该迁移不可逆，回退只能恢复升级前备份。

### 数据库变更

首次启动执行一次幂等迁移，无需手工执行 SQL：

- 新建 `etl_failure`、`etl_reconcile`、`app_migration`；
- 一次性回填近 365 天的 `etl_jour` 失败记录，并清理遗留的「采集任务完成」通知；
- 删除 `etl_source.code`、依赖视图并重建 `vw_etl_table_with_source`；
- 清理废弃字典项（`1011`、`2015`、`RUN_LOG`、`1060`、`2010`），日志形如 `Purged N deprecated sys_item ...`。

### 配置变更

- 目标端 `target_type` 改为存储族名（`HDFS`/`RDBMS`），历史 `MYSQL`/`POSTGRESQL`/`SQLSERVER` 值继续兼容；方言由 JDBC URL 推导，界面上不再选择。
- 作业模板占位符成为固定契约，只能修改非占位符内容；占位符集合不符时保存被拒绝。
- 采集完成信号默认关闭，需要时设置 `COLLECTION_COMPLETE_WEBHOOK_URL`，内网地址还需设置 `COLLECTION_COMPLETE_WEBHOOK_ALLOW_PRIVATE_NETWORK`。
- 通用字典维护界面与 `/dicts`、`/param` 接口已移除，改用「系统管理 → 采集日历 / 类型映射 / 系统配置」。
- Docker 部署文件不再挂载 `docker-entrypoint-initdb.d`，数据库由应用首次启动初始化；旧镜像不要搭配新 compose。

## v4.5.0 升级说明

### 数据库变更

首次启动会执行一次幂等迁移，自动创建或补齐以下对象，无需手工执行 SQL：

- 新建 `alert_channel`、`alert_rule`、`alert_event`、`alert_delivery`、`alert_silence`；
- 新建 `user_source_grant`；
- `users` 增加 `auth_version`、`display_name`、`email`、`remark`、`created_at`、`last_login_at`、`password_changed_at`；
- `etl_source` 增加 `connect_config`，`url` 放宽到 1000；
- `etl_column` 增加 `source_meta`，字段映射索引改为大小写敏感；
- `etl_execution` 增加 `source_id`，`etl_table` 的标识字段放宽。

迁移失败会中止启动，处理方式与下方「回滚」一致。

### 告警配置

`WECOM_ROBOT_KEY` 和 `alert.wechat.*` 不再读取，外部告警统一在「系统管理 → 告警配置」维护：

1. 升级前设置 `ALERT_SECRET_KEY`，用于加密通道中的 Webhook、签名密钥和 SMTP 密码；未设置时会从
   `JWT_SECRET` 派生并在日志中告警。
2. 升级后新增通道、测试发送成功后再启用，并按事件类型配置规则。
3. 未启用任何通道时事件记录为 `SKIPPED_NO_CHANNEL`，不会回退到环境变量。

密钥变更后已保存的通道配置无法解密，需要重新填写。

### 账号与权限

- 角色固定为 `admin`、`user`、`guest`；`guest` 是登录后的只读角色，不是匿名访问。
- 升级后非管理员账号仍为只读，需要管理员在「账号管理 → 授权」中为 `user` 账号逐个采集源授予
  「可操作」（`OPERATE`）。`admin` 和 `guest` 不接受授权。
- `user` 只能修改、执行和补数被授权的采集源；`guest` 不能查看采集日志和作业内容。
- 角色变更、停用账号和修改密码会提升 `auth_version`，旧 JWT 在下一次请求时立即失效。
- 详见 [账号与权限](../usage/13-access-control.md)。

### 采集源标识与日期变量

- 调度任务 id 改为 `source-<id>`，源级统计按 `sid` 分组。
- `etl_source.code` 已移除：启动迁移会删除该列和 `vw_etl_table_with_source` 中的对应字段，
  `/sources/check-code` 接口与表单中的“采集编号”一并删除。采集源以 `id` 和 `name` 标识；
  `etl_execution.source_code` 仅作为历史快照保留，新执行记录不再写入。
  **该迁移不可回滚到旧版本**：升级时所有节点必须同时停止后统一部署，不支持新旧版本混跑。
- `curr_*` 变量改为作业生成时冻结，与 `biz_*` 一样写入作业 JSON。历史模板中的占位符会在分发时
  兜底解析，下一次切日刷新后持久化为具体值；依赖每次运行取当前时间的作业需要调整。

## v4.2.0 及之后的 `target_options` 迁移

从 v4.2.0 升级时无需手工改表。服务启动会自动执行一次幂等迁移：

1. 把 `etl_table` 的 `part_kind`、`part_name`、`part_format`、`storage_format`、`compress_format` 回填到 `target_options`。
2. 重建 `vw_etl_table_with_source` 视图。
3. 删除旧的 5 个列。

迁移完成后，目标端专属属性统一存放在 `etl_table.target_options`（jsonb）。全新安装由迁移链 `V0001__baseline.sql` 直接建出当前结构，不需要执行额外迁移。

如果升级日志中出现迁移失败：

- 停止服务，保留日志。
- 从备份恢复数据库。
- 检查数据库用户是否有 `ALTER TABLE`、`CREATE OR REPLACE VIEW` 权限。
- 修复后重新启动，迁移会再次尝试。

## HiveServer2 / HDFS 配置迁移（目标端化）

从旧版本升级时，服务启动会把全局 `HIVE_SERVER2`、`HDFS_PREFIX`、`HDFS_STORAGE_FORMAT`、
`HDFS_COMPRESS_FORMAT`、`HDFS_CONFIG` 以及 `wH` 模板中的 `defaultFS`/`hdfsSitePath` 合并进每个
HDFS 目标端的 `connect_config`：

- 只补缺失键，目标端已有的配置不会被覆盖；
- 迁移完成后删除旧的 `sys_item` 行，系统配置接口和页面不再展示；
- 目标端缺少 `writer_template_key` 时补 `wH`。

**驱动**：迁移会把旧 `HIVE_SERVER2.driverPath` 一并保留到 HDFS 目标端，因此升级后 Hive 操作通常
可以继续使用原来的 standalone jar。新目标端建议把普通 `hive-jdbc*.jar` 放到 `${APP_HOME}/drivers`
（Docker 为 `/app/drivers`）；如果驱动 jar 打包了自己的 Tomcat/SLF4J、无法放入 `drivers/`，在目标端的
「驱动 jar 路径」里单独指定即可。驱动缺失时接口返回 400 并提示驱动目录。

升级后检查：

1. 目标端管理里每个 HDFS 目标端都有 HiveServer2 地址、`defaultFS` 和 HDFS 前缀；
2. 点击「测试连接」返回成功；
3. 执行一次表结构刷新，确认建表和分区正常。

## 回滚


1. 停止应用：

   ```bash
   docker compose stop app
   ```

2. 切回上一个镜像版本或上一份代码。
3. 恢复升级前的数据库备份：

   ```bash
   docker compose exec -T postgres psql -U addax_admin addax_admin < backup-2026-10-31.sql
   ```

4. 启动应用并检查日志。

> 数据库迁移是向前执行的。如果新版本已经写过数据，直接回退代码而不恢复数据库可能造成字段或视图不匹配，因此回滚应同时恢复数据库备份。

## 相关文档

- [Docker 部署](01-docker.md)
- [系统配置](04-config.md)
- [故障排查](../operations/02-troubleshooting.md)
