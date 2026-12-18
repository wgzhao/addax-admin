import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises } from '@vue/test-utils';
import AddaxJob from '@/components/table/AddaxJob.vue';
import tableService from '@/service/table-service';
import { mountWithVuetify } from '../../helpers/mount';

const FIXED_SECURITY_BANNER =
  '密码不会出现在任何页面、复制内容和执行快照中；如需手工执行，请复制任务配置，把占位符替换为实际密码后使用';

vi.mock('vue-router', () => ({
  useRoute: () => ({ params: { tid: '42' } }),
}));

vi.mock('@/service/table-service', () => ({
  default: {
    fetchAddaxJob: vi.fn(),
  },
}));

vi.mock('@/stores/notifier', () => ({
  useNotifier: () => ({
    notify: vi.fn(),
  }),
}));

describe('AddaxJob', () => {
  const writeTextMock = vi.fn();

  beforeEach(() => {
    vi.clearAllMocks();
    writeTextMock.mockResolvedValue(undefined);
    Object.defineProperty(navigator, 'clipboard', {
      value: { writeText: writeTextMock },
      configurable: true,
    });
  });

  it('renders redacted execution snapshot state, banner, credential-free copy, and no export button', async () => {
    vi.mocked(tableService.fetchAddaxJob).mockResolvedValue({
      kind: 'snapshot',
      job: JSON.stringify({
        job: {
          content: {
            reader: { parameter: { username: 'src', password: '[REDACTED]' } },
            writer: { parameter: { username: 'dst', password: '[REDACTED]' } },
          },
        },
      }),
    });

    const wrapper = mountWithVuetify(AddaxJob, {
      global: {
        stubs: {
          JsonCode: {
            props: ['content'],
            template: '<pre class="json-code-stub">{{ content }}</pre>',
          },
        },
      },
    });
    await flushPromises();

    const text = wrapper.text();
    expect(text).toContain('最近执行快照（不可直接执行）');
    expect(text).toContain('执行快照 · 已脱敏');
    expect(text).toContain(FIXED_SECURITY_BANNER);
    expect(text).not.toContain('导出');
    expect(text).not.toContain('下载');

    const copyBtn = wrapper.findAll('button').find(btn => btn.text().includes('复制'));
    expect(copyBtn).toBeDefined();
    await copyBtn!.trigger('click');

    expect(writeTextMock).toHaveBeenCalledTimes(1);
    const copied = writeTextMock.mock.calls[0][0] as string;
    expect(copied).toContain('[REDACTED]');
    expect(copied).not.toContain('${__ADDAX_SOURCE_PASSWORD__}');
    expect(copied).not.toContain('TopSecret');
  });

  it('renders placeholder template state when table has never executed', async () => {
    vi.mocked(tableService.fetchAddaxJob).mockResolvedValue({
      kind: 'template',
      job: JSON.stringify({
        job: {
          content: {
            reader: { parameter: { username: 'src', password: '${__ADDAX_SOURCE_PASSWORD__}' } },
            writer: { parameter: { username: 'dst', password: '${__ADDAX_TARGET_PASSWORD__}' } },
          },
        },
      }),
    });

    const wrapper = mountWithVuetify(AddaxJob, {
      global: {
        stubs: {
          JsonCode: {
            props: ['content'],
            template: '<pre class="json-code-stub">{{ content }}</pre>',
          },
        },
      },
    });
    await flushPromises();

    const text = wrapper.text();
    expect(text).toContain('采集任务配置（模板）');
    expect(text).toContain('任务模板 · 含占位符');
    expect(text).toContain(
      '当前展示按需生成的采集任务模板（该表暂无执行快照）；密码位置保留 ${__ADDAX_SOURCE_PASSWORD__} / ${__ADDAX_TARGET_PASSWORD__} 占位符，手工执行前请替换为实际密码。'
    );
    expect(text).toContain(FIXED_SECURITY_BANNER);
    expect(text).not.toContain('导出');
    expect(text).not.toContain('下载');

    const copyBtn = wrapper.findAll('button').find(btn => btn.text().includes('复制'));
    expect(copyBtn).toBeDefined();
    await copyBtn!.trigger('click');

    expect(writeTextMock).toHaveBeenCalledTimes(1);
    const copied = writeTextMock.mock.calls[0][0] as string;
    expect(copied).toContain('${__ADDAX_SOURCE_PASSWORD__}');
    expect(copied).toContain('${__ADDAX_TARGET_PASSWORD__}');
    expect(copied).not.toContain('TopSecret');
  });

  it('surfaces backend Chinese actionable error message cleanly when loading fails', async () => {
    const backendMsg =
      '检测到历史插件配置包含与源/目标端密码不一致的敏感键 [reader_plugin_config.password]，请清除后重新保存。';
    vi.mocked(tableService.fetchAddaxJob).mockRejectedValue(new Error(backendMsg));

    const wrapper = mountWithVuetify(AddaxJob, {
      global: {
        stubs: {
          JsonCode: {
            props: ['content'],
            template: '<pre class="json-code-stub">{{ content }}</pre>',
          },
        },
      },
    });
    await flushPromises();

    const text = wrapper.text();
    expect(text).toContain('配置加载失败');
    expect(text).toContain(backendMsg);
  });
});
