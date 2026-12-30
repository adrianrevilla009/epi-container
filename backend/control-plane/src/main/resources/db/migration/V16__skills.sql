-- The names of the public skills that a person ticked, with commas between them.
alter table configurations add column skills text not null default '';
alter table workspaces add column skills text not null default '';
