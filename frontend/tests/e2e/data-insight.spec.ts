import { test, expect, type APIRequestContext } from '@playwright/test';
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { apiLogin } from './helpers/auth';

/**
 * Data insight P0: business-date window, source/target/calendar filters, six anomaly
 * classifications, static-days guard, and the batch-stop workflow.
 *
 * The fixture is deliberately mixed: two targets, three sources (one disabled), six
 * anomaly shapes, plus retired/paused/disabled tables that must never surface. Statistics
 * are generated relative to the API's current business date, so the spec stays repeatable
 * across cutovers instead of assuming a calendar date.
 */
const artifactDir = fileURLToPath(new URL('./artifacts', import.meta.url));
const dbName = process.env.E2E_DB_NAME || 'addax_admin';
const dbUser = process.env.E2E_DB_USER || 'addax_admin';
const dbPassword = process.env.E2E_DB_PASSWORD || 'addax_admin@123';
const dbHost = process.env.E2E_DB_HOST || 'localhost';

let bizDate = '';
let token = '';
let sourceAId = 0;
let sourceBId = 0;
let sourceCId = 0;
let targetHdfsId = 0;
let targetDorisId = 0;

const evidence: Record<string, unknown> = {};

function psql(sql: string): string {
  return execFileSync(
    'psql',
    ['-h', dbHost, '-U', dbUser, '-d', dbName, '-v', 'ON_ERROR_STOP=1', '-q', '-At', '-c', sql],
    { encoding: 'utf8', env: { ...process.env, PGPASSWORD: dbPassword } }
  ).trim();
}

function cleanup(): void {
  psql(`
    delete from etl_insight_ack where tid in (select id from etl_table where source_table like 'insight_e2e_%');
    delete from etl_reconcile where tid in (select id from etl_table where source_table like 'insight_e2e_%');
    delete from etl_statistic where tid in (select id from etl_table where source_table like 'insight_e2e_%');
    delete from etl_table where source_table like 'insight_e2e_%';
    delete from etl_source where name like 'Insight E2E%';
    delete from etl_target where code like 'INS_E2E_%';
  `);
}

