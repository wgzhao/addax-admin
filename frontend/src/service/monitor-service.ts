// 采集聚合数据：首页「今日运行」与数据治理「数据洞察」共用。
// 面向前端页面的 运行监控 已下线，接口路径暂时保留以兼容现有调用方。
import Requests from '@/utils/requests';

export type InsightType =
  | 'missingCollect'
  | 'emptyCollect'
  | 'noChange'
  | 'lowChange'
  | 'highChange'
  | 'timeChange'
  | 'reconcileFail';

export interface InsightTrend {
  from: string;
  to: string;
  recs: (number | null)[];
  secs: (number | null)[];
}

export interface InsightItem {
  tid: number;
  sid: number | null;
  sourceName: string;
  sourceDb: string;
  sourceTable: string;
  targetId: number | null;
  targetType: string | null;
  targetName: string | null;
  targetDb: string;
  targetTable: string;
  writeMode: string;
  status: string;
  types: InsightType[];
  severity: number;
  staticDays: number | null;
  lastSuccessBizDate: string | null;
  startDate: string | null;
  endDate: string | null;
  dayCount: number | null;
  zeroDays: number | null;
  minRecs: number | null;
  maxRecs: number | null;
  changeRatePct: number | null;
  minSecs: number | null;
  maxSecs: number | null;
  timeChangeRatePct: number | null;
  expectedDays: number | null;
  actualDays: number | null;
  missingDays: number | null;
  firstMissingDate: string | null;
  lastMissingDate: string | null;
  lastCollectDate: string | null;
  missingDates: string[];
  reconcileFailDays: number | null;
  reconcileLastDate: string | null;
  reconcileDiff: number | null;
  reconcileMessage: string | null;
  trend: InsightTrend | null;
}

export interface InsightSourceSummary {
  sid: number;
  sourceName: string;
  monitoredTables: number;
  anomalyTables: number;
  byType: Record<InsightType, number>;
  anomalyRate: number;
}

export interface InsightSummary {
  monitoredTables: number;
  tablesWithStats: number;
  anomalyTables: number;
  byType: Record<InsightType, number>;
  bySource: InsightSourceSummary[];
}

export interface InsightAckItem {
  tid: number;
  anomalyType: InsightType;
  reason: string | null;
  expiresOn: string;
  createdBy: string;
  createdAt: string;
  sourceName: string;
  sourceDb: string;
  sourceTable: string;
}

export interface InsightAckRequest {
  tid: number;
  types: InsightType[];
  days: number;
  reason?: string;
}

export interface InsightResponse {
  bizDate: string;
  fromDate: string;
  toDate: string;
  days: number;
  summary: InsightSummary;
  items: InsightItem[];
  page: number;
  pageSize: number;
  total: number;
}

export interface InsightParams {
  days?: number;
  from?: string;
  to?: string;
  sourceIds?: string;
  targetIds?: string;
  targetDb?: string;
  calendars?: string;
  dbTypes?: string;
  keyword?: string;
  types?: string;
  lowRate?: number;
  highRate?: number;
  timeRate?: number;
  minDays?: number;
  minStaticDays?: number;
  page?: number;
  pageSize?: number;
  sortBy?: string;
  sortDir?: string;
}

class MonitorService {
  prefix = '/monitor';

  // 数据源完成情况：首页今日运行时间轴
  fetchAccomplishList(): Promise<Array<Map<string, any>>> {
    return Requests.get(this.prefix + '/accomplish') as unknown as Promise<Array<Map<string, any>>>;
  }

  // 数据洞察：同一业务日期窗口下的六类异常，按表合并并分页
  insightReport(params?: InsightParams): Promise<InsightResponse> {
    const query: Record<string, string | number> = {};
    Object.entries(params || {}).forEach(([key, value]) => {
      if (value === undefined || value === null || value === '') return;
      query[key] = value as string | number;
    });
    return Requests.get(this.prefix + '/insights', query) as unknown as Promise<InsightResponse>;
  }

  listInsightAcks(): Promise<InsightAckItem[]> {
    return Requests.get(this.prefix + '/insights/acks') as unknown as Promise<InsightAckItem[]>;
  }

  createInsightAck(data: InsightAckRequest): Promise<number> {
    return Requests.post(this.prefix + '/insights/acks', data) as unknown as Promise<number>;
  }

  deleteInsightAck(tid: number): Promise<number> {
    return Requests.delete(
      this.prefix + `/insights/acks/${tid}`
    ) as unknown as Promise<number>;
  }
}
export const monitorService = new MonitorService();
