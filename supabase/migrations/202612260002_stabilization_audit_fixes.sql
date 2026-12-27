-- =============================================================================
-- MATHERRAM Migration 0023 (202612260002):
-- Master Stabilization & Audit Fixes:
--  1. Per-invoice device sync overrides & deadlock-free canonical advisory locking
--     between fn_report_device_sync_status, fn_admin_resolve_unrecoverable_device,
--     and fn_close_reception (always lock 'close_sync|org|inv' sorted BEFORE 'dsh|org|session')
--  2. Server operation status verification RPC (fn_check_operation_status) for lost-HTTP recovery
--  3. Idempotent fn_employee_update_task_assignment (checks operation_ids before version conflict)
--     & strict fn_attach_task_evidence (Drive row + category + folder_path + SHA-256 enforcement)
--  4. Hardened fn_delete_reception_complete & fn_delete_unstarted_invoice (advisory op lock,
--     INVOICE tombstones, org-scoped operation_ids with payload_sha256)
--  5. Drive cleanup fix: update fn_claim_drive_folder_cleanup_batch to call 7-arg
--     fn_has_active_or_recent_folder_write, allow trustworthy DB-provenance dedicated leaves,
--     and add fn_requeue_recovered_review_folders for automatic recovery on retry
--  6. Real invoice pagination (fn_list_invoices_page), total_count/has_more on tasks &
--     announcements pagination, composite >1,000-row indexes, and scoped backup manifest metadata
-- Forward-only migration. Never alters 202612190001..202612260001 or public.products.
-- =============================================================================

-- ============================================================================
-- 1. SCHEMA ADDITIONS & COMPOSITE PERFORMANCE INDEXES (>1,000 ROWS)
-- ============================================================================

ALTER TABLE public.device_sync_heartbeats
    ADD COLUMN IF NOT EXISTS resolved_invoice_overrides JSONB NOT NULL DEFAULT '{}'::jsonb;

ALTER TABLE public.backup_manifests
    ADD COLUMN IF NOT EXISTS backup_scope TEXT NOT NULL DEFAULT 'FULL',
    ADD COLUMN IF NOT EXISTS verified_restore_ready BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN IF NOT EXISTS schema_version TEXT DEFAULT '202612260002';

ALTER TABLE public.backup_manifests
    DROP CONSTRAINT IF EXISTS chk_backup_manifests_scope;

ALTER TABLE public.backup_manifests
    ADD CONSTRAINT chk_backup_manifests_scope
    CHECK (backup_scope IN ('OPERATIONAL', 'FULL'));

