import { computed } from 'vue';
import { useTheme } from 'vuetify';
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

// 图表主题色统一出口：所有颜色从 Vuetify 主题实时解析，深浅色切换无需刷新
export function useChartTheme() {
  const vuetifyTheme = useTheme();
  const isDark = computed(() => vuetifyTheme.current.value.dark);
  const colors = computed(() => vuetifyTheme.current.value.colors as Record<string, string>);

  const resolve = (token: string, fallback: string): string => {
    const val = colors.value[token];
    return typeof val === 'string' && val.trim() ? val : fallback;
  };

  const onSurface = computed(() => resolve('on-surface', isDark.value ? '#F3F7FB' : '#18212B'));
  const onSurfaceVariant = computed(() =>
    resolve('on-surface-variant', isDark.value ? '#B7C3D1' : '#556170')
  );
  const surface = computed(() => resolve('surface', isDark.value ? '#11161D' : '#FFFFFF'));
  const grid = computed(() => hexToRgba(onSurface.value, isDark.value ? 0.16 : 0.09));

  const palette = computed(() => (isDark.value ? CATEGORICAL_DARK : CATEGORICAL_LIGHT));
  const emphasis = computed(() => (isDark.value ? EMPHASIS_DARK : EMPHASIS_LIGHT));
  const muted = computed(() => hexToRgba(onSurface.value, isDark.value ? 0.45 : 0.3));
  const fontFamily = APP_FONT_FAMILY;

  const tooltip = computed(() => ({
    backgroundColor: hexToRgba(surface.value, isDark.value ? 0.96 : 0.98),
    borderColor: hexToRgba(onSurface.value, isDark.value ? 0.24 : 0.16),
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
