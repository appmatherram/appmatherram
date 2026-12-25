-- =============================================================================
-- MATHERRAM — Reproducible SQL Verification Suite (Isolated / Transactional)
-- Run ONLY on a local or staging PostgreSQL/Supabase instance where migrations
-- 202612190001 .. 202612250001 have been applied.
-- Wrapped in BEGIN ... ROLLBACK so zero synthetic rows persist and the
-- production catalog (~16,074 public.products) is strictly untouched.
-- Usage:
--   psql "$STAGING_DB_URL" -v ON_ERROR_STOP=1 -f supabase/tests/audit_verification.sql
-- =============================================================================

BEGIN;

-- 1. Read-only sanity checks: catalog preservation, canonical constraints, and privileges
DO $$
DECLARE
    v_public_anon_fns INT := 0;
    v_upsert_overloads INT := 0;
    v_check_def TEXT;
BEGIN
    SELECT COUNT(*) INTO v_public_anon_fns
    FROM pg_proc p
    JOIN pg_namespace n ON n.oid = p.pronamespace
    LEFT JOIN pg_depend d ON d.objid = p.oid AND d.deptype = 'e'
    WHERE n.nspname = 'public'
      AND p.prokind IN ('f', 'p')
      AND d.objid IS NULL
      AND (
          has_function_privilege('anon', p.oid, 'EXECUTE')
          OR has_function_privilege('PUBLIC', p.oid, 'EXECUTE')
      );
    IF v_public_anon_fns > 0 THEN
        RAISE EXCEPTION 'SECURITY ASSERTION FAILED: % functions in public still grant EXECUTE to anon/PUBLIC', v_public_anon_fns;
    END IF;

    SELECT COUNT(*) INTO v_upsert_overloads
    FROM pg_proc p
    JOIN pg_namespace n ON n.oid = p.pronamespace
    WHERE n.nspname = 'public'
      AND p.proname = 'fn_upsert_products_batch_v2';
    IF v_upsert_overloads <> 1 THEN
        RAISE EXCEPTION 'SCHEMA ASSERTION FAILED: expected 1 overload for fn_upsert_products_batch_v2, found %', v_upsert_overloads;
    END IF;

    SELECT pg_get_constraintdef(oid) INTO v_check_def
    FROM pg_constraint
    WHERE conname = 'chk_invoice_items_association_status'
      AND conrelid = 'public.invoice_items'::regclass;
    IF v_check_def IS NULL
       OR v_check_def NOT LIKE '%PENDING%'
       OR v_check_def NOT LIKE '%AUTO_MATCHED%'
       OR v_check_def NOT LIKE '%MANUAL_MATCHED%'
       OR v_check_def NOT LIKE '%DOUBTFUL_MATCH%'
       OR v_check_def NOT LIKE '%INCOMPATIBLE%'
       OR v_check_def NOT LIKE '%NON_INVENTORY%' THEN
        RAISE EXCEPTION 'CONSTRAINT ASSERTION FAILED: chk_invoice_items_association_status invalid: %', COALESCE(v_check_def, '<missing>');
    END IF;
END $$;

-- 2. Synthetic isolated test fixtures (rolled back at end of script)
DO $$
DECLARE
    v_org_id TEXT := 'org_test_audit_' || replace(gen_random_uuid()::text, '-', '');
    v_admin_id UUID := gen_random_uuid();
    v_sup_id UUID := gen_random_uuid();
    v_caps JSONB;
    v_prod_id TEXT := 'prod_test_' || replace(gen_random_uuid()::text, '-', '');
    v_drive_pdf_id TEXT := 'df_pdf_' || replace(gen_random_uuid()::text, '-', '');
    v_drive_xml_id TEXT := 'df_xml_' || replace(gen_random_uuid()::text, '-', '');
    v_drive_ev_id TEXT := 'df_ev_' || replace(gen_random_uuid()::text, '-', '');
    v_inv_id TEXT := 'inv_test_' || replace(gen_random_uuid()::text, '-', '');
    v_item_partial_id TEXT := v_inv_id || '_item_1';
    v_item_incompat_id TEXT := v_inv_id || '_item_2';
    v_dup_res JSONB;
    v_create_res JSONB;
    v_replay_res JSONB;
    v_mov_res JSONB;
    v_shortage_res JSONB;
    v_upsert_res JSONB;
    v_blocked BOOLEAN := FALSE;
