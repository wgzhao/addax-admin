<template>
  <v-card flat class="ds-card table-panel addax-job-panel">
    <v-card-text class="table-panel__content">
      <div class="panel-head">
        <div>
          <div class="panel-title-row">
            <div class="panel-title">最近执行任务</div>
            <v-chip size="small" variant="tonal" color="primary">JSON</v-chip>
            <v-chip size="small" variant="outlined" color="grey">只读</v-chip>
            <v-chip v-if="isRetired" size="small" variant="outlined" color="grey">已退役</v-chip>
          </div>
          <div class="panel-subtitle">
            展示最近一次采集实际使用的 Addax JSON；该表尚未执行过时，退回展示当前任务模板。
          </div>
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

      <div v-if="loading" class="panel-state">
        <v-progress-circular indeterminate color="primary" size="42" width="4" />
        <div class="panel-state__title">正在加载作业配置</div>
        <div class="panel-state__desc">系统正在读取该采集表最近一次执行使用的 Addax JSON。</div>
      </div>

      <div v-else-if="error" class="panel-state panel-state--error">
        <v-icon size="44" color="error">mdi-alert-circle-outline</v-icon>
        <div class="panel-state__title">配置加载失败</div>
        <v-alert type="error" variant="tonal" class="mt-3">
          {{ error }}
        </v-alert>
      </div>

      <div v-else-if="jobContent" class="code-shell">
        <div class="code-shell__body">
          <pre><code class="language-json hljs" v-html="highlightedCode"></code></pre>
        </div>
      </div>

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
  import hljs from 'highlight.js/lib/core';
  import json from 'highlight.js/lib/languages/json';
  import tableService from '@/service/table-service';
  import { useRoute } from 'vue-router';
  import { useNotifier } from '@/stores/notifier';

  hljs.registerLanguage('json', json);

  const props = defineProps<{
    retiredAt?: string | null;
  }>();

  const { notify } = useNotifier();

  // Why: read tid from route instead of props for page usage
  const route = useRoute();
  // cast: unplugin-vue-router does not type custom route-block path params
  const tid = Number((route.params as Record<string, string>).tid);

  const jobContent = ref('');
  const loading = ref(false);
  const error = ref('');
  const isRetired = computed(() => Boolean(props.retiredAt));

  const displayText = computed(() => {
    if (!jobContent.value) return '';
    if (typeof jobContent.value === 'object') {
      return JSON.stringify(jobContent.value, null, 2);
    }

    const raw = String(jobContent.value);
    try {
      return JSON.stringify(JSON.parse(raw), null, 2);
    } catch {
      return raw;
    }
  });

  const highlightedCode = computed(() => {
    if (!displayText.value) return '';
    return hljs.highlight(displayText.value, { language: 'json' }).value;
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
      jobContent.value = res;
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
    max-width: 680px;
    color: rgba(var(--v-theme-on-surface), 0.68);
    line-height: 1.6;
  }

  .panel-actions {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    flex-wrap: wrap;
  }

  .code-shell {
    border-radius: 18px;
    border: 1px solid rgba(var(--v-theme-on-surface), 0.08);
    background:
      linear-gradient(180deg, rgba(var(--v-theme-primary), 0.035), transparent 84%),
      rgb(var(--v-theme-surface));
    overflow: hidden;
  }

  .code-shell__body {
    padding: 16px;
    /* Why: the token palette in overrides.scss flips with the theme, so the
       code surface must follow the theme too instead of a fixed dark block */
    background: rgb(var(--v-theme-surface-variant));
  }

  .code-shell__body pre {
    margin: 0;
    overflow: auto;
    font-family:
      'SF Mono', 'Monaco', 'Inconsolata', 'Roboto Mono', 'Consolas', 'Courier New', monospace;
    font-size: 13px;
    line-height: 1.72;
    white-space: pre-wrap;
    word-break: break-word;
  }

  .code-shell__body code {
    font-family: inherit;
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
