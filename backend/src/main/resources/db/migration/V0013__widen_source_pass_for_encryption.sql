-- Widen etl_source.pass from varchar(64) to text so AES-256-GCM ciphertexts fit.
-- Drop dependent view first; SchemaMigrationRunner invokes EtlTableView.reconcile()
-- in the same transaction right after versioned migrations to recreate it.
drop view if exists public.vw_etl_table_with_source;
alter table public.etl_source alter column pass type text;

-- Deterministically purge legacy cached job templates containing plaintext credentials
-- (including disabled/low-frequency tables). etl_job.job is NOT NULL and no table holds
-- an inbound foreign key referencing etl_job; active tables re-render placeholder
-- templates lazily on next refresh or execution.
delete from public.etl_job;
