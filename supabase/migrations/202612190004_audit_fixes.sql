-- Forward-only audit fixes for MATHERRAM on Supabase PostgreSQL
-- Fixes:
-- 1. Unique index on physical_lot_reservations(invoice_id, lot_key) for ON CONFLICT upserts
-- 2. fn_approve_correction: OPEN/non-terminal guards + supersede old movements + insert AUTHORIZED_CORRECTION
-- 3. fn_record_reception_movement: accurately update distinct_items_count per participant
-- 4. fn_get_system_health_metrics: allow service_role calls from verified admin-users Edge Function

-- 1. Deduplicate any legacy duplicate physical_lot_reservations before creating unique index
WITH ranked AS (
    SELECT ctid,
           ROW_NUMBER() OVER (
               PARTITION BY invoice_id, lot_key
               ORDER BY
                   CASE WHEN status = 'CONFIRMED' THEN 0 ELSE 1 END,
                   updated_at DESC,
                   created_at DESC
           ) AS rn
    FROM public.physical_lot_reservations
)
DELETE FROM public.physical_lot_reservations p
USING ranked r
WHERE p.ctid = r.ctid AND r.rn > 1;

CREATE UNIQUE INDEX IF NOT EXISTS uq_physical_lot_reservations_inv_lot
    ON public.physical_lot_reservations (invoice_id, lot_key);

-- 2. Replace fn_record_reception_movement so reception_participants.distinct_items_count stays accurate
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
DECLARE
    v_existing_op JSONB;
    v_actor public.users%ROWTYPE;
    v_inv public.invoices%ROWTYPE;
    v_item public.invoice_items%ROWTYPE;
    v_lock public.count_locks%ROWTYPE;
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
    v_distinct_items INT := 1;
