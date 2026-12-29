-- What each AI request used, as the provider counted it, and what that costs at the listed prices.
create table ai_usage (
    id               bigint generated always as identity primary key,
    run_id           uuid        not null references runs on delete cascade,
    model            text        not null,
    input_tokens     bigint      not null,
    output_tokens    bigint      not null,
    cache_write      bigint      not null,
    cache_write_hour bigint      not null,
    cache_read       bigint      not null,
    dollars          numeric     not null,
    at               timestamptz not null default now()
);
create index ai_usage_by_run on ai_usage (run_id);
alter table run_audit drop constraint run_audit_kind_check;
alter table run_audit add constraint run_audit_kind_check check (kind in ('GRANT', 'HOST', 'AI', 'HIDDEN', 'WARNING'));
