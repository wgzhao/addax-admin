<template>
  <Bar
    v-if="ready"
    :key="isDark ? 'dark' : 'light'"
    :data="chartData"
    :options="options"
    :plugins="barPlugins"
  />
</template>

<script setup lang="ts">
  import { computed } from 'vue';
  import type { ChartData, ChartDataset, ChartOptions, TooltipItem } from 'chart.js';
  import type { ChartSeries } from '@/types/dashboard';
  import { useChartTheme } from '@/composables/useChartTheme';
  import { loadChartComponent } from '@/utils/dashboard-charts';
  import { valueMarkerPlugin, type ValueMarker } from '@/utils/chart-plugins';

  const props = withDefaults(
    defineProps<{
      labels: string[];
      series: ChartSeries[];
      horizontal?: boolean;
      stacked?: boolean;
      yTitle?: string;
      beginAtZero?: boolean;
      valueFormatter?: (value: number) => string;
      markers?: ValueMarker[];
      tickFontSize?: number;
      tooltipAfter?: (items: TooltipItem<'bar'>[]) => string[];
      selectable?: boolean;
    }>(),
    { horizontal: false, stacked: false, beginAtZero: true, tickFontSize: 11, selectable: false }
  );

  const emit = defineEmits<{ select: [index: number] }>();

  const Bar = loadChartComponent('Bar', chart => {
    chart.Chart.register(
      chart.BarController,
      chart.BarElement,
      chart.LineElement,
      chart.PointElement,
      chart.CategoryScale,
      chart.LinearScale,
      chart.Tooltip,
      chart.Legend
    );
  });

  const { isDark, onSurface, onSurfaceVariant, grid, palette, tooltip, hexToRgba } =
    useChartTheme();

  const barPlugins = computed(() => (props.markers?.length ? [valueMarkerPlugin] : []));
  const ready = computed(() => props.labels.length > 0 && props.series.length > 0);

  const format = (value: unknown) =>
    props.valueFormatter ? props.valueFormatter(Number(value)) : String(value);

  const chartData = computed<ChartData<'bar'>>(() => ({
    labels: props.labels,
    datasets: props.series.map((s, index) => {
      const color = s.color ?? palette.value[index % palette.value.length];
      return {
        label: s.label,
        data: s.data as number[],
        backgroundColor: hexToRgba(color, props.stacked ? 0.85 : 0.7),
        borderColor: color,
        borderWidth: 1,
        borderRadius: props.horizontal ? 4 : 6,
        borderSkipped: false,
        maxBarThickness: props.horizontal ? 18 : 26,
      } as ChartDataset<'bar'>;
    }),
  }));

  const options = computed<ChartOptions<'bar'>>(() => {
    const valueAxis = {
      stacked: props.stacked,
      beginAtZero: props.beginAtZero,
      border: { color: grid.value },
      grid: { color: grid.value },
      ticks: {
        color: onSurfaceVariant.value,
        font: { size: props.tickFontSize },
        callback: (value: unknown) => format(value),
      },
      title: props.yTitle
        ? { display: true, text: props.yTitle, color: onSurfaceVariant.value }
        : { display: false },
    };
    const categoryAxis = {
      stacked: props.stacked,
      border: { color: grid.value },
      grid: { display: false },
      ticks: {
        color: onSurfaceVariant.value,
        font: { size: props.tickFontSize },
        maxRotation: props.horizontal ? 0 : 30,
        autoSkipPadding: 8,
      },
    };

    return {
      indexAxis: props.horizontal ? ('y' as const) : ('x' as const),
      responsive: true,
      maintainAspectRatio: false,
      color: onSurface.value,
      layout: { padding: { left: 10, right: 25, top: 25, bottom: 0 } },
      // Why: in a horizontal bar chart the category axis is Y and the value
      // axis is X; formatting categories as durations turned table names into
      // "0s, 1s, 2s" ticks.
      scales: props.horizontal
        ? { x: valueAxis, y: categoryAxis }
        : { x: categoryAxis, y: valueAxis },
      plugins: {
        legend: {
          display: props.series.length > 1,
          position: 'bottom',
          labels: {
            color: onSurface.value,
            usePointStyle: true,
            boxWidth: 8,
            boxHeight: 8,
            padding: 12,
            font: { size: 11 },
          },
        },
        tooltip: {
          intersect: false,
          ...tooltip.value,
          footerColor: onSurface.value,
          callbacks: props.tooltipAfter ? { footer: props.tooltipAfter } : {},
        },
        ...(props.markers?.length ? { valueMarker: { markers: props.markers } } : {}),
      },
      // Why: charts are canvas elements, so navigation needs an explicit hit
      // test; hover also needs to signal that bars are clickable.
      onClick: (_event, elements) => {
        if (props.selectable && elements.length > 0) {
          emit('select', elements[0].index);
        }
      },
      onHover: (event, elements) => {
        if (!props.selectable) return;
        const target = event.native?.target as HTMLElement | null | undefined;
        if (target) {
          target.style.cursor = elements.length > 0 ? 'pointer' : 'default';
        }
      },
    };
  });
</script>
