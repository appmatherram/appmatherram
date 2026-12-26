# MATHERRAM — Guía de Despliegue, Verificación y Recuperación

## 1. Migraciones SQL nuevas (orden secuencial obligatorio)

No editar ni re-ejecutar migraciones previas (`202612190001` a `202612220004`). Aplicar en orden estricto sobre el proyecto Supabase existente:

1. `supabase/migrations/202612230001_security_rls_and_locks.sql`
   - Helpers booleanos seguros ante `NULL` (`current_staff_active`, `current_staff_role`, `current_staff_is_admin`, `current_staff_is_supervisor_or_admin`, `current_staff_org_id`).
   - Trigger de protección de columnas sensibles en `public.users` + `fn_update_own_profile` / `fn_complete_password_change`.
   - Políticas RLS aisladas por `organization_id` y revocación de escrituras REST directas sobre tablas operativas.
   - Reservas transaccionales por sesión de dispositivo (`fn_acquire_count_lock`, `fn_renew_count_lock`, `fn_release_count_lock`, `fn_admin_force_release_count_lock`) y `fn_mark_notification_read`.
2. `supabase/migrations/202612230002_reception_transactions_and_evidence.sql`
   - Tabla `reception_closure_snapshots`.
   - `fn_record_reception_movement_v2` (+ wrapper `fn_record_reception_movement`) con validación de inventario, suma exacta de bodegas `M1..M1000`, reservas activas por sesión, lotes únicos y evidencias vinculadas al `movement_id` real del servidor.
   - `fn_approve_correction_v2` (+ wrapper `fn_approve_correction`) preservando distribuciones multibodega, trazabilidad anterior/nueva y participantes múltiples.
   - `fn_close_reception`, `fn_reopen_reception` y `fn_cancel_reception` transaccionales.
3. `supabase/migrations/202612230003_invoice_intake_incidents_and_rules_rpcs.sql`
   - Verificación previa de conflictos de duplicados (`invoice_duplicate_audit_notes`) e índices únicos parciales condicionales sobre `file_sha256` y `fiscal_uuid`.
   - `fn_check_invoice_duplicate`, `fn_create_invoice_with_items`, `fn_attach_invoice_document`, `fn_approve_pending_invoice`, `fn_update_invoice_item_association`, `fn_toggle_item_non_inventory`, `fn_report_unbilled_merchandise`, `fn_request_count_correction`, `fn_resolve_incident`, `fn_finish_my_participation`, `fn_reactivate_my_participation`, `fn_resolve_participant_by_supervisor`, `fn_save_supplier_mapping`, `fn_save_supplier_parsing_rule`, `fn_save_barcode_mapping`.
4. `supabase/migrations/202612230004_catalog_locator_reports_and_tasks_hardening.sql`
   - Bloqueo transaccional de versión de catálogo, `catalog_batch_idempotency` con SHA-256 del contenido, `fn_upsert_products_batch_v2`, `fn_get_catalog_delta_keyset`, `fn_admin_confirm_product_classification`.
   - RPCs de servidor sin límites artificiales: `fn_locate_merchandise`, `fn_report_analytics_summary`, `fn_list_movements_page`, `fn_list_incidents_page`.
   - `task_instruction_versions`, transición estricta `SUBMITTED -> APPROVED/CORRECTION_REQUESTED` en `fn_review_task_assignment`, bloqueo de evidencias post-aprobación, `fn_create_announcement_revision`, y revocación global de `EXECUTE` para `PUBLIC` y `anon` en funciones propias de `public`.
5. `supabase/migrations/202612230005_settings_and_catalog_admin_rpcs.sql`
   - `fn_update_operational_settings` (solo Administrador activo), `fn_admin_upsert_single_product` con bitácora `product_modification_logs` e incremento atómico de `catalog_versions`.
   - `fn_record_catalog_import_review_findings` y `fn_list_catalog_classification_candidates` para revisión paginada de códigos en catálogo.
