<template>
  <v-dialog v-model="open" max-width="760">
    <v-card>
      <v-card-title class="font-weight-medium">已忽略的异常</v-card-title>
      <v-card-text>
        <div class="ack-dialog-hint">忽略到期后会自动恢复提醒；这里可以提前取消。</div>

        <v-skeleton-loader v-if="loading" type="list-item-two-line@3" />

        <div v-else-if="!groups.length" class="ack-empty">当前没有生效中的忽略</div>

        <div v-else class="ack-groups">
          <div v-for="group in groups" :key="group.tid" class="ack-group">
            <div class="ack-group__head">
              <div class="ack-group__label">
                <span class="ack-group__name">{{ group.sourceDb }}.{{ group.sourceTable }}</span>
                <span class="ack-group__source">{{ group.sourceName }}</span>
              </div>
              <v-btn
                size="small"
                variant="text"
                color="error"
                :loading="revoking === group.tid"
                @click="revoke(group.tid)"
              >
                取消忽略
              </v-btn>
            </div>
            <div class="ack-group__chips">
              <v-chip
                v-for="item in group.items"
                :key="item.anomalyType"
                size="x-small"
                variant="tonal"
                :color="TYPE_META[item.anomalyType]?.color || 'grey'"
              >
                {{ typeLabel(item.anomalyType) }}
              </v-chip>
              <span class="ack-group__meta">
                到期 {{ group.items[0].expiresOn }} · {{ group.items[0].createdBy }} 创建
              </span>
            </div>
            <div v-if="group.items[0].reason" class="ack-group__reason">
              原因：{{ group.items[0].reason }}
            </div>
          </div>
        </div>

        <v-alert v-if="error" type="error" variant="tonal" class="mt-3">{{ error }}</v-alert>
      </v-card-text>
      <v-card-actions>
        <v-spacer />
        <v-btn variant="text" @click="open = false">关闭</v-btn>
      </v-card-actions>
    </v-card>
  </v-dialog>
</template>

<script setup lang="ts">
  import { computed, ref, watch } from 'vue';
  import { monitorService } from '@/service/monitor-service';
  import type { InsightAckItem } from '@/service/monitor-service';
  import { TYPE_META, typeLabel } from '@/components/insight/insight-panels';

  const open = defineModel<boolean>({ default: false });
  const emit = defineEmits<{ changed: [] }>();

  const items = ref<InsightAckItem[]>([]);
  const loading = ref(false);
  const error = ref('');
  const revoking = ref<number | null>(null);

  const groups = computed(() => {
    const map = new Map<
      number,
      {
        tid: number;
        sourceName: string;
        sourceDb: string;
        sourceTable: string;
        items: InsightAckItem[];
      }
    >();
    for (const item of items.value) {
      if (!map.has(item.tid)) {
        map.set(item.tid, {
          tid: item.tid,
          sourceName: item.sourceName,
          sourceDb: item.sourceDb,
          sourceTable: item.sourceTable,
          items: [],
        });
      }
      map.get(item.tid)!.items.push(item);
    }
    return [...map.values()].sort((a, b) =>
      `${a.sourceDb}.${a.sourceTable}`.localeCompare(`${b.sourceDb}.${b.sourceTable}`)
    );
  });

  async function load() {
    loading.value = true;
    error.value = '';
    try {
      items.value = await monitorService.listInsightAcks();
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      error.value = `加载已忽略异常失败：${message}`;
    } finally {
      loading.value = false;
    }
  }

  async function revoke(tid: number) {
    revoking.value = tid;
    error.value = '';
    try {
      await monitorService.deleteInsightAck(tid);
      items.value = items.value.filter(item => item.tid !== tid);
      emit('changed');
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      error.value = `取消忽略失败：${message}`;
    } finally {
      revoking.value = null;
    }
  }

  watch(open, value => {
    if (value) load();
  });
</script>

<style scoped>
  .ack-dialog-hint,
  .ack-empty {
    font-size: 13px;
    color: var(--ds-text-2);
  }

  .ack-empty {
    padding: 24px 0;
    text-align: center;
    color: var(--ds-text-3);
  }

  .ack-groups {
    display: flex;
    flex-direction: column;
    gap: 8px;
    max-height: 420px;
    overflow: auto;
    margin-top: 10px;
  }

  .ack-group {
    padding: 10px 12px;
    border: 1px solid var(--ds-border-subtle);
    border-radius: 10px;
  }

  .ack-group__head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 10px;
  }

  .ack-group__label {
    min-width: 0;
  }

  .ack-group__name {
    display: block;
    font-size: 13px;
    font-weight: 600;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .ack-group__source {
    display: block;
    font-size: 12px;
    color: var(--ds-text-3);
  }

  .ack-group__chips {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 6px;
    margin-top: 6px;
  }

  .ack-group__meta {
    font-size: 12px;
    color: var(--ds-text-2);
  }

  .ack-group__reason {
    margin-top: 6px;
    font-size: 12px;
    color: var(--ds-text-2);
    word-break: break-all;
  }
</style>
