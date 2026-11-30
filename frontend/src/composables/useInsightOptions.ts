import { ref } from 'vue';
import sourceService from '@/service/source-service';
import targetService from '@/service/target-service';
import { notify } from '@/stores/notifier';

/**
 * Filter option lists for the insight page. Sources drive calendars and db types, so one load
 * keeps the three selects consistent instead of fetching each independently.
 */
export function useInsightOptions() {
  const sourceOptions = ref<{ value: number; label: string }[]>([]);
  const targetOptions = ref<{ value: number; label: string }[]>([]);
  const calendarOptions = ref<{ value: string; label: string }[]>([]);
  const dbTypeOptions = ref<{ value: string; label: string }[]>([]);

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

  return {
    sourceOptions,
    targetOptions,
    calendarOptions,
    dbTypeOptions,
    loadOptions,
  };
}

function calendarLabel(value: string): string {
  if (value === 'NATURAL_DAY') return '自然日 NATURAL_DAY';
  if (value === 'WORK_DAY') return '工作日 WORK_DAY';
  if (value === 'TRADE_DAY') return '交易日 TRADE_DAY';
  return value;
}
