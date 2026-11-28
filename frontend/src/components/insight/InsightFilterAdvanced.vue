<template>
  <div class="insight-advanced">
    <v-text-field
      v-model.number="filters.lowRate"
      type="number"
      min="0"
      label="低变化率阈值(%)"
      density="compact"
      variant="outlined"
      hide-details
    />
    <v-text-field
      v-model.number="filters.highRate"
      type="number"
      min="0"
      label="高变化率阈值(%)"
      density="compact"
      variant="outlined"
      hide-details
    />
    <v-text-field
      v-model.number="filters.timeRate"
      type="number"
      min="0"
      label="耗时变动率阈值(%)"
      density="compact"
      variant="outlined"
      hide-details
    />
    <v-text-field
      v-model.number="filters.minDays"
      type="number"
      min="1"
      label="最少有记录天数"
      density="compact"
      variant="outlined"
      hide-details
    />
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
</style>
