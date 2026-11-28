import { computed, onMounted, ref, type Ref } from 'vue';
import { monitorService } from '@/service/monitor-service';
import type { InsightAckItem, InsightItem } from '@/service/monitor-service';
import tableService from '@/service/table-service';
import { useAuthStore } from '@/stores/auth';
import { notify } from '@/stores/notifier';

/**
 * Operational actions on the insight list: stop/undo, acknowledge/revoke, and the missing-dates
 * drilldown. The report composable owns fetching; this one calls back through `refresh`.
 */
export function useInsightActions(options: {
  items: Ref<InsightItem[]>;
  selected: Ref<number[]>;
  refresh: () => Promise<void> | void;
}) {
  const authStore = useAuthStore();

  function canOperate(item: InsightItem): boolean {
    return authStore.canWrite || authStore.canOperateSource(item.sid);
  }

  function canStop(item: InsightItem): boolean {
    return canOperate(item) && item.status !== 'R' && item.status !== 'W';
  }

  const bulkOpen = ref(false);
  const bulkItems = ref<InsightItem[]>([]);
  const lastStoppedTids = ref<number[]>([]);
  const lastStop = ref<{ statuses: Record<number, string> } | null>(null);
  const undoing = ref(false);

  function openBulkStop(rows: InsightItem[]) {
    if (!rows.length) return;
    const allowed = rows.filter(canOperate);
    if (!allowed.length) {
      notify('所选采集表都没有采集源操作权限', 'warning');
      return;
    }
    const stoppable = allowed.filter(canStop);
    if (!stoppable.length) {
      notify('所选表正在采集或等待调度，请等任务结束后再停采', 'warning');
      return;
    }
    if (stoppable.length < rows.length) {
      notify(
        `已跳过 ${rows.length - stoppable.length} 张无权限或正在运行的采集表`,
        'warning'
      );
    }
    bulkItems.value = stoppable;
    bulkOpen.value = true;
  }

  function onStopped(tids: number[]) {
    const statuses: Record<number, string> = {};
    for (const item of bulkItems.value) {
      if (tids.includes(item.tid)) statuses[item.tid] = item.status;
    }
    lastStoppedTids.value = tids;
    lastStop.value = { statuses };
    options.selected.value = [];
    notify(`已停采 ${tids.length} 张表`, 'success');
    void options.refresh();
  }

  async function undoStop() {
    const snapshot = lastStop.value;
    if (!snapshot) return;
    const groups = new Map<string, number[]>();
    for (const [rawTid, status] of Object.entries(snapshot.statuses)) {
      if (!['N', 'Y', 'U', 'E', 'W'].includes(status)) continue;
      const tid = Number(rawTid);
      if (!groups.has(status)) groups.set(status, []);
      groups.get(status)!.push(tid);
    }
    const entries = [...groups.entries()];
    if (!entries.length) {
      notify('没有可恢复的原状态，请到采集表列表手动恢复', 'warning');
      return;
    }
    undoing.value = true;
    try {
      await Promise.all(
        entries.map(([status, tids]) =>
          tableService.batchUpdateStatus({ tids, status, retryCnt: 3 })
        )
      );
      notify(
        `已撤销停采 ${entries.reduce((sum, [, tids]) => sum + tids.length, 0)} 张表`,
        'success'
      );
      lastStop.value = null;
      lastStoppedTids.value = [];
      void options.refresh();
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      notify(`撤销停采失败：${message}`, 'error');
    } finally {
      undoing.value = false;
    }
  }

  const acks = ref<InsightAckItem[]>([]);
  const acksOpen = ref(false);
  const ackOpen = ref(false);
  const ackItem = ref<InsightItem | null>(null);

  async function loadAcks() {
    try {
      acks.value = await monitorService.listInsightAcks();
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      notify(`加载已忽略异常失败：${message}`, 'warning');
    }
  }

  function openAck(item: InsightItem) {
    ackItem.value = item;
    ackOpen.value = true;
  }

  function onAcked(tid: number) {
    notify(`已忽略表 #${tid} 的异常`, 'success');
    loadAcks();
    void options.refresh();
  }

  function onAcksChanged() {
    loadAcks();
    void options.refresh();
  }

  const missingOpen = ref(false);
  const missingItem = ref<InsightItem | null>(null);
  const missingDates = computed(() => missingItem.value?.missingDates ?? []);

  function openMissingDates(item: InsightItem) {
    missingItem.value = item;
    missingOpen.value = true;
  }

  onMounted(loadAcks);

  return {
    canOperate,
    canStop,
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
    loadAcks,
    openAck,
    onAcked,
    onAcksChanged,
    missingOpen,
    missingItem,
    missingDates,
    openMissingDates,
  };
}
