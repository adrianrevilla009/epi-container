-- For runs that the backend fetched from a git server itself: from where, and which commit.
alter table runs add column git_url text;
alter table runs add column git_commit text;
alter table runs add column pushed boolean not null default false;

-- To estimate what a run costs.
alter table runs add column cpu double precision not null default 0;
alter table runs add column memory_bytes bigint not null default 0;
alter table runs add column ai_cost numeric(12, 6) not null default 0;

-- Browsers that are logged in. Only a hash, so that the database alone lets nobody in.
create table sessions (
    token_hash bytea primary key,
    expires_at timestamptz not null
);