BEGIN
    IF NOT public.current_staff_active() THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;

    -- Idempotency check
    SELECT result_json INTO v_existing_op
    FROM public.operation_ids
    WHERE operation_id = p_operation_id;
    IF FOUND THEN
        RETURN v_existing_op;
    END IF;

    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid();
    SELECT * INTO v_inv FROM public.invoices WHERE id = p_invoice_id FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Factura no encontrada.'; END IF;
    IF v_inv.status NOT IN ('PENDING_RECEPTION', 'IN_PROGRESS', 'PENDING_CLOSURE') THEN
        RAISE EXCEPTION 'La recepción ya se encuentra cerrada o cancelada.';
    END IF;

    SELECT * INTO v_item FROM public.invoice_items WHERE id = p_item_id AND invoice_id = p_invoice_id FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Partida no encontrada.'; END IF;

    SELECT * INTO v_lock FROM public.count_locks WHERE invoice_id = p_invoice_id AND item_id = p_item_id;
    IF FOUND AND v_lock.active AND v_lock.expires_at_epoch_ms > v_now_ms AND v_lock.locked_by_uid <> v_actor.id THEN
        RAISE EXCEPTION 'La partida está reservada temporalmente por %.', v_lock.locked_by_name;
    END IF;

    IF p_received_delta < 0 OR p_shelf_delta < 0 OR p_warehouse_delta < 0 THEN
        RAISE EXCEPTION 'Las cantidades no pueden ser negativas.';
    END IF;
    IF (p_shelf_delta + p_warehouse_delta) <> p_received_delta THEN
        RAISE EXCEPTION 'La suma de exhibidor y bodega debe igualar la cantidad recibida.';
    END IF;

    v_new_received := COALESCE(v_item.received_quantity, 0) + p_received_delta;
    v_new_shelf := COALESCE(v_item.shelf_quantity, 0) + p_shelf_delta;
    v_new_warehouse := COALESCE(v_item.warehouse_quantity, 0) + p_warehouse_delta;
    v_diff := v_new_received - v_item.expected_quantity;

    IF p_zero_confirmed AND v_new_received = 0 THEN
        v_item_status := 'DISCREPANCY';
        v_record_type := 'NO_ARRIVAL_CONFIRMATION';
    ELSIF NOT p_mark_complete AND v_new_received < v_item.expected_quantity THEN
        v_item_status := 'PARTIAL';
        v_record_type := 'PARTIAL_RECEPTION';
    ELSIF v_diff = 0 THEN
        v_item_status := 'EXACT';
        v_record_type := 'PARTIAL_RECEPTION';
    ELSE
        v_item_status := 'DISCREPANCY';
        v_record_type := 'PARTIAL_RECEPTION';
    END IF;

    SELECT COALESCE(jsonb_agg(DISTINCT elem->>'warehouseId'), '[]'::jsonb),
           string_agg(DISTINCT (elem->>'warehouseName' || ': ' || (elem->>'quantity')), ' · ')
    INTO v_wh_ids, v_wh_summary
    FROM jsonb_array_elements(COALESCE(p_allocations, '[]'::jsonb)) elem
    WHERE COALESCE(elem->>'warehouseId', '') <> '';

    INSERT INTO public.reception_movements (
        id, operation_id, invoice_id, invoice_folio, item_id, internal_product_id,
        provider_code, catalog_code1, catalog_code2, invoice_description, master_product_name,
        expected_invoice_quantity, received_quantity, shelf_quantity, warehouse_quantity,
        allocations, warehouse_ids, evidence_photo_ids, box_or_lot_id,
        employee_uid, employee_name, received_at_device_ms, accommodated_at_device_ms,
        record_type, observations, status, organization_id
    ) VALUES (
        v_mov_id, p_operation_id, p_invoice_id, v_inv.folio, p_item_id, v_item.internal_product_id,
        v_item.product_code, v_item.catalog_code1, v_item.catalog_code2, v_item.description, v_item.matched_product_name,
        v_item.expected_quantity, p_received_delta, p_shelf_delta, p_warehouse_delta,
        COALESCE(p_allocations, '[]'::jsonb), v_wh_ids, COALESCE(p_evidence_photo_ids, '[]'::jsonb), p_box_or_lot_id,
        v_actor.id, v_actor.display_name, p_received_at_device_ms, p_accommodated_at_device_ms,
        v_record_type, p_observations, 'CONFIRMED', v_inv.organization_id
    );

    FOR v_alloc IN SELECT * FROM jsonb_array_elements(COALESCE(p_allocations, '[]'::jsonb))
    LOOP
        INSERT INTO public.reception_allocations (
            id, movement_id, invoice_id, item_id, warehouse_id, warehouse_name, quantity,
            box_or_lot_id, evidence_photo_id, evidence_storage_path, organization_id
        ) VALUES (
            'alloc_' || replace(gen_random_uuid()::text, '-', ''),
            v_mov_id, p_invoice_id, p_item_id,
            COALESCE(v_alloc->>'warehouseId', ''),
            COALESCE(v_alloc->>'warehouseName', v_alloc->>'warehouseId', ''),
            COALESCE((v_alloc->>'quantity')::bigint, 0),
            v_alloc->>'boxOrLotId',
            v_alloc->>'evidencePhotoId',
            v_alloc->>'evidenceStoragePath',
            v_inv.organization_id
        );
    END LOOP;

    UPDATE public.invoice_items
    SET status = v_item_status,
        received_quantity = v_new_received,
        shelf_quantity = v_new_shelf,
        warehouse_quantity = v_new_warehouse,
        difference = v_diff,
        movement_count = movement_count + 1,
        zero_confirmed = (p_zero_confirmed AND v_new_received = 0),
        counted_by_uid = v_actor.id,
        counted_by_name = v_actor.display_name,
        counted_at = NOW(),
        observations = COALESCE(NULLIF(TRIM(p_observations), ''), observations),
        warehouse_summary = COALESCE(NULLIF(v_wh_summary, ''), warehouse_summary),
        locked_by_uid = NULL,
        locked_by_name = NULL,
        lock_session_id = NULL,
        lock_expires_at_epoch_ms = NULL,
        last_operation_id = p_operation_id,
        version = version + 1,
        updated_at = NOW()
    WHERE id = p_item_id;

    UPDATE public.count_locks
    SET active = FALSE, updated_at = NOW()
    WHERE invoice_id = p_invoice_id AND item_id = p_item_id AND locked_by_uid = v_actor.id;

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
        1, v_distinct_items, p_received_delta, p_shelf_delta, p_warehouse_delta, v_inv.organization_id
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
            v_actor.id, v_actor.display_name, v_inv.organization_id
        );
    END IF;

    PERFORM public.fn_recompute_invoice_totals(p_invoice_id);

    v_existing_op := jsonb_build_object(
        'movement_id', v_mov_id,
        'operation_id', p_operation_id,
        'item_status', v_item_status,
        'new_received', v_new_received
    );

    INSERT INTO public.operation_ids (operation_id, op_type, actor_uid, invoice_id, result_json)
    VALUES (p_operation_id, 'RECORD_MOVEMENT', v_actor.id, p_invoice_id, v_existing_op);

    RETURN v_existing_op;
