<template>
  <div class="filter-bar">
    <div class="filter-group">
      <span class="filter-label">{{ label }}</span>
      <v-btn-toggle
        v-model="model"
        mandatory
        density="compact"
        variant="text"
        class="filter-toggle"
      >
        <v-btn
          v-for="range in ranges"
          :key="range.value"
          :value="range.value"
          size="small"
          class="filter-toggle__btn"
        >
          {{ range.label }}
        </v-btn>
      </v-btn-toggle>
    </div>

    <v-chip v-if="envLabel" size="small" variant="tonal" color="primary" class="filter-env">
      {{ envLabel }}
    </v-chip>

    <v-spacer />

    <span v-if="updatedAt" class="filter-updated">数据截至 {{ updatedAt }}</span>
    <v-btn
      icon
      size="small"
      variant="text"
      :loading="loading"
      aria-label="刷新数据"
      title="刷新数据"
      @click="$emit('refresh')"
    >
      <v-icon size="18">mdi-refresh</v-icon>
    </v-btn>
  </div>
</template>

<script setup lang="ts">
  const model = defineModel<number>({ required: true });

  withDefaults(
    defineProps<{
      ranges: { label: string; value: number }[];
      label?: string;
      updatedAt?: string;
      envLabel?: string;
      loading?: boolean;
    }>(),
    { label: '趋势范围', updatedAt: '', envLabel: '', loading: false }
  );

  defineEmits<{ refresh: [] }>();
</script>

<style scoped>
  .filter-bar {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 10px 14px;
    padding: 8px 12px;
    border: 1px solid var(--ds-border-default);
    border-radius: var(--ds-radius-md);
    background: var(--ds-surface-raised);
    box-shadow: var(--ds-shadow-sm);
  }

  .filter-group {
    display: inline-flex;
    align-items: center;
    gap: 10px;
  }

  .filter-label {
    font-size: 12px;
    color: var(--ds-text-2);
    white-space: nowrap;
  }

  .filter-toggle {
    height: auto !important;
    padding: 3px;
    gap: 2px;
    border: 1px solid var(--ds-border-subtle);
    border-radius: 8px;
    background: rgba(var(--v-theme-on-surface), 0.04);
  }

  .filter-toggle :deep(.filter-toggle__btn) {
    min-width: 68px;
    height: 28px !important;
    padding-inline: 12px;
    border-radius: 6px !important;
    color: var(--ds-text-2);
    font-size: 12.5px;
    font-weight: 500;
    letter-spacing: 0;
    text-transform: none;
  }

  .filter-toggle :deep(.filter-toggle__btn .v-btn__overlay) {
    opacity: 0 !important;
  }

  .filter-toggle :deep(.filter-toggle__btn.v-btn--active) {
    background: rgb(var(--v-theme-surface));
    color: rgb(var(--v-theme-primary));
    font-weight: 600;
    box-shadow: 0 1px 3px rgba(2, 6, 23, 0.12);
  }

  .filter-env {
    letter-spacing: 0;
  }

  .filter-updated {
    font-size: 12px;
    color: var(--ds-text-3);
    font-variant-numeric: tabular-nums;
  }
</style>