6. `supabase/migrations/202612240001_corrective_audit_hardening.sql`
   - Endurecimiento de `operation_ids` (`organization_id`, `item_id`, `payload_sha256`), `inventory_import_batches.import_session_id` + índice único `uq_import_batches_org_session`.
   - Revocación explícita de helpers internos (`fn_recompute_invoice_totals(TEXT)`, `fn_guard_users_protected_columns()`, `fn_enforce_last_active_admin_guard()`) para `PUBLIC`, `anon` y `authenticated` (`service_role` únicamente), más barrido global de privilegios en `public`.
   - Bloqueo estricto de `p_session_id := NULL` y arreglo vacío de evidencias en `fn_record_reception_movement_v2`, `fn_approve_correction_v2` y `fn_close_reception` (evidencias confirmadas obligatorias al cerrar).
   - Validación de propiedad organizacional en `drive_files`, bloqueo incondicional de `CONFIRMED_DUPLICATE` e inmutabilidad post-movimiento en `fn_check_invoice_duplicate`, `fn_create_invoice_with_items`, `fn_attach_invoice_document`, `fn_update_invoice_item_association` y `fn_toggle_item_non_inventory`.
   - Firma única de 13 parámetros en `fn_upsert_products_batch_v2` (eliminada sobrecarga ambigua de 12 parámetros), `pg_advisory_xact_lock` previo al chequeo de idempotencia, detección de manipulación por SHA-256 (`IDEMPOTENCY_CONFLICT`) y preservación estricta de ceros a la izquierda (`TEXT`).
   - Trigger `trg_users_last_active_admin_guard` y endurecimiento de `fn_admin_update_employee` para impedir eliminación, degradación o desactivación del último Administrador activo.
   - Corrección de lógica trivaluada `NULL` en `fn_classify_empty_drive_folders` y `fn_classify_and_recover_orphans` (`COALESCE(..., FALSE)`, reinicio por iteración de `v_cache_org_id := NULL`, y evaluación `IS DISTINCT FROM TRUE`) para garantizar que carpetas y archivos sin origen verificable pasen siempre a `MANUAL_REVIEW`.
7. `supabase/migrations/202612250001_second_audit_hardening.sql`
   - Flujo transaccional explícito de **faltante definitivo** (`fn_finalize_item_shortage`) sin inventar cantidades ni duplicar movimientos, soporte de `p_mark_complete` en `fn_record_reception_movement_v2` y resolución automática de incidencias `SUPPLIER_VARIANCE` al alcanzar conteo exacto.
   - Validación estricta de `drive_files` reales en evidencias y documentos (`EVIDENCE_DRIVE_FILE_REQUIRED`), eliminando conversiones silenciosas a `NULL` y bloqueando colisiones históricas (`EVIDENCE_ROW_CONFLICT`) al registrar o reutilizar fotografías.
   - Restricción `chk_invoice_items_association_status` a los **6 estados canónicos** (`PENDING`, `AUTO_MATCHED`, `MANUAL_MATCHED`, `DOUBTFUL_MATCH`, `INCOMPATIBLE`, `NON_INVENTORY`) y bloqueo estricto de promoción o salto manual sobre partidas `INCOMPATIBLE` o productos inactivos.
   - Idempotencia completa con `payload_sha256` + `operation_ids` en `fn_record_reception_movement_v2`, `fn_finalize_item_shortage`, `fn_create_invoice_with_items`, `fn_attach_invoice_document` y `fn_approve_correction_v2`, más preservación segura en `fn_admin_prune_ephemeral_tables`.
   - Negociación de capacidades de backend (`fn_get_backend_capabilities()`), tabla `device_sync_heartbeats` y RPC `fn_report_device_sync_status` con compuerta `MULTI_DEVICE_SYNC_PENDING` en `fn_close_reception`.
   - Validación dual independiente de `p_file_sha256` y `p_xml_sha256` en `fn_check_invoice_duplicate`, bloqueo `pg_advisory_xact_lock` en `fn_attach_invoice_document`, SHA-256 canónico del servidor y verificación inicial de versión de esquema.
   - Limpieza segura de carpetas vacías de abajo hacia arriba (`fn_has_active_or_recent_folder_write`, `fn_reverify_drive_folder_before_delete`, `fn_confirm_drive_folder_lock_for_delete`) protegiendo carpetas principales, compartidas o con escrituras activas.
