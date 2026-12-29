-- Project folders that are ready before somebody needs them, made from a configuration.
alter table configurations add column prebuild boolean not null default false;
create table prebuilds (
    id            uuid primary key,
    configuration text        not null references configurations on delete cascade,
    -- What it was made from. A workspace starts from it only if all of this is the same.
    url           text        not null,
    branch        text        not null,
    runner        text        not null,
    root          boolean     not null,
    -- Null if the repository could not be read.
    git_commit    text,
    -- When it was begun, because what the hooks downloaded is at least as new as that.
    at            timestamptz not null default now(),
    -- The run that makes it. Null if it could not start.
    run_id        uuid references runs,
    ready         boolean     not null default false,
    problem       text
);
create index prebuilds_by_configuration on prebuilds (configuration, at);
