import type { LocationQuery } from 'vue-router';

/**
 * Everything the insight page filters by. The URL is the source of truth: a shared link
 * must open the same source, window and thresholds, not just the same tab.
 */
export interface InsightFilters {
  days: number;
  from: string;
  to: string;
  sourceIds: number[];
  targetIds: number[];
  targetDb: string;
  calendars: string[];
  dbTypes: string[];
  keyword: string;
  lowRate: number;
  highRate: number;
  timeRate: number;
  minDays: number;
  minStaticDays: number;
}

export function defaultInsightFilters(): InsightFilters {
  return {
    days: 15,
    from: '',
    to: '',
    sourceIds: [],
    targetIds: [],
    targetDb: '',
    calendars: [],
    dbTypes: [],
    keyword: '',
    lowRate: 2,
    highRate: 40,
    timeRate: 40,
    minDays: 2,
    minStaticDays: 0,
  };
}

function firstText(value: LocationQuery[string]): string {
  if (typeof value === 'string') return value;
  if (Array.isArray(value) && typeof value[0] === 'string') return value[0];
  return '';
}

function splitCsv(value: LocationQuery[string]): string[] {
  return firstText(value)
    .split(',')
    .map(item => item.trim())
    .filter(Boolean);
}

function parseIds(value: LocationQuery[string]): number[] {
  return splitCsv(value)
    .map(Number)
    .filter(item => Number.isFinite(item));
}

function parseNumber(value: LocationQuery[string], fallback: number): number {
  const raw = firstText(value);
  const parsed = Number(raw);
  return raw !== '' && Number.isFinite(parsed) ? parsed : fallback;
}

function parseDate(value: LocationQuery[string]): string {
  const raw = firstText(value).trim();
  return /^\d{4}-\d{2}-\d{2}$/.test(raw) ? raw : '';
}

export function queryToInsightFilters(query: LocationQuery): InsightFilters {
  const defaults = defaultInsightFilters();
  const from = parseDate(query.from);
  const to = parseDate(query.to);
  return {
    days: parseNumber(query.days, defaults.days),
    // A half-open custom range is ignored; the server would fall back to `days` anyway.
    from: from && to ? from : '',
    to: from && to ? to : '',
    sourceIds: parseIds(query.sources),
    targetIds: parseIds(query.targets),
    targetDb: firstText(query.targetDb),
    calendars: splitCsv(query.calendars),
    dbTypes: splitCsv(query.dbTypes),
    keyword: firstText(query.q),
    lowRate: parseNumber(query.lowRate, defaults.lowRate),
    highRate: parseNumber(query.highRate, defaults.highRate),
    timeRate: parseNumber(query.timeRate, defaults.timeRate),
    minDays: parseNumber(query.minDays, defaults.minDays),
    minStaticDays: parseNumber(query.minStaticDays, defaults.minStaticDays),
  };
}

/** Canonical output so the same condition set always produces the same URL. */
export function insightFiltersToQuery(input: InsightFilters): Record<string, string> {
  const query: Record<string, string> = {};
  if (input.from && input.to) {
    query.from = input.from;
    query.to = input.to;
  } else if (input.days !== 15) {
    query.days = String(input.days);
  }
  if (input.sourceIds.length) {
    query.sources = [...input.sourceIds].sort((a, b) => a - b).join(',');
  }
  if (input.targetIds.length) {
    query.targets = [...input.targetIds].sort((a, b) => a - b).join(',');
  }
  const targetDb = input.targetDb.trim();
  if (targetDb) query.targetDb = targetDb;
  if (input.calendars.length) query.calendars = [...input.calendars].sort().join(',');
  if (input.dbTypes.length) query.dbTypes = [...input.dbTypes].sort().join(',');
  if (input.keyword.trim()) query.q = input.keyword.trim();
  if (input.lowRate !== 2) query.lowRate = String(input.lowRate);
  if (input.highRate !== 40) query.highRate = String(input.highRate);
  if (input.timeRate !== 40) query.timeRate = String(input.timeRate);
  if (input.minDays !== 2) query.minDays = String(input.minDays);
  if (input.minStaticDays > 0) query.minStaticDays = String(input.minStaticDays);
  return query;
}

/** Short human labels for the active-condition chips. */
export function insightFilterChips(
  filters: InsightFilters,
  lookups: { sourceNames: Map<number, string>; targetNames: Map<number, string> }
): { key: string; label: string; text: string }[] {
  const chips: { key: string; label: string; text: string }[] = [];
  if (filters.from && filters.to) {
    chips.push({ key: 'window', label: '业务日期', text: `${filters.from} ~ ${filters.to}` });
  } else {
    chips.push({ key: 'window', label: '业务日期', text: `近 ${filters.days} 天` });
  }
  if (filters.sourceIds.length) {
    chips.push({
      key: 'sources',
      label: '采集源',
      text: filters.sourceIds.map(id => lookups.sourceNames.get(id) ?? `#${id}`).join('、'),
    });
  }
  if (filters.targetIds.length) {
    chips.push({
      key: 'targets',
      label: '目标端',
      text: filters.targetIds.map(id => lookups.targetNames.get(id) ?? `#${id}`).join('、'),
    });
  }
  if (filters.targetDb.trim()) {
    chips.push({ key: 'targetDb', label: '目标库', text: filters.targetDb.trim() });
  }
  if (filters.calendars.length) {
    chips.push({ key: 'calendars', label: '采集日历', text: filters.calendars.join('、') });
  }
  if (filters.dbTypes.length) {
    chips.push({ key: 'dbTypes', label: '源端类型', text: filters.dbTypes.join('、') });
  }
  if (filters.keyword.trim()) {
    chips.push({ key: 'keyword', label: '关键字', text: filters.keyword.trim() });
  }
  if (filters.minStaticDays > 0) {
    chips.push({
      key: 'minStaticDays',
      label: '无变化',
      text: `≥ ${filters.minStaticDays} 天`,
    });
  }
  if (filters.lowRate !== 2 || filters.highRate !== 40 || filters.timeRate !== 40) {
    chips.push({
      key: 'thresholds',
      label: '阈值',
      text: `低 ${filters.lowRate}% / 高 ${filters.highRate}% / 耗时 ${filters.timeRate}%`,
    });
  }
  return chips;
}

export function clearInsightChip(filters: InsightFilters, key: string): void {
  switch (key) {
    case 'window':
      filters.from = '';
      filters.to = '';
      filters.days = 15;
      break;
    case 'sources':
      filters.sourceIds = [];
      break;
    case 'targets':
      filters.targetIds = [];
      break;
    case 'targetDb':
      filters.targetDb = '';
      break;
    case 'calendars':
      filters.calendars = [];
      break;
    case 'dbTypes':
      filters.dbTypes = [];
      break;
    case 'keyword':
      filters.keyword = '';
      break;
    case 'minStaticDays':
      filters.minStaticDays = 0;
      break;
    case 'thresholds':
      filters.lowRate = 2;
      filters.highRate = 40;
      filters.timeRate = 40;
      break;
  }
}
