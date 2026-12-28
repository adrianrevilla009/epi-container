-- Marks the containers that belong to this database, so that two Epi
-- installations on one computer never clean up each other's containers.
create table installation (
    only_row boolean primary key default true check (only_row),
    id       uuid not null default gen_random_uuid()
);
insert into installation default values;

create table runs (
    id          uuid primary key,
    project     text        not null,
    workflow    text        not null,
    runner      text        not null,
    state       text        not null check (state in ('REQUESTED', 'PROVISIONING', 'PREPARING', 'RUNNING',
                                                      'PAUSED', 'COLLECTING', 'FAILED', 'DESTROYED')),
    outcome     text check (outcome in ('SUCCEEDED', 'FAILED', 'CANCELLED')),
    reason      text,
    created_at  timestamptz not null default now(),
    expires_at  timestamptz,
    finished_at timestamptz,
    check ((state = 'DESTROYED') = (finished_at is not null)),
    check (state <> 'DESTROYED' or outcome is not null)
);
create index runs_unfinished on runs (id) where state <> 'DESTROYED';
create index runs_newest on runs (created_at desc);

-- Every state change, including the first one (from_state is null).
create table run_events (
    id         bigint generated always as identity primary key,
    run_id     uuid        not null references runs on delete cascade,
    at         timestamptz not null default now(),
    from_state text,
    to_state   text        not null,
    reason     text
);
create index run_events_by_run on run_events (run_id, id);

create table run_logs (
    id     bigint generated always as identity primary key,
    run_id uuid        not null references runs on delete cascade,
    at     timestamptz not null default now(),
    stream text        not null check (stream in ('EPI', 'STDOUT', 'STDERR')),
    data   bytea       not null
);
create index run_logs_by_run on run_logs (run_id, id);

create table run_results (
    run_id  uuid primary key references runs on delete cascade,
    archive bytea not null
);
