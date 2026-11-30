-- Quality thresholds belong to the collection source, not to the insight page:
-- one source's business tolerance for row movement and runtime differs from another's.
-- NULL means the platform defaults (low 2%, high 40%, runtime 40%, min 2 days).
alter table public.etl_source
    add column if not exists insight_config jsonb;
