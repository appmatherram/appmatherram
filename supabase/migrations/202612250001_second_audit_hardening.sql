-- =============================================================================
-- MATHERRAM Migration 0020 (202612250001):
-- Second Independent Audit Hardening:
--  1. Transactional definitive shortage finalization (fn_finalize_item_shortage)
--     + auto-resolve SUPPLIER_VARIANCE incident when subsequent count reaches EXACT
--  2. Strict evidence & drive_files validation (no NULL conversion, safe reuse rows,
--     scoped ON CONFLICT preventing historical movement/invoice hijacking)
--  3. Canonical 6-state product association enforcement + active product check +
--     server-canonical product fields + blocking INCOMPATIBLE/unresolved promotion
--  4. Complete payload_sha256 idempotency on movement, invoice creation, document attach,
--     correction approval, shortage finalization + safe operation_ids pruning
--  5. Backend capability negotiation (fn_get_backend_capabilities) & multi-device
--     sync heartbeats (device_sync_heartbeats, fn_report_device_sync_status, close guard)
--  6. Server-side canonical SHA-256 & import_session_id consistency + persisted_products
--     return in fn_upsert_products_batch_v2 (13-arg single overload)
--  7. Dual PDF+XML SHA-256 duplicate check + advisory lock in fn_attach_invoice_document
--  8. Safe bottom-up Drive empty parent folder cleanup after child deletion
-- Forward-only migration. Never alters 202612190001..202612240001 or public.products data.
-- =============================================================================

-- ============================================================================
-- 1. CANONICAL PRODUCT ASSOCIATION STATES & DEVICE SYNC HEARTBEATS SCHEMA
-- ============================================================================

UPDATE public.invoice_items
SET association_status = CASE
    WHEN excluded_non_inventory = TRUE THEN 'NON_INVENTORY'
    WHEN UPPER(TRIM(COALESCE(association_status, ''))) IN ('MANUALLY_ASSOCIATED', 'MANUAL_OVERRIDE', 'INCOMPATIBLE_OVERRIDDEN') THEN 'MANUAL_MATCHED'
    WHEN UPPER(TRIM(COALESCE(association_status, ''))) = 'INCOMPATIBLE_BLOCKED' THEN 'INCOMPATIBLE'
    WHEN UPPER(TRIM(COALESCE(association_status, ''))) IN ('PENDING', 'AUTO_MATCHED', 'MANUAL_MATCHED', 'DOUBTFUL_MATCH', 'INCOMPATIBLE', 'NON_INVENTORY')
        THEN UPPER(TRIM(association_status))
    ELSE 'PENDING'
END
WHERE association_status IS DISTINCT FROM CASE
    WHEN excluded_non_inventory = TRUE THEN 'NON_INVENTORY'
    WHEN UPPER(TRIM(COALESCE(association_status, ''))) IN ('MANUALLY_ASSOCIATED', 'MANUAL_OVERRIDE', 'INCOMPATIBLE_OVERRIDDEN') THEN 'MANUAL_MATCHED'
    WHEN UPPER(TRIM(COALESCE(association_status, ''))) = 'INCOMPATIBLE_BLOCKED' THEN 'INCOMPATIBLE'
    WHEN UPPER(TRIM(COALESCE(association_status, ''))) IN ('PENDING', 'AUTO_MATCHED', 'MANUAL_MATCHED', 'DOUBTFUL_MATCH', 'INCOMPATIBLE', 'NON_INVENTORY')
        THEN UPPER(TRIM(association_status))
    ELSE 'PENDING'
END;

ALTER TABLE public.invoice_items
    DROP CONSTRAINT IF EXISTS chk_invoice_items_association_status;

ALTER TABLE public.invoice_items
    ADD CONSTRAINT chk_invoice_items_association_status
    CHECK (association_status IN ('PENDING', 'AUTO_MATCHED', 'MANUAL_MATCHED', 'DOUBTFUL_MATCH', 'INCOMPATIBLE', 'NON_INVENTORY'));

ALTER TABLE public.catalog_batch_idempotency
    ADD COLUMN IF NOT EXISTS server_content_sha256 TEXT;