function seed(): void {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(bizDate)) {
    throw new Error(`Unexpected business date from API: ${bizDate}`);
  }
  cleanup();
  psql(`
    insert into etl_target (code,name,target_type,connect_config,writer_template_key,enabled,is_default,remark)
    values ('INS_E2E_HDFS','Insight E2E HDFS','HDFS','{}','wH',true,false,'insight e2e'),
           ('INS_E2E_DORIS','Insight E2E Doris','DORIS','{}','wD',true,false,'insight e2e');

    insert into etl_source (name,url,username,pass,start_at,enabled,max_concurrency,db_type,calendar)
    values ('Insight E2E Source A','jdbc:mysql://localhost:3306/demo_a','demo','demo','23:00:00',true,2,'MYSQL','NATURAL_DAY'),
           ('Insight E2E Source B','jdbc:mysql://localhost:3306/demo_b','demo','demo','23:10:00',true,2,'MYSQL','NATURAL_DAY'),
           ('Insight E2E Source C','jdbc:mysql://localhost:3306/demo_c','demo','demo','23:20:00',false,1,'POSTGRESQL','NATURAL_DAY');

    insert into etl_table (source_db,source_table,target_db,target_table,target_options,filter,retry_cnt,start_time,end_time,max_runtime,sid,duration,tbl_comment,status,split_pk,auto_pk,write_mode,target_id,created_at,updated_at,retired_at,retired_by)
    select v.source_db,v.source_table,v.target_db,v.target_table,'{}'::jsonb,'1=1',3,now()-interval '2 day',now()-interval '1 day',120,s.id,v.duration,'insight e2e',v.status,'',true,v.write_mode,t.id,
           case when v.source_table='insight_e2e_new' then '${bizDate}'::date - 3
                when v.source_table='insight_e2e_reconcile' then '${bizDate}'::date
                else '${bizDate}'::date - 60 end,
           now(),v.retired_at,v.retired_by
    from (values
     ('public','insight_e2e_static','ods','e2e_target_static',5,'Y','overwrite','INS_E2E_HDFS','Insight E2E Source A',null::timestamptz,null::varchar),
     ('public','insight_e2e_empty','ods','e2e_target_empty',5,'Y','overwrite','INS_E2E_HDFS','Insight E2E Source A',null::timestamptz,null::varchar),
     ('public','insight_e2e_low','ods','e2e_target_low',5,'Y','append','INS_E2E_HDFS','Insight E2E Source A',null::timestamptz,null::varchar),
     ('public','insight_e2e_high','ods','e2e_target_high',5,'Y','append','INS_E2E_HDFS','Insight E2E Source A',null::timestamptz,null::varchar),
     ('public','insight_e2e_time','ods','e2e_target_time',5,'Y','append','INS_E2E_HDFS','Insight E2E Source A',null::timestamptz,null::varchar),
     ('public','insight_e2e_intermittent','ods','e2e_target_intermittent',5,'Y','append','INS_E2E_HDFS','Insight E2E Source A',null::timestamptz,null::varchar),
     ('public','insight_e2e_reconcile','ods','e2e_target_reconcile',5,'Y','append','INS_E2E_HDFS','Insight E2E Source A',null::timestamptz,null::varchar),
     ('public','insight_e2e_retired','ods','e2e_target_retired',5,'Y','overwrite','INS_E2E_HDFS','Insight E2E Source A',now(),'admin'),
     ('public','insight_e2e_paused','ods','e2e_target_paused',5,'X','overwrite','INS_E2E_HDFS','Insight E2E Source A',null::timestamptz,null::varchar),
     ('public','insight_e2e_missing','ods','e2e_target_missing',5,'Y','append','INS_E2E_DORIS','Insight E2E Source B',null::timestamptz,null::varchar),
     ('public','insight_e2e_new','ods','e2e_target_new',5,'Y','append','INS_E2E_DORIS','Insight E2E Source B',null::timestamptz,null::varchar),
     ('public','insight_e2e_disabled','ods','e2e_target_disabled',5,'Y','overwrite','INS_E2E_HDFS','Insight E2E Source C',null::timestamptz,null::varchar)
    ) as v(source_db,source_table,target_db,target_table,duration,status,write_mode,target_code,source_name,retired_at,retired_by)
    join etl_target t on t.code=v.target_code
    join etl_source s on s.name=v.source_name;

    -- static: rows change until biz-45, then constant for 44 days
    insert into etl_statistic (id,tid,start_at,end_at,take_secs,total_recs,biz_date)
    select (select coalesce(max(id),0) from etl_statistic)+row_number() over (), t.id, d+time '23:00', d+time '23:05', 5,
           case when d <= '${bizDate}'::date - 45 then 100+extract(day from d)::int else 5000 end, d
    from etl_table t, generate_series('${bizDate}'::date - 90, '${bizDate}'::date, interval '1 day') d
    where t.source_table='insight_e2e_static';

    insert into etl_statistic (id,tid,start_at,end_at,take_secs,total_recs,biz_date)
    select (select coalesce(max(id),0) from etl_statistic)+row_number() over (), t.id, d+time '23:00', d+time '23:05', 5, 0, d
    from etl_table t, generate_series('${bizDate}'::date - 14, '${bizDate}'::date, interval '1 day') d
    where t.source_table='insight_e2e_empty';

    insert into etl_statistic (id,tid,start_at,end_at,take_secs,total_recs,biz_date)
    select (select coalesce(max(id),0) from etl_statistic)+row_number() over (), t.id, d+time '23:00', d+time '23:05', 5,
           case when extract(day from d)::int % 2 = 0 then 1000 else 1005 end, d
    from etl_table t, generate_series('${bizDate}'::date - 14, '${bizDate}'::date, interval '1 day') d
    where t.source_table='insight_e2e_low';

    insert into etl_statistic (id,tid,start_at,end_at,take_secs,total_recs,biz_date)
    select (select coalesce(max(id),0) from etl_statistic)+row_number() over (), t.id, d+time '23:00', d+time '23:05', 5,
           case when extract(day from d)::int % 2 = 0 then 0 else 1000 end, d
    from etl_table t, generate_series('${bizDate}'::date - 14, '${bizDate}'::date, interval '1 day') d
    where t.source_table='insight_e2e_intermittent';

    insert into etl_statistic (id,tid,start_at,end_at,take_secs,total_recs,biz_date)
    select (select coalesce(max(id),0) from etl_statistic)+row_number() over (), t.id, d+time '23:00', d+time '23:05', 5,
           case when d = '${bizDate}'::date - 14 then 1000 else 5000 end, d
    from etl_table t, generate_series('${bizDate}'::date - 14, '${bizDate}'::date, interval '1 day') d
    where t.source_table='insight_e2e_high';

    insert into etl_statistic (id,tid,start_at,end_at,take_secs,total_recs,biz_date)
    select (select coalesce(max(id),0) from etl_statistic)+row_number() over (), t.id, d+time '23:00', d+time '23:05',
           case when d = '${bizDate}'::date - 14 then 10 else 100 end, 1000, d
    from etl_table t, generate_series('${bizDate}'::date - 14, '${bizDate}'::date, interval '1 day') d
    where t.source_table in ('insight_e2e_time','insight_e2e_retired');

    -- missing: first 10 of the 15 expected days
    insert into etl_statistic (id,tid,start_at,end_at,take_secs,total_recs,biz_date)
    select (select coalesce(max(id),0) from etl_statistic)+row_number() over (), t.id, d+time '23:00', d+time '23:05', 5, 1000, d
    from etl_table t, generate_series('${bizDate}'::date - 14, '${bizDate}'::date - 5, interval '1 day') d
    where t.source_table='insight_e2e_missing';

    insert into etl_statistic (id,tid,start_at,end_at,take_secs,total_recs,biz_date)
    select (select coalesce(max(id),0) from etl_statistic)+row_number() over (), t.id, d+time '23:00', d+time '23:05', 5, 1000, d
    from etl_table t, generate_series('${bizDate}'::date - 2, '${bizDate}'::date, interval '1 day') d
    where t.source_table='insight_e2e_new';

    insert into etl_statistic (id,tid,start_at,end_at,take_secs,total_recs,biz_date)
    select (select coalesce(max(id),0) from etl_statistic)+row_number() over (), t.id, d+time '23:00', d+time '23:05', 5, 1000, d
    from etl_table t, generate_series('${bizDate}'::date - 14, '${bizDate}'::date, interval '1 day') d
    where t.source_table in ('insight_e2e_paused','insight_e2e_disabled');

    -- one collected day keeps this fixture out of the trend panels, so only reconcile remains
    insert into etl_statistic (id,tid,start_at,end_at,take_secs,total_recs,biz_date)
    select (select coalesce(max(id),0) from etl_statistic)+1, t.id,
           '${bizDate}'::date + time '23:00', '${bizDate}'::date + time '23:05', 5, 3000, '${bizDate}'::date
    from etl_table t where t.source_table='insight_e2e_reconcile';

    insert into etl_reconcile (tid,biz_date,source_rows,target_rows,diff,tolerance,status,message,created_at)
    select t.id, '${bizDate}'::date, 3000, 2995, 5, 0, 'FAIL', '5 rows rejected', now()
    from etl_table t where t.source_table='insight_e2e_reconcile';

    -- reconcile is an independent assertion: keep it visible even when the table also misses days
    insert into etl_reconcile (tid,biz_date,source_rows,target_rows,diff,tolerance,status,message,created_at)
    select t.id, '${bizDate}'::date, 1000, 998, 2, 0, 'FAIL', '2 rows rejected', now()
    from etl_table t where t.source_table='insight_e2e_new';
  `);

  sourceAId = Number(psql("select id from etl_source where name='Insight E2E Source A'"));
  sourceBId = Number(psql("select id from etl_source where name='Insight E2E Source B'"));
  sourceCId = Number(psql("select id from etl_source where name='Insight E2E Source C'"));
  targetHdfsId = Number(psql("select id from etl_target where code='INS_E2E_HDFS'"));
  targetDorisId = Number(psql("select id from etl_target where code='INS_E2E_DORIS'"));
}

