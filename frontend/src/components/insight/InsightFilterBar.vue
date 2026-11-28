<template>
  <v-card flat class="ds-card toolbar-card filter-card">
    <v-card-text class="ds-card__content">
      <div class="insight-filters">
        <v-select
          v-model="filters.sourceIds"
          class="insight-filter insight-filter--wide"
          :items="sourceOptions"
          item-title="label"
          item-value="value"
          label="采集源"
          density="compact"
          variant="outlined"
          hide-details
          multiple
          chips
          closable-chips
          :menu-props="{ maxHeight: 360 }"
          @update:model-value="emit('search')"
        />
        <v-select
          v-model="filters.targetIds"
          class="insight-filter"
          :items="targetOptions"
          item-title="label"
          item-value="value"
          label="目标端"
          density="compact"
          variant="outlined"
          hide-details
          multiple
          chips
          closable-chips
          :menu-props="{ maxHeight: 360 }"
          @update:model-value="emit('search')"
        />
        <v-text-field
          v-model="filters.targetDb"
          class="insight-filter"
          label="目标库"
          density="compact"
          variant="outlined"
          hide-details
          clearable
          @keyup.enter="emit('search')"
        />
        <v-select
          v-model="filters.calendars"
          class="insight-filter"
          :items="calendarOptions"
          item-title="label"
          item-value="value"
          label="采集日历"
          density="compact"
          variant="outlined"
          hide-details
          multiple
          chips
          closable-chips
          @update:model-value="emit('search')"
        />
        <v-select
          v-model="filters.dbTypes"
          class="insight-filter"
          :items="dbTypeOptions"
          item-title="label"
          item-value="value"
          label="源端类型"
          density="compact"
          variant="outlined"
          hide-details
          multiple
          chips
          closable-chips
          @update:model-value="emit('search')"
        />
        <v-select
          v-model="filters.minStaticDays"
          class="insight-filter"
          :items="staticDayOptions"
          item-title="label"
          item-value="value"
          label="无变化天数"
          density="compact"
          variant="outlined"
          hide-details
          @update:model-value="emit('search')"
        />
        <v-text-field
          v-model="filters.keyword"
          class="insight-filter insight-filter--keyword"
          label="关键字"
          placeholder="源库表 / 目标库表 / 采集源 / 表 ID"
          density="compact"
          variant="outlined"
          hide-details
          clearable
          prepend-inner-icon="mdi-magnify"
          @keyup.enter="emit('search')"
        />
        <div class="insight-filter-actions">
          <v-btn color="primary" variant="flat" :loading="loading" @click="emit('search')">
            查询
          </v-btn>
          <v-btn variant="text" :disabled="loading" @click="emit('reset')">重置</v-btn>
        </div>
      </div>

      <div class="insight-window-row">
        <v-btn-toggle
          :model-value="windowPreset"
          mandatory
          divided
          density="compact"
          color="primary"
          variant="outlined"
          class="insight-window-toggle"
          @update:model-value="setWindowPreset"
        >
          <v-btn value="7">近 7 天</v-btn>
          <v-btn value="15">近 15 天</v-btn>
          <v-btn value="30">近 30 天</v-btn>
          <v-btn value="90">近 90 天</v-btn>
          <v-btn value="custom">自定义</v-btn>
        </v-btn-toggle>
        <v-text-field
          v-model.number="filters.days"
          class="insight-days"
          type="number"
          min="1"
          max="365"
          label="天数"
          density="compact"
          variant="outlined"
          hide-details
          @keyup.enter="emit('apply')"
        />
        <span class="insight-window-text">{{ windowText }}</span>
        <v-btn
          variant="text"
          size="small"
          :append-icon="advanced ? 'mdi-chevron-up' : 'mdi-chevron-down'"
          @click="advanced = !advanced"
        >
          高级
        </v-btn>
      </div>

      <v-expand-transition>
        <div v-if="advanced" class="insight-advanced">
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
      </v-expand-transition>

      <div v-if="chips.length" class="insight-chips">
        <v-chip
          v-for="chip in chips"
          :key="chip.key"
          size="small"
          variant="tonal"
          closable
          @click:close="emit('clearChip', chip.key)"
        >
          <span class="text-medium-emphasis">{{ chip.label }}：</span>{{ chip.text }}
        </v-chip>
      </div>
    </v-card-text>
  </v-card>
</template>

<script setup lang="ts">
  import { computed } from 'vue';
  import type { InsightFilters } from '@/components/insight/insight-query';

  const filters = defineModel<InsightFilters>({ required: true });
  const advanced = defineModel<boolean>('advanced', { default: false });

  defineProps<{
    sourceOptions: { value: number; label: string }[];
    targetOptions: { value: number; label: string }[];
    calendarOptions: { value: string; label: string }[];
    dbTypeOptions: { value: string; label: string }[];
    chips: { key: string; label: string; text: string }[];
    loading: boolean;
    windowText: string;
  }>();

  const emit = defineEmits<{
    search: [];
    reset: [];
    apply: [];
    clearChip: [key: string];
  }>();

  const staticDayOptions = [
    { value: 0, label: '全部' },
    { value: 7, label: '≥ 7 天' },
    { value: 15, label: '≥ 15 天' },
    { value: 30, label: '≥ 30 天' },
    { value: 90, label: '≥ 90 天' },
  ];

  const windowPreset = computed(() => {
    if (filters.value.from && filters.value.to) return 'custom';
    return String(filters.value.days);
  });

  function setWindowPreset(value: unknown) {
    const preset = String(value ?? '');
    if (preset === 'custom') {
      advanced.value = true;
      return;
    }
    const days = Number(preset);
    if (!Number.isFinite(days)) return;
    filters.value.from = '';
    filters.value.to = '';
    filters.value.days = days;
    emit('search');
  }
</script>

<style scoped>
  .insight-filters {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 10px;
  }

  .insight-filter {
    flex: 0 1 170px;
    min-width: 150px;
  }

  .insight-filter--wide {
    flex-basis: 220px;
  }

  .insight-filter--keyword {
    flex: 1 1 260px;
    min-width: 220px;
  }

  .insight-filter-actions {
    display: flex;
    align-items: center;
    gap: 8px;
    margin-left: auto;
  }

  .insight-window-row {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 10px;
    margin-top: 10px;
  }

  .insight-window-toggle {
    flex-wrap: wrap;
  }

  .insight-days {
    max-width: 92px;
  }

  .insight-window-text {
    font-size: 12px;
    color: var(--ds-text-2);
    font-variant-numeric: tabular-nums;
  }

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

  .insight-chips {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
    margin-top: 10px;
  }

  @media (max-width: 960px) {
    .insight-filter {
      flex-basis: 100%;
      min-width: 100%;
    }

    .insight-filter-actions {
      width: 100%;
      justify-content: flex-start;
      margin-left: 0;
    }
  }
</style>
