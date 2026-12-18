// src/types/database.ts

// 系统字典表 sys_dict
export interface SysDict {
  code: number; // 条目编号
  name?: string; // 条目名称
  classification?: string; // 分类
  remark?: string; // 说明
}

// 字典明细表 sys_item
export interface SysItem {
  dictCode: number; // 字典条目编号
  itemKey: string; // 明细名称
  itemValue?: string; // 明细内容
  remark?: string; // 备注
}

// HIVE表结构信息 etl_tbls
export interface EtlTbls {
  dbId?: number;
  dbName: string; // 数据库名、用户
  dbLocation?: string; // 数据库所在HDFS地址
  tblId?: number;
  tblName: string; // 表名
  tblType?: string; // 表类型（管理表、外部表）
  tblLocation?: string; // 表所在HDFS地址
  cdId?: number;
  colName: string; // 字段名
  colType?: string; // 字段类型
  colComment?: string; // 字段备注
  colIdx?: number; // 字段顺序
  tblComment?: string; // 表注释
}

// HIVE表结构临时表 tb_imp_etl_tbls_tmp
export interface TbImpEtlTblsTmp {
  dbId?: number;
  dbName?: string;
  dbLocation?: string;
  tblId?: number;
  tblName?: string;
  tblType?: string;
  tblLocation?: string;
  cdId?: number;
  colName?: string;
  colType?: string;
  colComment?: string;
  colIdx?: number;
  tblComment?: string;
}

// 采集标志表 tb_imp_flag
export interface TbImpFlag {
  tradedate?: number;
  kind: string;
  fid: string;
  fval?: number;
  dwCltDate: Date;
}

// 采集日志表 tb_imp_jour
export interface TbImpJour {
  kind?: string;
  tradeDate?: number;
  status?: string;
  keyId?: string;
  remark?: string;
  updtDate?: Date;
}

// 日期参数基表 tb_imp_param0
export interface TbImpParam0 {
  paramSou?: string;
  paramKind0?: string;
  paramKind?: string;
  paramName?: string;
  paramRemark?: string;
  paramValue?: string;
}

// 定时计划表 tb_imp_plan
export interface TbImpPlan {
  pnId: string; // 主键，UUID
  pnType?: string; // 定时计划类型，参考参数1064
  pnFixed?: string; // 定点时间
  pnInterval?: number; // 轮询间隔
  pnRange?: string; // 轮询时间区间
  flag?: string; // 标志
  startTime?: Date;
  endTime?: Date;
  bexit?: string; // 是否跳过切日时间段
  runtime?: number;
}

// HIVE表结构信息 tb_imp_tbl_hdp
export interface TbImpTblHdp {
  tid: string;
  hiveOwner?: string;
  hiveTablename: string;
  colName?: string;
  colTypeFull?: string;
  colType?: string;
  colPrecision?: number;
  colScale?: number;
  colIdx?: number;
  tblComment?: string;
  colComment?: string;
  updtDate?: Date;
  cdId?: number;
}

// 用户表 users
export interface Users {
  username: string; // 用户名，主键
  password: string; // 密码
  enabled: boolean; // 是否启用
}

// 权限表 authorities
export interface Authorities {
  username: string; // 用户名，外键
  authority: string; // 权限
}

// 用户组表 groups
export interface Groups {
  id: number; // 主键，自增
  groupName: string; // 组名
}

// 组权限表 group_authorities
export interface GroupAuthorities {
  groupId: number; // 组ID，外键
  authority: string; // 权限
}

// 组成员表 group_members
export interface GroupMembers {
  id: number; // 主键，自增
  username: string; // 用户名
  groupId: number; // 组ID，外键
}

// 采集源表信息 etl_soutab
export interface EtlSoutab {
  tid: string; // 表ID，主键的一部分
  souDbConn: string; // 源数据库连接
  owner: string; // 所有者
  tableName: string; // 表名
  columnName: string; // 字段名，主键的一部分
  dataType?: string; // 数据类型
  dataLength?: number; // 数据长度
  dataPrecision?: number; // 精度
  dataScale?: number; // 小数位
  columnId?: number; // 字段ID
  tableType?: string; // 表类型
  tabComment?: string; // 表注释
  colComment?: string; // 字段注释
  dwCltDate?: Date; // 采集时间
}