END;
$$;

-- 3. Replace fn_approve_correction to guard state, supersede old movements, and record AUTHORIZED_CORRECTION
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
DECLARE
    v_actor public.users%ROWTYPE;
    v_inc public.incidents%ROWTYPE;
    v_inv public.invoices%ROWTYPE;
    v_item public.invoice_items%ROWTYPE;
    v_new_rec BIGINT;
    v_new_shelf BIGINT;
    v_new_wh BIGINT;
    v_diff BIGINT;
    v_new_status TEXT;
    v_first_wh TEXT;
    v_allocs JSONB := '[]'::jsonb;
    v_wh_ids JSONB := '[]'::jsonb;
    v_op_id TEXT := 'cor_' || replace(gen_random_uuid()::text, '-', '');
    v_obs_text TEXT;
    v_now_ms BIGINT := (EXTRACT(EPOCH FROM NOW()) * 1000)::BIGINT;
BEGIN
    IF NOT public.current_staff_is_supervisor_or_admin() THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden resolver correcciones.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid();
    SELECT * INTO v_inc FROM public.incidents WHERE id = p_incident_id FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Incidencia no encontrada.'; END IF;
    IF v_inc.status <> 'OPEN' THEN
        RAISE EXCEPTION 'Esta solicitud ya fue atendida.';
    END IF;

    SELECT * INTO v_inv FROM public.invoices WHERE id = v_inc.invoice_id FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'La factura relacionada ya no existe.'; END IF;
    IF v_inv.status IN ('CLOSED_CLEAN', 'CLOSED_WITH_INCIDENTS', 'CANCELLED') THEN
        RAISE EXCEPTION 'La factura ya fue cerrada; reábrela primero con auditoría.';
    END IF;

    IF p_approve AND v_inc.item_id IS NOT NULL AND v_inc.proposed_received_quantity IS NOT NULL THEN
        SELECT * INTO v_item
        FROM public.invoice_items
        WHERE id = v_inc.item_id AND invoice_id = v_inc.invoice_id
        FOR UPDATE;
        IF NOT FOUND THEN RAISE EXCEPTION 'La partida relacionada ya no existe.'; END IF;

        v_new_rec := GREATEST(0, v_inc.proposed_received_quantity);
        v_new_shelf := GREATEST(0, COALESCE(v_inc.proposed_shelf_quantity, 0));
        IF v_new_shelf > v_new_rec THEN
            RAISE EXCEPTION 'Distribución anaquel/bodega inválida.';
        END IF;
        v_new_wh := v_new_rec - v_new_shelf;
        v_diff := v_new_rec - v_item.expected_quantity;
        v_new_status := CASE WHEN v_new_rec = v_item.expected_quantity THEN 'EXACT' ELSE 'DISCREPANCY' END;
        v_obs_text := LEFT('Corrección autorizada por ' || v_actor.display_name || ': ' || COALESCE(v_inc.reason, ''), 1000);

        SELECT NULLIF(TRIM(elem->>'warehouseId'), '')
        INTO v_first_wh
        FROM public.reception_movements m,
             LATERAL jsonb_array_elements(COALESCE(m.allocations, '[]'::jsonb)) elem
        WHERE m.invoice_id = v_inc.invoice_id
          AND m.item_id = v_inc.item_id
          AND m.status <> 'SUPERSEDED'
          AND COALESCE(elem->>'warehouseId', '') <> ''
        ORDER BY m.created_at ASC
        LIMIT 1;

        v_first_wh := COALESCE(v_first_wh, 'M1');
        IF v_new_wh > 0 THEN
            v_allocs := jsonb_build_array(
                jsonb_build_object(
                    'warehouseId', v_first_wh,
                    'warehouseName', 'Bodega ' || v_first_wh,
                    'quantity', v_new_wh
                )
            );
            v_wh_ids := jsonb_build_array(v_first_wh);
        END IF;

        UPDATE public.reception_movements
        SET status = 'SUPERSEDED', updated_at = NOW()
        WHERE invoice_id = v_inc.invoice_id
          AND item_id = v_inc.item_id
          AND status <> 'SUPERSEDED';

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
            COALESCE(v_inc.reported_by_uid, v_actor.id), COALESCE(NULLIF(v_inc.reported_by_name, ''), v_actor.display_name),
            v_now_ms, v_now_ms,
            'AUTHORIZED_CORRECTION', v_obs_text, v_actor.id, v_actor.display_name, 'CONFIRMED', v_inv.organization_id
        );

        IF v_new_wh > 0 THEN
            INSERT INTO public.reception_allocations (
                id, movement_id, invoice_id, item_id, warehouse_id, warehouse_name, quantity,
                box_or_lot_id, evidence_photo_id, evidence_storage_path, organization_id
            ) VALUES (
                'alloc_' || replace(gen_random_uuid()::text, '-', ''),
                v_op_id, v_inc.invoice_id, v_inc.item_id,
                v_first_wh, 'Bodega ' || v_first_wh, v_new_wh,
                NULL, NULL, NULL, v_inv.organization_id
            );
        END IF;

        UPDATE public.invoice_items
        SET status = v_new_status,
            received_quantity = v_new_rec,
            shelf_quantity = v_new_shelf,
            warehouse_quantity = v_new_wh,
            difference = v_diff,
            movement_count = 1,
            zero_confirmed = (v_new_rec = 0),
            observations = v_obs_text,
            warehouse_summary = CASE WHEN v_new_wh > 0 THEN ('Bodega ' || v_first_wh || ': ' || v_new_wh::text) ELSE NULL END,
            last_operation_id = v_op_id,
            version = version + 1,
            updated_at = NOW()
        WHERE id = v_inc.item_id;
    END IF;

    UPDATE public.incidents
    SET status = CASE WHEN p_approve THEN 'APPROVED' ELSE 'REJECTED' END,
        resolved_by_uid = v_actor.id,
        resolved_by_name = v_actor.display_name,
        resolution_note = COALESCE(NULLIF(TRIM(p_note), ''), CASE WHEN p_approve THEN 'Corrección aplicada.' ELSE 'Rechazada.' END),
        updated_at = NOW()
    WHERE id = p_incident_id
    RETURNING * INTO v_inc;

    IF p_approve AND v_inc.item_id IS NOT NULL THEN
        PERFORM public.fn_recompute_invoice_totals(v_inc.invoice_id);
    END IF;

    RETURN to_jsonb(v_inc);
