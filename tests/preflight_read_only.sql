-- Read-only inspection; does not install or change anything.
BEGIN READ ONLY;
SELECT table_name,column_name,data_type,udt_name,is_nullable
FROM information_schema.columns
WHERE table_schema='public' AND table_name IN
('users','invoices','invoice_documents','evidence_photos','drive_files','backup_manifests',
 'reception_movements','count_locks','notifications','audit_logs','operation_ids','drive_delete_queue')
ORDER BY table_name,ordinal_position;
SELECT ns.nspname AS schema, t.relname AS table_name, c.conname,
       pg_get_constraintdef(c.oid) AS definition
FROM pg_constraint c JOIN pg_class t ON t.oid=c.conrelid
JOIN pg_namespace ns ON ns.oid=t.relnamespace
WHERE c.contype='f' AND (c.confrelid IN
  (SELECT oid FROM pg_class WHERE relname IN ('invoices','drive_files') AND relnamespace='public'::regnamespace)
  OR c.conrelid IN
  (SELECT oid FROM pg_class WHERE relname IN ('drive_files','invoice_documents','evidence_photos','backup_manifests') AND relnamespace='public'::regnamespace))
ORDER BY schema,table_name,c.conname;
SELECT table_name,column_name,data_type FROM information_schema.columns
WHERE table_schema='public' AND (column_name LIKE '%drive%id%' OR column_name LIKE '%storage%path%')
ORDER BY table_name,column_name;
SELECT p.proname,pg_get_function_identity_arguments(p.oid) AS args, p.prosecdef,
       pg_get_function_result(p.oid) AS result, p.proacl
FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
WHERE n.nspname='public' AND p.proname IN ('fn_delete_reception_complete','fn_delete_unstarted_invoice',
'fn_prune_ephemeral_tables','fn_record_reception_movement','fn_acquire_count_lock',
'current_staff_is_admin','current_staff_is_supervisor_or_admin');
SELECT to_regclass('supabase_migrations.schema_migrations') AS migration_log_exists;
ROLLBACK;
