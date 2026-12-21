<template>
  <div class="page-shell status-page">
    <PageHeader title="系统状态" subtitle="节点、队列、凭据加密与调度健康度；每 15 秒自动刷新。">
      <v-btn
        variant="tonal"
        size="small"
        :loading="loading"
        prepend-icon="mdi-refresh"
        @click="refresh"
      >
        刷新
      </v-btn>
    </PageHeader>

    <ErrorState v-if="error" :message="error" @retry="refresh" />

    <section class="status-hero" :class="`status-hero--${overall.tone}`">
      <div class="status-hero-icon">
        <v-icon size="24">{{ overall.icon }}</v-icon>
      </div>
      <div class="status-hero-copy">
        <div class="status-hero-title">{{ overall.label }}</div>
        <div class="status-hero-sub">{{ overall.message }}</div>
      </div>
      <div class="status-hero-meta">
        <span>最近更新 {{ updatedAt || '—' }}</span>
        <span v-if="cluster">主节点 {{ cluster.masterInstanceId || '—' }}</span>
      </div>
    </section>

    <div class="status-grid">
      <SectionCard title="集群节点" subtitle="心跳超过 30 秒视为离线" icon="mdi-server-network">
        <v-alert
          v-if="authStore.isAdmin && hasFingerprintDrift"
          type="error"
          variant="tonal"
          density="compact"
          class="mb-3"
          icon="mdi-alert-decagram-outline"
        >
          检测到多节点密钥指纹不一致（HA 轮换漂移）：请确认所有节点均已同步最新的
          <code>ADDAX_SECRET_KEY</code> 并重启。
        </v-alert>
        <SkeletonBlock v-if="loading && !cluster" :height="120" />
        <div v-else-if="cluster?.nodes?.length" class="node-list">
          <div v-for="node in cluster.nodes" :key="node.instanceId" class="node-row">
            <span class="node-dot" :class="{ 'node-dot--offline': !node.online }" />
            <div class="node-copy">
              <div class="node-host">{{ node.host }}</div>
              <div class="node-meta">
                {{ roleLabel(node.role) }} · 并发 {{ node.running }}/{{ node.concurrentLimit }} ·
                权重 {{ node.weight }}
                <template v-if="authStore.isAdmin && node.secretKeyFingerprint">
                  · 指纹 <code>{{ node.secretKeyFingerprint }}</code>
                </template>
              </div>
            </div>
            <div class="d-flex align-center ga-1">
              <v-chip
                v-if="authStore.isAdmin && isNodeDrifted(node)"
                size="x-small"
                color="error"
                variant="flat"
              >
                指纹漂移
              </v-chip>
              <v-chip size="x-small" :color="node.online ? 'success' : 'error'" variant="tonal">
                {{ node.online ? '在线' : '离线' }}
              </v-chip>
            </div>
          </div>
        </div>
        <div v-else class="status-empty">暂无节点数据</div>
      </SectionCard>

      <SectionCard title="队列与调度" subtitle="当前队列与数据库待处理任务" icon="mdi-tray-full">
        <SkeletonBlock v-if="loading && !queue" :height="120" />
        <div v-else-if="queueEntries.length" class="kv-list">
          <div v-for="item in queueEntries" :key="item.key" class="kv-row">
            <span class="kv-key">{{ item.key }}</span>
            <span class="kv-value">{{ item.value }}</span>
          </div>
        </div>
        <div v-else class="status-empty">暂无队列数据</div>
      </SectionCard>

      <SectionCard title="运行概况" subtitle="当前业务日采集表状态" icon="mdi-chart-donut">
        <SkeletonBlock v-if="loading && !summary" :height="120" />
        <div v-else-if="summary" class="kv-list">
          <div class="kv-row">
            <span class="kv-key">今日采集表</span>
            <span class="kv-value">{{ doneCount }}/{{ tableTotal }}</span>
          </div>
          <div class="kv-row">
            <span class="kv-key">失败表</span>
            <span class="kv-value" :class="{ 'kv-value--bad': failedCount > 0 }">
              {{ failedCount }}
            </span>
          </div>
          <div class="kv-row">
            <span class="kv-key">采集源</span>
            <span class="kv-value">{{ summary.allDbSourceCount }}</span>
          </div>
          <div class="kv-row">
            <span class="kv-key">累计业务日</span>
            <span class="kv-value">{{ summary.totalDays }}</span>
          </div>
        </div>
        <div v-else class="status-empty">暂无运行数据</div>
      </SectionCard>

      <SectionCard title="服务信息" subtitle="版本、构建与运行环境" icon="mdi-information-outline">
        <div class="kv-list">
          <div class="kv-row">
            <span class="kv-key">前端版本</span>
            <span class="kv-value">v{{ APP_VERSION }}</span>
          </div>
          <div class="kv-row">
            <span class="kv-key">构建</span>
            <span class="kv-value">{{ APP_BUILD_SHA }}</span>
          </div>
          <div class="kv-row">
            <span class="kv-key">环境</span>
            <span class="kv-value">{{ APP_ENV_LABEL }}</span>
          </div>
          <div class="kv-row">
            <span class="kv-key">许可</span>
            <span class="kv-value">{{ APP_LICENSE }}</span>
          </div>
        </div>
      </SectionCard>

      <SectionCard
        v-if="authStore.isAdmin"
        class="status-card--wide"
        title="凭据加密状态"
        subtitle="仅管理员可见 · 零解密前缀统计与多节点密钥指纹一致性"
        icon="mdi-shield-key-outline"
      >
        <SkeletonBlock v-if="loading && !encryptionStatus" :height="140" />
        <div v-else-if="encryptionStatus" class="encryption-panel">
          <v-alert
            v-if="hasFingerprintDrift"
            type="error"
            variant="tonal"
            density="compact"
            icon="mdi-alert-decagram-outline"
          >
            <strong>HA 密钥指纹漂移告警：</strong>在线节点检测到多个不同密钥指纹（{{
              distinctOnlineFingerprints.join(' / ')
            }}），轮换尚未全集群同步，请同步所有节点的 <code>ADDAX_SECRET_KEY</code> 后重启。
          </v-alert>

          <v-alert
            v-if="pendingSecretCount > 0"
            type="warning"
            variant="tonal"
            density="compact"
            icon="mdi-key-change"
          >
            <div>
              检测到 <strong>{{ pendingSecretCount }}</strong> 条凭据待迁移、待轮换或格式异常。
              请在确认无旧版本节点在线后执行以下命令完成幂等加密/轮换：
            </div>
            <div class="cmd-list mt-2">
              <div class="cmd-row">
                <span class="cmd-label">主机部署</span>
                <code class="cmd-code">{{ encryptionStatus.commands.host }}</code>
                <v-btn
                  size="x-small"
                  variant="tonal"
                  prepend-icon="mdi-content-copy"
                  @click="copyCommand(encryptionStatus.commands.host)"
                >
                  复制
                </v-btn>
              </div>
              <div class="cmd-row">
                <span class="cmd-label">Docker</span>
                <code class="cmd-code">{{ encryptionStatus.commands.docker }}</code>
                <v-btn
                  size="x-small"
                  variant="tonal"
                  prepend-icon="mdi-content-copy"
                  @click="copyCommand(encryptionStatus.commands.docker)"
                >
                  复制
                </v-btn>
              </div>
            </div>
          </v-alert>

          <v-alert
            v-if="encryptionStatus.legacyPluginSecretTableCount > 0"
            type="warning"
            variant="tonal"
            density="compact"
            icon="mdi-table-alert"
          >
            <div class="d-flex align-center justify-space-between flex-wrap ga-2">
              <span>
                检测到
                <strong>{{ encryptionStatus.legacyPluginSecretTableCount }}</strong>
                张采集表的 <code>reader_plugin_config</code> /
                <code>writer_plugin_config</code> 仍包含历史敏感键，请逐表移除敏感键并重新保存。
              </span>
              <v-btn
                size="small"
                color="warning"
                variant="flat"
                prepend-icon="mdi-filter-outline"
                @click="goToLegacyPluginSecretTables"
              >
                查看受影响采集表
              </v-btn>
            </div>
          </v-alert>

          <v-alert
            v-if="encryptionStatus.lastAutoMigration?.blockedReason"
            type="error"
            variant="tonal"
            density="compact"
          >
            启动自动迁移已拒绝：{{ encryptionStatus.lastAutoMigration.blockedReason }}
          </v-alert>

          <div class="kv-list">
            <div class="kv-row">
              <span class="kv-key">当前主密钥指纹 (activeKeyFingerprint)</span>
              <span class="kv-value ds-mono-text">{{ encryptionStatus.activeKeyFingerprint }}</span>
            </div>
            <div class="kv-row">
              <span class="kv-key">上一代旧密钥 (ADDAX_SECRET_KEY_PREVIOUS)</span>
              <span class="kv-value ds-mono-text">
                {{
                  encryptionStatus.previousKeyConfigured
                    ? `已配置 (${encryptionStatus.previousKeyFingerprint})`
                    : '未配置'
                }}
              </span>
            </div>
            <div class="kv-row">
              <span class="kv-key">启动自动迁移开关 (ADDAX_SECRET_AUTO_MIGRATE)</span>
              <span class="kv-value">
                {{ encryptionStatus.autoMigrateEnabled ? '已开启' : '关闭（推荐）' }}
              </span>
            </div>
            <div class="kv-row">
              <span class="kv-key">采集表插件配置含历史敏感键</span>
              <span
                class="kv-value"
                :class="{ 'kv-value--bad': encryptionStatus.legacyPluginSecretTableCount > 0 }"
              >
                {{ encryptionStatus.legacyPluginSecretTableCount }} 张
              </span>
            </div>
          </div>

          <v-table density="compact" class="encryption-table">
            <thead>
              <tr>
                <th>存储对象</th>
                <th class="text-right">含凭据总数</th>
                <th class="text-right">当前密钥</th>
                <th class="text-right">旧密钥</th>
                <th class="text-right">未知指纹</th>
                <th class="text-right">历史 v1</th>
                <th class="text-right">明文</th>
                <th class="text-right">格式异常</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in bucketRows" :key="row.label">
                <td>{{ row.label }}</td>
                <td class="text-right">{{ row.stats.totalWithSecret }}</td>
                <td class="text-right text-success">{{ row.stats.currentKeyCount }}</td>
                <td class="text-right" :class="{ 'text-warning': row.stats.previousKeyCount > 0 }">
                  {{ row.stats.previousKeyCount }}
                </td>
                <td class="text-right" :class="{ 'text-error': row.stats.otherKeyCount > 0 }">
                  {{ row.stats.otherKeyCount }}
                </td>
                <td class="text-right" :class="{ 'text-warning': row.stats.legacyV1Count > 0 }">
                  {{ row.stats.legacyV1Count }}
                </td>
                <td class="text-right" :class="{ 'text-warning': row.stats.plaintextCount > 0 }">
                  {{ row.stats.plaintextCount }}
                </td>
                <td class="text-right" :class="{ 'text-error': row.stats.invalidFormatCount > 0 }">
                  {{ row.stats.invalidFormatCount }}
                </td>
              </tr>
            </tbody>
          </v-table>
        </div>
        <div v-else class="status-empty">暂无凭据加密状态数据</div>
      </SectionCard>
    </div>
  </div>
