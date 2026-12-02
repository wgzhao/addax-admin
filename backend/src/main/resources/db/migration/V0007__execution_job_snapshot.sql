-- Keep the exact addax job JSON a run executed. The digest proves integrity; this column is what an
-- operator needs to see when the current template and the last run disagree. Stored as text so the
-- bytes match what was handed to addax (jsonb would normalize key order and whitespace).
alter table public.etl_execution
    add column if not exists job_snapshot text;

comment on column public.etl_execution.job_snapshot is '执行时实际使用的 addax 任务 JSON 原文';
