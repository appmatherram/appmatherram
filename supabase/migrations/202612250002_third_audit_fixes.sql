-- =============================================================================
-- MATHERRAM Migration 0021 (202612250002):
-- Third Independent Audit Fixes:
--  1. Multi-org warehouse number scoping (preserving M1..M1000 intact)
--  2. Bulk import immutable session contract, chunk manifest & compact response
--     (eliminates persisted_products bloat in catalog_batch_idempotency & HTTP)
--  3. Multi-device offline sync hardening (no 15-minute expiry bypass,
--     strict session->user ownership, serialized close/sync lock, ADMIN override)
--  4. Strict reception evidence validation (EVIDENCIA_FOTO only, Evidencias/ path,
--     invoice scoping, SHA-256 consistency, same-invoice-only box reuse)
--  5. Deterministic server product compatibility validator (fn_evaluate_product_compatibility_sql)
--     enforced in invoice creation, item association, and approval
--  6. Safe bottom-up emptied parent Drive folder cleanup without false MANUAL_REVIEW
-- Forward-only migration. Never alters 202612190001..202612240001 or public.products.
-- =============================================================================

-- ============================================================================
-- 1. SCHEMA HARDENING (WAREHOUSES, IMPORT MANIFESTS, HEARTBEAT RESOLUTION)
-- ============================================================================

ALTER TABLE public.warehouses
    DROP CONSTRAINT IF EXISTS warehouses_warehouse_number_key;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM pg_constraint
        WHERE conrelid = 'public.warehouses'::regclass
          AND conname = 'warehouses_org_number_key'
    ) THEN
        ALTER TABLE public.warehouses
            ADD CONSTRAINT warehouses_org_number_key UNIQUE (organization_id, warehouse_number);
    END IF;
END $$;

ALTER TABLE public.inventory_import_batches
    ADD COLUMN IF NOT EXISTS import_status TEXT NOT NULL DEFAULT 'COMPLETED',
    ADD COLUMN IF NOT EXISTS total_chunks_expected INT NOT NULL DEFAULT 1,
    ADD COLUMN IF NOT EXISTS chunks_committed INT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS committed_chunk_indices JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS session_manifest_sha256 TEXT,
    ADD COLUMN IF NOT EXISTS completed_at TIMESTAMPTZ;

ALTER TABLE public.inventory_import_batches
    ALTER COLUMN import_status SET DEFAULT 'IN_PROGRESS';

ALTER TABLE public.inventory_import_batches
    DROP CONSTRAINT IF EXISTS chk_import_batches_status;

ALTER TABLE public.inventory_import_batches
    ADD CONSTRAINT chk_import_batches_status
    CHECK (import_status IN ('IN_PROGRESS', 'COMPLETED', 'FAILED', 'CANCELLED'));

CREATE INDEX IF NOT EXISTS idx_import_batches_org_status
    ON public.inventory_import_batches (organization_id, import_status, created_at DESC);

ALTER TABLE public.device_sync_heartbeats
    ADD COLUMN IF NOT EXISTS resolved_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS resolved_by_uid UUID REFERENCES public.users(id) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS resolved_by_name TEXT,
    ADD COLUMN IF NOT EXISTS resolution_reason TEXT,
    ADD COLUMN IF NOT EXISTS resolution_status TEXT;

ALTER TABLE public.device_sync_heartbeats
    DROP CONSTRAINT IF EXISTS chk_dsh_resolution_status;

ALTER TABLE public.device_sync_heartbeats
    ADD CONSTRAINT chk_dsh_resolution_status
    CHECK (resolution_status IS NULL OR resolution_status IN ('SYNCED_CLEAN', 'ADMIN_UNRECOVERABLE_OVERRIDE'));

CREATE INDEX IF NOT EXISTS idx_dsh_unresolved_org
    ON public.device_sync_heartbeats (organization_id, last_heartbeat_at DESC)
    WHERE resolved_at IS NULL AND (pending_ops_count > 0 OR conflict_ops_count > 0);

-- ============================================================================
-- 2. BACKEND CAPABILITIES & MULTI-DEVICE SYNC OWNERSHIP / ADMIN RESOLUTION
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
        'schema_version', '202612250002',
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
        'server_time', NOW()
    );
END;
$$;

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
    v_inv_ids JSONB := CASE
        WHEN jsonb_typeof(COALESCE(p_pending_invoice_ids, '[]'::jsonb)) = 'array'
            THEN COALESCE(p_pending_invoice_ids, '[]'::jsonb)
        ELSE '[]'::jsonb
    END;
    v_existing public.device_sync_heartbeats%ROWTYPE;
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

    PERFORM pg_advisory_xact_lock(hashtext('dsh|' || v_actor.organization_id || '|' || v_clean_session));

    FOR v_inv_id IN
        SELECT DISTINCT NULLIF(TRIM(elem), '')
        FROM jsonb_array_elements_text(v_inv_ids) elem
        WHERE NULLIF(TRIM(elem), '') IS NOT NULL
        ORDER BY 1
    LOOP
        PERFORM pg_advisory_xact_lock(hashtext('close_sync|' || v_actor.organization_id || '|' || v_inv_id));
    END LOOP;

    SELECT * INTO v_existing
    FROM public.device_sync_heartbeats dsh
    WHERE dsh.organization_id = v_actor.organization_id
      AND dsh.session_id = v_clean_session
    FOR UPDATE;

    IF FOUND AND v_existing.user_id IS DISTINCT FROM v_actor.id THEN
        RAISE EXCEPTION 'DEVICE_SESSION_OWNERSHIP_CONFLICT: La sesión de dispositivo % pertenece a otro usuario de tu organización.', v_clean_session;
    END IF;

    INSERT INTO public.device_sync_heartbeats (
        id, organization_id, user_id, user_name, session_id,
        pending_ops_count, conflict_ops_count, pending_invoice_ids,
        last_error, last_heartbeat_at, updated_at,
        resolved_at, resolved_by_uid, resolved_by_name, resolution_reason, resolution_status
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
        CASE WHEN v_pending = 0 AND v_conflict = 0 THEN 'SYNCED_CLEAN' ELSE NULL END
    )
    ON CONFLICT (organization_id, session_id) DO UPDATE SET
        user_name = v_actor.display_name,
        pending_ops_count = EXCLUDED.pending_ops_count,
        conflict_ops_count = EXCLUDED.conflict_ops_count,
        pending_invoice_ids = EXCLUDED.pending_invoice_ids,
        last_error = EXCLUDED.last_error,
        last_heartbeat_at = NOW(),
        updated_at = NOW(),
        resolved_at = CASE WHEN EXCLUDED.pending_ops_count = 0 AND EXCLUDED.conflict_ops_count = 0 THEN NOW() ELSE NULL END,
        resolved_by_uid = CASE WHEN EXCLUDED.pending_ops_count = 0 AND EXCLUDED.conflict_ops_count = 0 THEN public.device_sync_heartbeats.resolved_by_uid ELSE NULL END,
        resolved_by_name = CASE WHEN EXCLUDED.pending_ops_count = 0 AND EXCLUDED.conflict_ops_count = 0 THEN public.device_sync_heartbeats.resolved_by_name ELSE NULL END,
        resolution_reason = CASE WHEN EXCLUDED.pending_ops_count = 0 AND EXCLUDED.conflict_ops_count = 0 THEN public.device_sync_heartbeats.resolution_reason ELSE NULL END,
        resolution_status = CASE WHEN EXCLUDED.pending_ops_count = 0 AND EXCLUDED.conflict_ops_count = 0 THEN COALESCE(public.device_sync_heartbeats.resolution_status, 'SYNCED_CLEAN') ELSE NULL END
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

    UPDATE public.device_sync_heartbeats
    SET resolved_at = NOW(),
        resolved_by_uid = v_actor.id,
        resolved_by_name = v_actor.display_name,
        resolution_reason = LEFT(v_clean_reason, 500),
        resolution_status = 'ADMIN_UNRECOVERABLE_OVERRIDE',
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
            'pending_invoice_ids', v_row.pending_invoice_ids
        ),
        'Administrador liberó cierre bloqueado por dispositivo irrecuperable de ' || v_row.user_name || '.',
        v_actor.organization_id, NOW()
    );

    RETURN to_jsonb(v_row);
END;
$$;

