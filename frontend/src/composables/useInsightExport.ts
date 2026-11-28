import { ref, type Ref } from 'vue';
import { monitorService } from '@/service/monitor-service';
import type { InsightItem, InsightParams, InsightResponse } from '@/service/monitor-service';
import type { InsightTabKey } from '@/components/insight/insight-panels';
import {
  formatTargetTable,
  formatWindow,
  severityLabel,
  typeLabel,
} from '@/components/insight/insight-panels';
import { notify } from '@/stores/notifier';
import { buildCsv, downloadCsv } from '@/utils/csv';

/**
 * CSV export for the insight report. The current page is already in memory; "all" walks
 * the active filter in 200-row pages so the export is not limited to the visible slice.
 */
export function useInsightExport(options: {
  items: Ref<InsightItem[]>;
  total: Ref<number>;
  activeType: Ref<InsightTabKey>;
  data: Ref<InsightResponse | null>;
  currentParams: () => InsightParams;
}) {
  const exporting = ref(false);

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
      options.items.value,
      `insight-${options.activeType.value}-${options.data.value?.bizDate || 'export'}`
    );
  }

  async function exportAll() {
    if (!options.total.value) return;
    exporting.value = true;
    try {
      const collected: InsightItem[] = [];
      const size = 200;
      for (let pageNumber = 0; pageNumber < 50; pageNumber++) {
        const response = await monitorService.insightReport({
          ...options.currentParams(),
          page: pageNumber,
          pageSize: size,
        });
        collected.push(...response.items);
        if (collected.length >= response.total || response.items.length === 0) break;
      }
      downloadInsightRows(
        collected,
        `insight-all-${options.activeType.value}-${options.data.value?.bizDate || 'export'}`
      );
      notify(`已导出 ${collected.length} 条`, 'success');
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      notify(`导出失败：${message}`, 'error');
    } finally {
      exporting.value = false;
    }
  }

  return { exporting, exportCurrentPage, exportAll };
}
