<template>
  <div class="insight-kpis">
    <div class="insight-kpi">
      <span class="insight-kpi__label">监控表</span>
      <strong>{{ summary?.monitoredTables ?? '-' }}</strong>
      <span class="insight-kpi__hint">有效表（源启用、未停采、未退役）</span>
    </div>
    <div class="insight-kpi">
      <span class="insight-kpi__label">窗口内有记录</span>
      <strong>{{ summary?.tablesWithStats ?? '-' }}</strong>
      <span class="insight-kpi__hint">{{ statsCoverage }}</span>
    </div>
    <div class="insight-kpi insight-kpi--alert">
      <span class="insight-kpi__label">异常表</span>
      <strong>{{ summary?.anomalyTables ?? '-' }}</strong>
      <span class="insight-kpi__hint">{{ anomalyRate }}</span>
    </div>
    <div class="insight-kpi insight-kpi--warn">
      <span class="insight-kpi__label">缺采表</span>
      <strong>{{ summary?.byType.missingCollect ?? '-' }}</strong>
      <span class="insight-kpi__hint">窗口内存在应采未采日期</span>
    </div>
  </div>
</template>

<script setup lang="ts">
  import { computed } from 'vue';
  import type { InsightSummary } from '@/service/monitor-service';

  const props = defineProps<{ summary: InsightSummary | null | undefined }>();

  const statsCoverage = computed(() => {
    const summary = props.summary;
    if (!summary || !summary.monitoredTables) return '覆盖率 -';
    return `覆盖率 ${((summary.tablesWithStats / summary.monitoredTables) * 100).toFixed(1)}%`;
  });
  const anomalyRate = computed(() => {
    const summary = props.summary;
    if (!summary || !summary.monitoredTables) return '占监控表 -';
    return `占监控表 ${((summary.anomalyTables / summary.monitoredTables) * 100).toFixed(1)}%`;
  });
</script>

<style scoped>
  .insight-kpis {
    display: grid;
    grid-template-columns: repeat(4, minmax(0, 1fr));
    gap: 12px;
    margin: 12px 0;
  }

  .insight-kpi {
    display: flex;
    flex-direction: column;
    gap: 4px;
    padding: 14px 16px;
    border: 1px solid var(--ds-border-subtle);
    border-radius: 12px;
    background: rgb(var(--v-theme-surface));
  }

  .insight-kpi--alert {
    border-color: rgba(var(--v-theme-error), 0.35);
  }

  .insight-kpi--warn {
    border-color: rgba(var(--v-theme-warning), 0.35);
  }

  .insight-kpi__label {
    font-size: 12px;
    color: var(--ds-text-2);
  }

  .insight-kpi strong {
    font-size: 24px;
    line-height: 1.2;
    font-variant-numeric: tabular-nums;
  }

  .insight-kpi__hint {
    font-size: 11px;
    color: var(--ds-text-3);
  }

  @media (max-width: 960px) {
    .insight-kpis {
      grid-template-columns: repeat(2, minmax(0, 1fr));
    }
  }
</style>