CREATE TABLE IF NOT EXISTS public.device_sync_heartbeats (
    id TEXT PRIMARY KEY,
    organization_id TEXT NOT NULL REFERENCES public.organizations(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    user_name TEXT NOT NULL DEFAULT '',
    session_id TEXT NOT NULL,
    pending_ops_count INT NOT NULL DEFAULT 0,
    conflict_ops_count INT NOT NULL DEFAULT 0,
    pending_invoice_ids JSONB NOT NULL DEFAULT '[]'::jsonb,
    last_error TEXT,
    last_heartbeat_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (organization_id, session_id)
);

CREATE INDEX IF NOT EXISTS idx_device_sync_heartbeats_org_time
    ON public.device_sync_heartbeats (organization_id, last_heartbeat_at DESC);

ALTER TABLE public.device_sync_heartbeats ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON public.device_sync_heartbeats FROM PUBLIC, anon, authenticated;
GRANT SELECT ON public.device_sync_heartbeats TO authenticated;
GRANT ALL PRIVILEGES ON public.device_sync_heartbeats TO service_role;

DROP POLICY IF EXISTS p_dsh_select ON public.device_sync_heartbeats;
CREATE POLICY p_dsh_select ON public.device_sync_heartbeats FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_dsh_block_insert ON public.device_sync_heartbeats;
CREATE POLICY p_dsh_block_insert ON public.device_sync_heartbeats FOR INSERT WITH CHECK (FALSE);

DROP POLICY IF EXISTS p_dsh_block_update ON public.device_sync_heartbeats;
CREATE POLICY p_dsh_block_update ON public.device_sync_heartbeats FOR UPDATE USING (FALSE) WITH CHECK (FALSE);

DROP POLICY IF EXISTS p_dsh_block_delete ON public.device_sync_heartbeats;
CREATE POLICY p_dsh_block_delete ON public.device_sync_heartbeats FOR DELETE USING (FALSE);

-- ============================================================================
-- 2. BACKEND CAPABILITY NEGOTIATION & MULTI-DEVICE SYNC HEARTBEAT RPCS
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
        'schema_version', '202612250001',
        'organization_id', v_actor.organization_id,
        'supports_definitive_shortage', TRUE,
        'supports_backend_capabilities', TRUE,
        'supports_dual_sha_duplicate_check', TRUE,
        'supports_device_sync_heartbeats', TRUE,
        'supports_full_idempotency', TRUE,
        'supports_canonical_associations', TRUE,
        'supports_catalog_delta_keyset', TRUE,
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
    v_clean_session TEXT := NULLIF(TRIM(COALESCE(p_session_id, '')), '');
    v_inv_ids JSONB := CASE
        WHEN jsonb_typeof(COALESCE(p_pending_invoice_ids, '[]'::jsonb)) = 'array'
            THEN COALESCE(p_pending_invoice_ids, '[]'::jsonb)
        ELSE '[]'::jsonb
    END;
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

    INSERT INTO public.device_sync_heartbeats (
        id, organization_id, user_id, user_name, session_id,
        pending_ops_count, conflict_ops_count, pending_invoice_ids,
        last_error, last_heartbeat_at, updated_at
    ) VALUES (
        v_actor.organization_id || '__' || LEFT(v_clean_session, 120),
        v_actor.organization_id,
        v_actor.id,
        v_actor.display_name,
        LEFT(v_clean_session, 120),
        GREATEST(0, COALESCE(p_pending_ops_count, 0)),
        GREATEST(0, COALESCE(p_conflict_ops_count, 0)),
        v_inv_ids,
        NULLIF(LEFT(TRIM(COALESCE(p_last_error, '')), 300), ''),
        NOW(),
        NOW()
    )
    ON CONFLICT (organization_id, session_id) DO UPDATE SET
        user_id = v_actor.id,
        user_name = v_actor.display_name,
        pending_ops_count = EXCLUDED.pending_ops_count,
        conflict_ops_count = EXCLUDED.conflict_ops_count,
        pending_invoice_ids = EXCLUDED.pending_invoice_ids,
        last_error = EXCLUDED.last_error,
        last_heartbeat_at = NOW(),
        updated_at = NOW()
    RETURNING * INTO v_row;

    RETURN to_jsonb(v_row);
END;
$$;

-- ============================================================================
-- 3. HARDENED MOVEMENT, DEFINITIVE SHORTAGE, EVIDENCE, CORRECTION & CLOSURE RPCS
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

    -- Complete canonical payload hash across ALL parameters for strict idempotency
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

    -- Validate all evidence photos strictly (NO silent NULL conversion of drive_file_id)
    FOR v_ev IN SELECT * FROM jsonb_array_elements(COALESCE(p_evidence_photos_payload, '[]'::jsonb))
    LOOP
        v_ev_photo_id := NULLIF(TRIM(COALESCE(v_ev->>'photoId', v_ev->>'photo_id', '')), '');
        v_ev_storage := NULLIF(TRIM(COALESCE(v_ev->>'storagePath', v_ev->>'storage_path', '')), '');
        v_ev_reused := NULLIF(TRIM(COALESCE(v_ev->>'reusedFromPhotoId', v_ev->>'reused_from_photo_id', '')), '');
        v_ev_drive_row_id := NULLIF(TRIM(COALESCE(v_ev->>'driveFileRowId', v_ev->>'drive_file_id', '')), '');
        IF v_ev_photo_id IS NULL OR v_ev_storage IS NULL THEN
            RAISE EXCEPTION 'Cada fotografía de evidencia requiere identificador y ruta válida en Drive.';
        END IF;
        IF v_ev_drive_row_id IS NULL AND v_ev_storage LIKE 'drive://%' THEN
            v_ev_drive_row_id := NULLIF(substring(v_ev_storage FROM '^drive://([^/]+)'), '');
        END IF;

        IF v_ev_reused IS NOT NULL THEN
            SELECT * INTO v_reused_row
            FROM public.evidence_photos ep
            WHERE (ep.photo_id = v_ev_reused OR ep.id = v_ev_reused)
              AND ep.organization_id = v_actor.organization_id
              AND ep.status = 'CONFIRMED'
              AND NULLIF(TRIM(COALESCE(ep.storage_path, '')), '') IS NOT NULL
              AND (ep.invoice_id = p_invoice_id OR ep.employee_uid = v_actor.id)
            LIMIT 1;
            IF NOT FOUND THEN
                RAISE EXCEPTION 'La fotografía reutilizada (%) no pertenece a esta recepción ni organización.', v_ev_reused;
            END IF;
            v_ev_drive_row_id := COALESCE(v_reused_row.drive_file_id, v_ev_drive_row_id);
        END IF;

        IF v_ev_drive_row_id IS NULL THEN
            RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: La fotografía % requiere archivo real registrado en Google Drive.', v_ev_photo_id;
        END IF;

        SELECT * INTO v_drive_row
        FROM public.drive_files df
        WHERE df.id = v_ev_drive_row_id
          AND df.organization_id = v_actor.organization_id
          AND NULLIF(TRIM(COALESCE(df.drive_file_id, '')), '') IS NOT NULL
          AND df.category IN ('EVIDENCIA_FOTO', 'TAREA_EVIDENCIA');
        IF NOT FOUND THEN
            RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: El archivo de evidencia (%) no existe o pertenece a otra organización.', v_ev_drive_row_id;
        END IF;

        v_valid_photo_ids := array_append(v_valid_photo_ids, v_ev_photo_id);
    END LOOP;

    -- Validate warehouse allocations & evidence linkage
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
                ) THEN
                    RAISE EXCEPTION 'La evidencia (%) referenciada en bodega % no existe o no está confirmada en Drive.', v_alloc_photo_id, v_alloc_wh;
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

    -- Persist evidence rows without mutating/hijacking historical rows or source reused rows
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

CREATE OR REPLACE FUNCTION public.fn_finalize_item_shortage(
    p_operation_id TEXT,
    p_invoice_id TEXT,
    p_item_id TEXT,
    p_reason TEXT,
    p_session_id TEXT DEFAULT NULL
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
    v_clean_op_id TEXT := NULLIF(TRIM(COALESCE(p_operation_id, '')), '');
    v_clean_reason TEXT := TRIM(COALESCE(p_reason, ''));
    v_clean_session TEXT := NULLIF(TRIM(COALESCE(p_session_id, '')), '');
    v_now_ms BIGINT := (EXTRACT(EPOCH FROM NOW()) * 1000)::BIGINT;
    v_payload_sha TEXT;
    v_existing_op public.operation_ids%ROWTYPE;
    v_mov_id TEXT := 'mov_' || replace(gen_random_uuid()::text, '-', '');
    v_received BIGINT;
    v_diff BIGINT;
    v_existing_inc_id TEXT;
    v_distinct_items INT := 1;
    v_result JSONB;
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;
    IF v_clean_op_id IS NULL THEN
        RAISE EXCEPTION 'Se requiere operation_id único para finalizar el faltante.';
    END IF;
    IF LENGTH(v_clean_reason) < 4 THEN
        RAISE EXCEPTION 'Indica el motivo del faltante definitivo (mínimo 4 caracteres).';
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
                    'reason', v_clean_reason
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
           OR v_existing_op.op_type IS DISTINCT FROM 'FINALIZE_SHORTAGE'
           OR v_existing_op.actor_uid IS DISTINCT FROM v_actor.id
           OR v_existing_op.invoice_id IS DISTINCT FROM p_invoice_id
           OR (v_existing_op.item_id IS NOT NULL AND v_existing_op.item_id IS DISTINCT FROM p_item_id)
           OR (v_existing_op.payload_sha256 IS NOT NULL AND v_existing_op.payload_sha256 IS DISTINCT FROM v_payload_sha) THEN
            RAISE EXCEPTION 'IDEMPOTENCY_CONFLICT: El operation_id % ya fue utilizado con otros parámetros.', v_clean_op_id;
        END IF;
        RETURN v_existing_op.result_json || jsonb_build_object('idempotent_replay', TRUE);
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
        END IF;
    END IF;

    v_received := COALESCE(v_item.received_quantity, 0);
    v_diff := v_received - v_item.expected_quantity;

    IF v_item.status = 'EXACT' OR v_received >= v_item.expected_quantity THEN
        RAISE EXCEPTION 'Esta partida ya alcanzó o superó la cantidad esperada (% de %).', v_received, v_item.expected_quantity;
    END IF;
    IF v_received = 0 AND COALESCE(v_item.movement_count, 0) = 0 THEN
        RAISE EXCEPTION 'Si no llegó ninguna pieza, registra el conteo confirmando cero piezas.';
    END IF;
    IF v_item.status = 'DISCREPANCY' AND COALESCE(v_item.difference, 0) < 0 THEN
        RAISE EXCEPTION 'El faltante definitivo de esta partida ya fue confirmado previamente.';
    END IF;

    -- Record zero-piece immutable confirmation movement (never invents quantities or mutates prior counts)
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
        v_item.expected_quantity, 0, 0, 0,
        '[]'::jsonb, '[]'::jsonb, '[]'::jsonb, NULL,
        v_actor.id, v_actor.display_name, v_now_ms, v_now_ms,
        'DEFINITIVE_SHORTAGE_CONFIRMATION', LEFT(v_clean_reason, 1000), 'CONFIRMED', v_actor.organization_id
    );

    UPDATE public.invoice_items
    SET status = 'DISCREPANCY',
        difference = v_diff,
        observations = LEFT(v_clean_reason, 1000),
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
        1, v_distinct_items, 0, 0, 0, v_actor.organization_id
    )
    ON CONFLICT (invoice_id, user_id) DO UPDATE SET
        status = CASE WHEN public.reception_participants.status = 'FINISHED' THEN 'REACTIVATED' ELSE public.reception_participants.status END,
        distinct_items_count = v_distinct_items,
        updated_at = NOW();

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
            'SHORTAGE', 'SUPPLIER_VARIANCE', 'OPEN', v_item.expected_quantity, v_received,
            LEFT(v_clean_reason, 1000), v_actor.id, v_actor.display_name, v_actor.organization_id
        );
    ELSE
        UPDATE public.incidents
        SET incident_type = 'SHORTAGE',
            reported_quantity = v_received,
            movement_id = v_mov_id,
            reason = LEFT(v_clean_reason, 1000),
            updated_at = NOW()
        WHERE id = v_existing_inc_id;
    END IF;

    PERFORM public.fn_recompute_invoice_totals(p_invoice_id);

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, metadata, summary, organization_id, created_at
    ) VALUES (
        'aud_' || replace(gen_random_uuid()::text, '-', ''),
        'DEFINITIVE_SHORTAGE_CONFIRMED',
        v_actor.id, v_actor.display_name, v_actor.role, 'invoice_items', p_item_id,
        LEFT(v_clean_reason, 300),
        jsonb_build_object(
            'invoice_id', p_invoice_id,
            'item_id', p_item_id,
            'movement_id', v_mov_id,
            'operation_id', v_clean_op_id,
            'expected_quantity', v_item.expected_quantity,
            'received_quantity', v_received,
            'missing_quantity', ABS(v_diff)
        ),
        'Confirmó faltante definitivo para ' || v_item.product_code || ': ' || v_received || '/' || v_item.expected_quantity || ' pzas (' || ABS(v_diff) || ' faltantes).',
        v_actor.organization_id, NOW()
    );

    v_result := jsonb_build_object(
        'movement_id', v_mov_id,
        'operation_id', v_clean_op_id,
        'invoice_id', p_invoice_id,
        'item_id', p_item_id,
        'item_status', 'DISCREPANCY',
        'received_quantity', v_received,
        'expected_quantity', v_item.expected_quantity,
        'difference', v_diff,
        'idempotent_replay', FALSE
    );

    INSERT INTO public.operation_ids (
        operation_id, op_type, actor_uid, invoice_id, organization_id, item_id, payload_sha256, result_json
    ) VALUES (
        v_clean_op_id, 'FINALIZE_SHORTAGE', v_actor.id, p_invoice_id, v_actor.organization_id, p_item_id, v_payload_sha, v_result
    );

    RETURN v_result;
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
      AND df.category IN ('EVIDENCIA_FOTO', 'TAREA_EVIDENCIA');
    IF NOT FOUND THEN
        RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: El archivo de evidencia (%) no existe o pertenece a otra organización.', v_drive_row_id;
    END IF;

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
        v_clean_storage, v_drive_row_id,
        NULLIF(LOWER(TRIM(COALESCE(p_sha256_hash, ''))), ''),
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

