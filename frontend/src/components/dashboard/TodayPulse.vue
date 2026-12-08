<template>
  <v-card flat class="ds-card pulse-card" :class="{ 'pulse-card--compact': compact }">
    <v-card-title class="pulse-head">
      <div class="pulse-head__text">
        <span class="pulse-title">今日运行 · 日切心跳</span>
        <span class="pulse-subtitle">{{ subtitleText }}</span>
      </div>
      <div class="pulse-tools">
        <span class="pulse-summary">
          <span class="legend-item"><i class="dot dot--done" />已完成 {{ counts.done }}</span>
          <span class="legend-item"><i class="dot dot--running" />进行中 {{ counts.running }}</span>
          <span class="legend-item" :class="{ 'legend-item--alert': counts.failed > 0 }">
            <i class="dot dot--failed" />有失败 {{ counts.failed }}
          </span>
          <span class="legend-item"><i class="dot dot--pending" />未开始 {{ counts.pending }}</span>
        </span>
        <div class="pulse-actions">
          <span v-if="!compact && updatedAt" class="pulse-updated">数据截至 {{ updatedAt }}</span>
          <v-btn
            v-if="!compact"
            icon
            size="x-small"
            variant="text"
            class="pulse-refresh"
            :loading="refreshing"
            aria-label="刷新数据"
            title="刷新数据"
            @click="refresh"
          >
            <v-icon size="17">mdi-refresh</v-icon>
          </v-btn>
          <v-btn
            size="small"
            :variant="onlyUnfinished ? 'tonal' : 'outlined'"
            :color="onlyUnfinished ? 'primary' : undefined"
            prepend-icon="mdi-filter-variant"
            class="pulse-filter"
            :class="{ 'pulse-filter--on': onlyUnfinished }"
            @click="onlyUnfinished = !onlyUnfinished"
          >
            {{ onlyUnfinished ? '显示全部' : '仅看未完成' }}
          </v-btn>
          <v-btn
            v-if="compact"
            size="small"
            variant="text"
            color="primary"
            class="pulse-more"
            append-icon="mdi-arrow-right"
            @click="$emit('show-all')"
          >
            查看全部
          </v-btn>
        </div>
      </div>
    </v-card-title>
    <v-card-text class="pulse-body">
      <div v-if="loading" class="pulse-loading">
        <v-skeleton-loader type="list-item-two-line@4" />
      </div>
      <div v-else-if="!rows.length" class="pulse-empty">今日没有采集源计划</div>
      <div v-else class="pulse-scroll-wrap">
        <div class="pulse-scroll">
          <div class="pulse-axis-strip">
            <div class="pulse-axis">
              <span
                v-for="tick in ticks"
                :key="tick"
                class="pulse-tick"
                :style="{ left: `${(tick / 1440) * 100}%` }"
              >
                {{ String(tick / 60).padStart(2, '0') }}:00
              </span>
              <span
                v-if="cutoverPct !== null"
                class="pulse-tick pulse-tick--cutover"
                :style="{ left: `${cutoverPct}%` }"
                >切日 {{ switchLabel }}</span
              >
              <span
                v-if="showNowLabel"
                class="pulse-tick pulse-tick--now"
                :style="{ left: `${nowPct}%` }"
                >当前 {{ nowLabel }}</span
              >
            </div>
          </div>
          <div class="pulse-rows">
            <div v-for="row in visibleRows" :key="row.key" class="pulse-row">
              <div class="pulse-meta">
                <span class="pulse-name" :title="row.fullName">{{ row.name }}</span>
                <span class="pulse-count" :class="{ 'pulse-count--bad': row.failed > 0 }">
                  {{ row.done }}/{{ row.total }}
                </span>
              </div>
              <div class="pulse-track">
                <span
                  v-for="tick in ticks"
                  :key="`g-${tick}`"
                  class="pulse-grid"
                  :style="{ left: `${(tick / 1440) * 100}%` }"
                />
                <span
                  v-if="cutoverPct !== null"
                  class="pulse-cutover"
                  :style="{ left: `${cutoverPct}%` }"
                />
                <span class="pulse-bar" :class="`pulse-bar--${row.state}`" :style="row.barStyle" />
                <span
                  class="pulse-dot"
                  :class="`pulse-dot--${row.state}`"
                  :style="{ left: `${row.startPct}%` }"
                />
                <span
                  v-if="nowPct !== null"
                  class="pulse-now"
                  :style="{ left: `${nowPct}%` }"
                  :title="`当前时间 ${nowLabel}`"
                />
              </div>
              <div class="pulse-time" :title="row.timeTitle">
                <span class="pulse-time__range">{{ row.timeLabel }}</span>
                <span
                  v-if="row.durationSecs !== null"
                  class="pulse-time__duration"
                  :class="{ 'pulse-time__duration--slow': isSlower(row) }"
                >
                  {{ formatSeconds(row.durationSecs) }}
                  <v-icon v-if="isSlower(row)" size="11">mdi-arrow-up-bold</v-icon>
                </span>
              </div>
            </div>
            <div v-if="!visibleRows.length" class="pulse-empty pulse-empty--inline">
              没有未完成的采集源
            </div>
          </div>
        </div>
        <div
          v-if="compact && visibleRows.length > 7"
          class="pulse-scroll-fade"
          aria-hidden="true"
        />
      </div>
    </v-card-text>
  </v-card>