-- ============================================================================
-- 3. STRICT EVIDENCE VALIDATION & RECEPTION CLOSURE SYNC SERIALIZATION
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_record_reception_movement_v2(
    p_operation_id TEXT,
    p_invoice_id TEXT,
    p_item_id TEXT,
    p_received_delta BIGINT,
    p_shelf_delta BIGINT,
    p_warehouse_delta BIGINT,
    p_allocations JSONB DEFAULT '[]'::jsonb,
    p_evidence_photo_ids JSONB DEFAULT '[]'::jsonb,
    p_box_or_lot_id TEXT DEFAULT NULL,
    p_observations TEXT DEFAULT NULL,
    p_mark_complete BOOLEAN DEFAULT FALSE,
    p_zero_confirmed BOOLEAN DEFAULT FALSE,
    p_received_at_device_ms BIGINT DEFAULT 0,
    p_accommodated_at_device_ms BIGINT DEFAULT 0,
    p_session_id TEXT DEFAULT NULL,
    p_evidence_photos_payload JSONB DEFAULT '[]'::jsonb
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_inv public.invoices%ROWTYPE;
    v_item public.invoice_items%ROWTYPE;
    v_lock public.count_locks%ROWTYPE;
    v_lot public.physical_lot_reservations%ROWTYPE;
    v_clean_op_id TEXT := NULLIF(TRIM(COALESCE(p_operation_id, '')), '');
    v_clean_session TEXT := NULLIF(TRIM(COALESCE(p_session_id, '')), '');
    v_clean_lot TEXT := NULLIF(TRIM(COALESCE(p_box_or_lot_id, '')), '');
    v_clean_obs TEXT := NULLIF(TRIM(COALESCE(p_observations, '')), '');
    v_lot_key TEXT;
    v_now_ms BIGINT := (EXTRACT(EPOCH FROM NOW()) * 1000)::BIGINT;
    v_payload_sha TEXT;
    v_existing_op_row public.operation_ids%ROWTYPE;
    v_existing_op JSONB;
    v_mov_id TEXT := 'mov_' || replace(gen_random_uuid()::text, '-', '');
    v_new_received BIGINT;
    v_new_shelf BIGINT;
    v_new_warehouse BIGINT;
    v_diff BIGINT;
    v_item_status TEXT;
    v_wh_ids JSONB := '[]'::jsonb;
    v_wh_summary TEXT;
    v_record_type TEXT;
    v_alloc JSONB;
    v_ev JSONB;
    v_ev_id TEXT;
    v_ev_photo_id TEXT;
    v_ev_storage TEXT;
    v_ev_reused TEXT;
    v_ev_drive_row_id TEXT;
    v_ev_sha TEXT;
    v_reused_row public.evidence_photos%ROWTYPE;
    v_drive_row public.drive_files%ROWTYPE;
    v_existing_ev public.evidence_photos%ROWTYPE;
    v_alloc_sum BIGINT := 0;
    v_alloc_wh TEXT;
    v_alloc_qty BIGINT;
    v_alloc_photo_id TEXT;
    v_alloc_storage TEXT;
    v_distinct_items INT := 1;
    v_existing_inc_id TEXT;
    v_valid_photo_ids TEXT[] := ARRAY[]::TEXT[];
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;
    IF v_clean_op_id IS NULL THEN
        RAISE EXCEPTION 'Se requiere operation_id único.';
    END IF;

    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    v_payload_sha := encode(
        sha256(
            convert_to(
                jsonb_build_object(
                    'invoice_id', COALESCE(p_invoice_id, ''),
                    'item_id', COALESCE(p_item_id, ''),
                    'received', COALESCE(p_received_delta, -1),
                    'shelf', COALESCE(p_shelf_delta, -1),
                    'warehouse', COALESCE(p_warehouse_delta, -1),
                    'allocations', COALESCE(p_allocations, '[]'::jsonb),
                    'evidence_photo_ids', COALESCE(p_evidence_photo_ids, '[]'::jsonb),
                    'evidence_photos_payload', COALESCE(p_evidence_photos_payload, '[]'::jsonb),
                    'box', COALESCE(v_clean_lot, ''),
                    'observations', COALESCE(v_clean_obs, ''),
                    'mark_complete', COALESCE(p_mark_complete, FALSE),
                    'zero', COALESCE(p_zero_confirmed, FALSE),
                    'received_at_device_ms', COALESCE(p_received_at_device_ms, 0),
                    'accommodated_at_device_ms', COALESCE(p_accommodated_at_device_ms, 0),
                    'session_id', COALESCE(v_clean_session, '')
                )::TEXT,
                'UTF8'
            )
        ),
        'hex'
    );

    PERFORM pg_advisory_xact_lock(hashtext('op|' || v_actor.organization_id || '|' || v_clean_op_id));

    SELECT * INTO v_existing_op_row
    FROM public.operation_ids o
    WHERE o.operation_id = v_clean_op_id;
    IF FOUND THEN
        IF (v_existing_op_row.organization_id IS NOT NULL AND v_existing_op_row.organization_id IS DISTINCT FROM v_actor.organization_id)
           OR v_existing_op_row.op_type IS DISTINCT FROM 'RECORD_MOVEMENT'
           OR v_existing_op_row.actor_uid IS DISTINCT FROM v_actor.id
           OR v_existing_op_row.invoice_id IS DISTINCT FROM p_invoice_id
           OR (v_existing_op_row.item_id IS NOT NULL AND v_existing_op_row.item_id IS DISTINCT FROM p_item_id)
           OR (v_existing_op_row.payload_sha256 IS NOT NULL AND v_existing_op_row.payload_sha256 IS DISTINCT FROM v_payload_sha) THEN
            RAISE EXCEPTION 'IDEMPOTENCY_CONFLICT: El operation_id % ya fue utilizado con otros parámetros.', v_clean_op_id;
        END IF;
        RETURN v_existing_op_row.result_json || jsonb_build_object('idempotent_replay', TRUE);
    END IF;

    SELECT * INTO v_inv
    FROM public.invoices
    WHERE id = p_invoice_id
      AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Factura no encontrada en tu organización.'; END IF;
    IF v_inv.status NOT IN ('PENDING_RECEPTION', 'IN_PROGRESS', 'PENDING_CLOSURE') THEN
        RAISE EXCEPTION 'La recepción ya se encuentra cerrada o cancelada.';
    END IF;

    SELECT * INTO v_item
    FROM public.invoice_items
    WHERE id = p_item_id
      AND invoice_id = p_invoice_id
      AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Partida no encontrada.'; END IF;
    IF v_item.excluded_non_inventory THEN
        RAISE EXCEPTION 'Esta partida está marcada como no inventariable.';
    END IF;
    IF v_item.association_status IN ('PENDING', 'DOUBTFUL_MATCH', 'INCOMPATIBLE') THEN
        RAISE EXCEPTION 'INCOMPATIBLE_ASSOCIATION_BLOCKED: Esta partida tiene asociación % sin confirmar; resuélvela antes de contar.', v_item.association_status;
    END IF;

    SELECT * INTO v_lock
    FROM public.count_locks
    WHERE invoice_id = p_invoice_id
      AND item_id = p_item_id
      AND organization_id = v_actor.organization_id
    FOR UPDATE;

    IF FOUND AND v_lock.active THEN
        IF v_lock.expires_at_epoch_ms > v_now_ms THEN
            IF v_lock.locked_by_uid <> v_actor.id THEN
                RAISE EXCEPTION 'SESSION_LOCK_CONFLICT: La partida está reservada por %.', v_lock.locked_by_name;
            ELSIF v_clean_session IS NULL OR v_lock.session_id IS DISTINCT FROM v_clean_session THEN
                RAISE EXCEPTION 'SESSION_LOCK_CONFLICT: La partida está reservada en otra sesión o dispositivo de tu cuenta.';
            END IF;
        ELSIF v_lock.session_id IS NOT NULL THEN
            IF v_clean_session IS NULL
               OR v_lock.locked_by_uid <> v_actor.id
               OR v_lock.session_id IS DISTINCT FROM v_clean_session THEN
                RAISE EXCEPTION 'SESSION_LOCK_CONFLICT: Se requiere la misma sesión de dispositivo para confirmar una reserva previa.';
            END IF;
        END IF;
    END IF;

    IF p_received_delta IS NULL OR p_shelf_delta IS NULL OR p_warehouse_delta IS NULL THEN
        RAISE EXCEPTION 'Faltan cantidades obligatorias.';
    END IF;
    IF p_received_delta < 0 OR p_shelf_delta < 0 OR p_warehouse_delta < 0 THEN
        RAISE EXCEPTION 'Las cantidades no pueden ser negativas.';
    END IF;
    IF p_received_delta = 0 AND NOT COALESCE(p_zero_confirmed, FALSE) THEN
        RAISE EXCEPTION 'Debes registrar una cantidad mayor a cero o confirmar explícitamente cero piezas.';
    END IF;
    IF (p_shelf_delta + p_warehouse_delta) <> p_received_delta THEN
        RAISE EXCEPTION 'La suma de exhibidor y bodega debe igualar la cantidad recibida.';
    END IF;

    IF v_clean_lot IS NOT NULL THEN
        v_lot_key := p_item_id || '__' || LOWER(REGEXP_REPLACE(v_clean_lot, '\s+', '', 'g'));
        SELECT * INTO v_lot
        FROM public.physical_lot_reservations
        WHERE invoice_id = p_invoice_id AND lot_key = v_lot_key
        FOR UPDATE;
        IF FOUND AND v_lot.status = 'CONFIRMED' THEN
            RAISE EXCEPTION 'La caja o tarima "%" ya fue confirmada previamente.', v_clean_lot;
        ELSIF FOUND AND v_lot.status = 'IN_PROCESS' AND v_lot.reserved_by_uid <> v_actor.id THEN
            RAISE EXCEPTION 'La caja o tarima "%" está reservada por %.', v_clean_lot, v_lot.reserved_by_name;
        END IF;
    END IF;

    -- Strict evidence validation: EVIDENCIA_FOTO only, MATHERRAM/Evidencias/..., same invoice, SHA-256 check, no cross-invoice reuse
    FOR v_ev IN SELECT * FROM jsonb_array_elements(COALESCE(p_evidence_photos_payload, '[]'::jsonb))
    LOOP
        v_ev_photo_id := NULLIF(TRIM(COALESCE(v_ev->>'photoId', v_ev->>'photo_id', '')), '');
        v_ev_storage := NULLIF(TRIM(COALESCE(v_ev->>'storagePath', v_ev->>'storage_path', '')), '');
        v_ev_reused := NULLIF(TRIM(COALESCE(v_ev->>'reusedFromPhotoId', v_ev->>'reused_from_photo_id', '')), '');
        v_ev_drive_row_id := NULLIF(TRIM(COALESCE(v_ev->>'driveFileRowId', v_ev->>'drive_file_id', '')), '');
        v_ev_sha := NULLIF(LOWER(TRIM(COALESCE(v_ev->>'sha256Hash', v_ev->>'sha256_hash', ''))), '');

        IF v_ev_photo_id IS NULL OR v_ev_storage IS NULL THEN
            RAISE EXCEPTION 'Cada fotografía de evidencia requiere identificador y ruta válida en Drive.';
        END IF;
        IF v_ev_drive_row_id IS NULL AND v_ev_storage LIKE 'drive://%' THEN
            v_ev_drive_row_id := NULLIF(substring(v_ev_storage FROM '^drive://([^/]+)'), '');
        END IF;

        IF v_ev_reused IS NOT NULL THEN
            SELECT ep.* INTO v_reused_row
            FROM public.evidence_photos ep
            WHERE (ep.photo_id = v_ev_reused OR ep.id = v_ev_reused)
              AND ep.organization_id = v_actor.organization_id
              AND ep.invoice_id = p_invoice_id
              AND ep.status = 'CONFIRMED'
              AND NULLIF(TRIM(COALESCE(ep.storage_path, '')), '') IS NOT NULL
            LIMIT 1;
            IF NOT FOUND THEN
                RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: La fotografía reutilizada (%) no pertenece a esta misma recepción (%).', v_ev_reused, p_invoice_id;
            END IF;
            v_ev_drive_row_id := COALESCE(v_reused_row.drive_file_id, v_ev_drive_row_id);
            v_ev_sha := COALESCE(v_ev_sha, NULLIF(LOWER(TRIM(COALESCE(v_reused_row.sha256_hash, ''))), ''));
        END IF;

        IF v_ev_drive_row_id IS NULL THEN
            RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: La fotografía % requiere archivo real registrado en Google Drive.', v_ev_photo_id;
        END IF;

        SELECT * INTO v_drive_row
        FROM public.drive_files df
        WHERE df.id = v_ev_drive_row_id
          AND df.organization_id = v_actor.organization_id
          AND NULLIF(TRIM(COALESCE(df.drive_file_id, '')), '') IS NOT NULL
          AND df.category = 'EVIDENCIA_FOTO'
          AND df.folder_path LIKE 'MATHERRAM/Evidencias/%'
          AND (df.invoice_id IS NULL OR df.invoice_id = p_invoice_id);
        IF NOT FOUND THEN
            RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: El archivo de evidencia (%) no corresponde a una fotografía de recepción válida en esta factura y organización.', v_ev_drive_row_id;
        END IF;

        IF v_ev_sha IS NOT NULL AND NULLIF(LOWER(TRIM(COALESCE(v_drive_row.sha256_hash, ''))), '') IS NOT NULL
           AND LOWER(TRIM(v_drive_row.sha256_hash)) IS DISTINCT FROM v_ev_sha THEN
            RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: El SHA-256 de la evidencia (%) no coincide con el archivo en Drive.', v_ev_photo_id;
        END IF;

        v_valid_photo_ids := array_append(v_valid_photo_ids, v_ev_photo_id);
    END LOOP;

    IF p_warehouse_delta > 0 THEN
        IF jsonb_typeof(COALESCE(p_allocations, '[]'::jsonb)) <> 'array'
           OR jsonb_array_length(COALESCE(p_allocations, '[]'::jsonb)) = 0 THEN
            RAISE EXCEPTION 'Debes especificar al menos una bodega (M1-M1000) cuando envías mercancía a bodega.';
        END IF;

        FOR v_alloc IN SELECT * FROM jsonb_array_elements(COALESCE(p_allocations, '[]'::jsonb))
        LOOP
            v_alloc_wh := UPPER(TRIM(COALESCE(v_alloc->>'warehouseId', v_alloc->>'warehouse_id', '')));
            v_alloc_qty := COALESCE((v_alloc->>'quantity')::bigint, 0);
            v_alloc_photo_id := NULLIF(TRIM(COALESCE(v_alloc->>'evidencePhotoId', v_alloc->>'evidence_photo_id', '')), '');
            v_alloc_storage := NULLIF(TRIM(COALESCE(v_alloc->>'evidenceStoragePath', v_alloc->>'evidence_storage_path', '')), '');

            IF v_alloc_wh !~ '^M([1-9]|[1-9][0-9]{1,2}|1000)$' THEN
                RAISE EXCEPTION 'Bodega inválida (%). Debe estar entre M1 y M1000.', v_alloc_wh;
            END IF;
            IF NOT EXISTS (
                SELECT 1 FROM public.warehouses w
                WHERE w.id = v_alloc_wh AND w.organization_id = v_actor.organization_id AND w.active = TRUE
            ) THEN
                RAISE EXCEPTION 'La bodega % no está activa en tu organización.', v_alloc_wh;
            END IF;
            IF v_alloc_qty <= 0 THEN
                RAISE EXCEPTION 'Cada asignación a bodega (%) debe tener cantidad mayor a cero.', v_alloc_wh;
            END IF;
            IF v_alloc_photo_id IS NULL THEN
                RAISE EXCEPTION 'Cada asignación a bodega (%) requiere evidencia fotográfica vinculada.', v_alloc_wh;
            END IF;
            IF NOT (v_alloc_photo_id = ANY(v_valid_photo_ids)) THEN
                IF NOT EXISTS (
                    SELECT 1
                    FROM public.evidence_photos ep
                    JOIN public.drive_files df ON df.id = ep.drive_file_id AND df.organization_id = v_actor.organization_id
                    WHERE (ep.photo_id = v_alloc_photo_id OR ep.id = v_alloc_photo_id)
                      AND ep.organization_id = v_actor.organization_id
                      AND ep.invoice_id = p_invoice_id
                      AND ep.status = 'CONFIRMED'
                      AND NULLIF(TRIM(COALESCE(ep.storage_path, '')), '') IS NOT NULL
                      AND NULLIF(TRIM(COALESCE(df.drive_file_id, '')), '') IS NOT NULL
                      AND df.category = 'EVIDENCIA_FOTO'
                      AND df.folder_path LIKE 'MATHERRAM/Evidencias/%'
                      AND (df.invoice_id IS NULL OR df.invoice_id = p_invoice_id)
                ) THEN
                    RAISE EXCEPTION 'La evidencia (%) referenciada en bodega % no existe o no es fotografía válida de esta recepción.', v_alloc_photo_id, v_alloc_wh;
                END IF;
            END IF;
            v_alloc_sum := v_alloc_sum + v_alloc_qty;
        END LOOP;

        IF v_alloc_sum <> p_warehouse_delta THEN
            RAISE EXCEPTION 'La suma de asignaciones por bodega (%) debe igualar las piezas en bodega (%).', v_alloc_sum, p_warehouse_delta;
        END IF;
    ELSIF jsonb_array_length(COALESCE(p_allocations, '[]'::jsonb)) > 0 THEN
        RAISE EXCEPTION 'No debe haber asignaciones de bodega si la cantidad en bodega es cero.';
    END IF;

    v_new_received := COALESCE(v_item.received_quantity, 0) + p_received_delta;
    v_new_shelf := COALESCE(v_item.shelf_quantity, 0) + p_shelf_delta;
    v_new_warehouse := COALESCE(v_item.warehouse_quantity, 0) + p_warehouse_delta;
    v_diff := v_new_received - v_item.expected_quantity;

    IF COALESCE(p_zero_confirmed, FALSE) AND v_new_received = 0 THEN
        v_item_status := 'DISCREPANCY';
        v_record_type := 'NO_ARRIVAL_CONFIRMATION';
    ELSIF NOT COALESCE(p_mark_complete, FALSE) AND v_new_received < v_item.expected_quantity THEN
        v_item_status := 'PARTIAL';
        v_record_type := 'PARTIAL_RECEPTION';
    ELSIF v_diff = 0 THEN
        v_item_status := 'EXACT';
        v_record_type := 'PARTIAL_RECEPTION';
    ELSIF COALESCE(p_mark_complete, FALSE) AND v_diff < 0 THEN
        v_item_status := 'DISCREPANCY';
        v_record_type := 'DEFINITIVE_SHORTAGE_CONFIRMATION';
    ELSE
        v_item_status := 'DISCREPANCY';
        v_record_type := 'PARTIAL_RECEPTION';
    END IF;

    SELECT COALESCE(jsonb_agg(DISTINCT UPPER(TRIM(COALESCE(elem->>'warehouseId', elem->>'warehouse_id')))), '[]'::jsonb),
           string_agg(DISTINCT (COALESCE(NULLIF(elem->>'warehouseName', ''), UPPER(TRIM(COALESCE(elem->>'warehouseId', elem->>'warehouse_id')))) || ': ' || (elem->>'quantity')), ' · ')
    INTO v_wh_ids, v_wh_summary
    FROM jsonb_array_elements(COALESCE(p_allocations, '[]'::jsonb)) elem
    WHERE COALESCE(elem->>'warehouseId', elem->>'warehouse_id', '') <> '';

    INSERT INTO public.reception_movements (
        id, operation_id, invoice_id, invoice_folio, item_id, internal_product_id,
        provider_code, catalog_code1, catalog_code2, invoice_description, master_product_name,
        expected_invoice_quantity, received_quantity, shelf_quantity, warehouse_quantity,
        allocations, warehouse_ids, evidence_photo_ids, box_or_lot_id,
        employee_uid, employee_name, received_at_device_ms, accommodated_at_device_ms,
        record_type, observations, status, organization_id
    ) VALUES (
        v_mov_id, v_clean_op_id, p_invoice_id, v_inv.folio, p_item_id, v_item.internal_product_id,
        v_item.product_code, v_item.catalog_code1, v_item.catalog_code2, v_item.description, v_item.matched_product_name,
        v_item.expected_quantity, p_received_delta, p_shelf_delta, p_warehouse_delta,
        COALESCE(p_allocations, '[]'::jsonb), v_wh_ids, COALESCE(p_evidence_photo_ids, '[]'::jsonb), v_clean_lot,
        v_actor.id, v_actor.display_name, COALESCE(p_received_at_device_ms, 0), COALESCE(p_accommodated_at_device_ms, 0),
        v_record_type, v_clean_obs, 'CONFIRMED', v_actor.organization_id
    );

    FOR v_ev IN SELECT * FROM jsonb_array_elements(COALESCE(p_evidence_photos_payload, '[]'::jsonb))
    LOOP
        v_ev_photo_id := TRIM(COALESCE(v_ev->>'photoId', v_ev->>'photo_id'));
        v_ev_storage := TRIM(COALESCE(v_ev->>'storagePath', v_ev->>'storage_path'));
        v_ev_reused := NULLIF(TRIM(COALESCE(v_ev->>'reusedFromPhotoId', v_ev->>'reused_from_photo_id', '')), '');
        v_ev_drive_row_id := NULLIF(TRIM(COALESCE(v_ev->>'driveFileRowId', v_ev->>'drive_file_id', '')), '');
        IF v_ev_drive_row_id IS NULL AND v_ev_storage LIKE 'drive://%' THEN
            v_ev_drive_row_id := NULLIF(substring(v_ev_storage FROM '^drive://([^/]+)'), '');
        END IF;
        v_ev_sha := NULLIF(LOWER(TRIM(COALESCE(v_ev->>'sha256Hash', v_ev->>'sha256_hash', ''))), '');

        IF v_ev_reused IS NOT NULL THEN
            SELECT * INTO v_reused_row
            FROM public.evidence_photos ep
            WHERE (ep.photo_id = v_ev_reused OR ep.id = v_ev_reused)
              AND ep.organization_id = v_actor.organization_id
              AND ep.invoice_id = p_invoice_id
              AND ep.status = 'CONFIRMED'
            LIMIT 1;
            v_ev_id := 'ev_' || replace(gen_random_uuid()::text, '-', '');
            v_ev_drive_row_id := COALESCE(v_reused_row.drive_file_id, v_ev_drive_row_id);
            v_ev_storage := COALESCE(NULLIF(TRIM(COALESCE(v_reused_row.storage_path, '')), ''), v_ev_storage);
            v_ev_sha := COALESCE(NULLIF(LOWER(TRIM(COALESCE(v_reused_row.sha256_hash, ''))), ''), v_ev_sha);
        ELSE
            v_ev_id := COALESCE(NULLIF(TRIM(COALESCE(v_ev->>'id', '')), ''), 'ev_' || replace(gen_random_uuid()::text, '-', ''));
            SELECT * INTO v_existing_ev FROM public.evidence_photos ep WHERE ep.id = v_ev_id;
            IF FOUND AND (
                v_existing_ev.organization_id IS DISTINCT FROM v_actor.organization_id
                OR v_existing_ev.invoice_id IS DISTINCT FROM p_invoice_id
                OR v_existing_ev.item_id IS DISTINCT FROM p_item_id
                OR v_existing_ev.movement_id IS DISTINCT FROM v_mov_id
            ) THEN
                RAISE EXCEPTION 'EVIDENCE_ROW_CONFLICT: El identificador de evidencia % pertenece a otro movimiento histórico.', v_ev_id;
            END IF;
        END IF;

        IF v_ev_sha IS NULL AND v_ev_drive_row_id IS NOT NULL THEN
            SELECT NULLIF(LOWER(TRIM(COALESCE(df.sha256_hash, ''))), '') INTO v_ev_sha
            FROM public.drive_files df WHERE df.id = v_ev_drive_row_id;
        END IF;

        INSERT INTO public.evidence_photos (
            id, photo_id, invoice_id, item_id, movement_id, product_code, internal_product_id,
            warehouse_id, box_or_lot_id, stored_quantity, employee_uid, employee_name,
            storage_path, drive_file_id, sha256_hash, thumbnail_storage_path, local_preview_path,
            compressed_bytes, width_px, height_px, legibility_exception_used, reused_from_photo_id,
            status, organization_id
        ) VALUES (
            v_ev_id,
            v_ev_photo_id,
            p_invoice_id,
            p_item_id,
            v_mov_id,
            v_item.product_code,
            v_item.internal_product_id,
            UPPER(TRIM(COALESCE(v_ev->>'warehouseId', v_ev->>'warehouse_id', 'M1'))),
            NULLIF(TRIM(COALESCE(v_ev->>'boxOrLotId', v_ev->>'box_or_lot_id', v_clean_lot, '')), ''),
            GREATEST(0, COALESCE((v_ev->>'storedQuantity')::bigint, (v_ev->>'stored_quantity')::bigint, 0)),
            v_actor.id,
            v_actor.display_name,
            v_ev_storage,
            v_ev_drive_row_id,
            v_ev_sha,
            NULLIF(TRIM(COALESCE(v_ev->>'thumbnailStoragePath', v_ev->>'thumbnail_storage_path', '')), ''),
            NULLIF(TRIM(COALESCE(v_ev->>'localPreviewPath', v_ev->>'local_preview_path', '')), ''),
            GREATEST(0, COALESCE((v_ev->>'compressedBytes')::bigint, (v_ev->>'compressed_bytes')::bigint, 0)),
            GREATEST(0, COALESCE((v_ev->>'widthPx')::bigint, (v_ev->>'width_px')::bigint, 0)),
            GREATEST(0, COALESCE((v_ev->>'heightPx')::bigint, (v_ev->>'height_px')::bigint, 0)),
            COALESCE((v_ev->>'legibilityExceptionUsed')::boolean, (v_ev->>'legibility_exception_used')::boolean, FALSE),
            COALESCE(v_reused_row.photo_id, v_ev_reused),
            'CONFIRMED',
            v_actor.organization_id
        )
        ON CONFLICT (id) DO UPDATE SET
            drive_file_id = EXCLUDED.drive_file_id,
            storage_path = EXCLUDED.storage_path,
            sha256_hash = COALESCE(EXCLUDED.sha256_hash, public.evidence_photos.sha256_hash),
            status = 'CONFIRMED'
        WHERE public.evidence_photos.organization_id = v_actor.organization_id
          AND public.evidence_photos.invoice_id = p_invoice_id
          AND public.evidence_photos.item_id = p_item_id
          AND public.evidence_photos.movement_id = v_mov_id;
    END LOOP;

    FOR v_alloc IN SELECT * FROM jsonb_array_elements(COALESCE(p_allocations, '[]'::jsonb))
    LOOP
        v_alloc_wh := UPPER(TRIM(COALESCE(v_alloc->>'warehouseId', v_alloc->>'warehouse_id', '')));
        v_alloc_photo_id := NULLIF(TRIM(COALESCE(v_alloc->>'evidencePhotoId', v_alloc->>'evidence_photo_id', '')), '');
        v_alloc_storage := NULLIF(TRIM(COALESCE(v_alloc->>'evidenceStoragePath', v_alloc->>'evidence_storage_path', '')), '');
        IF v_alloc_storage IS NULL AND v_alloc_photo_id IS NOT NULL THEN
            SELECT ep.storage_path INTO v_alloc_storage
            FROM public.evidence_photos ep
            WHERE (ep.photo_id = v_alloc_photo_id OR ep.id = v_alloc_photo_id)
              AND ep.organization_id = v_actor.organization_id
              AND ep.invoice_id = p_invoice_id
            LIMIT 1;
        END IF;

        INSERT INTO public.reception_allocations (
            id, movement_id, invoice_id, item_id, warehouse_id, warehouse_name, quantity,
            box_or_lot_id, evidence_photo_id, evidence_storage_path, organization_id
        ) VALUES (
            'alloc_' || replace(gen_random_uuid()::text, '-', ''),
            v_mov_id, p_invoice_id, p_item_id,
            v_alloc_wh,
            COALESCE(NULLIF(TRIM(COALESCE(v_alloc->>'warehouseName', v_alloc->>'warehouse_name', '')), ''), 'Bodega ' || v_alloc_wh),
            COALESCE((v_alloc->>'quantity')::bigint, 0),
            NULLIF(TRIM(COALESCE(v_alloc->>'boxOrLotId', v_alloc->>'box_or_lot_id', v_clean_lot, '')), ''),
            v_alloc_photo_id,
            v_alloc_storage,
            v_actor.organization_id
        );
    END LOOP;

    IF v_clean_lot IS NOT NULL THEN
        INSERT INTO public.physical_lot_reservations (
            id, invoice_id, item_id, lot_key, raw_lot_label, status,
            reserved_by_uid, reserved_by_name, operation_id, quantity, organization_id, created_at, updated_at
        ) VALUES (
            p_invoice_id || '__' || v_lot_key,
            p_invoice_id, p_item_id, v_lot_key, LEFT(v_clean_lot, 120), 'CONFIRMED',
            v_actor.id, v_actor.display_name, v_clean_op_id, p_received_delta, v_actor.organization_id, NOW(), NOW()
        )
        ON CONFLICT (invoice_id, lot_key) DO UPDATE SET
            status = 'CONFIRMED',
            operation_id = v_clean_op_id,
            quantity = p_received_delta,
            updated_at = NOW();
    END IF;

    UPDATE public.invoice_items
    SET status = v_item_status,
        received_quantity = v_new_received,
        shelf_quantity = v_new_shelf,
        warehouse_quantity = v_new_warehouse,
        difference = v_diff,
        movement_count = movement_count + 1,
        zero_confirmed = (COALESCE(p_zero_confirmed, FALSE) AND v_new_received = 0),
        counted_by_uid = v_actor.id,
        counted_by_name = v_actor.display_name,
        counted_at = NOW(),
        observations = COALESCE(v_clean_obs, observations),
        warehouse_summary = COALESCE(NULLIF(v_wh_summary, ''), warehouse_summary),
        locked_by_uid = NULL,
        locked_by_name = NULL,
        lock_session_id = NULL,
        lock_expires_at_epoch_ms = NULL,
        last_operation_id = v_clean_op_id,
        version = version + 1,
        updated_at = NOW()
    WHERE id = p_item_id;

    UPDATE public.count_locks
    SET active = FALSE, updated_at = NOW()
    WHERE invoice_id = p_invoice_id
      AND item_id = p_item_id
      AND locked_by_uid = v_actor.id;

    SELECT GREATEST(1, COUNT(DISTINCT m.item_id)::INT)
    INTO v_distinct_items
    FROM public.reception_movements m
    WHERE m.invoice_id = p_invoice_id
      AND m.employee_uid = v_actor.id
      AND m.status <> 'SUPERSEDED';

    INSERT INTO public.reception_participants (
        id, invoice_id, user_id, display_name, role, status,
        movement_count, distinct_items_count, total_received_pieces, total_shelf_pieces, total_warehouse_pieces,
        organization_id
    ) VALUES (
        p_invoice_id || '__' || v_actor.id::text, p_invoice_id, v_actor.id, v_actor.display_name, v_actor.role, 'ACTIVE',
        1, v_distinct_items, p_received_delta, p_shelf_delta, p_warehouse_delta, v_actor.organization_id
    )
    ON CONFLICT (invoice_id, user_id) DO UPDATE SET
        status = CASE WHEN public.reception_participants.status = 'FINISHED' THEN 'REACTIVATED' ELSE public.reception_participants.status END,
        movement_count = public.reception_participants.movement_count + 1,
        distinct_items_count = v_distinct_items,
        total_received_pieces = public.reception_participants.total_received_pieces + p_received_delta,
        total_shelf_pieces = public.reception_participants.total_shelf_pieces + p_shelf_delta,
        total_warehouse_pieces = public.reception_participants.total_warehouse_pieces + p_warehouse_delta,
        updated_at = NOW();

    IF v_item_status = 'EXACT' THEN
        UPDATE public.incidents
        SET status = 'RESOLVED',
            resolved_by_uid = v_actor.id,
            resolved_by_name = v_actor.display_name,
            resolution_note = 'Diferencia cubierta al completar el conteo exacto.',
            updated_at = NOW()
        WHERE invoice_id = p_invoice_id
          AND item_id = p_item_id
          AND organization_id = v_actor.organization_id
          AND category = 'SUPPLIER_VARIANCE'
          AND status = 'OPEN';
    ELSIF v_item_status = 'DISCREPANCY' AND v_diff <> 0 THEN
        SELECT id INTO v_existing_inc_id
        FROM public.incidents
        WHERE invoice_id = p_invoice_id
          AND item_id = p_item_id
          AND category = 'SUPPLIER_VARIANCE'
          AND status = 'OPEN'
        LIMIT 1;

        IF v_existing_inc_id IS NULL THEN
            INSERT INTO public.incidents (
                id, invoice_id, invoice_folio, item_id, movement_id, product_code, product_description,
                incident_type, category, status, expected_quantity, reported_quantity,
                reason, reported_by_uid, reported_by_name, organization_id
            ) VALUES (
                'inc_' || replace(gen_random_uuid()::text, '-', ''),
                p_invoice_id, v_inv.folio, p_item_id, v_mov_id, v_item.product_code, v_item.description,
                CASE WHEN v_diff < 0 THEN 'SHORTAGE' ELSE 'OVERAGE' END,
                'SUPPLIER_VARIANCE', 'OPEN', v_item.expected_quantity, v_new_received,
                COALESCE(v_clean_obs, CASE WHEN v_diff < 0 THEN 'Faltante detectado en recepción' ELSE 'Sobrante detectado en recepción' END),
                v_actor.id, v_actor.display_name, v_actor.organization_id
            );
        ELSE
            UPDATE public.incidents
            SET incident_type = CASE WHEN v_diff < 0 THEN 'SHORTAGE' ELSE 'OVERAGE' END,
                reported_quantity = v_new_received,
                movement_id = v_mov_id,
                reason = COALESCE(v_clean_obs, reason),
                updated_at = NOW()
            WHERE id = v_existing_inc_id;
        END IF;
    END IF;

    PERFORM public.fn_recompute_invoice_totals(p_invoice_id);

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, metadata, summary, organization_id, created_at
    ) VALUES (
        'aud_' || replace(gen_random_uuid()::text, '-', ''),
        'RECEPTION_MOVEMENT_RECORDED',
        v_actor.id, v_actor.display_name, v_actor.role, 'reception_movements', v_mov_id,
        v_clean_obs,
        jsonb_build_object(
            'invoice_id', p_invoice_id,
            'item_id', p_item_id,
            'operation_id', v_clean_op_id,
            'received_delta', p_received_delta,
            'shelf_delta', p_shelf_delta,
            'warehouse_delta', p_warehouse_delta,
            'mark_complete', COALESCE(p_mark_complete, FALSE),
            'item_status', v_item_status
        ),
        'Registró movimiento de ' || p_received_delta || ' pza(s) para código ' || v_item.product_code || ' (folio ' || v_inv.folio || ').',
        v_actor.organization_id, NOW()
    );

    v_existing_op := jsonb_build_object(
        'movement_id', v_mov_id,
        'operation_id', v_clean_op_id,
        'item_status', v_item_status,
        'new_received', v_new_received,
        'idempotent_replay', FALSE
    );

    INSERT INTO public.operation_ids (
        operation_id, op_type, actor_uid, invoice_id, organization_id, item_id, payload_sha256, result_json
    ) VALUES (
        v_clean_op_id, 'RECORD_MOVEMENT', v_actor.id, p_invoice_id, v_actor.organization_id, p_item_id, v_payload_sha, v_existing_op
    );

    RETURN v_existing_op;
END;
$$;

DROP FUNCTION IF EXISTS public.fn_attach_reception_evidence_photo(TEXT, TEXT, TEXT, TEXT, TEXT, BIGINT, TEXT, TEXT, TEXT, BIGINT);

