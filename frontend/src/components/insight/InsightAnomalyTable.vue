<template>
  <div>
    <InsightBulkBar
      v-if="selected.length"
      :count="selected.length"
      @stop="emit('stop', selectedRows())"
      @clear="selected = []"
    />

    <AppDataTable
      v-model="selected"
      v-model:page="page"
      v-model:items-per-page="itemsPerPage"
      v-model:sort-by="sortBy"
      mode="server"
      :headers="headers"
      :items="items"
      :total="total"
      :loading="loading"
      :selectable="canSelect"
      :items-per-page-options="[10, 20, 50, 100]"
      item-value="tid"
      scrollable
      sticky-first-column
      :empty-title="emptyTitle"
      :empty-description="emptyDescription"
      @update:options="emit('options', $event)"
    >
      <template #header>
        <InsightTableToolbar
          :label="activeTabLabel"
          :total="total"
          :has-items="items.length > 0"
          :exporting="exporting"
          @export-page="emit('exportPage')"
          @export-all="emit('exportAll')"
        />
      </template>

      <template #item.sourceTable="{ item }">
        <div class="ds-cell-stack">
          <span class="insight-cell-title">{{ item.sourceTable }}</span>
          <span class="insight-cell-sub">{{ item.sourceDb }}</span>
        </div>
      </template>

      <template #item.sourceName="{ item }">
        <span class="insight-cell-title">{{ item.sourceName || '-' }}</span>
      </template>

      <template #item.target="{ item }">
        <div class="ds-cell-stack">
          <span class="insight-cell-title">{{ formatTargetTable(item) }}</span>
          <span class="insight-cell-sub">{{ item.targetName || '未指定目标端' }}</span>
        </div>
      </template>

      <template #item.types="{ item }">
        <div class="insight-type-cell">
          <v-chip
            v-for="type in item.types"
            :key="type"
            size="x-small"
            variant="tonal"
            :color="TYPE_META[type]?.color || 'grey'"
          >
            {{ typeLabel(type) }}
          </v-chip>
          <v-chip size="x-small" variant="flat" :color="severityColor(item.severity)">
            {{ severityLabel(item.severity) }}
          </v-chip>
        </div>
      </template>

      <template #item.trend="{ item }">
        <InsightSparkline
          :values="trendValues(item)"
          :color="
            activeType === 'timeChange'
              ? 'rgb(var(--v-theme-indigo))'
              : 'rgb(var(--v-theme-primary))'
          "
          :label="trendLabel(item)"
        />
      </template>

      <template #item.reconcileMessage="{ item }">
        <span class="insight-cell-sub insight-message" :title="item.reconcileMessage || ''">
          {{ item.reconcileMessage || '-' }}
        </span>
      </template>

      <template #item.staticDays="{ item }">
        <span :class="{ 'insight-static--risk': (item.staticDays ?? 0) >= 30 }">
          {{ formatStaticDays(item.staticDays) }}
        </span>
      </template>

      <template #item.changeRatePct="{ item }">
        {{ formatPercent(item.changeRatePct) }}
      </template>

      <template #item.timeChangeRatePct="{ item }">
        {{ formatPercent(item.timeChangeRatePct) }}
      </template>

      <template #item.window="{ item }">
        <span class="insight-cell-sub insight-window-cell">{{ formatWindow(item) }}</span>
      </template>

      <template #item.missingDates="{ item }">
        <div class="insight-missing-cell">
          <span class="insight-cell-sub">{{ compactMissingDates(item) }}</span>
          <v-btn
            size="x-small"
            variant="text"
            color="primary"
            :disabled="!hasMissingDates(item)"
            @click="emit('missing', item)"
          >
            明细
          </v-btn>
        </div>
      </template>

      <template #item.actions="{ item }">
        <div class="insight-row-actions">
          <router-link class="insight-link" :to="detailLink(item)">详情</router-link>
          <v-btn
            v-if="canOperate(item)"
            size="x-small"
            variant="text"
            color="secondary"
            @click="emit('ack', item)"
          >
            忽略
          </v-btn>
          <v-btn
            v-if="canStop(item)"
            size="x-small"
            variant="text"
            color="error"
            @click="emit('stop', [item])"
          >
            停采
          </v-btn>
        </div>
      </template>
    </AppDataTable>
  </div>
</template>