// 采集统计表 etl_statistic
export interface EtlStatistic {
  id: number; // 逻辑主键
  tid?: number; // 采集表主键
  executionId?: number; // 产生该统计的执行尝试
  startAt?: Date; // 采集开始时间
  endAt?: Date; // 采集结束时间
  takeSecs?: number; // 采集耗时
  totalBytes?: number; // 采集的总字节数
  byteSpeed?: number; // 采集速度 字节/秒
  recSpeed?: number; // 采集速度 行/秒
  totalRecs?: number; // 采集的总行数
  totalErrors?: number; // 采集时发生错误的行数
  runDate: Date; // 运行时的日期
  bizDate?: Date; // 业务日期
}

// 采集源表 etl_source
export interface EtlSource {
  id: number; // 采集源ID，自增主键
  name: string; // 采集源名称
  url: string; // 采集源JDBC连接串（纯地址，账号密码走独立字段）
  username?: string; // 采集源连接的账号
  pass?: string; // 写请求专用，服务端响应永不返回
  hasStoredPassword?: boolean; // 仅 admin 或具备源 OPERATE 权限时返回
  startAt?: string; // 采集的定时启动时间点
  calendar?: string; // 采集日历：空=自然日，WORK_DAY=工作日(含调休)，TRADE_DAY=交易日
  prerequisite?: string; // 能否开始采集的先决条件
  preScript?: string; // 标志符合条件后的前置脚本
  remark?: string; // 系统备注信息
  enabled?: boolean; // 是否有效
  maxConcurrency?: number; // 最大并发数
  dbType?: string; // mysql/postgresql/.../mongodb/elasticsearch，后端写入
  connectConfig?: MongoConnectConfig | EsConnectConfig | null; // 非 JDBC 源的结构化连接配置（不含密码）
  insightConfig?: InsightThresholds | null; // 数据洞察阈值；空=平台默认
}

export interface InsightThresholds {
  lowRate?: number; // 低变化率阈值(%)
  highRate?: number; // 高变化率阈值(%)
  timeRate?: number; // 耗时变动率阈值(%)
  minDays?: number; // 参与判定的最少有记录天数
}

export interface MongoConnectConfig {
  address: string[];
  database: string;
  authDb?: string;
  options?: Record<string, string>;
}

export interface EsConnectConfig {
  endpoints: string[];
  options?: Record<string, string>;
}

export interface SourceTypeDescriptor {
  type: string;
  label: string;
  description?: string;
  connectionMode: 'JDBC_URL' | 'MONGODB' | string;
  fields: string[];
  capabilities: {
    filterFormat: 'SQL' | 'MONGO_QUERY' | 'ES_DSL' | string;
    splitPk: boolean;
    autoPk: boolean;
    nullLiteralColumns: boolean;
    constantColumns: boolean;
    autoDeleteMissingColumns: boolean;
    caseSensitiveIdentifiers: boolean;
    samplingInference: boolean;
    readerPlugin?: string | null;
  };
  defaultFilter: string;
  readerPluginInstalled?: boolean | null;
}

// Target-specific table attributes, grouped per target family (etl_table.target_options).
export interface HdfsTargetOptions {
  partKind?: string; // partition kind, D = daily; empty means the table is not partitioned
  partName?: string; // target partition column; absent means the table is not partitioned
  partFormat?: string; // date format of the partition value
  storageFormat?: string; // target storage format; falls back to the target endpoint default
  compressFormat?: string; // target compression; falls back to the target endpoint default
  partitionCreationMode?: 'PLATFORM' | 'EXTERNAL';
  partitionBindings?: HdfsPartitionBinding[];
}

export type PartitionDateValueType = 'BIZ_DATE' | 'NATURAL_DATE' | 'WORK_DATE' | 'TRADE_DATE';

export interface HdfsPartitionBinding {
  name: string;
  valueType: PartitionDateValueType | 'CONSTANT';
  value?: string | null;
  format?: string | null;
}

export interface RdbmsTargetOptions {
  businessDateColumn?: string; // snapshot business date column; empty means the target carries no date
  createPrimaryKey?: boolean; // create the target primary key from the source one, default true
}

