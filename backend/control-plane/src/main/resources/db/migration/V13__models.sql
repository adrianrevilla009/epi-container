-- Models that a person runs themselves, such as with Ollama.
create table models (
    name    text primary key,
    url     text not null,
    -- What the server there calls it.
    model   text not null,
    -- How many tokens it can take in at once.
    context int  not null
);
-- What the AI programs in a machine start with. Empty for their own default.
alter table workspaces add column model text not null default '';
alter table configurations add column model text not null default '';
-- Whether only the person's own models may be used, and nothing goes to the AI provider.
alter table run_grants add column local_only boolean not null default false;
