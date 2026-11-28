<template>
  <div class="insight-page page-shell">
    <PageHeader title="数据洞察" subtitle="按业务日期巡检采集完整性、空采、数据波动与耗时异常。">
      <v-chip size="small" variant="outlined" color="secondary">
        业务日期 {{ data?.bizDate || '-' }}
      </v-chip>
      <v-btn
        v-if="acks.length"
        variant="text"
        prepend-icon="mdi-bell-off-outline"
        @click="acksOpen = true"
      >
        已忽略 {{ acks.length }}
      </v-btn>
      <v-btn variant="text" prepend-icon="mdi-help-circle-outline" @click="explainOpen = true">
        口径说明
      </v-btn>
    </PageHeader>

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
            @update:model-value="search"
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
            @update:model-value="search"
          />
          <v-text-field
            v-model="filters.targetDb"
            class="insight-filter"
            label="目标库"
            density="compact"
            variant="outlined"
            hide-details
            clearable
            @keyup.enter="search"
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
            @update:model-value="search"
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
            @update:model-value="search"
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
            @update:model-value="search"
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
            @keyup.enter="search"
          />
          <div class="insight-filter-actions">
            <v-btn color="primary" variant="flat" :loading="loading" @click="search">
              查询
            </v-btn>
            <v-btn variant="text" :disabled="loading" @click="resetFilters">重置</v-btn>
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
            @keyup.enter="applyAdvanced"
          />
          <span class="insight-window-text">
            {{ data ? `${data.fromDate} ~ ${data.toDate}` : '按业务日期计算窗口' }}
          </span>
          <v-btn
            variant="text"
            size="small"
            :append-icon="advancedOpen ? 'mdi-chevron-up' : 'mdi-chevron-down'"
            @click="advancedOpen = !advancedOpen"
          >
            高级
          </v-btn>
        </div>

        <v-expand-transition>
          <div v-if="advancedOpen" class="insight-advanced">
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
            <v-btn variant="flat" color="primary" @click="applyAdvanced">应用</v-btn>
          </div>
        </v-expand-transition>

        <div v-if="chips.length" class="insight-chips">
          <v-chip
            v-for="chip in chips"
            :key="chip.key"
            size="small"
            variant="tonal"
            closable
            @click:close="clearChip(chip.key)"
          >
            <span class="text-medium-emphasis">{{ chip.label }}：</span>{{ chip.text }}
          </v-chip>
        </div>
      </v-card-text>
    </v-card>

    <v-alert v-if="error" type="error" variant="tonal" class="mb-3">
      <div class="insight-error">
        <span>{{ error }}</span>
        <v-btn size="small" variant="text" @click="fetchData(false, true)">重试</v-btn>
      </div>
    </v-alert>

    <div class="insight-kpis">
      <div class="insight-kpi">
        <span class="insight-kpi__label">监控表</span>
        <strong>{{ data?.summary.monitoredTables ?? '-' }}</strong>
        <span class="insight-kpi__hint">有效表（源启用、未停采、未退役）</span>
      </div>
      <div class="insight-kpi">
        <span class="insight-kpi__label">窗口内有记录</span>
        <strong>{{ data?.summary.tablesWithStats ?? '-' }}</strong>
        <span class="insight-kpi__hint">{{ statsCoverage }}</span>
      </div>
      <div class="insight-kpi insight-kpi--alert">
        <span class="insight-kpi__label">异常表</span>
        <strong>{{ data?.summary.anomalyTables ?? '-' }}</strong>
        <span class="insight-kpi__hint">{{ anomalyRate }}</span>
      </div>
      <div class="insight-kpi insight-kpi--warn">
        <span class="insight-kpi__label">缺采表</span>
        <strong>{{ data?.summary.byType.missingCollect ?? '-' }}</strong>
        <span class="insight-kpi__hint">窗口内存在应采未采日期</span>
      </div>
    </div>

    <v-expansion-panels v-if="sourceSummary.length" class="source-rank mb-3" variant="accordion">
      <v-expansion-panel eager>
        <v-expansion-panel-title>
          <span class="source-rank__title">按采集源健康度</span>
          <span class="source-rank__hint">
            {{ sourceSummary.length }} 个源 · 按异常率排序 · 点击源名筛选
          </span>
        </v-expansion-panel-title>
        <v-expansion-panel-text>
          <v-data-table
            :items="sourceSummary"
            :headers="sourceHeaders"
            density="compact"
            :items-per-page="10"
            :items-per-page-options="[10, 20, 50]"
            item-value="sid"
            class="source-rank__table"
          >
            <template #item.sourceName="{ item }">
              <v-btn
                variant="text"
                size="small"
                color="primary"
                class="source-rank__link"
                @click="filterBySource(item.sid)"
              >
                {{ item.sourceName }}
              </v-btn>
            </template>
            <template #item.anomalyRate="{ item }">
              <div class="source-rate">
                <v-progress-linear
                  :model-value="Math.min(100, item.anomalyRate)"
                  :color="rateColor(item.anomalyRate)"
                  height="6"
                  rounded
                />
                <span>{{ item.anomalyRate }}%</span>
              </div>
            </template>
            <template #item.missing="{ item }">
              {{ sourceTypeCount(item, 'missingCollect') }}
            </template>
            <template #item.empty="{ item }">
              {{ sourceTypeCount(item, 'emptyCollect') }}
            </template>
            <template #item.noChange="{ item }">
              {{ sourceTypeCount(item, 'noChange') }}
            </template>
            <template #item.timeChange="{ item }">
              {{ sourceTypeCount(item, 'timeChange') }}
            </template>
            <template #item.reconcile="{ item }">
              {{ sourceTypeCount(item, 'reconcileFail') }}
            </template>
          </v-data-table>
        </v-expansion-panel-text>
      </v-expansion-panel>
    </v-expansion-panels>

    <v-card flat class="ds-card segment-card">
      <v-card-text class="segment-card-body">
        <v-btn-toggle
          :model-value="activeType"
          mandatory
          divided
          class="segment-toggle"
          color="primary"
          @update:model-value="setTab"
        >
          <v-btn v-for="tab in INSIGHT_TABS" :key="tab.key" :value="tab.key">
            {{ tab.label }}
            <span class="segment-count">{{ tabCount(tab.key) }}</span>
          </v-btn>
        </v-btn-toggle>
      </v-card-text>
    </v-card>

    <v-alert
      v-if="lastStoppedTids.length"
      type="success"
      variant="tonal"
      closable
      class="mb-3"
      @click:close="lastStoppedTids = []"
    >
      <div class="insight-stop-alert">
        <span>
          已停采 {{ lastStoppedTids.length }} 张表，后续自动调度将跳过。
          <router-link to="/table?status=X" class="insight-link">查看已停采表</router-link>
        </span>
        <v-btn
          v-if="lastStop"
          size="small"
          variant="flat"
          color="success"
          :loading="undoing"
          @click="undoStop"
        >
          撤销停采
        </v-btn>
      </div>
    </v-alert>

    <div v-if="selected.length" class="insight-bulk-bar">
      <span class="insight-bulk-bar__count">已选本页 {{ selected.length }} 张表</span>
      <div class="insight-bulk-bar__actions">
        <v-btn color="error" variant="flat" prepend-icon="mdi-stop-circle-outline" @click="openBulkStop()">
          批量停采
        </v-btn>
        <v-btn variant="text" @click="selected = []">清空选择</v-btn>
      </div>
    </div>

    <AppDataTable
      v-model="selected"
      v-model:page="page"
      v-model:items-per-page="pageSize"
      v-model:sort-by="sortBy"
      mode="server"
      :headers="headers"
      :items="items"
      :total="total"
      :loading="loading"
      :selectable="canSelect"
      :items-per-page-options="[10, 20, 50, 100]"
      item-value="tid"
      scrollable
      sticky-first-column
      :empty-title="emptyTitle"
      :empty-description="emptyDescription"
      @update:options="handleOptions"
    >
      <template #header>
        <div class="insight-table-header">
          <span class="insight-table-header__text">
            {{ activeTabLabel }} · {{ total }} 张
            <span class="text-medium-emphasis">（本页仅支持批量操作）</span>
          </span>
          <v-btn
            size="small"
            variant="outlined"
            color="secondary"
            prepend-icon="mdi-download"
            :disabled="!items.length"
            @click="exportCurrentPage"
          >
            导出本页
          </v-btn>
          <v-btn
            size="small"
            variant="outlined"
            color="secondary"
            prepend-icon="mdi-download-multiple"
            :loading="exporting"
            :disabled="!total"
            @click="exportAll"
          >
            导出全部
          </v-btn>
        </div>
      </template>

      <template #item.sourceTable="{ item }">
        <div class="ds-cell-stack">
          <span class="insight-cell-title">{{ item.sourceTable }}</span>
          <span class="insight-cell-sub">{{ item.sourceDb }}</span>
        </div>
      </template>

      <template #item.sourceName="{ item }">
        <span class="insight-cell-title">{{ item.sourceName || '-' }}</span>
      </template>

      <template #item.target="{ item }">
        <div class="ds-cell-stack">
          <span class="insight-cell-title">{{ formatTargetTable(item) }}</span>
          <span class="insight-cell-sub">{{ item.targetName || '未指定目标端' }}</span>
        </div>
      </template>

      <template #item.types="{ item }">
        <div class="insight-type-cell">
          <v-chip
            v-for="type in item.types"
            :key="type"
            size="x-small"
            variant="tonal"
            :color="TYPE_META[type]?.color || 'grey'"
          >
            {{ typeLabel(type) }}
          </v-chip>
          <v-chip size="x-small" variant="flat" :color="severityColor(item.severity)">
            {{ severityLabel(item.severity) }}
          </v-chip>
        </div>
      </template>

      <template #item.trend="{ item }">
        <InsightSparkline
          :values="trendValues(item)"
          :color="
            activeType === 'timeChange'
              ? 'rgb(var(--v-theme-indigo))'
              : 'rgb(var(--v-theme-primary))'
          "
          :label="trendLabel(item)"
        />
      </template>

      <template #item.reconcileMessage="{ item }">
        <span class="insight-cell-sub insight-message" :title="item.reconcileMessage || ''">
          {{ item.reconcileMessage || '-' }}
        </span>
      </template>

      <template #item.staticDays="{ item }">
        <span :class="{ 'insight-static--risk': (item.staticDays ?? 0) >= 30 }">
          {{ formatStaticDays(item.staticDays) }}
        </span>
      </template>

      <template #item.changeRatePct="{ item }">
        {{ formatPercent(item.changeRatePct) }}
      </template>

      <template #item.timeChangeRatePct="{ item }">
        {{ formatPercent(item.timeChangeRatePct) }}
      </template>

      <template #item.window="{ item }">
        <span class="insight-cell-sub insight-window-cell">{{ formatWindow(item) }}</span>
      </template>

      <template #item.missingDates="{ item }">
        <div class="insight-missing-cell">
          <span class="insight-cell-sub">{{ compactMissingDates(item) }}</span>
          <v-btn
            size="x-small"
            variant="text"
            color="primary"
            :disabled="!hasMissingDates(item)"
            @click="openMissingDates(item)"
          >
            明细
          </v-btn>
        </div>
      </template>

      <template #item.actions="{ item }">
        <div class="insight-row-actions">
          <router-link class="insight-link" :to="`/table/detail/${item.tid}`">详情</router-link>
          <v-btn
            v-if="canOperate(item)"
            size="x-small"
            variant="text"
            color="secondary"
            @click="openAck(item)"
          >
            忽略
          </v-btn>
          <v-btn
            v-if="canStop(item)"
            size="x-small"
            variant="text"
            color="error"
            @click="openBulkStop([item])"
          >
            停采
          </v-btn>
        </div>
      </template>
    </AppDataTable>

    <InsightBulkStopDialog
      v-model="bulkOpen"
      :items="bulkItems"
      @stopped="onStopped"
    />
    <MissingDatesDialog v-model="missingOpen" :item="missingItem" :dates="missingDates" />
    <InsightAckDialog v-model="ackOpen" :item="ackItem" @acked="onAcked" />
    <InsightAcksDialog v-model="acksOpen" @changed="onAcksChanged" />

    <v-dialog v-model="explainOpen" max-width="720">
      <v-card>
        <v-card-title class="font-weight-medium">数据洞察口径说明</v-card-title>
        <v-card-text class="insight-explain">
          <p>
            <strong>时间窗口</strong>：所有面板统一以业务日期为准，默认取业务日期往前 15 天；
            自定义区间同样按业务日期。页面顶部显示本次窗口的起止日期。
          </p>
          <p>
            <strong>有效表</strong>：采集源启用、表未停采（status ≠ X）、未退役。停采/退役/源停用的表不参与判定；
            停采后可从采集表列表的「已停采」范围恢复。
          </p>
          <p>
            <strong>每日口径</strong>：同一天多次执行只取最新一条统计记录；参与判定的最少天数默认 2 天。
          </p>
          <p>
            <strong>无变化</strong>：窗口内每日记录数的最大值等于最小值且大于 0。静态天数从最近一次记录数变化算出，
            回看 180 天；超过回看范围时按创建日期计算。「无变化天数」筛选只影响本类异常。
          </p>
          <p>
            <strong>低/高变化</strong>：变化率 =（窗口内最大记录数 − 最小记录数）÷ 最小记录数。低变化为大于 0 且低于阈值，
            高变化为高于阈值；本页展示的是窗口极差，不是相邻日环比。
          </p>
          <p>
            <strong>空采</strong>：窗口内至少有一天记录数为 0；「空采天数」是该窗口内 0 行日的数量。
            全部为 0 与间歇性 0 行都会计入，且与「无变化」互斥。
          </p>
          <p>
            <strong>缺采</strong>：按采集源所属日历推导应采日期（自然日 / 工作日 / 交易日）；应采日期从表创建日期起算，
            窗口内没有统计记录即为缺失。实采天数 = 应采天数 − 缺失天数。已判缺采的表只计缺采，
            不会在其他异常中重复出现——趋势类判断只看了它实际采到的日期，容易把"停止产出"误判成"无变化"。
          </p>
          <p>
            <strong>停采</strong>：仅停止后续自动调度，定义与历史数据保留；批量停采会跳过无采集源操作权限、
            正在采集或等待调度的表，停采后可立即撤销。
          </p>
          <p>
            <strong>忽略</strong>：只隐藏指定异常类型的提醒，不改变采集；到期后自动恢复提醒。
            维表长期稳定、上游月底才更新等已知情况适合忽略；源端数据不再需要采集时用停采。
          </p>
          <p>
            <strong>对账失败</strong>：窗口内最近一次对账结果为 FAIL 的表。失败天数按业务日期去重，
            最大差异取错误行数；它与缺采可以同时出现，因为对账断言的是读取与写入是否一致。
          </p>
          <p>
            <strong>趋势</strong>：窗口内每日记录数（耗时异常面板显示耗时）；断开的线段表示当天没有统计记录。
          </p>
        </v-card-text>
        <v-card-actions>
          <v-spacer />
          <v-btn variant="text" @click="explainOpen = false">关闭</v-btn>
        </v-card-actions>
      </v-card>
    </v-dialog>
  </div>