// Doris owns decisions that cannot be changed after CREATE TABLE: the key model, key columns,
// bucketing and partition. They live per table, next to (not inside) the shared rdbms snapshot option.
export interface DorisTargetOptions {
  keyModel?: 'AUTO' | 'UNIQUE' | 'DUPLICATE' | 'AGGREGATE';
  keyColumns?: string[]; // empty means the mapped source primary key
  distributionType?: 'HASH' | 'RANDOM';
  distributionColumns?: string[]; // empty means the key columns
  buckets?: string; // 'AUTO' or a number as text, as stored by the backend
  replicationNum?: number | null;
  partitionMode?: 'NONE' | 'DYNAMIC';
  partitionColumn?: string;
  partitionStart?: number;
  partitionEnd?: number;
  partitionPrefix?: string;
}

export interface EtlTargetOptions {
  hdfs: HdfsTargetOptions;
  rdbms: RdbmsTargetOptions;
  doris: DorisTargetOptions;
}

// 采集表信息 etl_table
export interface EtlTable {
  id: number; // 表ID，主键
  startAt?: string | null; // 表级调度时间点(HH:mm[:ss])，为空表示继承 etl_source.start_at
  dbType?: string | null; // 采集源类型（视图返回）
  connectConfig?: MongoConnectConfig | EsConnectConfig | null;
  sourceDb: string; // 采集源库名或schema名称或owner名称
  sourceTable: string; // 采集源表名
  targetDb: string; // 目标库名或 schema
  targetTable: string; // 目标表名
  // Target-specific attributes (hdfs / rdbms). Only the section of the picked target family is written;
  // see pickTargetOptions.
  targetOptions?: Partial<EtlTargetOptions>;
  splitPk?: string; // 指定切分字段
  autoPk?: boolean; // 是否自动获取切分字段
  filter?: string; // 采集过滤条件，即where条件
  status?: string; // 当前采集状态：N-还没有采集;W-等待采集;E-采集发生错误;R-正在采集;X-不再采集; U-等待表更新
  retryCnt?: number; // 采集的重试次数
  startTime?: Date; // 本次采集的开始时间
  endTime?: Date; // 本次采集的结束时间
  maxRuntime?: number; // 采集可持续的最大时间
  sid: number; // 采集源ID，对应etl_source表id
  duration?: number; // 采集耗时，单位为秒
  tblComment?: string; // 目标表的注释
  writeMode: string; // 写入模式: overwrite|append|nonConflict
  targetId?: number | null; // 目标端ID，关联 etl_target
  schemaManagementMode?: 'MANAGED' | 'EXTERNAL';
  targetSchemaFingerprint?: string | null;
  readerPluginConfig?: Record<string, unknown> | string | null; // reader.parameter 的自定义配置(JSON对象)
  writerPluginConfig?: Record<string, unknown> | string | null; // writer.parameter 的自定义配置(JSON对象)
  createdAt?: Date; // 创建时间
  updatedAt?: Date; // 更新时间
  retiredAt?: string | null; // 退役时间；非空表示已从日常列表隐藏
  retiredBy?: string | null; // 执行退役操作的用户
}

export interface EtlExecution {
  id: number;
  tid: number;
  jobQueueId?: number | null;
  attemptNo: number;
  bizDate: string;
  status: 'running' | 'succeeded' | 'failed';
  startedAt: string;
  finishedAt?: string | null;
  snapshotVersion: number;
  sourceDb?: string;
  sourceTable?: string;
  sourceCode?: string;
  sourceName?: string;
  sourceId?: number | null;
  targetDb?: string;
  targetTable?: string;
  targetCode?: string;
  targetName?: string;
  jobDigest?: string | null;
  hasJobSnapshot?: boolean;
  errorMessage?: string | null;
  configSnapshot: Record<string, unknown>;
}

// Table candidate view used by the batch-add wizard; adds the approximate row
// count reported by the source metadata scan.
export interface EtlTableView extends EtlTable {
  approxRowCount?: number;
}

export interface EtlTableChangeLog {
  id: number;
  tid: number;
  sourceDb?: string;
  sourceTable?: string;
  targetDb?: string;
  targetTable?: string;
  changedFields: string[] | string;
  oldValues: Record<string, unknown>;
  newValues: Record<string, unknown>;
  changedAt?: string;
  changedBy?: string | null;
}

export interface TableMeta {
  name: string; // 表名
  comment?: string; // 表注释
  approxRowCount?: number; // 近似行数
}