DROP FUNCTION IF EXISTS public.fn_approve_correction_v2(TEXT, BOOLEAN, TEXT, TEXT, JSONB, JSONB);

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
            IF v_ev_drive_row_id IS NULL AND COALESCE(v_ev_storage, '') LIKE 'drive://%' THEN
                v_ev_drive_row_id := NULLIF(substring(v_ev_storage FROM '^drive://([^/]+)'), '');
            END IF;
            IF v_ev_photo_id IS NULL OR v_ev_storage IS NULL OR v_ev_drive_row_id IS NULL THEN
                RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: Cada fotografía en la corrección requiere identificador, ruta y archivo Drive válido.';
            END IF;
            IF NOT EXISTS (
                SELECT 1 FROM public.drive_files df
                WHERE df.id = v_ev_drive_row_id
                  AND df.organization_id = v_inv.organization_id
                  AND NULLIF(TRIM(COALESCE(df.drive_file_id, '')), '') IS NOT NULL
            ) THEN
                RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: Archivo Drive de corrección (%) no existe en tu organización.', v_ev_drive_row_id;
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
                        LIMIT 1;
                        IF NOT FOUND THEN
                            RAISE EXCEPTION 'La evidencia (%) referenciada en bodega % no existe o no está confirmada en Drive.', v_alloc_photo_id, v_wh;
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
                NULLIF(LOWER(TRIM(COALESCE(v_ev->>'sha256Hash', v_ev->>'sha256_hash', ''))), ''),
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

    -- Block closure while any device reports pending/conflicted offline ops for this invoice
    SELECT COUNT(*), COALESCE(string_agg(DISTINCT dsh.user_name, ', '), '')
    INTO v_pending_devices, v_pending_device_names
    FROM public.device_sync_heartbeats dsh
    WHERE dsh.organization_id = v_actor.organization_id
      AND dsh.last_heartbeat_at > NOW() - INTERVAL '15 minutes'
      AND (dsh.pending_ops_count > 0 OR dsh.conflict_ops_count > 0)
      AND (dsh.pending_invoice_ids ? p_invoice_id);
    IF v_pending_devices > 0 THEN
        RAISE EXCEPTION 'MULTI_DEVICE_SYNC_PENDING: Hay % dispositivo(s) con operaciones offline pendientes o en conflicto para esta recepción (%). Sincroniza antes de cerrar.', v_pending_devices, v_pending_device_names;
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

    -- Require real CONFIRMED evidence_photos linked to real drive_files in this org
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
          )
      );
    IF v_missing_evidence > 0 THEN
        RAISE EXCEPTION 'Hay % asignación(es) de bodega sin evidencia fotográfica confirmada en Drive.', v_missing_evidence;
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
-- 4. DUAL-SHA DUPLICATE CHECK, INVOICE CREATION, ATTACHMENT, & ASSOCIATION RPCS
-- ============================================================================

DROP FUNCTION IF EXISTS public.fn_check_invoice_duplicate(TEXT, TEXT, TEXT, TEXT, TEXT, TEXT);

