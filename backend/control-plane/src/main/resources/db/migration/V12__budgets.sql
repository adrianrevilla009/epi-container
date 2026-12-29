-- What a person wants to spend in a month, for everything or for one workspace.
create table budgets (
    workspace_id uuid references workspaces on delete cascade,
    dollars      numeric not null check (dollars > 0),
    -- Whether nothing new starts, and no paid AI request goes out, once it is used up.
    stops        boolean not null,
    unique nulls not distinct (workspace_id)
);
create table alerts (
    id      bigint generated always as identity primary key,
    -- Which budget it was: "limit" for EPI_MONTHLY_SPEND, "all", or a workspace's id.
    scope   text        not null,
    month   date        not null,
    dollars numeric     not null,
    percent int         not null,
    text    text        not null,
    at      timestamptz not null default now(),
    seen    boolean     not null default false,
    sent_at timestamptz,
    -- Why the last attempt to send it failed.
    problem text,
    -- Whether the budget was changed or removed since.
    outdated boolean    not null default false
);
create index ai_usage_by_time on ai_usage (at);
