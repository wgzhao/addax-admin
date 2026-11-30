<template>
  <v-dialog v-model="open" max-width="760" persistent>
    <v-card>
      <v-card-title class="font-weight-medium">批量停采</v-card-title>
      <v-card-text>
        <v-alert type="warning" variant="tonal" border="start" class="mb-4">
          停采后这些表的状态置为 X，后续自动调度跳过；定义保留，可随时恢复。
          历史数据与统计不受影响。
        </v-alert>

        <div class="stop-summary">
          <span>共 {{ items.length }} 张表</span>
          <span v-if="sourceCount > 1">· {{ sourceCount }} 个采集源</span>
          <span v-if="overwriteCount > 0" class="text-warning">
            · {{ overwriteCount }} 张覆盖写表
          </span>
        </div>

        <div class="stop-list">
          <div v-for="group in groups" :key="group.sourceName" class="stop-group">
            <div class="stop-group__title">{{ group.sourceName }}</div>
            <div v-for="item in group.items" :key="item.tid" class="stop-row">
              <div class="stop-row__main">
                <span class="stop-row__name">{{ formatSourceTable(item) }}</span>
                <span class="stop-row__target">{{ formatTargetTable(item) }}</span>
              </div>
              <div class="stop-row__meta">
                <v-chip size="x-small" variant="tonal" color="grey">
                  {{ WRITE_MODE_LABEL[item.writeMode] || item.writeMode || '未知写入模式' }}
                </v-chip>
                <span v-if="item.staticDays != null">静态 {{ item.staticDays }} 天</span>
                <span v-if="item.missingDays != null">缺采 {{ item.missingDays }} 天</span>
                <span v-if="item.lastSuccessBizDate">最近成功 {{ item.lastSuccessBizDate }}</span>
                <span v-else class="text-error">窗口内无成功记录</span>
              </div>
            </div>
          </div>
        </div>

        <v-alert v-if="overwriteCount > 0" type="info" variant="tonal" class="mt-4">
          覆盖写表停采后目标端不再刷新；请确认源端数据确实不再需要，避免目标表停在旧快照。
        </v-alert>

        <v-checkbox
          v-model="confirmed"
          density="compact"
          hide-details
          class="mt-3"
          label="我已确认这些表的源端数据不再需要采集"
        />

        <v-alert v-if="error" type="error" variant="tonal" class="mt-3">{{ error }}</v-alert>
      </v-card-text>
      <v-card-actions>
        <v-spacer />
        <v-btn variant="text" :disabled="loading" @click="open = false">取消</v-btn>
        <v-btn
          color="error"
          variant="flat"
          :loading="loading"
          :disabled="!confirmed || items.length === 0"
          @click="submit"
        >
          确认停采 {{ items.length }} 张
        </v-btn>
      </v-card-actions>
    </v-card>
  </v-dialog>
</template>

<script setup lang="ts">
  import { computed, ref, watch } from 'vue';
  import tableService from '@/service/table-service';
  import type { InsightItem } from '@/service/monitor-service';
  import {
    WRITE_MODE_LABEL,
    formatSourceTable,
    formatTargetTable,
  } from '@/components/insight/insight-panels';

  const props = defineProps<{ items: InsightItem[] }>();
  const open = defineModel<boolean>({ default: false });
  const emit = defineEmits<{ stopped: [tids: number[]]; error: [message: string] }>();

  const loading = ref(false);
  const confirmed = ref(false);
  const error = ref('');

  watch(open, value => {
    if (value) {
      confirmed.value = false;
      error.value = '';
    }
  });

  const groups = computed(() => {
    const map = new Map<string, InsightItem[]>();
    for (const item of props.items) {
      const key = item.sourceName || `采集源 #${item.sid ?? '?'}`;
      if (!map.has(key)) map.set(key, []);
      map.get(key)!.push(item);
    }
    return [...map.entries()].map(([sourceName, items]) => ({ sourceName, items }));
  });

  const sourceCount = computed(() => groups.value.length);
  const overwriteCount = computed(
    () => props.items.filter(item => item.writeMode === 'overwrite').length
  );

  async function submit() {
    if (!confirmed.value || props.items.length === 0) return;
    const tids = props.items.map(item => item.tid);
    loading.value = true;
    error.value = '';
    try {
      await tableService.batchUpdateStatus({ tids, status: 'X', retryCnt: 3 });
      open.value = false;
      emit('stopped', tids);
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      error.value = `停采失败：${message}`;
      emit('error', error.value);
    } finally {
      loading.value = false;
    }
  }
</script>

<style scoped>
  .stop-summary {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
    font-size: 13px;
    color: var(--ds-text-2);
  }

  .stop-list {
    max-height: 320px;
    overflow: auto;
    margin-top: 10px;
    border: 1px solid var(--ds-border-subtle);
    border-radius: 10px;
  }

  .stop-group + .stop-group {
    border-top: 1px solid var(--ds-border-subtle);
  }

  .stop-group__title {
    padding: 8px 12px;
    font-size: 12px;
    font-weight: 600;
    color: var(--ds-text-2);
    background: rgba(var(--v-theme-surface-variant), 0.35);
  }

  .stop-row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    padding: 8px 12px;
  }

  .stop-row + .stop-row {
    border-top: 1px dashed var(--ds-border-subtle);
  }

  .stop-row__main {
    min-width: 0;
  }

  .stop-row__name {
    display: block;
    font-weight: 600;
    font-size: 13px;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .stop-row__target {
    display: block;
    font-size: 12px;
    color: var(--ds-text-3);
  }

  .stop-row__meta {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: flex-end;
    gap: 8px;
    font-size: 12px;
    color: var(--ds-text-2);
  }
</style>
