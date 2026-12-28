alter table run_audit drop constraint run_audit_kind_check;
alter table run_audit add constraint run_audit_kind_check check (kind in ('GRANT', 'HOST', 'AI', 'HIDDEN'));