8. `supabase/migrations/202612250002_third_audit_fixes.sql`
   - Alcance multi-organización en `warehouses` (`warehouses_org_number_key UNIQUE (organization_id, warehouse_number)`) conservando intactas `M1..M1000`.
   - Contrato inmutable de importación masiva en `inventory_import_batches` (`import_status`, `total_chunks_expected`, `chunks_committed`, `committed_chunk_indices`, `session_manifest_sha256`, `completed_at`), `fn_get_import_session_status` y respuesta compacta de `fn_upsert_products_batch_v2` (17 parámetros) eliminando la inflación JSONB de `persisted_products` en PostgreSQL y `catalog_batch_idempotency` (poda segura histórica en `fn_admin_prune_ephemeral_tables`).
   - Endurecimiento multi-dispositivo: eliminación del bypass de 15 minutos en `fn_close_reception`, propiedad exclusiva de `session_id` por usuario (`DEVICE_SESSION_OWNERSHIP_CONFLICT`), locks de asesoría `close_sync|` entre cierre y sincronización, `fn_list_blocking_device_heartbeats` y liberación auditada exclusiva del Administrador (`fn_admin_resolve_unrecoverable_device`).
   - Validación estricta de evidencias: únicamente categoría `EVIDENCIA_FOTO` en ruta `MATHERRAM/Evidencias/%`, verificación de `invoice_id` y `sha256_hash`, y reutilización de fotografía de caja limitada estrictamente a la misma factura.
   - Validador determinístico en servidor `fn_evaluate_product_compatibility_sql` aplicado en `fn_create_invoice_with_items`, `fn_update_invoice_item_association` y `fn_approve_pending_invoice`.
   - Parámetro `p_emptied_in_current_run` en `fn_has_active_or_recent_folder_write`, `fn_reverify_drive_folder_before_delete` y `fn_confirm_drive_folder_lock_for_delete` para evitar falsos `MANUAL_REVIEW` al vaciar subcarpetas en la misma ejecución de limpieza.
   - Capacidades del backend actualizadas (`schema_version = '202612250002'`) y recarga de esquema PostgREST (`NOTIFY pgrst, 'reload schema'`).
9. `supabase/migrations/202612260001_fix_folder_write_overload.sql`
   - Elimina las sobrecargas heredadas de 5 y 6 parámetros de `public.fn_has_active_or_recent_folder_write` para evitar el error `42725` (`is not unique`) al ejecutar *Revisar carpetas vacías* (`fn_classify_empty_drive_folders`) u otros llamadores de 6 argumentos.

> Nota sobre duplicados históricos: Si `invoice_duplicate_audit_notes` registra conflictos preexistentes durante `202612230003`, revisa manualmente esas facturas antes de habilitar el índice único correspondiente; la protección concurrente sigue operando mediante `pg_advisory_xact_lock` en `fn_create_invoice_with_items` y `fn_attach_invoice_document`.

## 2. Edge Functions modificadas

Desplegar después de aplicar las migraciones SQL:
- `supabase/functions/drive-proxy` (incluye módulo compartido `supabase/functions/_shared/driveClient.ts`: propagación de `parentIdsChain`, bandera `justEmptiedParentIds` / `p_emptied_in_current_run` y `canBypassEmptiedParentCooldown` para limpieza segura de carpetas padre vacías de abajo hacia arriba, conservación estricta de carpetas principales y compartidas, y soporte para respaldos comprimidos `.json.gz`).
- `supabase/functions/admin-users`
- `supabase/functions/backup-export` (exporta todas las tablas operativas incluyendo `device_sync_heartbeats`, `product_code_index`, `catalog_batch_idempotency`, `drive_folder_write_leases`, `invoice_duplicate_audit_notes` y `operation_ids`, con compresión `gzip` determinista `.json.gz` y paginación por llave primaria omitiendo `fcm_token`).

