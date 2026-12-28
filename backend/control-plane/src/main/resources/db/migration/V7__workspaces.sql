-- A workspace is a saved configuration for a machine that a person works in. Each time it is started,
-- that is a run. What was in its project folder stays as a file until the next start.
create table workspaces (
    id           uuid primary key,
    name         text        not null unique,
    url          text        not null,
    branch       text        not null default '',
    runner       text        not null,
    idle_seconds bigint      not null,
    created_at   timestamptz not null default now()
);
alter table runs add column workspace_id uuid references workspaces on delete set null;
create index runs_by_workspace on runs (workspace_id, created_at desc);