// 指定采集路由下可新增或可恢复的源表
export interface CollectableTable {
  name: string;
  comment?: string | null;
  approxRowCount?: number | null;
  state: 'AVAILABLE' | 'RETIRED';
  definitionId?: number | null;
  retiredAt?: string | null;
  retiredBy?: string | null;
}

export interface VEtlWithSource extends EtlTable {
  targetOptions: EtlTargetOptions;
  name: string; // 采集源名称
  url?: string; // 采集源连接串（地址元数据；账号与结构化配置不随表 API 返回）
  sourceStartAt?: string; // 采集源的定时启动时间点(HH:mm[:ss])
  prerequisite?: string; // 能否开始采集的先决条件
  preScript?: string; // 标志符合条件后的前置脚本
  remark?: string; // 系统备注信息
  enabled?: boolean; // 是否有效
  targetType?: string;
  // Authoritative routing key of the target (`wH` Hive/HDFS, `wR` RDBMS, `wD` Doris); targetType is
  // display-only except for DORIS, where it disambiguates the MySQL-protocol JDBC URL.
  targetWriterTemplateKey?: string;
  targetCode?: string;
  targetName?: string;
  targetEnabled?: boolean;
}

export interface EtlTarget {
  id?: number;
  code: string;
  name: string;
  targetType: string;
  connectConfig?: string;
  writerTemplateKey?: string;
  enabled?: boolean;
  isDefault?: boolean;
  remark?: string;
  hasStoredPassword?: boolean; // 仅 admin 返回，connectConfig 中省略 password
}

export interface AddaxJobView {
  kind: 'snapshot' | 'template';
  job: string;
}
// 采集表字段信息 etl_column
export interface EtlColumn {
  tid: number; // 采集表主键ID，对应etl_table中的id
  columnName?: string; // 原表字段名称
  columnId?: number; // 列ID，用于排序字段
  sourceType?: string; // 源表的数据类型
  dataLength?: number; // 数据长度
  dataPrecision?: number; // 精度
  dataScale?: number; // 小数位
  tblComment?: string; // 表注释
  colComment?: string; // 字段注释
  sourceMeta?: SourceFieldMeta | null; // MongoDB 字段采样证据
  targetType: string; // 目标表对应的类型
  targetTypeFull?: string; // 目标表字段的完整类型，比如decimal(10,3)
  updateAt?: Date; // 更新时间
}

export interface SourceFieldMeta {
  sampleSize: number;
  present: number;
  missing: number;
  nullCount: number;
  types: Record<string, number>;
}

export interface ColumnMapping {
  id?: number | null;
  sourceColumnName: string;
  targetColumnName: string;
  ordinalNo: number;
  sourceActive: boolean;
  sourceType?: string | null;
  targetType?: string | null;
  targetTypeFull?: string | null;
  comment?: string | null;
  sourceMeta?: SourceFieldMeta | null;
  updatedAt?: string | null;
}

export interface TargetTableColumn {
  name: string;
  type: string;
  size: number;
  scale: number;
  nullable: boolean;
  defaultValue?: string | null;
  autoIncrement: boolean;
  ordinal: number;
}

export interface TargetTableMetadata {
  exists: boolean;
  columns: TargetTableColumn[];
  partitions: Array<{ name: string; type: string }>;
  primaryKeys: string[];
  uniqueKeys: string[];
}

export interface TargetContractFinding {
  severity: 'ERROR' | 'WARNING';
  code: string;
  column?: string | null;
  expected?: string | null;
  actual?: string | null;
  message: string;
}

export interface TargetContractReport {
  status: 'READY' | 'WARNING' | 'ERROR';
  checkedAt: string;
  fingerprint: string;
  target: TargetTableMetadata;
  findings: TargetContractFinding[];
}

export interface SourceColumnMetadata {
  name: string;
  type: string;
  size: number;
  precision?: number | null;
  scale?: number | null;
  comment?: string | null;
  nullable?: boolean;
  primaryKey?: boolean;
  suggestedTargetName?: string | null;
  sourceMeta?: SourceFieldMeta | null;
}

export interface SchemaPreviewSuggestion {
  sourceColumnName: string;
  targetColumnName?: string | null;
  confirmed: boolean;
  sourceType: string;
  targetType?: string | null;
  finding?: TargetContractFinding | null;
}