END;
$$;

-- 4. Fix fn_get_system_health_metrics so admin-users Edge Function (service_role) and direct ADMIN JWT calls both succeed
CREATE OR REPLACE FUNCTION public.fn_get_system_health_metrics()
RETURNS JSONB
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_db_bytes BIGINT;
    v_products BIGINT;
    v_invoices BIGINT;
    v_movements BIGINT;
    v_photos BIGINT;
    v_docs BIGINT;
    v_last_backup JSONB;
    v_catalog_ver BIGINT := 0;
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role'
       AND NOT COALESCE(public.current_staff_is_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo el Administrador puede consultar métricas de sistema.';
    END IF;

    SELECT pg_database_size(current_database()) INTO v_db_bytes;
    SELECT COUNT(*) INTO v_products FROM public.products WHERE organization_id = 'matherram';
    SELECT COUNT(*) INTO v_invoices FROM public.invoices WHERE organization_id = 'matherram';
    SELECT COUNT(*) INTO v_movements FROM public.reception_movements WHERE organization_id = 'matherram';
    SELECT COUNT(*) INTO v_photos FROM public.evidence_photos WHERE organization_id = 'matherram';
    SELECT COUNT(*) INTO v_docs FROM public.invoice_documents WHERE organization_id = 'matherram';
    SELECT COALESCE(current_version, 0) INTO v_catalog_ver FROM public.catalog_versions WHERE id = 'matherram_main';
    SELECT to_jsonb(b) INTO v_last_backup FROM public.backup_manifests b ORDER BY created_at DESC LIMIT 1;

    RETURN jsonb_build_object(
        'db_size_bytes', v_db_bytes,
        'db_free_limit_bytes', 524288000,
        'products_count', v_products,
        'invoices_count', v_invoices,
        'movements_count', v_movements,
        'evidence_photos_count', v_photos,
        'invoice_documents_count', v_docs,
        'catalog_version', v_catalog_ver,
        'last_backup', v_last_backup,
        'measured_at', NOW()
    );
END;
$$;

GRANT EXECUTE ON FUNCTION public.fn_record_reception_movement(TEXT, TEXT, TEXT, BIGINT, BIGINT, BIGINT, JSONB, JSONB, TEXT, TEXT, BOOLEAN, BOOLEAN, BIGINT, BIGINT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_approve_correction(TEXT, BOOLEAN, TEXT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_get_system_health_metrics() TO authenticated, service_role;

NOTIFY pgrst, 'reload schema';
