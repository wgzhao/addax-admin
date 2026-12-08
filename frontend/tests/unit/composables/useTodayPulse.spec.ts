import { effectScope } from 'vue';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const fetchAccomplishList = vi.fn();
const getSettings = vi.fn();

vi.mock('@/service/monitor-service', () => ({
  monitorService: {
    fetchAccomplishList: (...args: unknown[]) => fetchAccomplishList(...args),
  },
}));

vi.mock('@/service/settings-service', () => ({
  default: {
    getSettings: (...args: unknown[]) => getSettings(...args),
  },
}));

const RUNNING_ROW = {
  sid: 1,
  sys_name: '核心库(CORE)',
  start_at: '09:00:00',
  total_cnt: 10,
  succ_cnt: 4,
  run_cnt: 2,
  fail_cnt: 0,
  no_run_cnt: 4,
  t_begin_at: '2026-12-08 09:00:00',
  t_finish_at: null,
};

const flushMicrotasks = async () => {
  await Promise.resolve();
  await Promise.resolve();
};

describe('useTodayPulse', () => {
  beforeEach(() => {
    vi.resetModules();
    vi.useFakeTimers();
    vi.setSystemTime(new Date(2026, 11, 8, 10, 15, 20));
    fetchAccomplishList.mockReset();
    getSettings.mockReset();
    fetchAccomplishList.mockResolvedValue([RUNNING_ROW]);
    getSettings.mockResolvedValue({ SWITCH_TIME: '16:30:00' });
  });

  afterEach(() => {
    vi.useRealTimers();
  });

  it('ticks nowLabel, nowPct and running bar width across minute boundaries without reloading', async () => {
    const { useTodayPulse } = await import('@/composables/useTodayPulse');
    const scope = effectScope();
    const state = scope.run(() => useTodayPulse())!;
    await flushMicrotasks();

    expect(state.nowLabel.value).toBe('10:15');
    expect(state.nowPct.value).toBeCloseTo(((10 * 60 + 15) / 1440) * 100, 6);
    expect(state.updatedAt.value).toBe('10:15');
    expect(state.rows.value[0].barStyle.width).toBe(`${(75 / 1440) * 100}%`);

    // Advance past the next wall-clock minute boundary (40s remaining + 50ms cushion)
    await vi.advanceTimersByTimeAsync(40_100);

    expect(state.nowLabel.value).toBe('10:16');
    expect(state.nowPct.value).toBeCloseTo(((10 * 60 + 16) / 1440) * 100, 6);
    expect(state.rows.value[0].barStyle.width).toBe(`${(76 / 1440) * 100}%`);
    // Clock ticks must not re-fetch data on their own
    expect(fetchAccomplishList).toHaveBeenCalledTimes(1);

    scope.stop();
  });

  it('resyncs the clock immediately when the tab becomes visible again', async () => {
    const { useTodayPulse } = await import('@/composables/useTodayPulse');
    const scope = effectScope();
    const state = scope.run(() => useTodayPulse())!;
    await flushMicrotasks();

    expect(state.nowLabel.value).toBe('10:15');

    // Simulate system clock jumping forward while timers were throttled in a background tab
    vi.setSystemTime(new Date(2026, 11, 8, 10, 42, 5));
    Object.defineProperty(document, 'visibilityState', {
      configurable: true,
      value: 'visible',
    });
    document.dispatchEvent(new Event('visibilitychange'));

    expect(state.nowLabel.value).toBe('10:42');
    expect(state.nowPct.value).toBeCloseTo(((10 * 60 + 42) / 1440) * 100, 6);

    scope.stop();
  });

  it('keeps existing rows during manual refresh and preserves them on failure', async () => {
    const { useTodayPulse } = await import('@/composables/useTodayPulse');
    const scope = effectScope();
    const state = scope.run(() => useTodayPulse())!;
    await flushMicrotasks();

    expect(state.loading.value).toBe(false);
    expect(state.rows.value).toHaveLength(1);

    vi.setSystemTime(new Date(2026, 11, 8, 10, 28, 10));
    let resolveNext: (value: unknown) => void = () => {};
    fetchAccomplishList.mockReturnValueOnce(
      new Promise(resolve => {
        resolveNext = resolve;
      })
    );

    const refreshPromise = state.refresh();
    expect(state.loading.value).toBe(false);
    expect(state.refreshing.value).toBe(true);
    expect(state.nowLabel.value).toBe('10:28');

    resolveNext([RUNNING_ROW]);
    await refreshPromise;

    expect(state.refreshing.value).toBe(false);
    expect(state.updatedAt.value).toBe('10:28');

    // Failed manual refresh should not wipe already-rendered rows
    fetchAccomplishList.mockRejectedValueOnce(new Error('network error'));
    await state.refresh();
    expect(state.rows.value).toHaveLength(1);
    expect(state.updatedAt.value).toBe('10:28');

    scope.stop();
  });

  it('shares one clock across consumers, stops timers on last dispose, and refetches on re-entry', async () => {
    const { useTodayPulse } = await import('@/composables/useTodayPulse');
    const overviewScope = effectScope();
    const tabScope = effectScope();

    const overview = overviewScope.run(() => useTodayPulse())!;
    const tab = tabScope.run(() => useTodayPulse())!;
    await flushMicrotasks();

    expect(fetchAccomplishList).toHaveBeenCalledTimes(1);

    // Disposing one consumer keeps the shared clock ticking for the other
    tabScope.stop();
    await vi.advanceTimersByTimeAsync(40_100);
    expect(overview.nowLabel.value).toBe('10:16');
    expect(tab.nowLabel.value).toBe('10:16');

    // Disposing the last consumer stops timers and resets requested flag for next dashboard visit
    overviewScope.stop();
    expect(vi.getTimerCount()).toBe(0);

    vi.setSystemTime(new Date(2026, 11, 8, 11, 5, 0));
    const nextScope = effectScope();
    const next = nextScope.run(() => useTodayPulse())!;
    await flushMicrotasks();

    expect(fetchAccomplishList).toHaveBeenCalledTimes(2);
    expect(next.nowLabel.value).toBe('11:05');
    expect(next.updatedAt.value).toBe('11:05');

    nextScope.stop();
  });
});
