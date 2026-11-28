<template>
  <svg
    v-if="hasValues"
    class="insight-sparkline"
    :width="width"
    :height="height"
    :viewBox="`0 0 ${width} ${height}`"
    role="img"
    :aria-label="label"
  >
    <title>{{ label }}</title>
    <polyline
      v-for="(segment, index) in segments"
      :key="index"
      :points="segment.points"
      fill="none"
      stroke="currentColor"
      stroke-width="1.5"
      stroke-linecap="round"
      stroke-linejoin="round"
    />
    <circle
      v-if="lastPoint"
      :cx="lastPoint.x"
      :cy="lastPoint.y"
      r="2"
      fill="currentColor"
    />
  </svg>
  <span v-else class="insight-sparkline-empty">-</span>
</template>

<script setup lang="ts">
  import { computed } from 'vue';

  const props = withDefaults(
    defineProps<{
      values: Array<number | null>;
      color?: string;
      width?: number;
      height?: number;
      label?: string;
    }>(),
    {
      color: 'rgb(var(--v-theme-primary))',
      width: 100,
      height: 26,
      label: '趋势',
    }
  );

  const pad = 3;

  const numeric = computed(() => props.values.filter((value): value is number => value != null));
  const hasValues = computed(() => numeric.value.length > 0);

  const range = computed(() => {
    if (!numeric.value.length) return { min: 0, max: 1 };
    const min = Math.min(...numeric.value);
    const max = Math.max(...numeric.value);
    return { min, max: max === min ? min + 1 : max };
  });

  function pointAt(index: number, value: number): { x: number; y: number } {
    const count = props.values.length;
    const x = count <= 1 ? props.width / 2 : pad + (index / (count - 1)) * (props.width - pad * 2);
    const ratio = (value - range.value.min) / (range.value.max - range.value.min);
    const y = props.height - pad - ratio * (props.height - pad * 2);
    return { x, y };
  }

  const segments = computed(() => {
    const result: { points: string; last: { x: number; y: number } }[] = [];
    let current: { x: number; y: number }[] = [];
    const flush = () => {
      if (current.length) {
        result.push({
          points: current.map(point => `${point.x.toFixed(1)},${point.y.toFixed(1)}`).join(' '),
          last: current[current.length - 1],
        });
        current = [];
      }
    };
    props.values.forEach((value, index) => {
      if (value == null) {
        flush();
        return;
      }
      current.push(pointAt(index, value));
    });
    flush();
    return result;
  });

  const lastPoint = computed(() => {
    const last = segments.value[segments.value.length - 1];
    return last?.last ?? null;
  });
</script>

<style scoped>
  .insight-sparkline {
    display: block;
    color: v-bind(color);
  }

  .insight-sparkline-empty {
    color: var(--ds-text-3);
  }
</style>
