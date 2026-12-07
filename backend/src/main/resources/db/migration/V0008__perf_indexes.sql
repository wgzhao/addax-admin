-- P0 index hardening (issue #192).
-- Each index below is backed by a query the application actually issues. The review's tentative
-- list was verified against the code first: alert_delivery has no RETRYING status (the worker
-- retries FAILED rows), and etl_jour failures are encoded as status = false.

-- Dashboards, insight windows and the daily completion panels filter etl_statistic by biz_date
-- alone. The existing UNIQUE (tid, biz_date) has tid as the leading column and cannot serve them,
-- so every such query scans the whole table.
create index if not exists idx_etl_statistic_biz_date_tid
    on public.etl_statistic (biz_date, tid);

-- Retention deletes addax_log rows by run_date. The misnamed idx_tid_run_date is actually
-- (tid, run_at) and cannot serve that delete; run_date needs its own leading column.
create index if not exists idx_addax_log_run_date
    on public.addax_log (run_date);

-- Failure trend and legacy backfill read only failed rows in a start_at window.
create index if not exists idx_etl_jour_failed_start
    on public.etl_jour (start_at)
    where status = false;

-- The orphan sweep updates running executions joined to their queue row.
create index if not exists idx_etl_execution_running_queue
    on public.etl_execution (job_queue_id)
    where status = 'running';

-- Snapshot retention ranks only the rows that still carry a snapshot, per table.
create index if not exists idx_etl_execution_snapshot_tid_started
    on public.etl_execution (tid, started_at desc, id desc)
    where job_snapshot is not null;

-- The failure list and cleanup filter one source and order by occurrence time.
create index if not exists idx_etl_failure_source_time
    on public.etl_failure (source_id, occurred_at desc);

-- The delivery worker claims due PENDING/FAILED rows and requeues stale SENDING rows. Two small
-- partial indexes replace the full (status, next_retry_at) index, which the worker probed
-- continuously even though almost every row is terminal.
drop index if exists public.idx_alert_delivery_pending;
create index if not exists idx_alert_delivery_due
    on public.alert_delivery (next_retry_at, id)
    where status in ('PENDING', 'FAILED');
create index if not exists idx_alert_delivery_sending_locked
    on public.alert_delivery (locked_until)
    where status = 'SENDING';

-- Audit views filter by severity over a time range.
create index if not exists idx_audit_event_severity_occurred
    on public.audit_event (severity, occurred_at desc);

-- uniq_active_etl_job is the same partial unique index as uq_etl_job_queue_active_tid_biz_date;
-- every enqueue maintained both. The other two are superseded by the pending/running partial
-- indexes, so they only added write cost.
drop index if exists public.uniq_active_etl_job;
drop index if exists public.idx_etl_job_queue_status_available;
drop index if exists public.idx_etl_job_queue_lease;
