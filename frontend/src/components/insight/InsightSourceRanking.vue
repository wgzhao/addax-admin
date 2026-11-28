<template>
  <v-expansion-panels v-if="sources.length" class="source-rank mb-3" variant="accordion">
    <v-expansion-panel eager>
      <v-expansion-panel-title>
        <span class="source-rank__title">按采集源健康度</span>
        <span class="source-rank__hint">
          {{ sources.length }} 个源 · 按异常率排序 · 点击源名筛选
        </span>
      </v-expansion-panel-title>
      <v-expansion-panel-text>
        <v-data-table
          :items="sources"
          :headers="headers"
          density="compact"
          :items-per-page="10"
          :items-per-page-options="[10, 20, 50]"
          item-value="sid"
          class="source-rank__table"
        >
          <template #item.sourceName="{ item }">
            <v-btn
              variant="text"
              size="small"
              color="primary"
              class="source-rank__link"
              @click="emit('filterSource', item.sid)"
            >
              {{ item.sourceName }}
            </v-btn>
          </template>
          <template #item.anomalyRate="{ item }">
            <div class="source-rate">
              <v-progress-linear
                :model-value="Math.min(100, item.anomalyRate)"
                :color="rateColor(item.anomalyRate)"
                height="6"
                rounded
              />
              <span>{{ item.anomalyRate }}%</span>
            </div>
          </template>
          <template #item.missing="{ item }">
            {{ sourceTypeCount(item, 'missingCollect') }}
          </template>
          <template #item.empty="{ item }">
            {{ sourceTypeCount(item, 'emptyCollect') }}
          </template>
          <template #item.noChange="{ item }">
            {{ sourceTypeCount(item, 'noChange') }}
          </template>
          <template #item.timeChange="{ item }">
            {{ sourceTypeCount(item, 'timeChange') }}
          </template>
          <template #item.reconcile="{ item }">
            {{ sourceTypeCount(item, 'reconcileFail') }}
          </template>
        </v-data-table>
      </v-expansion-panel-text>
    </v-expansion-panel>
  </v-expansion-panels>
</template>

<script setup lang="ts">
  import type { InsightSourceSummary, InsightType } from '@/service/monitor-service';

  defineProps<{ sources: InsightSourceSummary[] }>();
  const emit = defineEmits<{ filterSource: [sid: number] }>();

  const headers = [
    { title: '采集源', key: 'sourceName', align: 'start' as const },
    { title: '监控表', key: 'monitoredTables', align: 'end' as const, width: 90 },
    { title: '异常表', key: 'anomalyTables', align: 'end' as const, width: 90 },
    { title: '异常率', key: 'anomalyRate', align: 'end' as const, width: 150 },
    { title: '缺采', key: 'missing', align: 'end' as const, width: 70 },
    { title: '空采', key: 'empty', align: 'end' as const, width: 70 },
    { title: '无变化', key: 'noChange', align: 'end' as const, width: 100 },
    { title: '耗时', key: 'timeChange', align: 'end' as const, width: 80 },
    { title: '对账', key: 'reconcile', align: 'end' as const, width: 70 },
  ];

  function sourceTypeCount(item: InsightSourceSummary, type: InsightType): number {
    return item.byType?.[type] ?? 0;
  }

  function rateColor(rate: number): string {
    if (rate >= 50) return 'error';
    if (rate >= 20) return 'warning';
    return 'success';
  }
</script>

<style scoped>
  .source-rank__title {
    font-weight: 600;
  }

  .source-rank__hint {
    margin-left: 10px;
    font-size: 12px;
    color: var(--ds-text-2);
  }

  .source-rank__table {
    border: 1px solid var(--ds-border-subtle);
    border-radius: 10px;
    overflow: hidden;
  }

  .source-rank__table :deep(th) {
    white-space: nowrap;
  }

  .source-rank__link {
    justify-content: flex-start;
    padding-inline: 0;
    text-transform: none;
    letter-spacing: normal;
  }

  .source-rate {
    display: flex;
    align-items: center;
    gap: 8px;
    min-width: 110px;
  }

  .source-rate span {
    font-size: 12px;
    color: var(--ds-text-2);
    font-variant-numeric: tabular-nums;
  }
</style>