</template>

<script setup lang="ts">
  import { computed, onMounted, ref, watch } from 'vue';
  import { useRoute, useRouter } from 'vue-router';
  import { monitorService } from '@/service/monitor-service';
  import type {
    InsightAckItem,
    InsightItem,
    InsightParams,
    InsightResponse,
    InsightSourceSummary,
    InsightType,
  } from '@/service/monitor-service';
  import sourceService from '@/service/source-service';
  import targetService from '@/service/target-service';
  import tableService from '@/service/table-service';
  import PageHeader from '@/components/PageHeader.vue';
  import AppDataTable from '@/components/common/AppDataTable.vue';
  import InsightBulkStopDialog from '@/components/insight/InsightBulkStopDialog.vue';
  import InsightAckDialog from '@/components/insight/InsightAckDialog.vue';
  import InsightAcksDialog from '@/components/insight/InsightAcksDialog.vue';
  import InsightSparkline from '@/components/insight/InsightSparkline.vue';
  import MissingDatesDialog from '@/components/insight/MissingDatesDialog.vue';
  import {
    INSIGHT_TABS,
    TYPE_META,
    buildInsightHeaders,
    compactMissingDates,
    formatPercent,
    formatStaticDays,
    formatTargetTable,
    formatWindow,
    hasMissingDates,
    severityColor,
    severityLabel,
    typeLabel,
  } from '@/components/insight/insight-panels';
  import type { InsightTabKey } from '@/components/insight/insight-panels';
  import {
    clearInsightChip,
    defaultInsightFilters,
    insightFilterChips,
    insightFiltersToQuery,
    queryToInsightFilters,
    type InsightFilters,
  } from '@/components/insight/insight-query';
  import { useAuthStore } from '@/stores/auth';
  import { notify } from '@/stores/notifier';
  import { buildCsv, downloadCsv } from '@/utils/csv';

  const route = useRoute();
  const router = useRouter();
  const authStore = useAuthStore();

  const filters = ref<InsightFilters>(defaultInsightFilters());
  const activeType = ref<InsightTabKey>('all');
  const page = ref(1);
  const pageSize = ref(20);
  const sortBy = ref<{ key: string; order: 'asc' | 'desc' }[]>([
    { key: 'severity', order: 'desc' },
  ]);

  const data = ref<InsightResponse | null>(null);
  const items = ref<InsightItem[]>([]);
  const total = ref(0);
  const loading = ref(false);
  const error = ref('');
  const selected = ref<number[]>([]);
  const lastRequested = ref('');
  const advancedOpen = ref(false);
  const explainOpen = ref(false);
  const lastStoppedTids = ref<number[]>([]);
  const lastStop = ref<{ statuses: Record<number, string> } | null>(null);
  const acks = ref<InsightAckItem[]>([]);
  const acksOpen = ref(false);
  const ackOpen = ref(false);
  const ackItem = ref<InsightItem | null>(null);

  const sourceOptions = ref<{ value: number; label: string }[]>([]);
  const targetOptions = ref<{ value: number; label: string }[]>([]);
  const calendarOptions = ref<{ value: string; label: string }[]>([]);
  const dbTypeOptions = ref<{ value: string; label: string }[]>([]);

  const staticDayOptions = [
    { value: 0, label: '全部' },
    { value: 7, label: '≥ 7 天' },
    { value: 15, label: '≥ 15 天' },
    { value: 30, label: '≥ 30 天' },
    { value: 90, label: '≥ 90 天' },
  ];

  const canSelect = computed(() => authStore.canWrite || authStore.hasOperateSources);
  const headers = computed(() => buildInsightHeaders(activeType.value));
  const activeTabLabel = computed(
    () => INSIGHT_TABS.find(tab => tab.key === activeType.value)?.label ?? '异常'
  );

  const windowPreset = computed(() => {
    if (filters.value.from && filters.value.to) return 'custom';
    return String(filters.value.days);
  });

  const lookups = computed(() => ({
    sourceNames: new Map(sourceOptions.value.map(item => [item.value, item.label])),
    targetNames: new Map(targetOptions.value.map(item => [item.value, item.label])),
  }));
  const chips = computed(() => insightFilterChips(filters.value, lookups.value));

  const statsCoverage = computed(() => {
    const summary = data.value?.summary;
    if (!summary || !summary.monitoredTables) return '覆盖率 -';
    return `覆盖率 ${((summary.tablesWithStats / summary.monitoredTables) * 100).toFixed(1)}%`;
  });
  const anomalyRate = computed(() => {
    const summary = data.value?.summary;
    if (!summary || !summary.monitoredTables) return '占监控表 -';
    return `占监控表 ${((summary.anomalyTables / summary.monitoredTables) * 100).toFixed(1)}%`;
  });

  const sourceSummary = computed<InsightSourceSummary[]>(() => data.value?.summary.bySource ?? []);
  const sourceHeaders = [
    { title: '采集源', key: 'sourceName', align: 'start' as const },
    { title: '监控表', key: 'monitoredTables', align: 'end' as const, width: 90 },
    { title: '异常表', key: 'anomalyTables', align: 'end' as const, width: 90 },
    { title: '异常率', key: 'anomalyRate', align: 'end' as const, width: 150 },
    { title: '缺采', key: 'missing', align: 'end' as const, width: 70 },
    { title: '空采', key: 'empty', align: 'end' as const, width: 70 },
    { title: '无变化', key: 'noChange', align: 'end' as const, width: 100 },
    { title: '耗时', key: 'timeChange', align: 'end' as const, width: 80 },
    { title: '对账', key: 'reconcile', align: 'end' as const, width: 70 },
  ];

  function sourceTypeCount(item: InsightSourceSummary, type: InsightType): number {
    return item.byType?.[type] ?? 0;
  }

  function rateColor(rate: number): string {
    if (rate >= 50) return 'error';
    if (rate >= 20) return 'warning';
    return 'success';
  }

  function filterBySource(sid: number) {
    filters.value.sourceIds = [sid];
    page.value = 1;
    selected.value = [];
    search();
  }

  function tabCount(key: InsightTabKey): number {
    const summary = data.value?.summary;
    if (!summary) return 0;
    return key === 'all' ? summary.anomalyTables : (summary.byType[key as InsightType] ?? 0);
  }

  const emptyTitle = computed(() => {
    if (error.value) return '加载失败';
    if (activeType.value === 'all') return '当前筛选下没有异常表';
    return `当前筛选下没有${activeTabLabel.value}异常`;
  });
  const emptyDescription = computed(() =>
    error.value
      ? '请稍后重试，或调整筛选条件。'
      : '这是一个好信号；可以放宽筛选条件查看其他范围。'
  );

  function firstText(value: unknown): string {
    if (typeof value === 'string') return value;
    if (Array.isArray(value) && typeof value[0] === 'string') return value[0];
    return '';
  }

  function normalizeTab(value: unknown): InsightTabKey {
    const raw = firstText(value);
    return INSIGHT_TABS.some(tab => tab.key === raw) ? (raw as InsightTabKey) : 'all';
  }

  function normalizeSort(value: unknown): { key: string; order: 'asc' | 'desc' }[] {
    const list = Array.isArray(value) ? value : value ? [value] : [];
    const first = list[0] as { key?: string; order?: string } | undefined;
    if (!first?.key) return [{ key: 'severity', order: 'desc' }];
    return [{ key: String(first.key), order: first.order === 'asc' ? 'asc' : 'desc' }];
  }

  function signatureOf(
    queryFilters: InsightFilters,
    type: InsightTabKey,
    pageNumber: number,
    size: number,
    sort: { key: string; order: string }[]
  ): string {
    const query = insightFiltersToQuery(queryFilters);
    const sortEntry = sort[0] ?? { key: 'severity', order: 'desc' };
    if (type !== 'all') query.type = type;
    if (pageNumber !== 1) query.page = String(pageNumber);
    if (size !== 20) query.size = String(size);
    if (sortEntry.key !== 'severity' || sortEntry.order !== 'desc') {
      query.sort = sortEntry.key;
      query.dir = sortEntry.order;
    }
    return JSON.stringify(
      Object.keys(query)
        .sort()
        .map(key => [key, query[key]])
    );
  }

  function readFromRoute() {
    Object.assign(filters.value, queryToInsightFilters(route.query));
    activeType.value = normalizeTab(route.query.type);
    const requestedPage = Number(firstText(route.query.page));
    page.value = Number.isFinite(requestedPage) && requestedPage > 0 ? requestedPage : 1;
    const requestedSize = Number(firstText(route.query.size));
    pageSize.value = [10, 20, 50, 100].includes(requestedSize) ? requestedSize : 20;
    sortBy.value = normalizeSort(
      firstText(route.query.sort)
        ? { key: firstText(route.query.sort), order: firstText(route.query.dir) || 'desc' }
        : { key: 'severity', order: 'desc' }
    );
  }

  function safeNumber(value: unknown, fallback: number, min: number, max: number): number {
    const parsed = Number(value);
    if (!Number.isFinite(parsed)) return fallback;
    return Math.min(max, Math.max(min, parsed));
  }

  function currentParams(): InsightParams {
    const params: InsightParams = {
      days: safeNumber(filters.value.days, 15, 1, 365),
      sourceIds: filters.value.sourceIds.join(','),
      targetIds: filters.value.targetIds.join(','),
      targetDb: filters.value.targetDb.trim(),
      calendars: filters.value.calendars.join(','),
      dbTypes: filters.value.dbTypes.join(','),
      keyword: filters.value.keyword.trim(),
      types: activeType.value === 'all' ? '' : activeType.value,
      lowRate: safeNumber(filters.value.lowRate, 2, 0, 100000),
      highRate: safeNumber(filters.value.highRate, 40, 0, 100000),
      timeRate: safeNumber(filters.value.timeRate, 40, 0, 100000),
      minDays: safeNumber(filters.value.minDays, 2, 1, 365),
      minStaticDays: safeNumber(filters.value.minStaticDays, 0, 0, 3650),
      page: page.value - 1,
      pageSize: pageSize.value,
      sortBy: sortBy.value[0]?.key || 'severity',
      sortDir: sortBy.value[0]?.order || 'desc',
    };
    if (filters.value.from && filters.value.to) {
      params.from = filters.value.from;
      params.to = filters.value.to;
    }
    return params;
  }

  function writeQuery(push: boolean) {
    const sortEntry = sortBy.value[0] ?? { key: 'severity', order: 'desc' };
    const query: Record<string, string> = { ...insightFiltersToQuery(filters.value) };
    if (activeType.value !== 'all') query.type = activeType.value;
    if (page.value !== 1) query.page = String(page.value);
    if (pageSize.value !== 20) query.size = String(pageSize.value);
    if (sortEntry.key !== 'severity' || sortEntry.order !== 'desc') {
      query.sort = sortEntry.key;
      query.dir = sortEntry.order;
    }
    const current = route.query;
    const currentSignature = JSON.stringify(
      Object.keys(current)
        .sort()
        .map(key => [key, firstText(current[key])])
    );
    const nextSignature = JSON.stringify(
      Object.keys(query)
        .sort()
        .map(key => [key, query[key]])
    );
    if (currentSignature === nextSignature) return;
    const navigate = push ? router.push : router.replace;
    navigate({ query }).catch(() => undefined);
  }

  async function fetchData(pushHistory: boolean, force = false) {
    const params = currentParams();
    const key = JSON.stringify(params);
    if (!force && key === lastRequested.value) return;
    lastRequested.value = key;
    loading.value = true;
    error.value = '';
    try {
      const response = await monitorService.insightReport(params);
      data.value = response;
      items.value = response.items;
      total.value = response.total;
      if (response.items.length === 0 && response.total > 0 && page.value > 1) {
        page.value = 1;
        lastRequested.value = '';
        loading.value = false;
        await fetchData(pushHistory, true);
        return;
      }
      writeQuery(pushHistory);
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      error.value = `加载数据洞察失败：${message}`;
      lastRequested.value = '';
    } finally {
      loading.value = false;
    }
  }

  function search() {
    page.value = 1;
    selected.value = [];
    lastRequested.value = '';
    fetchData(true, true);
  }

  function setTab(value: unknown) {
    const next = normalizeTab(value);
    if (next === activeType.value) return;
    activeType.value = next;
    page.value = 1;
    selected.value = [];
    lastRequested.value = '';
    fetchData(true, true);
  }

  function setWindowPreset(value: unknown) {
    const preset = String(value ?? '');
    if (preset === 'custom') {
      advancedOpen.value = true;
      return;
    }
    const days = Number(preset);
    if (!Number.isFinite(days)) return;
    filters.value.from = '';
    filters.value.to = '';
    filters.value.days = days;
    search();
  }

  function applyAdvanced() {
    if (Boolean(filters.value.from) !== Boolean(filters.value.to)) {
      notify('自定义区间需要同时填写起止日期', 'warning');
      return;
    }
    if (filters.value.from && filters.value.from > filters.value.to) {
      notify('起始日期不能晚于结束日期', 'warning');
      return;
    }
    if (!(filters.value.from && filters.value.to)) {
      const days = Number(filters.value.days);
      if (!Number.isFinite(days) || days < 1 || days > 365) {
        notify('天数需在 1 到 365 之间', 'warning');
        return;
      }
      filters.value.days = Math.floor(days);
    }
    for (const key of ['lowRate', 'highRate', 'timeRate'] as const) {
      const value = Number(filters.value[key]);
      if (!Number.isFinite(value) || value < 0) {
        notify('阈值必须是不小于 0 的数字', 'warning');
        return;
      }
      filters.value[key] = value;
    }
    filters.value.minDays = Math.max(1, Math.floor(Number(filters.value.minDays) || 1));
    search();
  }

  function clearChip(key: string) {
    clearInsightChip(filters.value, key);
    search();
  }

  function resetFilters() {
    filters.value = defaultInsightFilters();
    activeType.value = 'all';
    page.value = 1;
    selected.value = [];
    lastRequested.value = '';
    advancedOpen.value = false;
    sortBy.value = [{ key: 'severity', order: 'desc' }];
    fetchData(true, true);
  }

  interface TableOptions {
    page: number;
    itemsPerPage: number;
    sortBy: unknown;
  }

  function handleOptions(options: TableOptions) {
    const nextSort = normalizeSort(options.sortBy);
    const changed =
      options.page !== page.value ||
      options.itemsPerPage !== pageSize.value ||
      JSON.stringify(nextSort) !== JSON.stringify(sortBy.value);
    page.value = options.page;
    pageSize.value = options.itemsPerPage;
    sortBy.value = nextSort;
    if (changed) {
      selected.value = [];
      lastRequested.value = '';
    }
    fetchData(changed);
  }

  function canOperate(item: InsightItem): boolean {
    return authStore.canWrite || authStore.canOperateSource(item.sid);
  }

  function canStop(item: InsightItem): boolean {
    return canOperate(item) && item.status !== 'R' && item.status !== 'W';
  }

  const bulkOpen = ref(false);
  const bulkItems = ref<InsightItem[]>([]);

  function openBulkStop(rows?: InsightItem[]) {
    const chosen = rows ?? items.value.filter(item => selected.value.includes(item.tid));
    if (!chosen.length) return;
    const allowed = chosen.filter(canOperate);
    if (!allowed.length) {
      notify('所选采集表都没有采集源操作权限', 'warning');
      return;
    }
    const stoppable = allowed.filter(canStop);
    if (!stoppable.length) {
      notify('所选表正在采集或等待调度，请等任务结束后再停采', 'warning');
      return;
    }
    if (stoppable.length < chosen.length) {
      notify(
        `已跳过 ${chosen.length - stoppable.length} 张无权限或正在运行的采集表`,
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
    selected.value = [];
    notify(`已停采 ${tids.length} 张表`, 'success');
    lastRequested.value = '';
    fetchData(false, true);
  }

  const undoing = ref(false);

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
      notify(`已撤销停采 ${entries.reduce((sum, [, tids]) => sum + tids.length, 0)} 张表`, 'success');
      lastStop.value = null;
      lastStoppedTids.value = [];
      lastRequested.value = '';
      fetchData(false, true);
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      notify(`撤销停采失败：${message}`, 'error');
    } finally {
      undoing.value = false;
    }
  }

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
    lastRequested.value = '';
    fetchData(false, true);
  }

  function onAcksChanged() {
    loadAcks();
    lastRequested.value = '';
    fetchData(false, true);
  }

  const missingOpen = ref(false);
  const missingItem = ref<InsightItem | null>(null);
  const missingDates = computed(() => missingItem.value?.missingDates ?? []);

  function openMissingDates(item: InsightItem) {
    missingItem.value = item;
    missingOpen.value = true;
  }

  function trendValues(item: InsightItem): Array<number | null> {
    if (!item.trend) return [];
    return activeType.value === 'timeChange' ? item.trend.secs : item.trend.recs;
  }

  function trendLabel(item: InsightItem): string {
    const values = trendValues(item);
    const last = [...values].reverse().find(value => value != null);
    const metric = activeType.value === 'timeChange' ? '耗时' : '记录数';
    return `${item.sourceTable} ${metric}趋势，最近 ${last ?? '无数据'}`;
  }

  function toExportRows(rows: InsightItem[]) {
    return rows.map(item => ({
      表ID: item.tid,
      采集源: item.sourceName,
      源库表: `${item.sourceDb}.${item.sourceTable}`,
      目标端: item.targetName || '',
      目标库表: formatTargetTable(item),
      异常类型: item.types.map(typeLabel).join('、'),
      严重度: severityLabel(item.severity),
      静态天数: item.staticDays ?? '',
      最近成功: item.lastSuccessBizDate ?? '',
      缺采天数: item.missingDays ?? '',
      变化率: item.changeRatePct ?? '',
      耗时变动率: item.timeChangeRatePct ?? '',
      对账失败天数: item.reconcileFailDays ?? '',
      对账最大差异: item.reconcileDiff ?? '',
      对账说明: item.reconcileMessage ?? '',
      窗口: formatWindow(item),
    }));
  }

  function downloadInsightRows(rows: InsightItem[], name: string) {
    if (!rows.length) return;
    const exported = toExportRows(rows);
    const csvHeaders = Object.keys(exported[0]).map(key => ({ title: key, key }));
    downloadCsv(name, buildCsv(csvHeaders, exported));
  }

  function exportCurrentPage() {
    downloadInsightRows(
      items.value,
      `insight-${activeType.value}-${data.value?.bizDate || 'export'}`
    );
  }

  const exporting = ref(false);

  async function exportAll() {
    if (!total.value) return;
    exporting.value = true;
    try {
      const collected: InsightItem[] = [];
      const size = 200;
      for (let pageNumber = 0; pageNumber < 50; pageNumber++) {
        const response = await monitorService.insightReport({
          ...currentParams(),
          page: pageNumber,
          pageSize: size,
        });
        collected.push(...response.items);
        if (collected.length >= response.total || response.items.length === 0) break;
      }
      downloadInsightRows(
        collected,
        `insight-all-${activeType.value}-${data.value?.bizDate || 'export'}`
      );
      notify(`已导出 ${collected.length} 条`, 'success');
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      notify(`导出失败：${message}`, 'error');
    } finally {
      exporting.value = false;
    }
  }

  async function loadOptions() {
    try {
      const [sources, targets] = await Promise.all([
        sourceService.list(),
        targetService.list(false),
      ]);
      sourceOptions.value = sources.map(source => ({
        value: source.id,
        label: `${source.name}${source.enabled === false ? '（已停用）' : ''}`,
      }));
      targetOptions.value = targets
        .filter(target => target.id != null)
        .map(target => ({
          value: target.id as number,
          label: `${target.name}${target.targetType ? ` · ${target.targetType}` : ''}`,
        }));
      const calendars = new Set<string>();
      const dbTypes = new Set<string>();
      for (const source of sources) {
        calendars.add(source.calendar || 'NATURAL_DAY');
        if (source.dbType) dbTypes.add(source.dbType);
      }
      calendarOptions.value = [...calendars].sort().map(value => ({
        value,
        label: calendarLabel(value),
      }));
      dbTypeOptions.value = [...dbTypes].sort().map(value => ({
        value,
        label: value.toUpperCase(),
      }));
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      notify(`加载筛选选项失败：${message}`, 'warning');
    }
  }

  function calendarLabel(value: string): string {
    if (value === 'NATURAL_DAY') return '自然日 NATURAL_DAY';
    if (value === 'WORK_DAY') return '工作日 WORK_DAY';
    if (value === 'TRADE_DAY') return '交易日 TRADE_DAY';
    return value;
  }

  // Browser back/forward rehydrates the whole view; compare canonical signatures so our own
  // replace() does not trigger a second fetch.
  watch(
    () => route.query,
    incoming => {
      const nextFilters = queryToInsightFilters(incoming);
      const nextType = normalizeTab(incoming.type);
      const requestedPage = Number(firstText(incoming.page));
      const nextPage = Number.isFinite(requestedPage) && requestedPage > 0 ? requestedPage : 1;
      const requestedSize = Number(firstText(incoming.size));
      const nextSize = [10, 20, 50, 100].includes(requestedSize) ? requestedSize : 20;
      const nextSort = normalizeSort(
        firstText(incoming.sort)
          ? { key: firstText(incoming.sort), order: firstText(incoming.dir) || 'desc' }
          : { key: 'severity', order: 'desc' }
      );
      const incomingSignature = signatureOf(nextFilters, nextType, nextPage, nextSize, nextSort);
      const currentSignature = signatureOf(
        filters.value,
        activeType.value,
        page.value,
        pageSize.value,
        sortBy.value
      );
      if (incomingSignature === currentSignature) return;
      Object.assign(filters.value, nextFilters);
      activeType.value = nextType;
      page.value = nextPage;
      pageSize.value = nextSize;
      sortBy.value = nextSort;
      selected.value = [];
      lastRequested.value = '';
      fetchData(false, true);
    },
    { deep: true }
  );

  readFromRoute();
  onMounted(() => {
    loadOptions();
    loadAcks();
    // The server table also emits update:options on mount; dedupe by params so the page
    // issues one report request, not two.
    fetchData(false, false);
  });
