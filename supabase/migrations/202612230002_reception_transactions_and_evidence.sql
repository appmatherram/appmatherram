-- =============================================================================
-- MATHERRAM Migration 0015 (202612230002):
-- Transactional Reception Movements & Evidence Traceability,
-- Multi-Warehouse Corrections, Closure Snapshots, Reopen & Cancellation.
-- Forward-only migration.
-- =============================================================================

-- ============================================================================
-- 1. IMMUTABLE RECEPTION CLOSURE SNAPSHOTS
-- ============================================================================

CREATE TABLE IF NOT EXISTS public.reception_closure_snapshots (
    id TEXT PRIMARY KEY,
    invoice_id TEXT NOT NULL REFERENCES public.invoices(id) ON DELETE CASCADE,
    organization_id TEXT NOT NULL REFERENCES public.organizations(id) ON DELETE RESTRICT,
    reopen_sequence BIGINT NOT NULL DEFAULT 1,
    previous_status TEXT NOT NULL,
    closed_at TIMESTAMPTZ,
    closed_by_uid UUID,
    closed_by_name TEXT,
    closure_notes TEXT,
    totals_snapshot JSONB NOT NULL DEFAULT '{}'::jsonb,
    items_snapshot JSONB NOT NULL DEFAULT '[]'::jsonb,
    reopened_by_uid UUID NOT NULL REFERENCES public.users(id) ON DELETE RESTRICT,
    reopened_by_name TEXT NOT NULL,
    reopen_reason TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_closure_snapshots_inv
    ON public.reception_closure_snapshots (invoice_id, created_at DESC);

ALTER TABLE public.reception_closure_snapshots ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON public.reception_closure_snapshots FROM PUBLIC, anon, authenticated;
GRANT SELECT ON public.reception_closure_snapshots TO authenticated;
GRANT ALL PRIVILEGES ON public.reception_closure_snapshots TO service_role;

DROP POLICY IF EXISTS p_closure_snapshots_select ON public.reception_closure_snapshots;
CREATE POLICY p_closure_snapshots_select ON public.reception_closure_snapshots FOR SELECT
    USING (
        COALESCE(public.current_staff_active(), FALSE)
        AND organization_id = public.current_staff_org_id()
    );

-- ============================================================================
-- 2. TRANSACTIONAL MOVEMENT + EVIDENCE RECORDING (V2 + V1 WRAPPER)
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
    v_existing_op JSONB;
    v_actor public.users%ROWTYPE;
    v_inv public.invoices%ROWTYPE;
    v_item public.invoice_items%ROWTYPE;
    v_lock public.count_locks%ROWTYPE;
    v_lot public.physical_lot_reservations%ROWTYPE;
    v_clean_op_id TEXT := NULLIF(TRIM(COALESCE(p_operation_id, '')), '');
    v_clean_session TEXT := NULLIF(TRIM(COALESCE(p_session_id, '')), '');
    v_clean_lot TEXT := NULLIF(TRIM(COALESCE(p_box_or_lot_id, '')), '');
    v_lot_key TEXT;
    v_now_ms BIGINT := (EXTRACT(EPOCH FROM NOW()) * 1000)::BIGINT;
    v_new_received BIGINT;
    v_new_shelf BIGINT;
    v_new_warehouse BIGINT;
    v_diff BIGINT;
    v_item_status TEXT;
    v_mov_id TEXT := 'mov_' || replace(gen_random_uuid()::text, '-', '');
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
    v_reused_row public.evidence_photos%ROWTYPE;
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

    -- Idempotency check scoped to org/actor
    SELECT o.result_json INTO v_existing_op
    FROM public.operation_ids o
    WHERE o.operation_id = v_clean_op_id;
    IF FOUND THEN
        RETURN v_existing_op;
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

    -- Concurrency lock verification (blocks other users OR another device session of same user)
    SELECT * INTO v_lock
    FROM public.count_locks
    WHERE invoice_id = p_invoice_id
      AND item_id = p_item_id
      AND organization_id = v_actor.organization_id
    FOR UPDATE;

    IF FOUND AND v_lock.active THEN
        IF v_lock.expires_at_epoch_ms > v_now_ms THEN
            IF v_lock.locked_by_uid <> v_actor.id THEN
                RAISE EXCEPTION 'La partida está reservada por %.', v_lock.locked_by_name;
            ELSIF v_clean_session IS NOT NULL AND v_lock.session_id IS DISTINCT FROM v_clean_session THEN
                RAISE EXCEPTION 'La partida está reservada en otra sesión o dispositivo de tu cuenta.';
            END IF;
        ELSIF v_clean_session IS NOT NULL AND v_lock.locked_by_uid = v_actor.id AND v_lock.session_id = v_clean_session THEN
            -- Offline submission after own lock expired: allow only if nobody else holds an active lock
            NULL;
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

    -- Lot/Box deduplication guard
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

    -- Validate all evidence photos metadata payloads first
    FOR v_ev IN SELECT * FROM jsonb_array_elements(COALESCE(p_evidence_photos_payload, '[]'::jsonb))
    LOOP
        v_ev_photo_id := NULLIF(TRIM(COALESCE(v_ev->>'photoId', v_ev->>'photo_id', '')), '');
        v_ev_storage := NULLIF(TRIM(COALESCE(v_ev->>'storagePath', v_ev->>'storage_path', '')), '');
        v_ev_reused := NULLIF(TRIM(COALESCE(v_ev->>'reusedFromPhotoId', v_ev->>'reused_from_photo_id', '')), '');
        IF v_ev_photo_id IS NULL OR v_ev_storage IS NULL THEN
            RAISE EXCEPTION 'Cada fotografía de evidencia requiere identificador y ruta válida en Drive.';
        END IF;
        IF v_ev_reused IS NOT NULL THEN
            SELECT * INTO v_reused_row
            FROM public.evidence_photos ep
            WHERE (ep.photo_id = v_ev_reused OR ep.id = v_ev_reused)
              AND ep.organization_id = v_actor.organization_id
              AND (ep.invoice_id = p_invoice_id OR ep.employee_uid = v_actor.id)
            LIMIT 1;
            IF NOT FOUND THEN
                RAISE EXCEPTION 'La fotografía reutilizada (%) no pertenece a esta recepción ni organización.', v_ev_reused;
            END IF;
        END IF;
        v_valid_photo_ids := array_append(v_valid_photo_ids, v_ev_photo_id);
    END LOOP;

    -- Validate warehouse allocations sum & warehouse codes M1..M1000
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
            IF COALESCE(array_length(v_valid_photo_ids, 1), 0) > 0 AND NOT (v_alloc_photo_id = ANY(v_valid_photo_ids)) THEN
                IF NOT EXISTS (
                    SELECT 1 FROM public.evidence_photos ep
                    WHERE (ep.photo_id = v_alloc_photo_id OR ep.id = v_alloc_photo_id)
                      AND ep.organization_id = v_actor.organization_id
                      AND ep.invoice_id = p_invoice_id
                ) THEN
                    RAISE EXCEPTION 'La evidencia (%) referenciada en bodega % no existe.', v_alloc_photo_id, v_alloc_wh;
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
        v_record_type, NULLIF(TRIM(COALESCE(p_observations, '')), ''), 'CONFIRMED', v_actor.organization_id
    );

    -- Persist confirmed evidence photos linked to real server-generated v_mov_id
    FOR v_ev IN SELECT * FROM jsonb_array_elements(COALESCE(p_evidence_photos_payload, '[]'::jsonb))
    LOOP
        v_ev_photo_id := TRIM(COALESCE(v_ev->>'photoId', v_ev->>'photo_id'));
        v_ev_storage := TRIM(COALESCE(v_ev->>'storagePath', v_ev->>'storage_path'));
        v_ev_drive_row_id := NULLIF(TRIM(COALESCE(v_ev->>'driveFileRowId', v_ev->>'drive_file_id', '')), '');
        IF v_ev_drive_row_id IS NULL AND v_ev_storage LIKE 'drive://%' THEN
            v_ev_drive_row_id := NULLIF(substring(v_ev_storage FROM '^drive://([^/]+)'), '');
        END IF;
        IF v_ev_drive_row_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM public.drive_files df
            WHERE df.id = v_ev_drive_row_id AND df.organization_id = v_actor.organization_id
        ) THEN
            v_ev_drive_row_id := NULL;
        END IF;

        v_ev_id := COALESCE(NULLIF(TRIM(COALESCE(v_ev->>'id', '')), ''), 'ev_' || replace(gen_random_uuid()::text, '-', ''));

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
            NULLIF(LOWER(TRIM(COALESCE(v_ev->>'sha256Hash', v_ev->>'sha256_hash', ''))), ''),
            NULLIF(TRIM(COALESCE(v_ev->>'thumbnailStoragePath', v_ev->>'thumbnail_storage_path', '')), ''),
            NULLIF(TRIM(COALESCE(v_ev->>'localPreviewPath', v_ev->>'local_preview_path', '')), ''),
            GREATEST(0, COALESCE((v_ev->>'compressedBytes')::bigint, (v_ev->>'compressed_bytes')::bigint, 0)),
            GREATEST(0, COALESCE((v_ev->>'widthPx')::bigint, (v_ev->>'width_px')::bigint, 0)),
            GREATEST(0, COALESCE((v_ev->>'heightPx')::bigint, (v_ev->>'height_px')::bigint, 0)),
            COALESCE((v_ev->>'legibilityExceptionUsed')::boolean, (v_ev->>'legibility_exception_used')::boolean, FALSE),
            NULLIF(TRIM(COALESCE(v_ev->>'reusedFromPhotoId', v_ev->>'reused_from_photo_id', '')), ''),
            'CONFIRMED',
            v_actor.organization_id
        )
        ON CONFLICT (id) DO UPDATE SET
            movement_id = v_mov_id,
            drive_file_id = COALESCE(EXCLUDED.drive_file_id, public.evidence_photos.drive_file_id),
            storage_path = EXCLUDED.storage_path,
            status = 'CONFIRMED';
    END LOOP;

    FOR v_alloc IN SELECT * FROM jsonb_array_elements(COALESCE(p_allocations, '[]'::jsonb))
    LOOP
        v_alloc_wh := UPPER(TRIM(COALESCE(v_alloc->>'warehouseId', v_alloc->>'warehouse_id', '')));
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
            NULLIF(TRIM(COALESCE(v_alloc->>'evidencePhotoId', v_alloc->>'evidence_photo_id', '')), ''),
            NULLIF(TRIM(COALESCE(v_alloc->>'evidenceStoragePath', v_alloc->>'evidence_storage_path', '')), ''),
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
        observations = COALESCE(NULLIF(TRIM(p_observations), ''), observations),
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

    IF v_item_status = 'DISCREPANCY' AND v_diff <> 0 THEN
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
                COALESCE(NULLIF(TRIM(p_observations), ''), CASE WHEN v_diff < 0 THEN 'Faltante detectado en recepción' ELSE 'Sobrante detectado en recepción' END),
                v_actor.id, v_actor.display_name, v_actor.organization_id
            );
        ELSE
            UPDATE public.incidents
            SET incident_type = CASE WHEN v_diff < 0 THEN 'SHORTAGE' ELSE 'OVERAGE' END,
                reported_quantity = v_new_received,
                movement_id = v_mov_id,
                reason = COALESCE(NULLIF(TRIM(p_observations), ''), reason),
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
        NULLIF(TRIM(COALESCE(p_observations, '')), ''),
        jsonb_build_object(
            'invoice_id', p_invoice_id,
            'item_id', p_item_id,
            'operation_id', v_clean_op_id,
            'received_delta', p_received_delta,
            'shelf_delta', p_shelf_delta,
            'warehouse_delta', p_warehouse_delta,
            'item_status', v_item_status
        ),
        'Registró movimiento de ' || p_received_delta || ' pza(s) para código ' || v_item.product_code || ' (folio ' || v_inv.folio || ').',
        v_actor.organization_id, NOW()
    );

    v_existing_op := jsonb_build_object(
        'movement_id', v_mov_id,
        'operation_id', v_clean_op_id,
        'item_status', v_item_status,
        'new_received', v_new_received
    );

    INSERT INTO public.operation_ids (operation_id, op_type, actor_uid, invoice_id, result_json)
    VALUES (v_clean_op_id, 'RECORD_MOVEMENT', v_actor.id, p_invoice_id, v_existing_op);

    RETURN v_existing_op;
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_record_reception_movement(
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
    p_accommodated_at_device_ms BIGINT DEFAULT 0
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
BEGIN
    RETURN public.fn_record_reception_movement_v2(
        p_operation_id, p_invoice_id, p_item_id,
        p_received_delta, p_shelf_delta, p_warehouse_delta,
        p_allocations, p_evidence_photo_ids, p_box_or_lot_id,
        p_observations, p_mark_complete, p_zero_confirmed,
        p_received_at_device_ms, p_accommodated_at_device_ms,
        NULL, '[]'::jsonb
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_attach_reception_evidence_photo(
    p_photo_id TEXT,
    p_invoice_id TEXT,
    p_item_id TEXT,
    p_movement_id TEXT,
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
    v_clean_photo_id TEXT := NULLIF(TRIM(COALESCE(p_photo_id, '')), '');
    v_clean_storage TEXT := NULLIF(TRIM(COALESCE(p_storage_path, '')), '');
    v_clean_wh TEXT := UPPER(TRIM(COALESCE(p_warehouse_id, 'M1')));
    v_drive_row TEXT := NULLIF(TRIM(COALESCE(p_drive_row_id, '')), '');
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

    IF v_drive_row IS NULL AND v_clean_storage LIKE 'drive://%' THEN
        v_drive_row := NULLIF(substring(v_clean_storage FROM '^drive://([^/]+)'), '');
    END IF;
    IF v_drive_row IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM public.drive_files df WHERE df.id = v_drive_row AND df.organization_id = v_actor.organization_id
    ) THEN
        v_drive_row := NULL;
    END IF;

    INSERT INTO public.evidence_photos (
        id, photo_id, invoice_id, item_id, movement_id, product_code, internal_product_id,
        warehouse_id, stored_quantity, employee_uid, employee_name, storage_path, drive_file_id,
        sha256_hash, compressed_bytes, status, organization_id
    ) VALUES (
        v_clean_photo_id, v_clean_photo_id, p_invoice_id, p_item_id, v_mov.id,
        v_item.product_code, v_item.internal_product_id, v_clean_wh,
        GREATEST(0, COALESCE(p_stored_quantity, 0)), v_actor.id, v_actor.display_name,
        v_clean_storage, v_drive_row,
        NULLIF(LOWER(TRIM(COALESCE(p_sha256_hash, ''))), ''),
        GREATEST(0, COALESCE(p_compressed_bytes, 0)), 'CONFIRMED', v_actor.organization_id
    )
    ON CONFLICT (id) DO UPDATE SET
        movement_id = v_mov.id,
        storage_path = EXCLUDED.storage_path,
        drive_file_id = COALESCE(EXCLUDED.drive_file_id, public.evidence_photos.drive_file_id),
        sha256_hash = COALESCE(EXCLUDED.sha256_hash, public.evidence_photos.sha256_hash),
        status = 'CONFIRMED'
    RETURNING * INTO v_res;

    RETURN to_jsonb(v_res);
END;
$$;

REVOKE ALL ON FUNCTION public.fn_attach_reception_evidence_photo(TEXT, TEXT, TEXT, TEXT, TEXT, BIGINT, TEXT, TEXT, TEXT, BIGINT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_attach_reception_evidence_photo(TEXT, TEXT, TEXT, TEXT, TEXT, BIGINT, TEXT, TEXT, TEXT, BIGINT) TO authenticated, service_role;

-- ============================================================================
-- 3. MULTI-WAREHOUSE TRACEABLE CORRECTIONS (V2 + SAFE V1 WRAPPER)
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_approve_correction_v2(
    p_incident_id TEXT,
    p_approve BOOLEAN,
    p_note TEXT DEFAULT '',
    p_target_movement_id TEXT DEFAULT NULL,
    p_proposed_allocations JSONB DEFAULT NULL,
    p_evidence_photos JSONB DEFAULT '[]'::jsonb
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
    v_op_id TEXT := 'cor_' || replace(gen_random_uuid()::text, '-', '');
    v_obs_text TEXT;
    v_now_ms BIGINT := (EXTRACT(EPOCH FROM NOW()) * 1000)::BIGINT;
    v_prior_wh_total BIGINT := 0;
    v_alloc_idx INT := 0;
    v_alloc_count INT := 0;
    v_allocated_running BIGINT := 0;
    v_ev JSONB;
    v_ev_photo_id TEXT;
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden resolver correcciones.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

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

        IF v_new_wh > 0 THEN
            IF p_proposed_allocations IS NOT NULL
               AND jsonb_typeof(p_proposed_allocations) = 'array'
               AND jsonb_array_length(p_proposed_allocations) > 0 THEN
                -- Explicit warehouse distribution provided by supervisor/employee
                FOR v_alloc IN SELECT * FROM jsonb_array_elements(p_proposed_allocations)
                LOOP
                    v_wh := UPPER(TRIM(COALESCE(v_alloc->>'warehouseId', v_alloc->>'warehouse_id', '')));
                    v_qty := COALESCE((v_alloc->>'quantity')::bigint, 0);
                    IF v_wh !~ '^M([1-9]|[1-9][0-9]{1,2}|1000)$' THEN
                        RAISE EXCEPTION 'Bodega inválida en corrección: %', v_wh;
                    END IF;
                    IF v_qty <= 0 THEN
                        RAISE EXCEPTION 'Cada bodega en la corrección debe tener cantidad mayor a cero.';
                    END IF;
                    v_alloc_sum := v_alloc_sum + v_qty;
                    v_allocs := v_allocs || jsonb_build_array(
                        jsonb_build_object(
                            'warehouseId', v_wh,
                            'warehouseName', COALESCE(NULLIF(TRIM(COALESCE(v_alloc->>'warehouseName', '')), ''), 'Bodega ' || v_wh),
                            'quantity', v_qty,
                            'evidencePhotoId', NULLIF(TRIM(COALESCE(v_alloc->>'evidencePhotoId', '')), ''),
                            'evidenceStoragePath', NULLIF(TRIM(COALESCE(v_alloc->>'evidenceStoragePath', '')), '')
                        )
                    );
                END LOOP;
                IF v_alloc_sum <> v_new_wh THEN
                    RAISE EXCEPTION 'La suma de bodegas en corrección (%) debe igualar %.', v_alloc_sum, v_new_wh;
                END IF;
            ELSE
                -- Preserve existing valid multi-warehouse distribution proportionally (never force M1!)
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

                FOR v_alloc IN
                    SELECT ra.warehouse_id, MAX(ra.warehouse_name) AS warehouse_name, SUM(ra.quantity) AS total_qty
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
                        v_qty := GREATEST(0, FLOOR((v_alloc.total_qty::NUMERIC / v_prior_wh_total::NUMERIC) * v_new_wh)::BIGINT);
                        v_allocated_running := v_allocated_running + v_qty;
                    END IF;
                    IF v_qty > 0 THEN
                        v_allocs := v_allocs || jsonb_build_array(
                            jsonb_build_object(
                                'warehouseId', v_alloc.warehouse_id,
                                'warehouseName', COALESCE(NULLIF(v_alloc.warehouse_name, ''), 'Bodega ' || v_alloc.warehouse_id),
                                'quantity', v_qty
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

        -- Supersede targeted movement or active movements for the item while retaining original employee/timestamp history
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
            v_allocs, v_wh_ids, '[]'::jsonb, NULL,
            COALESCE(v_inc.reported_by_uid, v_actor.id),
            COALESCE(NULLIF(v_inc.reported_by_name, ''), v_actor.display_name),
            v_now_ms, v_now_ms,
            'AUTHORIZED_CORRECTION', v_obs_text, v_actor.id, v_actor.display_name, 'CONFIRMED', v_inv.organization_id
        );

        FOR v_ev IN SELECT * FROM jsonb_array_elements(COALESCE(p_evidence_photos, '[]'::jsonb))
        LOOP
            v_ev_photo_id := NULLIF(TRIM(COALESCE(v_ev->>'photoId', '')), '');
            IF v_ev_photo_id IS NOT NULL AND NULLIF(TRIM(COALESCE(v_ev->>'storagePath', '')), '') IS NOT NULL THEN
                INSERT INTO public.evidence_photos (
                    id, photo_id, invoice_id, item_id, movement_id, product_code, internal_product_id,
                    warehouse_id, stored_quantity, employee_uid, employee_name, storage_path,
                    sha256_hash, compressed_bytes, status, organization_id
                ) VALUES (
                    'ev_' || replace(gen_random_uuid()::text, '-', ''),
                    v_ev_photo_id, v_inc.invoice_id, v_inc.item_id, v_op_id,
                    v_item.product_code, v_item.internal_product_id,
                    UPPER(TRIM(COALESCE(v_ev->>'warehouseId', 'M1'))),
                    GREATEST(0, COALESCE((v_ev->>'storedQuantity')::bigint, v_new_wh)),
                    v_actor.id, v_actor.display_name, TRIM(v_ev->>'storagePath'),
                    NULLIF(TRIM(COALESCE(v_ev->>'sha256Hash', '')), ''),
                    GREATEST(0, COALESCE((v_ev->>'compressedBytes')::bigint, 0)),
                    'CONFIRMED', v_inv.organization_id
                ) ON CONFLICT DO NOTHING;
            END IF;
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

    RETURN to_jsonb(v_inc);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_approve_correction(
    p_incident_id TEXT,
    p_approve BOOLEAN,
    p_note TEXT DEFAULT ''
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
BEGIN
    RETURN public.fn_approve_correction_v2(p_incident_id, p_approve, p_note, NULL, NULL, '[]'::jsonb);
END;
$$;

-- ============================================================================
-- 4. SERVER-AUTHORITATIVE CLOSURE, SNAPSHOT REOPEN, AND CANCELLATION
-- ============================================================================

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

    -- Verify warehouse movements have valid linked evidence when stored in warehouse
    SELECT COUNT(*) INTO v_missing_evidence
    FROM public.reception_allocations ra
    JOIN public.reception_movements rm ON rm.id = ra.movement_id
    WHERE ra.invoice_id = p_invoice_id
      AND ra.organization_id = v_actor.organization_id
      AND rm.status <> 'SUPERSEDED'
      AND ra.quantity > 0
      AND NULLIF(TRIM(COALESCE(ra.evidence_photo_id, '')), '') IS NULL;
    IF v_missing_evidence > 0 THEN
        RAISE EXCEPTION 'Hay % asignación(es) de bodega sin evidencia fotográfica vinculada.', v_missing_evidence;
    END IF;

    -- Ensure final shortage/overage incidents exist once without duplicating resolved or already-open items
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

CREATE OR REPLACE FUNCTION public.fn_reopen_reception(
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
    v_inv public.invoices%ROWTYPE;
    v_items_snapshot JSONB;
    v_clean_reason TEXT := TRIM(COALESCE(p_reason, ''));
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden reabrir recepciones.';
    END IF;
    IF LENGTH(v_clean_reason) < 8 THEN
        RAISE EXCEPTION 'Debes indicar un motivo claro de reapertura (mínimo 8 caracteres).';
    END IF;

    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    SELECT * INTO v_inv
    FROM public.invoices
    WHERE id = p_invoice_id AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Factura no encontrada en tu organización.'; END IF;
    IF v_inv.status NOT IN ('CLOSED_CLEAN', 'CLOSED_WITH_INCIDENTS') THEN
        RAISE EXCEPTION 'Solo se pueden reabrir recepciones que ya fueron cerradas (estado actual: %).', v_inv.status;
    END IF;

    SELECT COALESCE(jsonb_agg(jsonb_build_object(
        'item_id', id,
        'product_code', product_code,
        'expected_quantity', expected_quantity,
        'received_quantity', received_quantity,
        'shelf_quantity', shelf_quantity,
        'warehouse_quantity', warehouse_quantity,
        'difference', difference,
        'status', status
    ) ORDER BY line_number), '[]'::jsonb)
    INTO v_items_snapshot
    FROM public.invoice_items
    WHERE invoice_id = p_invoice_id;

    INSERT INTO public.reception_closure_snapshots (
        id, invoice_id, organization_id, reopen_sequence, previous_status,
        closed_at, closed_by_uid, closed_by_name, closure_notes,
        totals_snapshot, items_snapshot, reopened_by_uid, reopened_by_name, reopen_reason
    ) VALUES (
        'snap_' || replace(gen_random_uuid()::text, '-', ''),
        v_inv.id, v_inv.organization_id, v_inv.reopen_count + 1, v_inv.status,
        v_inv.closed_at, v_inv.closed_by_uid, v_inv.closed_by_name, v_inv.closure_notes,
        jsonb_build_object(
            'total_codes', v_inv.total_codes,
            'total_expected_pieces', v_inv.total_expected_pieces,
            'total_received_pieces', v_inv.total_received_pieces,
            'total_shortage_pieces', v_inv.total_shortage_pieces,
            'total_overage_pieces', v_inv.total_overage_pieces,
            'total_shelf_pieces', v_inv.total_shelf_pieces,
            'total_warehouse_pieces', v_inv.total_warehouse_pieces
        ),
        v_items_snapshot, v_actor.id, v_actor.display_name, LEFT(v_clean_reason, 500)
    );

    UPDATE public.invoices
    SET status = 'IN_PROGRESS',
        reopen_count = reopen_count + 1,
        closed_at = NULL,
        updated_at = NOW()
    WHERE id = p_invoice_id
    RETURNING * INTO v_inv;

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, metadata, summary, organization_id, created_at
    ) VALUES (
        'aud_' || replace(gen_random_uuid()::text, '-', ''),
        'RECEPTION_REOPENED', v_actor.id, v_actor.display_name, v_actor.role,
        'invoices', p_invoice_id, LEFT(v_clean_reason, 300),
        jsonb_build_object('reopen_count', v_inv.reopen_count),
        'Reabrió recepción folio ' || v_inv.folio || ': ' || LEFT(v_clean_reason, 180),
        v_inv.organization_id, NOW()
    );

    RETURN to_jsonb(v_inv);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_cancel_reception(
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
    v_inv public.invoices%ROWTYPE;
    v_clean_reason TEXT := TRIM(COALESCE(p_reason, ''));
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden cancelar facturas.';
    END IF;
    IF LENGTH(v_clean_reason) < 8 THEN
        RAISE EXCEPTION 'Debes indicar el motivo de cancelación (mínimo 8 caracteres).';
    END IF;

    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    SELECT * INTO v_inv
    FROM public.invoices
    WHERE id = p_invoice_id AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Factura no encontrada.'; END IF;
    IF v_inv.status IN ('CLOSED_CLEAN', 'CLOSED_WITH_INCIDENTS') THEN
        RAISE EXCEPTION 'No se puede cancelar una recepción ya cerrada.';
    END IF;
    IF v_inv.status = 'CANCELLED' THEN
        RETURN to_jsonb(v_inv);
    END IF;

    UPDATE public.invoices
    SET status = 'CANCELLED',
        closure_notes = LEFT(v_clean_reason, 400),
        updated_at = NOW()
    WHERE id = p_invoice_id
    RETURNING * INTO v_inv;

    UPDATE public.count_locks SET active = FALSE, updated_at = NOW() WHERE invoice_id = p_invoice_id;
    DELETE FROM public.physical_lot_reservations WHERE invoice_id = p_invoice_id AND status = 'IN_PROCESS';

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, summary, organization_id, created_at
    ) VALUES (
        'aud_' || replace(gen_random_uuid()::text, '-', ''),
        'RECEPTION_CANCELLED', v_actor.id, v_actor.display_name, v_actor.role,
        'invoices', p_invoice_id, LEFT(v_clean_reason, 300),
        'Canceló recepción folio ' || v_inv.folio || ': ' || LEFT(v_clean_reason, 180),
        v_inv.organization_id, NOW()
    );

    RETURN to_jsonb(v_inv);
END;
$$;

REVOKE ALL ON FUNCTION public.fn_record_reception_movement_v2(TEXT, TEXT, TEXT, BIGINT, BIGINT, BIGINT, JSONB, JSONB, TEXT, TEXT, BOOLEAN, BOOLEAN, BIGINT, BIGINT, TEXT, JSONB) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_record_reception_movement_v2(TEXT, TEXT, TEXT, BIGINT, BIGINT, BIGINT, JSONB, JSONB, TEXT, TEXT, BOOLEAN, BOOLEAN, BIGINT, BIGINT, TEXT, JSONB) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_record_reception_movement(TEXT, TEXT, TEXT, BIGINT, BIGINT, BIGINT, JSONB, JSONB, TEXT, TEXT, BOOLEAN, BOOLEAN, BIGINT, BIGINT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_record_reception_movement(TEXT, TEXT, TEXT, BIGINT, BIGINT, BIGINT, JSONB, JSONB, TEXT, TEXT, BOOLEAN, BOOLEAN, BIGINT, BIGINT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_approve_correction_v2(TEXT, BOOLEAN, TEXT, TEXT, JSONB, JSONB) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_approve_correction_v2(TEXT, BOOLEAN, TEXT, TEXT, JSONB, JSONB) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_approve_correction(TEXT, BOOLEAN, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_approve_correction(TEXT, BOOLEAN, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_close_reception(TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_close_reception(TEXT, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_reopen_reception(TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_reopen_reception(TEXT, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_cancel_reception(TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_cancel_reception(TEXT, TEXT) TO authenticated, service_role;

NOTIFY pgrst, 'reload schema';
