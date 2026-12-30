-- What the containers of runs and workspaces used, about every half minute, for a week.
create table machine_usage (
    run_id             uuid        not null references runs on delete cascade,
    at                 timestamptz not null default now(),
    -- How many CPUs were busy on average since the time before. Null the first time.
    cpu                double precision,
    memory_bytes       bigint      not null,
    memory_limit_bytes bigint      not null,
    -- Of the disk with the project folder.
    disk_bytes         bigint      not null,
    disk_total_bytes   bigint      not null,
    -- Not if the disk is that of a person's computer, which all containers share.
    own_disk           boolean     not null,
    primary key (run_id, at)
);
create index machine_usage_by_time on machine_usage (at);
