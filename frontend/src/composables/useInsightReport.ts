import { computed, onMounted, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { monitorService } from '@/service/monitor-service';
import type { InsightItem, InsightParams, InsightResponse } from '@/service/monitor-service';
import {
  INSIGHT_TABS,
  type InsightTabKey,
} from '@/components/insight/insight-panels';
import {
  clearInsightChip,
  defaultInsightFilters,
  insightFilterChips,
  insightFiltersToQuery,
  queryToInsightFilters,
  type InsightFilters,
} from '@/components/insight/insight-query';
import { useInsightOptions } from '@/composables/useInsightOptions';
import { notify } from '@/stores/notifier';

/**
 * Data-insight state machine: filters, URL hydration, pagination and the report request.
 * Keeping it here lets the page stay a layout while the table/filter components stay dumb.
 */
export function useInsightReport() {
  const route = useRoute();
  const router = useRouter();
  const { sourceOptions, targetOptions, calendarOptions, dbTypeOptions, loadOptions } =
    useInsightOptions();

  const filters = ref<InsightFilters>(defaultInsightFilters());
  const activeType = ref<InsightTabKey>('all');
  const page = ref(1);
  const pageSize = ref(20);
  const sortBy = ref<{ key: string; order: 'asc' | 'desc' }[]>([
    { key: 'severity', order: 'desc' },
  ]);

  const data = ref<InsightResponse | null>(null);
  const items = ref<InsightItem[]>([]);
  const total = ref(0);
  const loading = ref(false);
  const error = ref('');
  const selected = ref<number[]>([]);
  const lastRequested = ref('');
  const advancedOpen = ref(false);

  const lookups = computed(() => ({
    sourceNames: new Map(sourceOptions.value.map(item => [item.value, item.label])),
    targetNames: new Map(targetOptions.value.map(item => [item.value, item.label])),
  }));
  const chips = computed(() => insightFilterChips(filters.value, lookups.value));
  const activeTabLabel = computed(
    () => INSIGHT_TABS.find(tab => tab.key === activeType.value)?.label ?? '异常'
  );
  const windowText = computed(() =>
    data.value ? `${data.value.fromDate} ~ ${data.value.toDate}` : '按业务日期计算窗口'
  );

  function firstText(value: unknown): string {
    if (typeof value === 'string') return value;
    if (Array.isArray(value) && typeof value[0] === 'string') return value[0];
    return '';
  }

  function normalizeTab(value: unknown): InsightTabKey {
    const raw = firstText(value);
    return INSIGHT_TABS.some(tab => tab.key === raw) ? (raw as InsightTabKey) : 'all';
  }

  function normalizeSort(value: unknown): { key: string; order: 'asc' | 'desc' }[] {
    const list = Array.isArray(value) ? value : value ? [value] : [];
    const first = list[0] as { key?: string; order?: string } | undefined;
    if (!first?.key) return [{ key: 'severity', order: 'desc' }];
    return [{ key: String(first.key), order: first.order === 'asc' ? 'asc' : 'desc' }];
  }

  function signatureOf(
    queryFilters: InsightFilters,
    type: InsightTabKey,
    pageNumber: number,
    size: number,
    sort: { key: string; order: string }[]
  ): string {
    const query = insightFiltersToQuery(queryFilters);
    const sortEntry = sort[0] ?? { key: 'severity', order: 'desc' };
    if (type !== 'all') query.type = type;
    if (pageNumber !== 1) query.page = String(pageNumber);
    if (size !== 20) query.size = String(size);
    if (sortEntry.key !== 'severity' || sortEntry.order !== 'desc') {
      query.sort = sortEntry.key;
      query.dir = sortEntry.order;
    }
    return JSON.stringify(
      Object.keys(query)
        .sort()
        .map(key => [key, query[key]])
    );
  }

  function readFromRoute() {
    Object.assign(filters.value, queryToInsightFilters(route.query));
    activeType.value = normalizeTab(route.query.type);
    const requestedPage = Number(firstText(route.query.page));
    page.value = Number.isFinite(requestedPage) && requestedPage > 0 ? requestedPage : 1;
    const requestedSize = Number(firstText(route.query.size));
    pageSize.value = [10, 20, 50, 100].includes(requestedSize) ? requestedSize : 20;
    sortBy.value = normalizeSort(
      firstText(route.query.sort)
        ? { key: firstText(route.query.sort), order: firstText(route.query.dir) || 'desc' }
        : { key: 'severity', order: 'desc' }
    );
  }

  function safeNumber(value: unknown, fallback: number, min: number, max: number): number {
    const parsed = Number(value);
    if (!Number.isFinite(parsed)) return fallback;
    return Math.min(max, Math.max(min, parsed));
  }

  function currentParams(): InsightParams {
    const params: InsightParams = {
      days: safeNumber(filters.value.days, 15, 1, 365),
      sourceIds: filters.value.sourceIds.join(','),
      targetIds: filters.value.targetIds.join(','),
      targetDb: filters.value.targetDb.trim(),
      calendars: filters.value.calendars.join(','),
      dbTypes: filters.value.dbTypes.join(','),
      keyword: filters.value.keyword.trim(),
      types: activeType.value === 'all' ? '' : activeType.value,
      lowRate: safeNumber(filters.value.lowRate, 2, 0, 100000),
      highRate: safeNumber(filters.value.highRate, 40, 0, 100000),
      timeRate: safeNumber(filters.value.timeRate, 40, 0, 100000),
      minDays: safeNumber(filters.value.minDays, 2, 1, 365),
      minStaticDays: safeNumber(filters.value.minStaticDays, 0, 0, 3650),
      page: page.value - 1,
      pageSize: pageSize.value,
      sortBy: sortBy.value[0]?.key || 'severity',
      sortDir: sortBy.value[0]?.order || 'desc',
    };
    if (filters.value.from && filters.value.to) {
      params.from = filters.value.from;
      params.to = filters.value.to;
    }
    return params;
  }

  function writeQuery(push: boolean) {
    const sortEntry = sortBy.value[0] ?? { key: 'severity', order: 'desc' };
    const query: Record<string, string> = { ...insightFiltersToQuery(filters.value) };
    if (activeType.value !== 'all') query.type = activeType.value;
    if (page.value !== 1) query.page = String(page.value);
    if (pageSize.value !== 20) query.size = String(pageSize.value);
    if (sortEntry.key !== 'severity' || sortEntry.order !== 'desc') {
      query.sort = sortEntry.key;
      query.dir = sortEntry.order;
    }
    const current = route.query;
    const currentSignature = JSON.stringify(
      Object.keys(current)
        .sort()
        .map(key => [key, firstText(current[key])])
    );
    const nextSignature = JSON.stringify(
      Object.keys(query)
        .sort()
        .map(key => [key, query[key]])
    );
    if (currentSignature === nextSignature) return;
    const navigate = push ? router.push : router.replace;
    navigate({ query }).catch(() => undefined);
  }

  async function fetchData(pushHistory: boolean, force = false) {
    const params = currentParams();
    const key = JSON.stringify(params);
    if (!force && key === lastRequested.value) return;
    lastRequested.value = key;
    loading.value = true;
    error.value = '';
    try {
      const response = await monitorService.insightReport(params);
      data.value = response;
      items.value = response.items;
      total.value = response.total;
      if (response.items.length === 0 && response.total > 0 && page.value > 1) {
        page.value = 1;
        lastRequested.value = '';
        loading.value = false;
        await fetchData(pushHistory, true);
        return;
      }
      writeQuery(pushHistory);
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      error.value = `加载数据洞察失败：${message}`;
      lastRequested.value = '';
    } finally {
      loading.value = false;
    }
  }

  function search() {
    page.value = 1;
    selected.value = [];
    lastRequested.value = '';
    fetchData(true, true);
  }

  function setTab(value: unknown) {
    const next = normalizeTab(value);
    if (next === activeType.value) return;
    activeType.value = next;
    page.value = 1;
    selected.value = [];
    lastRequested.value = '';
    fetchData(true, true);
  }

  function applyAdvanced() {
    if (Boolean(filters.value.from) !== Boolean(filters.value.to)) {
      notify('自定义区间需要同时填写起止日期', 'warning');
      return;
    }
    if (filters.value.from && filters.value.from > filters.value.to) {
      notify('起始日期不能晚于结束日期', 'warning');
      return;
    }
    if (!(filters.value.from && filters.value.to)) {
      const days = Number(filters.value.days);
      if (!Number.isFinite(days) || days < 1 || days > 365) {
        notify('天数需在 1 到 365 之间', 'warning');
        return;
      }
      filters.value.days = Math.floor(days);
    }
    for (const key of ['lowRate', 'highRate', 'timeRate'] as const) {
      const value = Number(filters.value[key]);
      if (!Number.isFinite(value) || value < 0) {
        notify('阈值必须是不小于 0 的数字', 'warning');
        return;
      }
      filters.value[key] = value;
    }
    filters.value.minDays = Math.max(1, Math.floor(Number(filters.value.minDays) || 1));
    search();
  }

  function clearChip(key: string) {
    clearInsightChip(filters.value, key);
    search();
  }

  function resetFilters() {
    filters.value = defaultInsightFilters();
    activeType.value = 'all';
    page.value = 1;
    selected.value = [];
    lastRequested.value = '';
    advancedOpen.value = false;
    sortBy.value = [{ key: 'severity', order: 'desc' }];
    fetchData(true, true);
  }

  function filterBySource(sid: number) {
    filters.value.sourceIds = [sid];
    page.value = 1;
    selected.value = [];
    search();
  }

  interface TableOptions {
    page: number;
    itemsPerPage: number;
    sortBy: unknown;
  }

  function handleOptions(options: TableOptions) {
    const nextSort = normalizeSort(options.sortBy);
    const changed =
      options.page !== page.value ||
      options.itemsPerPage !== pageSize.value ||
      JSON.stringify(nextSort) !== JSON.stringify(sortBy.value);
    page.value = options.page;
    pageSize.value = options.itemsPerPage;
    sortBy.value = nextSort;
    if (changed) {
      selected.value = [];
      lastRequested.value = '';
    }
    fetchData(changed);
  }

  function tabCount(key: InsightTabKey): number {
    const summary = data.value?.summary;
    if (!summary) return 0;
    return key === 'all' ? summary.anomalyTables : (summary.byType[key as keyof typeof summary.byType] ?? 0);
  }

  // Browser back/forward rehydrates the whole view; compare canonical signatures so our own
  // replace() does not trigger a second fetch.
  watch(
    () => route.query,
    incoming => {
      const nextFilters = queryToInsightFilters(incoming);
      const nextType = normalizeTab(incoming.type);
      const requestedPage = Number(firstText(incoming.page));
      const nextPage = Number.isFinite(requestedPage) && requestedPage > 0 ? requestedPage : 1;
      const requestedSize = Number(firstText(incoming.size));
      const nextSize = [10, 20, 50, 100].includes(requestedSize) ? requestedSize : 20;
      const nextSort = normalizeSort(
        firstText(incoming.sort)
          ? { key: firstText(incoming.sort), order: firstText(incoming.dir) || 'desc' }
          : { key: 'severity', order: 'desc' }
      );
      const incomingSignature = signatureOf(nextFilters, nextType, nextPage, nextSize, nextSort);
      const currentSignature = signatureOf(
        filters.value,
        activeType.value,
        page.value,
        pageSize.value,
        sortBy.value
      );
      if (incomingSignature === currentSignature) return;
      Object.assign(filters.value, nextFilters);
      activeType.value = nextType;
      page.value = nextPage;
      pageSize.value = nextSize;
      sortBy.value = nextSort;
      selected.value = [];
      lastRequested.value = '';
      fetchData(false, true);
    },
    { deep: true }
  );

  readFromRoute();
  onMounted(() => {
    loadOptions();
    // The server table also emits update:options on mount; dedupe by params so the page
    // issues one report request, not two.
    fetchData(false, false);
  });

  return {
    filters,
    activeType,
    page,
    pageSize,
    sortBy,
    data,
    items,
    total,
    loading,
    error,
    selected,
    advancedOpen,
    sourceOptions,
    targetOptions,
    calendarOptions,
    dbTypeOptions,
    chips,
    activeTabLabel,
    windowText,
    sourceSummary: computed(() => data.value?.summary.bySource ?? []),
    fetchData,
    search,
    setTab,
    applyAdvanced,
    clearChip,
    resetFilters,
    filterBySource,
    handleOptions,
    tabCount,
    currentParams,
  };
}
