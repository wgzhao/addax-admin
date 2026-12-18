import Requests from '@/utils/requests';
import type {
  EtlTable,
  VEtlWithSource,
  AddaxJobView,
  EtlColumn,
  EtlStatistic,
  EtlTableChangeLog,
  EtlExecution,
  ColumnMapping,
  CollectionSchemaPreview,
  CollectionPlanPreview,
  CollectionPlanCommitResult,
  TargetContractReport,
} from '@/types/database';
import type { Page, TaskResultDto } from '@/types';
import type { TableFilters } from '@/components/table/filter-fields';

// Single-table refresh runs synchronously (source metadata, target DDL, and
// incremental `__max__*` position queries) and routinely exceeds the 5s default timeout.
export const TABLE_REFRESH_TIMEOUT_MS = 600000;

const asList = (values: (string | number)[]): string | undefined =>
  values.length ? values.join(',') : undefined;

class TableService {
  prefix: string = '/tables';

  // 分页查询采集表
  fetchTableList(
    page: number,
    pageSize: number,
    filters: TableFilters,
    sortBy?: any
  ): Promise<Page<VEtlWithSource>> {
    // `sortBy` 应该是一个包含 sortField 和 sortOrder 的对象
    const params: any = {
      page: page,
      pageSize: pageSize,
      q: filters.q.trim() || undefined,
      statuses: asList(filters.statuses),
      scope: filters.scope,
      sourceIds: asList(filters.sourceIds),
      sourceEnabled: filters.sourceEnabled === 'ANY' ? undefined : filters.sourceEnabled,
      targetIds: asList(filters.targetIds),
      targetDbContains: filters.targetDb.trim() || undefined,
      targetEnabled: filters.targetEnabled === 'ANY' ? undefined : filters.targetEnabled,
      writeModes: asList(filters.writeModes),
      schemaModes: asList(filters.schemaModes),
      durationFrom: filters.durationFrom || undefined,
      durationTo: filters.durationTo || undefined,
      endTimeFrom: filters.endFrom || undefined,
      endTimeTo: filters.endTo || undefined,
      createdFrom: filters.createdFrom || undefined,
      createdTo: filters.createdTo || undefined,
      updatedFrom: filters.updatedFrom || undefined,
      updatedTo: filters.updatedTo || undefined,
      hasLegacyPluginSecret: filters.hasLegacyPluginSecret ? true : undefined,
      sortField: sortBy?.sortField,
      sortOrder: sortBy?.sortOrder,
    };
    return Requests.get(this.prefix, params) as unknown as Promise<Page<VEtlWithSource>>;
  }

  // 查询单个采集表
  fetchTableDetail(tableId: number): Promise<VEtlWithSource> {
    return Requests.get(`${this.prefix}/${tableId}`) as unknown as Promise<VEtlWithSource>;
  }

  // 删除采集表
  delete(tableId: number): Promise<void> {
    return Requests.delete(`${this.prefix}/${tableId}`) as unknown as Promise<void>;
  }

  restore(tableId: number): Promise<VEtlWithSource> {
    return Requests.post(
      `${this.prefix}/${tableId}/restore`,
      {}
    ) as unknown as Promise<VEtlWithSource>;
  }

  fetchExecutions(tableId: number, page = 0, pageSize = 10): Promise<Page<EtlExecution>> {
    return Requests.get(`${this.prefix}/${tableId}/executions`, {
      page,
      pageSize,
    }) as unknown as Promise<Page<EtlExecution>>;
  }

  // 查询表字段对比
  fetchFieldsCompare(tableId: number): Promise<EtlColumn[]> {
    return Requests.get(`${this.prefix}/${tableId}/columns`) as unknown as Promise<EtlColumn[]>;
  }

  fetchColumnMappings(tableId: number): Promise<ColumnMapping[]> {
    return Requests.get(`${this.prefix}/${tableId}/column-mappings`) as unknown as Promise<
      ColumnMapping[]
    >;
  }

  saveColumnMappings(
    tableId: number,
    mappings: Array<{
      sourceColumnName: string;
      targetColumnName: string;
      ordinalNo: number;
    }>
  ): Promise<ColumnMapping[]> {
    return Requests.put(`${this.prefix}/${tableId}/column-mappings`, mappings, {
      timeout: 300000,
    }) as unknown as Promise<ColumnMapping[]>;
  }

  addManualColumn(
    tableId: number,
    payload: {
      sourceName: string;
      sourceType: string;
      targetName?: string;
      dataLength?: number;
      comment?: string;
    }
  ): Promise<EtlColumn[]> {
    return Requests.post(`${this.prefix}/${tableId}/columns`, payload, {
      timeout: 120000,
    }) as unknown as Promise<EtlColumn[]>;
  }

  checkTargetContract(tableId: number): Promise<TargetContractReport> {
    return Requests.post(
      `${this.prefix}/${tableId}/target-contract/check`,
      {},
      { timeout: 120000 }
    ) as unknown as Promise<TargetContractReport>;
  }

  previewExternalSchema(data: {
    sourceId: number;
    sourceDb: string;
    sourceTable: string;
    targetId: number;
    targetDb: string;
    targetTable: string;
    schemaManagementMode: 'EXTERNAL';
    targetOptions: Partial<EtlTable['targetOptions']>;
  }): Promise<CollectionSchemaPreview> {
    return Requests.post(`${this.prefix}/schema-preview`, data, {
      timeout: 300000,
    }) as unknown as Promise<CollectionSchemaPreview>;
  }

