<template>
  <div class="insight-page page-shell">
    <PageHeader title="数据洞察" subtitle="按业务日期巡检采集完整性、空采、数据波动与耗时异常。">
      <v-chip size="small" variant="outlined" color="secondary">
        业务日期 {{ data?.bizDate || '-' }}
      </v-chip>
      <v-btn
        v-if="acks.length"
        variant="text"
        prepend-icon="mdi-bell-off-outline"
        @click="acksOpen = true"
      >
        已忽略 {{ acks.length }}
      </v-btn>
      <v-btn variant="text" prepend-icon="mdi-help-circle-outline" @click="explainOpen = true">
        口径说明
      </v-btn>
    </PageHeader>

    <InsightFilterBar
      v-model="filters"
      v-model:advanced="advancedOpen"
      :source-options="sourceOptions"
      :target-options="targetOptions"
      :calendar-options="calendarOptions"
      :db-type-options="dbTypeOptions"
      :chips="chips"
      :loading="loading"
      :window-text="windowText"
      @search="search"
      @reset="resetFilters"
      @apply="applyAdvanced"
      @clear-chip="clearChip"
    />

    <v-alert v-if="error" type="error" variant="tonal" class="mb-3">
      <div class="insight-error">
        <span>{{ error }}</span>
        <v-btn size="small" variant="text" @click="fetchData(false, true)">重试</v-btn>
      </div>
    </v-alert>

    <InsightKpiStrip :summary="data?.summary" />
    <InsightSourceRanking :sources="sourceSummary" @filter-source="filterBySource" />

    <v-card flat class="ds-card segment-card">
      <v-card-text class="segment-card-body">
        <v-btn-toggle
          :model-value="activeType"
          mandatory
          divided
          class="segment-toggle"
          color="primary"
          @update:model-value="setTab"
        >
          <v-btn v-for="tab in INSIGHT_TABS" :key="tab.key" :value="tab.key">
            {{ tab.label }}
            <span class="segment-count">{{ tabCount(tab.key) }}</span>
          </v-btn>
        </v-btn-toggle>
      </v-card-text>
    </v-card>

    <v-alert
      v-if="lastStoppedTids.length"
      type="success"
      variant="tonal"
      closable
      class="mb-3"
      @click:close="lastStoppedTids = []"
    >
      <div class="insight-stop-alert">
        <span>
          已停采 {{ lastStoppedTids.length }} 张表，后续自动调度将跳过。
          <router-link to="/table?status=X" class="insight-link">查看已停采表</router-link>
        </span>
        <v-btn
          v-if="lastStop"
          size="small"
          variant="flat"
          color="success"
          :loading="undoing"
          @click="undoStop"
        >
          撤销停采
        </v-btn>
      </div>
    </v-alert>

    <InsightAnomalyTable
      v-model:selected="selected"
      v-model:page="page"
      v-model:items-per-page="pageSize"
      v-model:sort-by="sortBy"
      :active-type="activeType"
      :headers="headers"
      :items="items"
      :total="total"
      :loading="loading"
      :exporting="exporting"
      @options="handleOptions"
      @stop="openBulkStop"
      @ack="openAck"
      @missing="openMissingDates"
      @export-page="exportCurrentPage"
      @export-all="exportAll"
    />

    <InsightBulkStopDialog v-model="bulkOpen" :items="bulkItems" @stopped="onStopped" />
    <MissingDatesDialog v-model="missingOpen" :item="missingItem" :dates="missingDates" />
    <InsightAckDialog v-model="ackOpen" :item="ackItem" @acked="onAcked" />
    <InsightAcksDialog v-model="acksOpen" @changed="onAcksChanged" />
    <InsightExplainDialog v-model="explainOpen" />
  </div>
</template>

<script setup lang="ts">
  import { computed, ref } from 'vue';
  import PageHeader from '@/components/PageHeader.vue';
  import InsightFilterBar from '@/components/insight/InsightFilterBar.vue';
  import InsightKpiStrip from '@/components/insight/InsightKpiStrip.vue';
  import InsightSourceRanking from '@/components/insight/InsightSourceRanking.vue';
  import InsightAnomalyTable from '@/components/insight/InsightAnomalyTable.vue';
  import InsightBulkStopDialog from '@/components/insight/InsightBulkStopDialog.vue';
  import InsightAckDialog from '@/components/insight/InsightAckDialog.vue';
  import InsightAcksDialog from '@/components/insight/InsightAcksDialog.vue';
  import InsightExplainDialog from '@/components/insight/InsightExplainDialog.vue';
  import MissingDatesDialog from '@/components/insight/MissingDatesDialog.vue';
  import {
    INSIGHT_TABS,
    buildInsightHeaders,
  } from '@/components/insight/insight-panels';
  import { useInsightReport } from '@/composables/useInsightReport';
  import { useInsightActions } from '@/composables/useInsightActions';
  import { useInsightExport } from '@/composables/useInsightExport';

  const {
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
    windowText,
    sourceSummary,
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
  } = useInsightReport();

  const {
    bulkOpen,
    bulkItems,
    lastStoppedTids,
    lastStop,
    undoing,
    openBulkStop,
    onStopped,
    undoStop,
    acks,
    acksOpen,
    ackOpen,
    ackItem,
    openAck,
    onAcked,
    onAcksChanged,
    missingOpen,
    missingItem,
    missingDates,
    openMissingDates,
  } = useInsightActions({
    items,
    selected,
    refresh: () => fetchData(false, true),
  });

  const { exporting, exportCurrentPage, exportAll } = useInsightExport({
    items,
    total,
    activeType,
    data,
    currentParams,
  });

  const headers = computed(() => buildInsightHeaders(activeType.value));
  const explainOpen = ref(false);
</script>

<route lang="json">
{
  "meta": {
    "title": "数据洞察",
    "icon": "mdi-chart-box-outline",
    "requiresAuth": true,
    "navGroup": "data",
    "navOrder": 10
  }
}
</route>

<style scoped>
  .insight-page {
    min-width: 0;
  }

  .insight-error {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 10px;
  }

  .insight-stop-alert {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 10px;
  }

  .segment-card-body {
    padding: 10px 12px;
  }

  .segment-toggle {
    width: 100%;
    justify-content: flex-start;
    flex-wrap: wrap;
    gap: 6px;
  }

  .segment-count {
    margin-left: 4px;
    opacity: 0.72;
    font-variant-numeric: tabular-nums;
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