</script>

<route lang="json">
{
  "meta": {
    "title": "数据洞察",
    "icon": "mdi-chart-box-outline",
    "requiresAuth": true,
    "navGroup": "data",
    "navOrder": 10
  }
}
</route>

<style scoped>
  .insight-page {
    min-width: 0;
  }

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

  .insight-error {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 10px;
  }

  .insight-stop-alert {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 10px;
  }

  .source-rank__title {
    font-weight: 600;
  }

  .source-rank__hint {
    margin-left: 10px;
    font-size: 12px;
    color: var(--ds-text-2);
  }

  .source-rank__table {
    border: 1px solid var(--ds-border-subtle);
    border-radius: 10px;
    overflow: hidden;
  }

  .source-rank__table :deep(th) {
    white-space: nowrap;
  }

  .source-rank__link {
    justify-content: flex-start;
    padding-inline: 0;
    text-transform: none;
    letter-spacing: normal;
  }

  .source-rate {
    display: flex;
    align-items: center;
    gap: 8px;
    min-width: 110px;
  }

  .source-rate span {
    font-size: 12px;
    color: var(--ds-text-2);
    font-variant-numeric: tabular-nums;
  }

  .insight-kpis {
    display: grid;
    grid-template-columns: repeat(4, minmax(0, 1fr));
    gap: 12px;
    margin: 12px 0;
  }

  .insight-kpi {
    display: flex;
    flex-direction: column;
    gap: 4px;
    padding: 14px 16px;
    border: 1px solid var(--ds-border-subtle);
    border-radius: 12px;
    background: rgb(var(--v-theme-surface));
  }

  .insight-kpi--alert {
    border-color: rgba(var(--v-theme-error), 0.35);
  }

  .insight-kpi--warn {
    border-color: rgba(var(--v-theme-warning), 0.35);
  }

  .insight-kpi__label {
    font-size: 12px;
    color: var(--ds-text-2);
  }

  .insight-kpi strong {
    font-size: 24px;
    line-height: 1.2;
    font-variant-numeric: tabular-nums;
  }

  .insight-kpi__hint {
    font-size: 11px;
    color: var(--ds-text-3);
  }

  .segment-card-body {
    padding: 10px 12px;
  }

  .segment-toggle {
    width: 100%;
    justify-content: flex-start;
    flex-wrap: wrap;
    gap: 6px;
  }

  .segment-count {
    margin-left: 4px;
    opacity: 0.72;
    font-variant-numeric: tabular-nums;
  }

  .insight-bulk-bar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 10px;
    padding: 8px 12px;
    margin-bottom: 8px;
    border: 1px solid rgba(var(--v-theme-primary), 0.28);
    border-radius: 10px;
    background: rgba(var(--v-theme-primary), 0.06);
  }

  .insight-bulk-bar__count {
    font-size: 13px;
    font-weight: 600;
  }

  .insight-bulk-bar__actions {
    display: flex;
    align-items: center;
    gap: 8px;
  }

  .insight-page :deep(.v-data-table th) {
    white-space: nowrap;
  }

  .insight-table-header {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 10px;
    margin-bottom: 8px;
  }

  .insight-table-header__text {
    font-size: 13px;
    font-weight: 600;
  }

  .insight-cell-title {
    display: block;
    font-size: 13px;
    font-weight: 600;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .insight-cell-sub {
    display: block;
    font-size: 12px;
    color: var(--ds-text-3);
  }

  .insight-message {
    max-width: 320px;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .insight-window-cell {
    white-space: nowrap;
  }

  .insight-type-cell {
    display: flex;
    flex-wrap: wrap;
    gap: 4px;
  }

  .insight-static--risk {
    color: rgb(var(--v-theme-warning));
    font-weight: 600;
  }

  .insight-missing-cell {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 6px;
    min-width: 0;
  }

  .insight-row-actions {
    display: inline-flex;
    align-items: center;
    gap: 4px;
  }

  .insight-link {
    color: rgb(var(--v-theme-primary));
    text-decoration: none;
    font-size: 13px;
  }

  .insight-link:hover {
    text-decoration: underline;
  }

  .insight-explain p {
    margin: 0 0 10px;
    font-size: 13px;
    line-height: 1.7;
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

    .insight-kpis {
      grid-template-columns: repeat(2, minmax(0, 1fr));
    }
  }
</style>
