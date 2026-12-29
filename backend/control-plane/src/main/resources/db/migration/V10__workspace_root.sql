-- A workspace's owner can give its machines root and Docker. Off unless asked for, and never set by a repository.
alter table workspaces add column root boolean not null default false;
