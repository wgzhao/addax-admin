# ADR-0024: 运行日期上下文与执行快照

- 状态：Accepted
- 日期：2026-11-30
- 关联：ADR-0001（退役与执行快照）、ADR-0012（模板占位符契约）、ADR-0022（编号迁移）

## 背景

生产 tid=1573（sid=34，采集日历=自然日）暴露了两个同源缺陷：

1. 在「采集任务配置」里手工编辑 JSON 后点击采集，执行的仍是旧内容。原因是队列行日期来自采集源日历，
   而全局 `BIZ_DATE` 锚定交易日；两者不等时执行分支调用 `getJobContentForDate` 重新生成，静默丢弃手工编辑。
2. 同一张表的面板显示 `logdate=20261127`（交易日），而 job 文件和落地分区是 `20261129`（自然日）。
   `etl_job` 是最近一次「生成模板」的渲染结果，生成与执行用了两套日期。

根因是把「当前日期」当成进程级全局状态。一次补采、一次手工执行、一次跨切日的刷新，都可以有不同的
业务日期；只要它们共享一个全局值，生成、执行、分区创建就会各说各话。

## 决策

### 1. 日期是运行上下文，不是全局状态

新增 `RunDateContext(effective, natural, work, trade)`：

- `effective`：本次运行的业务日期，由该表采集源的采集日历决定。
- `natural` / `work` / `trade`：以 `effective` 为锚、各自日历「当日或之前最近的日期」。补采因此
  不需要特殊分支：目标日期就是 `effective`，其余历法自然收敛到它之前。
- 生成、执行、分区创建全部接收同一个上下文，不再读取全局 `BIZ_DATE`。
- 兼容模式：`${biz_*}` 继续存在，绑定 `effective`；存量模板零改动。跨历法取值用显式
  `${nature_*}` / `${work_*}` / `${trade_*}`，分区绑定新增 `NATURAL_DATE` / `WORK_DATE` /
  `TRADE_DATE` 三种取值方式。

### 2. 切日刷新整轮固定一个时钟

`refreshAllTableResources` 在轮次开始时取一次 `LocalDateTime`，每张表用
`contextForTable(calendar, clock)` 计算。否则一轮刷新跨越切日时刻时，前后几张表会被写入两个业务日期。
单表手工刷新同样只取一次时钟。

### 3. 模板缓存记录生成日期，执行按日期命中

`etl_job` 新增 `generated_for_date` 与 `generated_calendar`：

- 补采永远现场渲染，且**不写** `etl_job`，历史补采不能覆盖当前周期的模板。
- 正常执行只有 `generated_for_date == effective` 时才复用缓存；否则现场渲染并回写缓存。
- 升级前遗留的模板没有生成日期，首次执行必然重生成一次，因此部署窗口不会执行到上一周期的
  partition path 和冻结日期。

### 4. 执行快照保存实际执行的 JSON

`etl_execution` 新增 `job_snapshot text`，与已有的 `job_digest` 一起写入，只写一次、不可变：

- 用 `text` 而不是 `jsonb`：`jsonb` 会规范化键序与空白，不再是「实际交给 addax 的原文」；
  PostgreSQL 的 TOAST 对两者都会压缩。
- `job_snapshot` 标记 `@JsonIgnore`：执行列表对所有登录角色可读，而任务 JSON 含连接凭据。
  列表只返回 `hasJobSnapshot` 布尔值。读取有两个入口，均保持 `requireTableOperate`：
  「采集作业配置」走 `GET /tables/{id}/addax-job`（最近一次），
  「执行快照」页每行的「任务 JSON」走 `GET /tables/{id}/executions/{executionId}/job`（某一次）。
- 保留策略按表保留最近 30 条；更早的只清空 `job_snapshot`，不删除执行行（统计、流水和日志以外键
  引用它们）。

### 5. 下线手工编辑任务 JSON

`PUT /tables/{id}/addax-job` 与 `JobContentService.updateJobContent` 删除，前端「采集作业配置」
改为只读的「最近执行任务」，优先展示执行快照，未执行过时退回当前模板。可编辑的唯一真相源回到
采集表定义（过滤条件、插件配置、目标端配置），改变后按既有流程重新生成模板。

## 影响

- **迁移**：V0006（`etl_job` 两列）、V0007（`etl_execution.job_snapshot`），均可空、可回滚。
- **API**：删除 `PUT /tables/{id}/addax-job`；`GET /tables/{id}/addax-job` 改为返回最近执行内容；
  新增 `GET /tables/{id}/executions/{executionId}/job` 返回某次执行的 JSON 原文。
- **行为**：`task/` 文件名、分区路径、`${biz_*}` 统一跟随每张表自己的业务日期；交易日/工作日源在
  休息日不再被自然日模板污染。
- **未变**：看板与统计仍使用全局交易日锚点；`job/<yyyy-mm-dd>` 目录继续存在，它是传给 addax 的
  输入文件，不是归档快照。
