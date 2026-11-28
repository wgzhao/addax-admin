<template>
  <div class="insight-advanced">
    <v-text-field
      v-model="filters.from"
      type="date"
      label="起始业务日期"
      density="compact"
      variant="outlined"
      hide-details
    />
    <v-text-field
      v-model="filters.to"
      type="date"
      label="结束业务日期"
      density="compact"
      variant="outlined"
      hide-details
    />
    <span class="insight-advanced__hint">
      变化率与最少天数阈值由采集源配置决定，不再每次查询手动填写。
    </span>
    <v-btn variant="flat" color="primary" @click="emit('apply')">应用</v-btn>
  </div>
</template>

<script setup lang="ts">
  import type { InsightFilters } from '@/components/insight/insight-query';

  const filters = defineModel<InsightFilters>({ required: true });
  const emit = defineEmits<{ apply: [] }>();
</script>

<style scoped>
  .insight-advanced {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 10px;
    margin-top: 10px;
    padding: 10px;
    border: 1px dashed var(--ds-border-subtle);
    border-radius: 10px;
  }

  .insight-advanced :deep(.v-field) {
    min-width: 150px;
  }

  .insight-advanced__hint {
    flex: 1 1 260px;
    font-size: 12px;
    color: var(--ds-text-3);
  }
</style>