CREATE INDEX IF NOT EXISTS idx_invoices_org_status_created
    ON public.invoices (organization_id, status, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_invoices_org_created_id
    ON public.invoices (organization_id, created_at DESC, id);

CREATE INDEX IF NOT EXISTS idx_movements_org_created_desc
    ON public.reception_movements (organization_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_incidents_org_status_created
    ON public.incidents (organization_id, status, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_tasks_org_status_due_created
    ON public.tasks (organization_id, status, due_at ASC NULLS LAST, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_announcements_org_active_created
    ON public.announcements (organization_id, is_active, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_allocations_org_inv_mov
    ON public.reception_allocations (organization_id, invoice_id, movement_id);

-- ============================================================================
-- 2. BACKEND CAPABILITIES & OPERATION STATUS CHECK
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_get_backend_capabilities()
RETURNS JSONB
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid()
      AND active = TRUE
      AND status = 'ACTIVE';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;

    RETURN jsonb_build_object(
        'schema_version', '202612260002',
        'organization_id', v_actor.organization_id,
        'supports_definitive_shortage', TRUE,
        'supports_backend_capabilities', TRUE,
        'supports_dual_sha_duplicate_check', TRUE,
        'supports_device_sync_heartbeats', TRUE,
        'supports_full_idempotency', TRUE,
        'supports_canonical_associations', TRUE,
        'supports_catalog_delta_keyset', TRUE,
        'supports_chunk_manifest_import', TRUE,
        'supports_compact_batch_response', TRUE,
        'supports_server_compatibility_check', TRUE,
        'supports_admin_unrecoverable_device', TRUE,
        'supports_strict_evidence_category', TRUE,
        'supports_invoice_pagination', TRUE,
        'supports_operation_status_check', TRUE,
        'supports_per_invoice_device_override', TRUE,
        'supports_scoped_backups', TRUE,
        'server_time', NOW()
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_check_operation_status(
    p_operation_id TEXT,
    p_op_type TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_clean_op TEXT := NULLIF(TRIM(COALESCE(p_operation_id, '')), '');
    v_clean_type TEXT := NULLIF(UPPER(TRIM(COALESCE(p_op_type, ''))), '');
    v_op public.operation_ids%ROWTYPE;
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid()
      AND active = TRUE
      AND status = 'ACTIVE';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;

    IF v_clean_op IS NULL THEN
        RETURN jsonb_build_object('found', FALSE, 'applied', FALSE);
    END IF;

    SELECT o.* INTO v_op
    FROM public.operation_ids o
    LEFT JOIN public.users u ON u.id = o.actor_uid
    WHERE o.operation_id = v_clean_op
      AND COALESCE(o.organization_id, u.organization_id) = v_actor.organization_id
      AND (v_clean_type IS NULL OR UPPER(TRIM(o.op_type)) = v_clean_type)
      AND (o.actor_uid = v_actor.id OR v_actor.role IN ('ADMIN', 'SUPERVISOR'))
    LIMIT 1;

    IF NOT FOUND THEN
        RETURN jsonb_build_object(
            'found', FALSE,
            'applied', FALSE,
            'operation_id', v_clean_op,
            'op_type', v_clean_type
        );
    END IF;

    RETURN jsonb_build_object(
        'found', TRUE,
        'applied', TRUE,
        'operation_id', v_op.operation_id,
        'op_type', v_op.op_type,
        'invoice_id', v_op.invoice_id,
        'item_id', v_op.item_id,
        'result_json', COALESCE(v_op.result_json, '{}'::jsonb),
        'created_at', v_op.created_at
    );
END;
$$;

-- ============================================================================
-- 3. DEADLOCK-FREE DEVICE HEARTBEAT SYNC & PER-INVOICE ADMIN OVERRIDE
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_report_device_sync_status(
    p_session_id TEXT,
    p_pending_ops_count INT DEFAULT 0,
    p_conflict_ops_count INT DEFAULT 0,
    p_pending_invoice_ids JSONB DEFAULT '[]'::jsonb,
    p_last_error TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_clean_session TEXT := LEFT(NULLIF(TRIM(COALESCE(p_session_id, '')), ''), 120);
    v_pending INT := GREATEST(0, COALESCE(p_pending_ops_count, 0));
    v_conflict INT := GREATEST(0, COALESCE(p_conflict_ops_count, 0));
    v_raw_inv_ids JSONB := CASE
        WHEN jsonb_typeof(COALESCE(p_pending_invoice_ids, '[]'::jsonb)) = 'array'
            THEN COALESCE(p_pending_invoice_ids, '[]'::jsonb)
        ELSE '[]'::jsonb
    END;
    v_inv_ids JSONB := '[]'::jsonb;
    v_prev_inv_ids JSONB := '[]'::jsonb;
    v_existing public.device_sync_heartbeats%ROWTYPE;
    v_next_overrides JSONB := '{}'::jsonb;
    v_has_unresolved_inv BOOLEAN := FALSE;
    v_inv_id TEXT;
    v_row public.device_sync_heartbeats%ROWTYPE;
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;
    IF v_clean_session IS NULL THEN
        RAISE EXCEPTION 'Se requiere session_id del dispositivo.';
    END IF;
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid()
      AND active = TRUE
      AND status = 'ACTIVE';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;

    SELECT COALESCE(jsonb_agg(DISTINCT TRIM(elem) ORDER BY TRIM(elem)), '[]'::jsonb)
    INTO v_inv_ids
    FROM jsonb_array_elements_text(v_raw_inv_ids) elem
    WHERE NULLIF(TRIM(elem), '') IS NOT NULL;

    SELECT COALESCE(dsh.pending_invoice_ids, '[]'::jsonb)
    INTO v_prev_inv_ids
    FROM public.device_sync_heartbeats dsh
    WHERE dsh.organization_id = v_actor.organization_id
      AND dsh.session_id = v_clean_session;

    -- Canonical lock order: ALWAYS sorted 'close_sync|org|inv_id' BEFORE 'dsh|org|session'
    FOR v_inv_id IN
        SELECT DISTINCT clean_id
        FROM (
            SELECT NULLIF(TRIM(elem), '') AS clean_id
            FROM jsonb_array_elements_text(v_inv_ids) elem
            UNION
            SELECT NULLIF(TRIM(elem), '') AS clean_id
            FROM jsonb_array_elements_text(COALESCE(v_prev_inv_ids, '[]'::jsonb)) elem
        ) u
        WHERE clean_id IS NOT NULL
        ORDER BY clean_id ASC
    LOOP
        PERFORM pg_advisory_xact_lock(hashtext('close_sync|' || v_actor.organization_id || '|' || v_inv_id));
    END LOOP;

    PERFORM pg_advisory_xact_lock(hashtext('dsh|' || v_actor.organization_id || '|' || v_clean_session));

    SELECT * INTO v_existing
    FROM public.device_sync_heartbeats dsh
    WHERE dsh.organization_id = v_actor.organization_id
      AND dsh.session_id = v_clean_session
    FOR UPDATE;

    IF FOUND AND v_existing.user_id IS DISTINCT FROM v_actor.id THEN
        RAISE EXCEPTION 'DEVICE_SESSION_OWNERSHIP_CONFLICT: La sesión de dispositivo % pertenece a otro usuario de tu organización.', v_clean_session;
    END IF;

    IF v_pending = 0 AND v_conflict = 0 THEN
        v_next_overrides := '{}'::jsonb;
        v_has_unresolved_inv := FALSE;
    ELSE
        SELECT COALESCE(jsonb_object_agg(kv.key, kv.value), '{}'::jsonb)
        INTO v_next_overrides
        FROM jsonb_each(COALESCE(v_existing.resolved_invoice_overrides, '{}'::jsonb)) kv
        WHERE v_inv_ids ? kv.key;

        SELECT EXISTS (
            SELECT 1
            FROM jsonb_array_elements_text(v_inv_ids) elem
            WHERE NULLIF(TRIM(elem), '') IS NOT NULL
              AND NOT (v_next_overrides ? TRIM(elem))
        ) INTO v_has_unresolved_inv;
    END IF;

    INSERT INTO public.device_sync_heartbeats (
        id, organization_id, user_id, user_name, session_id,
        pending_ops_count, conflict_ops_count, pending_invoice_ids,
        last_error, last_heartbeat_at, updated_at,
        resolved_at, resolved_by_uid, resolved_by_name, resolution_reason, resolution_status,
        resolved_invoice_overrides
    ) VALUES (
        v_actor.organization_id || '__' || v_clean_session,
        v_actor.organization_id,
        v_actor.id,
        v_actor.display_name,
        v_clean_session,
        v_pending,
        v_conflict,
        v_inv_ids,
        NULLIF(LEFT(TRIM(COALESCE(p_last_error, '')), 300), ''),
        NOW(),
        NOW(),
        CASE WHEN v_pending = 0 AND v_conflict = 0 THEN NOW() ELSE NULL END,
        NULL,
        NULL,
        NULL,
        CASE WHEN v_pending = 0 AND v_conflict = 0 THEN 'SYNCED_CLEAN' ELSE NULL END,
        v_next_overrides
    )
    ON CONFLICT (organization_id, session_id) DO UPDATE SET
        user_name = v_actor.display_name,
        pending_ops_count = EXCLUDED.pending_ops_count,
        conflict_ops_count = EXCLUDED.conflict_ops_count,
        pending_invoice_ids = EXCLUDED.pending_invoice_ids,
        last_error = EXCLUDED.last_error,
        last_heartbeat_at = NOW(),
        updated_at = NOW(),
        resolved_invoice_overrides = v_next_overrides,
        resolved_at = CASE
            WHEN EXCLUDED.pending_ops_count = 0 AND EXCLUDED.conflict_ops_count = 0 THEN NOW()
            WHEN jsonb_array_length(EXCLUDED.pending_invoice_ids) > 0 AND NOT v_has_unresolved_inv
                THEN COALESCE(public.device_sync_heartbeats.resolved_at, NOW())
            ELSE NULL
        END,
        resolved_by_uid = CASE
            WHEN EXCLUDED.pending_ops_count = 0 AND EXCLUDED.conflict_ops_count = 0 THEN NULL
            WHEN jsonb_array_length(EXCLUDED.pending_invoice_ids) > 0 AND NOT v_has_unresolved_inv
                THEN public.device_sync_heartbeats.resolved_by_uid
            ELSE NULL
        END,
        resolved_by_name = CASE
            WHEN EXCLUDED.pending_ops_count = 0 AND EXCLUDED.conflict_ops_count = 0 THEN NULL
            WHEN jsonb_array_length(EXCLUDED.pending_invoice_ids) > 0 AND NOT v_has_unresolved_inv
                THEN public.device_sync_heartbeats.resolved_by_name
            ELSE NULL
        END,
        resolution_reason = CASE
            WHEN EXCLUDED.pending_ops_count = 0 AND EXCLUDED.conflict_ops_count = 0 THEN NULL
            WHEN jsonb_array_length(EXCLUDED.pending_invoice_ids) > 0 AND NOT v_has_unresolved_inv
                THEN public.device_sync_heartbeats.resolution_reason
            ELSE NULL
        END,
        resolution_status = CASE
            WHEN EXCLUDED.pending_ops_count = 0 AND EXCLUDED.conflict_ops_count = 0 THEN 'SYNCED_CLEAN'
            WHEN jsonb_array_length(EXCLUDED.pending_invoice_ids) > 0 AND NOT v_has_unresolved_inv
                THEN COALESCE(public.device_sync_heartbeats.resolution_status, 'ADMIN_UNRECOVERABLE_OVERRIDE')
            ELSE NULL
        END
    RETURNING * INTO v_row;

    RETURN to_jsonb(v_row);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_list_blocking_device_heartbeats(p_invoice_id TEXT)
RETURNS JSONB
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_clean_inv TEXT := NULLIF(TRIM(COALESCE(p_invoice_id, '')), '');
    v_rows JSONB := '[]'::jsonb;
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden consultar dispositivos bloqueantes.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;
    IF v_clean_inv IS NULL THEN RETURN '[]'::jsonb; END IF;

    SELECT COALESCE(
        jsonb_agg(
            jsonb_build_object(
                'session_id', dsh.session_id,
                'user_id', dsh.user_id,
                'user_name', dsh.user_name,
                'pending_ops_count', dsh.pending_ops_count,
                'conflict_ops_count', dsh.conflict_ops_count,
                'last_error', dsh.last_error,
                'last_heartbeat_at', dsh.last_heartbeat_at
            )
            ORDER BY dsh.last_heartbeat_at DESC
        ),
        '[]'::jsonb
    )
    INTO v_rows
    FROM public.device_sync_heartbeats dsh
    WHERE dsh.organization_id = v_actor.organization_id
      AND dsh.resolved_at IS NULL
      AND NOT (COALESCE(dsh.resolved_invoice_overrides, '{}'::jsonb) ? v_clean_inv)
      AND (dsh.pending_ops_count > 0 OR dsh.conflict_ops_count > 0)
      AND (dsh.pending_invoice_ids ? v_clean_inv);

    RETURN v_rows;
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_admin_resolve_unrecoverable_device(
    p_session_id TEXT,
    p_invoice_id TEXT,
    p_reason TEXT
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_clean_session TEXT := LEFT(NULLIF(TRIM(COALESCE(p_session_id, '')), ''), 120);
    v_clean_inv TEXT := NULLIF(TRIM(COALESCE(p_invoice_id, '')), '');
    v_clean_reason TEXT := TRIM(COALESCE(p_reason, ''));
    v_row public.device_sync_heartbeats%ROWTYPE;
    v_next_overrides JSONB;
    v_all_resolved BOOLEAN := FALSE;
BEGIN
    IF NOT COALESCE(public.current_staff_is_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo el Administrador activo puede liberar un dispositivo irrecuperable.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE' AND role = 'ADMIN';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta de Administrador no operativa.'; END IF;
    IF v_clean_session IS NULL OR v_clean_inv IS NULL THEN
        RAISE EXCEPTION 'Se requieren la sesión del dispositivo y la factura afectada.';
    END IF;
    IF LENGTH(v_clean_reason) < 10 THEN
        RAISE EXCEPTION 'Especifica un motivo detallado (mínimo 10 caracteres) para auditar el dispositivo irrecuperable.';
    END IF;

    -- Canonical lock order: 'close_sync|org|inv' BEFORE 'dsh|org|session'
    PERFORM pg_advisory_xact_lock(hashtext('close_sync|' || v_actor.organization_id || '|' || v_clean_inv));
    PERFORM pg_advisory_xact_lock(hashtext('dsh|' || v_actor.organization_id || '|' || v_clean_session));

    SELECT * INTO v_row
    FROM public.device_sync_heartbeats dsh
    WHERE dsh.organization_id = v_actor.organization_id
      AND dsh.session_id = v_clean_session
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'No se encontró registro de sincronización para la sesión %.', v_clean_session;
    END IF;

    v_next_overrides := COALESCE(v_row.resolved_invoice_overrides, '{}'::jsonb) || jsonb_build_object(
        v_clean_inv,
        jsonb_build_object(
            'invoice_id', v_clean_inv,
            'resolved_at', NOW(),
            'resolved_by_uid', v_actor.id,
            'resolved_by_name', v_actor.display_name,
            'reason', LEFT(v_clean_reason, 500)
        )
    );

    v_all_resolved := NOT EXISTS (
        SELECT 1
        FROM jsonb_array_elements_text(COALESCE(v_row.pending_invoice_ids, '[]'::jsonb)) elem
        WHERE NULLIF(TRIM(elem), '') IS NOT NULL
          AND NOT (v_next_overrides ? TRIM(elem))
    );

    UPDATE public.device_sync_heartbeats
    SET resolved_invoice_overrides = v_next_overrides,
        resolved_at = CASE WHEN v_all_resolved THEN NOW() ELSE NULL END,
        resolved_by_uid = CASE WHEN v_all_resolved THEN v_actor.id ELSE resolved_by_uid END,
        resolved_by_name = CASE WHEN v_all_resolved THEN v_actor.display_name ELSE resolved_by_name END,
        resolution_reason = CASE WHEN v_all_resolved THEN LEFT(v_clean_reason, 500) ELSE resolution_reason END,
        resolution_status = CASE WHEN v_all_resolved THEN 'ADMIN_UNRECOVERABLE_OVERRIDE' ELSE NULL END,
        updated_at = NOW()
    WHERE id = v_row.id
    RETURNING * INTO v_row;

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, metadata, summary, organization_id, created_at
    ) VALUES (
        'aud_' || replace(gen_random_uuid()::text, '-', ''),
        'ADMIN_RESOLVE_UNRECOVERABLE_DEVICE',
        v_actor.id, v_actor.display_name, v_actor.role, 'device_sync_heartbeats', v_row.id,
        LEFT(v_clean_reason, 500),
        jsonb_build_object(
            'invoice_id', v_clean_inv,
            'session_id', v_clean_session,
            'target_user_id', v_row.user_id,
            'target_user_name', v_row.user_name,
            'pending_ops_count', v_row.pending_ops_count,
            'conflict_ops_count', v_row.conflict_ops_count,
            'pending_invoice_ids', v_row.pending_invoice_ids,
            'resolved_invoice_overrides', v_next_overrides,
            'all_pending_invoices_overridden', v_all_resolved
        ),
        'Administrador liberó cierre de factura ' || v_clean_inv || ' bloqueado por dispositivo irrecuperable de ' || v_row.user_name || '.',
        v_actor.organization_id, NOW()
    );

    RETURN to_jsonb(v_row);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_close_reception(
    p_invoice_id TEXT,
    p_closure_notes TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_inv public.invoices%ROWTYPE;
    v_open_participants INT := 0;
    v_pending_items INT := 0;
    v_active_locks INT := 0;
    v_open_corrections INT := 0;
    v_missing_evidence INT := 0;
    v_pending_devices INT := 0;
    v_pending_device_names TEXT := '';
    v_open_incidents INT := 0;
    v_now_ms BIGINT := (EXTRACT(EPOCH FROM NOW()) * 1000)::BIGINT;
    v_final_status TEXT;
    v_disc RECORD;
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden cerrar recepciones.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    PERFORM pg_advisory_xact_lock(hashtext('close_sync|' || v_actor.organization_id || '|' || COALESCE(p_invoice_id, '')));

    SELECT * INTO v_inv
    FROM public.invoices
    WHERE id = p_invoice_id AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Factura no encontrada en tu organización.'; END IF;

    IF v_inv.status IN ('CLOSED_CLEAN', 'CLOSED_WITH_INCIDENTS') THEN
        RETURN to_jsonb(v_inv);
    END IF;
    IF v_inv.status = 'CANCELLED' THEN
        RAISE EXCEPTION 'No se puede cerrar una factura cancelada.';
    END IF;

    PERFORM public.fn_recompute_invoice_totals(p_invoice_id);
    SELECT * INTO v_inv FROM public.invoices WHERE id = p_invoice_id;

    -- Block closure while ANY device has unresolved pending/conflicted offline ops for THIS invoice
    SELECT COUNT(*), COALESCE(string_agg(DISTINCT dsh.user_name, ', '), '')
    INTO v_pending_devices, v_pending_device_names
    FROM public.device_sync_heartbeats dsh
    WHERE dsh.organization_id = v_actor.organization_id
      AND dsh.resolved_at IS NULL
      AND NOT (COALESCE(dsh.resolved_invoice_overrides, '{}'::jsonb) ? p_invoice_id)
      AND (dsh.pending_ops_count > 0 OR dsh.conflict_ops_count > 0)
      AND (dsh.pending_invoice_ids ? p_invoice_id);
    IF v_pending_devices > 0 THEN
        RAISE EXCEPTION 'MULTI_DEVICE_SYNC_PENDING: Hay % dispositivo(s) con operaciones pendientes de sincronizar para esta recepción (%). Sincroniza o solicita autorización administrativa si un dispositivo es irrecuperable.', v_pending_devices, v_pending_device_names;
    END IF;

    SELECT COUNT(*) INTO v_active_locks
    FROM public.count_locks
    WHERE invoice_id = p_invoice_id
      AND organization_id = v_actor.organization_id
      AND active = TRUE
      AND expires_at_epoch_ms > v_now_ms;
    IF v_active_locks > 0 THEN
        RAISE EXCEPTION 'Hay % partida(s) siendo contadas activamente; concluye o libera las reservas antes de cerrar.', v_active_locks;
    END IF;

    SELECT COUNT(*) INTO v_pending_items
    FROM public.invoice_items
    WHERE invoice_id = p_invoice_id
      AND organization_id = v_actor.organization_id
      AND excluded_non_inventory = FALSE
      AND status IN ('PENDING', 'IN_REVIEW', 'PARTIAL');
    IF v_pending_items > 0 THEN
        RAISE EXCEPTION 'Aún hay % partidas pendientes o parciales por concluir.', v_pending_items;
    END IF;

    SELECT COUNT(*) INTO v_open_participants
    FROM public.reception_participants
    WHERE invoice_id = p_invoice_id
      AND organization_id = v_actor.organization_id
      AND status IN ('ACTIVE', 'REACTIVATED');
    IF v_open_participants > 0 THEN
        RAISE EXCEPTION 'Todos los participantes deben concluir su turno antes de cerrar.';
    END IF;

    SELECT COUNT(*) INTO v_open_corrections
    FROM public.incidents
    WHERE invoice_id = p_invoice_id
      AND organization_id = v_actor.organization_id
      AND category = 'CORRECTION_REQUEST'
      AND status = 'OPEN';
    IF v_open_corrections > 0 THEN
        RAISE EXCEPTION 'Existen % solicitud(es) de corrección pendientes por resolver.', v_open_corrections;
    END IF;

    SELECT COUNT(*) INTO v_missing_evidence
    FROM public.reception_allocations ra
    JOIN public.reception_movements rm ON rm.id = ra.movement_id
    WHERE ra.invoice_id = p_invoice_id
      AND ra.organization_id = v_actor.organization_id
      AND rm.status <> 'SUPERSEDED'
      AND ra.quantity > 0
      AND (
          NULLIF(TRIM(COALESCE(ra.evidence_photo_id, '')), '') IS NULL
          OR NOT EXISTS (
              SELECT 1
              FROM public.evidence_photos ep
              JOIN public.drive_files df ON df.id = ep.drive_file_id AND df.organization_id = v_actor.organization_id
              WHERE (ep.photo_id = ra.evidence_photo_id OR ep.id = ra.evidence_photo_id)
                AND ep.invoice_id = p_invoice_id
                AND ep.organization_id = v_actor.organization_id
                AND ep.status = 'CONFIRMED'
                AND NULLIF(TRIM(COALESCE(ep.storage_path, '')), '') IS NOT NULL
                AND NULLIF(TRIM(COALESCE(df.drive_file_id, '')), '') IS NOT NULL
                AND df.category = 'EVIDENCIA_FOTO'
                AND df.folder_path LIKE 'MATHERRAM/Evidencias/%'
                AND (df.invoice_id IS NULL OR df.invoice_id = p_invoice_id)
          )
      );
    IF v_missing_evidence > 0 THEN
        RAISE EXCEPTION 'Hay % asignación(es) de bodega sin fotografía de recepción válida en Evidencias/.', v_missing_evidence;
    END IF;

    FOR v_disc IN
        SELECT it.*
        FROM public.invoice_items it
        WHERE it.invoice_id = p_invoice_id
          AND it.organization_id = v_actor.organization_id
          AND it.excluded_non_inventory = FALSE
          AND it.status = 'DISCREPANCY'
          AND COALESCE(it.difference, 0) <> 0
    LOOP
        IF NOT EXISTS (
            SELECT 1 FROM public.incidents inc
            WHERE inc.invoice_id = p_invoice_id
              AND inc.item_id = v_disc.id
              AND inc.category = 'SUPPLIER_VARIANCE'
              AND inc.status IN ('OPEN', 'RESOLVED', 'APPROVED', 'DISMISSED')
        ) THEN
            INSERT INTO public.incidents (
                id, invoice_id, invoice_folio, item_id, product_code, product_description,
                incident_type, category, status, expected_quantity, reported_quantity,
                reason, reported_by_uid, reported_by_name, organization_id
            ) VALUES (
                'inc_' || replace(gen_random_uuid()::text, '-', ''),
                p_invoice_id, v_inv.folio, v_disc.id, v_disc.product_code, v_disc.description,
                CASE WHEN COALESCE(v_disc.difference, 0) < 0 THEN 'SHORTAGE' ELSE 'OVERAGE' END,
                'SUPPLIER_VARIANCE', 'OPEN', v_disc.expected_quantity, COALESCE(v_disc.received_quantity, 0),
                COALESCE(NULLIF(TRIM(v_disc.observations), ''), 'Diferencia detectada al cierre de recepción'),
                v_actor.id, v_actor.display_name, v_actor.organization_id
            );
        END IF;
    END LOOP;

    SELECT COUNT(*) INTO v_open_incidents
    FROM public.incidents
    WHERE invoice_id = p_invoice_id
      AND organization_id = v_actor.organization_id
      AND status = 'OPEN';

    v_final_status := CASE
        WHEN v_inv.discrepancy_codes > 0 OR v_open_incidents > 0 THEN 'CLOSED_WITH_INCIDENTS'
        ELSE 'CLOSED_CLEAN'
    END;

    UPDATE public.invoices
    SET status = v_final_status,
        closed_at = NOW(),
        closed_by_uid = v_actor.id,
        closed_by_name = v_actor.display_name,
        closure_notes = NULLIF(TRIM(COALESCE(p_closure_notes, '')), ''),
        updated_at = NOW()
    WHERE id = p_invoice_id
    RETURNING * INTO v_inv;

    UPDATE public.count_locks SET active = FALSE, updated_at = NOW() WHERE invoice_id = p_invoice_id;
    DELETE FROM public.physical_lot_reservations WHERE invoice_id = p_invoice_id AND status = 'IN_PROCESS';

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, metadata, summary, organization_id, created_at
    ) VALUES (
        'aud_' || replace(gen_random_uuid()::text, '-', ''),
        'RECEPTION_CLOSED', v_actor.id, v_actor.display_name, v_actor.role,
        'invoices', p_invoice_id, NULLIF(TRIM(COALESCE(p_closure_notes, '')), ''),
        jsonb_build_object(
            'final_status', v_final_status,
            'total_expected', v_inv.total_expected_pieces,
            'total_received', v_inv.total_received_pieces,
            'shortage_pieces', v_inv.total_shortage_pieces,
            'overage_pieces', v_inv.total_overage_pieces
        ),
        'Cerró recepción folio ' || v_inv.folio || ' como ' || v_final_status,
        v_inv.organization_id, NOW()
    );

    RETURN to_jsonb(v_inv);
END;
$$;

-- ============================================================================
-- 4. IDEMPOTENT TASK STATUS UPDATES & STRICT TASK EVIDENCE ATTACHMENT
-- ============================================================================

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
    v_clean_op_id TEXT := NULLIF(TRIM(COALESCE(p_operation_id, '')), '');
    v_payload_sha TEXT;
    v_existing_op public.operation_ids%ROWTYPE;
    v_ev_count INT := 0;
    v_event_type TEXT;
    v_res JSONB;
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

    IF v_clean_op_id IS NOT NULL THEN
        v_payload_sha := encode(
            sha256(
                convert_to(
                    jsonb_build_object(
                        'assignment_id', COALESCE(p_assignment_id, ''),
                        'target_status', v_target,
                        'comment', COALESCE(v_clean_comment, '')
                    )::TEXT,
                    'UTF8'
                )
            ),
            'hex'
        );
        PERFORM pg_advisory_xact_lock(hashtext('op|' || v_actor.organization_id || '|' || v_clean_op_id));

        SELECT * INTO v_existing_op
        FROM public.operation_ids o
        WHERE o.operation_id = v_clean_op_id;
        IF FOUND THEN
            IF (v_existing_op.organization_id IS NOT NULL AND v_existing_op.organization_id IS DISTINCT FROM v_actor.organization_id)
               OR v_existing_op.op_type IS DISTINCT FROM 'TASK_STATUS_UPDATE'
               OR v_existing_op.actor_uid IS DISTINCT FROM v_actor.id
               OR (v_existing_op.item_id IS NOT NULL AND v_existing_op.item_id IS DISTINCT FROM p_assignment_id)
               OR (v_existing_op.payload_sha256 IS NOT NULL AND v_existing_op.payload_sha256 IS DISTINCT FROM v_payload_sha) THEN
                RAISE EXCEPTION 'IDEMPOTENCY_CONFLICT: El operation_id % ya fue utilizado en otra operación de tarea.', v_clean_op_id;
            END IF;
            RETURN v_existing_op.result_json || jsonb_build_object('idempotent_replay', TRUE);
        END IF;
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
        jsonb_build_object('operation_id', v_clean_op_id, 'evidence_count', v_ev_count)
    );

    v_res := jsonb_build_object(
        'assignment_id', v_assignment.id,
        'task_id', v_task.id,
        'status', v_target,
        'version', v_assignment.version + 1,
        'idempotent_replay', FALSE
    );

    IF v_clean_op_id IS NOT NULL THEN
        INSERT INTO public.operation_ids (
            operation_id, op_type, actor_uid, organization_id, item_id, payload_sha256, result_json
        ) VALUES (
            v_clean_op_id, 'TASK_STATUS_UPDATE', v_actor.id, v_actor.organization_id,
            v_assignment.id, v_payload_sha, v_res
        ) ON CONFLICT (operation_id) DO NOTHING;
    END IF;

    RETURN v_res;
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
    v_existing public.task_evidences%ROWTYPE;
    v_existing_op public.operation_ids%ROWTYPE;
    v_clean_op_id TEXT := NULLIF(TRIM(COALESCE(p_operation_id, '')), '');
    v_clean_row_id TEXT := NULLIF(TRIM(COALESCE(p_drive_row_id, '')), '');
    v_clean_file_id TEXT := NULLIF(TRIM(COALESCE(p_drive_file_id, '')), '');
    v_clean_path TEXT := NULLIF(TRIM(COALESCE(p_storage_path, '')), '');
    v_clean_sha TEXT := NULLIF(LOWER(TRIM(COALESCE(p_sha256_hash, ''))), '');
    v_payload_sha TEXT;
    v_ev_id TEXT;
    v_drive_row public.drive_files%ROWTYPE;
    v_final_sha TEXT;
    v_final_path TEXT;
    v_res JSONB;
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Usuario inactivo.'; END IF;

    IF v_clean_row_id IS NULL AND COALESCE(v_clean_path, '') LIKE 'drive://%' THEN
        v_clean_row_id := NULLIF(substring(v_clean_path FROM '^drive://([^/]+)'), '');
    END IF;

    IF v_clean_op_id IS NOT NULL THEN
        v_payload_sha := encode(
            sha256(
                convert_to(
                    jsonb_build_object(
                        'assignment_id', COALESCE(p_assignment_id, ''),
                        'drive_row_id', COALESCE(v_clean_row_id, ''),
                        'drive_file_id', COALESCE(v_clean_file_id, ''),
                        'sha256_hash', COALESCE(v_clean_sha, '')
                    )::TEXT,
                    'UTF8'
                )
            ),
            'hex'
        );
        PERFORM pg_advisory_xact_lock(hashtext('op|' || v_actor.organization_id || '|' || v_clean_op_id));

        SELECT * INTO v_existing_op
        FROM public.operation_ids o
        WHERE o.operation_id = v_clean_op_id;
        IF FOUND THEN
            IF (v_existing_op.organization_id IS NOT NULL AND v_existing_op.organization_id IS DISTINCT FROM v_actor.organization_id)
               OR v_existing_op.op_type IS DISTINCT FROM 'TASK_UPLOAD_EVIDENCE'
               OR v_existing_op.actor_uid IS DISTINCT FROM v_actor.id
               OR (v_existing_op.item_id IS NOT NULL AND v_existing_op.item_id IS DISTINCT FROM p_assignment_id)
               OR (v_existing_op.payload_sha256 IS NOT NULL AND v_existing_op.payload_sha256 IS DISTINCT FROM v_payload_sha) THEN
                RAISE EXCEPTION 'IDEMPOTENCY_CONFLICT: El operation_id % ya fue usado en otra evidencia.', v_clean_op_id;
            END IF;
            RETURN v_existing_op.result_json || jsonb_build_object('idempotent_replay', TRUE);
        END IF;

        SELECT * INTO v_existing
        FROM public.task_evidences te
        WHERE te.organization_id = v_actor.organization_id
          AND te.operation_id = v_clean_op_id
        LIMIT 1;
        IF FOUND THEN
            RETURN jsonb_build_object(
                'evidence_id', v_existing.id,
                'task_id', v_existing.task_id,
                'assignment_id', v_existing.assignment_id,
                'drive_row_id', v_existing.drive_row_id,
                'drive_file_id', v_existing.drive_file_id,
                'storage_path', v_existing.storage_path,
                'sha256_hash', v_existing.sha256_hash,
                'idempotent_replay', TRUE
            );
        END IF;
    END IF;

    SELECT * INTO v_assignment
    FROM public.task_assignments
    WHERE id = p_assignment_id AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'TOMBSTONE_DELETED: Esta asignación o su tarea fue eliminada por un administrador.';
    END IF;
    IF v_assignment.status IN ('APPROVED', 'CANCELLED') THEN
        RAISE EXCEPTION 'No se pueden agregar ni sustituir evidencias después de aprobar o cancelar la entrega.';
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

    IF v_clean_row_id IS NULL AND v_clean_file_id IS NULL THEN
        RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: Toda evidencia de tarea requiere archivo confirmado en Google Drive.';
    END IF;

    SELECT * INTO v_drive_row
    FROM public.drive_files df
    WHERE df.organization_id = v_actor.organization_id
      AND (
          (v_clean_row_id IS NOT NULL AND df.id = v_clean_row_id)
          OR (v_clean_row_id IS NULL AND v_clean_file_id IS NOT NULL AND df.drive_file_id = v_clean_file_id)
      )
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: Archivo de evidencia no registrado en Google Drive para esta organización.';
    END IF;
    IF COALESCE(TRIM(v_drive_row.drive_file_id), '') = '' THEN
        RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: El archivo de Drive no tiene identificador físico confirmado.';
    END IF;
    IF v_clean_file_id IS NOT NULL AND v_drive_row.drive_file_id IS DISTINCT FROM v_clean_file_id THEN
        RAISE EXCEPTION 'EVIDENCE_ROW_CONFLICT: El drive_file_id de la evidencia no coincide con drive_files.';
    END IF;
    IF v_drive_row.category IS DISTINCT FROM 'TAREA_EVIDENCIA'
       OR COALESCE(v_drive_row.folder_path, '') NOT LIKE 'MATHERRAM/Tareas/%' THEN
        RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: El archivo debe pertenecer a la carpeta Tareas/ con categoría TAREA_EVIDENCIA.';
    END IF;
    IF (v_drive_row.task_id IS NOT NULL AND v_drive_row.task_id IS DISTINCT FROM v_assignment.task_id)
       OR (v_drive_row.task_assignment_id IS NOT NULL AND v_drive_row.task_assignment_id IS DISTINCT FROM v_assignment.id) THEN
        RAISE EXCEPTION 'EVIDENCE_ROW_CONFLICT: Esta fotografía ya está vinculada a otra tarea o asignación.';
    END IF;
    IF v_clean_sha IS NOT NULL AND NULLIF(LOWER(TRIM(COALESCE(v_drive_row.sha256_hash, ''))), '') IS NOT NULL
       AND v_clean_sha IS DISTINCT FROM LOWER(TRIM(v_drive_row.sha256_hash)) THEN
        RAISE EXCEPTION 'EVIDENCE_SHA256_CONFLICT: El hash SHA-256 de la evidencia no coincide con el archivo subido.';
    END IF;

    IF v_drive_row.task_id IS NULL OR v_drive_row.task_assignment_id IS NULL THEN
        UPDATE public.drive_files
        SET task_id = COALESCE(task_id, v_assignment.task_id),
            task_assignment_id = COALESCE(task_assignment_id, v_assignment.id)
        WHERE id = v_drive_row.id
          AND organization_id = v_actor.organization_id;
    END IF;

    v_final_sha := COALESCE(NULLIF(LOWER(TRIM(COALESCE(v_drive_row.sha256_hash, ''))), ''), v_clean_sha, '');
    v_final_path := COALESCE(v_clean_path, 'drive://' || v_drive_row.id || '/' || COALESCE(NULLIF(TRIM(v_drive_row.file_name), ''), 'evidencia.jpg'));
    v_ev_id := 'tev_img_' || REPLACE(gen_random_uuid()::TEXT, '-', '');

    INSERT INTO public.task_evidences (
        id, task_id, assignment_id, organization_id,
        uploaded_by_uid, uploaded_by_name,
        drive_row_id, drive_file_id, storage_path,
        sha256_hash, compressed_bytes, mime_type, caption, operation_id
    ) VALUES (
        v_ev_id, v_assignment.task_id, v_assignment.id, v_actor.organization_id,
        v_actor.id, v_actor.display_name,
        v_drive_row.id,
        v_drive_row.drive_file_id,
        v_final_path,
        v_final_sha,
        GREATEST(0, COALESCE(p_compressed_bytes, v_drive_row.byte_size, 0)),
        COALESCE(NULLIF(TRIM(COALESCE(p_mime_type, v_drive_row.mime_type, '')), ''), 'image/jpeg'),
        NULLIF(TRIM(COALESCE(p_caption, '')), ''),
        v_clean_op_id
    );

    INSERT INTO public.task_events (
        id, task_id, assignment_id, organization_id, event_type,
        actor_uid, actor_name, actor_role, comment, metadata
    ) VALUES (
        'tev_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        v_assignment.task_id, v_assignment.id, v_actor.organization_id, 'EVIDENCE_ATTACHED',
        v_actor.id, v_actor.display_name, v_actor.role,
        COALESCE(NULLIF(TRIM(COALESCE(p_caption, '')), ''), 'Evidencia fotográfica adjunta'),
        jsonb_build_object('evidence_id', v_ev_id, 'bytes', GREATEST(0, COALESCE(p_compressed_bytes, v_drive_row.byte_size, 0)))
    );

    v_res := jsonb_build_object(
        'evidence_id', v_ev_id,
        'task_id', v_assignment.task_id,
        'assignment_id', v_assignment.id,
        'drive_row_id', v_drive_row.id,
        'drive_file_id', v_drive_row.drive_file_id,
        'storage_path', v_final_path,
        'sha256_hash', v_final_sha,
        'idempotent_replay', FALSE
    );

    IF v_clean_op_id IS NOT NULL THEN
        INSERT INTO public.operation_ids (
            operation_id, op_type, actor_uid, organization_id, item_id, payload_sha256, result_json
        ) VALUES (
            v_clean_op_id, 'TASK_UPLOAD_EVIDENCE', v_actor.id, v_actor.organization_id,
            v_assignment.id, v_payload_sha, v_res
        ) ON CONFLICT (operation_id) DO NOTHING;
    END IF;

    RETURN v_res;
END;
$$;

-- ============================================================================
-- 5. HARDENED INVOICE/RECEPTION DELETIONS WITH TOMBSTONES & ATOMIC LOCKS
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_delete_reception_complete(
    p_invoice_id TEXT,
    p_reason TEXT DEFAULT '',
    p_actor_uid UUID DEFAULT NULL,
    p_operation_id TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_inv public.invoices%ROWTYPE;
    v_clean_reason TEXT := TRIM(COALESCE(p_reason, ''));
    v_clean_op_id TEXT := NULLIF(TRIM(COALESCE(p_operation_id, '')), '');
    v_payload_sha TEXT;
    v_existing_op_row public.operation_ids%ROWTYPE;
    v_pending_drive_ids TEXT[] := ARRAY[]::TEXT[];
    v_candidate_row_ids TEXT[] := ARRAY[]::TEXT[];
    v_raw_folder_rows JSONB := '[]'::jsonb;
    v_candidate_folders JSONB := '[]'::jsonb;
    v_storage_paths TEXT[] := ARRAY[]::TEXT[];
    v_photo_hashes TEXT[] := ARRAY[]::TEXT[];
    v_photo_ids TEXT[] := ARRAY[]::TEXT[];
    v_drive_ids_to_delete TEXT[] := ARRAY[]::TEXT[];
    v_unlinked_files TEXT[] := ARRAY[]::TEXT[];
    v_expected_docs INT := 0;
    v_linked_docs_found INT := 0;
    v_expects_pdf BOOLEAN := FALSE;
    v_expects_xml BOOLEAN := FALSE;
    v_pdf_linked BOOLEAN := FALSE;
    v_xml_linked BOOLEAN := FALSE;
    v_photo_total INT := 0;
    v_photo_linked INT := 0;
    v_drive_rows_deleted INT := 0;
    v_effective_uid UUID;
    v_row RECORD;
    v_still_referenced BOOLEAN;
    v_physical_verified BOOLEAN := TRUE;
    v_deleted_at TIMESTAMPTZ := NOW();
    v_audit_id TEXT := 'aud_' || replace(gen_random_uuid()::text, '-', '');
    v_result JSONB;
BEGIN
    IF COALESCE(auth.role(), '') = 'service_role' THEN
        v_effective_uid := p_actor_uid;
        IF v_effective_uid IS NULL THEN
            RAISE EXCEPTION 'Se requiere p_actor_uid cuando se invoca con service_role.';
        END IF;
        SELECT * INTO v_actor
        FROM public.users
        WHERE id = v_effective_uid AND active = TRUE AND status = 'ACTIVE' AND role = 'ADMIN';
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Solo un Administrador activo puede eliminar recepciones completas.';
        END IF;
    ELSE
        IF NOT public.current_staff_is_admin() THEN
            RAISE EXCEPTION 'Solo el Administrador puede eliminar recepciones completas.';
        END IF;
        IF p_actor_uid IS NOT NULL AND p_actor_uid IS DISTINCT FROM auth.uid() THEN
            RAISE EXCEPTION 'Suplantación detectada: p_actor_uid no coincide con el usuario autenticado.';
        END IF;
        SELECT * INTO v_actor
        FROM public.users
        WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE' AND role = 'ADMIN';
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Solo un Administrador activo puede eliminar recepciones completas.';
        END IF;
    END IF;

    IF LENGTH(v_clean_reason) < 4 THEN
        RAISE EXCEPTION 'El motivo de eliminación es obligatorio (mínimo 4 caracteres).';
    END IF;

    IF v_clean_op_id IS NOT NULL THEN
        v_payload_sha := encode(
            sha256(convert_to(jsonb_build_object('invoice_id', COALESCE(p_invoice_id, ''), 'op', 'DELETE_RECEPTION')::TEXT, 'UTF8')),
            'hex'
        );
        PERFORM pg_advisory_xact_lock(hashtext('op|' || v_actor.organization_id || '|' || v_clean_op_id));

        SELECT o.* INTO v_existing_op_row
        FROM public.operation_ids o
        LEFT JOIN public.users u ON u.id = o.actor_uid
        WHERE o.operation_id = v_clean_op_id
          AND COALESCE(o.organization_id, u.organization_id) = v_actor.organization_id;
        IF FOUND THEN
            IF v_existing_op_row.op_type IS DISTINCT FROM 'DELETE_RECEPTION'
               OR v_existing_op_row.invoice_id IS DISTINCT FROM p_invoice_id
               OR (v_existing_op_row.payload_sha256 IS NOT NULL AND v_existing_op_row.payload_sha256 IS DISTINCT FROM v_payload_sha) THEN
                RAISE EXCEPTION 'IDEMPOTENCY_CONFLICT: El operation_id % ya fue usado para otra factura u operación.', v_clean_op_id;
            END IF;

            SELECT COALESCE(array_agg(q.drive_file_id ORDER BY q.created_at), ARRAY[]::TEXT[])
            INTO v_pending_drive_ids
            FROM public.drive_deletion_queue q
            WHERE q.organization_id = v_actor.organization_id
              AND q.source_invoice_id = p_invoice_id
              AND q.status IN ('PENDING', 'FAILED');

            RETURN v_existing_op_row.result_json || jsonb_build_object(
                'idempotent_replay', TRUE,
                'drive_file_ids_to_delete', to_jsonb(COALESCE(v_pending_drive_ids, ARRAY[]::TEXT[]))
            );
        END IF;
    END IF;

    SELECT * INTO v_inv FROM public.invoices WHERE id = p_invoice_id FOR UPDATE;
    IF NOT FOUND THEN
        IF public.fn_is_entity_tombstoned(v_actor.organization_id, 'INVOICE', p_invoice_id) THEN
            SELECT COALESCE(array_agg(q.drive_file_id ORDER BY q.created_at), ARRAY[]::TEXT[])
            INTO v_pending_drive_ids
            FROM public.drive_deletion_queue q
            WHERE q.organization_id = v_actor.organization_id
              AND q.source_invoice_id = p_invoice_id
              AND q.status IN ('PENDING', 'FAILED');

            RETURN jsonb_build_object(
                'deleted', TRUE,
                'idempotent_replay', TRUE,
                'invoice_id', p_invoice_id,
                'folio', '',
                'drive_rows_deleted', 0,
                'drive_files_queued', COALESCE(array_length(v_pending_drive_ids, 1), 0),
                'drive_file_ids_to_delete', to_jsonb(COALESCE(v_pending_drive_ids, ARRAY[]::TEXT[])),
                'candidate_folders', '[]'::jsonb
            );
        END IF;
        RAISE EXCEPTION 'Recepción/factura no encontrada.';
    END IF;

    IF v_inv.organization_id IS DISTINCT FROM v_actor.organization_id THEN
        RAISE EXCEPTION 'La recepción no pertenece a la organización del usuario.';
    END IF;

    SELECT COALESCE(array_agg(DISTINCT path_val), ARRAY[]::TEXT[])
    INTO v_storage_paths
    FROM (
        SELECT NULLIF(v_inv.storage_pdf_path, '') AS path_val
        UNION ALL
        SELECT NULLIF(v_inv.storage_xml_path, '')
        UNION ALL
        SELECT NULLIF(d.storage_path, '') FROM public.invoice_documents d WHERE d.invoice_id = p_invoice_id
        UNION ALL
        SELECT NULLIF(e.storage_path, '') FROM public.evidence_photos e WHERE e.invoice_id = p_invoice_id
        UNION ALL
        SELECT NULLIF(e.thumbnail_storage_path, '') FROM public.evidence_photos e WHERE e.invoice_id = p_invoice_id
        UNION ALL
        SELECT NULLIF(inc.evidence_photo_uri, '') FROM public.incidents inc WHERE inc.invoice_id = p_invoice_id
        UNION ALL
        SELECT NULLIF(ra.evidence_storage_path, '') FROM public.reception_allocations ra WHERE ra.invoice_id = p_invoice_id
    ) s
    WHERE path_val IS NOT NULL;

    SELECT COALESCE(array_agg(DISTINCT NULLIF(TRIM(e.sha256_hash), '')), ARRAY[]::TEXT[])
    INTO v_photo_hashes
    FROM public.evidence_photos e
    WHERE e.invoice_id = p_invoice_id
      AND COALESCE(TRIM(e.sha256_hash), '') <> '';

    SELECT COALESCE(array_agg(DISTINCT NULLIF(TRIM(e.photo_id), '')), ARRAY[]::TEXT[])
    INTO v_photo_ids
    FROM public.evidence_photos e
    WHERE e.invoice_id = p_invoice_id
      AND COALESCE(TRIM(e.photo_id), '') <> '';

    SELECT COALESCE(array_agg(DISTINCT row_id), ARRAY[]::TEXT[])
    INTO v_candidate_row_ids
    FROM (
        SELECT df.id AS row_id FROM public.drive_files df
        WHERE df.organization_id = v_inv.organization_id
          AND (
              df.invoice_id = p_invoice_id
              OR df.reception_label LIKE ('%' || p_invoice_id)
              OR (COALESCE(TRIM(v_inv.file_sha256), '') <> '' AND df.sha256_hash = TRIM(v_inv.file_sha256))
              OR (COALESCE(TRIM(v_inv.xml_sha256), '') <> '' AND df.sha256_hash = TRIM(v_inv.xml_sha256))
              OR (array_length(v_photo_hashes, 1) IS NOT NULL AND df.sha256_hash = ANY(v_photo_hashes))
              OR (array_length(v_photo_ids, 1) IS NOT NULL AND df.category = 'EVIDENCIA_FOTO' AND split_part(df.file_name, '.', 1) = ANY(v_photo_ids))
          )
        UNION ALL
        SELECT v_inv.drive_pdf_file_id WHERE v_inv.drive_pdf_file_id IS NOT NULL
        UNION ALL
        SELECT v_inv.drive_xml_file_id WHERE v_inv.drive_xml_file_id IS NOT NULL
        UNION ALL
        SELECT d.drive_file_id FROM public.invoice_documents d WHERE d.invoice_id = p_invoice_id AND d.drive_file_id IS NOT NULL
        UNION ALL
        SELECT e.drive_file_id FROM public.evidence_photos e WHERE e.invoice_id = p_invoice_id AND e.drive_file_id IS NOT NULL
        UNION ALL
        SELECT substring(p_path FROM '^drive://([^/]+)')
        FROM unnest(v_storage_paths) AS p_path
        WHERE p_path LIKE 'drive://%'
    ) q
    WHERE row_id IS NOT NULL AND row_id <> '';

    v_expects_pdf := COALESCE(TRIM(v_inv.pdf_file_name), '') <> ''
        OR COALESCE(TRIM(v_inv.storage_pdf_path), '') <> ''
        OR v_inv.drive_pdf_file_id IS NOT NULL
        OR v_inv.source_type IN ('PDF', 'PDF_AND_XML')
        OR EXISTS (SELECT 1 FROM public.invoice_documents d WHERE d.invoice_id = p_invoice_id AND d.doc_kind = 'PDF');

    IF v_expects_pdf THEN
        v_expected_docs := v_expected_docs + 1;
        SELECT EXISTS (
            SELECT 1 FROM public.drive_files df
            WHERE df.organization_id = v_inv.organization_id
              AND COALESCE(TRIM(df.drive_file_id), '') <> ''
              AND (
                  df.id = v_inv.drive_pdf_file_id
                  OR df.drive_file_id = v_inv.drive_pdf_file_id
                  OR df.id = substring(COALESCE(v_inv.storage_pdf_path, '') FROM '^drive://([^/]+)')
                  OR (df.invoice_id = p_invoice_id AND df.category = 'FACTURA_PDF')
                  OR EXISTS (
                      SELECT 1 FROM public.invoice_documents d
                      WHERE d.invoice_id = p_invoice_id
                        AND d.doc_kind = 'PDF'
                        AND (d.drive_file_id = df.id OR d.drive_file_id = df.drive_file_id OR df.id = substring(d.storage_path FROM '^drive://([^/]+)'))
                  )
                  OR (COALESCE(TRIM(v_inv.file_sha256), '') <> '' AND df.sha256_hash = TRIM(v_inv.file_sha256) AND df.category = 'FACTURA_PDF')
              )
        ) INTO v_pdf_linked;

        IF v_pdf_linked THEN
            v_linked_docs_found := v_linked_docs_found + 1;
        ELSE
            v_unlinked_files := array_append(
                v_unlinked_files,
                'PDF (' || COALESCE(NULLIF(TRIM(v_inv.pdf_file_name), ''), v_inv.folio) || ') sin ID/vínculo activo en Drive/Supabase'
            );
        END IF;
    END IF;

    v_expects_xml := COALESCE(TRIM(v_inv.xml_file_name), '') <> ''
        OR COALESCE(TRIM(v_inv.storage_xml_path), '') <> ''
        OR v_inv.drive_xml_file_id IS NOT NULL
        OR v_inv.source_type IN ('XML_CFDI', 'PDF_AND_XML')
        OR EXISTS (SELECT 1 FROM public.invoice_documents d WHERE d.invoice_id = p_invoice_id AND d.doc_kind = 'XML');

    IF v_expects_xml THEN
        v_expected_docs := v_expected_docs + 1;
        SELECT EXISTS (
            SELECT 1 FROM public.drive_files df
            WHERE df.organization_id = v_inv.organization_id
              AND COALESCE(TRIM(df.drive_file_id), '') <> ''
              AND (
                  df.id = v_inv.drive_xml_file_id
                  OR df.drive_file_id = v_inv.drive_xml_file_id
                  OR df.id = substring(COALESCE(v_inv.storage_xml_path, '') FROM '^drive://([^/]+)')
                  OR (df.invoice_id = p_invoice_id AND df.category = 'FACTURA_XML')
                  OR EXISTS (
                      SELECT 1 FROM public.invoice_documents d
                      WHERE d.invoice_id = p_invoice_id
                        AND d.doc_kind = 'XML'
                        AND (d.drive_file_id = df.id OR d.drive_file_id = df.drive_file_id OR df.id = substring(d.storage_path FROM '^drive://([^/]+)'))
                  )
                  OR (COALESCE(TRIM(v_inv.xml_sha256), '') <> '' AND df.sha256_hash = TRIM(v_inv.xml_sha256) AND df.category = 'FACTURA_XML')
                  OR (v_inv.source_type = 'XML_CFDI' AND COALESCE(TRIM(v_inv.file_sha256), '') <> '' AND df.sha256_hash = TRIM(v_inv.file_sha256) AND df.category = 'FACTURA_XML')
              )
        ) INTO v_xml_linked;

        IF v_xml_linked THEN
            v_linked_docs_found := v_linked_docs_found + 1;
        ELSE
            v_unlinked_files := array_append(
                v_unlinked_files,
                'XML (' || COALESCE(NULLIF(TRIM(v_inv.xml_file_name), ''), v_inv.folio) || ') sin ID/vínculo activo en Drive/Supabase'
            );
        END IF;
    END IF;

    SELECT
        COUNT(*),
        COUNT(*) FILTER (
            WHERE EXISTS (
                SELECT 1 FROM public.drive_files df
                WHERE df.organization_id = v_inv.organization_id
                  AND COALESCE(TRIM(df.drive_file_id), '') <> ''
                  AND (
                      df.id = e.drive_file_id
                      OR df.drive_file_id = e.drive_file_id
                      OR df.id = substring(COALESCE(e.storage_path, '') FROM '^drive://([^/]+)')
                      OR (COALESCE(TRIM(e.sha256_hash), '') <> '' AND df.sha256_hash = TRIM(e.sha256_hash))
                  )
            )
        )
    INTO v_photo_total, v_photo_linked
    FROM public.evidence_photos e
    WHERE e.invoice_id = p_invoice_id;

    IF v_photo_total > 0 THEN
        v_expected_docs := v_expected_docs + v_photo_total;
        v_linked_docs_found := v_linked_docs_found + v_photo_linked;
        IF v_photo_linked < v_photo_total THEN
            v_unlinked_files := array_append(
                v_unlinked_files,
                (v_photo_total - v_photo_linked)::TEXT || ' fotografía(s) de evidencia sin vínculo activo en Drive/Supabase'
            );
        END IF;
    END IF;

    v_physical_verified := (COALESCE(array_length(v_unlinked_files, 1), 0) = 0);

    SELECT COALESCE(jsonb_agg(DISTINCT jsonb_build_object(
        'drive_folder_id', src.drive_folder_id,
        'folder_path', src.folder_path
    )), '[]'::jsonb)
    INTO v_raw_folder_rows
    FROM (
        SELECT df.drive_folder_id, df.folder_path
        FROM public.drive_files df
        WHERE df.organization_id = v_inv.organization_id
          AND df.category <> 'RESPALDO'
          AND (df.id = ANY(COALESCE(v_candidate_row_ids, ARRAY[]::TEXT[]))
               OR df.drive_file_id = ANY(COALESCE(v_candidate_row_ids, ARRAY[]::TEXT[])))
        UNION ALL
        SELECT fc.drive_folder_id, fc.folder_path
        FROM public.drive_folders_cache fc
        WHERE fc.organization_id = v_inv.organization_id
          AND (fc.folder_path LIKE ('%_' || p_invoice_id)
               OR fc.folder_path LIKE ('%_' || p_invoice_id || '/%'))
    ) src;

    INSERT INTO public.deleted_entity_tombstones (
        id, organization_id, entity_type, entity_id, deleted_by_uid, deleted_at, reason
    ) VALUES (
        'tmb_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        v_inv.organization_id,
        'INVOICE',
        p_invoice_id,
        v_actor.id,
        v_deleted_at,
        LEFT(v_clean_reason, 300)
    )
    ON CONFLICT (organization_id, entity_type, entity_id)
    DO UPDATE SET deleted_at = v_deleted_at, deleted_by_uid = EXCLUDED.deleted_by_uid, reason = EXCLUDED.reason;

    DELETE FROM public.invoices
    WHERE id = p_invoice_id
      AND organization_id = v_actor.organization_id;

    DELETE FROM public.notifications
    WHERE reference_id = p_invoice_id
      AND organization_id = v_inv.organization_id;

    DELETE FROM public.operation_ids o
    WHERE o.invoice_id = p_invoice_id
      AND COALESCE(o.organization_id, v_inv.organization_id) = v_inv.organization_id
      AND (v_clean_op_id IS NULL OR o.operation_id <> v_clean_op_id);

    IF array_length(v_candidate_row_ids, 1) IS NOT NULL THEN
        FOR v_row IN
            SELECT id, drive_file_id, organization_id
            FROM public.drive_files
            WHERE (id = ANY(v_candidate_row_ids) OR drive_file_id = ANY(v_candidate_row_ids))
              AND organization_id = v_inv.organization_id
            FOR UPDATE
        LOOP
            SELECT public.fn_is_drive_file_referenced(v_row.id, NULL) INTO v_still_referenced;

            IF NOT v_still_referenced THEN
                DELETE FROM public.drive_files
                WHERE id = v_row.id
                  AND organization_id = v_inv.organization_id;
                v_drive_rows_deleted := v_drive_rows_deleted + 1;

                IF v_row.drive_file_id IS NOT NULL AND v_row.drive_file_id <> '' THEN
                    IF NOT public.fn_is_drive_file_referenced(NULL, v_row.drive_file_id) THEN
                        INSERT INTO public.drive_deletion_queue (
                            id, drive_file_id, drive_row_id, organization_id,
                            source_invoice_id, source_folio, reason,
                            requested_by_uid, requested_by_name, status, next_retry_at
                        ) VALUES (
                            'ddq_' || replace(gen_random_uuid()::text, '-', ''),
                            v_row.drive_file_id,
                            v_row.id,
                            v_inv.organization_id,
                            p_invoice_id,
                            v_inv.folio,
                            v_clean_reason,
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
            END IF;
        END LOOP;
    END IF;

    v_candidate_folders := public.fn_collect_invoice_candidate_folders(v_inv.organization_id, v_raw_folder_rows);

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, metadata, summary, organization_id, created_at
    ) VALUES (
        v_audit_id,
        'RECEPTION_DELETED',
        v_actor.id,
        v_actor.display_name,
        v_actor.role,
        'invoices',
        p_invoice_id,
        v_clean_reason,
        jsonb_build_object(
            'folio', v_inv.folio,
            'supplier_name', v_inv.supplier_name,
            'previous_status', v_inv.status,
            'expected_documents_count', v_expected_docs,
            'linked_drive_files_found', v_linked_docs_found,
            'unlinked_files', to_jsonb(COALESCE(v_unlinked_files, ARRAY[]::TEXT[])),
            'physical_deletion_verified', v_physical_verified,
            'drive_rows_deleted', v_drive_rows_deleted,
            'drive_files_queued', COALESCE(array_length(v_drive_ids_to_delete, 1), 0),
            'candidate_folders_count', jsonb_array_length(v_candidate_folders),
            'deleted_at_utc', to_char(v_deleted_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"'),
            'operation_id', v_clean_op_id
        ),
        'Usuario ' || v_actor.display_name || ' (' || v_actor.role || ') eliminó recepción folio ' ||
            v_inv.folio || ' (' || v_inv.supplier_name || ', estado ' || v_inv.status ||
            ', fecha ' || to_char(v_deleted_at AT TIME ZONE 'UTC', 'YYYY-MM-DD HH24:MI:SS "UTC"') ||
            ', drive_rows_deleted=' || v_drive_rows_deleted ||
            ', drive_files_queued=' || COALESCE(array_length(v_drive_ids_to_delete, 1), 0) ||
            CASE WHEN array_length(v_unlinked_files, 1) IS NOT NULL
                 THEN ', AVISO_VINCULO=' || array_to_string(v_unlinked_files, '; ')
                 ELSE '' END ||
            '). Motivo: ' || LEFT(v_clean_reason, 200),
        v_inv.organization_id,
        v_deleted_at
    );

    v_result := jsonb_build_object(
        'deleted', TRUE,
        'idempotent_replay', FALSE,
        'invoice_id', p_invoice_id,
        'folio', v_inv.folio,
        'audit_id', v_audit_id,
        'expected_documents_count', v_expected_docs,
        'linked_drive_files_found', v_linked_docs_found,
        'unlinked_files', to_jsonb(COALESCE(v_unlinked_files, ARRAY[]::TEXT[])),
        'linking_warnings', to_jsonb(COALESCE(v_unlinked_files, ARRAY[]::TEXT[])),
        'physical_deletion_verified', v_physical_verified,
        'drive_rows_deleted', v_drive_rows_deleted,
        'drive_files_queued', COALESCE(array_length(v_drive_ids_to_delete, 1), 0),
        'drive_file_ids_to_delete', to_jsonb(COALESCE(v_drive_ids_to_delete, ARRAY[]::TEXT[])),
        'storage_paths_deleted', to_jsonb(COALESCE(v_storage_paths, ARRAY[]::TEXT[])),
        'candidate_folders', v_candidate_folders
    );

    IF v_clean_op_id IS NOT NULL THEN
        INSERT INTO public.operation_ids (
            operation_id, op_type, actor_uid, organization_id, invoice_id, payload_sha256, result_json
        ) VALUES (
            v_clean_op_id, 'DELETE_RECEPTION', v_actor.id, v_inv.organization_id, p_invoice_id, v_payload_sha, v_result
        ) ON CONFLICT (operation_id) DO NOTHING;
    END IF;

    RETURN v_result;
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_delete_unstarted_invoice(
    p_invoice_id TEXT,
    p_reason TEXT DEFAULT '',
    p_actor_uid UUID DEFAULT NULL,
    p_operation_id TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_inv public.invoices%ROWTYPE;
    v_clean_reason TEXT := TRIM(COALESCE(p_reason, ''));
    v_clean_op_id TEXT := NULLIF(TRIM(COALESCE(p_operation_id, '')), '');
    v_payload_sha TEXT;
    v_existing_op_row public.operation_ids%ROWTYPE;
    v_pending_drive_ids TEXT[] := ARRAY[]::TEXT[];
    v_mov_count INT := 0;
    v_candidate_row_ids TEXT[] := ARRAY[]::TEXT[];
    v_raw_folder_rows JSONB := '[]'::jsonb;
    v_candidate_folders JSONB := '[]'::jsonb;
    v_drive_ids_to_delete TEXT[] := ARRAY[]::TEXT[];
    v_storage_paths TEXT[] := ARRAY[]::TEXT[];
    v_unlinked_files TEXT[] := ARRAY[]::TEXT[];
    v_expected_docs INT := 0;
    v_linked_docs_found INT := 0;
    v_expects_pdf BOOLEAN := FALSE;
    v_expects_xml BOOLEAN := FALSE;
    v_pdf_linked BOOLEAN := FALSE;
    v_xml_linked BOOLEAN := FALSE;
    v_drive_rows_deleted INT := 0;
    v_effective_uid UUID;
    v_row RECORD;
    v_still_referenced BOOLEAN;
    v_physical_verified BOOLEAN := TRUE;
    v_deleted_at TIMESTAMPTZ := NOW();
    v_audit_id TEXT := 'aud_' || replace(gen_random_uuid()::text, '-', '');
    v_result JSONB;
BEGIN
    IF COALESCE(auth.role(), '') = 'service_role' THEN
        v_effective_uid := p_actor_uid;
        IF v_effective_uid IS NULL THEN
            RAISE EXCEPTION 'Se requiere p_actor_uid cuando se invoca con service_role.';
        END IF;
        SELECT * INTO v_actor
        FROM public.users
        WHERE id = v_effective_uid
          AND active = TRUE
          AND status = 'ACTIVE'
          AND role IN ('ADMIN', 'SUPERVISOR');
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Solo Supervisor o Administrador activos pueden eliminar facturas sin recepción iniciada.';
        END IF;
    ELSE
        IF NOT public.current_staff_is_supervisor_or_admin() THEN
            RAISE EXCEPTION 'Solo Supervisor o Administrador pueden eliminar facturas sin recepción iniciada.';
        END IF;
        IF p_actor_uid IS NOT NULL AND p_actor_uid IS DISTINCT FROM auth.uid() THEN
            RAISE EXCEPTION 'Suplantación detectada: p_actor_uid no coincide con el usuario autenticado.';
        END IF;
        SELECT * INTO v_actor
        FROM public.users
        WHERE id = auth.uid()
          AND active = TRUE
          AND status = 'ACTIVE'
          AND role IN ('ADMIN', 'SUPERVISOR');
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Solo Supervisor o Administrador activos pueden eliminar facturas sin recepción iniciada.';
        END IF;
    END IF;

    IF LENGTH(v_clean_reason) < 4 THEN
        RAISE EXCEPTION 'El motivo de eliminación es obligatorio (mínimo 4 caracteres).';
    END IF;

    IF v_clean_op_id IS NOT NULL THEN
        v_payload_sha := encode(
            sha256(convert_to(jsonb_build_object('invoice_id', COALESCE(p_invoice_id, ''), 'op', 'DELETE_UNSTARTED_INVOICE')::TEXT, 'UTF8')),
            'hex'
        );
        PERFORM pg_advisory_xact_lock(hashtext('op|' || v_actor.organization_id || '|' || v_clean_op_id));

        SELECT o.* INTO v_existing_op_row
        FROM public.operation_ids o
        LEFT JOIN public.users u ON u.id = o.actor_uid
        WHERE o.operation_id = v_clean_op_id
          AND COALESCE(o.organization_id, u.organization_id) = v_actor.organization_id;
        IF FOUND THEN
            IF v_existing_op_row.op_type IS DISTINCT FROM 'DELETE_UNSTARTED_INVOICE'
               OR v_existing_op_row.invoice_id IS DISTINCT FROM p_invoice_id
               OR (v_existing_op_row.payload_sha256 IS NOT NULL AND v_existing_op_row.payload_sha256 IS DISTINCT FROM v_payload_sha) THEN
                RAISE EXCEPTION 'IDEMPOTENCY_CONFLICT: El operation_id % ya fue usado para otra factura u operación.', v_clean_op_id;
            END IF;

            SELECT COALESCE(array_agg(q.drive_file_id ORDER BY q.created_at), ARRAY[]::TEXT[])
            INTO v_pending_drive_ids
            FROM public.drive_deletion_queue q
            WHERE q.organization_id = v_actor.organization_id
              AND q.source_invoice_id = p_invoice_id
              AND q.status IN ('PENDING', 'FAILED');

            RETURN v_existing_op_row.result_json || jsonb_build_object(
                'idempotent_replay', TRUE,
                'drive_file_ids_to_delete', to_jsonb(COALESCE(v_pending_drive_ids, ARRAY[]::TEXT[]))
            );
        END IF;
    END IF;

    SELECT * INTO v_inv FROM public.invoices WHERE id = p_invoice_id FOR UPDATE;
    IF NOT FOUND THEN
        IF public.fn_is_entity_tombstoned(v_actor.organization_id, 'INVOICE', p_invoice_id) THEN
            SELECT COALESCE(array_agg(q.drive_file_id ORDER BY q.created_at), ARRAY[]::TEXT[])
            INTO v_pending_drive_ids
            FROM public.drive_deletion_queue q
            WHERE q.organization_id = v_actor.organization_id
              AND q.source_invoice_id = p_invoice_id
              AND q.status IN ('PENDING', 'FAILED');

            RETURN jsonb_build_object(
                'deleted', TRUE,
                'idempotent_replay', TRUE,
                'invoice_id', p_invoice_id,
                'folio', '',
                'drive_rows_deleted', 0,
                'drive_files_queued', COALESCE(array_length(v_pending_drive_ids, 1), 0),
                'drive_file_ids_to_delete', to_jsonb(COALESCE(v_pending_drive_ids, ARRAY[]::TEXT[])),
                'candidate_folders', '[]'::jsonb
            );
        END IF;
        RAISE EXCEPTION 'Factura no encontrada.';
    END IF;

    IF v_inv.organization_id IS DISTINCT FROM v_actor.organization_id THEN
        RAISE EXCEPTION 'La factura no pertenece a la organización del usuario.';
    END IF;

    SELECT COUNT(*) INTO v_mov_count FROM public.reception_movements WHERE invoice_id = p_invoice_id;
    IF v_mov_count > 0
       OR COALESCE(v_inv.reviewed_codes, 0) > 0
       OR COALESCE(v_inv.total_received_pieces, 0) > 0
       OR v_inv.started_at IS NOT NULL
       OR v_inv.status NOT IN ('PENDING_VALIDATION', 'PENDING_RECEPTION') THEN
        RAISE EXCEPTION 'Solo se pueden eliminar facturas sin recepción iniciada.';
    END IF;

    SELECT COALESCE(array_agg(DISTINCT path_val), ARRAY[]::TEXT[])
    INTO v_storage_paths
    FROM (
        SELECT NULLIF(v_inv.storage_pdf_path, '') AS path_val
        UNION ALL
        SELECT NULLIF(v_inv.storage_xml_path, '')
        UNION ALL
        SELECT NULLIF(d.storage_path, '') FROM public.invoice_documents d WHERE d.invoice_id = p_invoice_id
    ) s
    WHERE path_val IS NOT NULL;

    SELECT COALESCE(array_agg(DISTINCT row_id), ARRAY[]::TEXT[])
    INTO v_candidate_row_ids
    FROM (
        SELECT df.id AS row_id FROM public.drive_files df
        WHERE df.organization_id = v_inv.organization_id
          AND (
              df.invoice_id = p_invoice_id
              OR df.reception_label LIKE ('%' || p_invoice_id)
              OR (COALESCE(TRIM(v_inv.file_sha256), '') <> '' AND df.sha256_hash = TRIM(v_inv.file_sha256))
              OR (COALESCE(TRIM(v_inv.xml_sha256), '') <> '' AND df.sha256_hash = TRIM(v_inv.xml_sha256))
          )
        UNION ALL
        SELECT v_inv.drive_pdf_file_id WHERE v_inv.drive_pdf_file_id IS NOT NULL
        UNION ALL
        SELECT v_inv.drive_xml_file_id WHERE v_inv.drive_xml_file_id IS NOT NULL
        UNION ALL
        SELECT d.drive_file_id FROM public.invoice_documents d WHERE d.invoice_id = p_invoice_id AND d.drive_file_id IS NOT NULL
        UNION ALL
        SELECT substring(p_path FROM '^drive://([^/]+)')
        FROM unnest(v_storage_paths) AS p_path
        WHERE p_path LIKE 'drive://%'
    ) q
    WHERE row_id IS NOT NULL AND row_id <> '';

    v_expects_pdf := COALESCE(TRIM(v_inv.pdf_file_name), '') <> ''
        OR COALESCE(TRIM(v_inv.storage_pdf_path), '') <> ''
        OR v_inv.drive_pdf_file_id IS NOT NULL
        OR v_inv.source_type IN ('PDF', 'PDF_AND_XML')
        OR EXISTS (SELECT 1 FROM public.invoice_documents d WHERE d.invoice_id = p_invoice_id AND d.doc_kind = 'PDF');

    IF v_expects_pdf THEN
        v_expected_docs := v_expected_docs + 1;
        SELECT EXISTS (
            SELECT 1 FROM public.drive_files df
            WHERE df.organization_id = v_inv.organization_id
              AND COALESCE(TRIM(df.drive_file_id), '') <> ''
              AND (
                  df.id = v_inv.drive_pdf_file_id
                  OR df.drive_file_id = v_inv.drive_pdf_file_id
                  OR df.id = substring(COALESCE(v_inv.storage_pdf_path, '') FROM '^drive://([^/]+)')
                  OR (df.invoice_id = p_invoice_id AND df.category = 'FACTURA_PDF')
                  OR EXISTS (
                      SELECT 1 FROM public.invoice_documents d
                      WHERE d.invoice_id = p_invoice_id
                        AND d.doc_kind = 'PDF'
                        AND (d.drive_file_id = df.id OR d.drive_file_id = df.drive_file_id OR df.id = substring(d.storage_path FROM '^drive://([^/]+)'))
                  )
                  OR (COALESCE(TRIM(v_inv.file_sha256), '') <> '' AND df.sha256_hash = TRIM(v_inv.file_sha256) AND df.category = 'FACTURA_PDF')
              )
        ) INTO v_pdf_linked;

        IF v_pdf_linked THEN
            v_linked_docs_found := v_linked_docs_found + 1;
        ELSE
            v_unlinked_files := array_append(
                v_unlinked_files,
                'PDF (' || COALESCE(NULLIF(TRIM(v_inv.pdf_file_name), ''), v_inv.folio) || ') sin ID/vínculo activo en Drive/Supabase'
            );
        END IF;
    END IF;

    v_expects_xml := COALESCE(TRIM(v_inv.xml_file_name), '') <> ''
        OR COALESCE(TRIM(v_inv.storage_xml_path), '') <> ''
        OR v_inv.drive_xml_file_id IS NOT NULL
        OR v_inv.source_type IN ('XML_CFDI', 'PDF_AND_XML')
        OR EXISTS (SELECT 1 FROM public.invoice_documents d WHERE d.invoice_id = p_invoice_id AND d.doc_kind = 'XML');

    IF v_expects_xml THEN
        v_expected_docs := v_expected_docs + 1;
        SELECT EXISTS (
            SELECT 1 FROM public.drive_files df
            WHERE df.organization_id = v_inv.organization_id
              AND COALESCE(TRIM(df.drive_file_id), '') <> ''
              AND (
                  df.id = v_inv.drive_xml_file_id
                  OR df.drive_file_id = v_inv.drive_xml_file_id
                  OR df.id = substring(COALESCE(v_inv.storage_xml_path, '') FROM '^drive://([^/]+)')
                  OR (df.invoice_id = p_invoice_id AND df.category = 'FACTURA_XML')
                  OR EXISTS (
                      SELECT 1 FROM public.invoice_documents d
                      WHERE d.invoice_id = p_invoice_id
                        AND d.doc_kind = 'XML'
                        AND (d.drive_file_id = df.id OR d.drive_file_id = df.drive_file_id OR df.id = substring(d.storage_path FROM '^drive://([^/]+)'))
                  )
                  OR (COALESCE(TRIM(v_inv.xml_sha256), '') <> '' AND df.sha256_hash = TRIM(v_inv.xml_sha256) AND df.category = 'FACTURA_XML')
                  OR (v_inv.source_type = 'XML_CFDI' AND COALESCE(TRIM(v_inv.file_sha256), '') <> '' AND df.sha256_hash = TRIM(v_inv.file_sha256) AND df.category = 'FACTURA_XML')
              )
        ) INTO v_xml_linked;

        IF v_xml_linked THEN
            v_linked_docs_found := v_linked_docs_found + 1;
        ELSE
            v_unlinked_files := array_append(
                v_unlinked_files,
                'XML (' || COALESCE(NULLIF(TRIM(v_inv.xml_file_name), ''), v_inv.folio) || ') sin ID/vínculo activo en Drive/Supabase'
            );
        END IF;
    END IF;

    v_physical_verified := (COALESCE(array_length(v_unlinked_files, 1), 0) = 0);

    SELECT COALESCE(jsonb_agg(DISTINCT jsonb_build_object(
        'drive_folder_id', src.drive_folder_id,
        'folder_path', src.folder_path
    )), '[]'::jsonb)
    INTO v_raw_folder_rows
    FROM (
        SELECT df.drive_folder_id, df.folder_path
        FROM public.drive_files df
        WHERE df.organization_id = v_inv.organization_id
          AND df.category <> 'RESPALDO'
          AND (df.id = ANY(COALESCE(v_candidate_row_ids, ARRAY[]::TEXT[]))
               OR df.drive_file_id = ANY(COALESCE(v_candidate_row_ids, ARRAY[]::TEXT[])))
        UNION ALL
        SELECT fc.drive_folder_id, fc.folder_path
        FROM public.drive_folders_cache fc
        WHERE fc.organization_id = v_inv.organization_id
          AND (fc.folder_path LIKE ('%_' || p_invoice_id)
               OR fc.folder_path LIKE ('%_' || p_invoice_id || '/%'))
    ) src;

    INSERT INTO public.deleted_entity_tombstones (
        id, organization_id, entity_type, entity_id, deleted_by_uid, deleted_at, reason
    ) VALUES (
        'tmb_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        v_inv.organization_id,
        'INVOICE',
        p_invoice_id,
        v_actor.id,
        v_deleted_at,
        LEFT(v_clean_reason, 300)
    )
    ON CONFLICT (organization_id, entity_type, entity_id)
    DO UPDATE SET deleted_at = v_deleted_at, deleted_by_uid = EXCLUDED.deleted_by_uid, reason = EXCLUDED.reason;

    DELETE FROM public.invoices
    WHERE id = p_invoice_id
      AND organization_id = v_actor.organization_id;

    DELETE FROM public.notifications
    WHERE reference_id = p_invoice_id
      AND organization_id = v_inv.organization_id;

    DELETE FROM public.operation_ids o
    WHERE o.invoice_id = p_invoice_id
      AND COALESCE(o.organization_id, v_inv.organization_id) = v_inv.organization_id
      AND (v_clean_op_id IS NULL OR o.operation_id <> v_clean_op_id);

    IF array_length(v_candidate_row_ids, 1) IS NOT NULL THEN
        FOR v_row IN
            SELECT id, drive_file_id, organization_id
            FROM public.drive_files
            WHERE (id = ANY(v_candidate_row_ids) OR drive_file_id = ANY(v_candidate_row_ids))
              AND organization_id = v_inv.organization_id
            FOR UPDATE
        LOOP
            SELECT public.fn_is_drive_file_referenced(v_row.id, NULL) INTO v_still_referenced;
            IF NOT v_still_referenced THEN
                DELETE FROM public.drive_files
                WHERE id = v_row.id
                  AND organization_id = v_inv.organization_id;
                v_drive_rows_deleted := v_drive_rows_deleted + 1;

                IF v_row.drive_file_id IS NOT NULL AND v_row.drive_file_id <> '' THEN
                    IF NOT public.fn_is_drive_file_referenced(NULL, v_row.drive_file_id) THEN
                        INSERT INTO public.drive_deletion_queue (
                            id, drive_file_id, drive_row_id, organization_id,
                            source_invoice_id, source_folio, reason,
                            requested_by_uid, requested_by_name, status, next_retry_at
                        ) VALUES (
                            'ddq_' || replace(gen_random_uuid()::text, '-', ''),
                            v_row.drive_file_id,
                            v_row.id,
                            v_inv.organization_id,
                            p_invoice_id,
                            v_inv.folio,
                            v_clean_reason,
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
            END IF;
        END LOOP;
    END IF;

    v_candidate_folders := public.fn_collect_invoice_candidate_folders(v_inv.organization_id, v_raw_folder_rows);

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, metadata, summary, organization_id, created_at
    ) VALUES (
        v_audit_id,
        'INVOICE_DELETED',
        v_actor.id,
        v_actor.display_name,
        v_actor.role,
        'invoices',
        p_invoice_id,
        v_clean_reason,
        jsonb_build_object(
            'folio', v_inv.folio,
            'supplier_name', v_inv.supplier_name,
            'previous_status', v_inv.status,
            'expected_documents_count', v_expected_docs,
            'linked_drive_files_found', v_linked_docs_found,
            'unlinked_files', to_jsonb(COALESCE(v_unlinked_files, ARRAY[]::TEXT[])),
            'physical_deletion_verified', v_physical_verified,
            'drive_rows_deleted', v_drive_rows_deleted,
            'drive_files_queued', COALESCE(array_length(v_drive_ids_to_delete, 1), 0),
            'candidate_folders_count', jsonb_array_length(v_candidate_folders),
            'deleted_at_utc', to_char(v_deleted_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"'),
            'operation_id', v_clean_op_id
        ),
        'Usuario ' || v_actor.display_name || ' (' || v_actor.role || ') eliminó factura sin recepción iniciada folio ' ||
            v_inv.folio || ' (' || v_inv.supplier_name || ', fecha ' ||
            to_char(v_deleted_at AT TIME ZONE 'UTC', 'YYYY-MM-DD HH24:MI:SS "UTC"') ||
            ', drive_rows_deleted=' || v_drive_rows_deleted ||
            ', drive_files_queued=' || COALESCE(array_length(v_drive_ids_to_delete, 1), 0) ||
            CASE WHEN array_length(v_unlinked_files, 1) IS NOT NULL
                 THEN ', AVISO_VINCULO=' || array_to_string(v_unlinked_files, '; ')
                 ELSE '' END ||
            '). Motivo: ' || LEFT(v_clean_reason, 200),
        v_inv.organization_id,
        v_deleted_at
    );

    v_result := jsonb_build_object(
        'deleted', TRUE,
        'idempotent_replay', FALSE,
        'invoice_id', p_invoice_id,
        'folio', v_inv.folio,
        'audit_id', v_audit_id,
        'expected_documents_count', v_expected_docs,
        'linked_drive_files_found', v_linked_docs_found,
        'unlinked_files', to_jsonb(COALESCE(v_unlinked_files, ARRAY[]::TEXT[])),
        'linking_warnings', to_jsonb(COALESCE(v_unlinked_files, ARRAY[]::TEXT[])),
        'physical_deletion_verified', v_physical_verified,
        'drive_rows_deleted', v_drive_rows_deleted,
        'drive_files_queued', COALESCE(array_length(v_drive_ids_to_delete, 1), 0),
        'drive_file_ids_to_delete', to_jsonb(COALESCE(v_drive_ids_to_delete, ARRAY[]::TEXT[])),
        'storage_paths_deleted', to_jsonb(COALESCE(v_storage_paths, ARRAY[]::TEXT[])),
        'candidate_folders', v_candidate_folders
    );

    IF v_clean_op_id IS NOT NULL THEN
        INSERT INTO public.operation_ids (
            operation_id, op_type, actor_uid, organization_id, invoice_id, payload_sha256, result_json
        ) VALUES (
            v_clean_op_id, 'DELETE_UNSTARTED_INVOICE', v_actor.id, v_inv.organization_id, p_invoice_id, v_payload_sha, v_result
        ) ON CONFLICT (operation_id) DO NOTHING;
    END IF;

    RETURN v_result;
END;
$$;

-- ============================================================================
-- 6. DRIVE FOLDER CLEANUP OVERLOAD FIX & REVIEW RECOVERY
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_claim_drive_folder_cleanup_batch(
    p_org_id TEXT,
    p_drive_folder_ids TEXT[] DEFAULT NULL,
    p_limit INT DEFAULT 100,
    p_force BOOLEAN DEFAULT FALSE,
    p_actor_uid UUID DEFAULT NULL,
    p_mode TEXT DEFAULT 'AUTO',
    p_quiet_window_seconds INT DEFAULT 120,
    p_self_cleanup_invoice_id TEXT DEFAULT NULL
)
RETURNS TABLE (
    id TEXT,
    drive_folder_id TEXT,
    folder_path TEXT,
    folder_name TEXT,
    parent_drive_id TEXT,
    depth INT,
    source_invoice_id TEXT,
    source_folio TEXT,
    reason TEXT,
    retry_count INT,
    can_delete BOOLEAN,
    manual_review BOOLEAN,
    defer_reason TEXT
)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_rec public.drive_folder_deletion_queue%ROWTYPE;
    v_clean_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_mode TEXT := CASE WHEN UPPER(TRIM(COALESCE(p_mode, 'AUTO'))) = 'ADMIN_CONFIRMED' THEN 'ADMIN_CONFIRMED' ELSE 'AUTO' END;
    v_db_referenced BOOLEAN;
    v_has_pending_files BOOLEAN;
    v_write_check JSONB;
    v_has_cache_lock BOOLEAN;
    v_has_trusted_provenance BOOLEAN;
    v_is_dedicated_leaf BOOLEAN;
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_claim_drive_folder_cleanup_batch solo puede invocarse desde el servidor (service_role).';
    END IF;

    IF v_clean_org_id IS NULL THEN
        RAISE EXCEPTION 'Se requiere p_org_id.';
    END IF;

    IF p_actor_uid IS NULL THEN
        RAISE EXCEPTION 'Se requiere p_actor_uid.';
    END IF;

    SELECT * INTO v_actor
    FROM public.users
    WHERE id = p_actor_uid
      AND active = TRUE
      AND status = 'ACTIVE'
      AND (
          (v_mode = 'ADMIN_CONFIRMED' AND role = 'ADMIN')
          OR (v_mode = 'AUTO' AND role IN ('ADMIN', 'SUPERVISOR'))
      );
    IF NOT FOUND OR v_actor.organization_id IS DISTINCT FROM v_clean_org_id THEN
        RAISE EXCEPTION 'Acceso denegado: usuario no autorizado para procesar cola de carpetas en esta organización.';
    END IF;

    FOR v_rec IN
        SELECT q.*
        FROM public.drive_folder_deletion_queue q
        WHERE q.organization_id = v_clean_org_id
          AND (
              q.status IN ('PENDING', 'FAILED', 'IN_PROGRESS')
              OR (v_mode = 'ADMIN_CONFIRMED' AND q.status = 'MANUAL_REVIEW'
                  AND p_drive_folder_ids IS NOT NULL AND q.drive_folder_id = ANY(p_drive_folder_ids))
          )
          AND (
              p_drive_folder_ids IS NULL
              OR array_length(p_drive_folder_ids, 1) IS NULL
              OR q.drive_folder_id = ANY(p_drive_folder_ids)
          )
          AND (
              p_force = TRUE
              OR q.next_retry_at <= NOW()
              OR (q.status = 'IN_PROGRESS' AND q.updated_at < NOW() - INTERVAL '2 minutes')
          )
        ORDER BY q.depth DESC, LENGTH(q.folder_path) DESC, q.created_at ASC
        LIMIT LEAST(GREATEST(COALESCE(p_limit, 100), 1), 200)
        FOR UPDATE SKIP LOCKED
    LOOP
        IF public.fn_is_protected_matherram_folder_path(v_rec.folder_path) OR v_rec.depth < 2 THEN
            UPDATE public.drive_folder_deletion_queue q
            SET status = 'SKIPPED',
                last_error = 'Carpeta principal de MATHERRAM protegida',
                completed_at = NOW(),
                updated_at = NOW()
            WHERE q.id = v_rec.id AND q.organization_id = v_clean_org_id;

            id := v_rec.id; drive_folder_id := v_rec.drive_folder_id; folder_path := v_rec.folder_path;
            folder_name := v_rec.folder_name; parent_drive_id := v_rec.parent_drive_id; depth := v_rec.depth;
            source_invoice_id := v_rec.source_invoice_id; source_folio := v_rec.source_folio;
            reason := v_rec.reason; retry_count := v_rec.retry_count;
            can_delete := FALSE; manual_review := FALSE;
            defer_reason := 'Carpeta principal de MATHERRAM protegida';
            RETURN NEXT;
            CONTINUE;
        END IF;

        v_db_referenced := public.fn_is_drive_folder_referenced_in_db(v_clean_org_id, v_rec.drive_folder_id, v_rec.folder_path);
        IF v_db_referenced THEN
            UPDATE public.drive_folder_deletion_queue q
            SET status = 'SKIPPED',
                last_error = 'Conservada porque aún tiene documentos o facturas vinculadas',
                completed_at = NOW(),
                updated_at = NOW()
            WHERE q.id = v_rec.id AND q.organization_id = v_clean_org_id;

            id := v_rec.id; drive_folder_id := v_rec.drive_folder_id; folder_path := v_rec.folder_path;
            folder_name := v_rec.folder_name; parent_drive_id := v_rec.parent_drive_id; depth := v_rec.depth;
            source_invoice_id := v_rec.source_invoice_id; source_folio := v_rec.source_folio;
            reason := v_rec.reason; retry_count := v_rec.retry_count;
            can_delete := FALSE; manual_review := FALSE;
            defer_reason := 'Conservada porque aún tiene documentos o facturas vinculadas';
            RETURN NEXT;
            CONTINUE;
        END IF;

        SELECT (
            v_rec.source_invoice_id IS NOT NULL AND EXISTS (
                SELECT 1 FROM public.drive_deletion_queue dq
                WHERE dq.organization_id = v_clean_org_id
                  AND dq.source_invoice_id = v_rec.source_invoice_id
                  AND dq.status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
            )
        ) INTO v_has_pending_files;

        IF v_has_pending_files THEN
            UPDATE public.drive_folder_deletion_queue q
            SET status = 'FAILED',
                last_error = 'En espera de confirmar que los archivos se eliminaron de Drive',
                next_retry_at = NOW() + INTERVAL '15 seconds',
                updated_at = NOW()
            WHERE q.id = v_rec.id AND q.organization_id = v_clean_org_id;

            id := v_rec.id; drive_folder_id := v_rec.drive_folder_id; folder_path := v_rec.folder_path;
            folder_name := v_rec.folder_name; parent_drive_id := v_rec.parent_drive_id; depth := v_rec.depth;
            source_invoice_id := v_rec.source_invoice_id; source_folio := v_rec.source_folio;
            reason := v_rec.reason; retry_count := v_rec.retry_count;
            can_delete := FALSE; manual_review := FALSE;
            defer_reason := 'Aún hay archivos pendientes de eliminar para esta recepción';
            RETURN NEXT;
            CONTINUE;
        END IF;

        v_write_check := public.fn_has_active_or_recent_folder_write(
            v_clean_org_id,
            v_rec.drive_folder_id,
            v_rec.folder_path,
            v_rec.source_invoice_id,
            p_quiet_window_seconds,
            p_self_cleanup_invoice_id,
            FALSE
        );
        IF COALESCE((v_write_check->>'blocked')::boolean, TRUE) THEN
            UPDATE public.drive_folder_deletion_queue q
            SET status = 'MANUAL_REVIEW',
                manual_review_required = TRUE,
                review_reason = COALESCE(v_write_check->>'reason', 'Tuvo actividad reciente; conservada para revisión'),
                last_error = COALESCE(v_write_check->>'reason', 'Tuvo actividad reciente; conservada para revisión'),
                completed_at = NULL,
                updated_at = NOW()
            WHERE q.id = v_rec.id AND q.organization_id = v_clean_org_id;

            id := v_rec.id; drive_folder_id := v_rec.drive_folder_id; folder_path := v_rec.folder_path;
            folder_name := v_rec.folder_name; parent_drive_id := v_rec.parent_drive_id; depth := v_rec.depth;
            source_invoice_id := v_rec.source_invoice_id; source_folio := v_rec.source_folio;
            reason := v_rec.reason; retry_count := v_rec.retry_count;
            can_delete := FALSE; manual_review := TRUE;
            defer_reason := COALESCE(v_write_check->>'reason', 'Tuvo actividad reciente; conservada para revisión');
            RETURN NEXT;
            CONTINUE;
        END IF;

        SELECT EXISTS (
            SELECT 1 FROM public.drive_folders_cache fc
            WHERE fc.organization_id = v_clean_org_id
              AND (fc.drive_folder_id = v_rec.drive_folder_id OR fc.folder_path = v_rec.folder_path)
        ) INTO v_has_cache_lock;

        v_is_dedicated_leaf := public.fn_is_dedicated_leaf_folder_path(v_rec.folder_path, v_rec.source_invoice_id);

        v_has_trusted_provenance := v_has_cache_lock OR (
            v_is_dedicated_leaf AND (
                (
                    NULLIF(TRIM(COALESCE(v_rec.source_invoice_id, '')), '') IS NOT NULL
                    AND (
                        EXISTS (
                            SELECT 1 FROM public.deleted_entity_tombstones det
                            WHERE det.organization_id = v_clean_org_id AND det.entity_id = v_rec.source_invoice_id
                        )
                        OR EXISTS (
                            SELECT 1 FROM public.drive_deletion_queue dq
                            WHERE dq.organization_id = v_clean_org_id AND dq.source_invoice_id = v_rec.source_invoice_id
                        )
                        OR EXISTS (
                            SELECT 1 FROM public.audit_logs al
                            WHERE al.organization_id = v_clean_org_id AND al.target_id = v_rec.source_invoice_id
                        )
                    )
                )
                OR EXISTS (
                    SELECT 1 FROM public.audit_logs al
                    WHERE al.organization_id = v_clean_org_id
                      AND (al.target_id = v_rec.drive_folder_id OR al.metadata::text LIKE ('%' || v_rec.drive_folder_id || '%'))
                )
            )
        );

        IF v_mode = 'AUTO' AND v_is_dedicated_leaf AND NOT v_has_trusted_provenance THEN
            UPDATE public.drive_folder_deletion_queue q
            SET status = 'MANUAL_REVIEW',
                manual_review_required = TRUE,
                review_reason = 'No se pudo comprobar que esta carpeta pertenece a MATHERRAM',
                last_error = 'No se pudo comprobar la pertenencia de la carpeta',
                completed_at = NULL,
                updated_at = NOW()
            WHERE q.id = v_rec.id AND q.organization_id = v_clean_org_id;

            id := v_rec.id; drive_folder_id := v_rec.drive_folder_id; folder_path := v_rec.folder_path;
            folder_name := v_rec.folder_name; parent_drive_id := v_rec.parent_drive_id; depth := v_rec.depth;
            source_invoice_id := v_rec.source_invoice_id; source_folio := v_rec.source_folio;
            reason := v_rec.reason; retry_count := v_rec.retry_count;
            can_delete := FALSE; manual_review := TRUE;
            defer_reason := 'No se pudo comprobar que esta carpeta pertenece a MATHERRAM';
            RETURN NEXT;
            CONTINUE;
        END IF;

        UPDATE public.drive_folder_deletion_queue q
        SET status = 'IN_PROGRESS',
            updated_at = NOW()
        WHERE q.id = v_rec.id AND q.organization_id = v_clean_org_id;

        id := v_rec.id; drive_folder_id := v_rec.drive_folder_id; folder_path := v_rec.folder_path;
        folder_name := v_rec.folder_name; parent_drive_id := v_rec.parent_drive_id; depth := v_rec.depth;
        source_invoice_id := v_rec.source_invoice_id; source_folio := v_rec.source_folio;
        reason := v_rec.reason; retry_count := v_rec.retry_count;
        can_delete := TRUE; manual_review := FALSE;
        defer_reason := CASE WHEN v_mode = 'AUTO' AND NOT v_is_dedicated_leaf THEN 'INSPECT_SHARED_ANCESTOR' ELSE NULL END;
        RETURN NEXT;
    END LOOP;
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_requeue_recovered_review_folders(
    p_org_id TEXT,
    p_drive_folder_ids TEXT[],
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
    v_row public.drive_folder_deletion_queue%ROWTYPE;
    v_requeued_ids TEXT[] := ARRAY[]::TEXT[];
    v_write_check JSONB;
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_requeue_recovered_review_folders solo puede invocarse desde el servidor (service_role).';
    END IF;
    IF v_clean_org_id IS NULL THEN
        RAISE EXCEPTION 'Se requiere p_org_id.';
    END IF;
    IF p_actor_uid IS NOT NULL THEN
        SELECT * INTO v_actor
        FROM public.users
        WHERE id = p_actor_uid
          AND active = TRUE
          AND status = 'ACTIVE'
          AND role IN ('ADMIN', 'SUPERVISOR');
        IF NOT FOUND OR v_actor.organization_id IS DISTINCT FROM v_clean_org_id THEN
            RAISE EXCEPTION 'Acceso denegado para reencolar carpetas recuperadas.';
        END IF;
    END IF;

    IF p_drive_folder_ids IS NULL OR array_length(p_drive_folder_ids, 1) IS NULL THEN
        RETURN jsonb_build_object('requeued_count', 0, 'requeued_ids', '[]'::jsonb);
    END IF;

    FOR v_row IN
        SELECT *
        FROM public.drive_folder_deletion_queue q
        WHERE q.organization_id = v_clean_org_id
          AND q.status = 'MANUAL_REVIEW'
          AND q.drive_folder_id = ANY(p_drive_folder_ids)
        FOR UPDATE SKIP LOCKED
    LOOP
        IF public.fn_is_protected_matherram_folder_path(v_row.folder_path)
           OR public.fn_is_drive_folder_referenced_in_db(v_clean_org_id, v_row.drive_folder_id, v_row.folder_path) THEN
            CONTINUE;
        END IF;

        v_write_check := public.fn_has_active_or_recent_folder_write(
            v_clean_org_id,
            v_row.drive_folder_id,
            v_row.folder_path,
            v_row.source_invoice_id,
            120,
            NULL,
            FALSE
        );
        IF COALESCE((v_write_check->>'blocked')::boolean, TRUE) THEN
            CONTINUE;
        END IF;

        UPDATE public.drive_folder_deletion_queue
        SET status = 'PENDING',
            manual_review_required = FALSE,
            review_reason = NULL,
            last_error = NULL,
            next_retry_at = NOW(),
            updated_at = NOW()
        WHERE id = v_row.id AND organization_id = v_clean_org_id;

        v_requeued_ids := array_append(v_requeued_ids, v_row.drive_folder_id);
    END LOOP;

    RETURN jsonb_build_object(
        'requeued_count', COALESCE(array_length(v_requeued_ids, 1), 0),
        'requeued_ids', to_jsonb(COALESCE(v_requeued_ids, ARRAY[]::TEXT[]))
    );
END;
$$;

-- ============================================================================
-- 7. SERVER PAGINATION (>1,000 ROWS): INVOICES, TASKS, ANNOUNCEMENTS
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_list_invoices_page(
    p_status TEXT DEFAULT 'ALL',
    p_search TEXT DEFAULT '',
    p_date_from TIMESTAMPTZ DEFAULT NULL,
    p_date_to TIMESTAMPTZ DEFAULT NULL,
    p_limit INT DEFAULT 50,
    p_offset INT DEFAULT 0
)
RETURNS JSONB
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_status TEXT := UPPER(TRIM(COALESCE(p_status, 'ALL')));
    v_search TEXT := NULLIF(LOWER(TRIM(COALESCE(p_search, ''))), '');
    v_safe_limit INT := LEAST(GREATEST(COALESCE(p_limit, 50), 1), 200);
    v_safe_offset INT := GREATEST(COALESCE(p_offset, 0), 0);
    v_total_count BIGINT := 0;
    v_items JSONB := '[]'::jsonb;
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;

    SELECT COUNT(*) INTO v_total_count
    FROM public.invoices i
    WHERE i.organization_id = v_actor.organization_id
      AND (
          v_status = 'ALL' AND i.status <> 'CANCELLED'
          OR (v_status = 'ACTIVE' AND i.status IN ('PENDING_VALIDATION', 'PENDING_RECEPTION', 'IN_PROGRESS', 'PENDING_CLOSURE'))
          OR (v_status = 'CLOSED' AND i.status IN ('CLOSED_CLEAN', 'CLOSED_WITH_INCIDENTS'))
          OR (v_status NOT IN ('ALL', 'ACTIVE', 'CLOSED') AND i.status = v_status)
      )
      AND (p_date_from IS NULL OR i.created_at >= p_date_from)
      AND (p_date_to IS NULL OR i.created_at <= p_date_to)
      AND (
          v_search IS NULL
          OR LOWER(COALESCE(i.folio, '')) LIKE ('%' || v_search || '%')
          OR LOWER(COALESCE(i.supplier_name, '')) LIKE ('%' || v_search || '%')
          OR LOWER(COALESCE(i.supplier_rfc, '')) LIKE ('%' || v_search || '%')
          OR LOWER(COALESCE(i.created_by_name, '')) LIKE ('%' || v_search || '%')
          OR EXISTS (
              SELECT 1 FROM public.reception_participants rp
              WHERE rp.invoice_id = i.id
                AND LOWER(COALESCE(rp.display_name, '')) LIKE ('%' || v_search || '%')
          )
      );

    SELECT COALESCE(jsonb_agg(to_jsonb(inv_row) ORDER BY inv_row.created_at DESC, inv_row.id DESC), '[]'::jsonb)
    INTO v_items
    FROM (
        SELECT i.*
        FROM public.invoices i
        WHERE i.organization_id = v_actor.organization_id
          AND (
              v_status = 'ALL' AND i.status <> 'CANCELLED'
              OR (v_status = 'ACTIVE' AND i.status IN ('PENDING_VALIDATION', 'PENDING_RECEPTION', 'IN_PROGRESS', 'PENDING_CLOSURE'))
              OR (v_status = 'CLOSED' AND i.status IN ('CLOSED_CLEAN', 'CLOSED_WITH_INCIDENTS'))
              OR (v_status NOT IN ('ALL', 'ACTIVE', 'CLOSED') AND i.status = v_status)
          )
          AND (p_date_from IS NULL OR i.created_at >= p_date_from)
          AND (p_date_to IS NULL OR i.created_at <= p_date_to)
          AND (
              v_search IS NULL
              OR LOWER(COALESCE(i.folio, '')) LIKE ('%' || v_search || '%')
              OR LOWER(COALESCE(i.supplier_name, '')) LIKE ('%' || v_search || '%')
              OR LOWER(COALESCE(i.supplier_rfc, '')) LIKE ('%' || v_search || '%')
              OR LOWER(COALESCE(i.created_by_name, '')) LIKE ('%' || v_search || '%')
              OR EXISTS (
                  SELECT 1 FROM public.reception_participants rp
                  WHERE rp.invoice_id = i.id
                    AND LOWER(COALESCE(rp.display_name, '')) LIKE ('%' || v_search || '%')
              )
          )
        ORDER BY i.created_at DESC, i.id DESC
        LIMIT v_safe_limit OFFSET v_safe_offset
    ) inv_row;

    RETURN jsonb_build_object(
        'items', v_items,
        'limit', v_safe_limit,
        'offset', v_safe_offset,
        'total_count', v_total_count,
        'has_more', (v_safe_offset + jsonb_array_length(v_items) < v_total_count)
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_list_tasks_page(
    p_status TEXT DEFAULT 'ALL',
    p_assignee_uid UUID DEFAULT NULL,
    p_due_filter TEXT DEFAULT 'ALL',
    p_limit INT DEFAULT 25,
    p_offset INT DEFAULT 0
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_safe_limit INT := LEAST(GREATEST(COALESCE(p_limit, 25), 1), 60);
    v_safe_offset INT := GREATEST(COALESCE(p_offset, 0), 0);
    v_status TEXT := UPPER(TRIM(COALESCE(p_status, 'ALL')));
    v_due TEXT := UPPER(TRIM(COALESCE(p_due_filter, 'ALL')));
    v_total_count BIGINT := 0;
    v_items JSONB;
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Usuario no autorizado.';
    END IF;

    SELECT COUNT(*) INTO v_total_count
    FROM public.tasks t
    WHERE t.organization_id = v_actor.organization_id
      AND (
          v_actor.role = 'ADMIN'
          OR EXISTS (
              SELECT 1 FROM public.task_assignments ta_self
              WHERE ta_self.task_id = t.id
                AND ta_self.assignee_uid = v_actor.id
                AND ta_self.organization_id = v_actor.organization_id
          )
      )
      AND (
          p_assignee_uid IS NULL
          OR EXISTS (
              SELECT 1 FROM public.task_assignments ta_flt
              WHERE ta_flt.task_id = t.id
                AND ta_flt.assignee_uid = p_assignee_uid
          )
      )
      AND (
          v_due = 'ALL'
          OR (v_due = 'OVERDUE' AND t.status = 'ACTIVE' AND t.due_at IS NOT NULL AND t.due_at < NOW()
              AND EXISTS (
                  SELECT 1 FROM public.task_assignments ta_ov
                  WHERE ta_ov.task_id = t.id
                    AND ta_ov.status IN ('PENDING', 'IN_PROGRESS', 'CORRECTION_REQUESTED')
                    AND (v_actor.role = 'ADMIN' OR ta_ov.assignee_uid = v_actor.id)
              ))
          OR (v_due = 'TODAY' AND t.due_at IS NOT NULL AND t.due_at >= date_trunc('day', NOW()) AND t.due_at < date_trunc('day', NOW()) + INTERVAL '1 day')
          OR (v_due = 'NO_DUE' AND t.due_at IS NULL)
      )
      AND (
          v_status = 'ALL'
          OR (v_status = 'CANCELLED' AND t.status = 'CANCELLED')
          OR (v_status = 'OVERDUE' AND t.status = 'ACTIVE' AND t.due_at IS NOT NULL AND t.due_at < NOW()
              AND EXISTS (
                  SELECT 1 FROM public.task_assignments ta_ov2
                  WHERE ta_ov2.task_id = t.id
                    AND ta_ov2.status IN ('PENDING', 'IN_PROGRESS', 'CORRECTION_REQUESTED')
                    AND (v_actor.role = 'ADMIN' OR ta_ov2.assignee_uid = v_actor.id)
              ))
          OR (v_status IN ('PENDING', 'IN_PROGRESS', 'SUBMITTED', 'CORRECTION_REQUESTED', 'APPROVED')
              AND EXISTS (
                  SELECT 1 FROM public.task_assignments ta_st
                  WHERE ta_st.task_id = t.id
                    AND ta_st.status = v_status
                    AND (v_actor.role = 'ADMIN' OR ta_st.assignee_uid = v_actor.id)
                    AND (p_assignee_uid IS NULL OR ta_st.assignee_uid = p_assignee_uid)
              ))
      );

    WITH visible_tasks AS (
        SELECT t.*
        FROM public.tasks t
        WHERE t.organization_id = v_actor.organization_id
          AND (
              v_actor.role = 'ADMIN'
              OR EXISTS (
                  SELECT 1 FROM public.task_assignments ta_self
                  WHERE ta_self.task_id = t.id
                    AND ta_self.assignee_uid = v_actor.id
                    AND ta_self.organization_id = v_actor.organization_id
              )
          )
          AND (
              p_assignee_uid IS NULL
              OR EXISTS (
                  SELECT 1 FROM public.task_assignments ta_flt
                  WHERE ta_flt.task_id = t.id
                    AND ta_flt.assignee_uid = p_assignee_uid
              )
          )
          AND (
              v_due = 'ALL'
              OR (v_due = 'OVERDUE' AND t.status = 'ACTIVE' AND t.due_at IS NOT NULL AND t.due_at < NOW()
                  AND EXISTS (
                      SELECT 1 FROM public.task_assignments ta_ov
                      WHERE ta_ov.task_id = t.id
                        AND ta_ov.status IN ('PENDING', 'IN_PROGRESS', 'CORRECTION_REQUESTED')
                        AND (v_actor.role = 'ADMIN' OR ta_ov.assignee_uid = v_actor.id)
                  ))
              OR (v_due = 'TODAY' AND t.due_at IS NOT NULL AND t.due_at >= date_trunc('day', NOW()) AND t.due_at < date_trunc('day', NOW()) + INTERVAL '1 day')
              OR (v_due = 'NO_DUE' AND t.due_at IS NULL)
          )
          AND (
              v_status = 'ALL'
              OR (v_status = 'CANCELLED' AND t.status = 'CANCELLED')
              OR (v_status = 'OVERDUE' AND t.status = 'ACTIVE' AND t.due_at IS NOT NULL AND t.due_at < NOW()
                  AND EXISTS (
                      SELECT 1 FROM public.task_assignments ta_ov2
                      WHERE ta_ov2.task_id = t.id
                        AND ta_ov2.status IN ('PENDING', 'IN_PROGRESS', 'CORRECTION_REQUESTED')
                        AND (v_actor.role = 'ADMIN' OR ta_ov2.assignee_uid = v_actor.id)
                  ))
              OR (v_status IN ('PENDING', 'IN_PROGRESS', 'SUBMITTED', 'CORRECTION_REQUESTED', 'APPROVED')
                  AND EXISTS (
                      SELECT 1 FROM public.task_assignments ta_st
                      WHERE ta_st.task_id = t.id
                        AND ta_st.status = v_status
                        AND (v_actor.role = 'ADMIN' OR ta_st.assignee_uid = v_actor.id)
                        AND (p_assignee_uid IS NULL OR ta_st.assignee_uid = p_assignee_uid)
                  ))
          )
        ORDER BY
            CASE WHEN t.status = 'ACTIVE' THEN 0 ELSE 1 END,
            t.due_at ASC NULLS LAST,
            t.created_at DESC
        LIMIT v_safe_limit OFFSET v_safe_offset
    )
    SELECT COALESCE(
        jsonb_agg(
            jsonb_build_object(
                'id', vt.id,
                'organization_id', vt.organization_id,
                'title', vt.title,
                'description', vt.description,
                'priority', vt.priority,
                'status', vt.status,
                'requires_photo_evidence', vt.requires_photo_evidence,
                'due_at', vt.due_at,
                'created_by_uid', vt.created_by_uid,
                'created_by_name', vt.created_by_name,
                'cancellation_reason', vt.cancellation_reason,
                'version', vt.version,
                'created_at', vt.created_at,
                'updated_at', vt.updated_at,
                'assignments', COALESCE((
                    SELECT jsonb_agg(
                        jsonb_build_object(
                            'id', ta.id,
                            'task_id', ta.task_id,
                            'assignee_uid', ta.assignee_uid,
                            'assignee_name', ta.assignee_name,
                            'status', ta.status,
                            'started_at', ta.started_at,
                            'submitted_at', ta.submitted_at,
                            'reviewed_at', ta.reviewed_at,
                            'reviewed_by_uid', ta.reviewed_by_uid,
                            'reviewed_by_name', ta.reviewed_by_name,
                            'review_comment', ta.review_comment,
                            'employee_comment', ta.employee_comment,
                            'version', ta.version,
                            'updated_at', ta.updated_at,
                            'evidences', COALESCE((
                                SELECT jsonb_agg(
                                    jsonb_build_object(
                                        'id', te.id,
                                        'assignment_id', te.assignment_id,
                                        'drive_row_id', te.drive_row_id,
                                        'drive_file_id', te.drive_file_id,
                                        'storage_path', te.storage_path,
                                        'sha256_hash', te.sha256_hash,
                                        'compressed_bytes', te.compressed_bytes,
                                        'mime_type', te.mime_type,
                                        'caption', te.caption,
                                        'uploaded_by_uid', te.uploaded_by_uid,
                                        'uploaded_by_name', te.uploaded_by_name,
                                        'created_at', te.created_at
                                    ) ORDER BY te.created_at ASC
                                )
                                FROM public.task_evidences te
                                WHERE te.assignment_id = ta.id
                            ), '[]'::JSONB)
                        ) ORDER BY ta.assignee_name ASC
                    )
                    FROM public.task_assignments ta
                    WHERE ta.task_id = vt.id
                      AND (v_actor.role = 'ADMIN' OR ta.assignee_uid = v_actor.id)
                ), '[]'::JSONB),
                'events', COALESCE((
                    SELECT jsonb_agg(
                        jsonb_build_object(
                            'id', ev.id,
                            'assignment_id', ev.assignment_id,
                            'event_type', ev.event_type,
                            'actor_uid', ev.actor_uid,
                            'actor_name', ev.actor_name,
                            'actor_role', ev.actor_role,
                            'comment', ev.comment,
                            'created_at', ev.created_at
                        ) ORDER BY ev.created_at DESC
                    )
                    FROM (
                        SELECT * FROM public.task_events e2
                        WHERE e2.task_id = vt.id
                        ORDER BY e2.created_at DESC
                        LIMIT 20
                    ) ev
                ), '[]'::JSONB)
            )
        ),
        '[]'::JSONB
    ) INTO v_items
    FROM visible_tasks vt;

    RETURN jsonb_build_object(
        'items', v_items,
        'limit', v_safe_limit,
        'offset', v_safe_offset,
        'total_count', v_total_count,
        'has_more', (v_safe_offset + jsonb_array_length(v_items) < v_total_count)
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_list_announcements_page(
    p_limit INT DEFAULT 25,
    p_offset INT DEFAULT 0
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_safe_limit INT := LEAST(GREATEST(COALESCE(p_limit, 25), 1), 60);
    v_safe_offset INT := GREATEST(COALESCE(p_offset, 0), 0);
    v_total_count BIGINT := 0;
    v_items JSONB;
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Usuario no autorizado.';
    END IF;

    SELECT COUNT(*) INTO v_total_count
    FROM public.announcements a
    WHERE a.organization_id = v_actor.organization_id
      AND a.is_active = TRUE
      AND (
          v_actor.role = 'ADMIN'
          OR a.audience_type = 'ALL'
          OR EXISTS (
              SELECT 1 FROM public.announcement_targets t
              WHERE t.announcement_id = a.id AND t.user_id = v_actor.id
          )
      );

    WITH visible_ann AS (
        SELECT a.*
        FROM public.announcements a
        WHERE a.organization_id = v_actor.organization_id
          AND a.is_active = TRUE
          AND (
              v_actor.role = 'ADMIN'
              OR a.audience_type = 'ALL'
              OR EXISTS (
                  SELECT 1 FROM public.announcement_targets t
                  WHERE t.announcement_id = a.id AND t.user_id = v_actor.id
              )
          )
        ORDER BY
            CASE WHEN a.priority = 'IMPORTANT' THEN 0 ELSE 1 END,
            a.created_at DESC
        LIMIT v_safe_limit OFFSET v_safe_offset
    )
    SELECT COALESCE(
        jsonb_agg(
            jsonb_build_object(
                'id', va.id,
                'organization_id', va.organization_id,
                'title', va.title,
                'message', va.message,
                'priority', va.priority,
                'audience_type', va.audience_type,
                'requires_read_confirmation', va.requires_read_confirmation,
                'is_active', va.is_active,
                'created_by_uid', va.created_by_uid,
                'created_by_name', va.created_by_name,
                'created_at', va.created_at,
                'updated_at', va.updated_at,
                'target_uids', CASE WHEN v_actor.role = 'ADMIN' THEN COALESCE((
                    SELECT jsonb_agg(t.user_id)
                    FROM public.announcement_targets t
                    WHERE t.announcement_id = va.id
                ), '[]'::JSONB) ELSE '[]'::JSONB END,
                'read_count', (
                    SELECT COUNT(*) FROM public.announcement_reads ar
                    WHERE ar.announcement_id = va.id
                ),
                'my_read', (
                    SELECT jsonb_build_object('read_at', ar_me.read_at, 'confirmed_at', ar_me.confirmed_at)
                    FROM public.announcement_reads ar_me
                    WHERE ar_me.announcement_id = va.id AND ar_me.user_id = v_actor.id
                    LIMIT 1
                ),
                'reads', CASE WHEN v_actor.role = 'ADMIN' THEN COALESCE((
                    SELECT jsonb_agg(
                        jsonb_build_object(
                            'user_id', ar.user_id,
                            'user_name', ar.user_name,
                            'read_at', ar.read_at,
                            'confirmed_at', ar.confirmed_at
                        ) ORDER BY ar.read_at DESC
                    )
                    FROM public.announcement_reads ar
                    WHERE ar.announcement_id = va.id
                ), '[]'::JSONB) ELSE '[]'::JSONB END
            )
        ),
        '[]'::JSONB
    ) INTO v_items
    FROM visible_ann va;

    RETURN jsonb_build_object(
        'items', v_items,
        'limit', v_safe_limit,
        'offset', v_safe_offset,
        'total_count', v_total_count,
        'has_more', (v_safe_offset + jsonb_array_length(v_items) < v_total_count)
    );
END;
$$;

-- ============================================================================
-- 8. STRICT GRANTS, ZERO-OVERLOAD GUARD & POSTGREST SCHEMA RELOAD
-- ============================================================================

REVOKE ALL ON FUNCTION public.fn_get_backend_capabilities() FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_get_backend_capabilities() TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_check_operation_status(TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_check_operation_status(TEXT, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_report_device_sync_status(TEXT, INT, INT, JSONB, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_report_device_sync_status(TEXT, INT, INT, JSONB, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_list_blocking_device_heartbeats(TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_list_blocking_device_heartbeats(TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_admin_resolve_unrecoverable_device(TEXT, TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_admin_resolve_unrecoverable_device(TEXT, TEXT, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_close_reception(TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_close_reception(TEXT, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_employee_update_task_assignment(TEXT, TEXT, TEXT, INT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_employee_update_task_assignment(TEXT, TEXT, TEXT, INT, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_attach_task_evidence(TEXT, TEXT, TEXT, TEXT, TEXT, BIGINT, TEXT, TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_attach_task_evidence(TEXT, TEXT, TEXT, TEXT, TEXT, BIGINT, TEXT, TEXT, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_delete_reception_complete(TEXT, TEXT, UUID, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_delete_reception_complete(TEXT, TEXT, UUID, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_delete_unstarted_invoice(TEXT, TEXT, UUID, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_delete_unstarted_invoice(TEXT, TEXT, UUID, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_claim_drive_folder_cleanup_batch(TEXT, TEXT[], INT, BOOLEAN, UUID, TEXT, INT, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_claim_drive_folder_cleanup_batch(TEXT, TEXT[], INT, BOOLEAN, UUID, TEXT, INT, TEXT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_requeue_recovered_review_folders(TEXT, TEXT[], UUID) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_requeue_recovered_review_folders(TEXT, TEXT[], UUID) TO service_role;

REVOKE ALL ON FUNCTION public.fn_list_invoices_page(TEXT, TEXT, TIMESTAMPTZ, TIMESTAMPTZ, INT, INT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_list_invoices_page(TEXT, TEXT, TIMESTAMPTZ, TIMESTAMPTZ, INT, INT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_list_tasks_page(TEXT, UUID, TEXT, INT, INT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_list_tasks_page(TEXT, UUID, TEXT, INT, INT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_list_announcements_page(INT, INT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_list_announcements_page(INT, INT) TO authenticated, service_role;

DO $$
DECLARE
    v_fn RECORD;
    v_overloaded TEXT;
BEGIN
    FOR v_fn IN
        SELECT n.nspname AS schema_name,
               p.proname AS func_name,
               pg_get_function_identity_arguments(p.oid) AS func_args
        FROM pg_proc p
        JOIN pg_namespace n ON n.oid = p.pronamespace
        WHERE n.nspname = 'public'
          AND p.prokind IN ('f', 'p')
          AND NOT EXISTS (
              SELECT 1 FROM pg_depend d
              WHERE d.objid = p.oid AND d.deptype = 'e'
          )
    LOOP
        EXECUTE format(
            'REVOKE ALL ON FUNCTION %I.%I(%s) FROM PUBLIC, anon',
            v_fn.schema_name, v_fn.func_name, v_fn.func_args
        );
    END LOOP;

    SELECT string_agg(sub.proname || ' (' || sub.cnt || ')', ', ')
    INTO v_overloaded
    FROM (
        SELECT p.proname, COUNT(*) AS cnt
        FROM pg_proc p
        JOIN pg_namespace n ON n.oid = p.pronamespace
        WHERE n.nspname = 'public'
          AND p.prokind IN ('f', 'p')
          AND NOT EXISTS (
              SELECT 1 FROM pg_depend d
              WHERE d.objid = p.oid AND d.deptype = 'e'
          )
        GROUP BY p.proname
        HAVING COUNT(*) > 1
    ) sub;

    IF v_overloaded IS NOT NULL THEN
        RAISE EXCEPTION 'Overloaded public functions detected after 202612260002: %', v_overloaded;
    END IF;
END $$;

NOTIFY pgrst, 'reload schema';
