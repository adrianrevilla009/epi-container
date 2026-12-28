-- Where the project came from, so that an approval belongs to one project and not to a name.
alter table runs add column source text not null default '';

-- What each project may reach outside its container. Only the exact list counts.
create table approvals (
    source      text primary key,
    requests    text[]      not null,
    approved_at timestamptz not null default now()
);

-- The token that a run shows to the gateway, as a hash, and what it is good for.
create table run_grants (
    run_id     uuid primary key references runs on delete cascade,
    token_hash bytea   not null unique,
    ai         boolean not null,
    hosts      text[]  not null
);
create table run_grant_secrets (
    run_id      uuid not null references run_grants on delete cascade,
    name        text not null,
    host        text not null,
    placeholder text not null,
    primary key (run_id, name, host)
);

-- What a run was granted and what it tried to reach. Repeated attempts are counted.
create table run_audit (
    id       bigint generated always as identity primary key,
    run_id   uuid        not null references runs on delete cascade,
    kind     text        not null check (kind in ('GRANT', 'HOST', 'AI')),
    target   text        not null,
    allowed  boolean     not null,
    times    bigint      not null default 1,
    first_at timestamptz not null default now(),
    last_at  timestamptz not null default now(),
    unique (run_id, kind, target, allowed)
);
