<template>
  <v-dialog v-model="open" max-width="760">
    <v-card>
      <v-card-title class="font-weight-medium">缺失日期明细</v-card-title>
      <v-card-text>
        <div class="mb-3">
          源表：{{ item?.sourceDb }}.{{ item?.sourceTable }}
          <span v-if="item?.sourceName" class="text-medium-emphasis">· {{ item.sourceName }}</span>
        </div>
        <div class="mb-3">缺失天数：{{ dates.length }}</div>
        <div class="missing-date-chips">
          <v-chip v-for="date in dates" :key="date" size="small" color="warning" variant="tonal">
            {{ date }}
          </v-chip>
        </div>
      </v-card-text>
      <v-card-actions>
        <v-spacer />
        <v-btn variant="text" @click="open = false">关闭</v-btn>
      </v-card-actions>
    </v-card>
  </v-dialog>
</template>

<script setup lang="ts">
  import type { InsightItem } from '@/service/monitor-service';

  defineProps<{ item: InsightItem | null; dates: string[] }>();
  const open = defineModel<boolean>({ default: false });
</script>

<style scoped>
  .missing-date-chips {
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
    max-height: 320px;
    overflow: auto;
  }
</style>