<script setup lang="ts">
  import { computed } from 'vue';
  import type { DataTableHeader } from 'vuetify';
  import type { InsightItem } from '@/service/monitor-service';
  import AppDataTable from '@/components/common/AppDataTable.vue';
  import InsightBulkBar from '@/components/insight/InsightBulkBar.vue';
  import InsightSparkline from '@/components/insight/InsightSparkline.vue';
  import InsightTableToolbar from '@/components/insight/InsightTableToolbar.vue';
  import {
    INSIGHT_TABS,
    TYPE_META,
    compactMissingDates,
    formatPercent,
    formatStaticDays,
    formatTargetTable,
    formatWindow,
    hasMissingDates,
    severityColor,
    severityLabel,
    typeLabel,
  } from '@/components/insight/insight-panels';
  import type { InsightTabKey } from '@/components/insight/insight-panels';
  import { useAuthStore } from '@/stores/auth';

  const props = defineProps<{
    activeType: InsightTabKey;
    headers: DataTableHeader[];
    items: InsightItem[];
    total: number;
    loading: boolean;
    exporting: boolean;
  }>();

  const selected = defineModel<number[]>('selected', { default: () => [] });
  const page = defineModel<number>('page', { default: 1 });
  const itemsPerPage = defineModel<number>('itemsPerPage', { default: 20 });
  const sortBy = defineModel<{ key: string; order: 'asc' | 'desc' }[]>('sortBy', {
    default: () => [{ key: 'severity', order: 'desc' }],
  });

  const emit = defineEmits<{
    options: [payload: { page: number; itemsPerPage: number; sortBy: unknown }];
    stop: [rows: InsightItem[]];
    ack: [item: InsightItem];
    missing: [item: InsightItem];
    exportPage: [];
    exportAll: [];
  }>();

  const authStore = useAuthStore();
  const canSelect = computed(() => authStore.canWrite || authStore.hasOperateSources);
  const activeTabLabel = computed(
    () => INSIGHT_TABS.find(tab => tab.key === props.activeType)?.label ?? '异常'
  );

  const emptyTitle = computed(() =>
    props.activeType === 'all'
      ? '当前筛选下没有异常表'
      : `当前筛选下没有${activeTabLabel.value}异常`
  );
  const emptyDescription = '这是一个好信号；可以放宽筛选条件查看其他范围。';

  function detailLink(item: InsightItem): string {
    // Reconcile history and rerun belong to the table detail page; take the operator there
    // directly instead of making them open the default tab and find it.
    return item.types.includes('reconcileFail')
      ? `/table/detail/${item.tid}?tab=reconcile`
      : `/table/detail/${item.tid}`;
  }

  function canOperate(item: InsightItem): boolean {
    return authStore.canWrite || authStore.canOperateSource(item.sid);
  }

  function canStop(item: InsightItem): boolean {
    return canOperate(item) && item.status !== 'R' && item.status !== 'W';
  }

  function selectedRows(): InsightItem[] {
    return props.items.filter(item => selected.value.includes(item.tid));
  }

  function trendValues(item: InsightItem): Array<number | null> {
    if (!item.trend) return [];
    return props.activeType === 'timeChange' ? item.trend.secs : item.trend.recs;
  }

  function trendLabel(item: InsightItem): string {
    const values = trendValues(item);
    const last = [...values].reverse().find(value => value != null);
    const metric = props.activeType === 'timeChange' ? '耗时' : '记录数';
    return `${item.sourceTable} ${metric}趋势，最近 ${last ?? '无数据'}`;
  }
</script>

<style scoped>
  .insight-page :deep(.v-data-table th),
  :deep(.v-data-table th) {
    white-space: nowrap;
  }

  .insight-cell-title {
    display: block;
    font-size: 13px;
    font-weight: 600;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .insight-cell-sub {
    display: block;
    font-size: 12px;
    color: var(--ds-text-3);
  }

  .insight-message {
    max-width: 320px;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .insight-window-cell {
    white-space: nowrap;
  }

  .insight-type-cell {
    display: flex;
    flex-wrap: wrap;
    gap: 4px;
  }

  .insight-static--risk {
    color: rgb(var(--v-theme-warning));
    font-weight: 600;
  }

  .insight-missing-cell {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 6px;
    min-width: 0;
  }

  .insight-row-actions {
    display: inline-flex;
    align-items: center;
    gap: 4px;
  }

  .insight-link {
    color: rgb(var(--v-theme-primary));
    text-decoration: none;
    font-size: 13px;
  }

  .insight-link:hover {
    text-decoration: underline;
  }
</style>