BEGIN
    INSERT INTO public.organizations (id, name, active)
    VALUES (v_org_id, 'MATHERRAM Audit Test Org', TRUE);

    INSERT INTO public.warehouses (id, name, organization_id, active)
    VALUES ('M1', 'Bodega M1', v_org_id, TRUE)
    ON CONFLICT DO NOTHING;

    INSERT INTO public.users (id, username, display_name, role, active, status, organization_id)
    VALUES
        (v_admin_id, 'audit_admin_' || left(v_admin_id::text, 8), 'Admin Audit', 'ADMIN', TRUE, 'ACTIVE', v_org_id),
        (v_sup_id, 'audit_sup_' || left(v_sup_id::text, 8), 'Supervisor Audit', 'SUPERVISOR', TRUE, 'ACTIVE', v_org_id);

    -- Impersonate authenticated admin in JWT claims
    PERFORM set_config('request.jwt.claim.sub', v_admin_id::text, TRUE);
    PERFORM set_config('request.jwt.claim.role', 'authenticated', TRUE);

    -- 2A. Backend capabilities RPC must report schema 202612250001
    v_caps := public.fn_get_backend_capabilities();
    IF v_caps->>'schema_version' <> '202612250001'
       OR COALESCE((v_caps->>'supports_definitive_shortage')::boolean, FALSE) IS NOT TRUE
       OR COALESCE((v_caps->>'supports_dual_sha_duplicate_check')::boolean, FALSE) IS NOT TRUE THEN
        RAISE EXCEPTION 'CAPABILITY ASSERTION FAILED: %', v_caps;
    END IF;

    -- 2B. Catalog batch upsert preserves leading zeros and returns persisted_products
    v_upsert_res := public.fn_upsert_products_batch_v2(
        jsonb_build_array(
            jsonb_build_object(
                'internal_product_id', v_prod_id,
                'product_name', 'DESARMADOR PLANO 1/4',
                'original_code1', '00123',
                'original_code2', '75000123',
                'normalized_code1', '00123',
                'normalized_code2', '75000123',
                'unit_of_measure', 'PZA',
                'active', TRUE
            )
        ),
        'audit_batch.xlsx',
        'XLSX',
        'Hoja1',
        1, 1, 0, 0, 0, 0,
        NULL,
        'cbi_audit_' || v_prod_id,
        'sess_audit_' || v_prod_id
    );
    IF jsonb_array_length(COALESCE(v_upsert_res->'persisted_products', '[]'::jsonb)) <> 1
       OR (v_upsert_res->'persisted_products'->0->>'original_code1') <> '00123' THEN
        RAISE EXCEPTION 'CATALOG UPSERT ASSERTION FAILED: %', v_upsert_res;
    END IF;

    -- 2C. Seed real drive_files metadata rows
    INSERT INTO public.drive_files (id, drive_file_id, category, storage_path, mime_type, byte_size, organization_id)
    VALUES
        (v_drive_pdf_id, 'gdf_pdf_' || v_drive_pdf_id, 'FACTURA_PDF', 'drive://' || v_drive_pdf_id, 'application/pdf', 1024, v_org_id),
        (v_drive_xml_id, 'gdf_xml_' || v_drive_xml_id, 'FACTURA_XML', 'drive://' || v_drive_xml_id, 'application/xml', 512, v_org_id),
        (v_drive_ev_id,  'gdf_ev_' || v_drive_ev_id,   'EVIDENCIA_FOTO', 'drive://' || v_drive_ev_id, 'image/jpeg', 2048, v_org_id);

    -- 2D. Create invoice in PENDING_VALIDATION containing one INCOMPATIBLE item (allowed in validation, blocked for reception)
    v_create_res := public.fn_create_invoice_with_items(
        jsonb_build_object(
            'id', v_inv_id,
            'folio', 'F-AUD-100',
            'supplier_name', 'PROVEEDOR AUDITORIA',
            'supplier_rfc', 'PAU010101AAA',
            'source_type', 'PDF_AND_XML',
            'file_sha256', repeat('a', 64),
            'xml_sha256', repeat('b', 64),
            'drive_pdf_file_id', v_drive_pdf_id,
            'drive_xml_file_id', v_drive_xml_id,
            'storage_pdf_path', 'drive://' || v_drive_pdf_id,
            'storage_xml_path', 'drive://' || v_drive_xml_id,
            'status', 'PENDING_VALIDATION'
        ),
        jsonb_build_array(
            jsonb_build_object(
                'id', v_item_partial_id,
                'line_number', 1,
                'product_code', '00123',
                'description', 'DESARMADOR PLANO 1/4',
                'expected_quantity', 100,
                'internal_product_id', v_prod_id,
                'association_status', 'AUTO_MATCHED'
            ),
            jsonb_build_object(
                'id', v_item_incompat_id,
                'line_number', 2,
                'product_code', '99999',
                'description', 'LLAVE STILSON 24 PULGADAS',
                'expected_quantity', 10,
                'internal_product_id', NULL,
                'association_status', 'INCOMPATIBLE'
            )
        ),
        '[]'::jsonb,
        NULL,
        'op_create_' || v_inv_id
    );

    -- Replay with same operation_id must succeed idempotently
    v_replay_res := public.fn_create_invoice_with_items(
        jsonb_build_object(
            'id', v_inv_id,
            'folio', 'F-AUD-100',
            'supplier_name', 'PROVEEDOR AUDITORIA',
            'supplier_rfc', 'PAU010101AAA',
            'source_type', 'PDF_AND_XML',
            'file_sha256', repeat('a', 64),
            'xml_sha256', repeat('b', 64),
            'drive_pdf_file_id', v_drive_pdf_id,
            'drive_xml_file_id', v_drive_xml_id,
            'storage_pdf_path', 'drive://' || v_drive_pdf_id,
            'storage_xml_path', 'drive://' || v_drive_xml_id,
            'status', 'PENDING_VALIDATION'
        ),
        jsonb_build_array(
            jsonb_build_object(
                'id', v_item_partial_id,
                'line_number', 1,
                'product_code', '00123',
                'description', 'DESARMADOR PLANO 1/4',
                'expected_quantity', 100,
                'internal_product_id', v_prod_id,
                'association_status', 'AUTO_MATCHED'
            ),
            jsonb_build_object(
                'id', v_item_incompat_id,
                'line_number', 2,
                'product_code', '99999',
                'description', 'LLAVE STILSON 24 PULGADAS',
                'expected_quantity', 10,
                'internal_product_id', NULL,
                'association_status', 'INCOMPATIBLE'
            )
        ),
        '[]'::jsonb,
        NULL,
        'op_create_' || v_inv_id
    );
    IF COALESCE((v_replay_res->>'idempotent_replay')::boolean, FALSE) IS NOT TRUE THEN
        RAISE EXCEPTION 'IDEMPOTENCY ASSERTION FAILED on fn_create_invoice_with_items replay';
    END IF;

    -- Dual SHA-256 check: matching ONLY xml_sha256 must detect CONFIRMED_DUPLICATE
    v_dup_res := public.fn_check_invoice_duplicate(repeat('c', 64), NULL, NULL, NULL, NULL, NULL, repeat('b', 64));
    IF v_dup_res->>'status' <> 'CONFIRMED_DUPLICATE' OR v_dup_res->>'match_reason' <> 'XML_SHA256' THEN
        RAISE EXCEPTION 'DUPLICATE CHECK ASSERTION FAILED: %', v_dup_res;
    END IF;

    -- Approving invoice with INCOMPATIBLE item MUST fail
    v_blocked := FALSE;
    BEGIN
        PERFORM public.fn_approve_pending_invoice(v_inv_id);
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM LIKE '%INCOMPATIBLE_ASSOCIATION_BLOCKED%' THEN
            v_blocked := TRUE;
        ELSE
            RAISE;
        END IF;
    END;
    IF NOT v_blocked THEN
        RAISE EXCEPTION 'ASSOCIATION ASSERTION FAILED: fn_approve_pending_invoice allowed INCOMPATIBLE item';
    END IF;

    -- Attempting INCOMPATIBLE override MUST fail
    v_blocked := FALSE;
    BEGIN
        PERFORM public.fn_update_invoice_item_association(v_inv_id, v_item_incompat_id, v_prod_id, NULL, NULL, NULL, 'INCOMPATIBLE_OVERRIDDEN', 'force');
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM LIKE '%INCOMPATIBLE_ASSOCIATION_BLOCKED%' THEN
            v_blocked := TRUE;
        ELSE
            RAISE;
        END IF;
    END;
    IF NOT v_blocked THEN
        RAISE EXCEPTION 'ASSOCIATION ASSERTION FAILED: INCOMPATIBLE_OVERRIDDEN was not blocked';
    END IF;

    -- Mark incompatible item as NON_INVENTORY and approve pending invoice
    PERFORM public.fn_update_invoice_item_association(v_inv_id, v_item_incompat_id, NULL, NULL, NULL, NULL, 'NON_INVENTORY', 'No inventariable en auditoría');
    PERFORM public.fn_approve_pending_invoice(v_inv_id);

    -- 2E. Evidence without real drive_files row MUST be rejected (no silent NULL conversion)
    v_blocked := FALSE;
    BEGIN
        PERFORM public.fn_record_reception_movement_v2(
            'op_bad_ev_' || v_inv_id,
            v_inv_id,
            v_item_partial_id,
            50, 0, 50,
            jsonb_build_array(jsonb_build_object('warehouseId', 'M1', 'quantity', 50, 'evidencePhotoId', 'ph_bad')),
            '["ph_bad"]'::jsonb,
            NULL,
            NULL,
            FALSE,
            FALSE,
            0, 0,
            'sess_audit_1',
            jsonb_build_array(jsonb_build_object('photoId', 'ph_bad', 'storagePath', 'drive://nonexistent_drive_row', 'driveFileRowId', 'nonexistent_drive_row', 'warehouseId', 'M1', 'storedQuantity', 50))
        );
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM LIKE '%EVIDENCE_DRIVE_FILE_REQUIRED%' THEN
            v_blocked := TRUE;
        ELSE
            RAISE;
        END IF;
    END;
    IF NOT v_blocked THEN
        RAISE EXCEPTION 'EVIDENCE ASSERTION FAILED: nonexistent drive_file_id was not rejected';
    END IF;

    -- 2F. Record 95/100 partial movement with real Drive evidence -> PARTIAL status
    v_mov_res := public.fn_record_reception_movement_v2(
        'op_mov_95_' || v_inv_id,
        v_inv_id,
        v_item_partial_id,
        95, 95, 0,
        '[]'::jsonb,
        '["ph_real_95"]'::jsonb,
        NULL,
        'Llegaron 95 piezas de 100',
        FALSE,
        FALSE,
        0, 0,
        'sess_audit_1',
        jsonb_build_array(jsonb_build_object('photoId', 'ph_real_95', 'storagePath', 'drive://' || v_drive_ev_id, 'driveFileRowId', v_drive_ev_id, 'warehouseId', 'M1', 'storedQuantity', 0))
    );
    IF v_mov_res->>'item_status' <> 'PARTIAL' THEN
        RAISE EXCEPTION 'PARTIAL RECEPTION ASSERTION FAILED: expected PARTIAL, got %', v_mov_res;
    END IF;

    -- Finish participant, then confirm fn_close_reception REJECTS open PARTIAL item
    PERFORM public.fn_finish_my_participation(v_inv_id);
    v_blocked := FALSE;
    BEGIN
        PERFORM public.fn_close_reception(v_inv_id, 'Intento con partida parcial');
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM LIKE '%partidas pendientes o parciales%' THEN
            v_blocked := TRUE;
        ELSE
            RAISE;
        END IF;
    END;
    IF NOT v_blocked THEN
        RAISE EXCEPTION 'CLOSURE ASSERTION FAILED: fn_close_reception allowed open PARTIAL item';
    END IF;

    -- 2G. Explicit transactional definitive shortage finalization (95/100 -> DISCREPANCY without altering received=95)
    v_shortage_res := public.fn_finalize_item_shortage(
        'op_shortage_' || v_inv_id,
        v_inv_id,
        v_item_partial_id,
        'Proveedor confirmó faltante de 5 piezas',
        'sess_audit_1'
    );
    IF v_shortage_res->>'item_status' <> 'DISCREPANCY'
       OR (v_shortage_res->>'received_quantity')::bigint <> 95
       OR (v_shortage_res->>'shortage_quantity')::bigint <> 5 THEN
        RAISE EXCEPTION 'SHORTAGE FINALIZATION ASSERTION FAILED: %', v_shortage_res;
    END IF;

    -- Conflicting payload with same operation_id MUST raise IDEMPOTENCY_CONFLICT
    v_blocked := FALSE;
    BEGIN
        PERFORM public.fn_finalize_item_shortage(
            'op_shortage_' || v_inv_id,
            v_inv_id,
            v_item_partial_id,
            'Motivo alterado que debe fallar',
            'sess_audit_1'
        );
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM LIKE '%IDEMPOTENCY_CONFLICT%' THEN
            v_blocked := TRUE;
        ELSE
            RAISE;
        END IF;
    END;
    IF NOT v_blocked THEN
        RAISE EXCEPTION 'IDEMPOTENCY CONFLICT ASSERTION FAILED on fn_finalize_item_shortage';
    END IF;

    -- 2H. Multi-device sync heartbeat gate blocks closure when another device has pending offline ops
    PERFORM public.fn_report_device_sync_status(
        'sess_other_device',
        1,
        0,
        jsonb_build_array(v_inv_id),
        NULL
    );
    v_blocked := FALSE;
    BEGIN
        PERFORM public.fn_close_reception(v_inv_id, 'Intento con cola en otro dispositivo');
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM LIKE '%MULTI_DEVICE_SYNC_PENDING%' THEN
            v_blocked := TRUE;
        ELSE
            RAISE;
        END IF;
    END;
    IF NOT v_blocked THEN
        RAISE EXCEPTION 'HEARTBEAT GATE ASSERTION FAILED: MULTI_DEVICE_SYNC_PENDING not enforced';
    END IF;

    -- Clear other device heartbeat and close reception cleanly as CLOSED_WITH_INCIDENTS
    PERFORM public.fn_report_device_sync_status('sess_other_device', 0, 0, '[]'::jsonb, NULL);
    IF (public.fn_close_reception(v_inv_id, 'Cierre con faltante definitivo confirmado'))->>'status' <> 'CLOSED_WITH_INCIDENTS' THEN
        RAISE EXCEPTION 'CLOSURE STATUS ASSERTION FAILED: expected CLOSED_WITH_INCIDENTS';
    END IF;
END $$;

ROLLBACK;
