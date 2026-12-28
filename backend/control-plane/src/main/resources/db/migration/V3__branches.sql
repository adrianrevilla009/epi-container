-- The name of the branch that a run's changes are meant for, and the changes as a git patch.
alter table runs add column branch text;
alter table run_results alter column archive drop not null;
alter table run_results add column patch bytea;
