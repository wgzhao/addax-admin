<template>
  <v-card flat class="ds-card table-panel addax-job-panel">
    <v-card-text class="table-panel__content">
      <div class="panel-head">
        <div>
          <div class="panel-title-row">
            <div class="panel-title">{{ panelTitle }}</div>
            <v-chip size="small" variant="tonal" :color="kindChipColor">
              {{ kindChipLabel }}
            </v-chip>
            <v-chip size="small" variant="tonal" color="primary">JSON</v-chip>
            <v-chip size="small" variant="outlined" color="grey">只读</v-chip>
            <v-chip v-if="isRetired" size="small" variant="outlined" color="grey">已退役</v-chip>
          </div>
          <div class="panel-subtitle">{{ panelSubtitle }}</div>
        </div>
        <div class="panel-actions">
          <v-btn
            size="small"
            variant="tonal"
            prepend-icon="mdi-content-copy"
            :disabled="!displayText"
            @click="copyToClipboard"
          >
            复制
          </v-btn>
        </div>
      </div>

      <v-alert type="info" variant="tonal" density="compact" icon="mdi-shield-lock-outline">
        密码不会出现在任何页面、复制内容和执行快照中；如需手工执行，请复制任务配置，把占位符替换为实际密码后使用
      </v-alert>

      <div v-if="loading" class="panel-state">
        <v-progress-circular indeterminate color="primary" size="42" width="4" />
        <div class="panel-state__title">正在加载作业配置</div>
        <div class="panel-state__desc">
          系统正在读取执行快照或按需生成仅含占位符的采集任务模板。
        </div>
      </div>

      <div v-else-if="error" class="panel-state panel-state--error">
        <v-icon size="44" color="error">mdi-alert-circle-outline</v-icon>
        <div class="panel-state__title">配置加载失败</div>
        <v-alert type="error" variant="tonal" class="mt-3 text-left">
          {{ error }}
        </v-alert>
      </div>

      <JsonCode v-else-if="jobContent" :content="displayText" />

      <div v-else class="panel-state">
        <v-icon size="48" class="panel-state__icon">mdi-file-document-outline</v-icon>
        <div class="panel-state__title">暂无配置内容</div>
        <div class="panel-state__desc">当前采集表还没有可展示的 Addax 作业配置。</div>
      </div>
    </v-card-text>
  </v-card>
</template>

<script setup lang="ts">
  import { ref, onMounted, computed } from 'vue';
  import tableService from '@/service/table-service';
  import { useRoute } from 'vue-router';
  import { useNotifier } from '@/stores/notifier';
  import JsonCode from '@/components/common/JsonCode.vue';
  import { toJsonText } from '@/utils/json-plugin';

  const props = defineProps<{
    retiredAt?: string | null;
  }>();

  const { notify } = useNotifier();

  // Why: read tid from route instead of props for page usage
  const route = useRoute();
  // cast: unplugin-vue-router does not type custom route-block path params
  const tid = Number((route.params as Record<string, string>).tid);

  const jobKind = ref<'snapshot' | 'template' | null>(null);
  const jobContent = ref<unknown>('');
  const loading = ref(false);
  const error = ref('');
  const isRetired = computed(() => Boolean(props.retiredAt));

  const displayText = computed(() => toJsonText(jobContent.value));

  const panelTitle = computed(() => {
    if (jobKind.value === 'snapshot') return '最近执行快照（不可直接执行）';
    if (jobKind.value === 'template') return '采集任务配置（模板）';
    return '采集任务配置';
  });

  const kindChipLabel = computed(() => {
    if (jobKind.value === 'snapshot') return '执行快照 · 已脱敏';
    if (jobKind.value === 'template') return '任务模板 · 含占位符';
    return '待加载';
  });

  const kindChipColor = computed(() => {
    if (jobKind.value === 'snapshot') return 'secondary';
    if (jobKind.value === 'template') return 'info';
    return 'default';
  });

  const panelSubtitle = computed(() => {
    if (jobKind.value === 'snapshot') {
      return '最近一次执行的不可变脱敏快照，所有敏感键均已替换为 [REDACTED]，不可直接执行，仅供排障与审计。';
    }
    if (jobKind.value === 'template') {
      return '当前展示按需生成的采集任务模板（该表暂无执行快照）；密码位置保留 ${__ADDAX_SOURCE_PASSWORD__} / ${__ADDAX_TARGET_PASSWORD__} 占位符，手工执行前请替换为实际密码。';
    }
    return '展示最近一次执行快照或仅含占位符的采集任务配置模板。';
  });

  async function copyToClipboard() {
    try {
      await navigator.clipboard.writeText(displayText.value);
      notify('配置已复制到剪贴板', 'success', 2000, undefined, 'mdi-check');
    } catch {
      notify('复制失败，请手动复制', 'error', 3000, undefined, 'mdi-alert');
    }
  }

  async function reloadJob() {
    if (!tid) return;
    loading.value = true;
    error.value = '';
    try {
      const res = await tableService.fetchAddaxJob(tid);
      if (res && typeof res === 'object' && 'kind' in res && 'job' in res) {
        jobKind.value = res.kind;
        jobContent.value = res.job;
      } else {
        jobKind.value = null;
        jobContent.value = res;
      }
      if (!jobContent.value) {
        error.value = '获取到的配置内容为空';
      }
    } catch (err) {
      error.value = (err as Error).message || '获取配置失败';
    } finally {
      loading.value = false;
    }
  }

  onMounted(() => {
    reloadJob();
  });
</script>

<style scoped>
  .table-panel__content {
    display: flex;
    flex-direction: column;
    gap: 16px;
    padding: 18px;
  }

  .panel-head {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: 16px;
    flex-wrap: wrap;
  }

  .panel-title-row {
    display: flex;
    align-items: center;
    gap: 8px;
    flex-wrap: wrap;
  }

  .panel-title {
    font-size: 1rem;
    font-weight: 700;
    color: rgb(var(--v-theme-on-surface));
  }

  .panel-subtitle {
    margin-top: 6px;
    max-width: 720px;
    color: rgba(var(--v-theme-on-surface), 0.68);
    line-height: 1.6;
  }

  .panel-actions {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    flex-wrap: wrap;
  }

  .panel-state {
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    gap: 10px;
    min-height: 260px;
    padding: 24px;
    text-align: center;
    border-radius: 18px;
    border: 1px dashed rgba(var(--v-theme-on-surface), 0.16);
    background: rgba(var(--v-theme-on-surface), 0.02);
  }

  .panel-state--error {
    border-style: solid;
    background: rgba(var(--v-theme-error), 0.04);
  }

  .panel-state__icon {
    color: rgba(var(--v-theme-on-surface), 0.28);
  }

  .panel-state__title {
    font-size: 1rem;
    font-weight: 600;
    color: rgb(var(--v-theme-on-surface));
  }

  .panel-state__desc {
    max-width: 520px;
    color: rgba(var(--v-theme-on-surface), 0.64);
    line-height: 1.6;
  }

  @media (max-width: 960px) {
    .table-panel__content {
      padding: 16px;
    }
  }
</style>
