<template>
  <v-card flat class="execution-card">
    <v-card-title class="d-flex align-center">
      <span>执行快照</span>
      <v-spacer />
      <v-btn variant="text" prepend-icon="mdi-refresh" :loading="loading" @click="load">
        刷新
      </v-btn>
    </v-card-title>
    <v-card-text>
      <v-alert v-if="error" type="error" variant="tonal" class="mb-3">{{ error }}</v-alert>
      <v-table v-if="items.length" density="compact">
        <thead>
          <tr>
            <th>执行</th>
            <th>业务日期</th>
            <th>源表快照</th>
            <th>目标表快照</th>
            <th>状态</th>
            <th>开始时间</th>
            <th>作业摘要</th>
            <th>任务 JSON</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="item in items" :key="item.id">
            <td class="text-no-wrap">#{{ item.id }} / {{ item.attemptNo }}</td>
            <td class="text-no-wrap">{{ item.bizDate }}</td>
            <td>{{ tableLabel(item.sourceDb, item.sourceTable) }}</td>
            <td>{{ tableLabel(item.targetDb, item.targetTable) }}</td>
            <td>
              <v-chip
                size="small"
                :color="statusColor(item.status)"
                :title="item.errorMessage || ''"
              >
                {{ statusLabel(item.status) }}
              </v-chip>
              <div
                v-if="item.status === 'failed' && item.errorMessage"
                class="text-caption text-error mt-1 execution-error-text"
              >
                {{ item.errorMessage }}
              </div>
            </td>
            <td class="text-no-wrap">{{ item.startedAt }}</td>
            <td class="text-caption font-monospace" :title="item.jobDigest || ''">
              {{ shortDigest(item.jobDigest) }}
            </td>
            <td class="text-no-wrap">
              <v-btn
                v-if="item.hasJobSnapshot"
                size="x-small"
                variant="tonal"
                prepend-icon="mdi-code-json"
                @click="openJob(item)"
              >
                查看
              </v-btn>
              <span
                v-else
                class="text-caption text-medium-emphasis"
                title="部署前执行或生成阶段失败"
              >
                -
              </span>
            </td>
          </tr>
        </tbody>
      </v-table>
      <v-alert v-else-if="!loading" type="info" variant="tonal">
        尚无执行快照。新产生的采集执行会自动记录当时的源表、目标表、字段映射和配置摘要。
      </v-alert>
      <div v-if="total > 10" class="d-flex justify-center mt-4">
        <v-pagination
          v-model="page"
          :length="Math.ceil(total / pageSize)"
          :total-visible="5"
          @update:model-value="load"
        />
      </div>
    </v-card-text>

    <v-dialog v-model="jobDialog" class="ds-dialog-overlay" max-width="960">
      <v-card>
        <div class="ds-dialog-head">
          <span class="ds-dialog-icon"><v-icon size="20">mdi-code-json</v-icon></span>
          <div class="ds-dialog-heading">
            <h2 class="ds-dialog-title">执行 #{{ jobExecutionId }} 的任务 JSON</h2>
            <p class="ds-dialog-subtitle">该次采集实际提交给 Addax 的作业内容，只读。</p>
          </div>
          <v-btn
            icon="mdi-close"
            variant="text"
            size="small"
            aria-label="关闭"
            @click="jobDialog = false"
          />
        </div>
        <v-divider />
        <v-card-text class="ds-dialog-body">
          <v-alert
            type="info"
            variant="tonal"
            density="compact"
            icon="mdi-shield-lock-outline"
            class="mb-3"
          >
            密码不会出现在任何页面、复制内容和执行快照中；如需手工执行，请复制任务配置，把占位符替换为实际密码后使用
          </v-alert>
          <div v-if="jobLoading" class="d-flex justify-center py-6">
            <v-progress-circular indeterminate color="primary" />
          </div>
          <v-alert v-else-if="jobError" type="error" variant="tonal">{{ jobError }}</v-alert>
          <JsonCode v-else-if="jobText" :content="jobText" max-height="62vh" />
        </v-card-text>
        <v-card-actions class="ds-dialog-actions">
          <span class="ds-dialog-actions__hint">只读快照，内容不可修改</span>
          <v-spacer />
          <v-btn
            size="small"
            variant="tonal"
            prepend-icon="mdi-content-copy"
            :disabled="!jobText"
            @click="copyJob"
          >
            复制
          </v-btn>
          <v-btn size="small" variant="text" @click="jobDialog = false">关闭</v-btn>
        </v-card-actions>
      </v-card>
    </v-dialog>
  </v-card>
</template>

<script setup lang="ts">
  import { computed, onMounted, ref, watch } from 'vue';
  import { useRoute } from 'vue-router';
  import tableService from '@/service/table-service';
  import type { EtlExecution } from '@/types/database';
  import { useNotifier } from '@/stores/notifier';
  import JsonCode from '@/components/common/JsonCode.vue';
  import { toJsonText } from '@/utils/json-plugin';

  const { notify } = useNotifier();
  const route = useRoute();
  const tid = computed(() => Number((route.params as Record<string, string>).tid));
  const items = ref<EtlExecution[]>([]);
  const total = ref(0);
  const page = ref(1);
  const pageSize = 10;
  const loading = ref(false);
  const error = ref('');

  const tableLabel = (db?: string, table?: string) => [db, table].filter(Boolean).join('.') || '-';
  const shortDigest = (digest?: string | null) =>
    digest ? `${digest.slice(0, 12)}…${digest.slice(-6)}` : '-';
  const statusLabel = (status: string) =>
    ({ running: '执行中', succeeded: '成功', failed: '失败' })[status] || status;
  const statusColor = (status: string) =>
    status === 'succeeded' ? 'success' : status === 'failed' ? 'error' : 'info';

  const jobDialog = ref(false);
  const jobLoading = ref(false);
  const jobError = ref('');
  // The API client parses JSON responses, so the snapshot may arrive as text or an object.
  const jobText = ref<unknown>('');
  const jobExecutionId = ref<number | null>(null);

  async function openJob(item: EtlExecution) {
    jobExecutionId.value = item.id;
    jobDialog.value = true;
    jobLoading.value = true;
    jobError.value = '';
    jobText.value = '';
    try {
      jobText.value = await tableService.fetchExecutionJob(tid.value, item.id);
    } catch (e) {
      jobError.value = `加载任务 JSON 失败：${(e as Error)?.message || String(e)}`;
    } finally {
      jobLoading.value = false;
    }
  }

  async function copyJob() {
    try {
      await navigator.clipboard.writeText(toJsonText(jobText.value));
      notify('任务 JSON 已复制', 'success', 2000, undefined, 'mdi-check');
    } catch {
      notify('复制失败，请手动复制', 'error', 3000, undefined, 'mdi-alert');
    }
  }

  async function load() {
    if (!tid.value) return;
    loading.value = true;
    error.value = '';
    try {
      const result = await tableService.fetchExecutions(tid.value, page.value - 1, pageSize);
      items.value = result.content;
      total.value = result.totalElements;
    } catch (e) {
      error.value = `加载执行快照失败：${(e as Error)?.message || String(e)}`;
    } finally {
      loading.value = false;
    }
  }

  watch(tid, () => {
    page.value = 1;
    load();
  });
  onMounted(load);
</script>

<style scoped>
  .execution-card {
    margin-top: 8px;
  }

  .font-monospace {
    font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  }

  .execution-error-text {
    max-width: 420px;
    white-space: normal;
    line-height: 1.45;
  }
</style>
