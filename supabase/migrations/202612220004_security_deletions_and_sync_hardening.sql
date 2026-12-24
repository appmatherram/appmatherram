-- =============================================================================
-- MATHERRAM Migration 0013 (202612220004):
-- Security Hardening, Admin Deletions (Tasks, Announcements, Users), Tombstones,
-- Announcement Read vs Confirmation Separation, and Drive Tareas Folder Auto-Cleanup.
-- Forward-only migration. Never alters 202612190001..202612220003 or public.products.
-- =============================================================================

-- ============================================================================
-- 1. USERS DELETION SCHEMA, ATOMIC UPDATE/DELETE & LAST-ADMIN PROTECTION
-- ============================================================================

ALTER TABLE public.users
    DROP CONSTRAINT IF EXISTS users_id_fkey;

DO $$
DECLARE
    v_constraint_name TEXT;
BEGIN
    SELECT c.conname INTO v_constraint_name
    FROM pg_constraint c
    JOIN pg_class t ON t.oid = c.conrelid
    JOIN pg_namespace n ON n.oid = t.relnamespace
    WHERE n.nspname = 'public'
      AND t.relname = 'users'
      AND c.contype = 'c'
      AND pg_get_constraintdef(c.oid) ILIKE '%status%';

    IF v_constraint_name IS NOT NULL THEN
        EXECUTE format('ALTER TABLE public.users DROP CONSTRAINT IF EXISTS %I', v_constraint_name);
    END IF;
END $$;

ALTER TABLE public.users
    ADD CONSTRAINT users_status_check
    CHECK (status IN ('PENDING_AUTHORIZATION', 'ACTIVE', 'REJECTED', 'SUSPENDED', 'DELETED'));

ALTER TABLE public.users
    ADD COLUMN IF NOT EXISTS deleted_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS deleted_by_uid UUID REFERENCES public.users(id) ON DELETE SET NULL;

CREATE INDEX IF NOT EXISTS idx_users_org_not_deleted
    ON public.users (organization_id, created_at DESC)
    WHERE status <> 'DELETED';

CREATE OR REPLACE FUNCTION public.fn_admin_update_employee(
    p_org_id TEXT,
    p_actor_uid UUID,
    p_target_uid UUID,
    p_display_name TEXT,
    p_role TEXT,
    p_active BOOLEAN,
    p_status_reason TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_clean_org TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_clean_name TEXT := TRIM(COALESCE(p_display_name, ''));
    v_clean_role TEXT := UPPER(TRIM(COALESCE(p_role, '')));
    v_clean_reason TEXT := NULLIF(TRIM(COALESCE(p_status_reason, '')), '');
    v_actor public.users%ROWTYPE;
    v_target public.users%ROWTYPE;
    v_updated public.users%ROWTYPE;
    v_active_admin_count INT := 0;
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_admin_update_employee solo puede invocarse desde el servidor (service_role).';
    END IF;

    IF v_clean_org IS NULL OR p_actor_uid IS NULL OR p_target_uid IS NULL THEN
        RAISE EXCEPTION 'Faltan parámetros requeridos para actualizar el usuario.';
    END IF;

    IF LENGTH(v_clean_name) < 2 OR v_clean_role NOT IN ('ADMIN', 'SUPERVISOR', 'EMPLOYEE') THEN
        RAISE EXCEPTION 'Datos inválidos para actualizar la cuenta.';
    END IF;

    SELECT * INTO v_actor
    FROM public.users
    WHERE id = p_actor_uid
      AND organization_id = v_clean_org
      AND active = TRUE
      AND status = 'ACTIVE'
      AND role = 'ADMIN';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Solo un Administrador activo de la organización puede editar cuentas.';
    END IF;

    -- Lock active ADMIN rows in organization to prevent concurrent last-admin demotion/suspension races
    PERFORM id
    FROM public.users
    WHERE organization_id = v_clean_org
      AND role = 'ADMIN'
      AND active = TRUE
      AND status = 'ACTIVE'
    FOR UPDATE;

    SELECT COUNT(*) INTO v_active_admin_count
    FROM public.users
    WHERE organization_id = v_clean_org
      AND role = 'ADMIN'
      AND active = TRUE
      AND status = 'ACTIVE';

    SELECT * INTO v_target
    FROM public.users
    WHERE id = p_target_uid
      AND organization_id = v_clean_org
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Usuario no encontrado en esta organización.';
    END IF;

    IF v_target.status = 'DELETED' THEN
        RAISE EXCEPTION 'No se puede modificar un usuario que ya fue eliminado.';
    END IF;

    IF v_target.role = 'ADMIN'
       AND v_target.active = TRUE
       AND v_target.status = 'ACTIVE'
       AND (v_clean_role <> 'ADMIN' OR NOT COALESCE(p_active, FALSE))
       AND v_active_admin_count <= 1 THEN
        RAISE EXCEPTION 'Debe permanecer al menos un Administrador activo en MATHERRAM.';
    END IF;

    UPDATE public.users
    SET display_name = LEFT(v_clean_name, 120),
        role = v_clean_role,
        active = COALESCE(p_active, FALSE),
        status = CASE WHEN COALESCE(p_active, FALSE) THEN 'ACTIVE' ELSE 'SUSPENDED' END,
        status_reason = LEFT(v_clean_reason, 300),
        suspended_by_uid = CASE WHEN COALESCE(p_active, FALSE) THEN NULL ELSE v_actor.id END,
        suspended_by_name = CASE WHEN COALESCE(p_active, FALSE) THEN NULL ELSE v_actor.display_name END,
        updated_at = NOW()
    WHERE id = v_target.id
      AND organization_id = v_clean_org
    RETURNING * INTO v_updated;

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, metadata, summary, organization_id, created_at
    ) VALUES (
        'aud_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        'EMPLOYEE_UPDATED',
        v_actor.id,
        v_actor.display_name,
        v_actor.role,
        'users',
        v_target.id::TEXT,
        v_clean_reason,
        jsonb_build_object(
            'previous_role', v_target.role,
            'new_role', v_updated.role,
            'previous_active', v_target.active,
            'new_active', v_updated.active
        ),
        'Actualizó a @' || v_updated.username || ': rol=' || v_updated.role || ', activo=' || v_updated.active::TEXT,
        v_clean_org,
        NOW()
    );

    RETURN to_jsonb(v_updated);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_admin_delete_user(
    p_org_id TEXT,
    p_actor_uid UUID,
    p_target_uid UUID,
    p_reason TEXT DEFAULT 'Baja definitiva de usuario'
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_clean_org TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_clean_reason TEXT := COALESCE(NULLIF(TRIM(COALESCE(p_reason, '')), ''), 'Baja definitiva de usuario');
    v_actor public.users%ROWTYPE;
    v_target public.users%ROWTYPE;
    v_active_admin_count INT := 0;
    v_has_restrict_refs BOOLEAN := FALSE;
    v_deletion_mode TEXT := 'TOMBSTONE';
    v_audit_id TEXT := 'aud_' || REPLACE(gen_random_uuid()::TEXT, '-', '');
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_admin_delete_user solo puede invocarse desde el servidor (service_role).';
    END IF;

    IF v_clean_org IS NULL OR p_actor_uid IS NULL OR p_target_uid IS NULL THEN
        RAISE EXCEPTION 'Faltan parámetros requeridos para eliminar al usuario.';
    END IF;

    IF p_actor_uid = p_target_uid THEN
        RAISE EXCEPTION 'No puedes eliminar tu propia cuenta de Administrador.';
    END IF;

    SELECT * INTO v_actor
    FROM public.users
    WHERE id = p_actor_uid
      AND organization_id = v_clean_org
      AND active = TRUE
      AND status = 'ACTIVE'
      AND role = 'ADMIN';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Solo un Administrador activo de la organización puede eliminar usuarios.';
    END IF;

    -- Lock active ADMIN rows in org to serialize concurrent admin deletions
    PERFORM id
    FROM public.users
    WHERE organization_id = v_clean_org
      AND role = 'ADMIN'
      AND active = TRUE
      AND status = 'ACTIVE'
    FOR UPDATE;

    SELECT COUNT(*) INTO v_active_admin_count
    FROM public.users
    WHERE organization_id = v_clean_org
      AND role = 'ADMIN'
      AND active = TRUE
      AND status = 'ACTIVE';

    SELECT * INTO v_target
    FROM public.users
    WHERE id = p_target_uid
      AND organization_id = v_clean_org
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Usuario no encontrado en esta organización.';
    END IF;

    IF v_target.status = 'DELETED' THEN
        RETURN jsonb_build_object(
            'deleted', TRUE,
            'idempotent_replay', TRUE,
            'deletion_mode', 'TOMBSTONE',
            'target_user_id', v_target.id,
            'previous_username', v_target.username,
            'previous_display_name', v_target.display_name,
            'previous_role', v_target.role
        );
    END IF;

    IF v_target.role = 'ADMIN'
       AND v_target.active = TRUE
       AND v_target.status = 'ACTIVE'
       AND v_active_admin_count <= 1 THEN
        RAISE EXCEPTION 'Debe permanecer al menos un Administrador activo en MATHERRAM.';
    END IF;

    -- Cancel unfinished task assignments belonging to the deleted user so they leave active inboxes/badges cleanly
    UPDATE public.task_assignments
    SET status = 'CANCELLED',
        review_comment = 'Asignación cerrada por eliminación del usuario',
        version = version + 1,
        updated_at = NOW()
    WHERE organization_id = v_clean_org
      AND assignee_uid = v_target.id
      AND status IN ('PENDING', 'IN_PROGRESS', 'SUBMITTED', 'CORRECTION_REQUESTED');

    DELETE FROM public.access_requests
    WHERE user_id = v_target.id
      AND organization_id = v_clean_org;

    DELETE FROM public.notifications
    WHERE organization_id = v_clean_org
      AND target_uid = v_target.id;

    DELETE FROM public.announcement_targets
    WHERE organization_id = v_clean_org
      AND user_id = v_target.id;

    -- Check all ON DELETE RESTRICT foreign keys pointing to public.users(id)
    SELECT (
        EXISTS (SELECT 1 FROM public.tasks t WHERE t.created_by_uid = v_target.id)
        OR EXISTS (SELECT 1 FROM public.task_assignments ta WHERE ta.assignee_uid = v_target.id)
        OR EXISTS (SELECT 1 FROM public.task_evidences te WHERE te.uploaded_by_uid = v_target.id)
        OR EXISTS (SELECT 1 FROM public.task_events tev WHERE tev.actor_uid = v_target.id)
        OR EXISTS (SELECT 1 FROM public.announcements a WHERE a.created_by_uid = v_target.id)
        OR EXISTS (SELECT 1 FROM public.announcement_reads ar WHERE ar.user_id = v_target.id)
    ) INTO v_has_restrict_refs;

    IF v_has_restrict_refs THEN
        v_deletion_mode := 'TOMBSTONE';
        UPDATE public.users
        SET active = FALSE,
            status = 'DELETED',
            status_reason = LEFT(v_clean_reason, 300),
            fcm_token = NULL,
            must_change_password = FALSE,
            username = 'deleted_' || REPLACE(LEFT(v_target.id::TEXT, 8), '-', '') || '_' || RIGHT(REPLACE(gen_random_uuid()::TEXT, '-', ''), 4),
            suspended_by_uid = v_actor.id,
            suspended_by_name = v_actor.display_name,
            deleted_at = NOW(),
            deleted_by_uid = v_actor.id,
            updated_at = NOW()
        WHERE id = v_target.id
          AND organization_id = v_clean_org;
    ELSE
        v_deletion_mode := 'HARD_DELETE';
        DELETE FROM public.users
        WHERE id = v_target.id
          AND organization_id = v_clean_org;
    END IF;

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, metadata, summary, organization_id, created_at
    ) VALUES (
        v_audit_id,
        'EMPLOYEE_DELETED',
        v_actor.id,
        v_actor.display_name,
        v_actor.role,
        'users',
        v_target.id::TEXT,
        LEFT(v_clean_reason, 300),
        jsonb_build_object(
            'previous_username', v_target.username,
            'previous_display_name', v_target.display_name,
            'previous_role', v_target.role,
            'deletion_mode', v_deletion_mode
        ),
        'Administrador ' || v_actor.display_name || ' eliminó usuario @' || v_target.username ||
            ' (' || v_target.display_name || ', rol=' || v_target.role || ', modo=' || v_deletion_mode || ').',
        v_clean_org,
        NOW()
    );

    RETURN jsonb_build_object(
        'deleted', TRUE,
        'idempotent_replay', FALSE,
        'deletion_mode', v_deletion_mode,
        'target_user_id', v_target.id,
        'previous_username', v_target.username,
        'previous_display_name', v_target.display_name,
        'previous_role', v_target.role,
        'audit_id', v_audit_id
    );
