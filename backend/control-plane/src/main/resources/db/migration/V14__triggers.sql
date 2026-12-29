-- What starts a workflow without a person: a time, or an issue or a pull request on GitHub.
create table triggers (
    id       uuid primary key default gen_random_uuid(),
    name     text        not null unique,
    event    text        not null check (event in ('SCHEDULE', 'ISSUE', 'PULL_REQUEST')),
    url      text        not null,
    branch   text        not null,
    workflow text        not null,
    runner   text        not null,
    -- As JSON. A value can have names such as {number} in it.
    inputs   text        not null,
    -- A cron expression and its time zone, empty for the other events.
    schedule text        not null,
    zone     text        not null,
    label    text        not null,
    paused   boolean     not null default false,
    -- When to look at it next. For a schedule, when it is due.
    next_at  timestamptz not null,
    -- What went wrong the last time.
    problem  text
);
-- What each trigger has dealt with, so that nothing starts twice.
create table trigger_items (
    trigger_id uuid        not null references triggers on delete cascade,
    -- The number of an issue, a pull request's with its commit, or a time.
    item       text        not null,
    -- KNOWN was there before the trigger, SKIPPED was not meant to start.
    state      text        not null check (state in ('KNOWN', 'SKIPPED', 'STARTING', 'STARTED', 'FAILED')),
    note       text,
    run_id     uuid references runs,
    at         timestamptz not null default now(),
    primary key (trigger_id, item)
);
-- What started the run, if it was not a person.
alter table runs add column cause text;
-- Not every alert is about a budget.
alter table alerts alter column month drop not null, alter column dollars drop not null, alter column percent drop not null;