## 3. Variables de entorno requeridas en Supabase Secrets

Verificar en el proyecto remoto antes de desplegar:
- `SUPABASE_URL`
- `SUPABASE_ANON_KEY`
- `SUPABASE_SERVICE_ROLE_KEY`
- `GOOGLE_CLIENT_ID`
- `GOOGLE_CLIENT_SECRET`
- `GOOGLE_REFRESH_TOKEN`
- `DRIVE_ROOT_FOLDER_ID` (opcional si se resuelve dinámicamente bajo `MATHERRAM`)
- `BACKUP_CRON_SECRET` (para respaldos automáticos programados en `backup-export`)

Nunca incluir `SUPABASE_SERVICE_ROLE_KEY` ni credenciales OAuth de Google Drive en código Android, `BuildConfig` ni `local.properties`.

## 4. Orden recomendado de despliegue (requiere autorización del Administrador)

1. Generar un respaldo preventivo en producción con `backup-export` antes de aplicar cambios.
2. Verificar en `supabase_migrations.schema_migrations` qué migraciones faltan y probar la secuencia completa (`202612220003`..`202612260001`) en un proyecto/rama de pruebas aislado (`supabase db reset` o instancia staging).
3. Ejecutar verificación SQL transaccional (`supabase/tests/audit_verification.sql`, envuelta en `BEGIN; ... ROLLBACK;`) y verificación HTTP/RLS (`scripts/verify_backend.mjs`) contra la instancia aislada usando distintos roles (`anon`, pendiente, suspendido, `EMPLOYEE`, `SUPERVISOR`, `ADMIN`, otra organización).
4. Con autorización del administrador, aplicar las **11 migraciones pendientes en orden secuencial exacto** al proyecto Supabase productivo:
   `202612220003` -> `202612220004` -> `202612230001` -> `202612230002` -> `202612230003` -> `202612230004` -> `202612230005` -> `202612240001` -> `202612250001` -> `202612250002` -> `202612260001`
5. Desplegar las Edge Functions en este orden:
   - `supabase functions deploy drive-proxy`
   - `supabase functions deploy admin-users`
   - `supabase functions deploy backup-export`
6. Compilar y publicar la nueva versión Android manteniendo el mismo `applicationId` (`com.aistudio.matherram.kxvpmr`) y keystore de firma.

## 5. Pruebas previas y verificación posterior

- **Pruebas locales / estáticas**: `node --test scripts/backend_verification.test.mjs`, `node scripts/verify_backend.mjs` y `./gradlew :app:testDebugUnitTest`.
- **Verificación SQL transaccional en staging**: Ejecutar `psql "$STAGING_DB_URL" -v ON_ERROR_STOP=1 -f supabase/tests/audit_verification.sql` (usa `BEGIN; ... ROLLBACK;` sobre registros sintéticos sin alterar el catálogo productivo).
- **Verificación HTTP / RLS contra entorno aislado**: Configurar `SUPABASE_URL`, `SUPABASE_ANON_KEY` y tokens JWT de prueba en entorno staging (nunca ejecutar pruebas destructivas sobre producción) y correr `node scripts/verify_backend.mjs`.
- **Consultas SQL de verificación post-despliegue** (solo lectura sobre remoto):
  - Verificar historial de migraciones aplicadas y capacidades activas del backend (`schema_version = 202612250002`):
    `SELECT version FROM supabase_migrations.schema_migrations ORDER BY version;`
    `SELECT public.fn_get_backend_capabilities();`
  - Verificar integridad intacta del catálogo (`~16,074` productos):
    `SELECT COUNT(*) AS total_products, COUNT(*) FILTER (WHERE active) AS active_products FROM public.products;`
  - Confirmar que ninguna función propia en `public` mantiene `EXECUTE` para `PUBLIC` o `anon`:
    `SELECT p.proname, pg_get_function_identity_arguments(p.oid) FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace LEFT JOIN pg_depend d ON d.objid = p.oid AND d.deptype = 'e' WHERE n.nspname = 'public' AND p.prokind = 'f' AND d.objid IS NULL AND (has_function_privilege('anon', p.oid, 'EXECUTE') OR has_function_privilege('public', p.oid, 'EXECUTE'));`
  - Confirmar firma única de 17 parámetros en `fn_upsert_products_batch_v2`, existencia de `fn_get_import_session_status`, `fn_evaluate_product_compatibility_sql`, `fn_admin_resolve_unrecoverable_device` y `fn_finalize_item_shortage`:
    `SELECT oid::regprocedure FROM pg_proc WHERE pronamespace = 'public'::regnamespace AND proname IN ('fn_upsert_products_batch_v2', 'fn_get_import_session_status', 'fn_evaluate_product_compatibility_sql', 'fn_admin_resolve_unrecoverable_device', 'fn_finalize_item_shortage', 'fn_get_backend_capabilities', 'fn_report_device_sync_status');`
    `SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = 'public' AND ((table_name = 'operation_ids' AND column_name IN ('organization_id', 'item_id', 'payload_sha256')) OR (table_name = 'inventory_import_batches' AND column_name IN ('import_session_id', 'import_status', 'committed_chunk_indices')) OR (table_name = 'device_sync_heartbeats' AND column_name = 'resolution_status'));`