</template>

<script setup lang="ts">
  import { computed, ref } from 'vue';
  import { useTodayPulse, type PulseRow } from '@/composables/useTodayPulse';
  import { formatSeconds } from '@/utils/chart-colors';

  withDefaults(defineProps<{ compact?: boolean }>(), { compact: false });
  defineEmits<{ 'show-all': [] }>();

  const {
    loading,
    refreshing,
    updatedAt,
    rows,
    counts,
    switchLabel,
    cutoverPct,
    ticks,
    nowPct,
    nowLabel,
    refresh,
  } = useTodayPulse();
  const onlyUnfinished = ref(false);

  const showNowLabel = computed(() => {
    if (nowPct.value === null) return false;
    if (cutoverPct.value === null) return true;
    return Math.abs(nowPct.value - cutoverPct.value) > 10;
  });

  // 40% matches the 数据洞察 time-change threshold, so a slowdown is flagged the same way everywhere
  const isSlower = (row: PulseRow) => (row.durationDelta ?? 0) >= 40;

  const visibleRows = computed(() =>
    onlyUnfinished.value ? rows.value.filter(row => row.state !== 'done') : rows.value
  );

  const subtitleText = computed(() =>
    switchLabel.value
      ? `按采集源开始时间排列，横轴为 24 小时；切日 ${switchLabel.value} 之前的记录属于上一业务日`
      : '按采集源开始时间排列，横轴为 24 小时'
  );
</script>

