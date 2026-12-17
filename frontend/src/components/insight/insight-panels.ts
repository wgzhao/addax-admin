import type { DataTableHeader } from 'vuetify';
import type { InsightItem, InsightType } from '@/service/monitor-service';

export type InsightTabKey = 'all' | InsightType;

export const INSIGHT_TABS: { key: InsightTabKey; label: string }[] = [
  { key: 'all', label: '全部异常' },
  { key: 'missingCollect', label: '缺采' },
  { key: 'emptyCollect', label: '空采' },
  { key: 'noChange', label: '无变化' },
  { key: 'lowChange', label: '低变化' },
  { key: 'highChange', label: '高变化' },
  { key: 'timeChange', label: '耗时异常' },
  { key: 'reconcileFail', label: '对账失败' },
];

export const TYPE_META: Record<InsightType, { label: string; color: string; icon: string }> = {
  missingCollect: { label: '缺采', color: 'error', icon: 'mdi-calendar-remove-outline' },
  emptyCollect: { label: '空采', color: 'deep-orange', icon: 'mdi-database-alert-outline' },
  noChange: { label: '无变化', color: 'warning', icon: 'mdi-swap-horizontal-off' },
  lowChange: { label: '低变化', color: 'amber-darken-2', icon: 'mdi-trending-flat' },
  highChange: { label: '高变化', color: 'deep-purple', icon: 'mdi-trending-up' },
  timeChange: { label: '耗时异常', color: 'indigo', icon: 'mdi-timer-alert-outline' },
  reconcileFail: { label: '对账失败', color: 'pink-darken-2', icon: 'mdi-scale-balance' },
};

export const WRITE_MODE_LABEL: Record<string, string> = {
  overwrite: '覆盖 overwrite',
  append: '追加 append',
  nonConflict: '不冲突 nonConflict',
  insert: '插入 insert',
};

export function formatTargetTable(item: InsightItem): string {
  const targetDb = String(item.targetDb ?? '').trim();
  const targetTable = String(item.targetTable ?? '').trim();
  if (!targetDb && !targetTable) return '未指定目标端';
  if (!targetDb) return targetTable;
  if (!targetTable) return targetDb;
  return `${targetDb}.${targetTable}`;
}

export function formatSourceTable(item: InsightItem): string {
  const db = String(item.sourceDb ?? '').trim();
  const table = String(item.sourceTable ?? '').trim();
  return db ? `${db}.${table}` : table;
}

export function severityLabel(severity: number): string {
  if (severity >= 90) return '高';
  if (severity >= 70) return '中';
  if (severity >= 50) return '低';
  return '提示';
}

export function severityColor(severity: number): string {
  if (severity >= 90) return 'error';
  if (severity >= 70) return 'warning';
  if (severity >= 50) return 'info';
  return 'grey';
}

export function compactMissingDates(item: InsightItem): string {
  const dates = item.missingDates ?? [];
  if (!dates.length) return '-';
  if (dates.length <= 2) return dates.join('、');
  return `${dates[0]} ~ ${dates[dates.length - 1]}（共 ${dates.length} 天）`;
}

export function hasMissingDates(item: InsightItem): boolean {
  return (item.missingDates ?? []).length > 0;
}

export function formatWindow(item: InsightItem): string {
  if (!item.startDate && !item.endDate) return '-';
  if (item.startDate === item.endDate) return item.startDate || '-';
  return `${item.startDate || '-'} ~ ${item.endDate || '-'}`;
}

export function formatPercent(value: number | null | undefined): string {
  return value == null ? '-' : `${value}%`;
}

export function formatNumber(value: number | null | undefined): string {
  return value == null ? '-' : String(value);
}

export function formatStaticDays(value: number | null | undefined): string {
  return value == null ? '-' : `${value} 天`;
}

export function typeLabel(type: InsightType): string {
  return TYPE_META[type]?.label ?? type;
}

