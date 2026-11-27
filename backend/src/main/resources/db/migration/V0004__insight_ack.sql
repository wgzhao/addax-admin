-- Data insight acknowledgements: suppress one anomaly type for one table until a business
-- date. Rows are independent of the collection definition so a later table change does not
-- resurrect or clear an acknowledgement by accident.
create table if not exists public.etl_insight_ack (
    tid bigint not null references public.etl_table (id) on delete cascade,
    anomaly_type varchar(32) not null,
    reason varchar(500),
    expires_on date not null,
    created_by varchar(100) not null,
    created_at timestamp with time zone not null default now(),
    primary key (tid, anomaly_type)
);

create index if not exists idx_etl_insight_ack_expires
    on public.etl_insight_ack (expires_on);
