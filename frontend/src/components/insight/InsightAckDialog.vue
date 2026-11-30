<template>
  <v-dialog v-model="open" max-width="560">
    <v-card>
      <v-card-title class="font-weight-medium">忽略异常</v-card-title>
      <v-card-text>
        <v-alert type="info" variant="tonal" border="start" class="mb-4">
          忽略只停止这条异常提醒，不改变采集状态；到期后自动恢复提醒。
          如果源端数据已不需要采集，请使用「停采」。
        </v-alert>

        <div class="ack-table">
          {{ item?.sourceDb }}.{{ item?.sourceTable }}
          <span class="text-medium-emphasis">· {{ item?.sourceName }}</span>
        </div>

        <div class="ack-label">忽略哪些异常</div>
        <div class="ack-types">
          <v-checkbox
            v-for="type in item?.types ?? []"
            :key="type"
            v-model="selectedTypes"
            :value="type"
            density="compact"
            hide-details
            :label="typeLabel(type)"
          />
        </div>

        <v-select
          v-model.number="days"
          class="mt-4"
          :items="durationOptions"
          item-title="label"
          item-value="value"
          label="忽略到"
          density="compact"
          variant="outlined"
          hide-details
        />

        <v-text-field
          v-model="reason"
          class="mt-3"
          label="原因（可选）"
          placeholder="例如：维度表长期稳定、上游月底才更新"
          maxlength="500"
          density="compact"
          variant="outlined"
          hide-details
        />

        <v-alert v-if="error" type="error" variant="tonal" class="mt-3">{{ error }}</v-alert>
      </v-card-text>
      <v-card-actions>
        <v-spacer />
        <v-btn variant="text" :disabled="loading" @click="open = false">取消</v-btn>
        <v-btn
          color="primary"
          variant="flat"
          :loading="loading"
          :disabled="selectedTypes.length === 0"
          @click="submit"
        >
          确认忽略
        </v-btn>
      </v-card-actions>
    </v-card>
  </v-dialog>
</template>

<script setup lang="ts">
  import { ref, watch } from 'vue';
  import { monitorService } from '@/service/monitor-service';
  import type { InsightItem, InsightType } from '@/service/monitor-service';
  import { typeLabel } from '@/components/insight/insight-panels';

  const props = defineProps<{ item: InsightItem | null }>();
  const open = defineModel<boolean>({ default: false });
  const emit = defineEmits<{ acked: [tid: number] }>();

  const selectedTypes = ref<InsightType[]>([]);
  const days = ref(30);
  const reason = ref('');
  const loading = ref(false);
  const error = ref('');

  const durationOptions = [
    { value: 7, label: '7 天后' },
    { value: 15, label: '15 天后' },
    { value: 30, label: '30 天后' },
    { value: 90, label: '90 天后' },
    { value: 180, label: '180 天后' },
    { value: 365, label: '365 天后' },
  ];

  watch(open, value => {
    if (value) {
      selectedTypes.value = [...(props.item?.types ?? [])];
      days.value = 30;
      reason.value = '';
      error.value = '';
    }
  });

  async function submit() {
    if (!props.item || selectedTypes.value.length === 0) return;
    loading.value = true;
    error.value = '';
    try {
      await monitorService.createInsightAck({
        tid: props.item.tid,
        types: [...selectedTypes.value],
        days: days.value,
        reason: reason.value.trim() || undefined,
      });
      open.value = false;
      emit('acked', props.item.tid);
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      error.value = `忽略失败：${message}`;
    } finally {
      loading.value = false;
    }
  }
</script>

<style scoped>
  .ack-table {
    font-size: 14px;
    font-weight: 600;
    word-break: break-all;
  }

  .ack-label {
    margin: 14px 0 4px;
    font-size: 12px;
    color: var(--ds-text-2);
  }

  .ack-types {
    display: flex;
    flex-wrap: wrap;
    gap: 4px 16px;
  }
</style>