async function insightApi(request: APIRequestContext, query: string): Promise<any> {
  const res = await request.get(`/api/v1/monitor/insights?${query}`, {
    headers: { Authorization: `Bearer ${token}` },
  });
  expect(res.ok(), `insights ${query}`).toBeTruthy();
  return res.json();
}

async function postAck(request: APIRequestContext, data: Record<string, unknown>): Promise<any> {
  const res = await request.post('/api/v1/monitor/insights/acks', {
    headers: { Authorization: `Bearer ${token}` },
    data,
  });
  expect(res.ok()).toBeTruthy();
  return res.json();
}

async function deleteAck(request: APIRequestContext, tid: number): Promise<any> {
  const res = await request.delete(`/api/v1/monitor/insights/acks/${tid}`, {
    headers: { Authorization: `Bearer ${token}` },
  });
  expect(res.ok()).toBeTruthy();
  return res.json();
}

async function fillbackStatus(table: string, status: string): Promise<void> {
  psql(`update etl_table set status='${status}' where source_table='${table}'`);
}

test.describe.configure({ mode: 'serial' });

test.beforeAll(async ({ request }) => {
  token = await apiLogin(request);
  const probe = await insightApi(request, 'days=1');
  bizDate = probe.bizDate;
  seed();
  evidence.bizDate = bizDate;
});

