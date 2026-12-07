import { test, expect } from '@playwright/test';
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { apiLogin } from './helpers/auth';

/**
 * Slice 3 of issue #192: the log list endpoint must not carry the raw Addax text.
 *
 * Seeds 206 rows whose bodies are several megabytes in total. Before the fix `pageSize=-1` mapped
 * to Integer.MAX_VALUE and hydrated every body in one response; now the endpoint projects metadata
 * only and clamps the page size, while the single-log endpoint still serves the full text and the
 * UI fetches it on demand.
 *
 * Requires the backend under test to use a dedicated database (E2E_DB_NAME) and psql to honor the
 * standard PG* environment variables (PGHOST/PGPORT/PGUSER/PGPASSWORD).
 */
const dbName = process.env.E2E_DB_NAME || 'addax_admin_log_list_e2e';
const artifactDir = fileURLToPath(new URL('./artifacts', import.meta.url));
const MAX_PAGE_SIZE = 200;
const SEED_ROWS = 205;

interface LogSummary {
  id: number;
  tid: number;
  executionId?: number | null;
  runAt?: string;
  runDate?: string;
}

const authHeaders = (token: string) => ({ Authorization: `Bearer ${token}` });

function psql(sql: string): string {
  return execFileSync('psql', ['-d', dbName, '-v', 'ON_ERROR_STOP=1', '-q', '-At', '-c', sql], {
    encoding: 'utf8',
  }).trim();
}

function seed(): number {
  const sql = `
    delete from addax_log;
    delete from etl_table where source_table = 'loglist_e2e_source';
    delete from etl_source where name = 'Log List E2E Source';

    insert into etl_source (name, url, username, pass, start_at, enabled, max_concurrency, db_type, calendar)
    values ('Log List E2E Source', 'jdbc:postgresql://localhost:5432/${dbName}',
            'loglist_user', 'loglist-source-secret', '23:59:00', false, 1, 'POSTGRESQL', 'NATURAL_DAY');

    insert into etl_table (source_db, source_table, target_db, target_table, sid, status)
    select 'public', 'loglist_e2e_source', 'public', 'loglist_e2e_target', id, 'X'
    from etl_source where name = 'Log List E2E Source';

    insert into addax_log (tid, run_at, run_date, log)
    select t.id, now(), current_date,
           'generated row ' || g || E'\\n' || repeat('raw-log-payload ', 1000)
    from etl_table t, generate_series(1, ${SEED_ROWS}) g
    where t.source_table = 'loglist_e2e_source';

    insert into addax_log (tid, run_at, run_date, log)
    select id, now(), current_date, 'LOGLIST_E2E_SENTINEL ' || repeat('tail-mark ', 50)
    from etl_table where source_table = 'loglist_e2e_source';

    select id from etl_table where source_table = 'loglist_e2e_source';
  `;
  return Number(psql(sql).split('\n').filter(Boolean).at(-1));
}

