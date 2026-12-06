import { computed, onBeforeUnmount, onMounted, ref } from 'vue';
import { useTheme } from 'vuetify';
import { useThemeStore } from '@/stores/theme-store';
import {
  CATEGORICAL_DARK,
  CATEGORICAL_LIGHT,
  EMPHASIS_DARK,
  EMPHASIS_LIGHT,
} from '@/utils/chart-colors';
import { APP_FONT_FAMILY } from '@/utils/font';

// 将 #rgb / #rrggbb / rgb() / rgba() 转成 rgba 字符串，非法输入回退到主题蓝
export function hexToRgba(color: string, alpha: number): string {
  const trimmed = color.trim();
  const rgbMatch = trimmed.match(/^rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)/i);
  if (rgbMatch) {
    return `rgba(${rgbMatch[1]}, ${rgbMatch[2]}, ${rgbMatch[3]}, ${alpha})`;
  }

  const normalized = trimmed.replace('#', '');
  const fullHex =
    normalized.length === 3
      ? normalized
          .split('')
          .map(ch => ch + ch)
          .join('')
      : normalized;

  if (!/^[0-9a-fA-F]{6}$/.test(fullHex)) {
    return `rgba(11, 107, 203, ${alpha})`;
  }

  const intValue = Number.parseInt(fullHex, 16);
  const r = (intValue >> 16) & 255;
  const g = (intValue >> 8) & 255;
  const b = intValue & 255;
  return `rgba(${r}, ${g}, ${b}, ${alpha})`;
}

// 检测宿主容器实际渲染背景是否为暗色（兼容 Vuetify 主题与浏览器深色模式覆盖）
function detectDomDark(): boolean {
  if (typeof window === 'undefined' || typeof document === 'undefined') return false;
  const appEl = document.querySelector<HTMLElement>('.v-application') ?? document.body;
  if (!appEl) return false;
  if (appEl.classList.contains('v-theme--dark')) return true;
  const bg = window.getComputedStyle(appEl).backgroundColor;
  const match = bg.match(/^rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)/i);
  if (!match) return false;
  const r = Number(match[1]);
  const g = Number(match[2]);
  const b = Number(match[3]);
  // 相对亮度 < 128 视为深色画布
  return 0.299 * r + 0.587 * g + 0.114 * b < 128;
}

// 图表主题色统一出口：同时联动 themeStore、Vuetify 主题与实际 DOM 暗色状态
export function useChartTheme() {
  const vuetifyTheme = useTheme();
  const themeStore = useThemeStore();
  const domDark = ref(detectDomDark());

  let observer: MutationObserver | null = null;
  let mediaQuery: MediaQueryList | null = null;
  const syncDomDark = () => {
    domDark.value = detectDomDark();
  };

  onMounted(() => {
    syncDomDark();
    const target = document.querySelector('.v-application') ?? document.documentElement;
    if (target && typeof MutationObserver !== 'undefined') {
      observer = new MutationObserver(syncDomDark);
      observer.observe(target, { attributes: true, attributeFilter: ['class', 'style'] });
    }
    if (window.matchMedia) {
      mediaQuery = window.matchMedia('(prefers-color-scheme: dark)');
      mediaQuery.addEventListener?.('change', syncDomDark);
    }
  });

  onBeforeUnmount(() => {
    observer?.disconnect();
    mediaQuery?.removeEventListener?.('change', syncDomDark);
  });

  const isDark = computed(
    () =>
      themeStore.theme === 'dark' ||
      Boolean(vuetifyTheme.global?.current?.value?.dark) ||
      Boolean(vuetifyTheme.current.value?.dark) ||
      domDark.value
  );

  const colors = computed(() => {
    const themeKey = isDark.value ? 'dark' : 'light';
    const themeObj = vuetifyTheme.themes.value?.[themeKey] ?? vuetifyTheme.current.value;
    return (themeObj?.colors ?? {}) as Record<string, string>;
  });

  const resolve = (token: string, fallback: string): string => {
    const val = colors.value[token];
    return typeof val === 'string' && val.trim() ? val : fallback;
  };

  // Canvas 文本缺少浏览器次像素渲染，深色模式下需要更高的亮度对比度
  const onSurface = computed(() => (isDark.value ? '#F3F7FB' : resolve('on-surface', '#18212B')));
  const onSurfaceVariant = computed(() =>
    isDark.value ? '#CBD5E1' : resolve('on-surface-variant', '#475569')
  );
  const surface = computed(() => (isDark.value ? '#11161D' : resolve('surface', '#FFFFFF')));
  const grid = computed(() =>
    isDark.value ? 'rgba(243, 247, 251, 0.16)' : hexToRgba(onSurface.value, 0.09)
  );

  const palette = computed(() => (isDark.value ? CATEGORICAL_DARK : CATEGORICAL_LIGHT));
  const emphasis = computed(() => (isDark.value ? EMPHASIS_DARK : EMPHASIS_LIGHT));
  const muted = computed(() =>
    isDark.value ? 'rgba(203, 213, 225, 0.72)' : 'rgba(71, 85, 105, 0.45)'
  );
  const fontFamily = APP_FONT_FAMILY;

  const tooltip = computed(() => ({
    backgroundColor: hexToRgba(surface.value, isDark.value ? 0.96 : 0.98),
    borderColor: hexToRgba(onSurface.value, isDark.value ? 0.28 : 0.16),
    borderWidth: 1,
    titleColor: onSurface.value,
    bodyColor: onSurface.value,
  }));

  return {
    isDark,
    colors,
    resolve,
    onSurface,
    onSurfaceVariant,
    surface,
    grid,
    palette,
    emphasis,
    muted,
    fontFamily,
    tooltip,
    hexToRgba,
  };
}