export function buildInsightHeaders(tab: InsightTabKey): DataTableHeader[] {
  const headers: DataTableHeader[] = [
    { title: '表', key: 'sourceTable', align: 'start', width: 260 },
    { title: '采集源', key: 'sourceName', align: 'start', width: 150 },
    { title: '目标端 / 目标库表', key: 'target', align: 'start', width: 240, sortable: false },
  ];

  if (tab === 'all') {
    headers.push({ title: '异常', key: 'types', align: 'start', width: 250, sortable: false });
    headers.push({ title: '趋势', key: 'trend', align: 'start', width: 130, sortable: false });
    headers.push({ title: '静态天数', key: 'staticDays', align: 'end', width: 100 });
    headers.push({ title: '缺采天数', key: 'missingDays', align: 'end', width: 100 });
    headers.push({ title: '最近成功', key: 'lastSuccessBizDate', align: 'end', width: 130 });
  } else if (tab === 'noChange') {
    headers.push({ title: '趋势', key: 'trend', align: 'start', width: 130, sortable: false });
    headers.push({ title: '记录数', key: 'maxRecs', align: 'end', width: 110 });
    headers.push({ title: '采集天数', key: 'dayCount', align: 'end', width: 100 });
    headers.push({ title: '窗口', key: 'window', align: 'start', width: 190, sortable: false });
    headers.push({ title: '静态天数', key: 'staticDays', align: 'end', width: 110 });
    headers.push({ title: '最近成功', key: 'lastSuccessBizDate', align: 'end', width: 130 });
  } else if (tab === 'emptyCollect') {
    headers.push({ title: '趋势', key: 'trend', align: 'start', width: 130, sortable: false });
    headers.push({ title: '空采天数', key: 'zeroDays', align: 'end', width: 110 });
    headers.push({ title: '采集天数', key: 'dayCount', align: 'end', width: 100 });
    headers.push({ title: '最大记录数', key: 'maxRecs', align: 'end', width: 110 });
    headers.push({ title: '窗口', key: 'window', align: 'start', width: 190, sortable: false });
    headers.push({ title: '最近成功', key: 'lastSuccessBizDate', align: 'end', width: 130 });
  } else if (tab === 'lowChange' || tab === 'highChange') {
    headers.push({ title: '趋势', key: 'trend', align: 'start', width: 130, sortable: false });
    headers.push({ title: '最小记录数', key: 'minRecs', align: 'end', width: 110 });
    headers.push({ title: '最大记录数', key: 'maxRecs', align: 'end', width: 110 });
    headers.push({ title: '变化率', key: 'changeRatePct', align: 'end', width: 100 });
    headers.push({ title: '采集天数', key: 'dayCount', align: 'end', width: 100 });
    headers.push({ title: '静态天数', key: 'staticDays', align: 'end', width: 110 });
  } else if (tab === 'timeChange') {
    headers.push({ title: '趋势', key: 'trend', align: 'start', width: 130, sortable: false });
    headers.push({ title: '最小耗时(s)', key: 'minSecs', align: 'end', width: 110 });
    headers.push({ title: '最大耗时(s)', key: 'maxSecs', align: 'end', width: 110 });
    headers.push({ title: '变动率', key: 'timeChangeRatePct', align: 'end', width: 100 });
    headers.push({ title: '采集天数', key: 'dayCount', align: 'end', width: 100 });
    headers.push({ title: '静态天数', key: 'staticDays', align: 'end', width: 110 });
  } else if (tab === 'missingCollect') {
    headers.push({ title: '应采', key: 'expectedDays', align: 'end', width: 80 });
    headers.push({ title: '实采', key: 'actualDays', align: 'end', width: 80 });
    headers.push({ title: '缺失', key: 'missingDays', align: 'end', width: 80 });
    headers.push({ title: '首次缺失', key: 'firstMissingDate', align: 'start', width: 120 });
    headers.push({ title: '最近缺失', key: 'lastMissingDate', align: 'start', width: 120 });
    headers.push({
      title: '缺失日期',
      key: 'missingDates',
      align: 'start',
      width: 300,
      sortable: false,
    });
    headers.push({ title: '最近采集', key: 'lastCollectDate', align: 'start', width: 120 });
  } else if (tab === 'reconcileFail') {
    headers.push({ title: '失败天数', key: 'reconcileFailDays', align: 'end', width: 110 });
    headers.push({ title: '最大差异', key: 'reconcileDiff', align: 'end', width: 110 });
    headers.push({ title: '最近失败', key: 'reconcileLastDate', align: 'start', width: 120 });
    headers.push({
      title: '说明',
      key: 'reconcileMessage',
      align: 'start',
      width: 320,
      sortable: false,
    });
    headers.push({ title: '最近成功', key: 'lastSuccessBizDate', align: 'end', width: 130 });
  }

  headers.push({ title: '操作', key: 'actions', align: 'center', width: 190, sortable: false });
  return headers;
}
