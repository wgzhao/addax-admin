<template>
  <div class="table-detail-page page-shell">
    <v-card flat class="ds-card detail-header-card">
      <v-card-text class="ds-card__content d-flex align-center">
        <v-btn icon aria-label="返回" @click="router.back()">
          <v-icon>mdi-arrow-left</v-icon>
        </v-btn>
        <div class="page-title-block">
          <h1 class="page-title">采集表详情</h1>
          <span v-if="tblname" class="page-title__identity">{{ tblname }}</span>
        </div>
      </v-card-text>
    </v-card>

    <v-alert v-if="retiredAt" type="info" variant="tonal" class="mt-3" title="该采集表已退役">
      日常调度与编辑已关闭，当前页面保留退役前配置；历史统计、流水和日志仍可查询。可在采集表列表的“已退役”入口恢复。
      <span v-if="retiredBy"> 退役人：{{ retiredBy }}。</span>
    </v-alert>
    <v-alert
      v-else-if="!sourceEnabled"
      type="warning"
      variant="tonal"
      class="mt-3"
      title="采集源已停用"
    >
      该采集源下的采集表仍可查看和编辑，但不会参与自动调度。
    </v-alert>
    <v-alert
      v-else-if="tableStatus === 'X'"
      type="warning"
      variant="tonal"
      class="mt-3"
      title="该采集表已停采"
    >
      采集定义仍然有效且可编辑，但不会参与自动调度。
    </v-alert>

    <v-card flat class="ds-card table-detail-card">
      <v-card-text class="ds-card__content">
        <v-tabs
          :model-value="currentTab"
          show-arrows
          background-color="transparent"
          class="detail-tabs"
          @update:model-value="handleTabChange"
        >
          <v-tab value="info">基本详情</v-tab>
          <v-tab v-if="canOperateTable" value="logs">采集日志</v-tab>
          <v-tab v-if="canOperateTable" value="job">采集任务配置</v-tab>
          <v-tab value="fields">字段比较</v-tab>
          <v-tab value="result">采集结果</v-tab>
          <v-tab value="failures">失败记录</v-tab>
          <v-tab value="reconcile">对账</v-tab>
          <v-tab value="executions">执行快照</v-tab>
          <v-tab v-if="canOperateTable" value="fillback">补数</v-tab>
          <v-tab value="history">变更历史</v-tab>
        </v-tabs>

        <v-divider></v-divider>

        <v-tabs-window v-model="currentTab" class="mt-4">
          <v-tabs-window-item value="info">
            <TableDetail ref="detailRef" @updated="handleTableUpdated" />
          </v-tabs-window-item>
          <v-tabs-window-item v-if="canOperateTable" value="logs">
            <LogFiles />
          </v-tabs-window-item>
          <v-tabs-window-item v-if="canOperateTable" value="job">
            <AddaxJob :retired-at="retiredAt" />
          </v-tabs-window-item>
          <v-tabs-window-item value="fields">
            <FieldsCompare />
          </v-tabs-window-item>
          <v-tabs-window-item value="result">
            <AddaxResult />
          </v-tabs-window-item>
          <v-tabs-window-item value="failures">
            <FailureHistoryTab :tid="Number(tid)" :active="currentTab === 'failures'" />
          </v-tabs-window-item>
          <v-tabs-window-item value="reconcile">
            <ReconcileTab :active="currentTab === 'reconcile'" :can-write="canOperateTable" />
          </v-tabs-window-item>
          <v-tabs-window-item value="executions">
            <ExecutionHistory />
          </v-tabs-window-item>
          <v-tabs-window-item v-if="canOperateTable" value="fillback">
            <FillbackTab :active="currentTab === 'fillback'" :can-write="canOperateTable" />
          </v-tabs-window-item>
          <v-tabs-window-item value="history">
            <ChangeHistory />
          </v-tabs-window-item>
        </v-tabs-window>
      </v-card-text>
    </v-card>
  </div>
</template>

