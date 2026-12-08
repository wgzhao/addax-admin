import { describe, expect, it } from 'vitest';
import {
  buildBatchSchemaRefreshErrorNotice,
  buildBatchSchemaRefreshNotice,
  buildSingleTableRefreshErrorNotice,
  buildSingleTableRefreshNotice,
  formatTableLabel,
} from '@/components/table/schema-refresh-notice';

describe('schema-refresh-notice', () => {
  describe('formatTableLabel', () => {
    it('joins sourceDb and sourceTable when both are present', () => {
      expect(formatTableLabel({ id: 10, sourceDb: 'ods', sourceTable: 'orders' })).toBe(
        'ods.orders'
      );
    });

    it('falls back to sourceTable or id when sourceDb is missing', () => {
      expect(formatTableLabel({ id: 10, sourceDb: '', sourceTable: 'orders' })).toBe('orders');
      expect(formatTableLabel({ id: 10, sourceDb: null, sourceTable: null })).toBe('10');
    });
  });

  describe('buildSingleTableRefreshNotice', () => {
    it('maps a successful TaskResultDto to a structured title/text notice without raw JSON', () => {
      const notice = buildSingleTableRefreshNotice('ods.orders', {
        success: true,
        message: 'Table resources refreshed successfully ',
        durationSeconds: 0,
      });
      expect(notice).toEqual({
        title: '表结构更新成功',
        text: 'ods.orders',
        color: 'success',
      });
    });

    it('appends duration when the backend reports positive durationSeconds', () => {
      const notice = buildSingleTableRefreshNotice('ods.orders', {
        success: true,
        message: 'Table resources refreshed successfully ',
        durationSeconds: 12,
      });
      expect(notice).toEqual({
        title: '表结构更新成功',
        text: 'ods.orders（耗时 12 秒）',
        color: 'success',
      });
    });

    it('maps a failed TaskResultDto to an error notice containing the table and backend reason', () => {
      const notice = buildSingleTableRefreshNotice('ods.orders', {
        success: false,
        message: '目标表契约校验失败: 缺少字段 amount',
        durationSeconds: 0,
      });
      expect(notice).toEqual({
        title: '表结构更新失败',
        text: 'ods.orders：目标表契约校验失败: 缺少字段 amount',
        color: 'error',
      });
    });

    it('handles failed TaskResultDto with blank message', () => {
      const notice = buildSingleTableRefreshNotice('ods.orders', {
        success: false,
        message: '   ',
        durationSeconds: 0,
      });
      expect(notice).toEqual({
        title: '表结构更新失败',
        text: 'ods.orders',
        color: 'error',
      });
    });
  });

  describe('buildSingleTableRefreshErrorNotice', () => {
    it('extracts Error.message without the "Error:" prefix', () => {
      const notice = buildSingleTableRefreshErrorNotice(
        'ods.orders',
        new Error('请求超时，请稍后重试')
      );
      expect(notice).toEqual({
        title: '表结构更新失败',
        text: 'ods.orders：请求超时，请稍后重试',
        color: 'error',
      });
    });

    it('falls back cleanly on empty or unknown errors', () => {
      const notice = buildSingleTableRefreshErrorNotice('ods.orders', null);
      expect(notice).toEqual({
        title: '表结构更新失败',
        text: 'ods.orders：未知错误',
        color: 'error',
      });
    });
  });

  describe('batch refresh notices', () => {
    it('uses mode-specific fallback text when 202 response body is empty', () => {
      expect(buildBatchSchemaRefreshNotice('need', '')).toEqual({
        text: '按需更新表结构任务已启动',
        color: 'success',
      });
      expect(buildBatchSchemaRefreshNotice('all', undefined)).toEqual({
        text: '强制更新全部表信息任务已启动',
        color: 'success',
      });
    });

    it('formats batch errors with mode-specific prefix', () => {
      expect(buildBatchSchemaRefreshErrorNotice('need', new Error('网络异常'))).toEqual({
        text: '表结构更新失败: 网络异常',
        color: 'error',
      });
      expect(buildBatchSchemaRefreshErrorNotice('all', new Error('无权限'))).toEqual({
        text: '强制更新失败: 无权限',
        color: 'error',
      });
    });
  });
});
