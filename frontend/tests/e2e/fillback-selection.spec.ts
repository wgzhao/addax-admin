import { test, expect, type APIRequestContext } from '@playwright/test';
import dayjs from 'dayjs';
import { apiLogin } from './helpers/auth';

/**
 * 补数 tab 的「已选日期」只能是用户自己选的日期，不能是上一批补数的日期。
 *
 * 回归场景：先补一天，成功后重新进入页面（刷新或清空后），旧实现把上一批的日期回填进已选日期，
 * 于是页面上显示「已选 1 天」并准备再次提交；队列只对「等待中/运行中」去重，已经成功的日期会被
 * 重新执行一次。修复后：进度面板照常展示上一批日期，已选日期为空；用户重新选择的日期如果已有
 * 成功采集记录，会先提示，再在提交前弹出确认；失败/取消的日期可以通过「重试失败日期」显式载入。
 *
 * 该用例不写库：补数三个接口用 route 拦截，鉴权和表详情走真实后端，因此可重复执行。
 */

const DAYS_AGO = dayjs().subtract(3, 'day');
const BATCH_DATE = DAYS_AGO.format('YYYY-MM-DD');
const DAY_LABEL = `${DAYS_AGO.year()}年${DAYS_AGO.month() + 1}月${DAYS_AGO.date()}日`;

interface TableRow {
  id: number;
  targetDb: string;
  targetTable: string;
}

interface FillbackItem {
  date: string;
  status: 'completed' | 'failed';
}

const envelope = (data: unknown) => ({ code: 0, message: 'success', data });

async function listTables(request: APIRequestContext, token: string): Promise<TableRow[]> {
  const res = await request.get('/api/v1/tables?page=0&pageSize=5', {
    headers: { Authorization: `Bearer ${token}` },
  });
  expect(res.ok()).toBeTruthy();
  return (await res.json()).content as TableRow[];
}

function progressPayload(table: TableRow, items: FillbackItem[], batchId: string) {
  const count = (status: string) => items.filter(item => item.status === status).length;
  return {
    found: true,
    batchId,
    tid: table.id,
    table: `${table.targetDb}.${table.targetTable}`,
    supported: true,
    reason: null,
    retired: false,
    sourceEnabled: true,
    tableStatus: 'N',
    maxDate: dayjs().format('YYYY-MM-DD'),
    startDate: items[0]?.date ?? null,
    endDate: items[0]?.date ?? null,
    submitter: 'admin',
    submittedAt: dayjs().subtract(1, 'day').toISOString(),
    requestedCount: items.length,
    state: count('failed') > 0 ? 'FAILED' : 'COMPLETED',
    counts: {
      total: items.length,
      pending: 0,
      running: 0,
      completed: count('completed'),
      failed: count('failed'),
      cancelled: 0,
      unresolved: 0,
    },
    items: items.map(item => ({
      date: item.date,
      status: item.status,
      attempts: 1,
      maxAttempts: 3,
      lastError: item.status === 'failed' ? 'connect timed out' : null,
      queueId: 1,
      createdAt: dayjs().subtract(1, 'day').toISOString(),
      startedAt: dayjs().subtract(1, 'day').toISOString(),
      finishedAt: dayjs().subtract(1, 'day').toISOString(),
    })),
  };
}

/** Mock the three fillback endpoints; capture the submit body. */
async function mockFillback(
  page: import('@playwright/test').Page,
  table: TableRow,
  items: FillbackItem[]
): Promise<() => { tids: number[]; dates?: string[] } | null> {
  await page.route(`**/api/v1/tasks/${table.id}/fillback/progress*`, route =>
    route.fulfill({
      json: envelope(progressPayload(table, items, '11111111-2222-3333-4444-555555555555')),
    })
  );

  // Default: no durable history. Tests that assert the history card register their own route after
  // this one, which takes precedence in Playwright's route matching.
  await page.route(`**/api/v1/tasks/${table.id}/fillback/history*`, route =>
    route.fulfill({ json: envelope({ tid: table.id, entries: [] }) })
  );

  // A completed batch date has a successful execution; a failed one does not, so only the former
  // is reported as collected.
  const collected = new Set(items.filter(item => item.status === 'completed').map(i => i.date));
  await page.route(`**/api/v1/tasks/${table.id}/fillback/collected*`, route => {
    const requested = (new URL(route.request().url()).searchParams.get('dates') ?? '').split(',');
    route.fulfill({
      json: envelope({
        tid: table.id,
        dates: requested
          .filter(date => collected.has(date))
          .map(date => ({ date, lastSuccessAt: dayjs().subtract(1, 'day').toISOString() })),
      }),
    });
  });

  let submitted: { tids: number[]; dates?: string[] } | null = null;
  await page.route('**/api/v1/tasks/fillback', route => {
    submitted = route.request().postDataJSON();
    const dates = submitted?.dates ?? [];
    route.fulfill({
      json: envelope({
        batchId: '99999999-8888-7777-6666-555555555555',
        submittedAt: dayjs().toISOString(),
        totalEnqueued: dates.length,
        skipped: 0,
        details: [
          {
            tid: table.id,
            table: `${table.targetDb}.${table.targetTable}`,
            dates,
            enqueued: dates.length,
            skipped: false,
            reason: null,
          },
        ],
      }),
    });
  });

  return () => submitted;
}

