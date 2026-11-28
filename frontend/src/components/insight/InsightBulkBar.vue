<template>
  <div class="insight-bulk-bar">
    <span class="insight-bulk-bar__count">已选本页 {{ count }} 张表</span>
    <div class="insight-bulk-bar__actions">
      <v-btn
        color="error"
        variant="flat"
        prepend-icon="mdi-stop-circle-outline"
        @click="emit('stop')"
      >
        批量停采
      </v-btn>
      <v-btn variant="text" @click="emit('clear')">清空选择</v-btn>
    </div>
  </div>
</template>

<script setup lang="ts">
  defineProps<{ count: number }>();
  const emit = defineEmits<{ stop: []; clear: [] }>();
</script>

<style scoped>
  .insight-bulk-bar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 10px;
    padding: 8px 12px;
    margin-bottom: 8px;
    border: 1px solid rgba(var(--v-theme-primary), 0.28);
    border-radius: 10px;
    background: rgba(var(--v-theme-primary), 0.06);
  }

  .insight-bulk-bar__count {
    font-size: 13px;
    font-weight: 600;
  }

  .insight-bulk-bar__actions {
    display: flex;
    align-items: center;
    gap: 8px;
  }
</style>