  previewCollectionPlans(
    data: Array<{
      sourceId: number;
      sourceDb: string;
      sourceTable: string;
      targetId: number;
      targetDb: string;
      targetTable: string;
      schemaManagementMode: 'MANAGED' | 'EXTERNAL';
      targetOptions: Partial<EtlTable['targetOptions']>;
    }>
  ): Promise<CollectionPlanPreview[]> {
    return Requests.post(`${this.prefix}/schema-plans/preview`, data, {
      timeout: 300000,
    }) as unknown as Promise<CollectionPlanPreview[]>;
  }

  commitCollectionPlans(
    data: Array<{
      table: EtlTable;
      mappings: Array<{
        sourceColumnName: string;
        targetColumnName: string;
        ordinalNo: number;
      }>;
      targetSchemaFingerprint?: string | null;
    }>
  ): Promise<CollectionPlanCommitResult[]> {
    return Requests.post(`${this.prefix}/schema-plans/commit`, data, {
      timeout: 600000,
    }) as unknown as Promise<CollectionPlanCommitResult[]>;
  }

  createExternal(data: {
    table: EtlTable;
    mappings: Array<{
      sourceColumnName: string;
      targetColumnName: string;
      ordinalNo: number;
    }>;
    targetSchemaFingerprint?: string | null;
  }): Promise<EtlTable> {
    return Requests.post(`${this.prefix}/external`, data, {
      timeout: 300000,
    }) as unknown as Promise<EtlTable>;
  }

  // 查询表采集统计
  fetchAddaxResult(tableId: number): Promise<EtlStatistic[]> {
    return Requests.get(`${this.prefix}/${tableId}/statistics`) as unknown as Promise<
      EtlStatistic[]
    >;
  }

  fetchChangeLogs(
    tableId: number,
    page = 0,
    pageSize = 10,
    field?: string
  ): Promise<Page<EtlTableChangeLog>> {
    return Requests.get(`${this.prefix}/${tableId}/changes`, {
      page,
      pageSize,
      field,
    }) as unknown as Promise<Page<EtlTableChangeLog>>;
  }

  // 批量保存采集表
  batchSave(data: EtlTable[]): Promise<number> {
    return Requests.post(`${this.prefix}/batch`, data) as unknown as Promise<number>;
  }

  // 新增或更新单个采集表
  save(data: EtlTable): Promise<EtlTable> {
    if (data.id) {
      // 如果有id，则为更新
      return Requests.put(`${this.prefix}/${data.id}`, data) as unknown as Promise<EtlTable>;
    }
    // 否则为新增
    return Requests.post(this.prefix, data) as unknown as Promise<EtlTable>;
  }

  // 启动采集
  execCollect(tableId: number, timeout = 60000): Promise<string> {
    return Requests.post(
      `${this.prefix}/${tableId}/start`,
      {},
      { timeout }
    ) as unknown as Promise<string>;
  }

  updateSingleTable(id: number, timeout = TABLE_REFRESH_TIMEOUT_MS): Promise<TaskResultDto> {
    return Requests.post(
      `${this.prefix}/${id}/actions/refresh`,
      {},
      { timeout }
    ) as unknown as Promise<TaskResultDto>;
  }

  // 更新表结构
  updateSchema(params: { tid: number; timeout?: number }): Promise<TaskResultDto>;
  updateSchema(params: { mode?: string }): Promise<string | void>;
  updateSchema(params: {
    mode?: string;
    tid?: number;
    timeout?: number;
  }): Promise<TaskResultDto | string | void> {
    if (params.tid) {
      return this.updateSingleTable(params.tid, params.timeout);
    }
    return Requests.post(
      `${this.prefix}/actions/refresh`,
      {},
      { params: { mode: params.mode } }
    ) as unknown as Promise<string | void>;
  }

  // 批量更新表状态
  batchUpdateStatus(data: any): Promise<number> {
    return Requests.post(`${this.prefix}/batch/status`, data) as unknown as Promise<number>;
  }

  // Read-only: structured { kind: 'snapshot' | 'template', job } response; never carries passwords.
  fetchAddaxJob(tableId: number): Promise<AddaxJobView> {
    return Requests.get(`${this.prefix}/${tableId}/addax-job`) as unknown as Promise<AddaxJobView>;
  }

  // Read-only: the Addax job JSON of one execution (requires table operate permission).
  fetchExecutionJob(tableId: number, executionId: number): Promise<string> {
    return Requests.get(
      `${this.prefix}/${tableId}/executions/${executionId}/job`
    ) as unknown as Promise<string>;
  }

  // --- 以下接口在变更表中未定义，暂时保留旧逻辑或标记为待处理 ---

  // 3. 执行采集的命令列表 - 未在变更表中找到，需要确认
  fetchCmdList(tid: string) {
    console.warn('fetchCmdList API endpoint may be outdated.');
    return Requests.get(`/table/cmdList/${tid}`);
  }

  // 4. 使用的表 - 未在变更表中找到，需要确认
  fetchTableUsed(sysid: string, tbl: string) {
    console.warn('fetchTableUsed API endpoint may be outdated.');
    return Requests.get(`/table/scene`, {
      params: {
        tbl: tbl,
        sysId: sysid,
      },
    });
  }
}

export default new TableService();