test('fillback tab keeps the last batch out of the selection and confirms a repeat', async ({
  page,
  request,
}) => {
  const token = await apiLogin(request);
  const tables = await listTables(request, token);
  expect(tables.length, 'expected at least one collection table').toBeGreaterThan(0);
  const table = tables[0];

  const submitted = await mockFillback(page, table, [{ date: BATCH_DATE, status: 'completed' }]);

  await page.goto(`/table/detail/${table.id}`);
  await page.getByRole('tab', { name: '补数' }).click();

  // The batch is visible in the progress card...
  await expect(page.getByText(BATCH_DATE, { exact: true })).toBeVisible({ timeout: 20_000 });
  await expect(page.getByText('成功', { exact: true })).toBeVisible();
  // ...while the selection is empty: nothing was copied into it.
  await expect(page.getByText(/已选日期（/)).toHaveCount(0);
  await expect(page.getByText('共 0 天 × 1 张表 = 0 个任务')).toBeVisible();

  // Re-pick the date that already succeeded.
  await page.locator(`.fillback-picker button[aria-label^="${DAY_LABEL}"]`).click();
  await page.getByRole('button', { name: '添加' }).click();
  await expect(page.getByText('已选日期（1 天）')).toBeVisible();
  await expect(page.getByText(`下列已选日期已有成功采集记录：${BATCH_DATE}`)).toBeVisible();

  // Submitting asks first; nothing is sent before the confirmation.
  await page.getByRole('button', { name: '开始补数' }).click();
  const dialog = page.getByRole('dialog').filter({ hasText: '确认重复补采' });
  await expect(dialog).toBeVisible();
  await expect(dialog.getByText(BATCH_DATE, { exact: false })).toBeVisible();
  expect(submitted(), 'no submission before confirmation').toBeNull();

  await dialog.getByRole('button', { name: '继续补采' }).click();
  await expect(page.getByText('补数任务已提交 1 个')).toBeVisible();
  expect(submitted()?.tids).toEqual([table.id]);
  expect(submitted()?.dates).toEqual([BATCH_DATE]);

  const summary = [
    `tid=${table.id} ${table.targetDb}.${table.targetTable}`,
    `previous batch date=${BATCH_DATE} shown in progress only; selection stayed empty`,
    `re-picked ${BATCH_DATE} → warning shown → confirmation required → submitted ${JSON.stringify(submitted())}`,
  ].join('\n');
  console.log(`[fillback-selection]\n${summary}`);
  await test.info().attach('fillback-selection-summary', {
    body: summary,
    contentType: 'text/plain',
  });
});

test('a failed date can be retried explicitly without the repeat confirmation', async ({
  page,
  request,
}) => {
  const token = await apiLogin(request);
  const tables = await listTables(request, token);
  const table = tables[0];

  const submitted = await mockFillback(page, table, [{ date: BATCH_DATE, status: 'failed' }]);

  await page.goto(`/table/detail/${table.id}`);
  await page.getByRole('tab', { name: '补数' }).click();
  await expect(page.getByRole('table').getByText('失败', { exact: true })).toBeVisible({
    timeout: 20_000,
  });

  // Nothing is selected on load; the retry button is the explicit way to bring the date back.
  await expect(page.getByText(/已选日期（/)).toHaveCount(0);
  await page.getByRole('button', { name: '重试失败日期（1）' }).click();
  await expect(page.getByText('已选日期（1 天）')).toBeVisible();
  // The failed date has no successful run, so it is a plain retry: no warning, no confirmation.
  await expect(page.getByText(/已有成功采集记录/)).toHaveCount(0);

  await page.getByRole('button', { name: '开始补数' }).click();
  await expect(page.getByText('补数任务已提交 1 个')).toBeVisible();
  expect(submitted()?.dates).toEqual([BATCH_DATE]);

  const summary = [
    `tid=${table.id} ${table.targetDb}.${table.targetTable}`,
    `failed batch date=${BATCH_DATE} loaded explicitly by the retry button`,
    `retry → submitted ${JSON.stringify(submitted())} without confirmation`,
  ].join('\n');
  console.log(`[fillback-retry]\n${summary}`);
  await test.info().attach('fillback-retry-summary', {
    body: summary,
    contentType: 'text/plain',
  });
});

