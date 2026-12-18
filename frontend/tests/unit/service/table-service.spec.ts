import { beforeEach, describe, expect, it, vi } from 'vitest';

const { getMock, postMock } = vi.hoisted(() => ({
  getMock: vi.fn(),
  postMock: vi.fn(),
}));

vi.mock('@/utils/requests', () => ({
  default: {
    get: getMock,
    post: postMock,
    put: vi.fn(),
    delete: vi.fn(),
    patch: vi.fn(),
  },
}));

import tableService, { TABLE_REFRESH_TIMEOUT_MS } from '@/service/table-service';

describe('tableService.updateSchema', () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it('uses an extended timeout (> 5000ms) for single-table schema refresh', async () => {
    const dto = {
      success: true,
      message: 'Table resources refreshed successfully ',
      durationSeconds: 0,
    };
    postMock.mockResolvedValue(dto);

    const res = await tableService.updateSchema({ tid: 42 });

    expect(res).toEqual(dto);
    expect(TABLE_REFRESH_TIMEOUT_MS).toBeGreaterThan(5000);
    expect(postMock).toHaveBeenCalledWith(
      '/tables/42/actions/refresh',
      {},
      { timeout: TABLE_REFRESH_TIMEOUT_MS }
    );
  });

  it('allows overriding single-table refresh timeout explicitly', async () => {
    postMock.mockResolvedValue({ success: true, message: 'ok', durationSeconds: 1 });

    await tableService.updateSchema({ tid: 42, timeout: 120000 });

    expect(postMock).toHaveBeenCalledWith('/tables/42/actions/refresh', {}, { timeout: 120000 });
  });

  it('posts to the batch refresh endpoint with mode query param when tid is absent', async () => {
    postMock.mockResolvedValue('');

    await tableService.updateSchema({ mode: 'need' });

    expect(postMock).toHaveBeenCalledWith(
      '/tables/actions/refresh',
      {},
      { params: { mode: 'need' } }
    );
  });
});

describe('tableService.fetchAddaxJob & legacy plugin filter', () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it('returns typed AddaxJobView from /tables/{id}/addax-job', async () => {
    const view = { kind: 'template' as const, job: '{"job":{}}' };
    getMock.mockResolvedValue(view);

    const res = await tableService.fetchAddaxJob(99);

    expect(res).toEqual(view);
    expect(getMock).toHaveBeenCalledWith('/tables/99/addax-job');
  });

  it('passes hasLegacyPluginSecret query parameter to /tables', async () => {
    getMock.mockResolvedValue({ content: [], totalElements: 0 });

    await tableService.fetchTableList(0, 20, {
      q: '',
      statuses: [],
      scope: 'ACTIVE',
      sourceIds: [],
      sourceEnabled: 'ANY',
      targetIds: [],
      targetDb: '',
      targetEnabled: 'ANY',
      writeModes: [],
      schemaModes: [],
      durationFrom: null,
      durationTo: null,
      endFrom: null,
      endTo: null,
      createdFrom: null,
      createdTo: null,
      updatedFrom: null,
      updatedTo: null,
      hasLegacyPluginSecret: true,
    });

    expect(getMock).toHaveBeenCalledWith(
      '/tables',
      expect.objectContaining({
        page: 0,
        pageSize: 20,
        hasLegacyPluginSecret: true,
      })
    );
  });
});