<style scoped>
  .pulse-head {
    display: flex;
    flex-wrap: wrap;
    align-items: baseline;
    justify-content: space-between;
    gap: 8px 16px;
    padding: 14px 16px 6px;
  }

  .pulse-title {
    font-size: 15px;
    font-weight: 600;
  }

  .pulse-subtitle {
    margin-left: 10px;
    font-size: 12px;
    color: var(--ds-text-2);
  }

  .pulse-tools {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 8px 12px;
    width: 100%;
  }

  .pulse-summary {
    display: inline-flex;
    flex-wrap: wrap;
    gap: 12px;
    font-size: 12px;
    color: var(--ds-text-2);
  }

  .pulse-actions {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    margin-left: auto;
  }

  .pulse-updated {
    font-size: 12px;
    color: var(--ds-text-3);
    font-variant-numeric: tabular-nums;
  }

  .pulse-refresh {
    color: var(--ds-text-2);
  }

  .legend-item {
    display: inline-flex;
    align-items: center;
    gap: 6px;
  }

  .legend-item--alert {
    color: rgb(var(--v-theme-error));
    font-weight: 600;
  }

  .pulse-filter {
    height: 28px;
    padding-inline: 10px;
    border-color: var(--ds-border-default);
    border-radius: 6px;
    letter-spacing: 0;
    font-size: 12px;
    color: var(--ds-text-2);
  }

  .pulse-filter--on {
    border-color: rgba(var(--v-theme-primary), 0.35);
    color: rgb(var(--v-theme-primary));
    font-weight: 600;
  }

  .pulse-more {
    height: 28px;
    padding-inline: 8px;
    letter-spacing: 0;
    font-size: 12px;
    font-weight: 500;
  }

  .dot {
    width: 8px;
    height: 8px;
    border-radius: 50%;
    display: inline-block;
  }

  .dot--done {
    background: rgb(var(--v-theme-success));
  }

  .dot--running {
    background: rgb(var(--v-theme-info));
  }

  .dot--failed {
    background: rgb(var(--v-theme-error));
  }

  .dot--pending {
    background: rgb(var(--v-theme-on-surface-variant));
    opacity: 0.45;
  }

  .pulse-body {
    flex: 1 1 auto;
    display: flex;
    flex-direction: column;
    padding: 4px 16px 14px;
  }

  /* Why: v-card clips its content, which would break the sticky ruler */
  .pulse-card {
    display: flex;
    flex-direction: column;
    height: 100%;
    overflow: visible;
    box-shadow: var(--ds-shadow-sm);
  }

  .pulse-scroll-wrap {
    position: relative;
    flex: 1 1 auto;
  }

  /* Why: with dozens of sources the overview would otherwise be ~1500px tall
     and leave the neighbouring risk card with a large empty gap; the full
     list stays available in the 今日运行 tab */
  .pulse-card--compact .pulse-scroll {
    max-height: var(--pulse-max-height, 436px);
    overflow-y: auto;
    overscroll-behavior: contain;
  }

  .pulse-card--compact .pulse-rows {
    padding-bottom: 24px;
  }

  .pulse-scroll-fade {
    position: absolute;
    left: 0;
    right: 0;
    bottom: 0;
    height: 28px;
    pointer-events: none;
    background: linear-gradient(
      to bottom,
      rgba(var(--v-theme-surface), 0) 0%,
      rgb(var(--v-theme-surface)) 92%
    );
  }

  /* Inside the capped scroll area the ruler follows the card top, not the page */
  .pulse-card--compact .pulse-axis-strip {
    top: 0;
  }

  /* Why: with the list scrolling as part of the page, the ruler must follow the viewport */
  .pulse-axis-strip {
    position: sticky;
    top: var(--v-layout-top, 0px);
    z-index: 3;
    margin: 0 -16px;
    padding: 4px 16px;
    background: var(--ds-surface-raised);
    border-bottom: 1px solid var(--ds-border-subtle);
  }

  .pulse-axis {
    position: relative;
    height: 30px;
    margin-left: 200px;
    margin-right: 92px;
    font-size: 11px;
    color: var(--ds-text-3);
  }

  .pulse-tick {
    position: absolute;
    bottom: 0;
    transform: translateX(-50%);
    white-space: nowrap;
  }

  .pulse-tick--cutover {
    top: 0;
    bottom: auto;
    color: rgb(var(--v-theme-primary));
    font-weight: 600;
    transform: translateX(-50%);
  }

  .pulse-tick--now {
    top: 0;
    bottom: auto;
    color: rgb(var(--v-theme-warning));
    font-weight: 600;
    transform: translateX(-50%);
  }

  .pulse-cutover {
    position: absolute;
    top: -1px;
    bottom: -1px;
    width: 0;
    border-left: 1px dashed rgba(var(--v-theme-primary), 0.55);
  }

  .pulse-row {
    display: grid;
    grid-template-columns: 188px minmax(240px, 1fr) 84px;
    align-items: center;
    gap: 12px;
    padding: 5px 0;
  }

  .pulse-row + .pulse-row {
    border-top: 1px dashed var(--ds-border-subtle);
  }

  .pulse-meta {
    display: flex;
    align-items: baseline;
    justify-content: space-between;
    gap: 8px;
    min-width: 0;
  }

  .pulse-name {
    font-size: 13px;
    font-weight: 500;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  .pulse-count {
    font-size: 12px;
    color: var(--ds-text-2);
    font-variant-numeric: tabular-nums;
  }

  .pulse-count--bad {
    color: rgb(var(--v-theme-error));
    font-weight: 600;
  }

  .pulse-track {
    position: relative;
    height: 18px;
    border-radius: 4px;
    background: rgba(var(--v-theme-on-surface), 0.04);
  }

  .pulse-grid {
    position: absolute;
    top: 0;
    bottom: 0;
    width: 1px;
    background: var(--ds-border-subtle);
  }

  .pulse-bar {
    position: absolute;
    top: 5px;
    height: 8px;
    border-radius: 4px;
    min-width: 4px;
  }

  .pulse-bar--done {
    background: rgba(var(--v-theme-success), 0.55);
  }

  .pulse-bar--running {
    background: rgba(var(--v-theme-info), 0.5);
  }

  .pulse-bar--failed {
    background: rgba(var(--v-theme-error), 0.45);
  }

  .pulse-bar--pending {
    background: rgba(var(--v-theme-on-surface), 0.16);
  }

  .pulse-dot {
    position: absolute;
    top: 5px;
    width: 8px;
    height: 8px;
    border-radius: 50%;
    transform: translateX(-50%);
    box-shadow: 0 0 0 2px rgb(var(--v-theme-surface));
  }

  .pulse-dot--done {
    background: rgb(var(--v-theme-success));
  }

  .pulse-dot--running {
    background: rgb(var(--v-theme-info));
  }

  .pulse-dot--failed {
    background: rgb(var(--v-theme-error));
  }

  .pulse-dot--pending {
    background: rgb(var(--v-theme-on-surface-variant));
    opacity: 0.5;
  }

  .pulse-now {
    position: absolute;
    top: -2px;
    bottom: -2px;
    width: 1.5px;
    background: rgb(var(--v-theme-warning));
    opacity: 0.85;
  }

  .pulse-time {
    display: flex;
    flex-direction: column;
    align-items: flex-end;
    gap: 1px;
    font-size: 12px;
    color: var(--ds-text-2);
    text-align: right;
    font-variant-numeric: tabular-nums;
  }

  .pulse-time__duration {
    display: inline-flex;
    align-items: center;
    gap: 2px;
    font-size: 11px;
    color: var(--ds-text-3);
    white-space: nowrap;
  }

  .pulse-time__duration--slow {
    color: rgb(var(--v-theme-error));
    font-weight: 600;
  }

  .pulse-empty {
    padding: 24px 0;
    text-align: center;
    color: var(--ds-text-2);
    font-size: 13px;
  }

  .pulse-empty--inline {
    padding: 14px 0;
  }

  @media (max-width: 1100px) {
    .pulse-axis {
      margin-left: 160px;
    }

    .pulse-row {
      grid-template-columns: 150px minmax(180px, 1fr) 76px;
      gap: 8px;
    }
  }
</style>