test('log list projects metadata, caps page size, and the UI fetches text on demand', async ({
  page,
  request,
}) => {
  test.setTimeout(60_000);
  const tid = seed();
  const token = await apiLogin(request);
  const totalRows = SEED_ROWS + 1;

  const listRes = await request.get('/api/v1/log/addax?page=0&pageSize=5', {
    headers: authHeaders(token),
  });
  expect(listRes.ok()).toBeTruthy();
  const listed = await listRes.json();
  const firstPage = listed.content as LogSummary[];
  expect(firstPage).toHaveLength(5);
  expect(listed.totalElements).toBe(totalRows);
  for (const row of firstPage) {
    expect(row).not.toHaveProperty('log');
    expect(row.tid).toBe(tid);
    expect(row.runAt).toBeTruthy();
  }
  const listBody = JSON.stringify(firstPage);
  expect(listBody).not.toContain('raw-log-payload');

  // -1 used to mean Integer.MAX_VALUE; the hard cap keeps the response bounded.
  const cappedRes = await request.get('/api/v1/log/addax?page=0&pageSize=-1', {
    headers: authHeaders(token),
  });
  expect(cappedRes.ok()).toBeTruthy();
  const capped = await cappedRes.json();
  const cappedPage = capped.content as LogSummary[];
  expect(capped.pageSize).toBe(MAX_PAGE_SIZE);
  expect(cappedPage).toHaveLength(MAX_PAGE_SIZE);
  expect(capped.totalElements).toBe(totalRows);
  expect(JSON.stringify(cappedPage)).not.toContain('raw-log-payload');

  // The newest row is the sentinel, and the detail endpoint must still return the whole body.
  const sentinel = cappedPage[0];
  const contentRes = await request.get(`/api/v1/log/addax/${sentinel.id}/content`, {
    headers: authHeaders(token),
  });
  expect(contentRes.ok()).toBeTruthy();
  const content = await contentRes.text();
  expect(content).toContain('LOGLIST_E2E_SENTINEL');
  expect(content).toContain('tail-mark');

  await page.goto('/logs');
  await expect(page.getByRole('heading', { name: '日志管理' })).toBeVisible({ timeout: 20_000 });
  await expect(page.getByRole('columnheader', { name: '日志' })).toBeVisible();
  const firstRow = page.getByRole('row').nth(1);
  await expect(firstRow).toContainText(String(tid));
  await firstRow.getByRole('button', { name: '查看' }).click();
  await expect(page.getByText('日志内容', { exact: true })).toBeVisible({ timeout: 20_000 });
  await expect(page.locator('pre.full-log')).toContainText('LOGLIST_E2E_SENTINEL');

  fs.mkdirSync(artifactDir, { recursive: true });
  fs.writeFileSync(
    path.join(artifactDir, 'log-list-projection.json'),
    JSON.stringify(
      {
        tid,
        seededRows: totalRows,
        listPageRows: firstPage.length,
        listRowsWithLogField: firstPage.filter(row => 'log' in row).length,
        cappedPageSize: capped.pageSize,
        cappedRows: cappedPage.length,
        cap: MAX_PAGE_SIZE,
        sentinelContentVerified: content.includes('LOGLIST_E2E_SENTINEL'),
        uiFetchOnDemandVerified: true,
      },
      null,
      2
    )
  );

  // The same slice drops @Transactional from task/table/source endpoints. These calls no longer run
  // inside a request-scoped transaction, so they must still return their normal answers.
  const stopQueue = await request.patch('/api/v1/tasks/queue', {
    headers: authHeaders(token),
    data: { state: 'stopped' },
  });
  expect(stopQueue.ok()).toBeTruthy();
  expect((await stopQueue.json()).result).toContain('停止');
  const startQueue = await request.patch('/api/v1/tasks/queue', {
    headers: authHeaders(token),
    data: { state: 'running' },
  });
  expect(startQueue.ok()).toBeTruthy();
  expect((await startQueue.json()).result).toContain('启动');

  const refreshed = await request.post('/api/v1/tables/actions/refresh?mode=need', {
    headers: authHeaders(token),
  });
  expect(refreshed.status()).toBe(202);

  const updatedJobs = await request.post('/api/v1/tasks/addax-jobs', {
    headers: authHeaders(token),
  });
  expect(updatedJobs.ok()).toBeTruthy();
  expect((await updatedJobs.json()).success).toBeTruthy();

  const killed = await request.post(`/api/v1/tasks/${tid}/kill`, {
    headers: authHeaders(token),
  });
  expect(killed.ok()).toBeTruthy();
  expect((await killed.json()).success).toBeFalsy();

  const connected = await request.post('/api/v1/sources/test-connect', {
    headers: authHeaders(token),
    data: {
      url: `jdbc:postgresql://127.0.0.1:5432/${dbName}`,
      username: process.env.PGUSER || 'addax_admin',
      password: process.env.PGPASSWORD || '',
      sourceId: null,
    },
  });
  expect(connected.ok()).toBeTruthy();
  expect(await connected.json()).toBeTruthy();
});
