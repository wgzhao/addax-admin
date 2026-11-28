<template>
  <div class="insight-table-header">
    <span class="insight-table-header__text">
      {{ label }} · {{ total }} 张
      <span class="text-medium-emphasis">（本页仅支持批量操作）</span>
    </span>
    <v-btn
      size="small"
      variant="outlined"
      color="secondary"
      prepend-icon="mdi-download"
      :disabled="!hasItems"
      @click="emit('exportPage')"
    >
      导出本页
    </v-btn>
    <v-btn
      size="small"
      variant="outlined"
      color="secondary"
      prepend-icon="mdi-download-multiple"
      :loading="exporting"
      :disabled="!total"
      @click="emit('exportAll')"
    >
      导出全部
    </v-btn>
  </div>
</template>

<script setup lang="ts">
  defineProps<{
    label: string;
    total: number;
    hasItems: boolean;
    exporting: boolean;
  }>();
  const emit = defineEmits<{ exportPage: []; exportAll: [] }>();
</script>

<style scoped>
  .insight-table-header {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 10px;
    margin-bottom: 8px;
  }

  .insight-table-header__text {
    font-size: 13px;
    font-weight: 600;
  }
</style>