</template>

<script setup lang="ts">
  import { computed, onBeforeUnmount, onMounted, ref } from 'vue';
  import { useRouter } from 'vue-router';
  import PageHeader from '@/components/PageHeader.vue';
  import SectionCard from '@/components/common/SectionCard.vue';
  import SkeletonBlock from '@/components/common/SkeletonBlock.vue';
  import ErrorState from '@/components/common/ErrorState.vue';
  import {
    clusterService,
    type ClusterStatus,
    type EncryptionStatus,
    type SecretBucketStats,
    type WorkerNode,
  } from '@/service/cluster-service';
  import taskService from '@/service/task-service';
  import { dashboardService } from '@/service/dashboard-service';
  import type { DashboardSummary } from '@/types/dashboard';
  import { APP_ENV_LABEL, APP_BUILD_SHA, APP_VERSION } from '@/config/version';
  import { APP_LICENSE } from '@/config/branding';
  import { useAuthStore } from '@/stores/auth';
  import { notify } from '@/stores/notifier';

  const router = useRouter();
  const authStore = useAuthStore();

  const cluster = ref<ClusterStatus | null>(null);
  const queue = ref<Record<string, unknown> | null>(null);
  const summary = ref<DashboardSummary | null>(null);
  const encryptionStatus = ref<EncryptionStatus | null>(null);
  const loading = ref(true);
  const error = ref<string | null>(null);
  const updatedAt = ref('');

  const doneCount = computed(() =>
    (summary.value?.ratios ?? []).reduce((sum, row) => sum + Number(row.done ?? 0), 0)
  );
  const failedCount = computed(() =>
    (summary.value?.ratios ?? []).reduce((sum, row) => sum + Number(row.failed ?? 0), 0)
  );
  const tableTotal = computed(() =>
    (summary.value?.ratios ?? []).reduce((sum, row) => sum + Number(row.total ?? 0), 0)
  );

  const bucketPending = (b: SecretBucketStats) =>
    b.previousKeyCount +
    b.otherKeyCount +
    b.legacyV1Count +
    b.plaintextCount +
    b.invalidFormatCount;

  const pendingSecretCount = computed(() => {
    const s = encryptionStatus.value;
    if (!s) return 0;
    return bucketPending(s.sources) + bucketPending(s.targets) + bucketPending(s.alertChannels);
  });

  const bucketRows = computed(() => {
    const s = encryptionStatus.value;
    if (!s) return [];
    return [
      { label: '采集源 (etl_source)', stats: s.sources },
      { label: '目标端 (etl_target)', stats: s.targets },
      { label: '告警通道 (alert_channel)', stats: s.alertChannels },
    ];
  });

  const distinctOnlineFingerprints = computed(() => {
    const fps = new Set<string>();
    for (const node of cluster.value?.nodes ?? []) {
      if (!node.online) continue;
      if (node.secretKeyFingerprint) {
        fps.add(node.secretKeyFingerprint);
      } else if (authStore.isAdmin && node.secretCipherVersion !== undefined) {
        fps.add('(旧版本/无指纹)');
      }
    }
    return Array.from(fps);
  });

  const hasFingerprintDrift = computed(() => {
    if (!authStore.isAdmin) return false;
    const onlineNodes = (cluster.value?.nodes ?? []).filter(n => n.online);
    if (distinctOnlineFingerprints.value.length > 1) return true;
    const expectedFp = encryptionStatus.value?.activeKeyFingerprint;
    if (expectedFp && onlineNodes.length > 0) {
      return onlineNodes.some(n => n.secretKeyFingerprint && n.secretKeyFingerprint !== expectedFp);
    }
    return false;
  });

  const isNodeDrifted = (node: WorkerNode): boolean => {
    if (!hasFingerprintDrift.value || !node.online) return false;
    const expectedFp = encryptionStatus.value?.activeKeyFingerprint;
    if (!node.secretKeyFingerprint) return true;
    if (expectedFp) return node.secretKeyFingerprint !== expectedFp;
    return true;
  };

  const copyCommand = async (cmd: string) => {
    try {
      await navigator.clipboard.writeText(cmd);
      notify('命令已复制到剪贴板', 'success');
    } catch {
      notify('复制失败，请手动复制', 'error');
    }
  };

  const goToLegacyPluginSecretTables = () => {
    router.push({ path: '/table', query: { hasLegacyPluginSecret: 'true' } });
  };

  const QUEUE_LABELS: Record<string, string> = {
    masterInstanceId: '主节点',
    isMaster: '是否主节点',
    queueSize: '队列长度',
    pendingInDatabase: '数据库待处理',
    runningInDatabase: '数据库运行中',
    runningTasks: '运行中任务',
    monitor: '队列监控',
    state: '调度状态',
  };

  const roleLabel = (role: string) => (role.includes('MASTER') ? '主节点' : '工作节点');

  const queueEntries = computed(() => {
    if (!queue.value) return [];
    return Object.entries(queue.value).map(([key, value]) => ({
      key: QUEUE_LABELS[key] || key,
      value:
        value === null || value === undefined
          ? '—'
          : typeof value === 'object'
            ? JSON.stringify(value)
            : String(value),
    }));
  });

  const overall = computed(() => {
    const nodes = cluster.value?.nodes ?? [];
    const offline = nodes.filter(node => !node.online).length;
    const queueSize = Number(queue.value?.queueSize ?? 0);
    if (error.value) {
      return {
        tone: 'critical',
        icon: 'mdi-alert-circle-outline',
        label: '状态未知',
        message: '部分状态数据加载失败，请重试或检查后端服务。',
      };
    }
    if (offline > 0 || failedCount.value > 0 || hasFingerprintDrift.value) {
      const reasons: string[] = [];
      if (offline > 0) reasons.push(`${offline} 个节点离线`);
      if (failedCount.value > 0) reasons.push(`${failedCount.value} 张采集表失败`);
      if (hasFingerprintDrift.value) reasons.push('检测到集群密钥指纹不一致');
      return {
        tone: 'warning',
        icon: 'mdi-alert-outline',
        label: '需要关注',
        message: `${reasons.join('，')}。`,
      };
    }
    return {
      tone: 'healthy',
      icon: 'mdi-check-circle-outline',
      label: '运行正常',
      message: `${nodes.length} 个节点在线，队列 ${queueSize} 个任务，今日采集 ${
        tableTotal.value > 0 ? `${doneCount.value}/${tableTotal.value}` : '暂无计划'
      }。`,
    };
  });

  const refresh = async () => {
    loading.value = true;
    error.value = null;
    const basePromises = [
      clusterService.getNodes(),
      taskService.getQueueStatus(),
      dashboardService.fetchSummary(),
    ] as const;

    const results = await Promise.allSettled(
      authStore.isAdmin
        ? [...basePromises, clusterService.getEncryptionStatus()]
        : [...basePromises]
    );
    const [clusterResult, queueResult, summaryResult, encryptionResult] = results;
    if (clusterResult.status === 'fulfilled') cluster.value = clusterResult.value as ClusterStatus;
    if (queueResult.status === 'fulfilled')
      queue.value = (queueResult.value ?? {}) as Record<string, unknown>;
    if (summaryResult.status === 'fulfilled')
      summary.value = summaryResult.value as DashboardSummary;
    if (encryptionResult && encryptionResult.status === 'fulfilled') {
      encryptionStatus.value = encryptionResult.value as EncryptionStatus;
    }

    const failures = results.filter(result => result.status === 'rejected');
    if (failures.length === results.length) {
      error.value = '状态数据加载失败，请检查后端服务。';
    } else if (failures.length > 0) {
      error.value = `部分状态数据加载失败（${failures.length} 项）。`;
    }
    updatedAt.value = new Date().toLocaleTimeString('zh-CN', {
      hour: '2-digit',
      minute: '2-digit',
    });
    loading.value = false;
  };

  let timer: number | undefined;
  onMounted(() => {
    void refresh();
    timer = window.setInterval(() => void refresh(), 15_000);
  });
  onBeforeUnmount(() => {
    if (timer) window.clearInterval(timer);
  });
