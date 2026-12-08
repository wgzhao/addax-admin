import type { TaskResultDto } from '@/types';

export interface RefreshNotice {
  text: string;
  color: 'success' | 'error';
}

export interface TableLabelSource {
  id?: number | string | null;
  sourceDb?: string | null;
  sourceTable?: string | null;
}

export function formatTableLabel(item: TableLabelSource): string {
  const sourceTable = item.sourceTable?.trim();
  const sourceDb = item.sourceDb?.trim();
  if (sourceDb && sourceTable) {
    return `${sourceDb}.${sourceTable}`;
  }
  if (sourceTable) {
    return sourceTable;
  }
  return item.id != null ? String(item.id) : '';
}

function extractErrorMessage(error: unknown): string {
  if (error instanceof Error && error.message.trim()) {
    return error.message.trim();
  }
  if (typeof error === 'string' && error.trim()) {
    return error.trim();
  }
  if (error && typeof error === 'object' && 'message' in error) {
    const raw = (error as { message?: unknown }).message;
    if (typeof raw === 'string' && raw.trim()) {
      return raw.trim();
    }
  }
  return '未知错误';
}

// The single-table refresh endpoint returns a TaskResultDto JSON object rather than a UI-ready
// Chinese message, so map it to a concise user-facing notice instead of rendering raw JSON.
export function buildSingleTableRefreshNotice(
  tableLabel: string,
  response: TaskResultDto | string | null | undefined
): RefreshNotice {
  const prefix = tableLabel ? `「${tableLabel}」` : '';

  if (response && typeof response === 'object' && 'success' in response) {
    if (response.success) {
      const duration =
        typeof response.durationSeconds === 'number' && response.durationSeconds > 0
          ? `（耗时 ${response.durationSeconds} 秒）`
          : '';
      return {
        text: `${prefix}表结构更新成功${duration}`,
        color: 'success',
      };
    }
    const detail = typeof response.message === 'string' ? response.message.trim() : '';
    return {
      text: detail ? `${prefix}表结构更新失败: ${detail}` : `${prefix}表结构更新失败`,
      color: 'error',
    };
  }

  return {
    text: `${prefix}表结构更新成功`,
    color: 'success',
  };
}

export function buildSingleTableRefreshErrorNotice(
  tableLabel: string,
  error: unknown
): RefreshNotice {
  const prefix = tableLabel ? `「${tableLabel}」` : '';
  return {
    text: `${prefix}表结构更新失败: ${extractErrorMessage(error)}`,
    color: 'error',
  };
}

export function buildBatchSchemaRefreshNotice(
  mode: 'need' | 'all',
  response: unknown
): RefreshNotice {
  const fallback = mode === 'all' ? '强制更新全部表信息任务已启动' : '按需更新表结构任务已启动';
  const text = typeof response === 'string' && response.trim() ? response.trim() : fallback;
  return { text, color: 'success' };
}

export function buildBatchSchemaRefreshErrorNotice(
  mode: 'need' | 'all',
  error: unknown
): RefreshNotice {
  const prefix = mode === 'all' ? '强制更新失败' : '表结构更新失败';
  return {
    text: `${prefix}: ${extractErrorMessage(error)}`,
    color: 'error',
  };
}
