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

> Nota sobre duplicados históricos: Si `invoice_duplicate_audit_notes` registra conflictos preexistentes durante `202612230003`, revisa manualmente esas facturas antes de habilitar el índice único correspondiente; la protección concurrente sigue operando mediante `pg_advisory_xact_lock` en `fn_create_invoice_with_items`.

## 2. Edge Functions modificadas

Desplegar después de aplicar las migraciones SQL:
- `supabase/functions/drive-proxy` (incluye módulo compartido `supabase/functions/_shared/driveClient.ts`)
- `supabase/functions/admin-users`
- `supabase/functions/backup-export`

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
2. Probar las migraciones `202612230001`..`202612230004` en un proyecto/rama de pruebas aislado (`supabase db reset` o instancia staging).
3. Ejecutar verificación de políticas y RPCs reales contra la instancia aislada usando `scripts/verify_backend.mjs` y pruebas de roles (`anon`, pendiente, suspendido, `EMPLOYEE`, `SUPERVISOR`, `ADMIN`, otra organización).
4. Con autorización del administrador, aplicar las 4 migraciones al proyecto Supabase productivo.
5. Desplegar las Edge Functions en este orden:
   - `supabase functions deploy drive-proxy`
   - `supabase functions deploy admin-users`
   - `supabase functions deploy backup-export`
6. Compilar y publicar la nueva versión Android manteniendo el mismo `applicationId` (`com.aistudio.matherram.kxvpmr`) y keystore de firma.

## 5. Pruebas previas y verificación posterior

- **Pruebas locales / estáticas**: `node --test scripts/backend_verification.test.mjs` y `./gradlew :app:testDebugUnitTest`.
- **Verificación HTTP / RLS contra entorno aislado**: Configurar `SUPABASE_URL`, `SUPABASE_ANON_KEY` y tokens JWT de prueba en entorno staging (nunca ejecutar pruebas destructivas sobre producción) y correr `node scripts/verify_backend.mjs`.
- **Revisión post-despliegue**:
  - Confirmar en Supabase logs que no hay errores `42501`/`42P13`/`42702` al abrir recepciones, escanear, subir evidencias o ejecutar respaldos.
  - Verificar que `backup-export` genera un manifiesto nuevo con `sha256_hash`, fecha y tamaño visible en *Cuenta → Sistema*.

## 6. Plan de recuperación y prueba de restauración (solo entorno aislado)

1. **Nunca restaurar un respaldo sobre la base de datos de producción durante pruebas.**
2. Descargar el archivo JSON de respaldo desde Google Drive (`MATHERRAM/Respaldos/`) usando credenciales de administrador y calcular su `sha256`:
   - Comparar el hash obtenido contra `backup_manifests.sha256_hash`. Si difiere, descartar el archivo por corrupción.
3. En una instancia Postgres/Supabase de pruebas limpia (esquema con migraciones al día):
   - Deshabilitar temporalmente triggers de auditoría solo si se importan IDs históricos en el entorno aislado.
   - Insertar en orden referencial: `organizations` -> `warehouses` -> `users` -> `operational_settings` -> `catalog_versions` -> `products` -> `supplier_mappings` -> `supplier_parsing_rules` -> `barcode_mappings` -> `drive_folders_cache` -> `drive_files` -> `invoices` -> `invoice_documents` -> `invoice_items` -> `reception_participants` -> `reception_movements` -> `reception_allocations` -> `physical_lot_reservations` -> `evidence_photos` -> `incidents` -> `tasks` -> `task_assignments` -> `task_evidences` -> `task_events` -> `announcements` -> `announcement_targets` -> `announcement_reads` -> `deleted_entity_tombstones` -> `audit_logs` -> `backup_manifests`.
   - Validar conteos por tabla comparando contra `row_counts` del respaldo y verificar integridad de `invoices`, `products` (~16,074 registros) y referencias `drive_files`.
4. Si una migración nueva presentara fallos funcionales tras desplegar en producción: revertir tráfico de app o publicar una migración correctiva hacia adelante sin ejecutar `DROP TABLE` ni truncar `public.products`.