</script>

<route lang="json">
{
  "meta": {
    "title": "系统状态",
    "icon": "mdi-heart-pulse",
    "requiresAuth": true,
    "navGroup": "collectRun",
    "navOrder": 40
  }
}
</route>

<style scoped>
  .status-hero {
    display: flex;
    align-items: center;
    gap: 14px;
    padding: 16px 18px;
    border: 1px solid var(--ds-border-default);
    border-radius: 12px;
    background: var(--ds-surface-raised);
  }

  .status-hero-icon {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    width: 42px;
    height: 42px;
    border-radius: 11px;
    flex: none;
  }

  .status-hero--healthy .status-hero-icon {
    background: rgba(var(--v-theme-success), 0.12);
    color: rgb(var(--v-theme-success));
  }

  .status-hero--warning .status-hero-icon {
    background: rgba(var(--v-theme-warning), 0.14);
    color: rgb(var(--v-theme-warning));
  }

  .status-hero--critical .status-hero-icon {
    background: rgba(var(--v-theme-error), 0.12);
    color: rgb(var(--v-theme-error));
  }

  .status-hero-copy {
    flex: 1 1 auto;
    min-width: 0;
  }

  .status-hero-title {
    font-size: 15px;
    font-weight: 700;
    color: rgb(var(--v-theme-on-surface));
  }

  .status-hero-sub {
    margin-top: 3px;
    font-size: 12px;
    color: var(--ds-text-2);
  }

  .status-hero-meta {
    display: flex;
    flex-direction: column;
    gap: 2px;
    font-size: 11px;
    color: var(--ds-text-3);
    text-align: right;
    white-space: nowrap;
  }

  .status-grid {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 12px;
  }

  .status-card--wide {
    grid-column: 1 / -1;
  }

  .encryption-panel {
    display: flex;
    flex-direction: column;
    gap: 12px;
  }

  .cmd-list {
    display: flex;
    flex-direction: column;
    gap: 6px;
  }

  .cmd-row {
    display: flex;
    align-items: center;
    gap: 8px;
    flex-wrap: wrap;
  }

  .cmd-label {
    font-size: 12px;
    font-weight: 600;
    min-width: 56px;
  }

  .cmd-code {
    flex: 1 1 auto;
    padding: 3px 8px;
    border-radius: 6px;
    background: rgba(var(--v-theme-on-surface), 0.06);
    font-size: 12px;
    word-break: break-all;
  }

  .encryption-table {
    font-size: 12px;
  }

  .node-list,
  .kv-list {
    display: flex;
    flex-direction: column;
    gap: 2px;
  }

  .node-row {
    display: flex;
    align-items: center;
    gap: 9px;
    padding: 7px 6px;
    border-radius: 7px;
  }

  .node-row:hover {
    background: rgba(var(--v-theme-on-surface), 0.03);
  }

  .node-dot {
    width: 8px;
    height: 8px;
    border-radius: 50%;
    background: rgb(var(--v-theme-success));
    flex: none;
  }

  .node-dot--offline {
    background: rgb(var(--v-theme-error));
  }

  .node-copy {
    flex: 1 1 auto;
    min-width: 0;
  }

  .node-host {
    font-size: 12px;
    font-weight: 600;
    color: rgb(var(--v-theme-on-surface));
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  .node-meta {
    margin-top: 1px;
    font-size: 11px;
    color: var(--ds-text-3);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  .kv-row {
    display: flex;
    align-items: baseline;
    justify-content: space-between;
    gap: 16px;
    padding: 7px 6px;
    font-size: 12px;
    border-bottom: 1px solid var(--ds-border-subtle);
  }

  .kv-row:last-child {
    border-bottom: none;
  }

  .kv-key {
    color: var(--ds-text-2);
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .kv-value {
    color: rgb(var(--v-theme-on-surface));
    font-weight: 600;
    font-variant-numeric: tabular-nums;
    white-space: nowrap;
  }

  .kv-value--bad {
    color: rgb(var(--v-theme-error));
  }

  .status-empty {
    padding: 24px 8px;
    text-align: center;
    font-size: 12px;
    color: var(--ds-text-3);
  }

  @media (max-width: 960px) {
    .status-grid {
      grid-template-columns: 1fr;
    }

    .status-hero {
      flex-wrap: wrap;
    }

    .status-hero-meta {
      text-align: left;
    }
  }
</style>