CREATE OR REPLACE FUNCTION public.fn_check_invoice_duplicate(
    p_file_sha256 TEXT DEFAULT NULL,
    p_fiscal_uuid TEXT DEFAULT NULL,
    p_supplier_rfc TEXT DEFAULT NULL,
    p_serie TEXT DEFAULT NULL,
    p_folio TEXT DEFAULT NULL,
    p_invoice_date TEXT DEFAULT NULL,
    p_xml_sha256 TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_sha TEXT := LOWER(NULLIF(TRIM(COALESCE(p_file_sha256, '')), ''));
    v_xml_sha TEXT := LOWER(NULLIF(TRIM(COALESCE(p_xml_sha256, '')), ''));
    v_uuid TEXT := UPPER(NULLIF(TRIM(COALESCE(p_fiscal_uuid, '')), ''));
    v_rfc TEXT := UPPER(REGEXP_REPLACE(COALESCE(p_supplier_rfc, ''), '[^A-Z0-9&Ñ]', '', 'gi'));
    v_serie TEXT := UPPER(REGEXP_REPLACE(COALESCE(p_serie, ''), '\s+', '', 'g'));
    v_folio TEXT := UPPER(REGEXP_REPLACE(COALESCE(p_folio, ''), '\s+', '', 'g'));
    v_date TEXT := TRIM(COALESCE(p_invoice_date, ''));
    v_match public.invoices%ROWTYPE;
    v_cancelled_match public.invoices%ROWTYPE;
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    IF v_uuid IS NOT NULL THEN
        SELECT * INTO v_match
        FROM public.invoices
        WHERE organization_id = v_actor.organization_id
          AND UPPER(TRIM(COALESCE(fiscal_uuid, ''))) = v_uuid
          AND status <> 'CANCELLED'
        ORDER BY created_at DESC
        LIMIT 1;
        IF FOUND THEN
            RETURN jsonb_build_object(
                'status', 'CONFIRMED_DUPLICATE',
                'match_reason', 'FISCAL_UUID',
                'matched_invoice_id', v_match.id,
                'matched_folio', v_match.folio,
                'matched_supplier', v_match.supplier_name,
                'matched_status', v_match.status,
                'matched_created_at', v_match.created_at
            );
        END IF;
    END IF;

    IF v_sha IS NOT NULL THEN
        SELECT i.* INTO v_match
        FROM public.invoices i
        WHERE i.organization_id = v_actor.organization_id
          AND i.status <> 'CANCELLED'
          AND (
              LOWER(TRIM(COALESCE(i.file_sha256, ''))) = v_sha
              OR LOWER(TRIM(COALESCE(i.xml_sha256, ''))) = v_sha
              OR EXISTS (
                  SELECT 1 FROM public.invoice_documents d
                  WHERE d.invoice_id = i.id
                    AND d.organization_id = v_actor.organization_id
                    AND LOWER(TRIM(COALESCE(d.sha256_hash, ''))) = v_sha
              )
          )
        ORDER BY i.created_at DESC
        LIMIT 1;
        IF FOUND THEN
            RETURN jsonb_build_object(
                'status', 'CONFIRMED_DUPLICATE',
                'match_reason', 'FILE_SHA256',
                'matched_invoice_id', v_match.id,
                'matched_folio', v_match.folio,
                'matched_supplier', v_match.supplier_name,
                'matched_status', v_match.status,
                'matched_created_at', v_match.created_at
            );
        END IF;
    END IF;

    IF v_xml_sha IS NOT NULL THEN
        SELECT i.* INTO v_match
        FROM public.invoices i
        WHERE i.organization_id = v_actor.organization_id
          AND i.status <> 'CANCELLED'
          AND (
              LOWER(TRIM(COALESCE(i.file_sha256, ''))) = v_xml_sha
              OR LOWER(TRIM(COALESCE(i.xml_sha256, ''))) = v_xml_sha
              OR EXISTS (
                  SELECT 1 FROM public.invoice_documents d
                  WHERE d.invoice_id = i.id
                    AND d.organization_id = v_actor.organization_id
                    AND LOWER(TRIM(COALESCE(d.sha256_hash, ''))) = v_xml_sha
              )
          )
        ORDER BY i.created_at DESC
        LIMIT 1;
        IF FOUND THEN
            RETURN jsonb_build_object(
                'status', 'CONFIRMED_DUPLICATE',
                'match_reason', 'XML_SHA256',
                'matched_invoice_id', v_match.id,
                'matched_folio', v_match.folio,
                'matched_supplier', v_match.supplier_name,
                'matched_status', v_match.status,
                'matched_created_at', v_match.created_at
            );
        END IF;
    END IF;

    IF v_rfc <> '' AND v_folio <> '' THEN
        SELECT * INTO v_match
        FROM public.invoices
        WHERE organization_id = v_actor.organization_id
          AND status <> 'CANCELLED'
          AND UPPER(REGEXP_REPLACE(COALESCE(supplier_rfc, ''), '[^A-Z0-9&Ñ]', '', 'gi')) = v_rfc
          AND UPPER(REGEXP_REPLACE(COALESCE(folio, ''), '\s+', '', 'g')) = v_folio
          AND (
              v_serie = ''
              OR COALESCE(NULLIF(TRIM(serie), ''), '') = ''
              OR UPPER(REGEXP_REPLACE(COALESCE(serie, ''), '\s+', '', 'g')) = v_serie
          )
          AND (v_date = '' OR TRIM(COALESCE(invoice_date, '')) = v_date OR v_serie <> '')
        ORDER BY created_at DESC
        LIMIT 1;
        IF FOUND THEN
            RETURN jsonb_build_object(
                'status', 'POSSIBLE_DUPLICATE',
                'match_reason', 'RFC_SERIE_FOLIO',
                'matched_invoice_id', v_match.id,
                'matched_folio', v_match.folio,
                'matched_supplier', v_match.supplier_name,
                'matched_status', v_match.status,
                'matched_created_at', v_match.created_at
            );
        END IF;
    END IF;

    IF v_uuid IS NOT NULL OR v_sha IS NOT NULL OR v_xml_sha IS NOT NULL THEN
        SELECT i.* INTO v_cancelled_match
        FROM public.invoices i
        WHERE i.organization_id = v_actor.organization_id
          AND i.status = 'CANCELLED'
          AND (
              (v_uuid IS NOT NULL AND UPPER(TRIM(COALESCE(i.fiscal_uuid, ''))) = v_uuid)
              OR (
                  v_sha IS NOT NULL AND (
                      LOWER(TRIM(COALESCE(i.file_sha256, ''))) = v_sha
                      OR LOWER(TRIM(COALESCE(i.xml_sha256, ''))) = v_sha
                      OR EXISTS (
                          SELECT 1 FROM public.invoice_documents d
                          WHERE d.invoice_id = i.id
                            AND d.organization_id = v_actor.organization_id
                            AND LOWER(TRIM(COALESCE(d.sha256_hash, ''))) = v_sha
                      )
                  )
              )
              OR (
                  v_xml_sha IS NOT NULL AND (
                      LOWER(TRIM(COALESCE(i.file_sha256, ''))) = v_xml_sha
                      OR LOWER(TRIM(COALESCE(i.xml_sha256, ''))) = v_xml_sha
                      OR EXISTS (
                          SELECT 1 FROM public.invoice_documents d
                          WHERE d.invoice_id = i.id
                            AND d.organization_id = v_actor.organization_id
                            AND LOWER(TRIM(COALESCE(d.sha256_hash, ''))) = v_xml_sha
                      )
                  )
              )
          )
        ORDER BY i.created_at DESC
        LIMIT 1;
        IF FOUND THEN
            RETURN jsonb_build_object(
                'status', 'CANCELLED_MATCH',
                'match_reason', 'PREVIOUSLY_CANCELLED',
                'matched_invoice_id', v_cancelled_match.id,
                'matched_folio', v_cancelled_match.folio,
                'matched_supplier', v_cancelled_match.supplier_name,
                'matched_status', v_cancelled_match.status,
                'matched_created_at', v_cancelled_match.created_at
            );
        END IF;
    END IF;

    RETURN jsonb_build_object('status', 'NONE');
END;
$$;

DROP FUNCTION IF EXISTS public.fn_create_invoice_with_items(JSONB, JSONB, JSONB, TEXT);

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

    -- Pass BOTH PDF and XML SHA-256 independently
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
            NULLIF(TRIM(COALESCE(v_item->>'association_justification', v_item->>'associationJustification', '')), ''),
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

DROP FUNCTION IF EXISTS public.fn_attach_invoice_document(TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, BIGINT);

CREATE OR REPLACE FUNCTION public.fn_attach_invoice_document(
    p_invoice_id TEXT,
    p_doc_kind TEXT,
    p_drive_row_id TEXT,
    p_storage_path TEXT,
    p_sha256_hash TEXT,
    p_file_name TEXT,
    p_byte_size BIGINT DEFAULT 0,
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
    v_kind TEXT := UPPER(TRIM(COALESCE(p_doc_kind, 'PDF')));
    v_drive_row_id TEXT := NULLIF(TRIM(COALESCE(p_drive_row_id, '')), '');
    v_clean_path TEXT := NULLIF(TRIM(COALESCE(p_storage_path, '')), '');
    v_clean_sha TEXT := LOWER(NULLIF(TRIM(COALESCE(p_sha256_hash, '')), ''));
    v_clean_op_id TEXT := NULLIF(TRIM(COALESCE(p_operation_id, '')), '');
    v_payload_sha TEXT;
    v_existing_op public.operation_ids%ROWTYPE;
    v_existing_doc public.invoice_documents%ROWTYPE;
    v_other_dup RECORD;
    v_doc_id TEXT := 'idoc_' || replace(gen_random_uuid()::text, '-', '');
    v_res JSONB;
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden vincular documentos de factura.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    v_payload_sha := encode(
        sha256(
            convert_to(
                jsonb_build_object(
                    'invoice_id', COALESCE(p_invoice_id, ''),
                    'doc_kind', v_kind,
                    'drive_row_id', COALESCE(v_drive_row_id, ''),
                    'storage_path', COALESCE(v_clean_path, ''),
                    'sha256_hash', COALESCE(v_clean_sha, ''),
                    'file_name', COALESCE(p_file_name, '')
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
               OR v_existing_op.op_type IS DISTINCT FROM 'ATTACH_INVOICE_DOC'
               OR (v_existing_op.payload_sha256 IS NOT NULL AND v_existing_op.payload_sha256 IS DISTINCT FROM v_payload_sha) THEN
                RAISE EXCEPTION 'IDEMPOTENCY_CONFLICT: El operation_id % ya fue utilizado con otro documento.', v_clean_op_id;
            END IF;
            RETURN v_existing_op.result_json || jsonb_build_object('idempotent_replay', TRUE);
        END IF;
    END IF;

    -- Serialize concurrent SHA-256 duplicate attachments BEFORE querying
    IF v_clean_sha IS NOT NULL THEN
        PERFORM pg_advisory_xact_lock(hashtext(v_actor.organization_id || '|sha|' || v_clean_sha));
    END IF;

    SELECT * INTO v_inv FROM public.invoices WHERE id = p_invoice_id AND organization_id = v_actor.organization_id FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Factura no encontrada.'; END IF;
    IF v_inv.status IN ('CLOSED_CLEAN', 'CLOSED_WITH_INCIDENTS', 'CANCELLED') THEN
        RAISE EXCEPTION 'No se pueden adjuntar documentos a una factura cerrada o cancelada.';
    END IF;

    IF v_kind NOT IN ('PDF', 'XML') THEN
        RAISE EXCEPTION 'Tipo de documento inválido (%).', v_kind;
    END IF;
    IF v_clean_path IS NULL THEN
        RAISE EXCEPTION 'La ruta de almacenamiento del documento es obligatoria.';
    END IF;
    IF v_drive_row_id IS NULL AND v_clean_path LIKE 'drive://%' THEN
        v_drive_row_id := NULLIF(substring(v_clean_path FROM '^drive://([^/]+)'), '');
    END IF;
    IF v_drive_row_id IS NULL OR NOT EXISTS (
        SELECT 1 FROM public.drive_files df
        WHERE df.id = v_drive_row_id
          AND df.organization_id = v_actor.organization_id
          AND NULLIF(TRIM(COALESCE(df.drive_file_id, '')), '') IS NOT NULL
    ) THEN
        RAISE EXCEPTION 'EVIDENCE_DRIVE_FILE_REQUIRED: Archivo en Drive no existe o no pertenece a esta organización.';
    END IF;

    IF v_clean_sha IS NOT NULL THEN
        SELECT * INTO v_existing_doc
        FROM public.invoice_documents
        WHERE invoice_id = v_inv.id
          AND doc_kind = v_kind
          AND LOWER(TRIM(COALESCE(sha256_hash, ''))) = v_clean_sha
        LIMIT 1;
        IF FOUND THEN
            v_res := jsonb_build_object(
                'document_id', v_existing_doc.id,
                'invoice_id', v_inv.id,
                'doc_kind', v_kind,
                'idempotent_replay', TRUE
            );
            IF v_clean_op_id IS NOT NULL THEN
                INSERT INTO public.operation_ids (
                    operation_id, op_type, actor_uid, invoice_id, organization_id, item_id, payload_sha256, result_json
                ) VALUES (
                    v_clean_op_id, 'ATTACH_INVOICE_DOC', v_actor.id, v_inv.id, v_actor.organization_id, NULL, v_payload_sha, v_res
                ) ON CONFLICT (operation_id) DO NOTHING;
            END IF;
            RETURN v_res;
        END IF;

        SELECT i.folio INTO v_other_dup
        FROM public.invoices i
        WHERE i.organization_id = v_actor.organization_id
          AND i.id <> v_inv.id
          AND i.status <> 'CANCELLED'
          AND (
              LOWER(TRIM(COALESCE(i.file_sha256, ''))) = v_clean_sha
              OR LOWER(TRIM(COALESCE(i.xml_sha256, ''))) = v_clean_sha
              OR EXISTS (
                  SELECT 1 FROM public.invoice_documents d
                  WHERE d.invoice_id = i.id
                    AND d.organization_id = v_actor.organization_id
                    AND LOWER(TRIM(COALESCE(d.sha256_hash, ''))) = v_clean_sha
              )
          )
        LIMIT 1;
        IF FOUND THEN
            RAISE EXCEPTION 'DUPLICATE_INVOICE:CONFIRMED_DUPLICATE:%', v_other_dup.folio;
        END IF;
    END IF;

    INSERT INTO public.invoice_documents (
        id, invoice_id, doc_kind, drive_file_id, storage_path, sha256_hash, file_name, byte_size, organization_id
    ) VALUES (
        v_doc_id, v_inv.id, v_kind, v_drive_row_id, v_clean_path,
        COALESCE(v_clean_sha, ''), LEFT(TRIM(COALESCE(p_file_name, 'documento')), 180),
        GREATEST(0, COALESCE(p_byte_size, 0)), v_actor.organization_id
    );

    IF v_kind = 'PDF' THEN
        UPDATE public.invoices
        SET storage_pdf_path = v_clean_path,
            drive_pdf_file_id = v_drive_row_id,
            pdf_file_name = COALESCE(NULLIF(TRIM(p_file_name), ''), pdf_file_name),
            file_sha256 = CASE WHEN NULLIF(TRIM(COALESCE(file_sha256, '')), '') IS NULL THEN COALESCE(v_clean_sha, '') ELSE file_sha256 END,
            source_type = CASE WHEN COALESCE(source_type, '') IN ('XML_CFDI', 'PDF_AND_XML') OR storage_xml_path IS NOT NULL THEN 'PDF_AND_XML' ELSE 'PDF' END,
            updated_at = NOW()
        WHERE id = v_inv.id;
    ELSE
        UPDATE public.invoices
        SET storage_xml_path = v_clean_path,
            drive_xml_file_id = v_drive_row_id,
            xml_file_name = COALESCE(NULLIF(TRIM(p_file_name), ''), xml_file_name),
            xml_sha256 = COALESCE(v_clean_sha, xml_sha256),
            source_type = CASE WHEN COALESCE(source_type, '') IN ('PDF', 'PDF_AND_XML') OR storage_pdf_path IS NOT NULL THEN 'PDF_AND_XML' ELSE 'XML_CFDI' END,
            updated_at = NOW()
        WHERE id = v_inv.id;
    END IF;

    v_res := jsonb_build_object(
        'document_id', v_doc_id,
        'invoice_id', v_inv.id,
        'doc_kind', v_kind,
        'idempotent_replay', FALSE
    );

    IF v_clean_op_id IS NOT NULL THEN
        INSERT INTO public.operation_ids (
            operation_id, op_type, actor_uid, invoice_id, organization_id, item_id, payload_sha256, result_json
        ) VALUES (
            v_clean_op_id, 'ATTACH_INVOICE_DOC', v_actor.id, v_inv.id, v_actor.organization_id, NULL, v_payload_sha, v_res
        );
    END IF;

    RETURN v_res;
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

    IF v_clean_prod_id IS NOT NULL THEN
        SELECT * INTO v_prod
        FROM public.products p
        WHERE p.internal_product_id = v_clean_prod_id
          AND p.organization_id = v_actor.organization_id
          AND p.active = TRUE;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'El producto % no existe o está inactivo en el catálogo de tu organización.', v_clean_prod_id;
        END IF;
    END IF;

    UPDATE public.invoice_items
    SET internal_product_id = CASE WHEN v_clean_status = 'NON_INVENTORY' THEN NULL ELSE v_clean_prod_id END,
        matched_product_name = CASE WHEN v_clean_prod_id IS NOT NULL AND v_clean_status <> 'NON_INVENTORY' THEN v_prod.product_name ELSE NULL END,
        catalog_code1 = CASE WHEN v_clean_prod_id IS NOT NULL AND v_clean_status <> 'NON_INVENTORY' THEN NULLIF(TRIM(COALESCE(v_prod.original_code1, '')), '') ELSE NULL END,
        catalog_code2 = CASE WHEN v_clean_prod_id IS NOT NULL AND v_clean_status <> 'NON_INVENTORY' THEN NULLIF(TRIM(COALESCE(v_prod.original_code2, '')), '') ELSE NULL END,
        association_status = v_clean_status,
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
-- 5. CATALOG BULK IMPORT CONSISTENCY (SERVER SHA-256, SESSION GUARD, PERSISTED ROWS)
-- ============================================================================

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
    p_import_session_id TEXT DEFAULT NULL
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
    v_touched_ids TEXT[] := ARRAY[]::TEXT[];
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
    v_server_sha TEXT := encode(sha256(convert_to(COALESCE(p_batch, '[]'::jsonb)::TEXT, 'UTF8')), 'hex');
    v_prev_idem public.catalog_batch_idempotency%ROWTYPE;
    v_existing_session public.inventory_import_batches%ROWTYPE;
    v_clean_file_name TEXT := NULLIF(TRIM(COALESCE(p_file_name, '')), '');
    v_clean_format TEXT := UPPER(COALESCE(NULLIF(TRIM(COALESCE(p_file_format, '')), ''), 'XLSX'));
    v_persisted_products JSONB := '[]'::jsonb;
    v_cv_id TEXT;
    v_res JSONB;
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Permiso denegado: solo Supervisor o Administrador pueden actualizar el catálogo.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    v_cv_id := CASE WHEN v_actor.organization_id = 'matherram' THEN 'matherram_main' ELSE v_actor.organization_id || '_main' END;
    PERFORM pg_advisory_xact_lock(hashtext('catalog_ver|' || v_actor.organization_id));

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
            RETURN v_prev_idem.result_json || jsonb_build_object('idempotent_replay', TRUE);
        END IF;
    END IF;

    IF v_clean_session_id IS NOT NULL THEN
        SELECT * INTO v_existing_session
        FROM public.inventory_import_batches ib
        WHERE ib.organization_id = v_actor.organization_id
          AND ib.import_session_id = v_clean_session_id
        FOR UPDATE;
        IF FOUND THEN
            IF (v_clean_file_name IS NOT NULL AND v_existing_session.file_name IS DISTINCT FROM v_clean_file_name)
               OR (v_existing_session.file_format IS DISTINCT FROM v_clean_format)
               OR (COALESCE(p_total_rows, 0) > 0 AND v_existing_session.total_rows_read IS DISTINCT FROM COALESCE(p_total_rows, 0)) THEN
                RAISE EXCEPTION 'IMPORT_SESSION_CONFLICT: La sesión % ya pertenece a otro archivo (% / % filas).',
                    v_clean_session_id, v_existing_session.file_name, v_existing_session.total_rows_read;
            END IF;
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

        v_touched_ids := array_append(v_touched_ids, v_id);

        SELECT EXISTS(
            SELECT 1 FROM public.products
            WHERE internal_product_id = v_id AND organization_id = v_actor.organization_id
        ) INTO v_existed;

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
        INSERT INTO public.inventory_import_batches (
            id, file_name, sheet_name, file_format, total_rows_read, valid_rows,
            inserted_count, updated_count, duplicate_count, conflict_count,
            incomplete_count, needs_review_count, imported_by_uid, imported_by_name,
            organization_id, content_sha256, client_batch_id, import_session_id
        ) VALUES (
            v_clean_session_id,
            COALESCE(v_clean_file_name, v_clean_session_id),
            p_sheet_name,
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
            v_clean_session_id
        )
        ON CONFLICT (organization_id, import_session_id) WHERE import_session_id IS NOT NULL DO UPDATE SET
            inserted_count = public.inventory_import_batches.inserted_count + EXCLUDED.inserted_count,
            updated_count = public.inventory_import_batches.updated_count + EXCLUDED.updated_count,
            valid_rows = GREATEST(public.inventory_import_batches.valid_rows, COALESCE(p_valid_rows, 0)),
            duplicate_count = GREATEST(public.inventory_import_batches.duplicate_count, COALESCE(p_duplicate_count, 0)),
            conflict_count = GREATEST(public.inventory_import_batches.conflict_count, COALESCE(p_conflict_count, 0)),
            incomplete_count = GREATEST(public.inventory_import_batches.incomplete_count, COALESCE(p_incomplete_count, 0)),
            needs_review_count = GREATEST(public.inventory_import_batches.needs_review_count, COALESCE(p_needs_review_count, 0));
        v_batch_id := v_clean_session_id;
    ELSIF v_clean_file_name IS NOT NULL THEN
        INSERT INTO public.inventory_import_batches (
            id, file_name, sheet_name, file_format, total_rows_read, valid_rows,
            inserted_count, updated_count, duplicate_count, conflict_count,
            incomplete_count, needs_review_count, imported_by_uid, imported_by_name,
            organization_id, content_sha256, client_batch_id
        ) VALUES (
            v_batch_id, v_clean_file_name, p_sheet_name, v_clean_format, p_total_rows, p_valid_rows,
            v_inserted, v_updated, p_duplicate_count, p_conflict_count,
            p_incomplete_count, p_needs_review_count, v_actor.id, v_actor.display_name,
            v_actor.organization_id, COALESCE(NULLIF(v_clean_client_sha, ''), v_server_sha), v_clean_client_batch
        ) ON CONFLICT DO NOTHING;
    END IF;

    IF COALESCE(array_length(v_touched_ids, 1), 0) > 0 THEN
        SELECT COALESCE(jsonb_agg(to_jsonb(p) ORDER BY p.internal_product_id), '[]'::jsonb)
        INTO v_persisted_products
        FROM public.products p
        WHERE p.organization_id = v_actor.organization_id
          AND p.internal_product_id = ANY(v_touched_ids);
    END IF;

    v_res := jsonb_build_object(
        'batch_id', v_batch_id,
        'sync_version', COALESCE(v_next_version, 0),
        'catalog_version', COALESCE(v_next_version, 0),
        'inserted_count', v_inserted,
        'updated_count', v_updated,
        'total_products', v_total_count,
        'active_products', v_active_count,
        'server_content_sha256', v_server_sha,
        'persisted_products', v_persisted_products,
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

-- ============================================================================
-- 6. SAFE OPERATION_IDS PRUNING & DRIVE PARENT FOLDER CLEANUP HARDENING
-- ============================================================================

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

    -- Preserve operation_ids >= 30 days AND any row tied to non-terminal or recently active invoices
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

    DELETE FROM public.count_locks
    WHERE organization_id = v_target_org_id
      AND (active = FALSE OR expires_at_epoch_ms < (v_now_ms - 86400000));
    GET DIAGNOSTICS v_locks_deleted = ROW_COUNT;

    DELETE FROM public.notifications
    WHERE organization_id = v_target_org_id
      AND created_at < v_notif_cutoff;
    GET DIAGNOSTICS v_notif_deleted = ROW_COUNT;

    DELETE FROM public.device_sync_heartbeats
    WHERE organization_id = v_target_org_id
      AND pending_ops_count = 0
      AND conflict_ops_count = 0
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
        'heartbeats_deleted', v_heartbeats_deleted,
        'orphan_drive_files_deleted', v_orphan_drive_deleted,
        'orphan_drive_files_queued', v_orphan_drive_queued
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
    v_quiet_sec INT := LEAST(GREATEST(COALESCE(p_quiet_window_seconds, 120), 10), 3600);
    v_is_self_leaf_cleanup BOOLEAN := FALSE;
    v_is_self_hierarchy_cleanup BOOLEAN := FALSE;
    v_has_active_lease BOOLEAN := FALSE;
    v_has_recent_write BOOLEAN := FALSE;
    v_has_foreign_recent_write BOOLEAN := FALSE;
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

    -- 1. Any active unexpired upload write lease ALWAYS blocks deletion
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

    v_is_self_leaf_cleanup := (
        v_self_invoice_id IS NOT NULL
        AND v_invoice_id IS NOT DISTINCT FROM v_self_invoice_id
        AND v_path IS NOT NULL
        AND public.fn_is_dedicated_leaf_folder_path(v_path, v_invoice_id)
    );

    v_is_self_hierarchy_cleanup := (
        v_self_invoice_id IS NOT NULL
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
                  AND (wl.invoice_id IS NULL OR wl.invoice_id IS DISTINCT FROM v_self_invoice_id)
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
                  AND (df.invoice_id IS NULL OR df.invoice_id IS DISTINCT FROM v_self_invoice_id)
                  AND (
                      (v_folder_id IS NOT NULL AND df.drive_folder_id = v_folder_id)
                      OR (v_path IS NOT NULL AND (df.folder_path = v_path OR df.folder_path LIKE (v_path || '/%')))
                  )
            )
        ) INTO v_has_foreign_recent_write;

        IF v_has_foreign_recent_write THEN
            RETURN jsonb_build_object(
                'blocked', TRUE,
                'has_active_lease', FALSE,
                'has_recent_write', TRUE,
                'is_self_leaf_cleanup', v_is_self_leaf_cleanup,
                'reason', 'Otro movimiento reciente usó esta carpeta; conservada para revisión.'
            );
        END IF;

        RETURN jsonb_build_object(
            'blocked', FALSE,
            'has_active_lease', FALSE,
            'has_recent_write', FALSE,
            'is_self_leaf_cleanup', v_is_self_leaf_cleanup,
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

CREATE OR REPLACE FUNCTION public.fn_reverify_drive_folder_before_delete(
    p_org_id TEXT,
    p_queue_id TEXT,
    p_drive_folder_id TEXT,
    p_actor_uid UUID DEFAULT NULL,
    p_mode TEXT DEFAULT 'AUTO',
    p_quiet_window_seconds INT DEFAULT 120,
    p_self_cleanup_invoice_id TEXT DEFAULT NULL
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
        WHERE id = p_actor_uid
          AND active = TRUE
          AND status = 'ACTIVE'
          AND (
              (v_mode = 'ADMIN_CONFIRMED' AND role = 'ADMIN')
              OR (v_mode = 'AUTO' AND role IN ('ADMIN', 'SUPERVISOR'))
          );
        IF NOT FOUND OR v_actor.organization_id IS DISTINCT FROM v_clean_org_id THEN
            RAISE EXCEPTION 'Acceso denegado para reverificar carpeta en esta organización.';
        END IF;
    END IF;

    SELECT * INTO v_item
    FROM public.drive_folder_deletion_queue
    WHERE id = p_queue_id
      AND organization_id = v_clean_org_id
      AND drive_folder_id = v_clean_folder_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RETURN jsonb_build_object('can_delete', FALSE, 'reason', 'Carpeta no encontrada en la cola');
    END IF;

    IF public.fn_is_protected_matherram_folder_path(v_item.folder_path) OR v_item.depth < 2 THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'SKIPPED',
            last_error = 'Carpeta principal de MATHERRAM protegida',
            completed_at = NOW(),
            updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object('can_delete', FALSE, 'reason', 'Carpeta principal protegida');
    END IF;

    IF public.fn_is_drive_folder_referenced_in_db(v_clean_org_id, v_clean_folder_id, v_item.folder_path) THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'SKIPPED',
            last_error = 'Conservada porque aún tiene documentos vinculados',
            completed_at = NOW(),
            updated_at = NOW()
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
        SET status = 'FAILED',
            last_error = 'Aún hay archivos pendientes por eliminar para esta factura',
            next_retry_at = NOW() + INTERVAL '15 seconds',
            updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object('can_delete', FALSE, 'defer', TRUE, 'reason', 'Archivos pendientes por eliminar');
    END IF;

    SELECT * INTO v_cache
    FROM public.drive_folders_cache fc
    WHERE fc.organization_id = v_clean_org_id
      AND fc.drive_folder_id = v_clean_folder_id
    FOR UPDATE;
    v_has_cache_row := FOUND;

    v_write_check := public.fn_has_active_or_recent_folder_write(
        v_clean_org_id,
        v_clean_folder_id,
        v_item.folder_path,
        v_item.source_invoice_id,
        p_quiet_window_seconds,
        p_self_cleanup_invoice_id
    );
    IF COALESCE((v_write_check->>'blocked')::boolean, TRUE) THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'MANUAL_REVIEW',
            manual_review_required = TRUE,
            review_reason = COALESCE(v_write_check->>'reason', 'Tuvo cambios recientes; conservada para revisión'),
            last_error = COALESCE(v_write_check->>'reason', 'Tuvo cambios recientes; conservada para revisión'),
            completed_at = NULL,
            updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object(
            'can_delete', FALSE,
            'manual_review', TRUE,
            'reason', COALESCE(v_write_check->>'reason', 'Tuvo cambios recientes; conservada para revisión')
        );
    END IF;

    v_is_dedicated_leaf := public.fn_is_dedicated_leaf_folder_path(v_item.folder_path, v_item.source_invoice_id);
    v_can_auto_parent := (
        NOT v_is_dedicated_leaf
        AND p_self_cleanup_invoice_id IS NOT NULL
        AND v_has_cache_row
    );

    IF v_mode = 'AUTO' AND (NOT v_is_dedicated_leaf OR NOT v_has_cache_row) THEN
        IF NOT v_is_dedicated_leaf THEN
            IF v_can_auto_parent THEN
                UPDATE public.drive_folders_cache
                SET deletion_locked_at = NOW(),
                    deletion_lock_owner = p_queue_id,
                    updated_at = NOW()
                WHERE folder_path = v_cache.folder_path
                  AND organization_id = v_clean_org_id;

                UPDATE public.drive_folder_deletion_queue
                SET write_epoch_snapshot = COALESCE(v_cache.write_epoch, 1),
                    updated_at = NOW()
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
        SET status = 'MANUAL_REVIEW',
            manual_review_required = TRUE,
            review_reason = 'No se pudo comprobar que esta carpeta pertenece a MATHERRAM',
            last_error = 'No se pudo comprobar la pertenencia de la carpeta',
            completed_at = NULL,
            updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object(
            'can_delete', FALSE,
            'manual_review', TRUE,
            'reason', 'No se pudo comprobar que esta carpeta pertenece a MATHERRAM'
        );
    END IF;

    IF v_has_cache_row THEN
        UPDATE public.drive_folders_cache
        SET deletion_locked_at = NOW(),
            deletion_lock_owner = p_queue_id,
            updated_at = NOW()
        WHERE folder_path = v_cache.folder_path
          AND organization_id = v_clean_org_id;

        UPDATE public.drive_folder_deletion_queue
        SET write_epoch_snapshot = COALESCE(v_cache.write_epoch, 1),
            updated_at = NOW()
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

CREATE OR REPLACE FUNCTION public.fn_confirm_drive_folder_lock_for_delete(
    p_org_id TEXT,
    p_queue_id TEXT,
    p_drive_folder_id TEXT,
    p_expected_write_epoch BIGINT DEFAULT NULL,
    p_actor_uid UUID DEFAULT NULL,
    p_mode TEXT DEFAULT 'AUTO',
    p_quiet_window_seconds INT DEFAULT 120,
    p_self_cleanup_invoice_id TEXT DEFAULT NULL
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
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_confirm_drive_folder_lock_for_delete solo puede invocarse desde el servidor (service_role).';
    END IF;

    IF v_clean_org_id IS NULL OR v_clean_folder_id IS NULL THEN
        RETURN jsonb_build_object('can_delete', FALSE, 'manual_review', TRUE, 'reason', 'Datos incompletos para confirmar el borrado');
    END IF;

    SELECT * INTO v_item
    FROM public.drive_folder_deletion_queue
    WHERE id = p_queue_id
      AND organization_id = v_clean_org_id
      AND drive_folder_id = v_clean_folder_id
    FOR UPDATE;
    IF NOT FOUND OR v_item.status <> 'IN_PROGRESS' THEN
        RETURN jsonb_build_object('can_delete', FALSE, 'manual_review', TRUE, 'reason', 'La carpeta perdió su turno exclusivo de limpieza');
    END IF;

    v_is_dedicated_leaf := public.fn_is_dedicated_leaf_folder_path(v_item.folder_path, v_item.source_invoice_id);
    IF v_mode = 'AUTO' AND NOT v_is_dedicated_leaf AND NULLIF(TRIM(COALESCE(p_self_cleanup_invoice_id, '')), '') IS NULL THEN
        RETURN jsonb_build_object('can_delete', FALSE, 'manual_review', TRUE, 'reason', 'Carpeta compartida entre facturas; requiere confirmación del administrador');
    END IF;

    IF public.fn_is_protected_matherram_folder_path(v_item.folder_path)
       OR public.fn_is_drive_folder_referenced_in_db(v_clean_org_id, v_clean_folder_id, v_item.folder_path) THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'SKIPPED',
            last_error = 'Carpeta protegida o aún con documentos vinculados',
            completed_at = NOW(),
            updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object('can_delete', FALSE, 'manual_review', FALSE, 'reason', 'Carpeta protegida o con documentos vinculados');
    END IF;

    SELECT * INTO v_cache
    FROM public.drive_folders_cache fc
    WHERE fc.organization_id = v_clean_org_id
      AND fc.drive_folder_id = v_clean_folder_id
    FOR UPDATE;

    IF FOUND THEN
        v_epoch_broken := (v_cache.deletion_lock_owner IS DISTINCT FROM p_queue_id)
            OR (v_cache.deletion_locked_at IS NULL)
            OR (p_expected_write_epoch IS NOT NULL AND v_cache.write_epoch IS DISTINCT FROM p_expected_write_epoch);
    ELSIF v_mode = 'AUTO' THEN
        v_epoch_broken := TRUE;
    END IF;

    v_write_check := public.fn_has_active_or_recent_folder_write(
        v_clean_org_id,
        v_clean_folder_id,
        v_item.folder_path,
        v_item.source_invoice_id,
        p_quiet_window_seconds,
        p_self_cleanup_invoice_id
    );

    IF v_epoch_broken OR COALESCE((v_write_check->>'blocked')::boolean, TRUE) THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'MANUAL_REVIEW',
            manual_review_required = TRUE,
            review_reason = COALESCE(
                v_write_check->>'reason',
                'Otro usuario modificó la carpeta justo antes de borrarla; se conserva para revisión'
            ),
            last_error = 'Cambio concurrente detectado antes de eliminar',
            completed_at = NULL,
            updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;

        UPDATE public.drive_folders_cache
        SET deletion_locked_at = NULL,
            deletion_lock_owner = NULL,
            updated_at = NOW()
        WHERE organization_id = v_clean_org_id
          AND deletion_lock_owner = p_queue_id;

        RETURN jsonb_build_object(
            'can_delete', FALSE,
            'manual_review', TRUE,
            'reason', COALESCE(
                v_write_check->>'reason',
                'Otro usuario modificó la carpeta justo antes de borrarla; se conserva para revisión'
            )
        );
    END IF;

    RETURN jsonb_build_object('can_delete', TRUE, 'manual_review', FALSE);
END;
$$;

-- ============================================================================
-- 7. EXPLICIT GRANTS & FINAL PUBLIC/ANON REVOKE SWEEP
-- ============================================================================

REVOKE ALL ON FUNCTION public.fn_get_backend_capabilities() FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_get_backend_capabilities() TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_report_device_sync_status(TEXT, INT, INT, JSONB, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_report_device_sync_status(TEXT, INT, INT, JSONB, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_record_reception_movement_v2(
    TEXT, TEXT, TEXT, BIGINT, BIGINT, BIGINT, JSONB, JSONB, TEXT, TEXT, BOOLEAN, BOOLEAN, BIGINT, BIGINT, TEXT, JSONB
) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_record_reception_movement_v2(
    TEXT, TEXT, TEXT, BIGINT, BIGINT, BIGINT, JSONB, JSONB, TEXT, TEXT, BOOLEAN, BOOLEAN, BIGINT, BIGINT, TEXT, JSONB
) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_finalize_item_shortage(TEXT, TEXT, TEXT, TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_finalize_item_shortage(TEXT, TEXT, TEXT, TEXT, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_attach_reception_evidence_photo(TEXT, TEXT, TEXT, TEXT, TEXT, BIGINT, TEXT, TEXT, TEXT, BIGINT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_attach_reception_evidence_photo(TEXT, TEXT, TEXT, TEXT, TEXT, BIGINT, TEXT, TEXT, TEXT, BIGINT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_approve_correction_v2(TEXT, BOOLEAN, TEXT, TEXT, JSONB, JSONB, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_approve_correction_v2(TEXT, BOOLEAN, TEXT, TEXT, JSONB, JSONB, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_close_reception(TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_close_reception(TEXT, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_check_invoice_duplicate(TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_check_invoice_duplicate(TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_create_invoice_with_items(JSONB, JSONB, JSONB, TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_create_invoice_with_items(JSONB, JSONB, JSONB, TEXT, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_attach_invoice_document(TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, BIGINT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_attach_invoice_document(TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, BIGINT, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_update_invoice_item_association(TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_update_invoice_item_association(TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_approve_pending_invoice(TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_approve_pending_invoice(TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_upsert_products_batch_v2(
    JSONB, TEXT, TEXT, TEXT, BIGINT, BIGINT, BIGINT, BIGINT, BIGINT, BIGINT, TEXT, TEXT, TEXT
) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_upsert_products_batch_v2(
    JSONB, TEXT, TEXT, TEXT, BIGINT, BIGINT, BIGINT, BIGINT, BIGINT, BIGINT, TEXT, TEXT, TEXT
) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_admin_prune_ephemeral_tables(INT, TEXT, UUID) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_admin_prune_ephemeral_tables(INT, TEXT, UUID) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_has_active_or_recent_folder_write(TEXT, TEXT, TEXT, TEXT, INT, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_has_active_or_recent_folder_write(TEXT, TEXT, TEXT, TEXT, INT, TEXT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_reverify_drive_folder_before_delete(TEXT, TEXT, TEXT, UUID, TEXT, INT, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_reverify_drive_folder_before_delete(TEXT, TEXT, TEXT, UUID, TEXT, INT, TEXT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_confirm_drive_folder_lock_for_delete(TEXT, TEXT, TEXT, BIGINT, UUID, TEXT, INT, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_confirm_drive_folder_lock_for_delete(TEXT, TEXT, TEXT, BIGINT, UUID, TEXT, INT, TEXT) TO service_role;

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