test.afterAll(() => {
  cleanup();
});

test('API: classifications, business-date window and excluded tables', async ({ request }) => {
  const body = await insightApi(request, `days=15&pageSize=100&sourceIds=${sourceAId}`);
  expect(body.fromDate).toBe(psql(`select ('${bizDate}'::date - 14)::text`));
  expect(body.toDate).toBe(bizDate);
  expect(body.summary.monitoredTables).toBe(7);
  expect(body.summary.byType).toMatchObject({
    missingCollect: 0,
    emptyCollect: 2,
    noChange: 2,
    lowChange: 1,
    highChange: 1,
    timeChange: 1,
    reconcileFail: 1,
  });

  const rows = new Map<string, any>(body.items.map((item: any) => [item.sourceTable, item]));
  expect(rows.has('insight_e2e_retired')).toBe(false);
  expect(rows.has('insight_e2e_paused')).toBe(false);
  expect(rows.has('insight_e2e_disabled')).toBe(false);

  const staticRow = rows.get('insight_e2e_static');
  expect(staticRow.types).toEqual(['noChange']);
  expect(staticRow.staticDays).toBeGreaterThanOrEqual(40);
  expect(staticRow.writeMode).toBe('overwrite');

  const emptyRow = rows.get('insight_e2e_empty');
  expect(emptyRow.types).toEqual(['emptyCollect']);
  expect(emptyRow.maxRecs).toBe(0);
  expect(emptyRow.zeroDays).toBe(15);

  // A partial zero-row day is still an empty-collection signal; it must not vanish because
  // the min/max change-rate formula divides by zero.
  const intermittent = rows.get('insight_e2e_intermittent');
  expect(intermittent.types).toEqual(['emptyCollect']);
  expect(intermittent.zeroDays).toBeGreaterThanOrEqual(7);
  expect(intermittent.zeroDays).toBeLessThanOrEqual(8);
  expect(intermittent.maxRecs).toBe(1000);

  expect(rows.get('insight_e2e_low').changeRatePct).toBeCloseTo(0.5, 5);
  expect(rows.get('insight_e2e_high').changeRatePct).toBe(400);
  expect(rows.get('insight_e2e_time').timeChangeRatePct).toBe(900);
  expect(rows.get('insight_e2e_time').types).toContain('timeChange');

  const reconcileRow = rows.get('insight_e2e_reconcile');
  expect(reconcileRow.types).toEqual(['reconcileFail']);
  expect(reconcileRow.reconcileFailDays).toBe(1);
  expect(reconcileRow.reconcileDiff).toBe(5);
  expect(reconcileRow.reconcileMessage).toBe('5 rows rejected');

  // Sparklines are attached to the current page: a 15-day window is 15 points, and missing
  // days stay null instead of being collapsed into a straight line.
  expect(staticRow.trend.from).toBe(body.fromDate);
  expect(staticRow.trend.to).toBe(body.toDate);
  expect(staticRow.trend.recs).toHaveLength(15);
  expect(staticRow.trend.recs.every((value: number | null) => value != null)).toBe(true);

  const sourceA = body.summary.bySource.find((item: any) => item.sid === sourceAId);
  expect(sourceA).toMatchObject({
    monitoredTables: 7,
    anomalyTables: 7,
    anomalyRate: 100,
  });
  expect(sourceA.byType.emptyCollect).toBe(2);
  expect(body.summary.bySource.some((item: any) => item.sid === sourceCId)).toBe(false);

  evidence.apiSourceA = {
    summary: body.summary,
    rows: [...rows.keys()].sort(),
  };
});