<script setup lang="ts">
  import { computed, ref, useTemplateRef, watch, onMounted } from 'vue';
  import { useRoute, useRouter } from 'vue-router';
  import tableService from '@/service/table-service';
  import { useAuthStore } from '@/stores/auth';

  import TableDetail from '@/components/table/TableDetail.vue';
  import FieldsCompare from '@/components/table/FieldsCompare.vue';
  import AddaxJob from '@/components/table/AddaxJob.vue';
  import AddaxResult from '@/components/table/AddaxResult.vue';
  import ExecutionHistory from '@/components/table/ExecutionHistory.vue';
  import FailureHistoryTab from '@/components/table/detail/FailureHistoryTab.vue';
  import ReconcileTab from '@/components/table/detail/ReconcileTab.vue';
  import FillbackTab from '@/components/table/detail/FillbackTab.vue';
  import LogFiles from '@/components/table/LogFiles.vue';
  import ChangeHistory from '@/components/table/ChangeHistory.vue';

  const route = useRoute();
  const router = useRouter();
  const authStore = useAuthStore();

  const detailRef = useTemplateRef<{ canLeave: () => boolean | Promise<boolean> }>('detailRef');

  // Derived from the detail response below: callers such as the failure center deep-link here
  // without an identity parameter, and a caller-supplied title could disagree with the table.
  const tblname = ref('');
  // undefined means the lifecycle is still unknown; editing must stay disabled until it is resolved.
  const retiredAt = ref<string | null | undefined>(undefined);
  const retiredBy = ref<string | null>(null);
  const sourceEnabled = ref(true);
  const tableStatus = ref('');
  const tableSid = ref<number | null>(null);
  const canOperateTable = computed(
    () => tableSid.value != null && authStore.canOperateSource(tableSid.value)
  );

  // The operator tabs above only render once the detail response supplies the source id. Starting
  // on one of their values would leave v-tabs without a matching item, and its mandatory fallback
  // would switch the page to the first tab and lose the deep link, so the request is held until the
  // role resolves.
  const operatorTabValues = ['logs', 'job', 'fillback'];
  const requestedTab = String(route.query.tab || 'info');
  const pendingOperatorTab = ref(operatorTabValues.includes(requestedTab) ? requestedTab : null);
  const currentTab = ref(pendingOperatorTab.value ? 'info' : requestedTab);

  // unplugin-vue-router 0.19 does not emit param types for custom route-block
  // paths, so the :tid param is absent from the generated RouteNamedMap
  const tid = String((route.params as Record<string, string>).tid);

  // Keep URL in sync for deep linking without adding new history entries.
  const syncTabUrl = (val: string) => {
    router.replace({
      path: `/table/detail/${tid}`,
      query: { ...route.query, tab: val },
    });
  };

  watch(
    () => route.query.tab,
    newTab => {
      const next = String(newTab || 'info');
      if (operatorTabValues.includes(next) && tableSid.value == null) {
        pendingOperatorTab.value = next;
        return;
      }
      if (operatorTabValues.includes(next) && !canOperateTable.value) {
        pendingOperatorTab.value = null;
        currentTab.value = 'info';
        syncTabUrl('info');
        return;
      }
      pendingOperatorTab.value = null;
      currentTab.value = next;
    }
  );

  watch(currentTab, syncTabUrl);

  // A deep link may point at a tab the current role cannot see; move it to the info tab once the
  // role is known. Waiting for roleLoaded avoids overriding an admin's link with the guest default.
  // The source id must be known too: canOperateTable is false until the detail request returns,
  // so resetting on it alone would move every logs/job/fillback deep link back to info.
  watch(
    () => [authStore.roleLoaded, tableSid.value, canOperateTable.value] as const,
    ([loaded, sid, canOperate]) => {
      if (!loaded || sid == null) return;
      if (canOperate) {
        if (pendingOperatorTab.value) {
          currentTab.value = pendingOperatorTab.value;
          pendingOperatorTab.value = null;
        }
        return;
      }
      if (pendingOperatorTab.value) {
        pendingOperatorTab.value = null;
        currentTab.value = 'info';
        syncTabUrl('info');
        return;
      }
      if (operatorTabValues.includes(currentTab.value)) {
        currentTab.value = 'info';
      }
    },
    { immediate: true }
  );

  // The header alert reads status from this page's own fetch; keep it in sync after an edit.
  const handleTableUpdated = (updated: { status?: string }) => {
    tableStatus.value = updated.status || '';
  };

  const handleTabChange = async (nextTab: unknown) => {
    const target = String(nextTab);
    if (target === currentTab.value) return;
    // Tabs render lazily, so a deep link to another tab leaves the info editor unmounted; an
    // unmounted editor holds no unsaved edits and must not block the switch.
    if (detailRef.value && !(await detailRef.value.canLeave())) return;
    // A real navigation wins over a deep link whose permissions were still resolving.
    pendingOperatorTab.value = null;
    currentTab.value = target;
  };

  onMounted(() => {
    tableService
      .fetchTableDetail(Number(tid))
      .then(table => {
        tblname.value = [table.sourceDb, table.sourceTable].filter(Boolean).join('.');
        tableSid.value = table.sid ?? null;
        retiredAt.value = table.retiredAt || null;
        retiredBy.value = table.retiredBy || null;
        sourceEnabled.value = table.enabled !== false;
        tableStatus.value = table.status || '';
      })
      .catch(() => {});
    if (!route.query.tab) {
      router.replace({
        path: `/table/detail/${tid}`,
        query: { ...route.query, tab: currentTab.value },
      });
    }
  });
</script>

<style scoped>
  .table-detail-page .page-title {
    margin: 0;
    font-size: 1.25rem;
    font-weight: 600;
    line-height: 1.45;
  }

  .page-title-block {
    display: flex;
    align-items: baseline;
    gap: 10px;
    min-width: 0;
    margin-left: 12px;
  }

  .page-title__identity {
    min-width: 0;
    overflow: hidden;
    color: rgba(var(--v-theme-on-surface), 0.62);
    font-family: 'SF Mono', 'Monaco', 'Inconsolata', 'Roboto Mono', 'Consolas', monospace;
    font-size: 0.84rem;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .detail-header-card {
    flex: none;
  }

  .table-detail-card {
    margin-top: 12px;
  }

  @media (max-width: 760px) {
    .page-title__identity {
      display: none;
    }

    .page-title-block {
      flex: 1;
    }
  }
</style>

<route lang="json">
{
  "path": "/table/detail/:tid",
  "meta": {
    "title": "采集表详情",
    "navHidden": true
  }
}
</route>
