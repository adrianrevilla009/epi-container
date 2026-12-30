-- When a part of Epi did not work. The part "epi" is Epi itself, when it was not running.
create table outages (
    id         bigint generated always as identity primary key,
    part       text        not null,
    started_at timestamptz not null,
    -- Null while it lasts.
    ended_at   timestamptz,
    problem    text        not null
);
create unique index outages_open on outages (part) where ended_at is null;
create index outages_by_time on outages (started_at);

-- When Epi looked at its parts for the first and for the last time.
alter table installation add column checked_since timestamptz, add column checked_at timestamptz;

create index runs_by_end on runs (finished_at) where finished_at is not null;