test('API: missing wins and uses expected calendar days', async ({ request }) => {
  const body = await insightApi(request, `days=15&pageSize=100&sourceIds=${sourceBId}`);
  const rows = body.items as any[];
  const missing = rows.find(row => row.sourceTable === 'insight_e2e_missing');
  expect(missing).toBeTruthy();
  expect(missing.types).toEqual(['missingCollect']);
  expect(missing.expectedDays).toBe(15);
  expect(missing.actualDays).toBe(10);
  expect(missing.missingDays).toBe(5);
  expect(missing.actualDays).toBeLessThanOrEqual(missing.expectedDays);
  expect(missing.missingDates).toHaveLength(5);
  expect(missing.trend.recs).toHaveLength(15);
  expect(missing.trend.recs.filter((value: number | null) => value == null)).toHaveLength(5);

  const newlyCreated = rows.find(row => row.sourceTable === 'insight_e2e_new');
  expect(newlyCreated).toBeTruthy();
  expect([...newlyCreated.types].sort()).toEqual(['missingCollect', 'reconcileFail']);
  expect(newlyCreated.reconcileFailDays).toBe(1);
  expect(newlyCreated.expectedDays).toBe(4);
  expect(newlyCreated.actualDays).toBe(3);
  expect(newlyCreated.missingDays).toBe(1);

  // The same table must not be reported as "no change" by a partial window.
  const noChange = await insightApi(request, `days=15&pageSize=100&sourceIds=${sourceBId}&types=noChange`);
  expect(noChange.items.some((row: any) => row.sourceTable === 'insight_e2e_missing')).toBe(false);

  const sourceB = body.summary.bySource.find((item: any) => item.sid === sourceBId);
  expect(sourceB).toMatchObject({ monitoredTables: 2, anomalyTables: 2 });
  expect(sourceB.byType.reconcileFail).toBe(1);

  evidence.apiMissing = {
    expectedDays: missing.expectedDays,
    actualDays: missing.actualDays,
    missingDays: missing.missingDays,
    newTableExpectedDays: newlyCreated.expectedDays,
  };
});

test('API: source, target, calendar, keyword, static-days, range and paging filters', async ({
  request,
}) => {
  const byTarget = await insightApi(
    request,
    `days=15&pageSize=100&targetIds=${targetDorisId}`
  );
  expect(byTarget.items.every((row: any) => row.targetId === targetDorisId)).toBe(true);
  expect(byTarget.items.map((row: any) => row.sourceTable).sort()).toEqual([
    'insight_e2e_missing',
    'insight_e2e_new',
  ]);

  const disabledSource = await insightApi(request, `days=15&pageSize=100&sourceIds=${sourceCId}`);
  expect(disabledSource.summary.monitoredTables).toBe(0);
  expect(disabledSource.items).toHaveLength(0);

  const natural = await insightApi(request, `days=15&pageSize=100&calendars=NATURAL_DAY`);
  expect(natural.items.some((row: any) => row.sourceTable === 'insight_e2e_static')).toBe(true);
  const trade = await insightApi(request, `days=15&pageSize=100&calendars=TRADE_DAY`);
  expect(trade.items.some((row: any) => row.sourceTable.startsWith('insight_e2e_'))).toBe(false);

  const keyword = await insightApi(request, `days=15&pageSize=100&keyword=e2e_target_missing`);
  expect(keyword.items.map((row: any) => row.sourceTable)).toEqual(['insight_e2e_missing']);

  const keywordById = await insightApi(
    request,
    `days=15&pageSize=100&keyword=${psql("select id from etl_table where source_table='insight_e2e_high'")}`
  );
  expect(keywordById.items.some((row: any) => row.sourceTable === 'insight_e2e_high')).toBe(true);

  const static30 = await insightApi(
    request,
    `days=15&pageSize=100&sourceIds=${sourceAId}&types=noChange&minStaticDays=30`
  );
  expect(static30.items.map((row: any) => row.sourceTable)).toEqual(['insight_e2e_static']);
  const static60 = await insightApi(
    request,
    `days=15&pageSize=100&sourceIds=${sourceAId}&types=noChange&minStaticDays=60`
  );
  expect(static60.items).toHaveLength(0);

  const range = await insightApi(
    request,
    `from=${psql(`select ('${bizDate}'::date - 9)::text`)}&to=${bizDate}&pageSize=100&sourceIds=${sourceBId}`
  );
  expect(range.days).toBe(10);
  const rangeMissing = range.items.find((row: any) => row.sourceTable === 'insight_e2e_missing');
  expect(rangeMissing.expectedDays).toBe(10);
  expect(rangeMissing.actualDays).toBe(5);
  expect(rangeMissing.missingDays).toBe(5);

  const paged = await insightApi(
    request,
    `days=15&pageSize=2&page=1&sortBy=staticDays&sortDir=desc&sourceIds=${sourceAId}`
  );
  expect(paged.items).toHaveLength(2);
  expect(paged.total).toBeGreaterThanOrEqual(5);
  expect(paged.page).toBe(1);

  evidence.apiFilters = {
    target: byTarget.items.map((row: any) => row.sourceTable),
    disabledMonitored: disabledSource.summary.monitoredTables,
    static30: static30.items.map((row: any) => row.sourceTable),
    static60Total: static60.items.length,
    rangeMissing: [rangeMissing.expectedDays, rangeMissing.actualDays, rangeMissing.missingDays],
  };
});

