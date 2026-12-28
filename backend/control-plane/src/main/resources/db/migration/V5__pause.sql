-- SAVED: paused, and the container is gone. The run continues in a new one.
alter table runs drop constraint runs_state_check;
alter table runs add constraint runs_state_check check (state in ('REQUESTED', 'PROVISIONING', 'PREPARING', 'RUNNING',
                                                                 'PAUSED', 'SAVED', 'COLLECTING', 'FAILED', 'DESTROYED'));
-- What a paused run wants from a person.
alter table runs add column waiting_for text;

create table run_saved (
    run_id            uuid primary key references runs on delete cascade,
    inputs            text        not null,
    next_step         int         not null,
    start_commit      text,
    remaining_seconds bigint      not null,
    saved_at          timestamptz not null default now()
);
