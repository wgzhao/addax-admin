-- Record which business date and calendar a cached job template was rendered for.
-- Without this an execution cannot tell a still-valid cache from a template generated for the
-- previous period, which is how stale partition paths and frozen dates used to leak into a run.
alter table public.etl_job
    add column if not exists generated_for_date date,
    add column if not exists generated_calendar varchar(20);

comment on column public.etl_job.generated_for_date is '任务模板生成时使用的业务日期';
comment on column public.etl_job.generated_calendar is '任务模板生成时使用的采集日历';
