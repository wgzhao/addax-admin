import { computed, getCurrentScope, onScopeDispose, ref } from 'vue';
import { monitorService } from '@/service/monitor-service';
import settingsService from '@/service/settings-service';
import { formatSeconds } from '@/utils/chart-colors';

interface Row {
  sid?: number;
  sys_name?: string;
  start_at?: string;
  total_cnt?: number | string;
  succ_cnt?: number | string;
  run_cnt?: number | string;
  fail_cnt?: number | string;
  no_run_cnt?: number | string;
  t_begin_at?: string | null;
  t_finish_at?: string | null;
  y_take_secs?: number | string | null;
  t_take_secs?: number | string | null;
}

export interface PulseRow {
  key: string;
  name: string;
  fullName: string;
  total: number;
  done: number;
  failed: number;
  state: 'done' | 'running' | 'failed' | 'pending';
  startPct: number;
  barStyle: Record<string, string>;
  timeLabel: string;
  timeTitle: string;
  durationSecs: number | null;
  durationDelta: number | null;
}

const DAY_MINUTES = 24 * 60;
const ALL_TICKS = Array.from({ length: 7 }, (_, i) => i * 240);

// Why: the overview summary and the detail tab render the same payload, so the state lives
// at module scope while active dashboard consumers are mounted
const loading = ref(true);
const refreshing = ref(false);
const raw = ref<Row[]>([]);
const switchTime = ref('');
const updatedAt = ref('');
const now = ref(new Date());
let requested = false;
let hasLoaded = false;
let requestSeq = 0;

// Why: align ticks to wall-clock minute boundaries so the "当前" marker flips on the minute
// without polling every second, and ref-count consumers so timers never leak off the dashboard
let activeConsumers = 0;
let minuteTimer: ReturnType<typeof setTimeout> | null = null;
let visibilityBound = false;

const formatHourMinute = (date: Date) =>
  `${String(date.getHours()).padStart(2, '0')}:${String(date.getMinutes()).padStart(2, '0')}`;

const syncNow = () => {
  now.value = new Date();
};

const clearMinuteTimer = () => {
  if (minuteTimer !== null) {
    clearTimeout(minuteTimer);
    minuteTimer = null;
  }
};

const scheduleNextMinute = () => {
  clearMinuteTimer();
  if (activeConsumers <= 0) return;
  const remainder = Date.now() % 60_000;
  // Why: add a small 50ms cushion so timer jitter never fires just before the minute rolls over
  const delay = 60_000 - remainder + 50;
  minuteTimer = setTimeout(() => {
    syncNow();
    scheduleNextMinute();
  }, delay);
};

const handleVisibilityChange = () => {
  if (typeof document !== 'undefined' && document.visibilityState === 'visible') {
    // Why: background tabs throttle timers, so resync immediately on return
    syncNow();
    scheduleNextMinute();
  }
};

const retainClock = () => {
  activeConsumers += 1;
  if (activeConsumers === 1) {
    syncNow();
    scheduleNextMinute();
    if (typeof document !== 'undefined' && !visibilityBound) {
      document.addEventListener('visibilitychange', handleVisibilityChange);
      visibilityBound = true;
    }
  }
};

const releaseClock = () => {
  activeConsumers = Math.max(0, activeConsumers - 1);
  if (activeConsumers === 0) {
    clearMinuteTimer();
    if (typeof document !== 'undefined' && visibilityBound) {
      document.removeEventListener('visibilitychange', handleVisibilityChange);
      visibilityBound = false;
    }
    // Why: allow a fresh fetch the next time the user navigates back to the dashboard
    requested = false;
  }
};

const nowMinutes = computed(() => now.value.getHours() * 60 + now.value.getMinutes());

// Why: the API mixes "HH:mm:ss" and "yyyy-MM-dd HH:mm:ss"; taking the last token keeps
// the date digits from being read as hours.
const timeToMinutes = (value?: string | null): number | null => {
  if (!value) return null;
  const time = value.includes(' ') ? value.split(' ').pop()! : value;
  const [h, m] = time.split(':').map(Number);
  if (Number.isNaN(h) || Number.isNaN(m)) return null;
  return h * 60 + m;
};

const toNumber = (value?: number | string) => {
  const n = Number(value ?? 0);
  return Number.isFinite(n) ? n : 0;
};

