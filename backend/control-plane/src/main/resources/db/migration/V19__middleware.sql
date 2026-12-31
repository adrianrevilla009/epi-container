-- How each AI request went that reached Epi's gateway. What was said in it is nowhere in here.
create table ai_requests (
    id            bigint generated always as identity primary key,
    at            timestamptz not null default now(),
    run_id        uuid        not null references runs on delete cascade,
    model         text        not null,
    own           boolean     not null,
    -- Whether it was a message to the AI, and not a list of models or a count of tokens.
    message       boolean     not null,
    -- What the provider answered. 0 if it did not.
    status        int         not null,
    -- Null if it got a complete answer. CALLER is the program in the container, which stopped it.
    failed_by     text        check (failed_by in ('PROVIDER', 'EPI', 'CALLER')),
    error         text,
    -- Epi's own work before the request went out, then the time to the first piece of the answer, and to its end.
    epi_ms        bigint      not null,
    first_ms      bigint,
    answer_ms     bigint,
    output_tokens bigint      not null,
    -- How many different values of each kind were hidden in it.
    hidden        jsonb       not null,
    -- How many signs of a prompt injection it had.
    signs         int         not null
);
create index ai_requests_by_time on ai_requests (at);
create index ai_requests_by_run on ai_requests (run_id, at);

-- Connections of containers through the proxy, counted by the hour, because a build opens hundreds of them.
create table connections (
    hour    timestamptz not null,
    run_id  uuid        not null references runs on delete cascade,
    host    text        not null,
    outcome text        not null check (outcome in ('OPENED', 'BLOCKED', 'FAILED')),
    -- Empty unless it failed.
    error   text        not null,
    -- The time to connect was at most this. 0 if it is not known.
    up_to_ms int        not null,
    times   bigint      not null,
    primary key (hour, run_id, host, outcome, error, up_to_ms)
);
create index connections_by_run on connections (run_id);
