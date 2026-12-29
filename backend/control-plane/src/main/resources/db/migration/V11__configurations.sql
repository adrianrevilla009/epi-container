-- A repository with the settings for its machines, saved once and then chosen for new workspaces.
create table configurations (
    name         text primary key,
    url          text        not null,
    branch       text        not null,
    runner       text        not null,
    idle_seconds bigint      not null,
    root         boolean     not null
);