test('API: source thresholds drive low/high/runtime/min-days classification', async ({
  request,
}) => {
  psql(`update etl_source set insight_config='{"lowRate":0.4}' where name='Insight E2E Source A'`);
  const tightLow = await insightApi(request, `days=15&pageSize=100&sourceIds=${sourceAId}`);
  expect(tightLow.summary.byType.lowChange).toBe(0);
  expect(tightLow.summary.byType.highChange).toBe(1);

  // A source-level min-days above the 15-day window removes every trend signal but leaves
  // the reconcile assertion (which has no day-count threshold) intact.
  psql(`update etl_source set insight_config='{"minDays":16}' where name='Insight E2E Source A'`);
  const noTrend = await insightApi(request, `days=15&pageSize=100&sourceIds=${sourceAId}`);
  expect(noTrend.summary.byType).toMatchObject({
    missingCollect: 0,
    emptyCollect: 0,
    noChange: 0,
    lowChange: 0,
    highChange: 0,
    timeChange: 0,
    reconcileFail: 1,
  });
  expect(noTrend.summary.anomalyTables).toBe(1);

  psql(`update etl_source set insight_config=null where name='Insight E2E Source A'`);
  const restored = await insightApi(request, `days=15&pageSize=100&sourceIds=${sourceAId}`);
  expect(restored.summary.byType.lowChange).toBe(1);
  expect(restored.summary.byType.reconcileFail).toBe(1);

  evidence.apiThresholds = {
    tightLow: tightLow.summary.byType.lowChange,
    noTrendAnomalies: noTrend.summary.anomalyTables,
    restoredLow: restored.summary.byType.lowChange,
  };
});

test('API: acknowledgement suppresses one type, expires and can be revoked', async ({
  request,
}) => {
  const staticTid = Number(
    psql("select id from etl_table where source_table='insight_e2e_static'")
  );

  await postAck(request, {
    tid: staticTid,
    types: ['noChange'],
    days: 30,
    reason: 'known dimension table',
  });
  const suppressed = await insightApi(request, `days=15&pageSize=100&sourceIds=${sourceAId}`);
  expect(suppressed.summary.byType.noChange).toBe(1);
  expect(suppressed.items.some((row: any) => row.tid === staticTid)).toBe(false);

  const acksRes = await request.get('/api/v1/monitor/insights/acks', {
    headers: { Authorization: `Bearer ${token}` },
  });
  expect(acksRes.ok()).toBeTruthy();
  const acks = await acksRes.json();
  expect(acks).toEqual(
    expect.arrayContaining([
      expect.objectContaining({
        tid: staticTid,
        anomalyType: 'noChange',
        reason: 'known dimension table',
      }),
    ])
  );

  await deleteAck(request, staticTid);
  const restored = await insightApi(request, `days=15&pageSize=100&sourceIds=${sourceAId}`);
  expect(restored.summary.byType.noChange).toBe(2);
  expect(restored.items.some((row: any) => row.tid === staticTid)).toBe(true);

  // Expiry is evaluated against the business date: yesterday's acknowledgement no longer hides.
  await postAck(request, { tid: staticTid, types: ['noChange'], days: 30 });
  psql(
    `update etl_insight_ack set expires_on = '${bizDate}'::date - 1 where tid = ${staticTid}`
  );
  const expired = await insightApi(request, `days=15&pageSize=100&sourceIds=${sourceAId}`);
  expect(expired.items.some((row: any) => row.tid === staticTid)).toBe(true);
  psql(`delete from etl_insight_ack where tid = ${staticTid}`);

  evidence.apiAck = {
    suppressedNoChange: suppressed.summary.byType.noChange,
    restoredNoChange: restored.summary.byType.noChange,
    expiredVisible: true,
  };
});

