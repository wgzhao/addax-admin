import { expect, test, type APIRequestContext } from '@playwright/test';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { apiLogin } from './helpers/auth';

const authHeaders = (token: string) => ({ Authorization: `Bearer ${token}` });
const artifactDir = fileURLToPath(new URL('./artifacts', import.meta.url));

async function getSysConfig(
  request: APIRequestContext,
  token: string
): Promise<Record<string, string>> {
  const res = await request.get('/api/v1/settings/sys-config', { headers: authHeaders(token) });
  expect(res.ok()).toBeTruthy();
  return (await res.json()) as Record<string, string>;
}

async function saveSysConfig(
  request: APIRequestContext,
  token: string,
  payload: Record<string, string>
): Promise<void> {
  const res = await request.post('/api/v1/settings/sys-config', {
    headers: authHeaders(token),
    data: payload,
  });
  expect(res.ok(), await res.text()).toBeTruthy();
}

async function nodeSnapshot(
  request: APIRequestContext,
  token: string,
  host: string
): Promise<{ weight: number | null; concurrentLimit: number | null }> {
  const res = await request.get('/api/v1/cluster/nodes', { headers: authHeaders(token) });
  expect(res.ok()).toBeTruthy();
  const body = (await res.json()) as {
    nodes?: Array<{ host: string; weight: number; concurrentLimit: number }>;
  };
  const node = (body.nodes ?? []).find(item => item.host === host);
  return { weight: node?.weight ?? null, concurrentLimit: node?.concurrentLimit ?? null };
}

test('系统配置按主机设置节点权重并实时生效', async ({ page, request }) => {
  test.setTimeout(120_000);
  await page.setViewportSize({ width: 1440, height: 1000 });
  const token = await apiLogin(request);
  const original = await getSysConfig(request, token);

  let host = '';
  await expect
    .poll(
      async () => {
        const nodesRes = await request.get('/api/v1/cluster/nodes', {
          headers: authHeaders(token),
        });
        const nodesBody = (await nodesRes.json()) as { nodes?: Array<{ host: string }> };
        host = nodesBody.nodes?.[0]?.host ?? '';
        return host;
      },
      { timeout: 30_000 }
    )
    .not.toBe('');

  try {
    // Baseline: base limit 30, host weight 0.5 => effective limit 15.
    await saveSysConfig(request, token, {
      ...original,
      CONCURRENT_LIMIT: '30',
      NODE_WEIGHTS: JSON.stringify({ [host!]: 0.5 }),
    });
    await expect
      .poll(() => nodeSnapshot(request, token, host!))
      .toMatchObject({ weight: 0.5, concurrentLimit: 15 });

    await page.goto('/sys-settings');
    await expect(page.getByRole('heading', { name: '执行并发' })).toBeVisible({ timeout: 20_000 });

    const row = page.locator('.node-weight-row').filter({ hasText: host! });
    await expect(row).toBeVisible();
    await expect(row.locator('.node-weight-state')).toContainText('在线');
    await expect(row.locator('.node-weight-state')).toContainText('当前权重 0.5');
    await expect(row.locator('.node-weight-state')).toContainText('并发 15');
    await expect(row.locator('input')).toHaveValue('0.5');

    // Valid live update: 0.4 * 30 => 12.
    await row.locator('input').fill('0.4');
    await expect(page.getByText('1 项待保存')).toBeVisible();
    await page.getByRole('button', { name: '保存配置' }).click();
    await expect(page.getByText('系统配置保存成功')).toBeVisible({ timeout: 20_000 });

    await expect
      .poll(async () => JSON.parse((await getSysConfig(request, token)).NODE_WEIGHTS))
      .toEqual({ [host!]: 0.4 });
    await expect
      .poll(() => nodeSnapshot(request, token, host!))
      .toMatchObject({ weight: 0.4, concurrentLimit: 12 });

    // Invalid weight is rejected by the form and never reaches the API.
    await row.locator('input').fill('1.5');
    await page.getByRole('button', { name: '保存配置' }).click();
    await expect(page.getByText('权重需在 0 到 1 之间')).toBeVisible();
    await expect
      .poll(async () => JSON.parse((await getSysConfig(request, token)).NODE_WEIGHTS))
      .toEqual({ [host!]: 0.4 });
    await expect
      .poll(() => nodeSnapshot(request, token, host!))
      .toMatchObject({
        weight: 0.4,
        concurrentLimit: 12,
      });

    // Clearing the input removes the host entry and restores the env/default fallback (1.0).
    await row.locator('input').fill('');
    await page.getByRole('button', { name: '保存配置' }).click();
    await expect(page.getByText('系统配置保存成功')).toBeVisible({ timeout: 20_000 });
    await expect
      .poll(async () => JSON.parse((await getSysConfig(request, token)).NODE_WEIGHTS))
      .toEqual({});
    await expect
      .poll(() => nodeSnapshot(request, token, host!))
      .toMatchObject({ weight: 1, concurrentLimit: 30 });

    await page.reload();
    await expect(page.getByRole('heading', { name: '执行并发' })).toBeVisible({ timeout: 20_000 });
    const reloadedRow = page.locator('.node-weight-row').filter({ hasText: host! });
    await expect(reloadedRow.locator('input')).toHaveValue('');
    await expect(reloadedRow.locator('.node-weight-state')).toContainText('当前权重 1');
    await expect(reloadedRow.locator('.node-weight-state')).toContainText('并发 30');

    fs.mkdirSync(artifactDir, { recursive: true });
    const artifact = {
      host,
      checks: [
        'baseline weight 0.5 limit 15 shown in UI and cluster heartbeat',
        'saving 0.4 updated config, heartbeat weight and effective limit 12 without restart',
        'invalid weight 1.5 blocked by form and left stored config unchanged',
        'clearing the host weight removed NODE_WEIGHTS entry and restored fallback weight 1.0 limit 30',
      ],
      finalConfig: await getSysConfig(request, token),
      finalNode: await nodeSnapshot(request, token, host!),
    };
    fs.writeFileSync(
      path.join(artifactDir, 'sys-settings-node-weights.json'),
      JSON.stringify(artifact, null, 2)
    );
    await test.info().attach('sys-settings-node-weights', {
      body: JSON.stringify(artifact, null, 2),
      contentType: 'application/json',
    });
  } finally {
    await saveSysConfig(request, token, original);
  }
});
