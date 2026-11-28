<template>
  <div v-if="chips.length" class="insight-chips">
    <v-chip
      v-for="chip in chips"
      :key="chip.key"
      size="small"
      variant="tonal"
      closable
      @click:close="emit('clear', chip.key)"
    >
      <span class="text-medium-emphasis">{{ chip.label }}：</span>{{ chip.text }}
    </v-chip>
  </div>
</template>

<script setup lang="ts">
  defineProps<{ chips: { key: string; label: string; text: string }[] }>();
  const emit = defineEmits<{ clear: [key: string] }>();
</script>

<style scoped>
  .insight-chips {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
    margin-top: 10px;
  }
</style>