test('the history card lists older submissions, pruned ones included, and switches batches', async ({
  page,
  request,
}) => {
  const token = await apiLogin(request);
  const tables = await listTables(request, token);
  const table = tables[0];

  const LATEST = 'aaaaaaaa-1111-2222-3333-444444444444';
  const PREVIOUS = 'bbbbbbbb-1111-2222-3333-444444444444';
  const PRUNED = 'cccccccc-1111-2222-3333-444444444444';
  const latestDate = dayjs().subtract(2, 'day').format('YYYY-MM-DD');
  const previousDate = dayjs().subtract(5, 'day').format('YYYY-MM-DD');
  const prunedDate = dayjs().subtract(9, 'day').format('YYYY-MM-DD');
  const submittedAt = (days: number) => dayjs().subtract(days, 'day').toISOString();

  await mockFillback(page, table, [{ date: latestDate, status: 'completed' }]);

  // The history is durable: the oldest submission has no queue rows left, so its detail is gone.
  await page.route(`**/api/v1/tasks/${table.id}/fillback/history*`, route =>
    route.fulfill({
      json: envelope({
        tid: table.id,
        entries: [
          {
            batchId: LATEST,
            submittedAt: submittedAt(0),
            submitter: 'admin',
            startDate: latestDate,
            endDate: latestDate,
            dateCount: 1,
            enqueued: 1,
            detailAvailable: true,
          },
          {
            batchId: PREVIOUS,
            submittedAt: submittedAt(2),
            submitter: 'ops',
            startDate: previousDate,
            endDate: previousDate,
            dateCount: 1,
            enqueued: 1,
            detailAvailable: true,
          },
          {
            batchId: PRUNED,
            submittedAt: submittedAt(6),
            submitter: 'admin',
            startDate: prunedDate,
            endDate: prunedDate,
            dateCount: 1,
            enqueued: 1,
            detailAvailable: false,
          },
        ],
      }),
    })
  );

  // Progress is per batch, so switching from the history must load that batch.
  await page.route(`**/api/v1/tasks/${table.id}/fillback/progress*`, route => {
    const batch = new URL(route.request().url()).searchParams.get('batchId') ?? LATEST;
    const date = batch === PREVIOUS ? previousDate : latestDate;
    route.fulfill({
      json: envelope(progressPayload(table, [{ date, status: 'completed' }], batch)),
    });
  });

  await page.goto(`/table/detail/${table.id}`);
  await page.getByRole('tab', { name: '补数' }).click();

  // All three submissions are visible, including the two the progress card cannot show.
  const historyCard = page.locator('.history-card');
  await expect(historyCard).toBeVisible({ timeout: 20_000 });
  // The recent submissions are also surfaced next to the calendar, before any selection is made.
  await expect(
    page.locator('.picker-history').getByText(previousDate, { exact: true })
  ).toBeVisible();
  await expect(historyCard.getByText(previousDate, { exact: true })).toBeVisible();
  await expect(historyCard.getByText(prunedDate, { exact: true })).toBeVisible();
  await expect(historyCard.getByText('明细已清理')).toBeVisible();
  await expect(historyCard.getByText('当前')).toHaveCount(1);

  const prunedRow = historyCard.getByRole('row').filter({ hasText: prunedDate });
  await expect(prunedRow.getByRole('button', { name: '查看' })).toHaveCount(0);
  await expect(prunedRow.getByText('明细已清理')).toBeVisible();

  // Switch to an older batch that still has queue detail.
  const previousRow = historyCard.getByRole('row').filter({ hasText: previousDate });
  await previousRow.getByRole('button', { name: '查看' }).click();
  await expect(page.locator('.progress-card')).toContainText(`批次 ${PREVIOUS.slice(0, 8)}`);
  await expect(previousRow.getByText('当前')).toBeVisible();
  // Switching batches still never touches the selection.
  await expect(page.getByText(/已选日期（/)).toHaveCount(0);

  const summary = [
    `tid=${table.id} ${table.targetDb}.${table.targetTable}`,
    `history=${LATEST.slice(0, 8)}(current) ${PREVIOUS.slice(0, 8)}(${previousDate}) ${PRUNED.slice(0, 8)}(pruned ${prunedDate})`,
    `clicked 查看 on ${PREVIOUS.slice(0, 8)} → progress loaded that batch, selection stayed empty`,
  ].join('\n');
  console.log(`[fillback-history]\n${summary}`);
  await test.info().attach('fillback-history-summary', {
    body: summary,
    contentType: 'text/plain',
  });
});
