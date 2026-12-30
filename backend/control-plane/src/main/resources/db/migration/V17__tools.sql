-- The tools that a person ticked, with their version where there are several, such as java:25, and commas between them.
alter table configurations add column tools text not null default '';
alter table workspaces add column tools text not null default '';
-- The hooks can use them, so a prebuilt folder is only right for the same ones.
alter table prebuilds add column tools text not null default '';
