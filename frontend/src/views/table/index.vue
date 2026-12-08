<template>
  <div
    class="table-page page-shell ds-management-page"
    :class="{ 'ds-management-page--modal-open': dialogVisible || deleteDialogVisible }"
  >
    <PageHeader title="采集表管理" subtitle="统一维护采集表、批量采集与结构更新。">
      <v-menu offset-y :close-on-content-click="false">
        <template #activator="{ props }">
          <v-btn variant="tonal" prepend-icon="mdi-tune" v-bind="props">显示设置</v-btn>
        </template>
        <v-list density="compact" class="table-display-menu">
          <v-list-subheader>列显示</v-list-subheader>
          <v-list-item
            v-for="col in OPTIONAL_COLUMNS"
            :key="col.key"
            @click="toggleColumn(col.key, hiddenKeys.includes(col.key))"
          >
            <template #prepend>
              <v-icon size="18">
                {{
                  hiddenKeys.includes(col.key)
                    ? 'mdi-checkbox-blank-outline'
                    : 'mdi-checkbox-marked'
                }}
              </v-icon>
            </template>
            <v-list-item-title>{{ col.title }}</v-list-item-title>
          </v-list-item>
          <v-divider class="my-1" />
          <v-list-subheader>分组</v-list-subheader>
          <v-list-item @click="toggleGroupBySource">
            <template #prepend>
              <v-icon size="18">
                {{ groupBySource ? 'mdi-checkbox-marked' : 'mdi-checkbox-blank-outline' }}
              </v-icon>
            </template>
            <v-list-item-title>按采集源分组</v-list-item-title>
            <v-list-item-subtitle>按采集源排序，并用分隔线隔开不同源</v-list-item-subtitle>
          </v-list-item>
        </v-list>
      </v-menu>
      <v-btn
        variant="tonal"
        prepend-icon="mdi-download"
        :disabled="!table.length"
        @click="exportCurrentPage"
      >
        导出本页
      </v-btn>
      <!-- Why: both modes rewrite table structure globally; keep them next to the
           table list instead of the top navigation where a hover mis-click could fire them. -->
      <v-menu v-if="authStore.isAdmin" offset-y>
        <template #activator="{ props }">
          <v-btn variant="tonal" prepend-icon="mdi-database-refresh" v-bind="props">
            结构更新
          </v-btn>
        </template>
        <v-list density="compact">
          <v-list-item prepend-icon="mdi-update" @click="updateSchema(null)">
            <v-list-item-title>按需更新表信息</v-list-item-title>
          </v-list-item>
          <v-list-item prepend-icon="mdi-alert" @click="confirmUpdateAllDialog = true">
            <v-list-item-title>强制更新全部表信息</v-list-item-title>
          </v-list-item>
        </v-list>
      </v-menu>
      <v-btn
        v-if="authStore.canWrite || authStore.hasOperateSources"
        color="primary"
        variant="flat"
        prepend-icon="mdi-plus"
        @click="() => router.push('/table/batch-add')"
      >
        新增表
      </v-btn>
    </PageHeader>

    <v-card flat class="ds-card toolbar-card">
      <v-card-text class="ds-card__content">
        <div class="ds-filters">
          <v-text-field
            v-model="filters.q"
            class="ds-filters__keyword"
            density="compact"
            label="关键字"
            placeholder="源表 / 目标表 / 目标端 / 注释"
            prepend-inner-icon="mdi-magnify"
            single-line
            variant="outlined"
            hide-details
            clearable
            @keyup.enter="searchTable"
          />
          <!-- Why: a fixed-width trigger keeps the toolbar height stable, while a
               multi-select field grew a line per selected status -->
          <v-menu :close-on-content-click="false" offset-y>
            <template #activator="{ props: menuProps }">
              <v-btn
                v-bind="menuProps"
                :class="[
                  'ds-filters__status',
                  { 'ds-filters__status--active': filters.statuses.length },
                ]"
                variant="outlined"
                height="40"
                :title="statusFilterTitle"
              >
                <v-icon size="18" class="mr-2">mdi-filter-variant</v-icon>
                <span class="ds-filters__status-label">{{ statusFilterLabel }}</span>
                <v-icon size="18" class="ml-1">mdi-menu-down</v-icon>
              </v-btn>
            </template>
            <v-list density="compact" class="ds-status-menu">
              <v-list-item
                v-for="option in TABLE_STATUS_OPTIONS"
                :key="option.value"
                :active="filters.statuses.includes(option.value)"
                role="menuitemcheckbox"
                :aria-checked="filters.statuses.includes(option.value)"
                @click="toggleStatus(option.value)"
              >
                <template #prepend>
                  <v-checkbox-btn
                    :model-value="filters.statuses.includes(option.value)"
                    density="compact"
                    tabindex="-1"
                    aria-hidden="true"
                  />
                </template>
                <v-list-item-title>{{ option.label }}</v-list-item-title>
              </v-list-item>
              <template v-if="filters.statuses.length">
                <v-divider class="my-1" />
                <v-list-item @click="filters.statuses = []">
                  <template #prepend>
                    <v-icon size="18">mdi-filter-remove-outline</v-icon>
                  </template>
                  <v-list-item-title>清除状态筛选</v-list-item-title>
                </v-list-item>
              </template>
            </v-list>
          </v-menu>
          <v-select
            v-model="sourceSingle"
            class="ds-filters__source"
            :items="sourceOptions"
            item-title="label"
            item-value="value"
            :item-props="item => ({ title: item.label })"
            density="compact"
            variant="outlined"
            single-line
            hide-details
            clearable
            label="采集源"
          />
          <v-select
            v-model="filters.scope"
            class="ds-filters__scope"
            :items="SCOPE_OPTIONS"
            item-title="label"
            item-value="value"
            density="compact"
            variant="outlined"
            single-line
            hide-details
            label="管理范围"
          />
          <v-menu v-model="filterPanelOpen" :close-on-content-click="false" offset-y>
            <template #activator="{ props: menuProps }">
              <v-btn
                v-bind="menuProps"
                :class="['ds-filters__status', { 'ds-filters__status--active': activeCount }]"
                variant="outlined"
                height="40"
                title="按更多条件筛选"
              >
                <v-icon size="18" class="mr-2">mdi-filter-cog-outline</v-icon>
                <span class="ds-filters__status-label">筛选</span>
                <v-chip v-if="activeCount" size="x-small" color="primary" class="ml-2">
                  {{ activeCount }}
                </v-chip>
              </v-btn>
            </template>
            <TableFilterPanel
              :sources="sourceOptions"
              :targets="targetOptions"
              @close="filterPanelOpen = false"
            />
          </v-menu>
          <div class="filter-actions">
            <v-btn color="primary" variant="flat" @click="searchTable">查询</v-btn>
            <v-btn variant="text" @click="resetFilters">重置</v-btn>
          </div>
        </div>

        <TableFilterChips
          :sources="sourceOptions"
          :targets="targetOptions"
          :total="totalItems"
          @cleared="searchTable"
        />

        <div
          v-if="
            (authStore.canWrite || authStore.hasOperateSources) &&
            selected.length > 0 &&
            filters.scope !== 'RETIRED'
          "
          class="ds-bulk-bar"
        >
          <span class="ds-bulk-bar__count">已选择 {{ selected.length }} 行</span>
          <div class="ds-bulk-bar__actions">
            <v-btn variant="flat" color="primary" prepend-icon="mdi-database" @click="doEtl(null)">
              批量采集
            </v-btn>
            <v-btn
              variant="flat"
              color="info"
              prepend-icon="mdi-calendar-refresh"
              @click="openDialog('Fillback', 'Fillback')"
            >
              补采数据
            </v-btn>
            <v-btn
              color="secondary"
              prepend-icon="mdi-pencil"
              @click="openDialog('BatchUpdate', 'BatchUpdate')"
            >
              批量修改
            </v-btn>
            <v-btn
              variant="flat"
              color="error"
              prepend-icon="mdi-delete"
              @click="confirmBatchDelete"
            >
              批量删除
            </v-btn>
          </div>
        </div>
      </v-card-text>
    </v-card>

    <AppDataTable
      v-model="selected"
      v-model:page="currentPage"
      v-model:items-per-page="currPageSize"
      mode="server"
      :items="table"
      :headers="visibleHeaders"
      :items-per-page-options="[15, 20, 25, 30, 50, 100]"
      :total="totalItems"
      item-value="id"
      :loading="loading"
      :selectable="authStore.canWrite || authStore.hasOperateSources"
      :row-props="rowProps"
      scrollable
      sticky-first-column
      :empty-title="
        activeCount
          ? '没有匹配的采集表'
          : filters.scope === 'RETIRED'
            ? '暂无已退役采集表'
            : '暂无采集表'
      "
      :empty-description="
        activeCount
          ? '当前筛选条件下没有匹配结果，可以放宽条件或清除筛选。'
          : filters.scope === 'RETIRED'
            ? '退役采集表会保留在当前历史入口中，统计、流水和日志不会随退役消失。'
            : filters.scope === 'DORMANT'
              ? '没有因表停采或采集源停用而暂停的采集定义。'
              : '当前还没有配置任何采集表。点击下方按钮新增采集表后，即可继续批量采集、调度与结构维护。'
      "
      :empty-primary="
        activeCount
          ? { label: '清除筛选', icon: 'mdi-filter-remove-outline' }
          : authStore.canWrite || authStore.hasOperateSources
            ? { label: '新增采集表', icon: 'mdi-plus' }
            : null
      "
      @empty-primary="onEmptyPrimary"
      @update:options="loadItems"
    >
      <template #header.status="{ column, getSortIcon }">
        <div class="v-data-table-header__content">
          <span>{{ column.title }}</span>
          <v-icon
            v-if="column.sortable"
            class="v-data-table-header__sort-icon"
            :icon="getSortIcon(column)"
          />
        </div>
      </template>
      <template #item.sourceTable="{ item }">
        <div class="ds-cell-stack">
          <span
            class="ds-cell-meta"
            :class="{ 'ds-cell-meta--group': groupStartIds.has(item.id) }"
            >{{ item.name }}</span
          >
          <span
            class="ds-cell-primary ds-ellipsis"
            :title="`${item.sourceDb || ''}.${item.sourceTable || ''}`"
          >
            <span class="ds-cell-support">{{ item.sourceDb || '' }}.</span
            >{{ item.sourceTable || '' }}
          </span>
          <v-chip v-if="item.retiredAt" size="x-small" color="grey" variant="tonal" class="mt-1">
            已退役 {{ item.retiredBy ? `· ${item.retiredBy}` : '' }}
          </v-chip>
          <v-chip
            v-else-if="item.enabled === false"
            size="x-small"
            color="warning"
            variant="tonal"
            class="mt-1"
            title="采集源停用只影响自动调度，仍可查看、编辑和手动执行"
          >
            源已停用
          </v-chip>
        </div>
      </template>
      <template #item.status="{ item }">
        <StatusChip :status="item.status" />
        <!-- Kill icon for running tasks: move to right, match E icon style -->
        <template v-if="authStore.canOperateSource(item.sid) && item.status === 'R'">
          <v-tooltip location="top">
            <template #activator="{ props }">
              <v-icon
                v-bind="props"
                size="16"
                color="error"
                class="ml-1 align-middle cursor-pointer"
                @click.stop="confirmKill(item)"
              >
                mdi-close
              </v-icon>
            </template>
            <span>点击中止当前运行任务</span>
          </v-tooltip>
        </template>
        <template
          v-if="
            authStore.canOperateSource(item.sid) && (item.status === 'U' || item.status === 'E')
          "
        >
          <v-tooltip location="top">
            <template #activator="{ props }">
              <v-icon
                v-bind="props"
                size="16"
                color="warning"
                class="ml-1 align-middle cursor-pointer"
                @click.stop="openFailure(item.id)"
              >
                mdi-alert-circle-outline
              </v-icon>
            </template>
            <span>查看最近失败详情与历史</span>
          </v-tooltip>
        </template>
      </template>

      <template #item.targetTable="{ item }">
        <div class="ds-cell-stack">
          <!-- The target endpoint used to be visible only on the detail page; show it here so a
               list row answers "where does this land" without a click. -->
          <span class="ds-cell-meta ds-target-line">
            <v-chip size="x-small" :color="targetFamilyColor(item.targetType)" variant="tonal">
              {{ targetFamilyLabel(item.targetType) }}
            </v-chip>
            <span class="ds-ellipsis" :title="item.targetName || '未指定目标端'">
              {{ item.targetName || '未指定目标端' }}
            </span>
          </span>
          <div class="d-flex align-center py-1">
            <v-icon size="14" color="disabled" class="mr-2">mdi-arrow-right</v-icon>
            <span
              class="ds-cell-primary ds-ellipsis"
              :title="`${item.targetDb || ''}.${item.targetTable || ''}`"
            >
              <span class="ds-cell-support">{{ item.targetDb || '' }}.</span
              >{{ item.targetTable || '' }}
            </span>
          </div>
        </div>
      </template>

      <template #item.endTime="{ item }">
        <span class="ds-nowrap">{{ item.endTime }}</span>
      </template>

      <template #item.action="{ item }">
        <div class="adjust-start align-center space-between">
          <v-tooltip
            v-if="authStore.canOperateSource(item.sid) && !item.retiredAt"
            text="发起采集"
            location="top"
          >
            <template #activator="{ props: activatorProps }">
              <v-icon-btn
                color="primary"
                size="small"
                class="mr-2"
                icon="mdi-play-circle"
                :aria-label="`发起采集 ${item.sourceTable || item.id}`"
                v-bind="activatorProps"
                @click="doEtl(item)"
              ></v-icon-btn>
            </template>
          </v-tooltip>
          <v-tooltip
            v-if="authStore.canOperateSource(item.sid) && !item.retiredAt"
            :text="refreshingIds.has(item.id) ? '正在更新表结构...' : '更新表结构'"
            location="top"
          >
            <template #activator="{ props: activatorProps }">
              <v-icon-btn
                color="warning"
                size="small"
                class="mr-2"
                icon="mdi-database-refresh"
                :loading="refreshingIds.has(item.id)"
                :disabled="refreshingIds.has(item.id)"
                :aria-label="`更新表结构 ${item.sourceTable || item.id}`"
                v-bind="activatorProps"
                @click="updateSchema(item)"
              ></v-icon-btn>
            </template>
          </v-tooltip>
          <v-tooltip
            v-if="authStore.canOperateSource(item.sid) && !item.retiredAt"
            text="退役此采集表"
            location="top"
          >
            <template #activator="{ props: activatorProps }">
              <v-icon-btn
                color="error"
                size="small"
                class="mr-2"
                icon="mdi-delete"
                :aria-label="`退役采集表 ${item.sourceTable || item.id}`"
                v-bind="activatorProps"
                @click="confirmDelete(item)"
              ></v-icon-btn>
            </template>
          </v-tooltip>
          <v-tooltip
            v-else-if="authStore.canOperateSource(item.sid)"
            text="恢复采集表"
            location="top"
          >
            <template #activator="{ props: activatorProps }">
              <v-icon-btn
                color="success"
                size="small"
                class="mr-2"
                icon="mdi-backup-restore"
                :aria-label="`恢复采集表 ${item.sourceTable || item.id}`"
                v-bind="activatorProps"
                @click="restoreItem(item)"
              ></v-icon-btn>
            </template>
          </v-tooltip>
          <v-tooltip text="查看详情" location="top">
            <template #activator="{ props: open }">
              <v-icon-btn
                color="secondary"
                size="small"
                class="mr-2"
                icon="mdi-open-in-new"
                :aria-label="`查看采集表详情 ${item.sourceTable || item.id}`"
                v-bind="open"
                @click="viewDetail(item)"
              ></v-icon-btn>
            </template>
          </v-tooltip>
        </div>
      </template>
    </AppDataTable>
  </div>

  <v-dialog
    v-model="dialogVisible"
    class="ds-dialog-overlay"
    :max-width="dialogMaxWidth"
    scrim="rgba(2, 6, 23, 0.62)"
    :retain-focus="false"
    scrollable
  >
    <component
      :is="currentComponent"
      v-bind="currentParams"
      @closeDialog="closeDialog"
      @update:record="handleRecordUpdate"
      @update:batch="handleBatchUpdate"
      @refresh-data="searchTable"
    />
  </v-dialog>

  <v-dialog
    v-model="deleteDialogVisible"
    class="ds-dialog-overlay"
    scrim="rgba(2, 6, 23, 0.62)"
    width="480"
  >
    <v-card>
      <v-card-title>确认退役</v-card-title>
      <v-card-text>{{ deleteConfirmMessage }}</v-card-text>
      <v-card-actions>
        <v-spacer />
        <v-btn variant="text" @click="deleteDialogVisible = false">取消</v-btn>
        <v-btn
          color="error"
          variant="flat"
          @click="isBatchDelete ? batchDeleteItems() : deleteItem()"
          >确认退役</v-btn
        >
      </v-card-actions>
    </v-card>
  </v-dialog>

  <ConfirmDialog
    v-model="killConfirm.open"
    title="中止采集任务"
    :message="killConfirm.message"
    confirm-text="中止任务"
    @confirm="runKill"
  />

  <FailureDrawer v-model="failureDrawerOpen" :tid="failureTid" />

  <SchemaUpdateAllDialog v-model="confirmUpdateAllDialog" />