END;
$$;

-- ============================================================================
-- 2. ORG-SCOPED SYSTEM METRICS & EPHEMERAL PRUNING
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_get_org_system_health_metrics(p_org_id TEXT DEFAULT NULL)
RETURNS JSONB
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_db_bytes BIGINT;
    v_products BIGINT;
    v_invoices BIGINT;
    v_movements BIGINT;
    v_photos BIGINT;
    v_docs BIGINT;
    v_last_backup JSONB;
    v_catalog_ver BIGINT := 0;
BEGIN
    IF COALESCE(auth.role(), '') = 'service_role' THEN
        v_org_id := COALESCE(v_org_id, 'matherram');
    ELSE
        SELECT * INTO v_actor
        FROM public.users
        WHERE id = auth.uid()
          AND active = TRUE
          AND status = 'ACTIVE'
          AND role = 'ADMIN';
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Solo el Administrador puede consultar métricas de sistema.';
        END IF;
        IF v_org_id IS NOT NULL AND v_org_id IS DISTINCT FROM v_actor.organization_id THEN
            RAISE EXCEPTION 'Acceso denegado: métricas de otra organización.';
        END IF;
        v_org_id := v_actor.organization_id;
    END IF;

    SELECT pg_database_size(current_database()) INTO v_db_bytes;
    SELECT COUNT(*) INTO v_products FROM public.products WHERE organization_id = v_org_id;
    SELECT COUNT(*) INTO v_invoices FROM public.invoices WHERE organization_id = v_org_id;
    SELECT COUNT(*) INTO v_movements FROM public.reception_movements WHERE organization_id = v_org_id;
    SELECT COUNT(*) INTO v_photos FROM public.evidence_photos WHERE organization_id = v_org_id;
    SELECT COUNT(*) INTO v_docs FROM public.invoice_documents WHERE organization_id = v_org_id;

    SELECT COALESCE(cv.current_version, 0) INTO v_catalog_ver
    FROM public.catalog_versions cv
    WHERE cv.organization_id = v_org_id
       OR (v_org_id = 'matherram' AND cv.id = 'matherram_main')
    ORDER BY cv.updated_at DESC
    LIMIT 1;

    SELECT to_jsonb(b) INTO v_last_backup
    FROM public.backup_manifests b
    WHERE b.organization_id = v_org_id
    ORDER BY b.created_at DESC
    LIMIT 1;

    RETURN jsonb_build_object(
        'organization_id', v_org_id,
        'db_size_bytes', v_db_bytes,
        'db_free_limit_bytes', 524288000,
        'products_count', v_products,
        'invoices_count', v_invoices,
        'movements_count', v_movements,
        'evidence_photos_count', v_photos,
        'invoice_documents_count', v_docs,
        'catalog_version', COALESCE(v_catalog_ver, 0),
        'last_backup', v_last_backup,
        'measured_at', NOW()
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_get_system_health_metrics()
RETURNS JSONB
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
BEGIN
    IF COALESCE(auth.role(), '') = 'service_role' THEN
        RETURN public.fn_get_org_system_health_metrics('matherram');
    END IF;

    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid()
      AND active = TRUE
      AND status = 'ACTIVE'
      AND role = 'ADMIN';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Solo el Administrador puede consultar métricas de sistema.';
    END IF;

    RETURN public.fn_get_org_system_health_metrics(v_actor.organization_id);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_admin_prune_ephemeral_tables(
    p_retention_days INT DEFAULT 14,
    p_org_id TEXT DEFAULT NULL,
    p_actor_uid UUID DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_days INT := GREATEST(COALESCE(p_retention_days, 14), 3);
    v_cutoff TIMESTAMPTZ := NOW() - make_interval(days => v_days);
    v_notif_cutoff TIMESTAMPTZ := NOW() - INTERVAL '30 days';
    v_now_ms BIGINT := (EXTRACT(EPOCH FROM NOW()) * 1000)::BIGINT;
    v_actor public.users%ROWTYPE;
    v_target_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_op_ids_deleted INT := 0;
    v_locks_deleted INT := 0;
    v_notif_deleted INT := 0;
    v_orphan_drive_deleted INT := 0;
    v_orphan_drive_queued INT := 0;
    v_row RECORD;
BEGIN
    IF COALESCE(auth.role(), '') = 'service_role' THEN
        IF p_actor_uid IS NOT NULL THEN
            SELECT * INTO v_actor
            FROM public.users
            WHERE id = p_actor_uid
              AND active = TRUE
              AND status = 'ACTIVE'
              AND role = 'ADMIN';
            IF NOT FOUND THEN
                RAISE EXCEPTION 'Solo el Administrador activo puede depurar tablas temporales.';
            END IF;
            IF v_target_org_id IS NOT NULL AND v_target_org_id IS DISTINCT FROM v_actor.organization_id THEN
                RAISE EXCEPTION 'Acceso denegado: depuración para otra organización.';
            END IF;
            v_target_org_id := v_actor.organization_id;
        ELSE
            v_target_org_id := COALESCE(v_target_org_id, 'matherram');
        END IF;
    ELSE
        SELECT * INTO v_actor
        FROM public.users
        WHERE id = auth.uid()
          AND active = TRUE
          AND status = 'ACTIVE'
          AND role = 'ADMIN';
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Solo el Administrador activo puede depurar tablas temporales.';
        END IF;
        IF v_target_org_id IS NOT NULL AND v_target_org_id IS DISTINCT FROM v_actor.organization_id THEN
            RAISE EXCEPTION 'Acceso denegado: depuración para otra organización.';
        END IF;
        v_target_org_id := v_actor.organization_id;
    END IF;

    DELETE FROM public.operation_ids o
    USING public.users u
    WHERE o.actor_uid = u.id
      AND u.organization_id = v_target_org_id
      AND o.created_at < v_cutoff;
    GET DIAGNOSTICS v_op_ids_deleted = ROW_COUNT;

    DELETE FROM public.count_locks
    WHERE organization_id = v_target_org_id
      AND (active = FALSE OR expires_at_epoch_ms < (v_now_ms - 86400000));
    GET DIAGNOSTICS v_locks_deleted = ROW_COUNT;

    DELETE FROM public.notifications
    WHERE organization_id = v_target_org_id
      AND created_at < v_notif_cutoff;
    GET DIAGNOSTICS v_notif_deleted = ROW_COUNT;

    FOR v_row IN
        SELECT df.id, df.drive_file_id, df.organization_id, df.invoice_id, df.reception_label
        FROM public.drive_files df
        WHERE df.organization_id = v_target_org_id
          AND df.category <> 'RESPALDO'
          AND df.created_at < NOW() - INTERVAL '15 minutes'
          AND NOT public.fn_is_drive_file_referenced(df.id, df.drive_file_id)
        FOR UPDATE SKIP LOCKED
    LOOP
        DELETE FROM public.drive_files WHERE id = v_row.id AND organization_id = v_row.organization_id;
        v_orphan_drive_deleted := v_orphan_drive_deleted + 1;

        IF COALESCE(TRIM(v_row.drive_file_id), '') <> ''
           AND NOT public.fn_is_drive_file_referenced(NULL, v_row.drive_file_id) THEN
            INSERT INTO public.drive_deletion_queue (
                id, drive_file_id, drive_row_id, organization_id,
                source_invoice_id, source_folio, reason,
                requested_by_uid, requested_by_name, status, next_retry_at
            ) VALUES (
                'ddq_' || replace(gen_random_uuid()::text, '-', ''),
                v_row.drive_file_id,
                v_row.id,
                v_row.organization_id,
                v_row.invoice_id,
                COALESCE(v_row.reception_label, 'HUERFANO'),
                'Depuración segura de metadatos Drive sin referencia activa',
                v_actor.id,
                COALESCE(NULLIF(v_actor.display_name, ''), 'Sistema'),
                'PENDING',
                NOW()
            )
            ON CONFLICT (organization_id, drive_file_id)
            WHERE status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
            DO NOTHING;
            v_orphan_drive_queued := v_orphan_drive_queued + 1;
        END IF;
    END LOOP;

    RETURN jsonb_build_object(
        'organization_id', v_target_org_id,
        'operation_ids_deleted', v_op_ids_deleted,
        'count_locks_deleted', v_locks_deleted,
        'notifications_deleted', v_notif_deleted,
        'orphan_drive_files_deleted', v_orphan_drive_deleted,
        'orphan_drive_files_queued', v_orphan_drive_queued
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_prune_ephemeral_tables(p_retention_days INT DEFAULT 14)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
BEGIN
    RETURN public.fn_admin_prune_ephemeral_tables(p_retention_days, NULL, NULL);
END;
$$;

-- ============================================================================
-- 3. DELETED ENTITY TOMBSTONES & TASK / ANNOUNCEMENT DELETION HELPERS
-- ============================================================================

CREATE TABLE IF NOT EXISTS public.deleted_entity_tombstones (
    id TEXT PRIMARY KEY,
    organization_id TEXT NOT NULL REFERENCES public.organizations(id) ON DELETE CASCADE,
    entity_type TEXT NOT NULL CHECK (entity_type IN ('TASK', 'ANNOUNCEMENT', 'INVOICE', 'USER')),
    entity_id TEXT NOT NULL,
    deleted_by_uid UUID REFERENCES public.users(id) ON DELETE SET NULL,
    deleted_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    reason TEXT,
    UNIQUE (organization_id, entity_type, entity_id)
);

CREATE INDEX IF NOT EXISTS idx_deleted_tombstones_org_type_at
    ON public.deleted_entity_tombstones (organization_id, entity_type, deleted_at DESC);

ALTER TABLE public.deleted_entity_tombstones ENABLE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS p_tombstones_select ON public.deleted_entity_tombstones;
CREATE POLICY p_tombstones_select ON public.deleted_entity_tombstones
    FOR SELECT USING (
        EXISTS (
            SELECT 1 FROM public.users u
            WHERE u.id = auth.uid()
              AND u.active = TRUE
              AND u.status = 'ACTIVE'
              AND u.organization_id = deleted_entity_tombstones.organization_id
        )
    );

DROP POLICY IF EXISTS p_tombstones_block_insert ON public.deleted_entity_tombstones;
CREATE POLICY p_tombstones_block_insert ON public.deleted_entity_tombstones
    FOR INSERT WITH CHECK (FALSE);

DROP POLICY IF EXISTS p_tombstones_block_update ON public.deleted_entity_tombstones;
CREATE POLICY p_tombstones_block_update ON public.deleted_entity_tombstones
    FOR UPDATE USING (FALSE) WITH CHECK (FALSE);

DROP POLICY IF EXISTS p_tombstones_block_delete ON public.deleted_entity_tombstones;
CREATE POLICY p_tombstones_block_delete ON public.deleted_entity_tombstones
    FOR DELETE USING (FALSE);

REVOKE ALL ON public.deleted_entity_tombstones FROM PUBLIC, anon, authenticated;
GRANT SELECT ON public.deleted_entity_tombstones TO authenticated;
GRANT ALL PRIVILEGES ON public.deleted_entity_tombstones TO service_role;

CREATE OR REPLACE FUNCTION public.fn_is_entity_tombstoned(
    p_org_id TEXT,
    p_entity_type TEXT,
    p_entity_id TEXT
)
RETURNS BOOLEAN
LANGUAGE SQL
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
    SELECT EXISTS (
        SELECT 1
        FROM public.deleted_entity_tombstones det
        WHERE det.organization_id = TRIM(COALESCE(p_org_id, ''))
          AND det.entity_type = UPPER(TRIM(COALESCE(p_entity_type, '')))
          AND det.entity_id = TRIM(COALESCE(p_entity_id, ''))
    );
$$;

-- ============================================================================
-- 4. EXTEND PROTECTED PATHS, TAREAS LEAF MATCHING, REFERENCES & RECOVERY
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_extract_matherram_task_id_from_text(p_text TEXT)
RETURNS TEXT
LANGUAGE SQL
IMMUTABLE
AS $$
    SELECT (regexp_match(COALESCE(p_text, ''), '(tsk_[0-9a-zA-Z-]{6,64})'))[1];
$$;

CREATE OR REPLACE FUNCTION public.fn_is_protected_matherram_folder_path(p_folder_path TEXT)
RETURNS BOOLEAN
LANGUAGE SQL
IMMUTABLE
AS $$
    SELECT CASE
        WHEN NULLIF(TRIM(COALESCE(p_folder_path, '')), '') IS NULL THEN TRUE
        WHEN LOWER(TRIM(BOTH '/' FROM TRIM(p_folder_path))) IN (
            'matherram',
            'matherram/facturas',
            'matherram/evidencias',
            'matherram/tareas',
            'matherram/reportes',
            'matherram/respaldos'
        ) THEN TRUE
        WHEN LOWER(TRIM(BOTH '/' FROM TRIM(p_folder_path))) NOT LIKE 'matherram/facturas/%'
         AND LOWER(TRIM(BOTH '/' FROM TRIM(p_folder_path))) NOT LIKE 'matherram/evidencias/%'
         AND LOWER(TRIM(BOTH '/' FROM TRIM(p_folder_path))) NOT LIKE 'matherram/tareas/%' THEN TRUE
        ELSE FALSE
    END;
$$;

CREATE OR REPLACE FUNCTION public.fn_is_dedicated_leaf_folder_path(
    p_folder_path TEXT,
    p_source_invoice_id TEXT DEFAULT NULL
)
RETURNS BOOLEAN
LANGUAGE plpgsql
IMMUTABLE
AS $$
DECLARE
    v_clean TEXT := NULLIF(TRIM(BOTH '/' FROM TRIM(COALESCE(p_folder_path, ''))), '');
    v_parts TEXT[];
    v_len INT;
    v_section TEXT;
    v_leaf TEXT;
    v_clean_source TEXT := NULLIF(TRIM(COALESCE(p_source_invoice_id, '')), '');
BEGIN
    IF v_clean IS NULL OR public.fn_is_protected_matherram_folder_path(v_clean) THEN
        RETURN FALSE;
    END IF;

    v_parts := string_to_array(v_clean, '/');
    v_len := COALESCE(array_length(v_parts, 1), 0);
    IF v_len < 5 THEN
        RETURN FALSE;
    END IF;

    v_section := LOWER(COALESCE(v_parts[2], ''));
    v_leaf := COALESCE(v_parts[v_len], '');

    -- Dedicated invoice document folder: MATHERRAM/Facturas/<Año>/<Mes>/<Proveedor>/<Factura> (6 segments)
    IF v_section = 'facturas' AND v_len = 6 THEN
        IF v_clean_source IS NOT NULL THEN
            RETURN (
                v_leaf = v_clean_source
                OR v_leaf LIKE ('%_' || v_clean_source)
            );
        END IF;
        RETURN TRUE;
    END IF;

    -- Dedicated evidence or task folder: MATHERRAM/Evidencias/<Año>/<Mes>/<Recepcion> OR MATHERRAM/Tareas/<Año>/<Mes>/<Tarea> (5 segments)
    IF (v_section = 'evidencias' OR v_section = 'tareas') AND v_len = 5 THEN
        IF v_clean_source IS NOT NULL THEN
            RETURN (
                v_leaf = v_clean_source
                OR v_leaf LIKE ('%_' || v_clean_source)
            );
        END IF;
        RETURN TRUE;
    END IF;

    RETURN FALSE;
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_is_drive_folder_referenced_in_db(
    p_org_id TEXT,
    p_drive_folder_id TEXT DEFAULT NULL,
    p_folder_path TEXT DEFAULT NULL
)
RETURNS BOOLEAN
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_folder_id TEXT := NULLIF(TRIM(COALESCE(p_drive_folder_id, '')), '');
    v_path TEXT := NULLIF(TRIM(BOTH '/' FROM TRIM(COALESCE(p_folder_path, ''))), '');
    v_path_prefix TEXT;
BEGIN
    IF v_path IS NOT NULL THEN
        v_path_prefix := v_path || '/%';
    END IF;

    IF v_folder_id IS NOT NULL THEN
        IF EXISTS (
            SELECT 1 FROM public.drive_files df
            WHERE df.drive_folder_id = v_folder_id
        ) THEN
            RETURN TRUE;
        END IF;

        IF v_org_id IS NOT NULL AND EXISTS (
            SELECT 1 FROM public.drive_folders_cache fc
            WHERE fc.drive_folder_id = v_folder_id
              AND fc.organization_id IS DISTINCT FROM v_org_id
        ) THEN
            RETURN TRUE;
        END IF;

        IF v_org_id IS NOT NULL AND EXISTS (
            SELECT 1 FROM public.drive_folder_deletion_queue fq
            WHERE fq.drive_folder_id = v_folder_id
              AND fq.organization_id IS DISTINCT FROM v_org_id
              AND fq.status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
        ) THEN
            RETURN TRUE;
        END IF;
    END IF;

    IF v_path IS NOT NULL THEN
        IF EXISTS (
            SELECT 1 FROM public.drive_files df
            WHERE df.folder_path = v_path
               OR df.folder_path LIKE v_path_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.invoices i
            WHERE v_path LIKE ('%_' || i.id)
               OR v_path LIKE ('%_' || i.id || '/%')
               OR v_path LIKE ('%/' || i.id)
               OR v_path LIKE ('%/' || i.id || '/%')
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.tasks t
            WHERE v_path LIKE ('%_' || t.id)
               OR v_path LIKE ('%_' || t.id || '/%')
               OR v_path LIKE ('%/' || t.id)
               OR v_path LIKE ('%/' || t.id || '/%')
        ) THEN
            RETURN TRUE;
        END IF;
    END IF;

    RETURN FALSE;
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_collect_task_candidate_folders(
    p_org_id TEXT,
    p_folder_rows JSONB
)
RETURNS JSONB
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_item JSONB;
    v_path TEXT;
    v_parts TEXT[];
    v_i INT;
    v_subpath TEXT;
    v_cache_row RECORD;
    v_seen_paths TEXT[] := ARRAY[]::TEXT[];
    v_result JSONB := '[]'::jsonb;
BEGIN
    FOR v_item IN SELECT * FROM jsonb_array_elements(COALESCE(p_folder_rows, '[]'::jsonb))
    LOOP
        v_path := NULLIF(TRIM(BOTH '/' FROM TRIM(COALESCE(v_item->>'folder_path', ''))), '');
        IF v_path IS NULL THEN
            CONTINUE;
        END IF;
        v_parts := string_to_array(v_path, '/');
        IF v_parts IS NULL OR array_length(v_parts, 1) IS NULL THEN
            CONTINUE;
        END IF;

        -- Expand from leaf down to depth >= 2 (stopping before Tareas / Evidencias / MATHERRAM)
        FOR v_i IN REVERSE array_length(v_parts, 1) .. 3
        LOOP
            v_subpath := array_to_string(v_parts[1:v_i], '/');
            IF (v_subpath = ANY(v_seen_paths)) OR public.fn_is_protected_matherram_folder_path(v_subpath) THEN
                CONTINUE;
            END IF;
            v_seen_paths := array_append(v_seen_paths, v_subpath);

            SELECT fc.drive_folder_id, fc.parent_drive_id, fc.folder_name
            INTO v_cache_row
            FROM public.drive_folders_cache fc
            WHERE fc.organization_id = p_org_id
              AND fc.folder_path = v_subpath
            LIMIT 1;

            IF FOUND AND COALESCE(TRIM(v_cache_row.drive_folder_id), '') <> '' THEN
                v_result := v_result || jsonb_build_array(
                    jsonb_build_object(
                        'drive_folder_id', v_cache_row.drive_folder_id,
                        'folder_path', v_subpath,
                        'folder_name', v_cache_row.folder_name,
                        'parent_drive_id', v_cache_row.parent_drive_id,
                        'depth', v_i - 1
                    )
                );
            ELSIF v_i = array_length(v_parts, 1) AND NULLIF(TRIM(COALESCE(v_item->>'drive_folder_id', '')), '') IS NOT NULL THEN
                v_result := v_result || jsonb_build_array(
                    jsonb_build_object(
                        'drive_folder_id', TRIM(v_item->>'drive_folder_id'),
                        'folder_path', v_subpath,
                        'folder_name', v_parts[v_i],
                        'parent_drive_id', NULL,
                        'depth', v_i - 1
                    )
                );
            END IF;
        END LOOP;
    END LOOP;

    RETURN COALESCE((
        SELECT jsonb_agg(elem ORDER BY (elem->>'depth')::int DESC, LENGTH(elem->>'folder_path') DESC)
        FROM jsonb_array_elements(v_result) AS elem
    ), '[]'::jsonb);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_recover_drive_folder_ownership(
    p_org_id TEXT,
    p_candidates JSONB DEFAULT '[]'::jsonb,
    p_actor_uid UUID DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_clean_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_cand JSONB;
    v_folder_id TEXT;
    v_folder_path TEXT;
    v_folder_name TEXT;
    v_friendly_name TEXT;
    v_parent_id TEXT;
    v_depth INT;
    v_is_shared BOOLEAN;
    v_app_tag TEXT;
    v_app_org_id TEXT;
    v_tree_verified BOOLEAN;
    v_inferred_invoice_id TEXT;
    v_inferred_task_id TEXT;
    v_inferred_source_id TEXT;
    v_foreign_cache BOOLEAN;
    v_foreign_file BOOLEAN;
    v_foreign_queue BOOLEAN;
    v_foreign_invoice BOOLEAN;
    v_foreign_task BOOLEAN;
    v_recovery_source TEXT;
    v_needs_patch BOOLEAN;
    v_recovered_ids TEXT[] := ARRAY[]::TEXT[];
    v_recovered_items JSONB := '[]'::jsonb;
    v_unverified_items JSONB := '[]'::jsonb;
    v_newly_linked_count INT := 0;
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_recover_drive_folder_ownership solo puede invocarse desde el servidor (service_role).';
    END IF;

    IF v_clean_org_id IS NULL THEN
        RAISE EXCEPTION 'Se requiere p_org_id para recuperar pertenencia de carpetas.';
    END IF;

    IF p_actor_uid IS NOT NULL THEN
        SELECT * INTO v_actor
        FROM public.users
        WHERE id = p_actor_uid
          AND active = TRUE
          AND status = 'ACTIVE'
          AND role IN ('ADMIN', 'SUPERVISOR');
        IF NOT FOUND OR v_actor.organization_id IS DISTINCT FROM v_clean_org_id THEN
            RAISE EXCEPTION 'Acceso denegado: usuario no autorizado para verificar carpetas de esta organización.';
        END IF;
    END IF;

    FOR v_cand IN
        SELECT c
        FROM jsonb_array_elements(COALESCE(p_candidates, '[]'::jsonb)) AS c
        ORDER BY COALESCE((c->>'depth')::int, 0) DESC, LENGTH(COALESCE(c->>'folder_path', '')) DESC
    LOOP
        v_folder_id := NULLIF(TRIM(COALESCE(v_cand->>'drive_folder_id', '')), '');
        v_folder_path := NULLIF(TRIM(BOTH '/' FROM TRIM(COALESCE(v_cand->>'folder_path', ''))), '');
        v_folder_name := COALESCE(NULLIF(TRIM(COALESCE(v_cand->>'folder_name', v_cand->>'name', '')), ''), '');
        v_parent_id := NULLIF(TRIM(COALESCE(v_cand->>'parent_drive_id', '')), '');
        v_depth := COALESCE((v_cand->>'depth')::int, GREATEST(0, COALESCE(array_length(string_to_array(COALESCE(v_folder_path, ''), '/'), 1), 1) - 1));

        IF v_folder_id IS NULL OR v_folder_path IS NULL THEN
            CONTINUE;
        END IF;

        IF public.fn_is_protected_matherram_folder_path(v_folder_path) OR v_depth < 2 THEN
            CONTINUE;
        END IF;

        v_friendly_name := public.fn_format_friendly_matherram_folder_name(v_folder_name, v_folder_path);
        IF v_folder_name = '' THEN
            v_folder_name := v_friendly_name;
        END IF;

        v_is_shared := COALESCE((v_cand->>'shared')::boolean, FALSE)
            OR NOT COALESCE((v_cand->>'owned_by_me')::boolean, TRUE);
        IF v_is_shared THEN
            v_unverified_items := v_unverified_items || jsonb_build_array(
                jsonb_build_object(
                    'drive_folder_id', v_folder_id,
                    'folder_path', v_folder_path,
                    'folder_name', v_friendly_name,
                    'reason', 'Carpeta compartida o sin propiedad exclusiva'
                )
            );
            CONTINUE;
        END IF;

        v_app_tag := NULLIF(TRIM(COALESCE(v_cand->'app_properties'->>'app', '')), '');
        v_app_org_id := NULLIF(TRIM(COALESCE(v_cand->'app_properties'->>'organization_id', '')), '');
        v_tree_verified := COALESCE((v_cand->>'matherram_folder_verified')::boolean, FALSE)
            OR v_folder_path LIKE 'MATHERRAM/Facturas/%'
            OR v_folder_path LIKE 'MATHERRAM/Evidencias/%'
            OR v_folder_path LIKE 'MATHERRAM/Tareas/%';

        v_inferred_source_id := NULLIF(TRIM(COALESCE(v_cand->>'source_invoice_id', v_cand->>'source_task_id', '')), '');
        v_inferred_invoice_id := COALESCE(
            CASE WHEN v_inferred_source_id LIKE 'inv_%' THEN v_inferred_source_id ELSE NULL END,
            public.fn_extract_matherram_invoice_id_from_text(v_folder_path)
        );
        v_inferred_task_id := COALESCE(
            CASE WHEN v_inferred_source_id LIKE 'tsk_%' THEN v_inferred_source_id ELSE NULL END,
            public.fn_extract_matherram_task_id_from_text(v_folder_path)
        );

        IF (v_app_tag IS NOT NULL AND v_app_tag <> 'MATHERRAM')
           OR (v_app_org_id IS NOT NULL AND v_app_org_id IS DISTINCT FROM v_clean_org_id) THEN
            v_unverified_items := v_unverified_items || jsonb_build_array(
                jsonb_build_object(
                    'drive_folder_id', v_folder_id,
                    'folder_path', v_folder_path,
                    'folder_name', v_friendly_name,
                    'reason', 'Pertenece a otra organización'
                )
            );
            CONTINUE;
        END IF;

        SELECT EXISTS (
            SELECT 1 FROM public.drive_folders_cache fc
            WHERE (fc.drive_folder_id = v_folder_id OR fc.folder_path = v_folder_path)
              AND fc.organization_id IS DISTINCT FROM v_clean_org_id
        ) INTO v_foreign_cache;

        SELECT EXISTS (
            SELECT 1 FROM public.drive_files df
            WHERE (df.drive_folder_id = v_folder_id OR df.folder_path = v_folder_path)
              AND df.organization_id IS DISTINCT FROM v_clean_org_id
        ) INTO v_foreign_file;

        SELECT EXISTS (
            SELECT 1 FROM public.drive_folder_deletion_queue fq
            WHERE fq.drive_folder_id = v_folder_id
              AND fq.organization_id IS DISTINCT FROM v_clean_org_id
        ) INTO v_foreign_queue;

        SELECT (
            v_inferred_invoice_id IS NOT NULL AND EXISTS (
                SELECT 1 FROM public.invoices i
                WHERE i.id = v_inferred_invoice_id
                  AND i.organization_id IS DISTINCT FROM v_clean_org_id
            )
        ) INTO v_foreign_invoice;

        SELECT (
            v_inferred_task_id IS NOT NULL AND EXISTS (
                SELECT 1 FROM public.tasks t
                WHERE t.id = v_inferred_task_id
                  AND t.organization_id IS DISTINCT FROM v_clean_org_id
            )
        ) INTO v_foreign_task;

        IF v_foreign_cache OR v_foreign_file OR v_foreign_queue OR v_foreign_invoice OR v_foreign_task THEN
            v_unverified_items := v_unverified_items || jsonb_build_array(
                jsonb_build_object(
                    'drive_folder_id', v_folder_id,
                    'folder_path', v_folder_path,
                    'folder_name', v_friendly_name,
                    'reason', 'Pertenece a otra organización'
                )
            );
            CONTINUE;
        END IF;

        v_recovery_source := NULL;

        IF v_app_tag = 'MATHERRAM' AND v_app_org_id = v_clean_org_id THEN
            v_recovery_source := 'drive_app_properties';
        ELSIF v_tree_verified AND EXISTS (
            SELECT 1 FROM public.drive_folders_cache fc
            WHERE fc.organization_id = v_clean_org_id
              AND (fc.drive_folder_id = v_folder_id OR fc.folder_path = v_folder_path)
        ) THEN
            v_recovery_source := 'drive_folders_cache';
        ELSIF v_tree_verified AND EXISTS (
            SELECT 1 FROM public.drive_files df
            WHERE df.organization_id = v_clean_org_id
              AND (
                  df.drive_folder_id = v_folder_id
                  OR df.folder_path = v_folder_path
                  OR (v_inferred_task_id IS NOT NULL AND df.task_id = v_inferred_task_id)
              )
        ) THEN
            v_recovery_source := 'drive_files';
        ELSIF v_tree_verified AND EXISTS (
            SELECT 1
            FROM public.drive_folder_deletion_queue fq
            LEFT JOIN public.users u ON u.id = fq.requested_by_uid
            WHERE fq.organization_id = v_clean_org_id
              AND fq.drive_folder_id = v_folder_id
              AND (
                  NULLIF(TRIM(COALESCE(fq.source_invoice_id, '')), '') IS NOT NULL
                  OR u.organization_id = v_clean_org_id
              )
        ) THEN
            v_recovery_source := 'drive_folder_deletion_queue';
        ELSIF v_tree_verified AND (v_inferred_invoice_id IS NOT NULL OR v_inferred_source_id IS NOT NULL) AND (
            EXISTS (
                SELECT 1 FROM public.invoices i
                WHERE i.id = COALESCE(v_inferred_invoice_id, v_inferred_source_id)
                  AND i.organization_id = v_clean_org_id
            )
            OR EXISTS (
                SELECT 1 FROM public.drive_deletion_queue dq
                WHERE dq.organization_id = v_clean_org_id
                  AND dq.source_invoice_id = COALESCE(v_inferred_invoice_id, v_inferred_source_id)
            )
            OR EXISTS (
                SELECT 1 FROM public.drive_folder_deletion_queue fq
                WHERE fq.organization_id = v_clean_org_id
                  AND fq.source_invoice_id = COALESCE(v_inferred_invoice_id, v_inferred_source_id)
            )
            OR EXISTS (
                SELECT 1 FROM public.audit_logs al
                WHERE al.organization_id = v_clean_org_id
                  AND (
                      al.target_id = COALESCE(v_inferred_invoice_id, v_inferred_source_id)
                      OR al.target_id = v_folder_id
                      OR al.metadata::text LIKE ('%' || COALESCE(v_inferred_invoice_id, v_inferred_source_id) || '%')
                      OR al.metadata::text LIKE ('%' || v_folder_id || '%')
                  )
            )
            OR EXISTS (
                SELECT 1 FROM public.deleted_entity_tombstones det
                WHERE det.organization_id = v_clean_org_id
                  AND det.entity_id = COALESCE(v_inferred_invoice_id, v_inferred_source_id)
            )
        ) THEN
            v_recovery_source := 'historical_invoice_reference';
        ELSIF v_tree_verified AND v_inferred_task_id IS NOT NULL AND (
            EXISTS (
                SELECT 1 FROM public.tasks t
                WHERE t.id = v_inferred_task_id
                  AND t.organization_id = v_clean_org_id
            )
            OR EXISTS (
                SELECT 1 FROM public.task_evidences te
                WHERE te.task_id = v_inferred_task_id
                  AND te.organization_id = v_clean_org_id
            )
            OR EXISTS (
                SELECT 1 FROM public.audit_logs al
                WHERE al.organization_id = v_clean_org_id
                  AND (al.target_id = v_inferred_task_id OR al.metadata::text LIKE ('%' || v_inferred_task_id || '%'))
            )
            OR EXISTS (
                SELECT 1 FROM public.deleted_entity_tombstones det
                WHERE det.organization_id = v_clean_org_id
                  AND det.entity_type = 'TASK'
                  AND det.entity_id = v_inferred_task_id
            )
        ) THEN
            v_recovery_source := 'historical_task_reference';
        ELSIF v_tree_verified AND EXISTS (
            SELECT 1 FROM public.audit_logs al
            WHERE al.organization_id = v_clean_org_id
              AND (
                  al.target_id = v_folder_id
                  OR al.metadata::text LIKE ('%' || v_folder_id || '%')
              )
        ) THEN
            v_recovery_source := 'audit_logs';
        END IF;

        IF v_recovery_source IS NULL THEN
            v_unverified_items := v_unverified_items || jsonb_build_array(
                jsonb_build_object(
                    'drive_folder_id', v_folder_id,
                    'folder_path', v_folder_path,
                    'folder_name', v_friendly_name,
                    'reason', 'No se pudo comprobar que esta carpeta pertenece a MATHERRAM'
                )
            );
            CONTINUE;
        END IF;

        INSERT INTO public.drive_folders_cache (
            folder_path, drive_folder_id, parent_drive_id, folder_name,
            organization_id, created_at, updated_at, last_write_at
        ) VALUES (
            v_folder_path,
            v_folder_id,
            v_parent_id,
            v_folder_name,
            v_clean_org_id,
            NOW(),
            NOW(),
            NOW() - INTERVAL '1 hour'
        )
        ON CONFLICT (folder_path) DO UPDATE
        SET drive_folder_id = EXCLUDED.drive_folder_id,
            parent_drive_id = COALESCE(EXCLUDED.parent_drive_id, public.drive_folders_cache.parent_drive_id),
            folder_name = COALESCE(NULLIF(EXCLUDED.folder_name, ''), public.drive_folders_cache.folder_name),
            updated_at = NOW()
        WHERE public.drive_folders_cache.organization_id = v_clean_org_id;

        v_needs_patch := NOT (v_app_tag = 'MATHERRAM' AND v_app_org_id = v_clean_org_id);
        IF v_recovery_source NOT IN ('drive_app_properties', 'drive_folders_cache') OR v_needs_patch THEN
            v_newly_linked_count := v_newly_linked_count + 1;
        END IF;

        v_recovered_ids := array_append(v_recovered_ids, v_folder_id);
        v_recovered_items := v_recovered_items || jsonb_build_array(
            jsonb_build_object(
                'drive_folder_id', v_folder_id,
                'folder_path', v_folder_path,
                'folder_name', v_friendly_name,
                'recovery_source', v_recovery_source,
                'needs_drive_patch', v_needs_patch
            )
        );
    END LOOP;

    IF v_newly_linked_count > 0 AND p_actor_uid IS NOT NULL AND v_actor.id IS NOT NULL THEN
        INSERT INTO public.audit_logs (
            id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
            reason, metadata, summary, organization_id, created_at
        ) VALUES (
            'aud_' || replace(gen_random_uuid()::text, '-', ''),
            'DRIVE_FOLDER_OWNERSHIP_RECOVERED',
            v_actor.id,
            v_actor.display_name,
            v_actor.role,
            'drive_folders_cache',
            'drive_folders',
            'Recuperación de vinculación de carpetas antiguas de MATHERRAM con registros confiables',
            jsonb_build_object(
                'recovered_count', COALESCE(array_length(v_recovered_ids, 1), 0),
                'newly_linked_count', v_newly_linked_count,
                'recovered_items', v_recovered_items
            ),
            'Se recuperó la vinculación de ' || COALESCE(array_length(v_recovered_ids, 1), 0) ||
                ' carpeta(s) de MATHERRAM mediante historial confiable.',
            v_clean_org_id,
            NOW()
        );
    END IF;

    RETURN jsonb_build_object(
        'recovered_count', COALESCE(array_length(v_recovered_ids, 1), 0),
        'newly_linked_count', v_newly_linked_count,
        'recovered_folder_ids', to_jsonb(COALESCE(v_recovered_ids, ARRAY[]::TEXT[])),
        'recovered_items', v_recovered_items,
        'unverified_items', v_unverified_items
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_has_active_or_recent_folder_write(
    p_org_id TEXT,
    p_drive_folder_id TEXT,
    p_folder_path TEXT,
    p_source_invoice_id TEXT DEFAULT NULL,
    p_quiet_window_seconds INT DEFAULT 120,
    p_self_cleanup_invoice_id TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_folder_id TEXT := NULLIF(TRIM(COALESCE(p_drive_folder_id, '')), '');
    v_path TEXT := NULLIF(TRIM(BOTH '/' FROM TRIM(COALESCE(p_folder_path, ''))), '');
    v_invoice_id TEXT := NULLIF(TRIM(COALESCE(p_source_invoice_id, '')), '');
    v_self_invoice_id TEXT := NULLIF(TRIM(COALESCE(p_self_cleanup_invoice_id, '')), '');
    v_effective_self_id TEXT := NULL;
    v_quiet_sec INT := LEAST(GREATEST(COALESCE(p_quiet_window_seconds, 120), 10), 3600);
    v_is_self_leaf_cleanup BOOLEAN := FALSE;
    v_has_active_lease BOOLEAN := FALSE;
    v_has_recent_write BOOLEAN := FALSE;
    v_has_foreign_recent_lease BOOLEAN := FALSE;
BEGIN
    IF v_org_id IS NULL THEN
        RETURN jsonb_build_object(
            'blocked', TRUE,
            'has_active_lease', FALSE,
            'has_recent_write', FALSE,
            'is_self_leaf_cleanup', FALSE,
            'reason', 'Falta identificar la organización para validar la carpeta.'
        );
    END IF;

    -- 1. Live unexpired write lease ALWAYS blocks deletion
    SELECT EXISTS (
        SELECT 1
        FROM public.drive_folder_write_leases wl
        WHERE wl.organization_id = v_org_id
          AND wl.released_at IS NULL
          AND wl.expires_at > NOW()
          AND (
              (v_folder_id IS NOT NULL AND wl.drive_folder_id = v_folder_id)
              OR (v_invoice_id IS NOT NULL AND wl.invoice_id = v_invoice_id)
              OR (
                  v_path IS NOT NULL AND (
                      wl.folder_path = v_path
                      OR wl.folder_path LIKE (v_path || '/%')
                      OR v_path LIKE (wl.folder_path || '/%')
                  )
              )
          )
    ) INTO v_has_active_lease;

    IF v_has_active_lease THEN
        RETURN jsonb_build_object(
            'blocked', TRUE,
            'has_active_lease', TRUE,
            'has_recent_write', TRUE,
            'is_self_leaf_cleanup', FALSE,
            'reason', 'Hay una subida en curso en esta carpeta.'
        );
    END IF;

    -- Allow dedicated-leaf self-cleanup during immediate delete OR queued retry once its owning invoice/task is already gone
    IF v_self_invoice_id IS NOT NULL AND v_invoice_id IS NOT DISTINCT FROM v_self_invoice_id THEN
        v_effective_self_id := v_self_invoice_id;
    ELSIF v_invoice_id IS NOT NULL
          AND NOT EXISTS (SELECT 1 FROM public.invoices i WHERE i.id = v_invoice_id AND i.organization_id = v_org_id)
          AND NOT EXISTS (SELECT 1 FROM public.tasks t WHERE t.id = v_invoice_id AND t.organization_id = v_org_id) THEN
        v_effective_self_id := v_invoice_id;
    END IF;

    v_is_self_leaf_cleanup := (
        v_effective_self_id IS NOT NULL
        AND v_path IS NOT NULL
        AND public.fn_is_dedicated_leaf_folder_path(v_path, v_effective_self_id)
    );

    IF v_is_self_leaf_cleanup THEN
        SELECT EXISTS (
            SELECT 1
            FROM public.drive_folder_write_leases wl
            WHERE wl.organization_id = v_org_id
              AND wl.released_at IS NOT NULL
              AND wl.released_at > NOW() - make_interval(secs => v_quiet_sec)
              AND (wl.invoice_id IS NULL OR wl.invoice_id IS DISTINCT FROM v_effective_self_id)
              AND (
                  (v_folder_id IS NOT NULL AND wl.drive_folder_id = v_folder_id)
                  OR (v_path IS NOT NULL AND (wl.folder_path = v_path OR wl.folder_path LIKE (v_path || '/%')))
              )
        ) INTO v_has_foreign_recent_lease;

        IF v_has_foreign_recent_lease THEN
            RETURN jsonb_build_object(
                'blocked', TRUE,
                'has_active_lease', FALSE,
                'has_recent_write', TRUE,
                'is_self_leaf_cleanup', TRUE,
                'reason', 'Otro movimiento reciente usó esta carpeta; conservada para revisión.'
            );
        END IF;

        RETURN jsonb_build_object(
            'blocked', FALSE,
            'has_active_lease', FALSE,
            'has_recent_write', FALSE,
            'is_self_leaf_cleanup', TRUE,
            'reason', NULL
        );
    END IF;

    SELECT EXISTS (
        SELECT 1
        FROM public.drive_folders_cache fc
        WHERE fc.organization_id = v_org_id
          AND fc.last_write_at > NOW() - make_interval(secs => v_quiet_sec)
          AND (
              (v_folder_id IS NOT NULL AND fc.drive_folder_id = v_folder_id)
              OR (
                  v_path IS NOT NULL AND (
                      fc.folder_path = v_path
                      OR fc.folder_path LIKE (v_path || '/%')
                  )
              )
          )
    ) OR EXISTS (
        SELECT 1
        FROM public.drive_folder_write_leases wl
        WHERE wl.organization_id = v_org_id
          AND wl.released_at IS NOT NULL
          AND wl.released_at > NOW() - make_interval(secs => v_quiet_sec)
          AND (
              (v_folder_id IS NOT NULL AND wl.drive_folder_id = v_folder_id)
              OR (v_invoice_id IS NOT NULL AND wl.invoice_id = v_invoice_id)
              OR (
                  v_path IS NOT NULL AND (
                      wl.folder_path = v_path
                      OR wl.folder_path LIKE (v_path || '/%')
                  )
              )
          )
    ) INTO v_has_recent_write;

    IF v_has_recent_write THEN
        RETURN jsonb_build_object(
            'blocked', TRUE,
            'has_active_lease', FALSE,
            'has_recent_write', TRUE,
            'is_self_leaf_cleanup', FALSE,
            'reason', 'Tuvo cambios recientes; conservada para revisión.'
        );
    END IF;

    RETURN jsonb_build_object(
        'blocked', FALSE,
        'has_active_lease', FALSE,
        'has_recent_write', FALSE,
        'is_self_leaf_cleanup', FALSE,
        'reason', NULL
    );
END;
$$;

-- ============================================================================
-- 5. ADMIN DELETE ANNOUNCEMENTS, ADMIN DELETE TASKS & TOMBSTONE-SAFE SYNC RPCs
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_delete_announcement(
    p_announcement_id TEXT,
    p_reason TEXT DEFAULT 'Eliminación administrativa de comunicado'
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_ann public.announcements%ROWTYPE;
    v_clean_id TEXT := NULLIF(TRIM(COALESCE(p_announcement_id, '')), '');
    v_clean_reason TEXT := COALESCE(NULLIF(TRIM(COALESCE(p_reason, '')), ''), 'Eliminación administrativa de comunicado');
    v_audit_id TEXT := 'aud_' || REPLACE(gen_random_uuid()::TEXT, '-', '');
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid()
      AND active = TRUE
      AND status = 'ACTIVE';
    IF NOT FOUND OR v_actor.role <> 'ADMIN' THEN
        RAISE EXCEPTION 'Solo un Administrador activo puede eliminar comunicados.';
    END IF;

    IF v_clean_id IS NULL THEN
        RAISE EXCEPTION 'Se requiere el identificador del comunicado.';
    END IF;

    SELECT * INTO v_ann
    FROM public.announcements
    WHERE id = v_clean_id
      AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN
        IF public.fn_is_entity_tombstoned(v_actor.organization_id, 'ANNOUNCEMENT', v_clean_id) THEN
            RETURN jsonb_build_object(
                'announcement_id', v_clean_id,
                'deleted', TRUE,
                'idempotent_replay', TRUE
            );
        END IF;
        RAISE EXCEPTION 'Comunicado no encontrado.';
    END IF;

    INSERT INTO public.deleted_entity_tombstones (
        id, organization_id, entity_type, entity_id, deleted_by_uid, deleted_at, reason
    ) VALUES (
        'tmb_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        v_actor.organization_id,
        'ANNOUNCEMENT',
        v_ann.id,
        v_actor.id,
        NOW(),
        LEFT(v_clean_reason, 300)
    )
    ON CONFLICT (organization_id, entity_type, entity_id)
    DO UPDATE SET deleted_at = NOW(), deleted_by_uid = EXCLUDED.deleted_by_uid, reason = EXCLUDED.reason;

    DELETE FROM public.notifications
    WHERE organization_id = v_actor.organization_id
      AND reference_collection = 'announcements'
      AND reference_id = v_ann.id;

    DELETE FROM public.announcement_reads
    WHERE announcement_id = v_ann.id
      AND organization_id = v_actor.organization_id;

    DELETE FROM public.announcement_targets
    WHERE announcement_id = v_ann.id
      AND organization_id = v_actor.organization_id;

    DELETE FROM public.announcements
    WHERE id = v_ann.id
      AND organization_id = v_actor.organization_id;

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, metadata, summary, organization_id, created_at
    ) VALUES (
        v_audit_id,
        'ANNOUNCEMENT_DELETED',
        v_actor.id,
        v_actor.display_name,
        v_actor.role,
        'announcements',
        v_ann.id,
        LEFT(v_clean_reason, 300),
        jsonb_build_object('title', v_ann.title, 'priority', v_ann.priority, 'audience_type', v_ann.audience_type),
        'Administrador ' || v_actor.display_name || ' eliminó comunicado: ' || LEFT(v_ann.title, 120),
        v_actor.organization_id,
        NOW()
    );

    RETURN jsonb_build_object(
        'announcement_id', v_ann.id,
        'deleted', TRUE,
        'idempotent_replay', FALSE,
        'audit_id', v_audit_id
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_delete_task(
    p_task_id TEXT,
    p_reason TEXT DEFAULT 'Eliminación administrativa de tarea',
    p_actor_uid UUID DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_task public.tasks%ROWTYPE;
    v_clean_id TEXT := NULLIF(TRIM(COALESCE(p_task_id, '')), '');
    v_clean_reason TEXT := COALESCE(NULLIF(TRIM(COALESCE(p_reason, '')), ''), 'Eliminación administrativa de tarea');
    v_effective_uid UUID;
    v_candidate_row_ids TEXT[] := ARRAY[]::TEXT[];
    v_evidence_hashes TEXT[] := ARRAY[]::TEXT[];
    v_raw_folder_rows JSONB := '[]'::jsonb;
    v_candidate_folders JSONB := '[]'::jsonb;
    v_drive_ids_to_delete TEXT[] := ARRAY[]::TEXT[];
    v_drive_rows_deleted INT := 0;
    v_still_referenced BOOLEAN;
    v_row RECORD;
    v_deleted_at TIMESTAMPTZ := NOW();
    v_audit_id TEXT := 'aud_' || REPLACE(gen_random_uuid()::TEXT, '-', '');
BEGIN
    IF COALESCE(auth.role(), '') = 'service_role' THEN
        v_effective_uid := p_actor_uid;
        IF v_effective_uid IS NULL THEN
            RAISE EXCEPTION 'Se requiere p_actor_uid al invocar fn_delete_task desde el servidor.';
        END IF;
        SELECT * INTO v_actor
        FROM public.users
        WHERE id = v_effective_uid AND active = TRUE AND status = 'ACTIVE' AND role = 'ADMIN';
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Solo un Administrador activo puede eliminar tareas.';
        END IF;
    ELSE
        IF p_actor_uid IS NOT NULL AND p_actor_uid IS DISTINCT FROM auth.uid() THEN
            RAISE EXCEPTION 'Suplantación detectada: actor no coincide con usuario autenticado.';
        END IF;
        SELECT * INTO v_actor
        FROM public.users
        WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE' AND role = 'ADMIN';
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Solo un Administrador activo puede eliminar tareas.';
        END IF;
    END IF;

    IF v_clean_id IS NULL THEN
        RAISE EXCEPTION 'Se requiere el identificador de la tarea.';
    END IF;

    IF LENGTH(v_clean_reason) < 4 THEN
        RAISE EXCEPTION 'Indica un motivo de eliminación de al menos 4 caracteres.';
    END IF;

    SELECT * INTO v_task
    FROM public.tasks
    WHERE id = v_clean_id
      AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN
        IF public.fn_is_entity_tombstoned(v_actor.organization_id, 'TASK', v_clean_id) THEN
            RETURN jsonb_build_object(
                'deleted', TRUE,
                'idempotent_replay', TRUE,
                'task_id', v_clean_id,
                'title', '',
                'drive_rows_deleted', 0,
                'drive_files_queued', 0,
                'drive_file_ids_to_delete', '[]'::jsonb,
                'candidate_folders', '[]'::jsonb
            );
        END IF;
        RAISE EXCEPTION 'Tarea no encontrada.';
    END IF;

    SELECT COALESCE(array_agg(DISTINCT NULLIF(TRIM(te.sha256_hash), '')), ARRAY[]::TEXT[])
    INTO v_evidence_hashes
    FROM public.task_evidences te
    WHERE te.task_id = v_task.id
      AND te.organization_id = v_actor.organization_id
      AND COALESCE(TRIM(te.sha256_hash), '') <> '';

    SELECT COALESCE(array_agg(DISTINCT row_id), ARRAY[]::TEXT[])
    INTO v_candidate_row_ids
    FROM (
        SELECT df.id AS row_id
        FROM public.drive_files df
        WHERE df.organization_id = v_actor.organization_id
          AND (
              df.task_id = v_task.id
              OR df.reception_label LIKE ('%' || v_task.id)
          )
        UNION ALL
        SELECT te.drive_row_id
        FROM public.task_evidences te
        WHERE te.task_id = v_task.id
          AND te.organization_id = v_actor.organization_id
          AND te.drive_row_id IS NOT NULL
        UNION ALL
        SELECT te.drive_file_id
        FROM public.task_evidences te
        WHERE te.task_id = v_task.id
          AND te.organization_id = v_actor.organization_id
          AND te.drive_file_id IS NOT NULL
        UNION ALL
        SELECT substring(te.storage_path FROM '^drive://([^/]+)')
        FROM public.task_evidences te
        WHERE te.task_id = v_task.id
          AND te.organization_id = v_actor.organization_id
          AND te.storage_path LIKE 'drive://%'
    ) q
    WHERE row_id IS NOT NULL AND row_id <> '';

    SELECT COALESCE(jsonb_agg(DISTINCT jsonb_build_object(
        'drive_folder_id', src.drive_folder_id,
        'folder_path', src.folder_path
    )), '[]'::jsonb)
    INTO v_raw_folder_rows
    FROM (
        SELECT df.drive_folder_id, df.folder_path
        FROM public.drive_files df
        WHERE df.organization_id = v_actor.organization_id
          AND df.category <> 'RESPALDO'
          AND (
              df.task_id = v_task.id
              OR (array_length(v_candidate_row_ids, 1) IS NOT NULL
                  AND (df.id = ANY(v_candidate_row_ids) OR df.drive_file_id = ANY(v_candidate_row_ids)))
          )
        UNION ALL
        SELECT fc.drive_folder_id, fc.folder_path
        FROM public.drive_folders_cache fc
        WHERE fc.organization_id = v_actor.organization_id
          AND (
              fc.folder_path LIKE ('%_' || v_task.id)
              OR fc.folder_path LIKE ('%_' || v_task.id || '/%')
              OR fc.folder_path LIKE ('%/' || v_task.id)
              OR fc.folder_path LIKE ('%/' || v_task.id || '/%')
          )
    ) src;

    -- Record deletion tombstone BEFORE cascading deletes so offline retries recognize permanent deletion
    INSERT INTO public.deleted_entity_tombstones (
        id, organization_id, entity_type, entity_id, deleted_by_uid, deleted_at, reason
    ) VALUES (
        'tmb_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        v_actor.organization_id,
        'TASK',
        v_task.id,
        v_actor.id,
        v_deleted_at,
        LEFT(v_clean_reason, 300)
    )
    ON CONFLICT (organization_id, entity_type, entity_id)
    DO UPDATE SET deleted_at = EXCLUDED.deleted_at, deleted_by_uid = EXCLUDED.deleted_by_uid, reason = EXCLUDED.reason;

    DELETE FROM public.notifications
    WHERE organization_id = v_actor.organization_id
      AND (
          (reference_collection IN ('tasks', 'task_assignments') AND reference_id = v_task.id)
          OR reference_id IN (SELECT ta.id FROM public.task_assignments ta WHERE ta.task_id = v_task.id)
      );

    DELETE FROM public.task_events WHERE task_id = v_task.id AND organization_id = v_actor.organization_id;
    DELETE FROM public.task_evidences WHERE task_id = v_task.id AND organization_id = v_actor.organization_id;
    DELETE FROM public.task_assignments WHERE task_id = v_task.id AND organization_id = v_actor.organization_id;
    DELETE FROM public.tasks WHERE id = v_task.id AND organization_id = v_actor.organization_id;

    -- Reference-guarded cleanup of unreferenced Drive evidence files (never deletes files shared with another invoice/task/sha256)
    IF array_length(v_candidate_row_ids, 1) IS NOT NULL THEN
        FOR v_row IN
            SELECT id, drive_file_id, organization_id
            FROM public.drive_files
            WHERE organization_id = v_actor.organization_id
              AND category <> 'RESPALDO'
              AND (id = ANY(v_candidate_row_ids) OR drive_file_id = ANY(v_candidate_row_ids))
            FOR UPDATE
        LOOP
            SELECT public.fn_is_drive_file_referenced(v_row.id, NULL) INTO v_still_referenced;
            IF NOT v_still_referenced THEN
                DELETE FROM public.drive_files
                WHERE id = v_row.id
                  AND organization_id = v_actor.organization_id;
                v_drive_rows_deleted := v_drive_rows_deleted + 1;

                IF COALESCE(TRIM(v_row.drive_file_id), '') <> ''
                   AND NOT public.fn_is_drive_file_referenced(NULL, v_row.drive_file_id)
                   AND NOT public.fn_is_org_drive_file_referenced(v_actor.organization_id, v_row.drive_file_id) THEN
                    INSERT INTO public.drive_deletion_queue (
                        id, drive_file_id, drive_row_id, organization_id,
                        source_invoice_id, source_folio, reason,
                        requested_by_uid, requested_by_name, status, next_retry_at
                    ) VALUES (
                        'ddq_' || replace(gen_random_uuid()::text, '-', ''),
                        v_row.drive_file_id,
                        v_row.id,
                        v_actor.organization_id,
                        v_task.id,
                        LEFT(v_task.title, 80),
                        LEFT(v_clean_reason, 300),
                        v_actor.id,
                        v_actor.display_name,
                        'PENDING',
                        v_deleted_at
                    )
                    ON CONFLICT (organization_id, drive_file_id)
                    WHERE status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
                    DO NOTHING;

                    IF NOT (v_row.drive_file_id = ANY(v_drive_ids_to_delete)) THEN
                        v_drive_ids_to_delete := array_append(v_drive_ids_to_delete, v_row.drive_file_id);
                    END IF;
                END IF;
            END IF;
        END LOOP;
    END IF;

    v_candidate_folders := public.fn_collect_task_candidate_folders(v_actor.organization_id, v_raw_folder_rows);

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, metadata, summary, organization_id, created_at
    ) VALUES (
        v_audit_id,
        'TASK_DELETED',
        v_actor.id,
        v_actor.display_name,
        v_actor.role,
        'tasks',
        v_task.id,
        LEFT(v_clean_reason, 300),
        jsonb_build_object(
            'title', v_task.title,
            'previous_status', v_task.status,
            'drive_rows_deleted', v_drive_rows_deleted,
            'drive_files_queued', COALESCE(array_length(v_drive_ids_to_delete, 1), 0),
            'candidate_folders_count', jsonb_array_length(v_candidate_folders)
        ),
        'Administrador ' || v_actor.display_name || ' eliminó tarea "' || LEFT(v_task.title, 100) ||
            '" (drive_rows_deleted=' || v_drive_rows_deleted ||
            ', drive_files_queued=' || COALESCE(array_length(v_drive_ids_to_delete, 1), 0) || ').',
        v_actor.organization_id,
        v_deleted_at
    );

    RETURN jsonb_build_object(
        'deleted', TRUE,
        'idempotent_replay', FALSE,
        'task_id', v_task.id,
        'title', v_task.title,
        'audit_id', v_audit_id,
        'drive_rows_deleted', v_drive_rows_deleted,
        'drive_files_queued', COALESCE(array_length(v_drive_ids_to_delete, 1), 0),
        'drive_file_ids_to_delete', to_jsonb(COALESCE(v_drive_ids_to_delete, ARRAY[]::TEXT[])),
        'candidate_folders', v_candidate_folders
    );
END;
$$;

-- Upgrade offline-reachable employee RPCs to surface deterministic TOMBSTONE_DELETED errors
CREATE OR REPLACE FUNCTION public.fn_employee_update_task_assignment(
    p_assignment_id TEXT,
    p_target_status TEXT,
    p_comment TEXT DEFAULT NULL,
    p_expected_version INT DEFAULT NULL,
    p_operation_id TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_assignment public.task_assignments%ROWTYPE;
    v_task public.tasks%ROWTYPE;
    v_target TEXT := UPPER(TRIM(COALESCE(p_target_status, '')));
    v_clean_comment TEXT := NULLIF(TRIM(COALESCE(p_comment, '')), '');
    v_ev_count INT := 0;
    v_event_type TEXT;
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Tu cuenta debe estar activa en MATHERRAM.';
    END IF;

    IF v_target NOT IN ('IN_PROGRESS', 'SUBMITTED') THEN
        RAISE EXCEPTION 'El empleado solo puede marcar inicio o enviar a revisión.';
    END IF;

    SELECT * INTO v_assignment
    FROM public.task_assignments
    WHERE id = p_assignment_id AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'TOMBSTONE_DELETED: Esta asignación o su tarea fue eliminada por un administrador.';
    END IF;

    IF v_assignment.assignee_uid <> v_actor.id THEN
        RAISE EXCEPTION 'No tienes permiso para modificar asignaciones de otro empleado.';
    END IF;

    SELECT * INTO v_task
    FROM public.tasks
    WHERE id = v_assignment.task_id AND organization_id = v_actor.organization_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'TOMBSTONE_DELETED: La tarea fue eliminada por un administrador.';
    END IF;
    IF v_task.status = 'CANCELLED' THEN
        RAISE EXCEPTION 'La tarea fue cancelada.';
    END IF;

    IF v_assignment.status IN ('APPROVED', 'CANCELLED') THEN
        RAISE EXCEPTION 'Esta asignación ya no admite cambios (estado actual: %).', v_assignment.status;
    END IF;

    IF p_expected_version IS NOT NULL AND v_assignment.version > p_expected_version THEN
        RAISE EXCEPTION 'CONFLICT: La asignación cambió en el servidor (versión %). Sincroniza antes de continuar.', v_assignment.version;
    END IF;

    IF v_target = 'SUBMITTED' AND v_task.requires_photo_evidence THEN
        SELECT COUNT(*) INTO v_ev_count
        FROM public.task_evidences te
        WHERE te.assignment_id = v_assignment.id
          AND te.organization_id = v_actor.organization_id;
        IF v_ev_count = 0 THEN
            RAISE EXCEPTION 'Esta tarea requiere adjuntar al menos una fotografía de evidencia antes de enviarla a revisión.';
        END IF;
    END IF;

    UPDATE public.task_assignments
    SET status = v_target,
        started_at = CASE WHEN started_at IS NULL AND v_target IN ('IN_PROGRESS', 'SUBMITTED') THEN NOW() ELSE started_at END,
        submitted_at = CASE WHEN v_target = 'SUBMITTED' THEN NOW() ELSE submitted_at END,
        employee_comment = COALESCE(LEFT(v_clean_comment, 1000), employee_comment),
        version = v_assignment.version + 1,
        updated_at = NOW()
    WHERE id = v_assignment.id;

    v_event_type := CASE WHEN v_target = 'IN_PROGRESS' THEN 'ASSIGNMENT_STARTED' ELSE 'ASSIGNMENT_SUBMITTED' END;

    INSERT INTO public.task_events (
        id, task_id, assignment_id, organization_id, event_type,
        actor_uid, actor_name, actor_role, comment, metadata
    )
    VALUES (
        'tev_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        v_task.id, v_assignment.id, v_actor.organization_id, v_event_type,
        v_actor.id, v_actor.display_name, v_actor.role,
        LEFT(COALESCE(v_clean_comment, v_event_type), 500),
        jsonb_build_object('operation_id', p_operation_id, 'evidence_count', v_ev_count)
    );

    RETURN jsonb_build_object(
        'assignment_id', v_assignment.id,
        'status', v_target,
        'version', v_assignment.version + 1
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_attach_task_evidence(
    p_assignment_id TEXT,
    p_drive_row_id TEXT,
    p_drive_file_id TEXT,
    p_storage_path TEXT,
    p_sha256_hash TEXT,
    p_compressed_bytes BIGINT,
    p_mime_type TEXT DEFAULT 'image/jpeg',
    p_caption TEXT DEFAULT NULL,
    p_operation_id TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_assignment public.task_assignments%ROWTYPE;
    v_task public.tasks%ROWTYPE;
    v_existing_id TEXT;
    v_ev_id TEXT;
    v_drive_row public.drive_files%ROWTYPE;
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Usuario inactivo.';
    END IF;

    IF p_operation_id IS NOT NULL AND TRIM(p_operation_id) <> '' THEN
        SELECT id INTO v_existing_id
        FROM public.task_evidences
        WHERE organization_id = v_actor.organization_id
          AND operation_id = TRIM(p_operation_id)
        LIMIT 1;
        IF v_existing_id IS NOT NULL THEN
            RETURN jsonb_build_object('evidence_id', v_existing_id, 'idempotent_replay', TRUE);
        END IF;
    END IF;

    SELECT * INTO v_assignment
    FROM public.task_assignments
    WHERE id = p_assignment_id AND organization_id = v_actor.organization_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'TOMBSTONE_DELETED: Esta asignación o su tarea fue eliminada por un administrador.';
    END IF;

    IF v_actor.role <> 'ADMIN' AND v_assignment.assignee_uid <> v_actor.id THEN
        RAISE EXCEPTION 'No puedes adjuntar evidencias a tareas de otro empleado.';
    END IF;

    SELECT * INTO v_task
    FROM public.tasks
    WHERE id = v_assignment.task_id AND organization_id = v_actor.organization_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'TOMBSTONE_DELETED: La tarea fue eliminada por un administrador.';
    END IF;
    IF v_task.status = 'CANCELLED' THEN
        RAISE EXCEPTION 'La tarea está cancelada.';
    END IF;

    IF p_drive_row_id IS NOT NULL AND TRIM(p_drive_row_id) <> '' THEN
        SELECT * INTO v_drive_row
        FROM public.drive_files
        WHERE id = TRIM(p_drive_row_id) AND organization_id = v_actor.organization_id;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Referencia de archivo en Google Drive inválida para esta organización.';
        END IF;
    END IF;

    v_ev_id := 'tev_img_' || REPLACE(gen_random_uuid()::TEXT, '-', '');

    INSERT INTO public.task_evidences (
        id, task_id, assignment_id, organization_id,
        uploaded_by_uid, uploaded_by_name,
        drive_row_id, drive_file_id, storage_path,
        sha256_hash, compressed_bytes, mime_type, caption, operation_id
    )
    VALUES (
        v_ev_id, v_assignment.task_id, v_assignment.id, v_actor.organization_id,
        v_actor.id, v_actor.display_name,
        NULLIF(TRIM(COALESCE(p_drive_row_id, '')), ''),
        NULLIF(TRIM(COALESCE(p_drive_file_id, '')), ''),
        p_storage_path,
        LOWER(TRIM(COALESCE(p_sha256_hash, ''))),
        GREATEST(0, COALESCE(p_compressed_bytes, 0)),
        COALESCE(NULLIF(TRIM(COALESCE(p_mime_type, '')), ''), 'image/jpeg'),
        NULLIF(TRIM(COALESCE(p_caption, '')), ''),
        NULLIF(TRIM(COALESCE(p_operation_id, '')), '')
    );

    INSERT INTO public.task_events (
        id, task_id, assignment_id, organization_id, event_type,
        actor_uid, actor_name, actor_role, comment, metadata
    )
    VALUES (
        'tev_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        v_assignment.task_id, v_assignment.id, v_actor.organization_id, 'EVIDENCE_ATTACHED',
        v_actor.id, v_actor.display_name, v_actor.role,
        COALESCE(NULLIF(TRIM(COALESCE(p_caption, '')), ''), 'Evidencia fotográfica adjunta'),
        jsonb_build_object('evidence_id', v_ev_id, 'bytes', COALESCE(p_compressed_bytes, 0))
    );

    RETURN jsonb_build_object('evidence_id', v_ev_id, 'idempotent_replay', FALSE);
END;
$$;

-- Separate Announcement Read vs Read-Confirmation cleanly in both mark_read & inbox badges
CREATE OR REPLACE FUNCTION public.fn_mark_announcement_read(
    p_announcement_id TEXT,
    p_confirm BOOLEAN DEFAULT FALSE
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_ann public.announcements%ROWTYPE;
    v_read_row public.announcement_reads%ROWTYPE;
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Usuario inactivo.';
    END IF;

    SELECT * INTO v_ann
    FROM public.announcements
    WHERE id = p_announcement_id AND organization_id = v_actor.organization_id;
    IF NOT FOUND THEN
        IF public.fn_is_entity_tombstoned(v_actor.organization_id, 'ANNOUNCEMENT', p_announcement_id) THEN
            RAISE EXCEPTION 'TOMBSTONE_DELETED: Este comunicado fue eliminado por un administrador.';
        END IF;
        RAISE EXCEPTION 'TOMBSTONE_DELETED: Comunicado no encontrado o eliminado.';
    END IF;

    IF NOT v_ann.is_active THEN
        RAISE EXCEPTION 'TOMBSTONE_DELETED: Este comunicado ya no está activo.';
    END IF;

    IF v_ann.audience_type = 'SELECTED' AND v_actor.role <> 'ADMIN' THEN
        IF NOT EXISTS (
            SELECT 1 FROM public.announcement_targets t
            WHERE t.announcement_id = v_ann.id AND t.user_id = v_actor.id
        ) THEN
            RAISE EXCEPTION 'Este comunicado no está dirigido a tu usuario.';
        END IF;
    END IF;

    INSERT INTO public.announcement_reads (
        id, announcement_id, user_id, user_name, organization_id, read_at, confirmed_at
    )
    VALUES (
        'anr_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        v_ann.id,
        v_actor.id,
        v_actor.display_name,
        v_actor.organization_id,
        NOW(),
        CASE WHEN COALESCE(p_confirm, FALSE) OR NOT v_ann.requires_read_confirmation THEN NOW() ELSE NULL END
    )
    ON CONFLICT (announcement_id, user_id) DO UPDATE
    SET read_at = LEAST(public.announcement_reads.read_at, NOW()),
        confirmed_at = COALESCE(
            public.announcement_reads.confirmed_at,
            CASE WHEN COALESCE(p_confirm, FALSE) OR NOT v_ann.requires_read_confirmation THEN NOW() ELSE NULL END
        ),
        user_name = EXCLUDED.user_name
    RETURNING * INTO v_read_row;

    RETURN jsonb_build_object(
        'announcement_id', v_ann.id,
        'read', TRUE,
        'confirmed', (v_read_row.confirmed_at IS NOT NULL)
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_get_internal_inbox_badges()
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_pending_tasks INT := 0;
    v_review_tasks INT := 0;
    v_unread_announcements INT := 0;
    v_pending_confirm_announcements INT := 0;
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN
        RETURN jsonb_build_object(
            'pending_tasks', 0,
            'review_tasks', 0,
            'unread_announcements', 0,
            'pending_confirm_announcements', 0
        );
    END IF;

    SELECT COUNT(*)
    INTO v_pending_tasks
    FROM public.task_assignments ta
    JOIN public.tasks t ON t.id = ta.task_id
    WHERE ta.organization_id = v_actor.organization_id
      AND ta.assignee_uid = v_actor.id
      AND t.status = 'ACTIVE'
      AND ta.status IN ('PENDING', 'IN_PROGRESS', 'CORRECTION_REQUESTED');

    IF v_actor.role = 'ADMIN' THEN
        SELECT COUNT(*)
        INTO v_review_tasks
        FROM public.task_assignments ta
        JOIN public.tasks t ON t.id = ta.task_id
        WHERE ta.organization_id = v_actor.organization_id
          AND t.status = 'ACTIVE'
          AND ta.status = 'SUBMITTED';
    END IF;

    -- Strictly unread: not yet opened (read_at IS NULL)
    SELECT COUNT(*)
    INTO v_unread_announcements
    FROM public.announcements a
    WHERE a.organization_id = v_actor.organization_id
      AND a.is_active = TRUE
      AND (
          a.audience_type = 'ALL'
          OR EXISTS (
              SELECT 1 FROM public.announcement_targets t
              WHERE t.announcement_id = a.id AND t.user_id = v_actor.id
          )
      )
      AND NOT EXISTS (
          SELECT 1 FROM public.announcement_reads ar
          WHERE ar.announcement_id = a.id
            AND ar.user_id = v_actor.id
            AND ar.read_at IS NOT NULL
      );

    -- Read-confirmation pending: mandatory confirmation not yet tapped
    SELECT COUNT(*)
    INTO v_pending_confirm_announcements
    FROM public.announcements a
    WHERE a.organization_id = v_actor.organization_id
      AND a.is_active = TRUE
      AND a.requires_read_confirmation = TRUE
      AND (
          a.audience_type = 'ALL'
          OR EXISTS (
              SELECT 1 FROM public.announcement_targets t
              WHERE t.announcement_id = a.id AND t.user_id = v_actor.id
          )
      )
      AND NOT EXISTS (
          SELECT 1 FROM public.announcement_reads ar
          WHERE ar.announcement_id = a.id
            AND ar.user_id = v_actor.id
            AND ar.confirmed_at IS NOT NULL
      );

    RETURN jsonb_build_object(
        'pending_tasks', COALESCE(v_pending_tasks, 0),
        'review_tasks', COALESCE(v_review_tasks, 0),
        'unread_announcements', COALESCE(v_unread_announcements, 0),
        'pending_confirm_announcements', COALESCE(v_pending_confirm_announcements, 0)
    );
END;
$$;

-- ============================================================================
-- 6. STRICT LEAST-PRIVILEGE EXECUTE GRANTS
-- ============================================================================

REVOKE ALL ON FUNCTION public.fn_admin_update_employee(TEXT, UUID, UUID, TEXT, TEXT, BOOLEAN, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_admin_update_employee(TEXT, UUID, UUID, TEXT, TEXT, BOOLEAN, TEXT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_admin_delete_user(TEXT, UUID, UUID, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_admin_delete_user(TEXT, UUID, UUID, TEXT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_admin_prune_ephemeral_tables(INT, TEXT, UUID) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_admin_prune_ephemeral_tables(INT, TEXT, UUID) TO service_role;

REVOKE ALL ON FUNCTION public.fn_get_org_system_health_metrics(TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_get_org_system_health_metrics(TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_get_system_health_metrics() FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_get_system_health_metrics() TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_prune_ephemeral_tables(INT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_prune_ephemeral_tables(INT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_is_entity_tombstoned(TEXT, TEXT, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_is_entity_tombstoned(TEXT, TEXT, TEXT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_is_drive_folder_referenced_in_db(TEXT, TEXT, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_is_drive_folder_referenced_in_db(TEXT, TEXT, TEXT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_collect_task_candidate_folders(TEXT, JSONB) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_collect_task_candidate_folders(TEXT, JSONB) TO service_role;

REVOKE ALL ON FUNCTION public.fn_recover_drive_folder_ownership(TEXT, JSONB, UUID) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_recover_drive_folder_ownership(TEXT, JSONB, UUID) TO service_role;

REVOKE ALL ON FUNCTION public.fn_has_active_or_recent_folder_write(TEXT, TEXT, TEXT, TEXT, INT, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_has_active_or_recent_folder_write(TEXT, TEXT, TEXT, TEXT, INT, TEXT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_delete_announcement(TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_delete_announcement(TEXT, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_delete_task(TEXT, TEXT, UUID) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_delete_task(TEXT, TEXT, UUID) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_employee_update_task_assignment(TEXT, TEXT, TEXT, INT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_employee_update_task_assignment(TEXT, TEXT, TEXT, INT, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_attach_task_evidence(TEXT, TEXT, TEXT, TEXT, TEXT, BIGINT, TEXT, TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_attach_task_evidence(TEXT, TEXT, TEXT, TEXT, TEXT, BIGINT, TEXT, TEXT, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_mark_announcement_read(TEXT, BOOLEAN) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_mark_announcement_read(TEXT, BOOLEAN) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_get_internal_inbox_badges() FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_get_internal_inbox_badges() TO authenticated, service_role;

NOTIFY pgrst, 'reload schema';