test('UI: source editor owns the quality thresholds', async ({ page }) => {
  try {
    await page.goto('/source');
    const row = page.getByRole('row', { name: /Insight E2E Source A/ });
    await expect(row).toBeVisible({ timeout: 20_000 });
    await row.getByRole('button', { name: /编辑/ }).click();

    await expect(page.getByText('数据质量阈值')).toBeVisible({ timeout: 20_000 });
    await page.locator('#src-low-rate').fill('0.4');
    await page.getByRole('button', { name: '保存修改' }).click();
    await expect(page.getByText('保存成功')).toBeVisible({ timeout: 20_000 });

    expect(
      psql(
        "select coalesce(insight_config->>'lowRate','') from etl_source where name='Insight E2E Source A'"
      )
    ).toBe('0.4');
    evidence.uiThresholds = { lowRate: '0.4' };
  } finally {
    psql(`update etl_source set insight_config=null where name='Insight E2E Source A'`);
  }
});

test('UI: filters by source, switches tabs, links detail and bulk-stops a static table', async ({
  page,
}) => {
  const staticTid = Number(
    psql("select id from etl_table where source_table='insight_e2e_static'")
  );
  let insightCalls = 0;
  page.on('request', request => {
    if (request.url().includes('/monitor/insights?')) insightCalls++;
  });

  await page.goto(`/data-insight?sources=${sourceAId}`);
  const staticRow = page.getByRole('row', { name: /insight_e2e_static/ });
  await expect(staticRow).toBeVisible({ timeout: 20_000 });
  // Mount + the server table's first update:options must collapse into one report call.
  expect(insightCalls).toBe(1);
  await expect(page.getByRole('row', { name: /insight_e2e_high/ })).toBeVisible();
  await expect(page.getByRole('row', { name: /insight_e2e_retired/ })).toHaveCount(0);
  await expect(page.locator('.insight-sparkline').first()).toBeVisible();

  // Reconcile failures are their own tab and keep the message that explains the diff.
  await page.getByRole('button', { name: /^对账失败/ }).click();
  const reconcileRow = page.getByRole('row', { name: /insight_e2e_reconcile/ });
  await expect(reconcileRow).toBeVisible();
  await expect(reconcileRow).toContainText('5 rows rejected');
  await page.getByRole('button', { name: /^全部异常/ }).click();

  // Export-all follows the current filter, not just the visible page.
  const downloadPromise = page.waitForEvent('download');
  await page.getByRole('button', { name: '导出全部' }).click();
  const download = await downloadPromise;
  const downloadPath = await download.path();
  expect(downloadPath).toBeTruthy();
  const csv = fs.readFileSync(downloadPath as string, 'utf8');
  expect(csv).toContain('insight_e2e_static');
  expect(csv).toContain('insight_e2e_reconcile');

  // Tab switching keeps the same server-side source filter.
  await page.getByRole('button', { name: /^空采/ }).click();
  await expect(page.getByRole('row', { name: /insight_e2e_empty/ })).toBeVisible();
  await expect(page.getByRole('row', { name: /insight_e2e_static/ })).toHaveCount(0);

  await page.getByRole('button', { name: /^无变化/ }).click();
  await expect(staticRow).toBeVisible();
  await staticRow.getByRole('link', { name: '详情' }).click();
  await expect(page).toHaveURL(new RegExp(`/table/detail/${staticTid}`));

  // Source ranking links a row back into the same filtered view.
  await page.goto('/data-insight');
  await expect(page.locator('.source-rank__title')).toBeVisible({ timeout: 20_000 });
  await page.locator('.source-rank__title').click();
  const rankTable = page.locator('.source-rank__table');
  await expect(rankTable).toBeVisible({ timeout: 20_000 });
  await rankTable
    .getByRole('button', { name: /Insight E2E Source A/ })
    .click();
  await expect(page).toHaveURL(new RegExp(`sources=${sourceAId}`));
  await expect(page.getByRole('row', { name: /insight_e2e_static/ })).toBeVisible();

  // Back to a clean no-change view and bulk-stop the static table.
  // Disabled sources are filtered out server-side; the page must say so instead of going blank.
  await page.goto(`/data-insight?sources=${sourceCId}`);
  await expect(page.getByText('当前筛选下没有异常表')).toBeVisible({ timeout: 20_000 });

  await page.goto(`/data-insight?sources=${sourceAId}&type=noChange`);
  const stopRow = page.getByRole('row', { name: /insight_e2e_static/ });
  await expect(stopRow).toBeVisible({ timeout: 20_000 });
  await stopRow.getByRole('checkbox').check();
  await page.getByRole('button', { name: '批量停采' }).click();

  const dialog = page.getByRole('dialog');
  await expect(dialog.getByText('批量停采', { exact: true })).toBeVisible();
  await expect(dialog.getByText(/静态 \d+ 天/)).toBeVisible();
  await expect(dialog.getByText(/覆盖 overwrite/)).toBeVisible();
  await dialog.getByRole('checkbox', { name: /我已确认/ }).check();
  await dialog.getByRole('button', { name: /确认停采 1 张/ }).click();

  await expect(
    page.locator('.insight-page .v-alert').filter({ hasText: /已停采 1 张表/ })
  ).toBeVisible({ timeout: 20_000 });
  expect(psql("select status from etl_table where source_table='insight_e2e_static'")).toBe('X');
  await expect(page.getByRole('row', { name: /insight_e2e_static/ })).toHaveCount(0);

  // The success alert can restore the exact previous status without leaving the page.
  await page.getByRole('button', { name: '撤销停采' }).click();
  await expect(staticRow).toBeVisible({ timeout: 20_000 });
  expect(psql("select status from etl_table where source_table='insight_e2e_static'")).toBe('Y');

  // Reload keeps the URL conditions and the restored row.
  await page.reload();
  await expect(staticRow).toBeVisible({ timeout: 20_000 });

  await page.screenshot({
    path: path.join(artifactDir, `data-insight-${Date.now()}.png`),
    fullPage: true,
  });

  evidence.ui = {
    sourceFilter: sourceAId,
    detailTid: staticTid,
    stoppedStatus: 'X',
    undoStatus: 'Y',
  };
  fillbackStatus('insight_e2e_static', 'Y');
});