</template>

<script setup lang="ts">
  import { ref, shallowRef, defineAsyncComponent, onMounted, watch, computed } from 'vue';
  import { useRoute, useRouter } from 'vue-router';
  import AppDataTable from '@/components/common/AppDataTable.vue';
  import ConfirmDialog from '@/components/ConfirmDialog.vue';
  import PageHeader from '@/components/PageHeader.vue';
  import FailureDrawer from '@/components/failures/FailureDrawer.vue';
  import SchemaUpdateAllDialog from '@/components/table/SchemaUpdateAllDialog.vue';
  import StatusChip from '@/components/common/StatusChip.vue';
  import TableFilterChips from '@/components/table/TableFilterChips.vue';
  import TableFilterPanel from '@/components/table/TableFilterPanel.vue';
  import {
    buildFilterChips,
    targetFamilyColor,
    targetFamilyLabel,
  } from '@/components/table/filter-fields';
  import {
    buildBatchSchemaRefreshErrorNotice,
    buildBatchSchemaRefreshNotice,
    buildSingleTableRefreshErrorNotice,
    buildSingleTableRefreshNotice,
    formatTableLabel,
  } from '@/components/table/schema-refresh-notice';
  import { filtersToQuery, queryToFilters, useTableFilters } from '@/composables/useTableFilters';
  import { debounce } from '@/utils/debounce';
  import { createSort } from '@/utils/';
  import { buildCsv, downloadCsv } from '@/utils/csv';
  import { TABLE_STATUS_OPTIONS } from '@/utils';
  import { statusMeta } from '@/utils/chart-colors';
  import tableService from '@/service/table-service';
  import taskService from '@/service/task-service';
  import targetService from '@/service/target-service';
  import sourceService from '@/service/source-service';
  import { notify } from '@/stores/notifier';
  import taskCenter from '@/stores/task-center';
  import { useAuthStore } from '@/stores/auth';
  import type { DataTableHeader } from 'vuetify';
  // 异步按需加载组件，减轻首屏体积
  const BatchUpdate = defineAsyncComponent(() => import('@/components/table/BatchUpdate.vue'));
  const Fillback = defineAsyncComponent(() => import('@/components/table/FillbackDialog.vue'));

  const route = useRoute();
  const router = useRouter();
  const authStore = useAuthStore();

  const table = ref([]);
  const selected = ref([]);
  const { filters, reset: resetFilterState } = useTableFilters();
  const currPageSize = ref(15);
  const totalItems = ref(0);
  const loading = ref(true);
  const dialogVisible = ref(false);
  // 当前要显示的组件（默认值为 null，表示对话框无内容）
  // shallowRef 用于定义浅层响应式的引用，它不会递归地将对象或组件内部的数据设为响应式，因此适用于组件这种复杂对象。
  const currentComponent = shallowRef(null);
  const currentDialogName = ref<string | null>(null);
  // 传递给子组件的参数
  const currentParams = ref({});
  const currentSortParam = ref([
    {
      sortField: null,
      sortOrder: null,
    },
  ]);
  const componentMap = {
    BatchUpdate,
    Fillback,
  };

  // Vuetify 4 replaced `item-class` with `row-props`; the old prop was silently ignored.
  function rowProps({ item }: { item: any }) {
    const classes: string[] = [];
    if (selected.value.includes(item.id)) classes.push('selected-row');
    if (groupStartIds.value.has(item.id)) classes.push('source-group-start');
    return classes.length ? { class: classes.join(' ') } : {};
  }

  function resetFilters() {
    resetFilterState();
    searchTable();
  }

  function onEmptyPrimary() {
    if (activeCount.value) {
      resetFilters();
      return;
    }
    router.push('/table/batch-add');
  }

  // Why: single letters carry the meaning, so muted greys must still meet a
  // readable contrast in both themes; hue alone no longer disambiguates rows
  const statusLabel = (status: string) => statusMeta(status).label;

  const sourceOptions = ref<any[]>([]);
  const targetOptions = ref<{ value: number; label: string }[]>([]);
  const filterPanelOpen = ref(false);

  // The toolbar keeps a single-select for the most common case; the panel offers multi-select.
  const sourceSingle = computed({
    get: () => filters.sourceIds[0] ?? null,
    set: (value: number | null) => {
      filters.sourceIds = value == null ? [] : [value];
    },
  });

  const SCOPE_OPTIONS = [
    { label: '当前定义', value: 'CURRENT' },
    { label: '暂停中', value: 'DORMANT' },
    { label: '已退役', value: 'RETIRED' },
    { label: '全部', value: 'ALL' },
  ];

  const activeChips = computed(() =>
    buildFilterChips(filters, {
      sourceNames: new Map(sourceOptions.value.map(item => [item.value, item.label])),
      targetNames: new Map(targetOptions.value.map(item => [item.value, item.label])),
    })
  );
  const activeCount = computed(() => activeChips.value.length);

  // Show the dictionary meaning, never the internal status code.
  const statusFilterLabel = computed(() => {
    const labels = filters.statuses.map(statusLabel);
    if (!labels.length) return '状态';
    if (labels.length <= 3) return labels.join('、');
    return `${labels.slice(0, 3).join('、')} +${labels.length - 3}`;
  });
  const statusFilterTitle = computed(() =>
    filters.statuses.length ? filters.statuses.map(statusLabel).join('，') : '按状态筛选'
  );

  function toggleStatus(code: string) {
    filters.statuses = filters.statuses.includes(code)
      ? filters.statuses.filter(item => item !== code)
      : [...filters.statuses, code];
  }

  // 优化后的 Headers 配置：精简列数，合并表达
  const headers: DataTableHeader[] = [
    // Why: every short column has a knowable ceiling, so it gets a fixed width and
    // the two table-name columns keep all the remaining space
    // 84px covers six digits, so the next order of magnitude does not clip
    { title: '#', key: 'id', align: 'center', width: 84 },
    {
      title: '源库表映射路径',
      key: 'sourceTable',
      align: 'start',
      sortable: true,
    },
    { title: '目标库表', key: 'targetTable', align: 'start', sortable: true },
    {
      title: '过滤规则',
      key: 'filter',
      align: 'start',
      sortable: true,
      width: 140,
    },
    { title: '状态', key: 'status', align: 'start', sortable: true, width: 112 },
    { title: '耗时(s)', key: 'duration', align: 'end', sortable: true, width: 96 },
    {
      title: '完成时间',
      key: 'endTime',
      align: 'center',
      sortable: true,
      width: 184,
    },
    {
      title: '操作',
      key: 'action',
      align: 'center',
      sortable: false,
      width: 168,
    },
  ];

  const COLUMNS_KEY = 'ds.table.hiddenColumns';
  const OPTIONAL_COLUMNS = [
    { key: 'filter', title: '过滤规则' },
    { key: 'duration', title: '耗时(s)' },
    { key: 'endTime', title: '完成时间' },
  ];

  const readStored = <T,>(key: string, fallback: T): T => {
    try {
      const raw = localStorage.getItem(key);
      return raw ? (JSON.parse(raw) as T) : fallback;
    } catch {
      return fallback;
    }
  };

  const hiddenKeys = ref<string[]>(readStored<string[]>(COLUMNS_KEY, []));
  const visibleHeaders = computed(() =>
    headers.filter(header => !hiddenKeys.value.includes(String(header.key)))
  );

  const toggleColumn = (key: string, visible: boolean) => {
    hiddenKeys.value = visible
      ? hiddenKeys.value.filter(item => item !== key)
      : [...hiddenKeys.value, key];
    localStorage.setItem(COLUMNS_KEY, JSON.stringify(hiddenKeys.value));
  };

  // Grouping, not per-source colour: there can be dozens of sources, but a single separator plus
  // a source-ordered list distinguishes them without an unscalable palette.
  const GROUP_KEY = 'ds.table.groupBySource';
  const groupBySource = ref<boolean>(readStored<boolean>(GROUP_KEY, false));

  const groupStartIds = computed(() => {
    const ids = new Set<number>();
    if (!groupBySource.value) return ids;
    let previous: string | null = null;
    for (const item of table.value as any[]) {
      if (item.name !== previous) {
        ids.add(item.id);
        previous = item.name;
      }
    }
    return ids;
  });

  const toggleGroupBySource = () => {
    groupBySource.value = !groupBySource.value;
    localStorage.setItem(GROUP_KEY, JSON.stringify(groupBySource.value));
    searchTable();
  };

  const currentPage = ref(1);

  // Filter edits replace the entry so the back button does not walk through every keystroke; page and
  // size changes push, because "back to the previous page" is exactly what the browser button means
  // to a user reading a table.
  const writeQuery = (pushHistory = false) => {
    const query: Record<string, string> = { ...filtersToQuery(filters) };
    if (currentPage.value > 1) query.page = String(currentPage.value);
    if (currPageSize.value !== 15) query.size = String(currPageSize.value);
    if (route.query.action) query.action = String(route.query.action);
    const navigate = pushHistory ? router.push : router.replace;
    navigate({ path: route.path, query }).catch(() => {});
  };

  const readQuery = (query = route.query) => {
    Object.assign(filters, queryToFilters(query));
    currentPage.value = Number(query.page) > 0 ? Number(query.page) : 1;
    currPageSize.value = Number(query.size) > 0 ? Number(query.size) : 15;
  };

  // Restore filters from the URL before the table mounts, so returning from a
  // detail page keeps the same slice of data instead of refetching page one.
  readQuery();

  // Last slice that actually came back from the server. Comparing against it (rather than against
  // the v-model refs, which Vuetify may update before emitting update:options) is what tells a real
  // page/size navigation apart from a reload caused by the URL itself.
  const lastLoaded = ref({ page: currentPage.value, size: currPageSize.value });

  function exportCurrentPage() {
    const rows = table.value.map(row => ({
      序号: row.id,
      源库表: `${row.sourceDb || ''}.${row.sourceTable || ''}`,
      目标端: row.targetName || '未指定目标端',
      目标库表: `${row.targetDb || ''}.${row.targetTable || ''}`,
      过滤规则: row.filter || '',
      状态: statusLabel(row.status),
      生命周期: row.retiredAt ? '已退役' : '使用中',
      采集源状态: row.enabled === false ? '已停用' : '已启用',
      退役时间: row.retiredAt || '',
      耗时秒: row.duration ?? '',
      完成时间: row.endTime || '',
    }));
    if (!rows.length) return;
    const csvHeaders = Object.keys(rows[0]).map(key => ({ title: key, key }));
    downloadCsv(`tables-page-${currentPage.value}`, buildCsv(csvHeaders, rows));
  }

  const failureDrawerOpen = ref(false);
  const failureTid = ref<number | null>(null);

  function openFailure(tid: number) {
    failureTid.value = tid;
    failureDrawerOpen.value = true;
  }

  const dialogMaxWidth = computed<number | undefined>(() => {
    if (currentDialogName.value === 'BatchUpdate') return 720;
    if (currentDialogName.value === 'Fillback') return 720;
    return undefined;
  });

  function openDialog(componentName: string, com: any) {
    currentDialogName.value = componentName;
    currentComponent.value = componentMap[componentName];
    setParams(componentName, com);
    dialogVisible.value = true;
  }

  function closeDialog() {
    dialogVisible.value = false;
    currentComponent.value = null;
    currentDialogName.value = null;
  }

  watch(dialogVisible, open => {
    if (!open) {
      currentComponent.value = null;
      currentDialogName.value = null;
    }
  });

  function setParams(compName: string, comp: any) {
    if (compName == 'BatchUpdate') {
      currentParams.value = { tid: selected.value };
      return;
    }
    if (compName == 'Fillback') {
      currentParams.value = { tid: selected.value };
      return;
    }
    // other components are now routed to a detail page; dialog params not required
  }

  function handleRecordUpdate(record: any) {
    if (!record || !record.id) return;
    const idx = table.value.findIndex((r: any) => r.id === record.id);
    if (idx > -1) table.value[idx] = { ...table.value[idx], ...record };
    else table.value.unshift(record);
  }

  function handleBatchUpdate(payload: any) {
    // refresh list after batch update
    _searchCore();
  }

  const doEtl = async (item: any | null) => {
    if (item != null) {
      try {
        await taskService.executeTask(item.id, 300000, 'async');
        taskCenter.addTask({
          id: String(item.id),
          type: '采集',
          target: item.targetTable,
          status: '进行中',
          progress: '已提交，等待后端处理',
          submitTime: new Date().toISOString(),
          result: '',
          extra: { tid: item.id },
        });
        notify('采集任务已提交，可在采集任务页查看进展', 'primary');
      } catch (err) {
        const msg = err instanceof Error ? err.message : String(err);
        notify('采集任务提交失败: ' + msg, 'error');
      }
      return;
    }

    if (selected.value.length === 0) return;

    const tids = [...selected.value];
    try {
      taskService
        .executeTasksBatch(tids)
        .then(() => {
          notify('批量采集任务已提交，可在采集任务页查看进展', 'primary');
        })
        .catch(err => {
          const msg = err instanceof Error ? err.message : String(err);
          notify('批量采集任务提交失败: ' + msg, 'error');
        });
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      notify('批量采集任务提交失败: ' + msg, 'error');
    }
  };

  interface LoadItemsOptions {
    page: number;
    itemsPerPage: number;
    sortBy: any;
  }

  const loadItems = (
    { page, itemsPerPage, sortBy }: LoadItemsOptions,
    history: 'push' | 'replace' = 'push'
  ) => {
    loading.value = true;
    const sliceChanged = page !== lastLoaded.value.page || itemsPerPage !== lastLoaded.value.size;
    if (history === 'replace') {
      // A URL-driven reload owns the slice immediately, so a second update:options emission for the
      // same page cannot look like a navigation and push a duplicate history entry.
      lastLoaded.value = { page, size: itemsPerPage };
    }
    currentPage.value = page;
    currPageSize.value = itemsPerPage;
    const sortParam = createSort(sortBy);
    if (sortParam.sortField != null) {
      currentSortParam.value = sortBy;
    }
    // Grouping needs source-ordered rows. Choosing any other column implicitly turns it off,
    // otherwise the separator lines would run through a list that is no longer source-ordered.
    if (groupBySource.value && sortParam.sortField && sortParam.sortField !== 'name') {
      groupBySource.value = false;
      localStorage.setItem(GROUP_KEY, 'false');
    }
    const effectiveSort = groupBySource.value ? { sortField: 'name', sortOrder: 'asc' } : sortParam;

    tableService
      .fetchTableList(page - 1, itemsPerPage, filters, effectiveSort)
      .then(res => {
        table.value = res.content;
        totalItems.value = res.totalElements;
        lastLoaded.value = { page, size: itemsPerPage };
        loading.value = false;
        // A page/size change is a navigation; a reload triggered by the URL itself must not add
        // another identical entry to the history stack.
        writeQuery(history === 'push' && sliceChanged);
      })
      .catch(error => {
        const msg = error instanceof Error ? error.message : String(error);
        notify(`加载失败: ${msg}`, 'error');
        loading.value = false;
      });
  };

  const _searchCore = () => {
    selected.value = [];
    loadItems(
      { page: 1, itemsPerPage: currPageSize.value, sortBy: currentSortParam.value },
      'replace'
    );
  };
  const searchTable = debounce(_searchCore, 400);

  // Panel and toolbar filters apply immediately (ADR-0017); the keyword still waits for Enter/查询.
  watch(
    () => JSON.stringify({ ...filters, q: '' }),
    () => searchTable()
  );

  // Browser back/forward and external links re-hydrate the filters and the page slice. Comparison
  // happens on the canonical query form, so a reordered selection does not look like a different
  // filter set; page/size are compared separately because two history entries can differ only by
  // page, and the reload must keep the incoming slice instead of resetting to page one.
  watch(
    () => route.query,
    query => {
      const incoming = queryToFilters(query);
      const incomingPage = Number(query.page) > 0 ? Number(query.page) : 1;
      const incomingSize = Number(query.size) > 0 ? Number(query.size) : 15;
      const sameFilters =
        JSON.stringify(filtersToQuery(incoming)) === JSON.stringify(filtersToQuery(filters));
      if (
        sameFilters &&
        incomingPage === currentPage.value &&
        incomingSize === currPageSize.value
      ) {
        return;
      }
      Object.assign(filters, incoming);
      currentPage.value = incomingPage;
      currPageSize.value = incomingSize;
      selected.value = [];
      loadItems(
        { page: incomingPage, itemsPerPage: incomingSize, sortBy: currentSortParam.value },
        'replace'
      );
    },
    { deep: true }
  );

  async function loadSources() {
    try {
      const res = await sourceService.list();
      sourceOptions.value = res.map((s: any) => ({
        label: `${s.name}${s.enabled === false ? '（已停用）' : ''}`,
        value: s.id,
      }));
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      notify('加载采集源失败: ' + msg, 'error');
    }
  }

  async function loadTargets() {
    try {
      // enabledOnly=false: filtering by a disabled endpoint is a routine cleanup task.
      const res = await targetService.list(false);
      targetOptions.value = res.map((t: any) => ({
        value: t.id,
        label: `${t.name}${t.enabled === false ? '（已停用）' : ''}`,
      }));
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      notify('加载目标端失败: ' + msg, 'error');
    }
  }

  const openCreateFromQuery = () => {
    const action = Array.isArray(route.query.action) ? route.query.action[0] : route.query.action;
    if (action !== 'create' || !(authStore.canWrite || authStore.hasOperateSources)) return;
    router.push('/table/batch-add');
    const query = { ...route.query };
    delete query.action;
    router.replace({ path: route.path, query });
  };

  const viewDetail = (item: any) => {
    const routeLocation = {
      path: `/table/detail/${item.id}`,
      query: { tab: 'info' },
    };
    // Resolve the router location to an href and open it in a new tab.
    // Prevent the new window from accessing window.opener for security reasons.
    const href = router.resolve(routeLocation).href;
    const url = href.startsWith('http') ? href : `${window.location.origin}${href}`;
    const newWin = window.open(url, '_blank');
    if (newWin) newWin.opener = null;
  };

  onMounted(() => {
    loadSources();
    loadTargets();
    openCreateFromQuery();
  });

  watch(
    () => route.query.action,
    () => {
      openCreateFromQuery();
    }
  );

  // Track in-flight single-table refreshes because synchronous `__max__*` lookups can take >5s.
  const refreshingIds = ref<Set<number>>(new Set());

  async function updateSchema(item: any | null) {
    if (item && typeof item === 'object' && item.id) {
      const tableId = Number(item.id);
      if (refreshingIds.value.has(tableId)) return;
      const tableLabel = formatTableLabel(item);
      refreshingIds.value.add(tableId);
      try {
        const response = await tableService.updateSchema({ tid: tableId });
        const notice = buildSingleTableRefreshNotice(tableLabel, response);
        notify(notice.text, notice.color, undefined, notice.title);
      } catch (error) {
        const notice = buildSingleTableRefreshErrorNotice(tableLabel, error);
        notify(notice.text, notice.color, undefined, notice.title);
      } finally {
        refreshingIds.value.delete(tableId);
        // Sync row status (e.g. U -> N/W or failure -> E) without resetting pagination or selection.
        tableService
          .fetchTableDetail(tableId)
          .then(updated => handleRecordUpdate(updated))
          .catch(() => {});
      }
      return;
    }

    const mode: 'need' | 'all' = item === 'all' ? 'all' : 'need';
    try {
      const response = await tableService.updateSchema({ mode });
      const notice = buildBatchSchemaRefreshNotice(mode, response);
      notify(notice.text, notice.color);
    } catch (error) {
      const notice = buildBatchSchemaRefreshErrorNotice(mode, error);
      notify(notice.text, notice.color);
    }
  }

  const confirmUpdateAllDialog = ref(false);
  const deleteDialogVisible = ref(false);
  const itemToDelete = ref(null);
  const isBatchDelete = ref(false);
  const deleteConfirmMessage = ref('');

  function confirmDelete(item) {
    itemToDelete.value = item;
    deleteConfirmMessage.value =
      '退役后将从日常列表和调度中移除，但采集统计、流水、日志和配置历史都会保留。确认继续吗？';
    isBatchDelete.value = false;
    deleteDialogVisible.value = true;
  }

  function confirmBatchDelete() {
    if (selected.value.length === 0) return;
    deleteConfirmMessage.value = `您确定要退役选中的 ${selected.value.length} 项吗？历史统计和日志会保留。`;
    isBatchDelete.value = true;
    deleteDialogVisible.value = true;
  }

  function deleteItem() {
    if (itemToDelete.value) {
      const id = itemToDelete.value.id;
      tableService
        .delete(id)
        .then(() => {
          const index = table.value.findIndex(i => i.id === id);
          if (index > -1) {
            table.value.splice(index, 1);
          }
          notify('采集表已退役，历史数据已保留', 'success');
          deleteDialogVisible.value = false;
          itemToDelete.value = null;
        })
        .catch(error => {
          notify(`退役失败: ${error}`, 'error');
          deleteDialogVisible.value = false;
        });
    }
  }

  function batchDeleteItems() {
    if (selected.value.length === 0) return;
    const tids = [...selected.value];
    Promise.all(tids.map(tid => tableService.delete(tid)))
      .then(() => {
        notify('采集表已批量退役，历史数据已保留', 'success');
        deleteDialogVisible.value = false;
        selected.value = [];
        _searchCore();
      })
      .catch(error => {
        notify(`批量退役时发生错误: ${error}`, 'error');
        deleteDialogVisible.value = false;
        _searchCore();
      });
  }

  async function restoreItem(item: any) {
    try {
      await tableService.restore(item.id);
      notify('采集表已恢复，可继续调度和编辑', 'success');
      _searchCore();
    } catch (error) {
      notify(`恢复失败: ${error}`, 'error');
    }
  }

  function confirmKill(item: any) {
    killConfirm.value = {
      open: true,
      message: `将中止「${item.sourceDb ? item.sourceDb + '.' : ''}${
        item.sourceTable || item.id
      }」正在运行的采集任务，已写入的数据会保留。`,
      itemId: item.id,
    };
  }

  const killConfirm = ref<{ open: boolean; message: string; itemId: number | null }>({
    open: false,
    message: '',
    itemId: null,
  });

  function runKill() {
    const id = killConfirm.value.itemId;
    killConfirm.value.open = false;
    if (id == null) return;
    const target = table.value.find(t => t.id === id);
    if (target) killTask(target);
  }

  async function killTask(item: any) {
    try {
      const res = await taskService.killTask(item.id);
      if (res && (res as any).success) {
        notify(`已发送中止请求：${item.id}`, 'primary');
        const idx = table.value.findIndex(t => t.id === item.id);
        if (idx > -1) table.value[idx].status = 'W';
      } else {
        notify(`中止请求失败：${(res as any)?.message || '未知错误'}`, 'error');
      }
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      notify('中止任务失败: ' + msg, 'error');
    }
  }
