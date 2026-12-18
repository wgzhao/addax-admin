import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import StatusView from '@/views/status.vue';
import { clusterService } from '@/service/cluster-service';
import taskService from '@/service/task-service';
import { dashboardService } from '@/service/dashboard-service';
import { useAuthStore } from '@/stores/auth';
import { mountWithVuetify, testVuetify } from '../helpers/mount';

const pushMock = vi.fn();

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: pushMock }),
}));

vi.mock('@/service/cluster-service', () => ({
  clusterService: {
    getNodes: vi.fn(),
    getEncryptionStatus: vi.fn(),
  },
}));

vi.mock('@/service/task-service', () => ({
  default: {
    getQueueStatus: vi.fn(),
  },
}));

vi.mock('@/service/dashboard-service', () => ({
  dashboardService: {
    fetchSummary: vi.fn(),
  },
}));

vi.mock('@/stores/notifier', () => ({
  notify: vi.fn(),
}));

const emptyBucket = {
  totalWithSecret: 1,
  currentKeyCount: 1,
  previousKeyCount: 0,
  otherKeyCount: 0,
  legacyV1Count: 0,
  plaintextCount: 0,
  invalidFormatCount: 0,
};

describe('status.vue credential encryption RBAC', () => {
  beforeEach(() => {
    vi.useFakeTimers();
    vi.clearAllMocks();
    vi.mocked(taskService.getQueueStatus).mockResolvedValue({ queueSize: 0 });
    vi.mocked(dashboardService.fetchSummary).mockResolvedValue({
      ratios: [{ done: 5, failed: 0, total: 5 }],
      allDbSourceCount: 2,
      totalDays: 10,
    } as any);
  });

  afterEach(() => {
    vi.useRealTimers();
  });

  it('never renders encryption card and never requests /system/encryption-status for non-admin on mount or poll', async () => {
    const pinia = createPinia();
    setActivePinia(pinia);
    const authStore = useAuthStore();
    authStore.role = 'user';

    vi.mocked(clusterService.getNodes).mockResolvedValue({
      nodes: [
        {
          instanceId: 'inst-1',
          host: 'worker-1',
          role: 'MASTER/WORKER',
          running: 0,
          availableSlots: 4,
          concurrentLimit: 4,
          weight: 1,
          sourceRunning: {},
          lastSeen: '2026-12-18T10:00:00Z',
          online: true,
        },
      ],
      masterInstanceId: 'inst-1',
      totalNodes: 1,
      timestamp: '2026-12-18T10:00:00Z',
    });

    const wrapper = mountWithVuetify(StatusView, {
      global: {
        plugins: [testVuetify(), pinia],
      },
    });
    await flushPromises();

    expect(wrapper.text()).toContain('集群节点');
    expect(wrapper.text()).not.toContain('凭据加密状态');
    expect(wrapper.text()).not.toContain('activeKeyFingerprint');
    expect(clusterService.getNodes).toHaveBeenCalledTimes(1);
    expect(clusterService.getEncryptionStatus).toHaveBeenCalledTimes(0);

    // Advance one full 15s polling interval and verify non-admin still never calls /system/encryption-status.
    vi.advanceTimersByTime(15_000);
    await flushPromises();
    expect(clusterService.getNodes).toHaveBeenCalledTimes(2);
    expect(clusterService.getEncryptionStatus).toHaveBeenCalledTimes(0);

    // Trigger manual refresh button as well.
    const refreshBtn = wrapper.findAll('button').find(btn => btn.text().includes('刷新'));
    expect(refreshBtn).toBeDefined();
    await refreshBtn!.trigger('click');
    await flushPromises();
    expect(clusterService.getNodes).toHaveBeenCalledTimes(3);
    expect(clusterService.getEncryptionStatus).toHaveBeenCalledTimes(0);

    wrapper.unmount();
  });

  it('renders encryption card, HA drift warning, and legacy plugin table link for admin', async () => {
    const pinia = createPinia();
    setActivePinia(pinia);
    const authStore = useAuthStore();
    authStore.role = 'admin';

    vi.mocked(clusterService.getNodes).mockResolvedValue({
      nodes: [
        {
          instanceId: 'inst-1',
          host: 'node-1',
          role: 'MASTER/WORKER',
          running: 1,
          availableSlots: 3,
          concurrentLimit: 4,
          weight: 1,
          sourceRunning: {},
          lastSeen: '2026-12-18T10:00:00Z',
          online: true,
          secretKeyFingerprint: 'fp111111',
          secretCipherVersion: 2,
        },
        {
          instanceId: 'inst-2',
          host: 'node-2',
          role: 'WORKER',
          running: 0,
          availableSlots: 4,
          concurrentLimit: 4,
          weight: 1,
          sourceRunning: {},
          lastSeen: '2026-12-18T10:00:00Z',
          online: true,
          secretKeyFingerprint: 'fp222222',
          secretCipherVersion: 2,
        },
      ],
      masterInstanceId: 'inst-1',
      totalNodes: 2,
      timestamp: '2026-12-18T10:00:00Z',
    });

    vi.mocked(clusterService.getEncryptionStatus).mockResolvedValue({
      activeKeyFingerprint: 'fp111111',
      previousKeyConfigured: true,
      previousKeyFingerprint: 'fp000000',
      autoMigrateEnabled: false,
      sources: { ...emptyBucket, plaintextCount: 1 },
      targets: emptyBucket,
      alertChannels: emptyBucket,
      legacyPluginSecretTableCount: 2,
      lastAutoMigration: null,
      commands: {
        host: 'bin/service.sh rotate-secrets --apply',
        docker: 'docker compose exec app addax-rotate-secrets --apply',
      },
    });

    const wrapper = mountWithVuetify(StatusView, {
      global: {
        plugins: [testVuetify(), pinia],
      },
    });
    await flushPromises();

    expect(clusterService.getEncryptionStatus).toHaveBeenCalledTimes(1);
    const text = wrapper.text();
    expect(text).toContain('凭据加密状态');
    expect(text).toContain('fp111111');
    expect(text).toContain('HA 密钥指纹漂移告警');
    expect(text).toContain('指纹漂移');
    expect(text).toContain('bin/service.sh rotate-secrets --apply');
    expect(text).toContain('查看受影响采集表');

    wrapper.unmount();
  });
});
