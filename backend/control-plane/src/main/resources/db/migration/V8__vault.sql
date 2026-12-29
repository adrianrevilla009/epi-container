-- Secrets that were entered in Epi. Only the encrypted value is kept; the key is not in the database.
-- Without a workspace, a secret is for every project and workspace.
create table vault_secrets (
    workspace_id uuid references workspaces on delete cascade,
    name         text        not null,
    sealed       bytea       not null,
    updated_at   timestamptz not null default now(),
    unique nulls not distinct (workspace_id, name)
);