export const rows = computed<PulseRow[]>(() => {
  const currentMinutes = nowMinutes.value;
  return raw.value
    .map(item => {
      const fullName = item.sys_name || '未知采集源';
      const match = fullName.match(/^(.*)\(([^()]*)\)$/);
      const name = (match?.[1] || fullName).trim();
      const total = toNumber(item.total_cnt);
      const done = toNumber(item.succ_cnt);
      const failed = toNumber(item.fail_cnt);
      const running = toNumber(item.run_cnt);

      const start = timeToMinutes(item.start_at) ?? 0;
      const begin = timeToMinutes(item.t_begin_at) ?? start;
      let finish = timeToMinutes(item.t_finish_at);
      if (finish !== null && finish < begin) finish = DAY_MINUTES;
      const end = running > 0 ? Math.max(begin, currentMinutes) : (finish ?? begin);

      const state: PulseRow['state'] =
        failed > 0
          ? 'failed'
          : running > 0
            ? 'running'
            : done >= total && total > 0
              ? 'done'
              : 'pending';

      const left = (Math.min(begin, DAY_MINUTES) / DAY_MINUTES) * 100;
      const width = (Math.max(end - begin, 4) / DAY_MINUTES) * 100;

      const timeLabel =
        item.t_begin_at && item.t_finish_at
          ? `${item.t_begin_at.split(' ').pop()?.slice(0, 5)}–${item.t_finish_at
              .split(' ')
              .pop()
              ?.slice(0, 5)}`
          : (item.start_at || '--:--').slice(0, 5);

      // Why: the API reports a missing T/T-1 batch as null now; 0 used to mean "no data",
      // which made an empty batch indistinguishable from a zero-second one.
      const todaySecs = toNumber(item.t_take_secs);
      const previousSecs = toNumber(item.y_take_secs);
      const durationSecs = todaySecs > 0 ? todaySecs : null;
      const durationDelta =
        durationSecs !== null && previousSecs > 0
          ? Math.round(((durationSecs - previousSecs) / previousSecs) * 1000) / 10
          : null;
      const durationHint =
        durationSecs === null
          ? ''
          : ` · 批次耗时 ${formatSeconds(durationSecs)}${
              durationDelta === null
                ? ''
                : `（较上次 ${durationDelta > 0 ? '+' : ''}${durationDelta.toFixed(1)}%）`
            }`;

      return {
        key: `${item.sid ?? fullName}-${item.start_at}`,
        name,
        fullName,
        total,
        done,
        failed,
        state,
        startPct: (start / DAY_MINUTES) * 100,
        barStyle: { left: `${left}%`, width: `${width}%` },
        timeLabel,
        timeTitle: `${fullName} · 计划 ${item.start_at || '--'} · 已采 ${done}/${total}${
          failed ? ` · 失败 ${failed}` : ''
        }${durationHint}`,
        durationSecs,
        durationDelta,
      };
    })
    .sort((a, b) => a.startPct - b.startPct);
});

export const counts = computed(() => {
  const result = { done: 0, running: 0, failed: 0, pending: 0 };
  for (const row of rows.value) result[row.state] += 1;
  return result;
});

export const switchLabel = computed(() => switchTime.value.slice(0, 5));

export const cutoverPct = computed(() => {
  const minutes = timeToMinutes(switchTime.value);
  return minutes === null ? null : (minutes / DAY_MINUTES) * 100;
});

// Why: the cutover label sits at its exact minute, so drop the hour tick it would collide with
export const ticks = computed(() => {
  const cutoverMinutes = timeToMinutes(switchTime.value);
  return ALL_TICKS.filter(tick => cutoverMinutes === null || Math.abs(tick - cutoverMinutes) > 60);
});

export const nowPct = computed(() => (nowMinutes.value / DAY_MINUTES) * 100);

export const nowLabel = computed(() => formatHourMinute(now.value));

export { refreshing, updatedAt };

export async function loadTodayPulse(force = false) {
  syncNow();
  if (requested && !force) return;
  requested = true;
  const seq = ++requestSeq;
  if (hasLoaded) refreshing.value = true;
  else loading.value = true;

  const [result, config] = await Promise.allSettled([
    monitorService.fetchAccomplishList(),
    settingsService.getSettings(),
  ]);

  if (seq !== requestSeq) return;

  if (result.status === 'fulfilled') {
    raw.value = ((result.value as unknown as Row[]) || []) as Row[];
    hasLoaded = true;
    syncNow();
    updatedAt.value = formatHourMinute(now.value);
  } else if (!hasLoaded) {
    raw.value = [];
  }

  if (config.status === 'fulfilled') {
    const value = (config.value as { SWITCH_TIME?: string } | null)?.SWITCH_TIME;
    if (value) switchTime.value = String(value);
  }

  loading.value = false;
  refreshing.value = false;
}

export function useTodayPulse() {
  if (getCurrentScope()) {
    retainClock();
    onScopeDispose(releaseClock);
  } else {
    syncNow();
  }
  void loadTodayPulse();
  return {
    loading,
    refreshing,
    updatedAt,
    rows,
    counts,
    switchTime,
    switchLabel,
    cutoverPct,
    ticks,
    nowPct,
    nowLabel,
    refresh: () => loadTodayPulse(true),
  };
}