</script>

<style scoped>
  .table-page {
    min-width: 0;
  }

  .ds-filters {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 10px;
  }

  .ds-filters__keyword {
    flex: 1 1 420px;
    min-width: 260px;
    max-width: 840px;
  }

  .ds-filters__status {
    flex: 0 0 148px;
    justify-content: flex-start;
    padding-inline: 10px;
    font-size: 13px;
    font-weight: 500;
    text-transform: none;
  }

  .ds-filters__status :deep(.v-btn__content) {
    flex: 1 1 auto;
    min-width: 0;
    justify-content: flex-start;
  }

  .ds-filters__status--active {
    border-color: rgba(var(--v-theme-primary), 0.5);
    color: rgb(var(--v-theme-primary));
  }

  .ds-filters__status-label {
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    text-align: start;
    font-variant-numeric: tabular-nums;
  }

  .ds-status-menu {
    min-width: 200px;
  }

  .ds-nowrap {
    white-space: nowrap;
  }

  .ds-target-line {
    display: flex;
    align-items: center;
    gap: 6px;
    min-width: 0;
  }

  /* Source grouping: one neutral separator per source block, so no per-source palette. */
  .source-group-start td {
    border-top: 1px solid rgba(var(--v-theme-on-surface), 0.24);
  }

  .ds-cell-meta--group {
    color: rgb(var(--v-theme-on-surface));
    font-weight: 600;
  }

  /* Why: fixed layout keeps the short columns at their known sizes and lets the
     name columns share the rest; auto layout sized columns by the longest name */
  .table-card :deep(table) {
    table-layout: fixed;
    min-width: 1160px;
  }

  .ds-filters__source {
    flex: 0 1 220px;
    min-width: 180px;
  }

  .ds-filters__scope {
    flex: 0 0 132px;
  }

  .filter-actions {
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
    margin-left: auto;
  }

  .ds-bulk-bar {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 10px 16px;
    margin-top: 12px;
    padding: 8px 12px;
    border: 1px solid rgba(var(--v-theme-primary), 0.24);
    border-radius: 10px;
    background: rgba(var(--v-theme-primary), 0.06);
  }

  .ds-bulk-bar__count {
    color: rgb(var(--v-theme-primary));
    font-size: 13px;
    font-weight: 600;
  }

  .ds-bulk-bar__actions {
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
    margin-left: auto;
  }

  .table-display-menu {
    min-width: 232px;
  }

  .action-menu-list :deep(.danger-item) {
    color: rgb(var(--v-theme-error));
  }

  @media (max-width: 700px) {
    .ds-filters__keyword,
    .ds-filters__status,
    .ds-filters__source,
    .ds-filters__scope {
      flex: 1 1 100%;
      min-width: 0;
      max-width: none;
    }

    .filter-actions,
    .ds-bulk-bar__actions {
      margin-left: 0;
    }
  }
</style>
<route lang="json">
{
  "meta": {
    "title": "采集表管理",
    "icon": "mdi-table",
    "requiresAuth": true,
    "navGroup": "collectConfig",
    "navOrder": 30
  }
}
</route>