test('UI: acknowledge hides an anomaly and revoke restores it', async ({ page }) => {
  await page.goto(`/data-insight?sources=${sourceAId}&type=noChange`);
  const timeRow = page.getByRole('row', { name: /insight_e2e_time/ });
  await expect(timeRow).toBeVisible({ timeout: 20_000 });

  await timeRow.getByRole('button', { name: '忽略' }).click();
  const ackDialog = page.getByRole('dialog');
  await expect(ackDialog.getByText('忽略异常')).toBeVisible();
  await ackDialog.getByRole('button', { name: '确认忽略' }).click();

  await expect(page.getByText(/已忽略表 #/)).toBeVisible({ timeout: 20_000 });
  await expect(timeRow).toHaveCount(0);

  await page.getByRole('button', { name: /已忽略 2/ }).click();
  const acksDialog = page.getByRole('dialog');
  await expect(acksDialog.getByText(/insight_e2e_time/)).toBeVisible();
  await acksDialog.getByRole('button', { name: '取消忽略' }).click();

  await expect(timeRow).toBeVisible({ timeout: 20_000 });
  expect(
    psql(
      `select count(*) from etl_insight_ack where tid = (select id from etl_table where source_table='insight_e2e_time')`
    )
  ).toBe('0');

  evidence.uiAck = { suppressed: true, revoked: true };
});

test.afterAll(() => {
  if (!bizDate) return;
  fs.mkdirSync(artifactDir, { recursive: true });
  const stamp = new Date().toISOString().replace(/[:.]/g, '-');
  fs.writeFileSync(
    path.join(artifactDir, `data-insight-${stamp}.json`),
    JSON.stringify(evidence, null, 2)
  );
});