- **Revisión operativa post-despliegue**:
  - Confirmar en logs de Supabase que no hay errores `42501`/`42P13`/`42702` al abrir recepciones, confirmar faltantes definitivos, escanear, subir evidencias, importar catálogo o ejecutar respaldos.
  - Verificar que `backup-export` genera un manifiesto nuevo con `sha256_hash`, archivo `.json.gz`, fecha y tamaño visible en *Cuenta → Sistema*.

## 6. Plan de recuperación y prueba de restauración (solo entorno aislado)

1. **Nunca restaurar un respaldo sobre la base de datos de producción durante pruebas.**
2. Descargar el archivo de respaldo (`.json.gz` o `.json`) desde Google Drive (`MATHERRAM/Respaldos/`) usando credenciales de administrador, descomprimir si aplica (`gunzip`) y validar el hash SHA-256 contra `backup_manifests.sha256_hash`. Si difiere, descartar el archivo por corrupción.
3. En una instancia Postgres/Supabase de pruebas limpia (esquema con migraciones `202612190001`..`202612250002` aplicadas):
   - Deshabilitar temporalmente triggers de auditoría solo si se importan IDs históricos en el entorno aislado.
   - Insertar en orden referencial: `organizations` -> `warehouses` -> `users` -> `operational_settings` -> `catalog_versions` -> `products` -> `product_code_index` -> `supplier_mappings` -> `supplier_parsing_rules` -> `barcode_mappings` -> `drive_folders_cache` -> `drive_files` -> `drive_folder_write_leases` -> `invoices` -> `invoice_documents` -> `invoice_items` -> `invoice_duplicate_audit_notes` -> `reception_participants` -> `reception_movements` -> `reception_allocations` -> `physical_lot_reservations` -> `evidence_photos` -> `incidents` -> `tasks` -> `task_assignments` -> `task_evidences` -> `task_events` -> `announcements` -> `announcement_targets` -> `announcement_reads` -> `operation_ids` -> `catalog_batch_idempotency` -> `device_sync_heartbeats` -> `deleted_entity_tombstones` -> `audit_logs` -> `backup_manifests`.
   - Validar conteos por tabla comparando contra `row_counts` del respaldo y verificar integridad de `invoices`, `products` (~16,074 registros) y referencias `drive_files`.
4. Si una migración nueva presentara fallos funcionales tras desplegar en producción: revertir temporalmente la versión de app cliente afectada o publicar una **migración correctiva hacia adelante (`forward-only`)**. **Nunca** ejecutar `DROP TABLE`, `TRUNCATE public.products` ni editar migraciones históricas ya aplicadas.