CREATE OR REPLACE FUNCTION public.fn_attach_reception_evidence_photo(
    p_invoice_id TEXT,
    p_item_id TEXT,
    p_movement_id TEXT,
    p_photo_id TEXT,
    p_warehouse_id TEXT,
    p_stored_quantity BIGINT,
    p_storage_path TEXT,
    p_drive_row_id TEXT DEFAULT NULL,
    p_sha256_hash TEXT DEFAULT NULL,
    p_compressed_bytes BIGINT DEFAULT 0
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_inv public.invoices%ROWTYPE;
    v_item public.invoice_items%ROWTYPE;
    v_mov public.reception_movements%ROWTYPE;
    v_drive_row public.drive_files%ROWTYPE;
    v_existing_ev public.evidence_photos%ROWTYPE;
    v_clean_photo_id TEXT := NULLIF(TRIM(COALESCE(p_photo_id, '')), '');
    v_clean_storage TEXT := NULLIF(TRIM(COALESCE(p_storage_path, '')), '');
    v_clean_wh TEXT := UPPER(TRIM(COALESCE(p_warehouse_id, 'M1')));
    v_drive_row_id TEXT := NULLIF(TRIM(COALESCE(p_drive_row_id, '')), '');
    v_clean_sha TEXT := NULLIF(LOWER(TRIM(COALESCE(p_sha256_hash, ''))), '');
    v_res public.evidence_photos%ROWTYPE;
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;
    IF v_clean_photo_id IS NULL OR v_clean_storage IS NULL THEN
        RAISE EXCEPTION 'Identificador de fotografía y ruta Drive son obligatorios.';
    END IF;
    IF v_clean_wh !~ '^M([1-9]|[1-9][0-9]{1,2}|1000)$' THEN
        RAISE EXCEPTION 'Bodega inválida (%).', v_clean_wh;
    END IF;

    SELECT * INTO v_inv FROM public.invoices WHERE id = p_invoice_id AND organization_id = v_actor.organization_id;
    IF NOT FOUND THEN RAISE EXCEPTION 'Factura no encontrada en tu organización.'; END IF;

    SELECT * INTO v_item FROM public.invoice_items WHERE id = p_item_id AND invoice_id = p_invoice_id AND organization_id = v_actor.organization_id;
    IF NOT FOUND THEN RAISE EXCEPTION 'Partida no encontrada en la factura.'; END IF;

    SELECT * INTO v_mov FROM public.reception_movements
    WHERE (id = p_movement_id OR operation_id = p_movement_id)
      AND invoice_id = p_invoice_id
      AND organization_id = v_actor.organization_id
    LIMIT 1;
    IF NOT FOUND THEN RAISE EXCEPTION 'Movimiento relacionado no encontrado.'; END IF;

    IF v_drive_row_id IS NULL AND v_clean_storage LIKE 'drive://%' THEN
        v_drive_row_id := NULLIF(substring(v_clean_storage FROM '^drive://([^/]+)'), '');
    END IF;
    IF v_drive_row_id IS NULL THEN
        RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: Se requiere un archivo real registrado en Google Drive.';
    END IF;

    SELECT * INTO v_drive_row
    FROM public.drive_files df
    WHERE df.id = v_drive_row_id
      AND df.organization_id = v_actor.organization_id
      AND NULLIF(TRIM(COALESCE(df.drive_file_id, '')), '') IS NOT NULL
      AND df.category = 'EVIDENCIA_FOTO'
      AND df.folder_path LIKE 'MATHERRAM/Evidencias/%'
      AND (df.invoice_id IS NULL OR df.invoice_id = p_invoice_id);
    IF NOT FOUND THEN
        RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: El archivo de evidencia (%) no corresponde a una fotografía de recepción válida en esta factura.', v_drive_row_id;
    END IF;

    IF v_clean_sha IS NOT NULL AND NULLIF(LOWER(TRIM(COALESCE(v_drive_row.sha256_hash, ''))), '') IS NOT NULL
       AND LOWER(TRIM(v_drive_row.sha256_hash)) IS DISTINCT FROM v_clean_sha THEN
        RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: El SHA-256 de la evidencia (%) no coincide con Drive.', v_clean_photo_id;
    END IF;
    v_clean_sha := COALESCE(v_clean_sha, NULLIF(LOWER(TRIM(COALESCE(v_drive_row.sha256_hash, ''))), ''));

    SELECT * INTO v_existing_ev FROM public.evidence_photos ep WHERE ep.id = v_clean_photo_id;
    IF FOUND AND (
        v_existing_ev.organization_id IS DISTINCT FROM v_actor.organization_id
        OR v_existing_ev.invoice_id IS DISTINCT FROM p_invoice_id
        OR v_existing_ev.item_id IS DISTINCT FROM p_item_id
        OR v_existing_ev.movement_id IS DISTINCT FROM v_mov.id
    ) THEN
        RAISE EXCEPTION 'EVIDENCE_ROW_CONFLICT: La fotografía % pertenece a otro movimiento histórico.', v_clean_photo_id;
    END IF;

    INSERT INTO public.evidence_photos (
        id, photo_id, invoice_id, item_id, movement_id, product_code, internal_product_id,
        warehouse_id, stored_quantity, employee_uid, employee_name, storage_path, drive_file_id,
        sha256_hash, compressed_bytes, status, organization_id
    ) VALUES (
        v_clean_photo_id, v_clean_photo_id, p_invoice_id, p_item_id, v_mov.id,
        v_item.product_code, v_item.internal_product_id, v_clean_wh,
        GREATEST(0, COALESCE(p_stored_quantity, 0)), v_actor.id, v_actor.display_name,
        v_clean_storage, v_drive_row_id, v_clean_sha,
        GREATEST(0, COALESCE(p_compressed_bytes, 0)), 'CONFIRMED', v_actor.organization_id
    )
    ON CONFLICT (id) DO UPDATE SET
        storage_path = EXCLUDED.storage_path,
        drive_file_id = EXCLUDED.drive_file_id,
        sha256_hash = COALESCE(EXCLUDED.sha256_hash, public.evidence_photos.sha256_hash),
        status = 'CONFIRMED'
    WHERE public.evidence_photos.organization_id = v_actor.organization_id
      AND public.evidence_photos.invoice_id = p_invoice_id
      AND public.evidence_photos.item_id = p_item_id
      AND public.evidence_photos.movement_id = v_mov.id
    RETURNING * INTO v_res;

    RETURN to_jsonb(v_res);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_approve_correction_v2(
    p_incident_id TEXT,
    p_approve BOOLEAN,
    p_note TEXT DEFAULT '',
    p_target_movement_id TEXT DEFAULT NULL,
    p_proposed_allocations JSONB DEFAULT NULL,
    p_evidence_photos JSONB DEFAULT '[]'::jsonb,
    p_operation_id TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_inc public.incidents%ROWTYPE;
    v_inv public.invoices%ROWTYPE;
    v_item public.invoice_items%ROWTYPE;
    v_prev_rec BIGINT;
    v_prev_shelf BIGINT;
    v_prev_wh BIGINT;
    v_new_rec BIGINT;
    v_new_shelf BIGINT;
    v_new_wh BIGINT;
    v_diff BIGINT;
    v_new_status TEXT;
    v_allocs JSONB := '[]'::jsonb;
    v_wh_ids JSONB := '[]'::jsonb;
    v_wh_summary TEXT;
    v_alloc_sum BIGINT := 0;
    v_alloc JSONB;
    v_wh TEXT;
    v_qty BIGINT;
    v_clean_op_id TEXT := NULLIF(TRIM(COALESCE(p_operation_id, '')), '');
    v_op_id TEXT := 'cor_' || replace(gen_random_uuid()::text, '-', '');
    v_payload_sha TEXT;
    v_existing_op public.operation_ids%ROWTYPE;
    v_obs_text TEXT;
    v_now_ms BIGINT := (EXTRACT(EPOCH FROM NOW()) * 1000)::BIGINT;
    v_prior_wh_total BIGINT := 0;
    v_alloc_idx INT := 0;
    v_alloc_count INT := 0;
    v_allocated_running BIGINT := 0;
    v_ev JSONB;
    v_ev_photo_id TEXT;
    v_ev_storage TEXT;
    v_ev_drive_row_id TEXT;
    v_ev_sha TEXT;
    v_drive_row public.drive_files%ROWTYPE;
    v_valid_photo_ids TEXT[] := ARRAY[]::TEXT[];
    v_alloc_photo_id TEXT;
    v_alloc_storage TEXT;
    v_prior_rec RECORD;
    v_existing_inc_id TEXT;
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden resolver correcciones.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    v_payload_sha := encode(
        sha256(
            convert_to(
                jsonb_build_object(
                    'incident_id', COALESCE(p_incident_id, ''),
                    'approve', COALESCE(p_approve, FALSE),
                    'note', TRIM(COALESCE(p_note, '')),
                    'target_movement_id', COALESCE(p_target_movement_id, ''),
                    'proposed_allocations', COALESCE(p_proposed_allocations, '[]'::jsonb),
                    'evidence_photos', COALESCE(p_evidence_photos, '[]'::jsonb)
                )::TEXT,
                'UTF8'
            )
        ),
        'hex'
    );

    IF v_clean_op_id IS NOT NULL THEN
        PERFORM pg_advisory_xact_lock(hashtext('op|' || v_actor.organization_id || '|' || v_clean_op_id));
        SELECT * INTO v_existing_op
        FROM public.operation_ids o
        WHERE o.operation_id = v_clean_op_id;
        IF FOUND THEN
            IF (v_existing_op.organization_id IS NOT NULL AND v_existing_op.organization_id IS DISTINCT FROM v_actor.organization_id)
               OR v_existing_op.op_type IS DISTINCT FROM 'APPROVE_CORRECTION'
               OR (v_existing_op.payload_sha256 IS NOT NULL AND v_existing_op.payload_sha256 IS DISTINCT FROM v_payload_sha) THEN
                RAISE EXCEPTION 'IDEMPOTENCY_CONFLICT: El operation_id % ya fue utilizado con otros parámetros.', v_clean_op_id;
            END IF;
            RETURN v_existing_op.result_json;
        END IF;
        v_op_id := v_clean_op_id;
    END IF;

    SELECT * INTO v_inc
    FROM public.incidents
    WHERE id = p_incident_id AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Incidencia no encontrada.'; END IF;
    IF v_inc.status <> 'OPEN' THEN
        RAISE EXCEPTION 'Esta solicitud ya fue atendida (%).', v_inc.status;
    END IF;

    SELECT * INTO v_inv
    FROM public.invoices
    WHERE id = v_inc.invoice_id AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'La factura relacionada ya no existe.'; END IF;
    IF v_inv.status IN ('CLOSED_CLEAN', 'CLOSED_WITH_INCIDENTS', 'CANCELLED') THEN
        RAISE EXCEPTION 'La factura ya fue cerrada; reábrela primero con auditoría.';
    END IF;

    IF p_approve AND v_inc.item_id IS NOT NULL AND v_inc.proposed_received_quantity IS NOT NULL THEN
        SELECT * INTO v_item
        FROM public.invoice_items
        WHERE id = v_inc.item_id AND invoice_id = v_inc.invoice_id AND organization_id = v_actor.organization_id
        FOR UPDATE;
        IF NOT FOUND THEN RAISE EXCEPTION 'La partida relacionada ya no existe.'; END IF;

        v_prev_rec := COALESCE(v_item.received_quantity, 0);
        v_prev_shelf := COALESCE(v_item.shelf_quantity, 0);
        v_prev_wh := COALESCE(v_item.warehouse_quantity, 0);

        v_new_rec := GREATEST(0, v_inc.proposed_received_quantity);
        v_new_shelf := GREATEST(0, COALESCE(v_inc.proposed_shelf_quantity, 0));
        IF v_new_shelf > v_new_rec THEN
            RAISE EXCEPTION 'Distribución anaquel/bodega inválida.';
        END IF;
        v_new_wh := v_new_rec - v_new_shelf;
        v_diff := v_new_rec - v_item.expected_quantity;
        v_new_status := CASE WHEN v_new_rec = v_item.expected_quantity THEN 'EXACT' ELSE 'DISCREPANCY' END;
        v_obs_text := LEFT('Corrección autorizada por ' || v_actor.display_name || ': ' || COALESCE(NULLIF(TRIM(p_note), ''), v_inc.reason, ''), 1000);

        FOR v_ev IN SELECT * FROM jsonb_array_elements(COALESCE(p_evidence_photos, '[]'::jsonb))
        LOOP
            v_ev_photo_id := NULLIF(TRIM(COALESCE(v_ev->>'photoId', v_ev->>'photo_id', '')), '');
            v_ev_storage := NULLIF(TRIM(COALESCE(v_ev->>'storagePath', v_ev->>'storage_path', '')), '');
            v_ev_drive_row_id := NULLIF(TRIM(COALESCE(v_ev->>'driveFileRowId', v_ev->>'drive_file_id', '')), '');
            v_ev_sha := NULLIF(LOWER(TRIM(COALESCE(v_ev->>'sha256Hash', v_ev->>'sha256_hash', ''))), '');
            IF v_ev_drive_row_id IS NULL AND COALESCE(v_ev_storage, '') LIKE 'drive://%' THEN
                v_ev_drive_row_id := NULLIF(substring(v_ev_storage FROM '^drive://([^/]+)'), '');
            END IF;
            IF v_ev_photo_id IS NULL OR v_ev_storage IS NULL OR v_ev_drive_row_id IS NULL THEN
                RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: Cada fotografía en la corrección requiere identificador, ruta y archivo Drive válido.';
            END IF;
            SELECT * INTO v_drive_row
            FROM public.drive_files df
            WHERE df.id = v_ev_drive_row_id
              AND df.organization_id = v_inv.organization_id
              AND NULLIF(TRIM(COALESCE(df.drive_file_id, '')), '') IS NOT NULL
              AND df.category = 'EVIDENCIA_FOTO'
              AND df.folder_path LIKE 'MATHERRAM/Evidencias/%'
              AND (df.invoice_id IS NULL OR df.invoice_id = v_inc.invoice_id);
            IF NOT FOUND THEN
                RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: Archivo Drive de corrección (%) no es fotografía válida para esta recepción.', v_ev_drive_row_id;
            END IF;
            IF v_ev_sha IS NOT NULL AND NULLIF(LOWER(TRIM(COALESCE(v_drive_row.sha256_hash, ''))), '') IS NOT NULL
               AND LOWER(TRIM(v_drive_row.sha256_hash)) IS DISTINCT FROM v_ev_sha THEN
                RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: El SHA-256 de la fotografía (%) no coincide con Drive.', v_ev_photo_id;
            END IF;
            v_valid_photo_ids := array_append(v_valid_photo_ids, v_ev_photo_id);
        END LOOP;

        IF v_new_wh > 0 THEN
            IF p_proposed_allocations IS NOT NULL
               AND jsonb_typeof(p_proposed_allocations) = 'array'
               AND jsonb_array_length(p_proposed_allocations) > 0 THEN
                FOR v_alloc IN SELECT * FROM jsonb_array_elements(p_proposed_allocations)
                LOOP
                    v_wh := UPPER(TRIM(COALESCE(v_alloc->>'warehouseId', v_alloc->>'warehouse_id', '')));
                    v_qty := COALESCE((v_alloc->>'quantity')::bigint, 0);
                    v_alloc_photo_id := NULLIF(TRIM(COALESCE(v_alloc->>'evidencePhotoId', v_alloc->>'evidence_photo_id', '')), '');
                    v_alloc_storage := NULLIF(TRIM(COALESCE(v_alloc->>'evidenceStoragePath', v_alloc->>'evidence_storage_path', '')), '');

                    IF v_wh !~ '^M([1-9]|[1-9][0-9]{1,2}|1000)$' THEN
                        RAISE EXCEPTION 'Bodega inválida en corrección: %', v_wh;
                    END IF;
                    IF NOT EXISTS (
                        SELECT 1 FROM public.warehouses w
                        WHERE w.id = v_wh AND w.organization_id = v_inv.organization_id AND w.active = TRUE
                    ) THEN
                        RAISE EXCEPTION 'La bodega % no está activa en tu organización.', v_wh;
                    END IF;
                    IF v_qty <= 0 THEN
                        RAISE EXCEPTION 'Cada bodega en la corrección debe tener cantidad mayor a cero.';
                    END IF;
                    IF v_alloc_photo_id IS NULL THEN
                        SELECT ep.photo_id, ep.storage_path
                        INTO v_alloc_photo_id, v_alloc_storage
                        FROM public.evidence_photos ep
                        JOIN public.drive_files df ON df.id = ep.drive_file_id AND df.organization_id = v_inv.organization_id
                        WHERE ep.invoice_id = v_inc.invoice_id
                          AND ep.item_id = v_inc.item_id
                          AND ep.organization_id = v_inv.organization_id
                          AND ep.status = 'CONFIRMED'
                          AND NULLIF(TRIM(COALESCE(ep.storage_path, '')), '') IS NOT NULL
                          AND NULLIF(TRIM(COALESCE(df.drive_file_id, '')), '') IS NOT NULL
                          AND df.category = 'EVIDENCIA_FOTO'
                          AND df.folder_path LIKE 'MATHERRAM/Evidencias/%'
                          AND (df.invoice_id IS NULL OR df.invoice_id = v_inc.invoice_id)
                        ORDER BY (ep.warehouse_id = v_wh) DESC, ep.created_at DESC
                        LIMIT 1;
                    END IF;
                    IF v_alloc_photo_id IS NULL THEN
                        RAISE EXCEPTION 'Cada asignación en bodega (%) requiere evidencia fotográfica vinculada.', v_wh;
                    END IF;
                    IF NOT (v_alloc_photo_id = ANY(v_valid_photo_ids)) THEN
                        SELECT ep.storage_path INTO v_alloc_storage
                        FROM public.evidence_photos ep
                        JOIN public.drive_files df ON df.id = ep.drive_file_id AND df.organization_id = v_inv.organization_id
                        WHERE (ep.photo_id = v_alloc_photo_id OR ep.id = v_alloc_photo_id)
                          AND ep.organization_id = v_inv.organization_id
                          AND ep.invoice_id = v_inc.invoice_id
                          AND ep.status = 'CONFIRMED'
                          AND NULLIF(TRIM(COALESCE(ep.storage_path, '')), '') IS NOT NULL
                          AND NULLIF(TRIM(COALESCE(df.drive_file_id, '')), '') IS NOT NULL
                          AND df.category = 'EVIDENCIA_FOTO'
                          AND df.folder_path LIKE 'MATHERRAM/Evidencias/%'
                          AND (df.invoice_id IS NULL OR df.invoice_id = v_inc.invoice_id)
                        LIMIT 1;
                        IF NOT FOUND THEN
                            RAISE EXCEPTION 'La evidencia (%) referenciada en bodega % no existe o no es fotografía válida de esta recepción.', v_alloc_photo_id, v_wh;
                        END IF;
                    END IF;
                    v_alloc_sum := v_alloc_sum + v_qty;
                    v_allocs := v_allocs || jsonb_build_array(
                        jsonb_build_object(
                            'warehouseId', v_wh,
                            'warehouseName', COALESCE(NULLIF(TRIM(COALESCE(v_alloc->>'warehouseName', '')), ''), 'Bodega ' || v_wh),
                            'quantity', v_qty,
                            'evidencePhotoId', v_alloc_photo_id,
                            'evidenceStoragePath', v_alloc_storage
                        )
                    );
                END LOOP;
                IF v_alloc_sum <> v_new_wh THEN
                    RAISE EXCEPTION 'La suma de bodegas en corrección (%) debe igualar %.', v_alloc_sum, v_new_wh;
                END IF;
            ELSE
                SELECT COALESCE(SUM(ra.quantity), 0), COUNT(DISTINCT ra.warehouse_id)
                INTO v_prior_wh_total, v_alloc_count
                FROM public.reception_allocations ra
                JOIN public.reception_movements rm ON rm.id = ra.movement_id
                WHERE ra.invoice_id = v_inc.invoice_id
                  AND ra.item_id = v_inc.item_id
                  AND rm.status <> 'SUPERSEDED'
                  AND ra.quantity > 0;

                IF v_prior_wh_total = 0 OR v_alloc_count = 0 THEN
                    RAISE EXCEPTION 'No existe distribución previa en bodega; especifica las bodegas M1-M1000 para la corrección.';
                END IF;

                FOR v_prior_rec IN
                    SELECT ra.warehouse_id,
                           MAX(ra.warehouse_name) AS warehouse_name,
                           SUM(ra.quantity) AS total_qty,
                           MAX(NULLIF(TRIM(COALESCE(ra.evidence_photo_id, '')), '')) AS evidence_photo_id,
                           MAX(NULLIF(TRIM(COALESCE(ra.evidence_storage_path, '')), '')) AS evidence_storage_path
                    FROM public.reception_allocations ra
                    JOIN public.reception_movements rm ON rm.id = ra.movement_id
                    WHERE ra.invoice_id = v_inc.invoice_id
                      AND ra.item_id = v_inc.item_id
                      AND rm.status <> 'SUPERSEDED'
                      AND ra.quantity > 0
                    GROUP BY ra.warehouse_id
                    ORDER BY SUM(ra.quantity) DESC, ra.warehouse_id ASC
                LOOP
                    v_alloc_idx := v_alloc_idx + 1;
                    IF v_alloc_idx = v_alloc_count THEN
                        v_qty := GREATEST(0, v_new_wh - v_allocated_running);
                    ELSE
                        v_qty := GREATEST(0, FLOOR((v_prior_rec.total_qty::NUMERIC / v_prior_wh_total::NUMERIC) * v_new_wh)::BIGINT);
                        v_allocated_running := v_allocated_running + v_qty;
                    END IF;
                    IF v_qty > 0 THEN
                        v_alloc_photo_id := v_prior_rec.evidence_photo_id;
                        v_alloc_storage := v_prior_rec.evidence_storage_path;
                        IF v_alloc_photo_id IS NULL THEN
                            SELECT ep.photo_id, ep.storage_path
                            INTO v_alloc_photo_id, v_alloc_storage
                            FROM public.evidence_photos ep
                            JOIN public.drive_files df ON df.id = ep.drive_file_id AND df.organization_id = v_inv.organization_id
                            WHERE ep.invoice_id = v_inc.invoice_id
                              AND ep.item_id = v_inc.item_id
                              AND ep.organization_id = v_inv.organization_id
                              AND ep.status = 'CONFIRMED'
                              AND NULLIF(TRIM(COALESCE(ep.storage_path, '')), '') IS NOT NULL
                              AND NULLIF(TRIM(COALESCE(df.drive_file_id, '')), '') IS NOT NULL
                              AND df.category = 'EVIDENCIA_FOTO'
                              AND df.folder_path LIKE 'MATHERRAM/Evidencias/%'
                              AND (df.invoice_id IS NULL OR df.invoice_id = v_inc.invoice_id)
                            ORDER BY (ep.warehouse_id = v_prior_rec.warehouse_id) DESC, ep.created_at DESC
                            LIMIT 1;
                        END IF;
                        IF v_alloc_photo_id IS NULL THEN
                            RAISE EXCEPTION 'La bodega % requiere evidencia fotográfica confirmada para aprobar la corrección.', v_prior_rec.warehouse_id;
                        END IF;
                        v_allocs := v_allocs || jsonb_build_array(
                            jsonb_build_object(
                                'warehouseId', v_prior_rec.warehouse_id,
                                'warehouseName', COALESCE(NULLIF(v_prior_rec.warehouse_name, ''), 'Bodega ' || v_prior_rec.warehouse_id),
                                'quantity', v_qty,
                                'evidencePhotoId', v_alloc_photo_id,
                                'evidenceStoragePath', v_alloc_storage
                            )
                        );
                    END IF;
                END LOOP;
            END IF;

            SELECT COALESCE(jsonb_agg(elem->>'warehouseId'), '[]'::jsonb),
                   string_agg((elem->>'warehouseName' || ': ' || (elem->>'quantity')), ' · ')
            INTO v_wh_ids, v_wh_summary
            FROM jsonb_array_elements(v_allocs) elem;
        END IF;

        UPDATE public.reception_movements
        SET status = 'SUPERSEDED',
            updated_at = NOW()
        WHERE invoice_id = v_inc.invoice_id
          AND item_id = v_inc.item_id
          AND status <> 'SUPERSEDED'
          AND (p_target_movement_id IS NULL OR id = p_target_movement_id);

        INSERT INTO public.reception_movements (
            id, operation_id, invoice_id, invoice_folio, item_id, internal_product_id,
            provider_code, catalog_code1, catalog_code2, invoice_description, master_product_name,
            expected_invoice_quantity, received_quantity, shelf_quantity, warehouse_quantity,
            allocations, warehouse_ids, evidence_photo_ids, box_or_lot_id,
            employee_uid, employee_name, received_at_device_ms, accommodated_at_device_ms,
            record_type, observations, authorized_by_uid, authorized_by_name, status, organization_id
        ) VALUES (
            v_op_id, v_op_id, v_inc.invoice_id, v_inv.folio, v_inc.item_id, v_item.internal_product_id,
            v_item.product_code, v_item.catalog_code1, v_item.catalog_code2, v_item.description, v_item.matched_product_name,
            v_item.expected_quantity, v_new_rec, v_new_shelf, v_new_wh,
            v_allocs, v_wh_ids, COALESCE((SELECT jsonb_agg(DISTINCT elem->>'evidencePhotoId') FROM jsonb_array_elements(v_allocs) elem WHERE COALESCE(elem->>'evidencePhotoId', '') <> ''), '[]'::jsonb), NULL,
            COALESCE(v_inc.reported_by_uid, v_actor.id),
            COALESCE(NULLIF(v_inc.reported_by_name, ''), v_actor.display_name),
            v_now_ms, v_now_ms,
            'AUTHORIZED_CORRECTION', v_obs_text, v_actor.id, v_actor.display_name, 'CONFIRMED', v_inv.organization_id
        );

        FOR v_ev IN SELECT * FROM jsonb_array_elements(COALESCE(p_evidence_photos, '[]'::jsonb))
        LOOP
            v_ev_photo_id := NULLIF(TRIM(COALESCE(v_ev->>'photoId', v_ev->>'photo_id', '')), '');
            v_ev_storage := NULLIF(TRIM(COALESCE(v_ev->>'storagePath', v_ev->>'storage_path', '')), '');
            v_ev_drive_row_id := NULLIF(TRIM(COALESCE(v_ev->>'driveFileRowId', v_ev->>'drive_file_id', '')), '');
            IF v_ev_drive_row_id IS NULL AND COALESCE(v_ev_storage, '') LIKE 'drive://%' THEN
                v_ev_drive_row_id := NULLIF(substring(v_ev_storage FROM '^drive://([^/]+)'), '');
            END IF;
            v_ev_sha := NULLIF(LOWER(TRIM(COALESCE(v_ev->>'sha256Hash', v_ev->>'sha256_hash', ''))), '');
            IF v_ev_sha IS NULL AND v_ev_drive_row_id IS NOT NULL THEN
                SELECT NULLIF(LOWER(TRIM(COALESCE(df.sha256_hash, ''))), '') INTO v_ev_sha
                FROM public.drive_files df WHERE df.id = v_ev_drive_row_id;
            END IF;
            INSERT INTO public.evidence_photos (
                id, photo_id, invoice_id, item_id, movement_id, product_code, internal_product_id,
                warehouse_id, stored_quantity, employee_uid, employee_name, storage_path, drive_file_id,
                sha256_hash, compressed_bytes, status, organization_id
            ) VALUES (
                'ev_' || replace(gen_random_uuid()::text, '-', ''),
                v_ev_photo_id, v_inc.invoice_id, v_inc.item_id, v_op_id,
                v_item.product_code, v_item.internal_product_id,
                UPPER(TRIM(COALESCE(v_ev->>'warehouseId', v_ev->>'warehouse_id', 'M1'))),
                GREATEST(0, COALESCE((v_ev->>'storedQuantity')::bigint, v_new_wh)),
                v_actor.id, v_actor.display_name, v_ev_storage, v_ev_drive_row_id,
                v_ev_sha,
                GREATEST(0, COALESCE((v_ev->>'compressedBytes')::bigint, 0)),
                'CONFIRMED', v_inv.organization_id
            );
        END LOOP;

        FOR v_alloc IN SELECT * FROM jsonb_array_elements(v_allocs)
        LOOP
            INSERT INTO public.reception_allocations (
                id, movement_id, invoice_id, item_id, warehouse_id, warehouse_name, quantity,
                evidence_photo_id, evidence_storage_path, organization_id
            ) VALUES (
                'alloc_' || replace(gen_random_uuid()::text, '-', ''),
                v_op_id, v_inc.invoice_id, v_inc.item_id,
                v_alloc->>'warehouseId', v_alloc->>'warehouseName', (v_alloc->>'quantity')::bigint,
                v_alloc->>'evidencePhotoId', v_alloc->>'evidenceStoragePath', v_inv.organization_id
            );
        END LOOP;

        UPDATE public.invoice_items
        SET status = v_new_status,
            received_quantity = v_new_rec,
            shelf_quantity = v_new_shelf,
            warehouse_quantity = v_new_wh,
            difference = v_diff,
            zero_confirmed = (v_new_rec = 0),
            observations = v_obs_text,
            warehouse_summary = v_wh_summary,
            last_operation_id = v_op_id,
            version = version + 1,
            updated_at = NOW()
        WHERE id = v_inc.item_id;

        IF v_new_status = 'EXACT' THEN
            UPDATE public.incidents
            SET status = 'RESOLVED',
                resolved_by_uid = v_actor.id,
                resolved_by_name = v_actor.display_name,
                resolution_note = 'Diferencia cubierta por corrección autorizada.',
                updated_at = NOW()
            WHERE invoice_id = v_inc.invoice_id
              AND item_id = v_inc.item_id
              AND organization_id = v_inv.organization_id
              AND category = 'SUPPLIER_VARIANCE'
              AND status = 'OPEN';
        ELSIF v_diff <> 0 THEN
            SELECT id INTO v_existing_inc_id
            FROM public.incidents
            WHERE invoice_id = v_inc.invoice_id
              AND item_id = v_inc.item_id
              AND organization_id = v_inv.organization_id
              AND category = 'SUPPLIER_VARIANCE'
              AND status = 'OPEN'
            LIMIT 1;
            IF v_existing_inc_id IS NOT NULL THEN
                UPDATE public.incidents
                SET incident_type = CASE WHEN v_diff < 0 THEN 'SHORTAGE' ELSE 'OVERAGE' END,
                    reported_quantity = v_new_rec,
                    movement_id = v_op_id,
                    updated_at = NOW()
                WHERE id = v_existing_inc_id;
            END IF;
        END IF;

        INSERT INTO public.audit_logs (
            id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
            reason, metadata, summary, organization_id, created_at
        ) VALUES (
            'aud_' || replace(gen_random_uuid()::text, '-', ''),
            'CORRECTION_APPROVED',
            v_actor.id, v_actor.display_name, v_actor.role, 'incidents', v_inc.id,
            LEFT(v_obs_text, 300),
            jsonb_build_object(
                'invoice_id', v_inc.invoice_id,
                'item_id', v_inc.item_id,
                'movement_id', v_op_id,
                'requested_by', v_inc.reported_by_name,
                'previous_received', v_prev_rec,
                'previous_shelf', v_prev_shelf,
                'previous_warehouse', v_prev_wh,
                'new_received', v_new_rec,
                'new_shelf', v_new_shelf,
                'new_warehouse', v_new_wh,
                'allocations', v_allocs
            ),
            'Autorizó corrección para ' || v_item.product_code || ': ' || v_prev_rec || ' -> ' || v_new_rec || ' pzas.',
            v_inv.organization_id, NOW()
        );
    END IF;

    UPDATE public.incidents
    SET status = CASE WHEN p_approve THEN 'APPROVED' ELSE 'REJECTED' END,
        resolved_by_uid = v_actor.id,
        resolved_by_name = v_actor.display_name,
        resolution_note = COALESCE(NULLIF(TRIM(p_note), ''), CASE WHEN p_approve THEN 'Corrección aplicada.' ELSE 'Rechazada.' END),
        updated_at = NOW()
    WHERE id = p_incident_id
    RETURNING * INTO v_inc;

    IF NOT p_approve THEN
        INSERT INTO public.audit_logs (
            id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
            reason, summary, organization_id, created_at
        ) VALUES (
            'aud_' || replace(gen_random_uuid()::text, '-', ''),
            'CORRECTION_REJECTED',
            v_actor.id, v_actor.display_name, v_actor.role, 'incidents', v_inc.id,
            LEFT(COALESCE(NULLIF(TRIM(p_note), ''), 'Rechazada'), 300),
            'Rechazó corrección de partida ' || v_inc.product_code || ' (folio ' || v_inc.invoice_folio || ').',
            v_inv.organization_id, NOW()
        );
    END IF;

    IF p_approve AND v_inc.item_id IS NOT NULL THEN
        PERFORM public.fn_recompute_invoice_totals(v_inc.invoice_id);
    END IF;

    IF v_clean_op_id IS NOT NULL THEN
        INSERT INTO public.operation_ids (
            operation_id, op_type, actor_uid, invoice_id, organization_id, item_id, payload_sha256, result_json
        ) VALUES (
            v_clean_op_id, 'APPROVE_CORRECTION', v_actor.id, v_inc.invoice_id, v_inv.organization_id, v_inc.item_id, v_payload_sha, to_jsonb(v_inc)
        );
    END IF;

    RETURN to_jsonb(v_inc);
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

    -- Block closure while ANY device has unresolved pending/conflicted offline ops (no time-window expiry)
    SELECT COUNT(*), COALESCE(string_agg(DISTINCT dsh.user_name, ', '), '')
    INTO v_pending_devices, v_pending_device_names
    FROM public.device_sync_heartbeats dsh
    WHERE dsh.organization_id = v_actor.organization_id
      AND dsh.resolved_at IS NULL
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

    -- Require real CONFIRMED EVIDENCIA_FOTO evidence_photos in MATHERRAM/Evidencias/ tied to this invoice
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
-- 4. DETERMINISTIC PRODUCT COMPATIBILITY VALIDATOR & SERVER ENFORCEMENT
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_text_strip_accents(p_input TEXT)
RETURNS TEXT
LANGUAGE SQL
IMMUTABLE
STRICT
AS $$
    SELECT translate(
        p_input,
        'áàäâãåéèëêíìïîóòöôõúùüûñçÁÀÄÂÃÅÉÈËÊÍÌÏÎÓÒÖÔÕÚÙÜÛÑÇ',
        'aaaaaaeeeeiiiiooooouuuuncAAAAAAEEEEIIIIOOOOOUUUUNC'
    );
$$;

CREATE OR REPLACE FUNCTION public.fn_parse_number_or_fraction(p_raw TEXT)
RETURNS DOUBLE PRECISION
LANGUAGE plpgsql
IMMUTABLE
AS $$
DECLARE
    v_clean TEXT := TRIM(COALESCE(p_raw, ''));
    v_parts TEXT[];
    v_num DOUBLE PRECISION;
    v_den DOUBLE PRECISION;
BEGIN
    IF v_clean = '' THEN RETURN NULL; END IF;
    IF POSITION('/' IN v_clean) > 0 THEN
        v_parts := string_to_array(v_clean, '/');
        IF array_length(v_parts, 1) = 2 THEN
            v_num := NULLIF(TRIM(v_parts[1]), '')::DOUBLE PRECISION;
            v_den := NULLIF(TRIM(v_parts[2]), '')::DOUBLE PRECISION;
            IF v_num IS NOT NULL AND v_den IS NOT NULL AND v_den <> 0.0 THEN
                RETURN v_num / v_den;
            END IF;
        END IF;
        RETURN NULL;
    END IF;
    RETURN v_clean::DOUBLE PRECISION;
EXCEPTION WHEN OTHERS THEN
    RETURN NULL;
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_levenshtein_similarity(p_a TEXT, p_b TEXT)
RETURNS DOUBLE PRECISION
LANGUAGE plpgsql
IMMUTABLE
AS $$
DECLARE
    v_a TEXT := COALESCE(p_a, '');
    v_b TEXT := COALESCE(p_b, '');
    v_la INT := CHAR_LENGTH(v_a);
    v_lb INT := CHAR_LENGTH(v_b);
    v_max INT := GREATEST(v_la, v_lb);
    v_prev INT[];
    v_curr INT[];
    i INT;
    j INT;
    v_cost INT;
BEGIN
    IF v_max = 0 THEN RETURN 1.0; END IF;
    IF v_la = 0 OR v_lb = 0 THEN RETURN 0.0; END IF;
    v_prev := ARRAY(SELECT gs FROM generate_series(0, v_lb) AS gs);
    FOR i IN 1..v_la LOOP
        v_curr := ARRAY_FILL(0, ARRAY[v_lb + 1]);
        v_curr[1] := i;
        FOR j IN 1..v_lb LOOP
            v_cost := CASE WHEN SUBSTR(v_a, i, 1) = SUBSTR(v_b, j, 1) THEN 0 ELSE 1 END;
            v_curr[j + 1] := LEAST(v_curr[j] + 1, v_prev[j + 1] + 1, v_prev[j] + v_cost);
        END LOOP;
        v_prev := v_curr;
    END LOOP;
    RETURN LEAST(1.0, GREATEST(0.0, 1.0 - (v_prev[v_lb + 1]::DOUBLE PRECISION / v_max::DOUBLE PRECISION)));
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_jaro_winkler_similarity(p_s1 TEXT, p_s2 TEXT)
RETURNS DOUBLE PRECISION
LANGUAGE plpgsql
IMMUTABLE
AS $$
DECLARE
    v_s1 TEXT := COALESCE(p_s1, '');
    v_s2 TEXT := COALESCE(p_s2, '');
    v_l1 INT := CHAR_LENGTH(v_s1);
    v_l2 INT := CHAR_LENGTH(v_s2);
    v_win INT;
    v_m1 BOOLEAN[];
    v_m2 BOOLEAN[];
    v_matches INT := 0;
    v_trans DOUBLE PRECISION := 0.0;
    v_jaro DOUBLE PRECISION;
    v_prefix INT := 0;
    v_max_pref INT;
    i INT;
    j INT;
    k INT := 1;
    v_start INT;
    v_end INT;
BEGIN
    IF v_s1 = v_s2 THEN RETURN 1.0; END IF;
    IF v_l1 = 0 OR v_l2 = 0 THEN RETURN 0.0; END IF;
    v_win := GREATEST(0, (GREATEST(v_l1, v_l2) / 2) - 1);
    v_m1 := ARRAY_FILL(FALSE, ARRAY[v_l1]);
    v_m2 := ARRAY_FILL(FALSE, ARRAY[v_l2]);

    FOR i IN 1..v_l1 LOOP
        v_start := GREATEST(1, i - v_win);
        v_end := LEAST(v_l2, i + v_win);
        FOR j IN v_start..v_end LOOP
            IF NOT v_m2[j] AND SUBSTR(v_s1, i, 1) = SUBSTR(v_s2, j, 1) THEN
                v_m1[i] := TRUE;
                v_m2[j] := TRUE;
                v_matches := v_matches + 1;
                EXIT;
            END IF;
        END LOOP;
    END LOOP;

    IF v_matches = 0 THEN RETURN 0.0; END IF;

    FOR i IN 1..v_l1 LOOP
        IF NOT v_m1[i] THEN CONTINUE; END IF;
        WHILE k <= v_l2 AND NOT v_m2[k] LOOP
            k := k + 1;
        END LOOP;
        IF k <= v_l2 AND SUBSTR(v_s1, i, 1) <> SUBSTR(v_s2, k, 1) THEN
            v_trans := v_trans + 1.0;
        END IF;
        k := k + 1;
    END LOOP;

    v_jaro := ((v_matches::DOUBLE PRECISION / v_l1) + (v_matches::DOUBLE PRECISION / v_l2) + ((v_matches - v_trans / 2.0) / v_matches)) / 3.0;
    v_max_pref := LEAST(4, LEAST(v_l1, v_l2));
    WHILE v_prefix < v_max_pref AND SUBSTR(v_s1, v_prefix + 1, 1) = SUBSTR(v_s2, v_prefix + 1, 1) LOOP
        v_prefix := v_prefix + 1;
    END LOOP;
    RETURN LEAST(1.0, GREATEST(0.0, v_jaro + (v_prefix * 0.1 * (1.0 - v_jaro))));
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_extract_product_specs_sql(
    p_description TEXT,
    p_custom_synonyms JSONB DEFAULT '{}'::jsonb
)
RETURNS JSONB
LANGUAGE plpgsql
STABLE
AS $$
DECLARE
    v_clean_raw TEXT;
    v_tok_input TEXT;
    v_raw_tok TEXT;
    v_exp TEXT;
    v_sub_tok TEXT;
    v_tokens TEXT[] := ARRAY[]::TEXT[];
    v_meaningful TEXT[] := ARRAY[]::TEXT[];
    v_canonical_arr TEXT[] := ARRAY[]::TEXT[];
    v_families TEXT[] := ARRAY[]::TEXT[];
    v_subtypes TEXT[] := ARRAY[]::TEXT[];
    v_brands TEXT[] := ARRAY[]::TEXT[];
    v_materials TEXT[] := ARRAY[]::TEXT[];
    v_presentations TEXT[] := ARRAY[]::TEXT[];
    v_models TEXT[] := ARRAY[]::TEXT[];
    v_measures DOUBLE PRECISION[] := ARRAY[]::DOUBLE PRECISION[];
    v_diameters DOUBLE PRECISION[] := ARRAY[]::DOUBLE PRECISION[];
    v_measure_labels TEXT[] := ARRAY[]::TEXT[];
    v_capacities JSONB := '[]'::jsonb;
    v_voltages TEXT[] := ARRAY[]::TEXT[];
    v_wattages TEXT[] := ARRAY[]::TEXT[];
    v_packs INT[] := ARRAY[]::INT[];
    v_m TEXT[];
    v_whole DOUBLE PRECISION;
    v_frac DOUBLE PRECISION;
    v_val DOUBLE PRECISION;
    v_unit TEXT;
    v_mm DOUBLE PRECISION;
    v_abbr JSONB := '{
        "comb":"combinada","combi":"combinada","mixta":"combinada","ajust":"ajustable","perico":"ajustable",
        "stilson":"stilson","stillson":"stilson","desarm":"desarmador","destorn":"desarmador","destornillador":"desarmador",
        "flex":"flexometro","imp":"impacto","galv":"galvanizado","galvanizada":"galvanizado","inox":"inoxidable","inex":"inoxidable",
        "alum":"aluminio","brnc":"bronce","cu":"cobre","hex":"hexagonal","phil":"phillips","ph":"phillips","pl":"plano",
        "pza":"pieza","pzas":"piezas","pz":"piezas","jgo":"juego","paq":"paquete","cja":"caja","blist":"blister",
        "herr":"herramienta","mart":"martillo","pinz":"pinza","pinzas":"pinza","tal":"taladro","esm":"esmeril",
        "rotom":"rotomartillo","llav":"llave","llv":"llave","pta":"punta","cort":"corte","red":"redondo",
        "cuad":"cuadrado","cil":"cilindrico","ext":"extension","diam":"diametro","conc":"concreto","mad":"madera","met":"metal"
    }'::jsonb;
    v_c_families TEXT[] := ARRAY[
        'llave','dado','martillo','pinza','desarmador','flexometro','disco','broca','taladro','rotomartillo',
        'esmeril','lija','carda','valvula','codo','tee','niples','tuerca','tornillo','pija','clavo','taquete',
        'candado','chapa','cerradura','cinta','guante','lente','bota','casco','manguera','bomba','tinaco',
        'foco','lampara','apagador','contacto','cable','extension','multimetro','soldadura','electrodo','silicon',
        'pegamento','pintura','brocha','rodillo','segueta','arco','carretilla','pala','pico','escalera',
        'compresor','tubo','adaptador','llana','cuchara','espatula','cincel','serrucho','lima'
    ];
    v_c_subtypes TEXT[] := ARRAY[
        'combinada','ajustable','stilson','allen','torx','criquet','matraca','presion','corte','punta','chofer',
        'electricista','mecanica','phillips','plano','estrella','estrecha','larga','corta','profundo','impacto',
        'una','bola','hule','goma','carpintero','albanil','laminado','desbaste','diamante','madera','concreto',
        'metal','inalambrico','electrico','neumatico','hidraulico','manual','redonda','plana','hexagonal',
        'cuadrada','esfera','compuerta','check'
    ];
    v_c_brands TEXT[] := ARRAY[
        'truper','pretul','urrea','surtek','foset','volteck','hermex','fiero','klintek','austromex','fandeli',
        'dewalt','makita','bosch','milwaukee','stanley','black+decker','craftsman','irwin','loctite','3m',
        'sika','fester','berel','comex','rotoplas','iusa','nacobre','square','schneider','condumex','byp',
        'lock','phillips','yale','hilti','ryobi','mikels','dogotuls'
    ];
    v_c_materials TEXT[] := ARRAY[
        'acero','inoxidable','galvanizado','cromo','vanadio','bronce','cobre','laton','aluminio','pvc','cpvc',
        'abs','polipropileno','nylon','fibra','madera','hule','neopreno','zirconia','carburo','hierro','fierro','plastico'
    ];
    v_c_presentations TEXT[] := ARRAY[
        'caja','blister','juego','paquete','rollo','bolsa','cubeta','bote','lata','tira','par','kit','surtido','granel'
    ];
    v_stop_words TEXT[] := ARRAY[
        'de','la','el','en','con','para','por','y','a','del','las','los','un','una','unos',
        'tipo','marca','modelo','mod','uso','std','estandar'
    ];
    v_custom_norm JSONB := '{}'::jsonb;
    v_k TEXT;
    v_v TEXT;
BEGIN
    v_clean_raw := replace(lower(public.fn_text_strip_accents(COALESCE(p_description, ''))), '×', ' x ');
    v_tok_input := replace(replace(replace(v_clean_raw, 'ø', ' diam '), '"', ' pulg '), '”', ' pulg ');

    IF p_custom_synonyms IS NOT NULL AND jsonb_typeof(p_custom_synonyms) = 'object' THEN
        FOR v_k, v_v IN SELECT key, value FROM jsonb_each_text(p_custom_synonyms)
        LOOP
            v_custom_norm := v_custom_norm || jsonb_build_object(
                lower(public.fn_text_strip_accents(TRIM(v_k))),
                lower(public.fn_text_strip_accents(TRIM(v_v)))
            );
        END LOOP;
    END IF;

    FOR v_raw_tok IN SELECT unnest(regexp_split_to_array(v_tok_input, '[^a-z0-9./+-]+'))
    LOOP
        v_raw_tok := TRIM(BOTH '.-/+' FROM COALESCE(v_raw_tok, ''));
        IF v_raw_tok = '' THEN CONTINUE; END IF;
        v_exp := COALESCE(v_custom_norm ->> v_raw_tok, v_abbr ->> v_raw_tok, v_raw_tok);
        FOR v_sub_tok IN SELECT unnest(regexp_split_to_array(v_exp, '\s+'))
        LOOP
            IF v_sub_tok = '' THEN CONTINUE; END IF;
            v_tokens := array_append(v_tokens, v_sub_tok);
            IF v_sub_tok = ANY(v_c_families) AND NOT (v_sub_tok = ANY(v_families)) THEN v_families := array_append(v_families, v_sub_tok); END IF;
            IF v_sub_tok = ANY(v_c_subtypes) AND NOT (v_sub_tok = ANY(v_subtypes)) THEN v_subtypes := array_append(v_subtypes, v_sub_tok); END IF;
            IF v_sub_tok = ANY(v_c_brands) AND NOT (v_sub_tok = ANY(v_brands)) THEN v_brands := array_append(v_brands, v_sub_tok); END IF;
            IF v_sub_tok = ANY(v_c_materials) AND NOT (v_sub_tok = ANY(v_materials)) THEN v_materials := array_append(v_materials, v_sub_tok); END IF;
            IF v_sub_tok = ANY(v_c_presentations) AND NOT (v_sub_tok = ANY(v_presentations)) THEN v_presentations := array_append(v_presentations, v_sub_tok); END IF;
            IF CHAR_LENGTH(v_sub_tok) >= 3
               AND v_sub_tok ~ '[a-z]'
               AND v_sub_tok ~ '[0-9]'
               AND v_sub_tok !~ '^\d+(?:mm|cm|m|v|w|hp|oz|kg|g|gr|l|lt|ml|gal|in|pza|pzas|lb)$'
               AND NOT (v_sub_tok = ANY(v_models)) THEN
                v_models := array_append(v_models, v_sub_tok);
            END IF;
            IF NOT (v_sub_tok = ANY(v_stop_words)) THEN
                v_canonical_arr := array_append(v_canonical_arr, v_sub_tok);
                IF CHAR_LENGTH(v_sub_tok) >= 2 AND v_sub_tok !~ '^\d+$' AND NOT (v_sub_tok = ANY(v_meaningful)) THEN
                    v_meaningful := array_append(v_meaningful, v_sub_tok);
                END IF;
            END IF;
        END LOOP;
    END LOOP;

    -- 1. Explicit diameters
    FOR v_m IN
        SELECT regexp_matches(v_clean_raw, '(?:ø|diam(?:etro)?)\s*(\d+\s*-\s*)?(\d+(?:/\d+|\.\d+)?)\s*(mm|cm|m|"|pulg(?:adas)?|in\y)?', 'g')
    LOOP
        v_whole := COALESCE(NULLIF(TRIM(replace(COALESCE(v_m[1], ''), '-', '')), '')::DOUBLE PRECISION, 0.0);
        v_frac := public.fn_parse_number_or_fraction(v_m[2]);
        IF v_frac IS NULL THEN CONTINUE; END IF;
        v_unit := COALESCE(v_m[3], '');
        v_mm := CASE
            WHEN v_unit = 'cm' THEN (v_whole + v_frac) * 10.0
            WHEN v_unit = 'm' THEN (v_whole + v_frac) * 1000.0
            WHEN POSITION('"' IN v_unit) > 0 OR v_unit LIKE 'pulg%' OR v_unit = 'in' THEN (TRUNC(((v_whole + v_frac) * 25.4) * 10.0)::DOUBLE PRECISION / 10.0)
            ELSE v_whole + v_frac
        END;
        IF NOT (v_mm = ANY(v_diameters)) THEN v_diameters := array_append(v_diameters, v_mm); END IF;
        IF NOT (v_mm = ANY(v_measures)) THEN v_measures := array_append(v_measures, v_mm); END IF;
        v_measure_labels := array_append(v_measure_labels, TRIM(COALESCE(v_m[1], '') || v_m[2] || ' ' || v_unit));
    END LOOP;

    -- 2. Metric measures (mm, cm, m)
    FOR v_m IN
        SELECT regexp_matches(v_clean_raw, '(\d+(?:\.\d+)?)\s*(mm|cm|m)(?=[^a-z]|$)', 'g')
    LOOP
        v_val := v_m[1]::DOUBLE PRECISION;
        v_unit := v_m[2];
        v_mm := CASE
            WHEN v_unit = 'mm' THEN v_val
            WHEN v_unit = 'cm' THEN v_val * 10.0
            WHEN v_unit = 'm' THEN v_val * 1000.0
            ELSE v_val
        END;
        IF NOT (v_mm = ANY(v_measures)) THEN v_measures := array_append(v_measures, v_mm); END IF;
        v_measure_labels := array_append(v_measure_labels, v_m[1] || ' ' || v_unit);
    END LOOP;

    -- 3. Imperial / fractions (", pulg, in)
    FOR v_m IN
        SELECT regexp_matches(v_clean_raw, '(\d+\s*-\s*)?(\d+(?:/\d+|\.\d+)?)\s*(?:"|pulg(?:adas)?|in\y)', 'g')
    LOOP
        v_whole := COALESCE(NULLIF(TRIM(replace(COALESCE(v_m[1], ''), '-', '')), '')::DOUBLE PRECISION, 0.0);
        v_frac := public.fn_parse_number_or_fraction(v_m[2]);
        IF v_frac IS NULL THEN CONTINUE; END IF;
        v_mm := TRUNC(((v_whole + v_frac) * 25.4) * 10.0)::DOUBLE PRECISION / 10.0;
        IF NOT (v_mm = ANY(v_measures)) THEN v_measures := array_append(v_measures, v_mm); END IF;
        v_measure_labels := array_append(v_measure_labels, TRIM(COALESCE(v_m[1], '') || v_m[2] || '"'));
    END LOOP;

    -- 4. Capacities & weights
    FOR v_m IN
        SELECT regexp_matches(v_clean_raw, '(\d+(?:\.\d+)?)\s*(ml|l|lt|lts|litro|litros|gal|galon|galones|kg|g|gr|oz|lb)\y', 'g')
    LOOP
        v_val := v_m[1]::DOUBLE PRECISION;
        v_unit := v_m[2];
        IF v_unit = 'ml' THEN
            v_capacities := v_capacities || jsonb_build_array(jsonb_build_object('kind', 'VOLUME_ML', 'canonical_value', v_val, 'raw_label', v_m[1] || ' ' || v_unit));
        ELSIF v_unit IN ('l','lt','lts','litro','litros') THEN
            v_capacities := v_capacities || jsonb_build_array(jsonb_build_object('kind', 'VOLUME_ML', 'canonical_value', v_val * 1000.0, 'raw_label', v_m[1] || ' ' || v_unit));
        ELSIF v_unit IN ('gal','galon','galones') THEN
            v_capacities := v_capacities || jsonb_build_array(jsonb_build_object('kind', 'VOLUME_ML', 'canonical_value', v_val * 3785.4, 'raw_label', v_m[1] || ' ' || v_unit));
        ELSIF v_unit IN ('g','gr') THEN
            v_capacities := v_capacities || jsonb_build_array(jsonb_build_object('kind', 'MASS_G', 'canonical_value', v_val, 'raw_label', v_m[1] || ' ' || v_unit));
        ELSIF v_unit = 'kg' THEN
            v_capacities := v_capacities || jsonb_build_array(jsonb_build_object('kind', 'MASS_G', 'canonical_value', v_val * 1000.0, 'raw_label', v_m[1] || ' ' || v_unit));
        ELSIF v_unit = 'oz' THEN
            v_capacities := v_capacities || jsonb_build_array(jsonb_build_object('kind', 'MASS_G', 'canonical_value', v_val * 28.35, 'raw_label', v_m[1] || ' ' || v_unit));
        ELSIF v_unit = 'lb' THEN
            v_capacities := v_capacities || jsonb_build_array(jsonb_build_object('kind', 'MASS_G', 'canonical_value', v_val * 453.59, 'raw_label', v_m[1] || ' ' || v_unit));
        END IF;
    END LOOP;

    -- 5. Voltages & wattages & pack counts
    FOR v_m IN SELECT regexp_matches(v_clean_raw, '(\d+(?:\.\d+)?)\s*(v|volts|vca|vcd)\y', 'g')
    LOOP
        IF NOT ((v_m[1] || 'V') = ANY(v_voltages)) THEN v_voltages := array_append(v_voltages, v_m[1] || 'V'); END IF;
    END LOOP;
    FOR v_m IN SELECT regexp_matches(v_clean_raw, '(\d+(?:\.\d+)?)\s*(w|watts|hp)\y', 'g')
    LOOP
        IF NOT ((v_m[1] || UPPER(v_m[2])) = ANY(v_wattages)) THEN v_wattages := array_append(v_wattages, v_m[1] || UPPER(v_m[2])); END IF;
    END LOOP;
    FOR v_m IN SELECT regexp_matches(v_clean_raw, '(?:con\s+|x\s+|paq\s+|jgo\s+|c/|de\s+)?(\d+)\s*(?:pza|pzas|piezas|pz)\y', 'g')
    LOOP
        IF v_m[1]::INT BETWEEN 2 AND 10000 AND NOT (v_m[1]::INT = ANY(v_packs)) THEN
            v_packs := array_append(v_packs, v_m[1]::INT);
        END IF;
    END LOOP;

    RETURN jsonb_build_object(
        'families', to_jsonb(v_families),
        'subtypes', to_jsonb(v_subtypes),
        'brands', to_jsonb(v_brands),
        'materials', to_jsonb(v_materials),
        'presentations', to_jsonb(v_presentations),
        'measures_mm', to_jsonb(v_measures),
        'diameters_mm', to_jsonb(v_diameters),
        'raw_measure_labels', COALESCE((SELECT jsonb_agg(DISTINCT x) FROM unnest(v_measure_labels) x WHERE TRIM(x) <> ''), '[]'::jsonb),
        'capacities', v_capacities,
        'voltages', to_jsonb(v_voltages),
        'wattages', to_jsonb(v_wattages),
        'pack_counts', to_jsonb(v_packs),
        'models', to_jsonb(v_models),
        'meaningful_words', to_jsonb(v_meaningful),
        'canonical_text', array_to_string(v_canonical_arr, ' ')
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_evaluate_product_compatibility_sql(
    p_invoice_description TEXT,
    p_invoice_provider_code TEXT,
    p_product_id TEXT,
    p_custom_synonyms JSONB DEFAULT '{}'::jsonb
)
RETURNS JSONB
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_prod public.products%ROWTYPE;
    v_inv JSONB;
    v_cat JSONB;
    v_matching TEXT[] := ARRAY[]::TEXT[];
    v_differing TEXT[] := ARRAY[]::TEXT[];
    v_missing TEXT[] := ARRAY[]::TEXT[];
    v_inv_fam TEXT[];
    v_cat_fam TEXT[];
    v_com_fam TEXT[];
    v_inv_sub TEXT[];
    v_cat_sub TEXT[];
    v_com_sub TEXT[];
    v_inv_brand TEXT[];
    v_cat_brand TEXT[];
    v_com_brand TEXT[];
    v_inv_diam DOUBLE PRECISION[];
    v_cat_diam DOUBLE PRECISION[];
    v_inv_meas DOUBLE PRECISION[];
    v_cat_meas DOUBLE PRECISION[];
    v_inv_volt TEXT[];
    v_cat_volt TEXT[];
    v_inv_watt TEXT[];
    v_cat_watt TEXT[];
    v_inv_pack INT[];
    v_cat_pack INT[];
    v_inv_pres TEXT[];
    v_cat_pres TEXT[];
    v_inv_mod TEXT[];
    v_cat_mod TEXT[];
    v_inv_mat TEXT[];
    v_cat_mat TEXT[];
    v_inv_words TEXT[];
    v_cat_words TEXT[];
    v_norm_code TEXT;
    v_code_matches BOOLEAN := FALSE;
    v_cap_kind TEXT;
    v_cap_mismatch BOOLEAN := FALSE;
    v_overlap INT := 0;
    v_union INT := 0;
    v_min_words INT := 1;
    v_word_ratio DOUBLE PRECISION := 0.0;
    v_jaccard DOUBLE PRECISION := 0.0;
    v_jaro DOUBLE PRECISION := 0.0;
    v_lev DOUBLE PRECISION := 0.0;
    v_lex DOUBLE PRECISION := 0.0;
    v_has_gap BOOLEAN := FALSE;
    v_non_code_matches INT := 0;
    v_status TEXT := 'AMBIGUOUS';
    v_just TEXT := '';
    v_rec_review BOOLEAN := TRUE;
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    SELECT * INTO v_prod
    FROM public.products p
    WHERE p.internal_product_id = p_product_id
      AND p.organization_id = v_actor.organization_id;
    IF NOT FOUND THEN
        RETURN jsonb_build_object(
            'status', 'INCOMPATIBLE',
            'matching_specs', '[]'::jsonb,
            'differing_specs', jsonb_build_array('Producto no encontrado en el catálogo de tu organización'),
            'missing_specs', '[]'::jsonb,
            'justification', 'Producto no encontrado en el catálogo.',
            'recommend_review', TRUE,
            'lexical_similarity', 0.0
        );
    END IF;

    v_inv := public.fn_extract_product_specs_sql(p_invoice_description, p_custom_synonyms);
    v_cat := public.fn_extract_product_specs_sql(v_prod.product_name, p_custom_synonyms);

    v_inv_fam := ARRAY(SELECT jsonb_array_elements_text(v_inv->'families'));
    v_cat_fam := ARRAY(SELECT jsonb_array_elements_text(v_cat->'families'));
    v_com_fam := ARRAY(SELECT unnest(v_inv_fam) INTERSECT SELECT unnest(v_cat_fam));
    IF array_length(v_inv_fam, 1) > 0 AND array_length(v_cat_fam, 1) > 0 THEN
        IF COALESCE(array_length(v_com_fam, 1), 0) = 0 THEN
            v_differing := array_append(v_differing, 'Tipo de producto: factura indica ' || array_to_string(v_inv_fam, '/') || ' vs catálogo ' || array_to_string(v_cat_fam, '/'));
        ELSE
            v_matching := array_append(v_matching, 'Tipo: ' || array_to_string(v_com_fam, ', '));
            v_non_code_matches := v_non_code_matches + 1;
        END IF;
    ELSIF array_length(v_inv_fam, 1) > 0 OR array_length(v_cat_fam, 1) > 0 THEN
        v_missing := array_append(v_missing, 'Tipo de producto solo especificado en uno de los registros');
    END IF;

    v_inv_sub := ARRAY(SELECT jsonb_array_elements_text(v_inv->'subtypes'));
    v_cat_sub := ARRAY(SELECT jsonb_array_elements_text(v_cat->'subtypes'));
    v_com_sub := ARRAY(SELECT unnest(v_inv_sub) INTERSECT SELECT unnest(v_cat_sub));
    IF array_length(v_inv_sub, 1) > 0 AND array_length(v_cat_sub, 1) > 0 THEN
        IF COALESCE(array_length(v_com_sub, 1), 0) = 0 THEN
            v_differing := array_append(v_differing, 'Variante funcional: ' || array_to_string(v_inv_sub, '/') || ' vs ' || array_to_string(v_cat_sub, '/'));
        ELSE
            v_matching := array_append(v_matching, 'Variante: ' || array_to_string(v_com_sub, ', '));
            v_non_code_matches := v_non_code_matches + 1;
        END IF;
    ELSIF array_length(v_inv_sub, 1) > 0 OR array_length(v_cat_sub, 1) > 0 THEN
        v_missing := array_append(v_missing, 'Subtipo/variante solo especificado en un texto');
    END IF;

    v_inv_brand := ARRAY(SELECT jsonb_array_elements_text(v_inv->'brands'));
    v_cat_brand := ARRAY(SELECT jsonb_array_elements_text(v_cat->'brands'));
    v_com_brand := ARRAY(SELECT unnest(v_inv_brand) INTERSECT SELECT unnest(v_cat_brand));
    IF array_length(v_inv_brand, 1) > 0 AND array_length(v_cat_brand, 1) > 0 THEN
        IF COALESCE(array_length(v_com_brand, 1), 0) = 0 THEN
            v_differing := array_append(v_differing, 'Marca: ' || array_to_string(v_inv_brand, '/') || ' vs ' || array_to_string(v_cat_brand, '/'));
        ELSE
            v_matching := array_append(v_matching, 'Marca: ' || UPPER(array_to_string(v_com_brand, ', ')));
            v_non_code_matches := v_non_code_matches + 1;
        END IF;
    END IF;

    v_inv_diam := ARRAY(SELECT (elem)::DOUBLE PRECISION FROM jsonb_array_elements_text(v_inv->'diameters_mm') elem);
    v_cat_diam := ARRAY(SELECT (elem)::DOUBLE PRECISION FROM jsonb_array_elements_text(v_cat->'diameters_mm') elem);
    IF array_length(v_inv_diam, 1) > 0 AND array_length(v_cat_diam, 1) > 0 THEN
        IF EXISTS (SELECT 1 FROM unnest(v_inv_diam) d WHERE NOT EXISTS (SELECT 1 FROM unnest(v_cat_diam) c WHERE ABS(c - d) <= 0.25))
           OR EXISTS (SELECT 1 FROM unnest(v_cat_diam) c WHERE NOT EXISTS (SELECT 1 FROM unnest(v_inv_diam) d WHERE ABS(c - d) <= 0.25)) THEN
            v_differing := array_append(v_differing, 'Diámetro distinto entre factura y catálogo');
        ELSE
            v_matching := array_append(v_matching, 'Diámetro coincidente');
            v_non_code_matches := v_non_code_matches + 1;
        END IF;
    END IF;

    v_inv_meas := ARRAY(SELECT (elem)::DOUBLE PRECISION FROM jsonb_array_elements_text(v_inv->'measures_mm') elem);
    v_cat_meas := ARRAY(SELECT (elem)::DOUBLE PRECISION FROM jsonb_array_elements_text(v_cat->'measures_mm') elem);
    IF array_length(v_inv_meas, 1) > 0 AND array_length(v_cat_meas, 1) > 0 THEN
        IF EXISTS (SELECT 1 FROM unnest(v_inv_meas) m WHERE NOT EXISTS (SELECT 1 FROM unnest(v_cat_meas) c WHERE ABS(c - m) <= 0.25))
           OR EXISTS (SELECT 1 FROM unnest(v_cat_meas) c WHERE NOT EXISTS (SELECT 1 FROM unnest(v_inv_meas) m WHERE ABS(c - m) <= 0.25)) THEN
            v_differing := array_append(v_differing, 'Diferencia de medida entre factura y catálogo');
        ELSE
            v_matching := array_append(v_matching, 'Medida coincidente');
            v_non_code_matches := v_non_code_matches + 1;
        END IF;
    ELSIF array_length(v_inv_meas, 1) > 0 OR array_length(v_cat_meas, 1) > 0 THEN
        v_missing := array_append(v_missing, 'Medida física no especificada en ambos textos');
    END IF;

    FOR v_cap_kind IN
        SELECT elem->>'kind' FROM jsonb_array_elements(v_inv->'capacities') elem
        INTERSECT
        SELECT elem->>'kind' FROM jsonb_array_elements(v_cat->'capacities') elem
    LOOP
        v_cap_mismatch := EXISTS (
            SELECT 1 FROM jsonb_array_elements(v_inv->'capacities') i
            WHERE i->>'kind' = v_cap_kind
              AND NOT EXISTS (
                  SELECT 1 FROM jsonb_array_elements(v_cat->'capacities') c
                  WHERE c->>'kind' = v_cap_kind
                    AND ABS((c->>'canonical_value')::DOUBLE PRECISION - (i->>'canonical_value')::DOUBLE PRECISION)
                        <= GREATEST(1.0, (i->>'canonical_value')::DOUBLE PRECISION * 0.02)
              )
        ) OR EXISTS (
            SELECT 1 FROM jsonb_array_elements(v_cat->'capacities') c
            WHERE c->>'kind' = v_cap_kind
              AND NOT EXISTS (
                  SELECT 1 FROM jsonb_array_elements(v_inv->'capacities') i
                  WHERE i->>'kind' = v_cap_kind
                    AND ABS((i->>'canonical_value')::DOUBLE PRECISION - (c->>'canonical_value')::DOUBLE PRECISION)
                        <= GREATEST(1.0, (c->>'canonical_value')::DOUBLE PRECISION * 0.02)
              )
        );
        IF v_cap_mismatch THEN
            v_differing := array_append(v_differing, 'Capacidad o peso distinto (' || v_cap_kind || ')');
        ELSE
            v_matching := array_append(v_matching, 'Capacidad/peso coincidente');
            v_non_code_matches := v_non_code_matches + 1;
        END IF;
    END LOOP;

    v_inv_volt := ARRAY(SELECT jsonb_array_elements_text(v_inv->'voltages'));
    v_cat_volt := ARRAY(SELECT jsonb_array_elements_text(v_cat->'voltages'));
    IF array_length(v_inv_volt, 1) > 0 AND array_length(v_cat_volt, 1) > 0 THEN
        IF NOT (v_inv_volt && v_cat_volt) THEN
            v_differing := array_append(v_differing, 'Voltaje distinto');
        ELSE
            v_matching := array_append(v_matching, 'Voltaje coincidente');
            v_non_code_matches := v_non_code_matches + 1;
        END IF;
    END IF;

    v_inv_watt := ARRAY(SELECT jsonb_array_elements_text(v_inv->'wattages'));
    v_cat_watt := ARRAY(SELECT jsonb_array_elements_text(v_cat->'wattages'));
    IF array_length(v_inv_watt, 1) > 0 AND array_length(v_cat_watt, 1) > 0 THEN
        IF NOT (v_inv_watt && v_cat_watt) THEN
            v_differing := array_append(v_differing, 'Potencia distinta');
        ELSE
            v_matching := array_append(v_matching, 'Potencia coincidente');
            v_non_code_matches := v_non_code_matches + 1;
        END IF;
    END IF;

    v_inv_pack := ARRAY(SELECT (elem)::INT FROM jsonb_array_elements_text(v_inv->'pack_counts') elem);
    v_cat_pack := ARRAY(SELECT (elem)::INT FROM jsonb_array_elements_text(v_cat->'pack_counts') elem);
    v_inv_pres := ARRAY(SELECT jsonb_array_elements_text(v_inv->'presentations'));
    v_cat_pres := ARRAY(SELECT jsonb_array_elements_text(v_cat->'presentations'));
    IF array_length(v_inv_pack, 1) > 0 AND array_length(v_cat_pack, 1) > 0 THEN
        IF NOT (v_inv_pack && v_cat_pack) THEN
            v_differing := array_append(v_differing, 'Piezas por empaque distintas');
        ELSE
            v_matching := array_append(v_matching, 'Empaque coincidente');
            v_non_code_matches := v_non_code_matches + 1;
        END IF;
    ELSIF array_length(v_inv_pres, 1) > 0 AND array_length(v_cat_pres, 1) > 0 THEN
        IF NOT (v_inv_pres && v_cat_pres) THEN
            v_differing := array_append(v_differing, 'Presentación distinta');
        ELSE
            v_matching := array_append(v_matching, 'Presentación coincidente');
            v_non_code_matches := v_non_code_matches + 1;
        END IF;
    END IF;

    v_inv_mod := ARRAY(SELECT jsonb_array_elements_text(v_inv->'models'));
    v_cat_mod := ARRAY(SELECT jsonb_array_elements_text(v_cat->'models'));
    IF array_length(v_inv_mod, 1) > 0 AND array_length(v_cat_mod, 1) > 0 THEN
        IF NOT (v_inv_mod && v_cat_mod) THEN
            v_differing := array_append(v_differing, 'Modelo distinto: ' || array_to_string(v_inv_mod, '/') || ' vs ' || array_to_string(v_cat_mod, '/'));
        ELSE
            v_matching := array_append(v_matching, 'Modelo coincidente');
            v_non_code_matches := v_non_code_matches + 1;
        END IF;
    END IF;

    v_inv_mat := ARRAY(SELECT jsonb_array_elements_text(v_inv->'materials'));
    v_cat_mat := ARRAY(SELECT jsonb_array_elements_text(v_cat->'materials'));
    IF array_length(v_inv_mat, 1) > 0 AND array_length(v_cat_mat, 1) > 0 THEN
        IF NOT (v_inv_mat && v_cat_mat) THEN
            v_differing := array_append(v_differing, 'Material distinto');
        ELSE
            v_matching := array_append(v_matching, 'Material coincidente');
            v_non_code_matches := v_non_code_matches + 1;
        END IF;
    END IF;

    v_norm_code := UPPER(REGEXP_REPLACE(TRIM(COALESCE(p_invoice_provider_code, '')), '[^A-Za-z0-9]', '', 'g'));
    IF v_norm_code <> '' AND (
        UPPER(REGEXP_REPLACE(COALESCE(v_prod.normalized_code1, ''), '[^A-Za-z0-9]', '', 'g')) = v_norm_code
        OR UPPER(REGEXP_REPLACE(COALESCE(v_prod.normalized_code2, ''), '[^A-Za-z0-9]', '', 'g')) = v_norm_code
        OR UPPER(REGEXP_REPLACE(COALESCE(v_prod.original_code1, ''), '[^A-Za-z0-9]', '', 'g')) = v_norm_code
        OR UPPER(REGEXP_REPLACE(COALESCE(v_prod.original_code2, ''), '[^A-Za-z0-9]', '', 'g')) = v_norm_code
        OR UPPER(REGEXP_REPLACE(COALESCE(v_prod.identified_provider_code, ''), '[^A-Za-z0-9]', '', 'g')) = v_norm_code
        OR v_prod.normalized_all_codes @> to_jsonb(v_norm_code)
    ) THEN
        v_code_matches := TRUE;
        v_matching := array_append(v_matching, 'Código comercial coincidente (' || v_norm_code || ')');
    END IF;

    v_inv_words := ARRAY(SELECT jsonb_array_elements_text(v_inv->'meaningful_words'));
    v_cat_words := ARRAY(SELECT jsonb_array_elements_text(v_cat->'meaningful_words'));
    SELECT COUNT(*) INTO v_overlap FROM (SELECT unnest(v_inv_words) INTERSECT SELECT unnest(v_cat_words)) s;
    SELECT COUNT(*) INTO v_union FROM (SELECT unnest(v_inv_words) UNION SELECT unnest(v_cat_words)) u;
    v_min_words := GREATEST(1, LEAST(COALESCE(array_length(v_inv_words, 1), 0), COALESCE(array_length(v_cat_words, 1), 0)));
    v_word_ratio := v_overlap::DOUBLE PRECISION / v_min_words::DOUBLE PRECISION;
    v_jaccard := CASE WHEN v_union = 0 THEN 1.0 ELSE v_overlap::DOUBLE PRECISION / v_union::DOUBLE PRECISION END;
    v_jaro := public.fn_jaro_winkler_similarity(v_inv->>'canonical_text', v_cat->>'canonical_text');
    v_lev := public.fn_levenshtein_similarity(v_inv->>'canonical_text', v_cat->>'canonical_text');
    v_lex := LEAST(1.0, GREATEST(0.0, (v_jaccard * 0.45) + (v_jaro * 0.35) + (v_lev * 0.20)));

    v_has_gap := (COALESCE(array_length(v_missing, 1), 0) > 0)
        OR ((COALESCE(array_length(v_inv_fam, 1), 0) = 0 OR COALESCE(array_length(v_cat_fam, 1), 0) = 0) AND NOT v_code_matches);

    IF COALESCE(array_length(v_differing, 1), 0) > 0 THEN
        v_status := 'INCOMPATIBLE';
        v_just := array_to_string(v_differing, '; ');
        v_rec_review := TRUE;
    ELSIF v_non_code_matches >= 1 AND NOT v_has_gap AND v_word_ratio >= 0.45 AND v_lex >= 0.35 THEN
        v_status := 'COMPATIBLE';
        v_just := array_to_string(v_matching, ' · ');
        v_rec_review := FALSE;
    ELSIF v_code_matches AND NOT v_has_gap
          AND (COALESCE(array_length(v_inv_fam, 1), 0) = 0 OR COALESCE(array_length(v_cat_fam, 1), 0) = 0 OR COALESCE(array_length(v_com_fam, 1), 0) > 0)
          AND v_word_ratio >= 0.30
          AND (v_non_code_matches >= 1 OR v_lex >= 0.40) THEN
        v_status := 'COMPATIBLE';
        v_just := 'Código coincidente y especificaciones consistentes (' || array_to_string(v_matching, ', ') || ')';
        v_rec_review := FALSE;
    ELSE
        v_status := 'AMBIGUOUS';
        IF COALESCE(array_length(v_missing, 1), 0) = 0 THEN
            v_missing := array_append(v_missing, 'Faltan atributos verificables suficientes para confirmar compatibilidad');
        END IF;
        v_just := 'Coincidencia parcial o incompleta (' || FLOOR(v_lex * 100)::INT || '% léxica); requiere validación manual de especificaciones.';
        v_rec_review := TRUE;
    END IF;

    RETURN jsonb_build_object(
        'status', v_status,
        'matching_specs', to_jsonb(v_matching),
        'differing_specs', to_jsonb(v_differing),
        'missing_specs', to_jsonb(v_missing),
        'justification', v_just,
        'recommend_review', v_rec_review,
        'lexical_similarity', ROUND(v_lex::NUMERIC, 4)
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_update_invoice_item_association(
    p_invoice_id TEXT,
    p_item_id TEXT,
    p_internal_product_id TEXT,
    p_matched_product_name TEXT,
    p_catalog_code1 TEXT,
    p_catalog_code2 TEXT,
    p_association_status TEXT DEFAULT 'MANUAL_MATCHED',
    p_reason TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_inv public.invoices%ROWTYPE;
    v_item public.invoice_items%ROWTYPE;
    v_prod public.products%ROWTYPE;
    v_clean_prod_id TEXT := NULLIF(TRIM(COALESCE(p_internal_product_id, '')), '');
    v_raw_status TEXT := UPPER(TRIM(COALESCE(p_association_status, '')));
    v_clean_status TEXT;
    v_clean_reason TEXT := NULLIF(TRIM(COALESCE(p_reason, '')), '');
    v_compat JSONB;
    v_compat_status TEXT;
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden asociar partidas manualmente.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    SELECT * INTO v_inv FROM public.invoices WHERE id = p_invoice_id AND organization_id = v_actor.organization_id FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Factura no encontrada.'; END IF;
    IF v_inv.status IN ('CLOSED_CLEAN', 'CLOSED_WITH_INCIDENTS', 'CANCELLED') THEN
        RAISE EXCEPTION 'No se puede reasignar catálogo en una recepción cerrada.';
    END IF;

    SELECT * INTO v_item
    FROM public.invoice_items
    WHERE id = p_item_id AND invoice_id = p_invoice_id AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Partida no encontrada.'; END IF;

    IF COALESCE(v_item.movement_count, 0) > 0 THEN
        RAISE EXCEPTION 'No se puede reasignar el producto porque la partida ya tiene % movimiento(s) de conteo registrado(s).', v_item.movement_count;
    END IF;

    IF v_raw_status IN ('INCOMPATIBLE', 'INCOMPATIBLE_BLOCKED', 'INCOMPATIBLE_OVERRIDDEN', 'MANUAL_OVERRIDE') THEN
        RAISE EXCEPTION 'INCOMPATIBLE_ASSOCIATION_BLOCKED: No se puede asociar ni forzar una relación incompatible; selecciona un producto compatible o excluye la partida como no inventariable.';
    END IF;

    v_clean_status := CASE
        WHEN v_raw_status = '' OR v_raw_status = 'MANUALLY_ASSOCIATED' THEN 'MANUAL_MATCHED'
        WHEN v_raw_status IN ('PENDING', 'AUTO_MATCHED', 'MANUAL_MATCHED', 'DOUBTFUL_MATCH', 'NON_INVENTORY') THEN v_raw_status
        ELSE NULL
    END;
    IF v_clean_status IS NULL THEN
        RAISE EXCEPTION 'Estado de asociación inválido (%).', v_raw_status;
    END IF;

    IF v_clean_status IN ('AUTO_MATCHED', 'MANUAL_MATCHED', 'DOUBTFUL_MATCH') AND v_clean_prod_id IS NULL THEN
        RAISE EXCEPTION 'Debes seleccionar un producto válido del catálogo para asignar estado %.', v_clean_status;
    END IF;

    IF v_clean_prod_id IS NOT NULL AND v_clean_status <> 'NON_INVENTORY' THEN
        SELECT * INTO v_prod
        FROM public.products p
        WHERE p.internal_product_id = v_clean_prod_id
          AND p.organization_id = v_actor.organization_id
          AND p.active = TRUE;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'El producto % no existe o está inactivo en el catálogo de tu organización.', v_clean_prod_id;
        END IF;

        v_compat := public.fn_evaluate_product_compatibility_sql(
            v_item.description,
            v_item.product_code,
            v_clean_prod_id,
            '{}'::jsonb
        );
        v_compat_status := COALESCE(v_compat->>'status', 'AMBIGUOUS');
        IF v_compat_status = 'INCOMPATIBLE' THEN
            RAISE EXCEPTION 'INCOMPATIBLE_ASSOCIATION_BLOCKED: %', COALESCE(NULLIF(v_compat->>'justification', ''), 'Especificaciones incompatibles entre la partida y el producto del catálogo.');
        END IF;
    END IF;

    UPDATE public.invoice_items
    SET internal_product_id = CASE WHEN v_clean_status = 'NON_INVENTORY' THEN NULL ELSE v_clean_prod_id END,
        matched_product_name = CASE WHEN v_clean_prod_id IS NOT NULL AND v_clean_status <> 'NON_INVENTORY' THEN v_prod.product_name ELSE NULL END,
        catalog_code1 = CASE WHEN v_clean_prod_id IS NOT NULL AND v_clean_status <> 'NON_INVENTORY' THEN NULLIF(TRIM(COALESCE(v_prod.original_code1, '')), '') ELSE NULL END,
        catalog_code2 = CASE WHEN v_clean_prod_id IS NOT NULL AND v_clean_status <> 'NON_INVENTORY' THEN NULLIF(TRIM(COALESCE(v_prod.original_code2, '')), '') ELSE NULL END,
        association_status = v_clean_status,
        association_justification = COALESCE(v_clean_reason, NULLIF(v_compat->>'justification', ''), association_justification),
        excluded_non_inventory = (v_clean_status = 'NON_INVENTORY'),
        association_override_by_uid = v_actor.id,
        association_override_by_name = v_actor.display_name,
        association_override_reason = v_clean_reason,
        version = version + 1,
        updated_at = NOW()
    WHERE id = p_item_id AND invoice_id = p_invoice_id AND organization_id = v_actor.organization_id
    RETURNING * INTO v_item;

    PERFORM public.fn_recompute_invoice_totals(p_invoice_id);
    RETURN to_jsonb(v_item);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_create_invoice_with_items(
    p_invoice JSONB,
    p_items JSONB,
    p_documents JSONB DEFAULT '[]'::jsonb,
    p_override_duplicate_reason TEXT DEFAULT NULL,
    p_operation_id TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_inv_id TEXT;
    v_clean_op_id TEXT := NULLIF(TRIM(COALESCE(p_operation_id, '')), '');
    v_payload_sha TEXT;
    v_existing_op public.operation_ids%ROWTYPE;
    v_folio TEXT := TRIM(COALESCE(p_invoice->>'folio', ''));
    v_supplier_name TEXT := TRIM(COALESCE(p_invoice->>'supplier_name', p_invoice->>'supplierName', ''));
    v_source_type TEXT := COALESCE(NULLIF(UPPER(TRIM(COALESCE(p_invoice->>'source_type', p_invoice->>'sourceType', ''))), ''), 'PDF');
    v_file_sha TEXT := LOWER(NULLIF(TRIM(COALESCE(p_invoice->>'file_sha256', p_invoice->>'fileSha256', '')), ''));
    v_xml_sha TEXT := LOWER(NULLIF(TRIM(COALESCE(p_invoice->>'xml_sha256', p_invoice->>'xmlSha256', '')), ''));
    v_fiscal_uuid TEXT := UPPER(NULLIF(TRIM(COALESCE(p_invoice->>'fiscal_uuid', p_invoice->>'fiscalUuid', '')), ''));
    v_rfc TEXT := NULLIF(UPPER(TRIM(COALESCE(p_invoice->>'supplier_rfc', p_invoice->>'supplierRfc', ''))), '');
    v_serie TEXT := NULLIF(TRIM(COALESCE(p_invoice->>'serie', '')), '');
    v_date TEXT := COALESCE(NULLIF(TRIM(COALESCE(p_invoice->>'invoice_date', p_invoice->>'invoiceDate', '')), ''), CURRENT_DATE::TEXT);
    v_dup JSONB;
    v_dup_status TEXT;
    v_allow_override BOOLEAN := FALSE;
    v_clean_override TEXT := NULLIF(TRIM(COALESCE(p_override_duplicate_reason, '')), '');
    v_item JSONB;
    v_doc JSONB;
    v_doc_sha TEXT;
    v_doc_drive_id TEXT;
    v_doc_dup RECORD;
    v_status TEXT;
    v_line BIGINT := 0;
    v_created public.invoices%ROWTYPE;
    v_drive_pdf TEXT;
    v_drive_xml TEXT;
    v_prod_id TEXT;
    v_prod public.products%ROWTYPE;
    v_assoc_status TEXT;
    v_excluded BOOLEAN;
    v_has_unresolved BOOLEAN := FALSE;
    v_compat JSONB;
    v_compat_just TEXT;
    v_res JSONB;
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden registrar nuevas facturas.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    IF v_folio = '' OR v_supplier_name = '' THEN
        RAISE EXCEPTION 'El folio y proveedor de la factura son obligatorios.';
    END IF;
    IF jsonb_typeof(COALESCE(p_items, '[]'::jsonb)) <> 'array'
       OR jsonb_array_length(COALESCE(p_items, '[]'::jsonb)) = 0 THEN
        RAISE EXCEPTION 'La factura debe incluir al menos una partida.';
    END IF;

    v_inv_id := COALESCE(NULLIF(TRIM(COALESCE(p_invoice->>'id', '')), ''), 'inv_' || replace(gen_random_uuid()::text, '-', ''));

    v_payload_sha := encode(
        sha256(
            convert_to(
                jsonb_build_object(
                    'invoice', COALESCE(p_invoice, '{}'::jsonb),
                    'items', COALESCE(p_items, '[]'::jsonb),
                    'documents', COALESCE(p_documents, '[]'::jsonb),
                    'override', COALESCE(v_clean_override, '')
                )::TEXT,
                'UTF8'
            )
        ),
        'hex'
    );

    IF v_clean_op_id IS NOT NULL THEN
        PERFORM pg_advisory_xact_lock(hashtext('op|' || v_actor.organization_id || '|' || v_clean_op_id));
        SELECT * INTO v_existing_op
        FROM public.operation_ids o
        WHERE o.operation_id = v_clean_op_id;
        IF FOUND THEN
            IF (v_existing_op.organization_id IS NOT NULL AND v_existing_op.organization_id IS DISTINCT FROM v_actor.organization_id)
               OR v_existing_op.op_type IS DISTINCT FROM 'CREATE_INVOICE'
               OR (v_existing_op.payload_sha256 IS NOT NULL AND v_existing_op.payload_sha256 IS DISTINCT FROM v_payload_sha) THEN
                RAISE EXCEPTION 'IDEMPOTENCY_CONFLICT: El operation_id % ya fue utilizado con otros datos de factura.', v_clean_op_id;
            END IF;
            RETURN v_existing_op.result_json || jsonb_build_object('idempotent_replay', TRUE);
        END IF;
    END IF;

    IF v_fiscal_uuid IS NOT NULL THEN
        PERFORM pg_advisory_xact_lock(hashtext(v_actor.organization_id || '|uuid|' || v_fiscal_uuid));
    END IF;
    IF v_file_sha IS NOT NULL THEN
        PERFORM pg_advisory_xact_lock(hashtext(v_actor.organization_id || '|sha|' || v_file_sha));
    END IF;
    IF v_xml_sha IS NOT NULL THEN
        PERFORM pg_advisory_xact_lock(hashtext(v_actor.organization_id || '|sha|' || v_xml_sha));
    END IF;
    IF v_rfc IS NOT NULL THEN
        PERFORM pg_advisory_xact_lock(hashtext(v_actor.organization_id || '|rfc|' || v_rfc || '|' || UPPER(v_folio)));
    END IF;

    SELECT * INTO v_created FROM public.invoices WHERE id = v_inv_id AND organization_id = v_actor.organization_id;
    IF FOUND THEN
        RETURN jsonb_build_object('invoice', to_jsonb(v_created), 'idempotent_replay', TRUE);
    END IF;

    v_dup := public.fn_check_invoice_duplicate(v_file_sha, v_fiscal_uuid, v_rfc, v_serie, v_folio, v_date, v_xml_sha);
    v_dup_status := COALESCE(v_dup->>'status', 'NONE');

    IF v_dup_status = 'CONFIRMED_DUPLICATE' THEN
        RAISE EXCEPTION 'DUPLICATE_INVOICE:CONFIRMED_DUPLICATE:%', COALESCE(v_dup->>'matched_folio', v_folio);
    ELSIF v_dup_status = 'POSSIBLE_DUPLICATE' THEN
        SELECT COALESCE(os.allow_admin_duplicate_override, TRUE) INTO v_allow_override
        FROM public.operational_settings os
        WHERE os.organization_id = v_actor.organization_id
        ORDER BY os.updated_at DESC
        LIMIT 1;

        IF NOT (v_actor.role = 'ADMIN' AND COALESCE(v_allow_override, TRUE) AND v_clean_override IS NOT NULL AND LENGTH(v_clean_override) >= 8) THEN
            RAISE EXCEPTION 'DUPLICATE_INVOICE:%:%', v_dup_status, COALESCE(v_dup->>'matched_folio', v_folio);
        END IF;
    END IF;

    FOR v_doc IN SELECT * FROM jsonb_array_elements(COALESCE(p_documents, '[]'::jsonb))
    LOOP
        v_doc_sha := LOWER(NULLIF(TRIM(COALESCE(v_doc->>'sha256_hash', v_doc->>'sha256Hash', '')), ''));
        v_doc_drive_id := NULLIF(TRIM(COALESCE(v_doc->>'drive_file_id', v_doc->>'driveFileId', '')), '');
        IF v_doc_drive_id IS NULL OR NOT EXISTS (
            SELECT 1 FROM public.drive_files df
            WHERE df.id = v_doc_drive_id
              AND df.organization_id = v_actor.organization_id
              AND NULLIF(TRIM(COALESCE(df.drive_file_id, '')), '') IS NOT NULL
        ) THEN
            RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: Todo documento adjunto requiere archivo válido registrado en Drive.';
        END IF;
        IF v_doc_sha IS NOT NULL THEN
            PERFORM pg_advisory_xact_lock(hashtext(v_actor.organization_id || '|sha|' || v_doc_sha));
            SELECT i.folio INTO v_doc_dup
            FROM public.invoices i
            WHERE i.organization_id = v_actor.organization_id
              AND i.status <> 'CANCELLED'
              AND (
                  LOWER(TRIM(COALESCE(i.file_sha256, ''))) = v_doc_sha
                  OR LOWER(TRIM(COALESCE(i.xml_sha256, ''))) = v_doc_sha
                  OR EXISTS (
                      SELECT 1 FROM public.invoice_documents d
                      WHERE d.invoice_id = i.id
                        AND d.organization_id = v_actor.organization_id
                        AND LOWER(TRIM(COALESCE(d.sha256_hash, ''))) = v_doc_sha
                  )
              )
            LIMIT 1;
            IF FOUND THEN
                RAISE EXCEPTION 'DUPLICATE_INVOICE:CONFIRMED_DUPLICATE:%', v_doc_dup.folio;
            END IF;
        END IF;
    END LOOP;

    v_drive_pdf := NULLIF(TRIM(COALESCE(p_invoice->>'drive_pdf_file_id', p_invoice->>'drivePdfFileId', '')), '');
    IF v_drive_pdf IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM public.drive_files df
        WHERE df.id = v_drive_pdf
          AND df.organization_id = v_actor.organization_id
          AND NULLIF(TRIM(COALESCE(df.drive_file_id, '')), '') IS NOT NULL
    ) THEN
        RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: El PDF (%) no existe en Drive para tu organización.', v_drive_pdf;
    END IF;

    v_drive_xml := NULLIF(TRIM(COALESCE(p_invoice->>'drive_xml_file_id', p_invoice->>'driveXmlFileId', '')), '');
    IF v_drive_xml IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM public.drive_files df
        WHERE df.id = v_drive_xml
          AND df.organization_id = v_actor.organization_id
          AND NULLIF(TRIM(COALESCE(df.drive_file_id, '')), '') IS NOT NULL
    ) THEN
        RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: El XML (%) no existe en Drive para tu organización.', v_drive_xml;
    END IF;

    IF v_source_type <> 'MANUAL' THEN
        IF v_source_type IN ('PDF', 'PDF_AND_XML') AND v_drive_pdf IS NULL THEN
            RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: Las facturas PDF requieren archivo PDF válido en Google Drive.';
        END IF;
        IF v_source_type IN ('XML_CFDI', 'PDF_AND_XML') AND v_drive_xml IS NULL THEN
            RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: Las facturas XML requieren archivo XML válido en Google Drive.';
        END IF;
    END IF;

    v_status := UPPER(TRIM(COALESCE(p_invoice->>'status', 'PENDING_RECEPTION')));
    IF v_status NOT IN ('PENDING_VALIDATION', 'PENDING_RECEPTION') THEN
        v_status := 'PENDING_RECEPTION';
    END IF;

    INSERT INTO public.invoices (
        id, organization_id, folio, serie, supplier_name, supplier_rfc, invoice_date, fiscal_uuid,
        source_type, file_sha256, xml_sha256, pdf_file_name, xml_file_name,
        local_pdf_path, storage_pdf_path, storage_xml_path, drive_pdf_file_id, drive_xml_file_id,
        import_audit_summary, page_count, status, created_by_uid, created_by_name
    ) VALUES (
        v_inv_id, v_actor.organization_id, LEFT(v_folio, 80), LEFT(v_serie, 40),
        LEFT(v_supplier_name, 160), LEFT(v_rfc, 20), LEFT(v_date, 30), LEFT(v_fiscal_uuid, 80),
        v_source_type, COALESCE(v_file_sha, ''), v_xml_sha,
        NULLIF(TRIM(COALESCE(p_invoice->>'pdf_file_name', p_invoice->>'pdfFileName', '')), ''),
        NULLIF(TRIM(COALESCE(p_invoice->>'xml_file_name', p_invoice->>'xmlFileName', '')), ''),
        NULLIF(TRIM(COALESCE(p_invoice->>'local_pdf_path', p_invoice->>'localPdfPath', '')), ''),
        NULLIF(TRIM(COALESCE(p_invoice->>'storage_pdf_path', p_invoice->>'storagePdfPath', '')), ''),
        NULLIF(TRIM(COALESCE(p_invoice->>'storage_xml_path', p_invoice->>'storageXmlPath', '')), ''),
        v_drive_pdf, v_drive_xml,
        NULLIF(TRIM(COALESCE(p_invoice->>'import_audit_summary', p_invoice->>'importAuditSummary', '')), ''),
        GREATEST(1, COALESCE((p_invoice->>'page_count')::bigint, (p_invoice->>'pageCount')::bigint, 1)),
        v_status, v_actor.id, v_actor.display_name
    ) RETURNING * INTO v_created;

    FOR v_doc IN SELECT * FROM jsonb_array_elements(COALESCE(p_documents, '[]'::jsonb))
    LOOP
        v_doc_drive_id := NULLIF(TRIM(COALESCE(v_doc->>'drive_file_id', v_doc->>'driveFileId', '')), '');
        INSERT INTO public.invoice_documents (
            id, invoice_id, doc_kind, drive_file_id, storage_path, sha256_hash, file_name, byte_size, organization_id
        ) VALUES (
            COALESCE(NULLIF(TRIM(COALESCE(v_doc->>'id', '')), ''), 'idoc_' || replace(gen_random_uuid()::text, '-', '')),
            v_inv_id,
            CASE WHEN UPPER(COALESCE(v_doc->>'doc_kind', v_doc->>'docKind', 'PDF')) = 'XML' THEN 'XML' ELSE 'PDF' END,
            v_doc_drive_id,
            COALESCE(v_doc->>'storage_path', v_doc->>'storagePath', ''),
            LOWER(COALESCE(v_doc->>'sha256_hash', v_doc->>'sha256Hash', '')),
            COALESCE(v_doc->>'file_name', v_doc->>'fileName', 'documento'),
            GREATEST(0, COALESCE((v_doc->>'byte_size')::bigint, (v_doc->>'byteSize')::bigint, 0)),
            v_actor.organization_id
        ) ON CONFLICT (id) DO NOTHING;
    END LOOP;

    FOR v_item IN SELECT * FROM jsonb_array_elements(p_items)
    LOOP
        v_line := v_line + 1;
        v_excluded := COALESCE((v_item->>'excluded_non_inventory')::boolean, (v_item->>'excludedNonInventory')::boolean, FALSE);
        v_prod_id := NULLIF(TRIM(COALESCE(v_item->>'internal_product_id', v_item->>'internalProductId', '')), '');
        v_assoc_status := UPPER(TRIM(COALESCE(v_item->>'association_status', v_item->>'associationStatus', '')));
        v_assoc_status := CASE
            WHEN v_excluded THEN 'NON_INVENTORY'
            WHEN v_assoc_status IN ('MANUALLY_ASSOCIATED', 'MANUAL_OVERRIDE') THEN 'MANUAL_MATCHED'
            WHEN v_assoc_status IN ('INCOMPATIBLE_BLOCKED', 'INCOMPATIBLE_OVERRIDDEN') THEN 'INCOMPATIBLE'
            WHEN v_assoc_status IN ('PENDING', 'AUTO_MATCHED', 'MANUAL_MATCHED', 'DOUBTFUL_MATCH', 'INCOMPATIBLE', 'NON_INVENTORY') THEN v_assoc_status
            WHEN v_prod_id IS NOT NULL THEN 'AUTO_MATCHED'
            ELSE 'PENDING'
        END;
        v_compat_just := NULL;

        IF v_assoc_status = 'INCOMPATIBLE' AND v_status = 'PENDING_RECEPTION' THEN
            RAISE EXCEPTION 'INCOMPATIBLE_ASSOCIATION_BLOCKED: No se puede pasar a recepción una factura con partidas incompatibles (línea %).', v_line;
        END IF;

        IF v_prod_id IS NOT NULL AND NOT v_excluded THEN
            SELECT * INTO v_prod
            FROM public.products p
            WHERE p.internal_product_id = v_prod_id
              AND p.organization_id = v_actor.organization_id
              AND p.active = TRUE;
            IF NOT FOUND THEN
                RAISE EXCEPTION 'El producto % no existe o está inactivo en el catálogo de tu organización.', v_prod_id;
            END IF;

            v_compat := public.fn_evaluate_product_compatibility_sql(
                COALESCE(v_item->>'description', ''),
                COALESCE(v_item->>'product_code', v_item->>'productCode', ''),
                v_prod_id,
                '{}'::jsonb
            );
            IF COALESCE(v_compat->>'status', '') = 'INCOMPATIBLE' THEN
                IF v_status = 'PENDING_RECEPTION' OR v_assoc_status IN ('AUTO_MATCHED', 'MANUAL_MATCHED') THEN
                    RAISE EXCEPTION 'INCOMPATIBLE_ASSOCIATION_BLOCKED: Línea % (%) es incompatible con catálogo (%): %',
                        v_line, COALESCE(v_item->>'description', ''), v_prod.product_name, COALESCE(v_compat->>'justification', '');
                END IF;
                v_assoc_status := 'INCOMPATIBLE';
                v_compat_just := v_compat->>'justification';
            END IF;
        ELSE
            v_prod := NULL;
        END IF;

        IF NOT v_excluded AND (v_assoc_status IN ('PENDING', 'DOUBTFUL_MATCH', 'INCOMPATIBLE') OR v_prod_id IS NULL) THEN
            v_has_unresolved := TRUE;
        END IF;

        INSERT INTO public.invoice_items (
            id, invoice_id, organization_id, line_number, source_page,
            product_code, alternative_codes, scanned_barcode, sat_clave_prod_serv, sat_clave_unidad,
            description, unit_of_measure, original_invoice_quantity, original_invoice_unit,
            conversion_factor, expected_quantity, doubtful_data, doubtful_reason, consolidated_count,
            internal_product_id, matched_product_name, catalog_code1, catalog_code2,
            association_status, association_justification, excluded_non_inventory, exclusion_reason, status
        ) VALUES (
            COALESCE(NULLIF(TRIM(COALESCE(v_item->>'id', '')), ''), v_inv_id || '_item_' || v_line::text),
            v_inv_id, v_actor.organization_id,
            COALESCE((v_item->>'line_number')::bigint, (v_item->>'lineNumber')::bigint, v_line),
            GREATEST(1, COALESCE((v_item->>'source_page')::bigint, (v_item->>'sourcePage')::bigint, 1)),
            COALESCE(v_item->>'product_code', v_item->>'productCode', ''),
            COALESCE(v_item->'alternative_codes', v_item->'alternativeCodes', '[]'::jsonb),
            NULLIF(TRIM(COALESCE(v_item->>'scanned_barcode', v_item->>'scannedBarcode', '')), ''),
            NULLIF(TRIM(COALESCE(v_item->>'sat_clave_prod_serv', v_item->>'satClaveProdServ', '')), ''),
            NULLIF(TRIM(COALESCE(v_item->>'sat_clave_unidad', v_item->>'satClaveUnidad', '')), ''),
            COALESCE(v_item->>'description', ''),
            NULLIF(TRIM(COALESCE(v_item->>'unit_of_measure', v_item->>'unitOfMeasure', '')), ''),
            (v_item->>'original_invoice_quantity')::bigint,
            NULLIF(TRIM(COALESCE(v_item->>'original_invoice_unit', v_item->>'originalInvoiceUnit', '')), ''),
            GREATEST(1, COALESCE((v_item->>'conversion_factor')::bigint, (v_item->>'conversionFactor')::bigint, 1)),
            GREATEST(0, COALESCE((v_item->>'expected_quantity')::bigint, (v_item->>'expectedQuantity')::bigint, 0)),
            COALESCE((v_item->>'doubtful_data')::boolean, (v_item->>'doubtfulData')::boolean, FALSE),
            NULLIF(TRIM(COALESCE(v_item->>'doubtful_reason', v_item->>'doubtfulReason', '')), ''),
            GREATEST(1, COALESCE((v_item->>'consolidated_count')::bigint, (v_item->>'consolidatedCount')::bigint, 1)),
            CASE WHEN v_excluded THEN NULL ELSE v_prod_id END,
            CASE WHEN v_prod_id IS NOT NULL AND NOT v_excluded THEN v_prod.product_name ELSE NULL END,
            CASE WHEN v_prod_id IS NOT NULL AND NOT v_excluded THEN NULLIF(TRIM(COALESCE(v_prod.original_code1, '')), '') ELSE NULL END,
            CASE WHEN v_prod_id IS NOT NULL AND NOT v_excluded THEN NULLIF(TRIM(COALESCE(v_prod.original_code2, '')), '') ELSE NULL END,
            v_assoc_status,
            COALESCE(v_compat_just, NULLIF(TRIM(COALESCE(v_item->>'association_justification', v_item->>'associationJustification', '')), '')),
            v_excluded,
            NULLIF(TRIM(COALESCE(v_item->>'exclusion_reason', v_item->>'exclusionReason', '')), ''),
            'PENDING'
        );
    END LOOP;

    IF v_status = 'PENDING_RECEPTION' AND v_has_unresolved THEN
        RAISE EXCEPTION 'INCOMPATIBLE_ASSOCIATION_BLOCKED: No se puede enviar a recepción una factura con partidas pendientes, dudosas o incompatibles.';
    END IF;

    PERFORM public.fn_recompute_invoice_totals(v_inv_id);
    SELECT * INTO v_created FROM public.invoices WHERE id = v_inv_id;

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, metadata, summary, organization_id, created_at
    ) VALUES (
        'aud_' || replace(gen_random_uuid()::text, '-', ''),
        CASE WHEN v_clean_override IS NOT NULL THEN 'INVOICE_CREATED_DUPLICATE_OVERRIDE' ELSE 'INVOICE_CREATED' END,
        v_actor.id, v_actor.display_name, v_actor.role, 'invoices', v_inv_id,
        v_clean_override,
        jsonb_build_object('folio', v_folio, 'supplier', v_supplier_name, 'items_count', v_line, 'duplicate_status', v_dup_status),
        'Registró factura folio ' || v_folio || ' de ' || v_supplier_name || ' (' || v_line || ' partidas).',
        v_actor.organization_id, NOW()
    );

    v_res := jsonb_build_object('invoice', to_jsonb(v_created), 'idempotent_replay', FALSE);

    IF v_clean_op_id IS NOT NULL THEN
        INSERT INTO public.operation_ids (
            operation_id, op_type, actor_uid, invoice_id, organization_id, item_id, payload_sha256, result_json
        ) VALUES (
            v_clean_op_id, 'CREATE_INVOICE', v_actor.id, v_inv_id, v_actor.organization_id, NULL, v_payload_sha, v_res
        );
    END IF;

    RETURN v_res;
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_approve_pending_invoice(p_invoice_id TEXT)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_inv public.invoices%ROWTYPE;
    v_unresolved_count INT := 0;
    v_inactive_count INT := 0;
    v_it public.invoice_items%ROWTYPE;
    v_compat JSONB;
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden autorizar facturas para recepción.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    SELECT * INTO v_inv FROM public.invoices WHERE id = p_invoice_id AND organization_id = v_actor.organization_id FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Factura no encontrada.'; END IF;
    IF v_inv.status <> 'PENDING_VALIDATION' THEN
        RETURN to_jsonb(v_inv);
    END IF;

    SELECT COUNT(*) INTO v_unresolved_count
    FROM public.invoice_items it
    WHERE it.invoice_id = v_inv.id
      AND it.organization_id = v_actor.organization_id
      AND it.excluded_non_inventory = FALSE
      AND (
          it.association_status IN ('PENDING', 'DOUBTFUL_MATCH', 'INCOMPATIBLE')
          OR NULLIF(TRIM(COALESCE(it.internal_product_id, '')), '') IS NULL
      );
    IF v_unresolved_count > 0 THEN
        RAISE EXCEPTION 'INCOMPATIBLE_ASSOCIATION_BLOCKED: Aún hay % partida(s) sin asociar, dudosas o incompatibles antes de autorizar la recepción.', v_unresolved_count;
    END IF;

    SELECT COUNT(*) INTO v_inactive_count
    FROM public.invoice_items it
    LEFT JOIN public.products p
      ON p.internal_product_id = it.internal_product_id
     AND p.organization_id = v_actor.organization_id
    WHERE it.invoice_id = v_inv.id
      AND it.organization_id = v_actor.organization_id
      AND it.excluded_non_inventory = FALSE
      AND (p.internal_product_id IS NULL OR p.active IS DISTINCT FROM TRUE);
    IF v_inactive_count > 0 THEN
        RAISE EXCEPTION 'INCOMPATIBLE_ASSOCIATION_BLOCKED: Hay % partida(s) vinculadas a productos inexistentes o inactivos en el catálogo.', v_inactive_count;
    END IF;

    FOR v_it IN
        SELECT * FROM public.invoice_items it
        WHERE it.invoice_id = v_inv.id
          AND it.organization_id = v_actor.organization_id
          AND it.excluded_non_inventory = FALSE
    LOOP
        v_compat := public.fn_evaluate_product_compatibility_sql(
            v_it.description,
            v_it.product_code,
            v_it.internal_product_id,
            '{}'::jsonb
        );
        IF COALESCE(v_compat->>'status', '') = 'INCOMPATIBLE' THEN
            RAISE EXCEPTION 'INCOMPATIBLE_ASSOCIATION_BLOCKED: Partida % (%) incompatible con catálogo: %',
                v_it.line_number, v_it.product_code, COALESCE(v_compat->>'justification', '');
        END IF;
    END LOOP;

    UPDATE public.invoices
    SET status = 'PENDING_RECEPTION',
        updated_at = NOW()
    WHERE id = v_inv.id
    RETURNING * INTO v_inv;

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        summary, organization_id, created_at
    ) VALUES (
        'aud_' || replace(gen_random_uuid()::text, '-', ''),
        'INVOICE_APPROVED_FOR_RECEPTION',
        v_actor.id, v_actor.display_name, v_actor.role, 'invoices', v_inv.id,
        'Aprobó factura folio ' || v_inv.folio || ' para iniciar recepción.',
        v_actor.organization_id, NOW()
    );

    RETURN to_jsonb(v_inv);
END;
$$;

-- ============================================================================
-- 5. BULK CATALOG IMPORT CONTRACT, RESUME & STORAGE OPTIMIZATION
-- ============================================================================

DROP FUNCTION IF EXISTS public.fn_upsert_products_batch_v2(
    JSONB, TEXT, TEXT, TEXT, BIGINT, BIGINT, BIGINT, BIGINT, BIGINT, BIGINT, TEXT, TEXT, TEXT
);

CREATE OR REPLACE FUNCTION public.fn_upsert_products_batch_v2(
    p_batch JSONB,
    p_file_name TEXT DEFAULT '',
    p_file_format TEXT DEFAULT 'XLSX',
    p_sheet_name TEXT DEFAULT NULL,
    p_total_rows BIGINT DEFAULT 0,
    p_valid_rows BIGINT DEFAULT 0,
    p_duplicate_count BIGINT DEFAULT 0,
    p_conflict_count BIGINT DEFAULT 0,
    p_incomplete_count BIGINT DEFAULT 0,
    p_needs_review_count BIGINT DEFAULT 0,
    p_content_sha256 TEXT DEFAULT NULL,
    p_client_batch_id TEXT DEFAULT NULL,
    p_import_session_id TEXT DEFAULT NULL,
    p_chunk_index INT DEFAULT 0,
    p_total_chunks INT DEFAULT 1,
    p_is_final_chunk BOOLEAN DEFAULT TRUE,
    p_file_sha256 TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_next_version BIGINT;
    v_elem JSONB;
    v_id TEXT;
    v_inserted BIGINT := 0;
    v_updated BIGINT := 0;
    v_existed BOOLEAN;
    v_batch_id TEXT := 'imp_' || replace(gen_random_uuid()::text, '-', '');
    v_total_count INT;
    v_active_count INT;
    v_batch_len INT := jsonb_array_length(COALESCE(p_batch, '[]'::jsonb));
    v_clean_client_batch TEXT := NULLIF(TRIM(COALESCE(p_client_batch_id, '')), '');
    v_clean_session_id TEXT := NULLIF(TRIM(COALESCE(p_import_session_id, '')), '');
    v_clean_client_sha TEXT := LOWER(COALESCE(NULLIF(TRIM(COALESCE(p_content_sha256, '')), ''), ''));
    v_clean_file_sha TEXT := NULLIF(LOWER(TRIM(COALESCE(p_file_sha256, ''))), '');
    v_server_sha TEXT := encode(sha256(convert_to(COALESCE(p_batch, '[]'::jsonb)::TEXT, 'UTF8')), 'hex');
    v_prev_idem public.catalog_batch_idempotency%ROWTYPE;
    v_existing_session public.inventory_import_batches%ROWTYPE;
    v_clean_file_name TEXT := NULLIF(TRIM(COALESCE(p_file_name, '')), '');
    v_clean_sheet_name TEXT := NULLIF(TRIM(COALESCE(p_sheet_name, '')), '');
    v_clean_format TEXT := UPPER(COALESCE(NULLIF(TRIM(COALESCE(p_file_format, '')), ''), 'XLSX'));
    v_chunk_idx INT := COALESCE(p_chunk_index, 0);
    v_total_chunks INT := GREATEST(1, COALESCE(p_total_chunks, 1));
    v_committed_indices JSONB := '[]'::jsonb;
    v_chunks_committed INT := 0;
    v_is_completed BOOLEAN := FALSE;
    v_import_status TEXT := 'COMPLETED';
    v_cv_id TEXT;
    v_res JSONB;
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Permiso denegado: solo Supervisor o Administrador pueden actualizar el catálogo.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    IF v_chunk_idx < 0 OR v_chunk_idx >= v_total_chunks THEN
        RAISE EXCEPTION 'IMPORT_SESSION_CONFLICT: Índice de bloque (%) fuera de rango (%).', v_chunk_idx, v_total_chunks;
    END IF;
    IF v_clean_session_id IS NOT NULL AND v_total_chunks > 1 AND COALESCE(p_total_rows, 0) <= 0 THEN
        RAISE EXCEPTION 'IMPORT_SESSION_CONFLICT: Todos los bloques de una importación deben enviar el total real de filas (> 0) de forma consistente.';
    END IF;
    IF v_clean_session_id IS NOT NULL AND v_clean_file_name IS NULL THEN
        RAISE EXCEPTION 'IMPORT_SESSION_CONFLICT: Todos los bloques de una importación deben incluir el nombre de archivo consistente.';
    END IF;

    v_cv_id := CASE WHEN v_actor.organization_id = 'matherram' THEN 'matherram_main' ELSE v_actor.organization_id || '_main' END;
    PERFORM pg_advisory_xact_lock(hashtext('catalog_ver|' || v_actor.organization_id));

    IF v_clean_session_id IS NOT NULL THEN
        SELECT * INTO v_existing_session
        FROM public.inventory_import_batches ib
        WHERE ib.organization_id = v_actor.organization_id
          AND ib.import_session_id = v_clean_session_id
        FOR UPDATE;
    END IF;

    IF v_clean_client_batch IS NOT NULL THEN
        SELECT * INTO v_prev_idem
        FROM public.catalog_batch_idempotency
        WHERE organization_id = v_actor.organization_id
          AND client_batch_id = v_clean_client_batch;
        IF FOUND THEN
            IF (v_clean_client_sha <> ''
                AND COALESCE(v_prev_idem.content_sha256, '') <> ''
                AND v_prev_idem.content_sha256 IS DISTINCT FROM v_clean_client_sha)
               OR (COALESCE(v_prev_idem.server_content_sha256, '') <> ''
                   AND v_prev_idem.server_content_sha256 IS DISTINCT FROM v_server_sha) THEN
                RAISE EXCEPTION 'IDEMPOTENCY_CONFLICT: El lote % ya fue registrado con otro contenido.', v_clean_client_batch;
            END IF;
            RETURN v_prev_idem.result_json || jsonb_build_object(
                'idempotent_replay', TRUE,
                'import_status', COALESCE(v_existing_session.import_status, v_prev_idem.result_json->>'import_status', 'IN_PROGRESS'),
                'chunks_committed', COALESCE(v_existing_session.chunks_committed, (v_prev_idem.result_json->>'chunks_committed')::int, 1)
            );
        END IF;
    END IF;

    IF v_clean_session_id IS NOT NULL AND v_existing_session.id IS NOT NULL THEN
        IF (v_existing_session.file_name IS DISTINCT FROM COALESCE(v_clean_file_name, v_clean_session_id))
           OR (NULLIF(TRIM(COALESCE(v_existing_session.sheet_name, '')), '') IS DISTINCT FROM v_clean_sheet_name)
           OR (v_existing_session.file_format IS DISTINCT FROM v_clean_format)
           OR (v_existing_session.total_rows_read IS DISTINCT FROM COALESCE(p_total_rows, 0))
           OR (v_existing_session.total_chunks_expected IS DISTINCT FROM v_total_chunks)
           OR (v_clean_file_sha IS NOT NULL AND NULLIF(TRIM(COALESCE(v_existing_session.session_manifest_sha256, '')), '') IS NOT NULL
               AND v_existing_session.session_manifest_sha256 IS DISTINCT FROM v_clean_file_sha) THEN
            RAISE EXCEPTION 'IMPORT_SESSION_CONFLICT: La sesión % ya pertenece a otro archivo o configuración (% / % filas / % bloques).',
                v_clean_session_id, v_existing_session.file_name, v_existing_session.total_rows_read, v_existing_session.total_chunks_expected;
        END IF;

        IF v_existing_session.import_status = 'COMPLETED' THEN
            RAISE EXCEPTION 'IMPORT_SESSION_CONFLICT: La sesión % ya fue finalizada y no acepta nuevos bloques.', v_clean_session_id;
        END IF;

        IF COALESCE(v_existing_session.committed_chunk_indices, '[]'::jsonb) @> to_jsonb(v_chunk_idx) THEN
            RAISE EXCEPTION 'IDEMPOTENCY_CONFLICT: El bloque % de la sesión % ya fue procesado con otro identificador.',
                v_chunk_idx, v_clean_session_id;
        END IF;
    END IF;

    SELECT current_version INTO v_next_version
    FROM public.catalog_versions
    WHERE id = v_cv_id
    FOR UPDATE;

    IF v_next_version IS NULL THEN
        INSERT INTO public.catalog_versions (id, organization_id, current_version, updated_by_uid, updated_by_name)
        VALUES (v_cv_id, v_actor.organization_id, 0, v_actor.id, v_actor.display_name)
        ON CONFLICT (id) DO NOTHING;
        SELECT current_version INTO v_next_version FROM public.catalog_versions WHERE id = v_cv_id FOR UPDATE;
    END IF;

    IF v_batch_len > 0 THEN
        v_next_version := v_next_version + 1;
    END IF;

    FOR v_elem IN SELECT * FROM jsonb_array_elements(COALESCE(p_batch, '[]'::jsonb))
    LOOP
        v_id := NULLIF(TRIM(COALESCE(v_elem->>'internal_product_id', '')), '');
        IF v_id IS NULL THEN
            CONTINUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.products
            WHERE internal_product_id = v_id AND organization_id IS DISTINCT FROM v_actor.organization_id
        ) THEN
            RAISE EXCEPTION 'El producto % pertenece a otra organización.', v_id;
        END IF;

        SELECT EXISTS(
            SELECT 1 FROM public.products
            WHERE internal_product_id = v_id AND organization_id = v_actor.organization_id
        ) INTO v_existed;

        -- Preserve leading zeros strictly as TEXT (original_code1, original_code2, normalized_code1, normalized_code2)
        INSERT INTO public.products (
            internal_product_id, product_name, original_code1, original_code2,
            normalized_code1, normalized_code2, identified_provider_code, identified_barcode,
            identified_barcode_format, code_classification_note, additional_equivalences,
            normalized_all_codes, search_tokens, unit_of_measure, presentation, supplier_name,
            active, has_corrupted_code, corruption_note, import_batch_id, modification_count,
            sync_version, organization_id, updated_at, deleted_at
        ) VALUES (
            v_id,
            COALESCE(v_elem->>'product_name', ''),
            COALESCE(v_elem->>'original_code1', ''),
            COALESCE(v_elem->>'original_code2', ''),
            COALESCE(v_elem->>'normalized_code1', ''),
            COALESCE(v_elem->>'normalized_code2', ''),
            v_elem->>'identified_provider_code',
            v_elem->>'identified_barcode',
            v_elem->>'identified_barcode_format',
            v_elem->>'code_classification_note',
            COALESCE(v_elem->'additional_equivalences', '[]'::jsonb),
            '[]'::jsonb,
            '[]'::jsonb,
            COALESCE(NULLIF(v_elem->>'unit_of_measure', ''), 'PZA'),
            v_elem->>'presentation',
            v_elem->>'supplier_name',
            COALESCE((v_elem->>'active')::boolean, TRUE),
            COALESCE((v_elem->>'has_corrupted_code')::boolean, FALSE),
            v_elem->>'corruption_note',
            COALESCE(NULLIF(v_elem->>'import_batch_id', ''), v_clean_session_id, v_batch_id),
            COALESCE((v_elem->>'modification_count')::bigint, 0),
            v_next_version,
            v_actor.organization_id,
            NOW(),
            CASE WHEN COALESCE((v_elem->>'active')::boolean, TRUE) THEN NULL ELSE NOW() END
        )
        ON CONFLICT (internal_product_id) DO UPDATE SET
            product_name = EXCLUDED.product_name,
            original_code1 = EXCLUDED.original_code1,
            original_code2 = EXCLUDED.original_code2,
            normalized_code1 = EXCLUDED.normalized_code1,
            normalized_code2 = EXCLUDED.normalized_code2,
            identified_provider_code = EXCLUDED.identified_provider_code,
            identified_barcode = EXCLUDED.identified_barcode,
            identified_barcode_format = EXCLUDED.identified_barcode_format,
            code_classification_note = EXCLUDED.code_classification_note,
            additional_equivalences = EXCLUDED.additional_equivalences,
            normalized_all_codes = '[]'::jsonb,
            search_tokens = '[]'::jsonb,
            unit_of_measure = EXCLUDED.unit_of_measure,
            presentation = EXCLUDED.presentation,
            supplier_name = EXCLUDED.supplier_name,
            active = EXCLUDED.active,
            has_corrupted_code = EXCLUDED.has_corrupted_code,
            corruption_note = EXCLUDED.corruption_note,
            import_batch_id = EXCLUDED.import_batch_id,
            modification_count = public.products.modification_count + 1,
            sync_version = v_next_version,
            updated_at = NOW(),
            deleted_at = CASE WHEN EXCLUDED.active THEN NULL ELSE COALESCE(public.products.deleted_at, NOW()) END
        WHERE public.products.organization_id = v_actor.organization_id
          AND (
            public.products.product_name,
            public.products.original_code1,
            public.products.original_code2,
            public.products.normalized_code1,
            public.products.normalized_code2,
            public.products.identified_provider_code,
            public.products.identified_barcode,
            public.products.identified_barcode_format,
            public.products.additional_equivalences,
            public.products.unit_of_measure,
            public.products.presentation,
            public.products.supplier_name,
            public.products.active,
            public.products.has_corrupted_code,
            public.products.corruption_note
        ) IS DISTINCT FROM (
            EXCLUDED.product_name,
            EXCLUDED.original_code1,
            EXCLUDED.original_code2,
            EXCLUDED.normalized_code1,
            EXCLUDED.normalized_code2,
            EXCLUDED.identified_provider_code,
            EXCLUDED.identified_barcode,
            EXCLUDED.identified_barcode_format,
            EXCLUDED.additional_equivalences,
            EXCLUDED.unit_of_measure,
            EXCLUDED.presentation,
            EXCLUDED.supplier_name,
            EXCLUDED.active,
            EXCLUDED.has_corrupted_code,
            EXCLUDED.corruption_note
        );

        IF FOUND THEN
            IF v_existed THEN v_updated := v_updated + 1; ELSE v_inserted := v_inserted + 1; END IF;
        END IF;
    END LOOP;

    SELECT COUNT(*), COUNT(*) FILTER (WHERE active = TRUE)
    INTO v_total_count, v_active_count
    FROM public.products
    WHERE organization_id = v_actor.organization_id;

    IF v_inserted > 0 OR v_updated > 0 THEN
        UPDATE public.catalog_versions
        SET current_version = v_next_version,
            total_products = v_total_count,
            active_products = v_active_count,
            updated_by_uid = v_actor.id,
            updated_by_name = v_actor.display_name,
            updated_at = NOW()
        WHERE id = v_cv_id;
    ELSE
        SELECT current_version INTO v_next_version FROM public.catalog_versions WHERE id = v_cv_id;
    END IF;

    IF v_clean_session_id IS NOT NULL THEN
        SELECT COALESCE(jsonb_agg(x ORDER BY x), '[]'::jsonb)
        INTO v_committed_indices
        FROM (
            SELECT DISTINCT (val)::INT AS x
            FROM jsonb_array_elements_text(COALESCE(v_existing_session.committed_chunk_indices, '[]'::jsonb)) val
            UNION
            SELECT v_chunk_idx
        ) sub;
        v_chunks_committed := jsonb_array_length(v_committed_indices);
        v_is_completed := (v_chunks_committed >= v_total_chunks) AND (COALESCE(p_is_final_chunk, TRUE) OR v_chunks_committed = v_total_chunks);
        v_import_status := CASE WHEN v_is_completed THEN 'COMPLETED' ELSE 'IN_PROGRESS' END;

        INSERT INTO public.inventory_import_batches (
            id, file_name, sheet_name, file_format, total_rows_read, valid_rows,
            inserted_count, updated_count, duplicate_count, conflict_count,
            incomplete_count, needs_review_count, imported_by_uid, imported_by_name,
            organization_id, content_sha256, client_batch_id, import_session_id,
            import_status, total_chunks_expected, chunks_committed,
            committed_chunk_indices, session_manifest_sha256, completed_at
        ) VALUES (
            v_clean_session_id,
            COALESCE(v_clean_file_name, v_clean_session_id),
            v_clean_sheet_name,
            v_clean_format,
            COALESCE(p_total_rows, 0),
            COALESCE(p_valid_rows, 0),
            v_inserted,
            v_updated,
            COALESCE(p_duplicate_count, 0),
            COALESCE(p_conflict_count, 0),
            COALESCE(p_incomplete_count, 0),
            COALESCE(p_needs_review_count, 0),
            v_actor.id,
            v_actor.display_name,
            v_actor.organization_id,
            COALESCE(NULLIF(v_clean_client_sha, ''), v_server_sha),
            NULL,
            v_clean_session_id,
            v_import_status,
            v_total_chunks,
            v_chunks_committed,
            v_committed_indices,
            COALESCE(v_clean_file_sha, v_clean_client_sha, v_server_sha),
            CASE WHEN v_is_completed THEN NOW() ELSE NULL END
        )
        ON CONFLICT (organization_id, import_session_id) WHERE import_session_id IS NOT NULL DO UPDATE SET
            inserted_count = public.inventory_import_batches.inserted_count + EXCLUDED.inserted_count,
            updated_count = public.inventory_import_batches.updated_count + EXCLUDED.updated_count,
            valid_rows = GREATEST(public.inventory_import_batches.valid_rows, COALESCE(p_valid_rows, 0)),
            duplicate_count = GREATEST(public.inventory_import_batches.duplicate_count, COALESCE(p_duplicate_count, 0)),
            conflict_count = GREATEST(public.inventory_import_batches.conflict_count, COALESCE(p_conflict_count, 0)),
            incomplete_count = GREATEST(public.inventory_import_batches.incomplete_count, COALESCE(p_incomplete_count, 0)),
            needs_review_count = GREATEST(public.inventory_import_batches.needs_review_count, COALESCE(p_needs_review_count, 0)),
            import_status = v_import_status,
            chunks_committed = v_chunks_committed,
            committed_chunk_indices = v_committed_indices,
            completed_at = CASE WHEN v_is_completed THEN NOW() ELSE NULL END;
        v_batch_id := v_clean_session_id;
    ELSIF v_clean_file_name IS NOT NULL THEN
        v_import_status := 'COMPLETED';
        v_chunks_committed := 1;
        v_committed_indices := jsonb_build_array(0);
        INSERT INTO public.inventory_import_batches (
            id, file_name, sheet_name, file_format, total_rows_read, valid_rows,
            inserted_count, updated_count, duplicate_count, conflict_count,
            incomplete_count, needs_review_count, imported_by_uid, imported_by_name,
            organization_id, content_sha256, client_batch_id,
            import_status, total_chunks_expected, chunks_committed,
            committed_chunk_indices, session_manifest_sha256, completed_at
        ) VALUES (
            v_batch_id, v_clean_file_name, v_clean_sheet_name, v_clean_format, p_total_rows, p_valid_rows,
            v_inserted, v_updated, p_duplicate_count, p_conflict_count,
            p_incomplete_count, p_needs_review_count, v_actor.id, v_actor.display_name,
            v_actor.organization_id, COALESCE(NULLIF(v_clean_client_sha, ''), v_server_sha), v_clean_client_batch,
            'COMPLETED', 1, 1, jsonb_build_array(0), COALESCE(v_clean_file_sha, v_clean_client_sha, v_server_sha), NOW()
        ) ON CONFLICT DO NOTHING;
    END IF;

    -- Compact acknowledgment only (NO persisted_products JSONB bloat in Postgres or HTTP)
    v_res := jsonb_build_object(
        'batch_id', v_batch_id,
        'import_session_id', v_clean_session_id,
        'import_status', v_import_status,
        'chunk_index', v_chunk_idx,
        'total_chunks', v_total_chunks,
        'chunks_committed', v_chunks_committed,
        'sync_version', COALESCE(v_next_version, 0),
        'catalog_version', COALESCE(v_next_version, 0),
        'inserted_count', v_inserted,
        'updated_count', v_updated,
        'total_products', v_total_count,
        'active_products', v_active_count,
        'server_content_sha256', v_server_sha,
        'idempotent_replay', FALSE
    );

    IF v_clean_client_batch IS NOT NULL THEN
        INSERT INTO public.catalog_batch_idempotency (
            id, organization_id, client_batch_id, content_sha256, server_content_sha256, result_json, created_by_uid
        ) VALUES (
            'cbi_' || replace(gen_random_uuid()::text, '-', ''),
            v_actor.organization_id, v_clean_client_batch, COALESCE(NULLIF(v_clean_client_sha, ''), v_server_sha), v_server_sha, v_res, v_actor.id
        ) ON CONFLICT (organization_id, client_batch_id) DO NOTHING;
    END IF;

    RETURN v_res;
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_get_import_session_status(p_import_session_id TEXT)
RETURNS JSONB
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_clean_id TEXT := NULLIF(TRIM(COALESCE(p_import_session_id, '')), '');
    v_row public.inventory_import_batches%ROWTYPE;
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Permiso denegado.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;
    IF v_clean_id IS NULL THEN
        RETURN jsonb_build_object('found', FALSE);
    END IF;

    SELECT * INTO v_row
    FROM public.inventory_import_batches ib
    WHERE ib.organization_id = v_actor.organization_id
      AND ib.import_session_id = v_clean_id
    LIMIT 1;
    IF NOT FOUND THEN
        RETURN jsonb_build_object('found', FALSE, 'import_session_id', v_clean_id);
    END IF;

    RETURN jsonb_build_object(
        'found', TRUE,
        'import_session_id', v_row.import_session_id,
        'file_name', v_row.file_name,
        'sheet_name', v_row.sheet_name,
        'file_format', v_row.file_format,
        'total_rows_read', v_row.total_rows_read,
        'import_status', v_row.import_status,
        'total_chunks_expected', v_row.total_chunks_expected,
        'chunks_committed', v_row.chunks_committed,
        'committed_chunk_indices', COALESCE(v_row.committed_chunk_indices, '[]'::jsonb),
        'session_manifest_sha256', v_row.session_manifest_sha256,
        'inserted_count', v_row.inserted_count,
        'updated_count', v_row.updated_count
    );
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
    v_op_days INT := GREATEST(COALESCE(p_retention_days, 30), 30);
    v_cutoff TIMESTAMPTZ := NOW() - make_interval(days => v_days);
    v_op_cutoff TIMESTAMPTZ := NOW() - make_interval(days => v_op_days);
    v_notif_cutoff TIMESTAMPTZ := NOW() - INTERVAL '30 days';
    v_now_ms BIGINT := (EXTRACT(EPOCH FROM NOW()) * 1000)::BIGINT;
    v_actor public.users%ROWTYPE;
    v_target_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_op_ids_deleted INT := 0;
    v_locks_deleted INT := 0;
    v_notif_deleted INT := 0;
    v_heartbeats_deleted INT := 0;
    v_cbi_trimmed INT := 0;
    v_cbi_deleted INT := 0;
    v_orphan_drive_deleted INT := 0;
    v_orphan_drive_queued INT := 0;
    v_row RECORD;
BEGIN
    IF COALESCE(auth.role(), '') = 'service_role' THEN
        IF p_actor_uid IS NOT NULL THEN
            SELECT * INTO v_actor
            FROM public.users
            WHERE id = p_actor_uid AND active = TRUE AND status = 'ACTIVE' AND role = 'ADMIN';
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
        WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE' AND role = 'ADMIN';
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
      AND COALESCE(o.organization_id, u.organization_id) = v_target_org_id
      AND o.created_at < v_op_cutoff
      AND NOT EXISTS (
          SELECT 1 FROM public.invoices inv
          WHERE inv.id = o.invoice_id
            AND inv.organization_id = v_target_org_id
            AND (
                inv.status IN ('PENDING_VALIDATION', 'PENDING_RECEPTION', 'IN_PROGRESS', 'PENDING_CLOSURE')
                OR inv.updated_at >= v_op_cutoff
            )
      );
    GET DIAGNOSTICS v_op_ids_deleted = ROW_COUNT;

    -- Strip legacy persisted_products JSONB payloads without losing idempotency keys/hashes
    UPDATE public.catalog_batch_idempotency cbi
    SET result_json = cbi.result_json - 'persisted_products'
    WHERE cbi.organization_id = v_target_org_id
      AND cbi.result_json ? 'persisted_products';
    GET DIAGNOSTICS v_cbi_trimmed = ROW_COUNT;

    -- Prune old completed catalog_batch_idempotency rows (>= 30 days) only when no import session is still in progress
    DELETE FROM public.catalog_batch_idempotency cbi
    WHERE cbi.organization_id = v_target_org_id
      AND cbi.created_at < v_op_cutoff
      AND NOT EXISTS (
          SELECT 1 FROM public.inventory_import_batches ib
          WHERE ib.organization_id = v_target_org_id
            AND ib.import_status = 'IN_PROGRESS'
            AND cbi.client_batch_id LIKE (COALESCE(ib.import_session_id, '__never__') || '%')
      );
    GET DIAGNOSTICS v_cbi_deleted = ROW_COUNT;

    DELETE FROM public.count_locks
    WHERE organization_id = v_target_org_id
      AND (active = FALSE OR expires_at_epoch_ms < (v_now_ms - 86400000));
    GET DIAGNOSTICS v_locks_deleted = ROW_COUNT;

    DELETE FROM public.notifications
    WHERE organization_id = v_target_org_id
      AND created_at < v_notif_cutoff;
    GET DIAGNOSTICS v_notif_deleted = ROW_COUNT;

    -- Never prune unresolved device heartbeats even if older than retention window
    DELETE FROM public.device_sync_heartbeats
    WHERE organization_id = v_target_org_id
      AND (resolved_at IS NOT NULL OR (pending_ops_count = 0 AND conflict_ops_count = 0))
      AND last_heartbeat_at < v_cutoff;
    GET DIAGNOSTICS v_heartbeats_deleted = ROW_COUNT;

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
                v_row.drive_file_id, v_row.id, v_row.organization_id,
                v_row.invoice_id, COALESCE(v_row.reception_label, 'HUERFANO'),
                'Depuración segura de metadatos Drive sin referencia activa',
                v_actor.id, COALESCE(NULLIF(v_actor.display_name, ''), 'Sistema'),
                'PENDING', NOW()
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
        'catalog_batch_idempotency_trimmed', v_cbi_trimmed,
        'catalog_batch_idempotency_deleted', v_cbi_deleted,
        'count_locks_deleted', v_locks_deleted,
        'notifications_deleted', v_notif_deleted,
        'heartbeats_deleted', v_heartbeats_deleted,
        'orphan_drive_files_deleted', v_orphan_drive_deleted,
        'orphan_drive_files_queued', v_orphan_drive_queued
    );
END;
$$;

-- ============================================================================
-- 6. SAFE EMPTIED PARENT FOLDER CLEANUP (NO FALSE MANUAL_REVIEW)
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_has_active_or_recent_folder_write(
    p_org_id TEXT,
    p_drive_folder_id TEXT,
    p_folder_path TEXT,
    p_source_invoice_id TEXT DEFAULT NULL,
    p_quiet_window_seconds INT DEFAULT 120,
    p_self_cleanup_invoice_id TEXT DEFAULT NULL,
    p_emptied_in_current_run BOOLEAN DEFAULT FALSE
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
    v_quiet_sec INT := LEAST(GREATEST(COALESCE(p_quiet_window_seconds, 120), 10), 3600);
    v_is_self_leaf_cleanup BOOLEAN := FALSE;
    v_is_self_hierarchy_cleanup BOOLEAN := FALSE;
    v_has_active_lease BOOLEAN := FALSE;
    v_has_recent_write BOOLEAN := FALSE;
    v_has_foreign_recent_write BOOLEAN := FALSE;
BEGIN
    IF v_org_id IS NULL THEN
        RETURN jsonb_build_object(
            'blocked', TRUE, 'has_active_lease', FALSE, 'has_recent_write', FALSE,
            'is_self_leaf_cleanup', FALSE, 'reason', 'Falta identificar la organización para validar la carpeta.'
        );
    END IF;

    -- Active unexpired upload write leases ALWAYS block deletion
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
            'blocked', TRUE, 'has_active_lease', TRUE, 'has_recent_write', TRUE,
            'is_self_leaf_cleanup', FALSE, 'reason', 'Hay una subida en curso en esta carpeta.'
        );
    END IF;

    v_is_self_leaf_cleanup := (
        v_self_invoice_id IS NOT NULL
        AND v_invoice_id IS NOT DISTINCT FROM v_self_invoice_id
        AND v_path IS NOT NULL
        AND public.fn_is_dedicated_leaf_folder_path(v_path, v_invoice_id)
    );

    v_is_self_hierarchy_cleanup := (
        (v_self_invoice_id IS NOT NULL OR COALESCE(p_emptied_in_current_run, FALSE))
        AND v_path IS NOT NULL
        AND NOT public.fn_is_protected_matherram_folder_path(v_path)
        AND (
            v_path LIKE 'MATHERRAM/Facturas/%'
            OR v_path LIKE 'MATHERRAM/Evidencias/%'
            OR v_path LIKE 'MATHERRAM/Tareas/%'
        )
    );

    IF v_is_self_leaf_cleanup OR v_is_self_hierarchy_cleanup THEN
        SELECT (
            EXISTS (
                SELECT 1
                FROM public.drive_folder_write_leases wl
                WHERE wl.organization_id = v_org_id
                  AND wl.released_at IS NOT NULL
                  AND wl.released_at > NOW() - make_interval(secs => v_quiet_sec)
                  AND (v_self_invoice_id IS NULL OR wl.invoice_id IS NULL OR wl.invoice_id IS DISTINCT FROM v_self_invoice_id)
                  AND (v_invoice_id IS NULL OR wl.invoice_id IS NULL OR wl.invoice_id IS DISTINCT FROM v_invoice_id)
                  AND (
                      (v_folder_id IS NOT NULL AND wl.drive_folder_id = v_folder_id)
                      OR (v_path IS NOT NULL AND (wl.folder_path = v_path OR wl.folder_path LIKE (v_path || '/%')))
                  )
            )
            OR EXISTS (
                SELECT 1
                FROM public.drive_files df
                WHERE df.organization_id = v_org_id
                  AND df.created_at > NOW() - make_interval(secs => v_quiet_sec)
                  AND (v_self_invoice_id IS NULL OR df.invoice_id IS NULL OR df.invoice_id IS DISTINCT FROM v_self_invoice_id)
                  AND (v_invoice_id IS NULL OR df.invoice_id IS NULL OR df.invoice_id IS DISTINCT FROM v_invoice_id)
                  AND (
                      (v_folder_id IS NOT NULL AND df.drive_folder_id = v_folder_id)
                      OR (v_path IS NOT NULL AND (df.folder_path = v_path OR df.folder_path LIKE (v_path || '/%')))
                  )
            )
        ) INTO v_has_foreign_recent_write;

        IF v_has_foreign_recent_write THEN
            RETURN jsonb_build_object(
                'blocked', TRUE, 'has_active_lease', FALSE, 'has_recent_write', TRUE,
                'is_self_leaf_cleanup', v_is_self_leaf_cleanup,
                'reason', 'Otro movimiento reciente usó esta carpeta; conservada para revisión.'
            );
        END IF;

        RETURN jsonb_build_object(
            'blocked', FALSE, 'has_active_lease', FALSE, 'has_recent_write', FALSE,
            'is_self_leaf_cleanup', v_is_self_leaf_cleanup, 'reason', NULL
        );
    END IF;

    SELECT EXISTS (
        SELECT 1
        FROM public.drive_folders_cache fc
        WHERE fc.organization_id = v_org_id
          AND fc.last_write_at > NOW() - make_interval(secs => v_quiet_sec)
          AND (
              (v_folder_id IS NOT NULL AND fc.drive_folder_id = v_folder_id)
              OR (v_path IS NOT NULL AND (fc.folder_path = v_path OR fc.folder_path LIKE (v_path || '/%')))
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
              OR (v_path IS NOT NULL AND (wl.folder_path = v_path OR wl.folder_path LIKE (v_path || '/%')))
          )
    ) INTO v_has_recent_write;

    IF v_has_recent_write THEN
        RETURN jsonb_build_object(
            'blocked', TRUE, 'has_active_lease', FALSE, 'has_recent_write', TRUE,
            'is_self_leaf_cleanup', FALSE, 'reason', 'Tuvo cambios recientes; conservada para revisión.'
        );
    END IF;

    RETURN jsonb_build_object(
        'blocked', FALSE, 'has_active_lease', FALSE, 'has_recent_write', FALSE,
        'is_self_leaf_cleanup', FALSE, 'reason', NULL
    );
END;
$$;

DROP FUNCTION IF EXISTS public.fn_reverify_drive_folder_before_delete(TEXT, TEXT, TEXT, UUID, TEXT, INT, TEXT);

CREATE OR REPLACE FUNCTION public.fn_reverify_drive_folder_before_delete(
    p_org_id TEXT,
    p_queue_id TEXT,
    p_drive_folder_id TEXT,
    p_actor_uid UUID DEFAULT NULL,
    p_mode TEXT DEFAULT 'AUTO',
    p_quiet_window_seconds INT DEFAULT 120,
    p_self_cleanup_invoice_id TEXT DEFAULT NULL,
    p_emptied_in_current_run BOOLEAN DEFAULT FALSE
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_item public.drive_folder_deletion_queue%ROWTYPE;
    v_cache public.drive_folders_cache%ROWTYPE;
    v_clean_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_clean_folder_id TEXT := NULLIF(TRIM(COALESCE(p_drive_folder_id, '')), '');
    v_mode TEXT := CASE WHEN UPPER(TRIM(COALESCE(p_mode, 'AUTO'))) = 'ADMIN_CONFIRMED' THEN 'ADMIN_CONFIRMED' ELSE 'AUTO' END;
    v_has_pending_files BOOLEAN := FALSE;
    v_write_check JSONB;
    v_has_cache_row BOOLEAN := FALSE;
    v_is_dedicated_leaf BOOLEAN := FALSE;
    v_is_known_hierarchy_path BOOLEAN := FALSE;
    v_can_auto_parent BOOLEAN := FALSE;
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_reverify_drive_folder_before_delete solo puede invocarse desde el servidor (service_role).';
    END IF;
    IF v_clean_org_id IS NULL OR v_clean_folder_id IS NULL THEN
        RAISE EXCEPTION 'Se requieren p_org_id y p_drive_folder_id.';
    END IF;

    IF p_actor_uid IS NOT NULL THEN
        SELECT * INTO v_actor
        FROM public.users
        WHERE id = p_actor_uid AND active = TRUE AND status = 'ACTIVE'
          AND ((v_mode = 'ADMIN_CONFIRMED' AND role = 'ADMIN') OR (v_mode = 'AUTO' AND role IN ('ADMIN', 'SUPERVISOR')));
        IF NOT FOUND OR v_actor.organization_id IS DISTINCT FROM v_clean_org_id THEN
            RAISE EXCEPTION 'Acceso denegado para reverificar carpeta en esta organización.';
        END IF;
    END IF;

    SELECT * INTO v_item
    FROM public.drive_folder_deletion_queue
    WHERE id = p_queue_id AND organization_id = v_clean_org_id AND drive_folder_id = v_clean_folder_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RETURN jsonb_build_object('can_delete', FALSE, 'reason', 'Carpeta no encontrada en la cola');
    END IF;

    IF public.fn_is_protected_matherram_folder_path(v_item.folder_path) OR v_item.depth < 2 THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'SKIPPED', last_error = 'Carpeta principal de MATHERRAM protegida', completed_at = NOW(), updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object('can_delete', FALSE, 'reason', 'Carpeta principal protegida');
    END IF;

    IF public.fn_is_drive_folder_referenced_in_db(v_clean_org_id, v_clean_folder_id, v_item.folder_path) THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'SKIPPED', last_error = 'Conservada porque aún tiene documentos vinculados', completed_at = NOW(), updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object('can_delete', FALSE, 'reason', 'Conservada porque aún tiene documentos vinculados');
    END IF;

    SELECT (
        v_item.source_invoice_id IS NOT NULL AND EXISTS (
            SELECT 1 FROM public.drive_deletion_queue dq
            WHERE dq.organization_id = v_clean_org_id
              AND dq.source_invoice_id = v_item.source_invoice_id
              AND dq.status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
        )
    ) INTO v_has_pending_files;

    IF v_has_pending_files THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'FAILED', last_error = 'Aún hay archivos pendientes por eliminar para esta factura',
            next_retry_at = NOW() + INTERVAL '15 seconds', updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object('can_delete', FALSE, 'defer', TRUE, 'reason', 'Archivos pendientes por eliminar');
    END IF;

    SELECT * INTO v_cache
    FROM public.drive_folders_cache fc
    WHERE fc.organization_id = v_clean_org_id AND fc.drive_folder_id = v_clean_folder_id
    FOR UPDATE;
    v_has_cache_row := FOUND;

    v_write_check := public.fn_has_active_or_recent_folder_write(
        v_clean_org_id, v_clean_folder_id, v_item.folder_path,
        v_item.source_invoice_id, p_quiet_window_seconds, p_self_cleanup_invoice_id,
        COALESCE(p_emptied_in_current_run, FALSE)
    );
    IF COALESCE((v_write_check->>'blocked')::boolean, TRUE) THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'MANUAL_REVIEW', manual_review_required = TRUE,
            review_reason = COALESCE(v_write_check->>'reason', 'Tuvo cambios recientes; conservada para revisión'),
            last_error = COALESCE(v_write_check->>'reason', 'Tuvo cambios recientes; conservada para revisión'),
            completed_at = NULL, updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object('can_delete', FALSE, 'manual_review', TRUE, 'reason', COALESCE(v_write_check->>'reason', 'Tuvo cambios recientes; conservada para revisión'));
    END IF;

    v_is_dedicated_leaf := public.fn_is_dedicated_leaf_folder_path(v_item.folder_path, v_item.source_invoice_id);
    v_is_known_hierarchy_path := (
        COALESCE(v_item.folder_path, '') LIKE 'MATHERRAM/Facturas/%'
        OR COALESCE(v_item.folder_path, '') LIKE 'MATHERRAM/Evidencias/%'
        OR COALESCE(v_item.folder_path, '') LIKE 'MATHERRAM/Tareas/%'
    );
    v_can_auto_parent := (
        NOT v_is_dedicated_leaf
        AND (p_self_cleanup_invoice_id IS NOT NULL OR COALESCE(p_emptied_in_current_run, FALSE))
        AND (v_has_cache_row OR v_is_known_hierarchy_path)
    );

    IF v_mode = 'AUTO' AND (NOT v_is_dedicated_leaf OR (NOT v_has_cache_row AND NOT v_is_known_hierarchy_path)) THEN
        IF NOT v_is_dedicated_leaf THEN
            IF v_can_auto_parent AND v_has_cache_row THEN
                UPDATE public.drive_folders_cache
                SET deletion_locked_at = NOW(), deletion_lock_owner = p_queue_id, updated_at = NOW()
                WHERE folder_path = v_cache.folder_path AND organization_id = v_clean_org_id;

                UPDATE public.drive_folder_deletion_queue
                SET write_epoch_snapshot = COALESCE(v_cache.write_epoch, 1), updated_at = NOW()
                WHERE id = v_item.id AND organization_id = v_clean_org_id;
            END IF;

            RETURN jsonb_build_object(
                'can_delete', FALSE,
                'inspect_only', TRUE,
                'can_auto_delete_if_empty', v_can_auto_parent,
                'manual_review', FALSE,
                'has_cache_lock', v_has_cache_row,
                'is_self_leaf_cleanup', FALSE,
                'write_epoch', CASE WHEN v_has_cache_row THEN COALESCE(v_cache.write_epoch, 1) ELSE NULL END,
                'reason', 'Carpeta compartida entre facturas; se verificará si sigue ocupada en Drive'
            );
        END IF;

        UPDATE public.drive_folder_deletion_queue
        SET status = 'MANUAL_REVIEW', manual_review_required = TRUE,
            review_reason = 'No se pudo comprobar que esta carpeta pertenece a MATHERRAM',
            last_error = 'No se pudo comprobar la pertenencia de la carpeta',
            completed_at = NULL, updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object('can_delete', FALSE, 'manual_review', TRUE, 'reason', 'No se pudo comprobar que esta carpeta pertenece a MATHERRAM');
    END IF;

    IF v_has_cache_row THEN
        UPDATE public.drive_folders_cache
        SET deletion_locked_at = NOW(), deletion_lock_owner = p_queue_id, updated_at = NOW()
        WHERE folder_path = v_cache.folder_path AND organization_id = v_clean_org_id;

        UPDATE public.drive_folder_deletion_queue
        SET write_epoch_snapshot = COALESCE(v_cache.write_epoch, 1), updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
    END IF;

    RETURN jsonb_build_object(
        'can_delete', TRUE,
        'has_cache_lock', v_has_cache_row,
        'is_self_leaf_cleanup', COALESCE((v_write_check->>'is_self_leaf_cleanup')::boolean, FALSE),
        'write_epoch', CASE WHEN v_has_cache_row THEN COALESCE(v_cache.write_epoch, 1) ELSE NULL END
    );
END;
$$;

DROP FUNCTION IF EXISTS public.fn_confirm_drive_folder_lock_for_delete(TEXT, TEXT, TEXT, BIGINT, UUID, TEXT, INT, TEXT);

CREATE OR REPLACE FUNCTION public.fn_confirm_drive_folder_lock_for_delete(
    p_org_id TEXT,
    p_queue_id TEXT,
    p_drive_folder_id TEXT,
    p_expected_write_epoch BIGINT DEFAULT NULL,
    p_actor_uid UUID DEFAULT NULL,
    p_mode TEXT DEFAULT 'AUTO',
    p_quiet_window_seconds INT DEFAULT 120,
    p_self_cleanup_invoice_id TEXT DEFAULT NULL,
    p_emptied_in_current_run BOOLEAN DEFAULT FALSE
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_clean_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_clean_folder_id TEXT := NULLIF(TRIM(COALESCE(p_drive_folder_id, '')), '');
    v_mode TEXT := CASE WHEN UPPER(TRIM(COALESCE(p_mode, 'AUTO'))) = 'ADMIN_CONFIRMED' THEN 'ADMIN_CONFIRMED' ELSE 'AUTO' END;
    v_item public.drive_folder_deletion_queue%ROWTYPE;
    v_cache public.drive_folders_cache%ROWTYPE;
    v_write_check JSONB;
    v_epoch_broken BOOLEAN := FALSE;
    v_is_dedicated_leaf BOOLEAN := FALSE;
    v_is_known_hierarchy_path BOOLEAN := FALSE;
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_confirm_drive_folder_lock_for_delete solo puede invocarse desde el servidor (service_role).';
    END IF;

    IF v_clean_org_id IS NULL OR v_clean_folder_id IS NULL THEN
        RETURN jsonb_build_object('can_delete', FALSE, 'manual_review', TRUE, 'reason', 'Datos incompletos para confirmar el borrado');
    END IF;

    SELECT * INTO v_item
    FROM public.drive_folder_deletion_queue
    WHERE id = p_queue_id AND organization_id = v_clean_org_id AND drive_folder_id = v_clean_folder_id
    FOR UPDATE;
    IF NOT FOUND OR v_item.status <> 'IN_PROGRESS' THEN
        RETURN jsonb_build_object('can_delete', FALSE, 'manual_review', TRUE, 'reason', 'La carpeta perdió su turno exclusivo de limpieza');
    END IF;

    v_is_dedicated_leaf := public.fn_is_dedicated_leaf_folder_path(v_item.folder_path, v_item.source_invoice_id);
    v_is_known_hierarchy_path := (
        COALESCE(v_item.folder_path, '') LIKE 'MATHERRAM/Facturas/%'
        OR COALESCE(v_item.folder_path, '') LIKE 'MATHERRAM/Evidencias/%'
        OR COALESCE(v_item.folder_path, '') LIKE 'MATHERRAM/Tareas/%'
    );

    IF v_mode = 'AUTO'
       AND NOT v_is_dedicated_leaf
       AND NULLIF(TRIM(COALESCE(p_self_cleanup_invoice_id, '')), '') IS NULL
       AND NOT COALESCE(p_emptied_in_current_run, FALSE) THEN
        RETURN jsonb_build_object('can_delete', FALSE, 'manual_review', TRUE, 'reason', 'Carpeta compartida entre facturas; requiere confirmación del administrador');
    END IF;

    IF public.fn_is_protected_matherram_folder_path(v_item.folder_path)
       OR public.fn_is_drive_folder_referenced_in_db(v_clean_org_id, v_clean_folder_id, v_item.folder_path) THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'SKIPPED', last_error = 'Carpeta protegida o aún con documentos vinculados', completed_at = NOW(), updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object('can_delete', FALSE, 'manual_review', FALSE, 'reason', 'Carpeta protegida o con documentos vinculados');
    END IF;

    SELECT * INTO v_cache
    FROM public.drive_folders_cache fc
    WHERE fc.organization_id = v_clean_org_id AND fc.drive_folder_id = v_clean_folder_id
    FOR UPDATE;

    IF FOUND THEN
        v_epoch_broken := (v_cache.deletion_lock_owner IS DISTINCT FROM p_queue_id)
            OR (v_cache.deletion_locked_at IS NULL)
            OR (p_expected_write_epoch IS NOT NULL AND v_cache.write_epoch IS DISTINCT FROM p_expected_write_epoch);
    ELSIF v_mode = 'AUTO' AND NOT v_is_known_hierarchy_path THEN
        v_epoch_broken := TRUE;
    END IF;

    v_write_check := public.fn_has_active_or_recent_folder_write(
        v_clean_org_id, v_clean_folder_id, v_item.folder_path,
        v_item.source_invoice_id, p_quiet_window_seconds, p_self_cleanup_invoice_id,
        COALESCE(p_emptied_in_current_run, FALSE)
    );

    IF v_epoch_broken OR COALESCE((v_write_check->>'blocked')::boolean, TRUE) THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'MANUAL_REVIEW', manual_review_required = TRUE,
            review_reason = COALESCE(v_write_check->>'reason', 'Otro usuario modificó la carpeta justo antes de borrarla; se conserva para revisión'),
            last_error = 'Cambio concurrente detectado antes de eliminar',
            completed_at = NULL, updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;

        UPDATE public.drive_folders_cache
        SET deletion_locked_at = NULL, deletion_lock_owner = NULL, updated_at = NOW()
        WHERE organization_id = v_clean_org_id AND deletion_lock_owner = p_queue_id;

        RETURN jsonb_build_object(
            'can_delete', FALSE, 'manual_review', TRUE,
            'reason', COALESCE(v_write_check->>'reason', 'Otro usuario modificó la carpeta justo antes de borrarla; se conserva para revisión')
        );
    END IF;

    RETURN jsonb_build_object('can_delete', TRUE, 'manual_review', FALSE);
END;
$$;

-- ============================================================================
-- 7. EXPLICIT GRANTS, REVOKE SWEEP & SCHEMA RELOAD
-- ============================================================================

REVOKE ALL ON FUNCTION public.fn_text_strip_accents(TEXT) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.fn_parse_number_or_fraction(TEXT) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.fn_levenshtein_similarity(TEXT, TEXT) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.fn_jaro_winkler_similarity(TEXT, TEXT) FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION public.fn_extract_product_specs_sql(TEXT, JSONB) FROM PUBLIC, anon, authenticated;

GRANT EXECUTE ON FUNCTION public.fn_get_backend_capabilities() TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_report_device_sync_status(TEXT, INT, INT, JSONB, TEXT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_list_blocking_device_heartbeats(TEXT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_admin_resolve_unrecoverable_device(TEXT, TEXT, TEXT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_record_reception_movement_v2(
    TEXT, TEXT, TEXT, BIGINT, BIGINT, BIGINT, JSONB, JSONB, TEXT, TEXT, BOOLEAN, BOOLEAN, BIGINT, BIGINT, TEXT, JSONB
) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_attach_reception_evidence_photo(TEXT, TEXT, TEXT, TEXT, TEXT, BIGINT, TEXT, TEXT, TEXT, BIGINT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_approve_correction_v2(TEXT, BOOLEAN, TEXT, TEXT, JSONB, JSONB, TEXT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_close_reception(TEXT, TEXT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_evaluate_product_compatibility_sql(TEXT, TEXT, TEXT, JSONB) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_update_invoice_item_association(TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, TEXT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_create_invoice_with_items(JSONB, JSONB, JSONB, TEXT, TEXT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_approve_pending_invoice(TEXT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_upsert_products_batch_v2(
    JSONB, TEXT, TEXT, TEXT, BIGINT, BIGINT, BIGINT, BIGINT, BIGINT, BIGINT, TEXT, TEXT, TEXT, INT, INT, BOOLEAN, TEXT
) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_get_import_session_status(TEXT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_admin_prune_ephemeral_tables(INT, TEXT, UUID) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_has_active_or_recent_folder_write(TEXT, TEXT, TEXT, TEXT, INT, TEXT, BOOLEAN) TO service_role;
GRANT EXECUTE ON FUNCTION public.fn_reverify_drive_folder_before_delete(TEXT, TEXT, TEXT, UUID, TEXT, INT, TEXT, BOOLEAN) TO service_role;
GRANT EXECUTE ON FUNCTION public.fn_confirm_drive_folder_lock_for_delete(TEXT, TEXT, TEXT, BIGINT, UUID, TEXT, INT, TEXT, BOOLEAN) TO service_role;

DO $$
DECLARE
    v_fn RECORD;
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
END $$;

REVOKE ALL ON FUNCTION public.fn_recompute_invoice_totals(TEXT) FROM authenticated;
REVOKE ALL ON FUNCTION public.fn_guard_users_protected_columns() FROM authenticated;
REVOKE ALL ON FUNCTION public.fn_enforce_last_active_admin_guard() FROM authenticated;

NOTIFY pgrst, 'reload schema';