export interface CollectionSchemaPreview {
  sourceColumns: SourceColumnMetadata[];
  targetTable: TargetTableMetadata;
  suggestions: SchemaPreviewSuggestion[];
  unmatchedSourceColumns: string[];
  unmatchedTargetColumns: string[];
  targetSchemaFingerprint?: string | null;
  targetOptions?: Partial<EtlTargetOptions> | null;
  findings: TargetContractFinding[];
}

export interface PlannedTargetColumn {
  name: string;
  sourceColumnName?: string | null;
  type: string;
  nullable: boolean;
  primaryKey?: boolean;
  comment?: string | null;
  role: 'SOURCE' | 'BUSINESS_DATE' | 'EXISTING' | string;
  ordinal: number;
}

export interface CollectionPlanPreview {
  sourceDb: string;
  sourceTable: string;
  targetDb: string;
  targetTable: string;
  schemaManagementMode: 'MANAGED' | 'EXTERNAL';
  status: 'READY' | 'WARNING' | 'ERROR';
  action: 'CREATE_TABLE' | 'UPDATE_TABLE' | 'VALIDATE_EXTERNAL' | 'BLOCKED' | string;
  summary: string;
  sourceColumns: SourceColumnMetadata[];
  actualTargetTable: TargetTableMetadata;
  plannedColumns: PlannedTargetColumn[];
  plannedPartitions: Array<{ name: string; type: string }>;
  mappings: SchemaPreviewSuggestion[];
  targetSchemaFingerprint?: string | null;
  targetOptions?: Partial<EtlTargetOptions> | null;
  planDdl?: string | null;
  findings: TargetContractFinding[];
}

export interface CollectionPlanCommitResult {
  tableId?: number | null;
  sourceTable: string;
  targetTable: string;
  status: 'CREATED' | 'FAILED';
  message: string;
}

export interface CollectionPlanReviewRow {
  table: EtlTableView;
  plan: CollectionPlanPreview;
  mappings: Array<{
    sourceColumnName: string;
    targetColumnName?: string | null;
    ordinalNo: number;
  }>;
  included: boolean;
}

// 采集任务模板 etl_job
export interface EtlJob {
  tid: number; // 采集表主键
  job: string; // addax任务模板
}

// Addax日志表 addax_log
export interface AddaxLog {
  id: number; // 主键，自增
  tid: number; // 采集表主键
  executionId?: number; // 对应执行尝试
  runAt?: Date; // 运行时间
  runDate?: Date; // 运行日期
  log?: string; // 日志内容
}

// Addax统计表 tb_addax_sta
export interface TbAddaxSta {
  pkid: string; // 主键，UUID
  jobname?: string; // 作业名称
  startTs?: number; // 开始时间戳
  endTs?: number; // 结束时间戳
  takeSecs?: number; // 耗时秒数
  byteSpeed?: number; // 字节速度
  recSpeed?: number; // 记录速度
  totalRec?: number; // 总记录数
  totalErr?: number; // 总错误数
  updtDate?: Date; // 更新时间
}

// 消息提醒表 notification
export interface Notification {
  id: number; // 自动生成主键
  phone: string; // 接收人号码或其他唯一标识，用逗号分隔
  msg: string; // 消息内容
  sms?: string; // 是否发送短信，发送成功后置为y
  im?: string; // 是否发送企微，发送成功后置为y
  call?: string; // 是否拨打语音，拨打成功后置为y
  createAt: Date; // 消息生成的时间，自动生成
}

export interface DbConnect {
  url: string;
  username?: string;
  password?: string;
}
// ========== 兼容性接口和业务组合接口 ==========

// 原有的业务接口，保持兼容性
export interface ETLAndDS {
  sysKind: string;
  sysid: string;
  sysName: string;
  dbConstr: string;
  dbUser: string;
}

export interface MainTable {
  id: number;
  sysName: string;
  souSysid: string;
  souOwner: string;
  souTable: string;
  souFilter: string;
  souSplit: string;
  destSysid: string;
  destOwner: string;
  destTable: string;
  destSplit: string;
  bcreate: string;
  bupdate: string;
  realtimeInterval: string;
  realtimeTaskgroup: string;
  realtimeSouOwner: string;
  realtimeSouFilter: string;
  realtimeFixed: string;
  etlKind: string;
  realtimeIntervalRange: string;
  afterRetryPntype: string;
  afterRetryFixed: string;
  startTime: string;
  endTime: string;
  runtime: string;
  tid: string;
  runtimeAdd: string;
  remark: string;
}
