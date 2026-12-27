-- =============================================================================
-- MATHERRAM — Reproducible SQL Verification Suite (Isolated / Transactional)
-- Run ONLY on a local or staging PostgreSQL/Supabase instance where migrations
-- 202612190001 .. 202612260001 have been applied.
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
    v_upsert_17_ok BOOLEAN := FALSE;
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
          OR has_function_privilege('public', p.oid, 'EXECUTE')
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

    SELECT EXISTS (
        SELECT 1
        FROM pg_proc p
        JOIN pg_namespace n ON n.oid = p.pronamespace
        WHERE n.nspname = 'public'
          AND p.proname = 'fn_upsert_products_batch_v2'
          AND p.pronargs = 17
    ) INTO v_upsert_17_ok;
    IF NOT v_upsert_17_ok THEN
        RAISE EXCEPTION 'SCHEMA ASSERTION FAILED: fn_upsert_products_batch_v2 must have 17 parameters';
    END IF;

    IF EXISTS (
        SELECT 1
        FROM pg_proc p
        JOIN pg_namespace n ON n.oid = p.pronamespace
        LEFT JOIN pg_depend d ON d.objid = p.oid AND d.deptype = 'e'
        WHERE n.nspname = 'public'
          AND p.prokind IN ('f', 'p')
          AND d.objid IS NULL
        GROUP BY p.proname
        HAVING COUNT(*) > 1
    ) THEN
        RAISE EXCEPTION 'SCHEMA ASSERTION FAILED: duplicate function overload(s) detected in public schema';
    END IF;

    IF NOT EXISTS (
        SELECT 1
        FROM pg_constraint
        WHERE conrelid = 'public.warehouses'::regclass
          AND conname = 'warehouses_org_number_key'
    ) THEN
        RAISE EXCEPTION 'SCHEMA ASSERTION FAILED: missing warehouses_org_number_key unique constraint';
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

-- 2. Synthetic isolated test fixtures (strictly rolled back at end of script)
DO $$
DECLARE
    v_main_org_id TEXT := 'matherram';
    v_other_org_id TEXT := 'org_test_other_' || replace(gen_random_uuid()::text, '-', '');
    v_admin_id UUID := gen_random_uuid();
    v_sup_id UUID := gen_random_uuid();
    v_emp_id UUID := gen_random_uuid();
    v_pending_id UUID := gen_random_uuid();
    v_other_admin_id UUID := gen_random_uuid();
    v_caps JSONB;
    v_prod_id TEXT := 'prod_test_' || replace(gen_random_uuid()::text, '-', '');
    v_prod_2_id TEXT := 'prod_test2_' || replace(gen_random_uuid()::text, '-', '');
    v_drive_pdf_id TEXT := 'df_pdf_' || replace(gen_random_uuid()::text, '-', '');
    v_drive_xml_id TEXT := 'df_xml_' || replace(gen_random_uuid()::text, '-', '');
    v_drive_ev_id TEXT := 'df_ev_' || replace(gen_random_uuid()::text, '-', '');
    v_drive_task_ev_id TEXT := 'df_tev_' || replace(gen_random_uuid()::text, '-', '');
    v_drive_other_inv_ev_id TEXT := 'df_oev_' || replace(gen_random_uuid()::text, '-', '');
    v_ev_sha TEXT := repeat('d', 64);
    v_file_sha TEXT := repeat('f', 64);
    v_inv_id TEXT := 'inv_test_' || replace(gen_random_uuid()::text, '-', '');
    v_item_partial_id TEXT := v_inv_id || '_item_1';
    v_item_incompat_id TEXT := v_inv_id || '_item_2';
    v_item_reuse_id TEXT := v_inv_id || '_item_3';
    v_dup_res JSONB;
    v_create_res JSONB;
    v_replay_res JSONB;
    v_mov_res JSONB;
    v_shortage_res JSONB;
    v_upsert_c0 JSONB;
    v_upsert_c0_replay JSONB;
    v_upsert_c1 JSONB;
    v_sess_status JSONB;
    v_batch_status TEXT;
    v_stored_code1 TEXT;
    v_compat_ok JSONB;
    v_compat_bad JSONB;
    v_blockers JSONB;
    v_cleanup_check JSONB;
    v_protected_check BOOLEAN := FALSE;
    v_rls_count INT := 0;
    v_blocked BOOLEAN := FALSE;
    v_sess_import TEXT := 'sess_imp_' || replace(gen_random_uuid()::text, '-', '');
    v_scale_sess TEXT := 'sess_scale16k_' || replace(gen_random_uuid()::text, '-', '');
    v_scale_batch JSONB;
    v_chunk_idx INT;
BEGIN
    -- Real schema columns: organizations(id, name), warehouses(id, warehouse_number, display_name, active, organization_id)
    INSERT INTO public.organizations (id, name)
    VALUES (v_main_org_id, 'MATHERRAM Ferretería')
    ON CONFLICT (id) DO NOTHING;

    INSERT INTO public.organizations (id, name)
    VALUES (v_other_org_id, 'Otra Organización Aislada');

    INSERT INTO public.warehouses (id, warehouse_number, display_name, active, organization_id)
    VALUES ('M1', 1, 'Bodega M1', TRUE, v_main_org_id)
    ON CONFLICT (id) DO NOTHING;

    INSERT INTO public.warehouses (id, warehouse_number, display_name, active, organization_id)
    VALUES ('M_OTHER_' || left(v_other_org_id, 12), 1, 'Bodega M1 Otra Org', TRUE, v_other_org_id);

    INSERT INTO auth.users (id, email)
    VALUES
        (v_admin_id, 'audit_admin_' || left(v_admin_id::text, 8) || '@matherram.test'),
        (v_sup_id, 'audit_sup_' || left(v_sup_id::text, 8) || '@matherram.test'),
        (v_emp_id, 'audit_emp_' || left(v_emp_id::text, 8) || '@matherram.test'),
        (v_pending_id, 'audit_pend_' || left(v_pending_id::text, 8) || '@matherram.test'),
        (v_other_admin_id, 'audit_oth_' || left(v_other_admin_id::text, 8) || '@matherram.test')
    ON CONFLICT (id) DO NOTHING;

    INSERT INTO public.users (id, username, display_name, role, active, status, organization_id)
    VALUES
        (v_admin_id, 'audit_admin_' || left(v_admin_id::text, 8), 'Admin Audit', 'ADMIN', TRUE, 'ACTIVE', v_main_org_id),
        (v_sup_id, 'audit_sup_' || left(v_sup_id::text, 8), 'Supervisor Audit', 'SUPERVISOR', TRUE, 'ACTIVE', v_main_org_id),
        (v_emp_id, 'audit_emp_' || left(v_emp_id::text, 8), 'Empleado Audit', 'EMPLOYEE', TRUE, 'ACTIVE', v_main_org_id),
        (v_pending_id, 'audit_pend_' || left(v_pending_id::text, 8), 'Pendiente Audit', 'EMPLOYEE', FALSE, 'PENDING_AUTHORIZATION', v_main_org_id),
        (v_other_admin_id, 'audit_oth_' || left(v_other_admin_id::text, 8), 'Other Org Admin', 'ADMIN', TRUE, 'ACTIVE', v_other_org_id);

    -- Impersonate authenticated admin in JWT claims
    PERFORM set_config('request.jwt.claim.sub', v_admin_id::text, TRUE);
    PERFORM set_config('request.jwt.claim.role', 'authenticated', TRUE);

    -- 2A. Backend capabilities RPC must report schema 202612260002 & all flags
    v_caps := public.fn_get_backend_capabilities();
    IF v_caps->>'schema_version' <> '202612260002'
       OR COALESCE((v_caps->>'supports_definitive_shortage')::boolean, FALSE) IS NOT TRUE
       OR COALESCE((v_caps->>'supports_dual_sha_duplicate_check')::boolean, FALSE) IS NOT TRUE
       OR COALESCE((v_caps->>'supports_chunk_manifest_import')::boolean, FALSE) IS NOT TRUE
       OR COALESCE((v_caps->>'supports_compact_batch_response')::boolean, FALSE) IS NOT TRUE
       OR COALESCE((v_caps->>'supports_server_compatibility_check')::boolean, FALSE) IS NOT TRUE
       OR COALESCE((v_caps->>'supports_admin_unrecoverable_device')::boolean, FALSE) IS NOT TRUE
       OR COALESCE((v_caps->>'supports_strict_evidence_category')::boolean, FALSE) IS NOT TRUE
       OR COALESCE((v_caps->>'supports_invoice_pagination')::boolean, FALSE) IS NOT TRUE
       OR COALESCE((v_caps->>'supports_operation_status_check')::boolean, FALSE) IS NOT TRUE
       OR COALESCE((v_caps->>'supports_per_invoice_device_override')::boolean, FALSE) IS NOT TRUE
       OR COALESCE((v_caps->>'supports_scoped_backups')::boolean, FALSE) IS NOT TRUE THEN
        RAISE EXCEPTION 'CAPABILITY ASSERTION FAILED: %', v_caps;
    END IF;

    -- 2B. Multi-chunk catalog import: consistent metadata, IN_PROGRESS -> COMPLETED, compact response, retry idempotency, conflict rejection, leading zeros
    v_upsert_c0 := public.fn_upsert_products_batch_v2(
        jsonb_build_array(
            jsonb_build_object(
                'internal_product_id', v_prod_id,
                'product_name', 'DESARMADOR PLANO 1/4 TRUPER',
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
        2, 2, 0, 0, 0, 0,
        NULL,
        'cbi_c0_' || v_sess_import,
        v_sess_import,
        0, 2, FALSE,
        v_file_sha
    );

    IF v_upsert_c0 ? 'persisted_products' THEN
        RAISE EXCEPTION 'STORAGE ASSERTION FAILED: fn_upsert_products_batch_v2 must NOT return persisted_products';
    END IF;
    IF v_upsert_c0->>'import_status' <> 'IN_PROGRESS'
       OR (v_upsert_c0->>'chunks_committed')::int <> 1 THEN
        RAISE EXCEPTION 'IMPORT CHUNK 0 ASSERTION FAILED: %', v_upsert_c0;
    END IF;

    v_sess_status := public.fn_get_import_session_status(v_sess_import);
    IF COALESCE((v_sess_status->>'found')::boolean, FALSE) IS NOT TRUE
       OR v_sess_status->>'import_status' <> 'IN_PROGRESS'
       OR (v_sess_status->>'chunks_committed')::int <> 1 THEN
        RAISE EXCEPTION 'IMPORT STATUS RPC FAILED mid-session: %', v_sess_status;
    END IF;

    -- Retry chunk 0 with identical payload must replay idempotently without incrementing counts
    v_upsert_c0_replay := public.fn_upsert_products_batch_v2(
        jsonb_build_array(
            jsonb_build_object(
                'internal_product_id', v_prod_id,
                'product_name', 'DESARMADOR PLANO 1/4 TRUPER',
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
        2, 2, 0, 0, 0, 0,
        NULL,
        'cbi_c0_' || v_sess_import,
        v_sess_import,
        0, 2, FALSE,
        v_file_sha
    );
    IF COALESCE((v_upsert_c0_replay->>'idempotent_replay')::boolean, FALSE) IS NOT TRUE THEN
        RAISE EXCEPTION 'IMPORT RETRY IDEMPOTENCY FAILED: %', v_upsert_c0_replay;
    END IF;

    -- Mixing another file/total/sha256 into the same import_session_id MUST fail with IMPORT_SESSION_CONFLICT
    v_blocked := FALSE;
    BEGIN
        PERFORM public.fn_upsert_products_batch_v2(
            jsonb_build_array(
                jsonb_build_object(
                    'internal_product_id', v_prod_2_id,
                    'product_name', 'OTRO PRODUCTO',
                    'original_code1', '00045',
                    'original_code2', '75000045',
                    'normalized_code1', '00045',
                    'normalized_code2', '75000045',
                    'unit_of_measure', 'PZA',
                    'active', TRUE
                )
            ),
            'otro_archivo.xlsx',
            'XLSX',
            'Hoja1',
            999, 999, 0, 0, 0, 0,
            NULL,
            'cbi_badmix_' || v_sess_import,
            v_sess_import,
            1, 2, TRUE,
            repeat('e', 64)
        );
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM LIKE '%IMPORT_SESSION_CONFLICT%' THEN
            v_blocked := TRUE;
        ELSE
            RAISE;
        END IF;
    END;
    IF NOT v_blocked THEN
        RAISE EXCEPTION 'IMPORT SESSION CONFLICT ASSERTION FAILED: mixed file headers were allowed';
    END IF;

    -- Final chunk 1 completes session cleanly
    v_upsert_c1 := public.fn_upsert_products_batch_v2(
        jsonb_build_array(
            jsonb_build_object(
                'internal_product_id', v_prod_2_id,
                'product_name', 'DESARMADOR PHILLIPS #2 TRUPER',
                'original_code1', '00045',
                'original_code2', '75000045',
                'normalized_code1', '00045',
                'normalized_code2', '75000045',
                'unit_of_measure', 'PZA',
                'active', TRUE
            )
        ),
        'audit_batch.xlsx',
        'XLSX',
        'Hoja1',
        2, 2, 0, 0, 0, 0,
        NULL,
        'cbi_c1_' || v_sess_import,
        v_sess_import,
        1, 2, TRUE,
        v_file_sha
    );
    IF v_upsert_c1->>'import_status' <> 'COMPLETED'
       OR (v_upsert_c1->>'chunks_committed')::int <> 2 THEN
        RAISE EXCEPTION 'IMPORT FINAL CHUNK FAILED: %', v_upsert_c1;
    END IF;

    SELECT original_code1 INTO v_stored_code1 FROM public.products WHERE internal_product_id = v_prod_id;
    IF v_stored_code1 <> '00123' THEN
        RAISE EXCEPTION 'LEADING ZERO ASSERTION FAILED: expected 00123, got %', v_stored_code1;
    END IF;

    SELECT import_status INTO v_batch_status
    FROM public.inventory_import_batches
    WHERE organization_id = v_main_org_id AND import_session_id = v_sess_import;
    IF v_batch_status <> 'COMPLETED' THEN
        RAISE EXCEPTION 'IMPORT BATCH TABLE ASSERTION FAILED: status=%', v_batch_status;
    END IF;

    IF EXISTS (
        SELECT 1
        FROM public.catalog_batch_idempotency
        WHERE organization_id = v_main_org_id
          AND client_batch_id IN ('cbi_c0_' || v_sess_import, 'cbi_c1_' || v_sess_import)
          AND (result_json ? 'persisted_products')
    ) THEN
        RAISE EXCEPTION 'STORAGE ASSERTION FAILED: catalog_batch_idempotency stored persisted_products';
    END IF;

    -- Real 16,000-product chunked stress test (40 chunks x 400 rows = 16,000 synthetic products, rolled back cleanly)
    FOR v_chunk_idx IN 0..39 LOOP
        SELECT jsonb_agg(
            jsonb_build_object(
                'internal_product_id', 'scale_' || v_scale_sess || '_' || LPAD(n::text, 5, '0'),
                'product_name', 'PRODUCTO ESCALA AUDITORIA ' || LPAD(n::text, 5, '0'),
                'original_code1', LPAD(n::text, 5, '0'),
                'original_code2', '750100' || LPAD(n::text, 7, '0'),
                'normalized_code1', LPAD(n::text, 5, '0'),
                'normalized_code2', '750100' || LPAD(n::text, 7, '0'),
                'unit_of_measure', 'PZA',
                'active', TRUE
            )
        )
        INTO v_scale_batch
        FROM generate_series(v_chunk_idx * 400 + 1, (v_chunk_idx + 1) * 400) AS n;

        PERFORM public.fn_upsert_products_batch_v2(
            v_scale_batch,
            'scale_16000.csv',
            'CSV',
            'Catalogo',
            16000, 16000, 0, 0, 0, 0,
            NULL,
            'cbi_scale_' || v_scale_sess || '_' || v_chunk_idx,
            v_scale_sess,
            v_chunk_idx, 40, (v_chunk_idx = 39),
            repeat('a', 64)
        );
    END LOOP;
    SELECT import_status INTO v_batch_status
    FROM public.inventory_import_batches
    WHERE organization_id = v_main_org_id AND import_session_id = v_scale_sess;
    IF v_batch_status <> 'COMPLETED' THEN
        RAISE EXCEPTION '16K BULK IMPORT SCALE TEST FAILED: status=%', v_batch_status;
    END IF;

    -- 2C. Deterministic server compatibility evaluation
    v_compat_ok := public.fn_evaluate_product_compatibility_sql('DESARMADOR PLANO 1/4 TRUPER', '00123', v_prod_id, '{}'::jsonb);
    v_compat_bad := public.fn_evaluate_product_compatibility_sql('LLAVE STILSON 24 PULGADAS', '99999', v_prod_id, '{}'::jsonb);
    IF COALESCE(v_compat_ok->>'status', '') <> 'COMPATIBLE'
       OR COALESCE(v_compat_bad->>'status', '') <> 'INCOMPATIBLE' THEN
        RAISE EXCEPTION 'COMPATIBILITY VALIDATOR FAILED: ok=%, bad=%', v_compat_ok, v_compat_bad;
    END IF;

    -- 2D. Seed real drive_files metadata rows with required non-null columns & realistic paths
    INSERT INTO public.drive_files (
        id, drive_file_id, drive_folder_id, folder_path, file_name,
        mime_type, byte_size, sha256_hash, category, invoice_id, organization_id
    ) VALUES
        (v_drive_pdf_id, 'gdf_pdf_' || v_drive_pdf_id, 'fold_fac_' || v_inv_id, 'MATHERRAM/Facturas/F-AUD-100', 'F-AUD-100.pdf', 'application/pdf', 1024, repeat('a', 64), 'FACTURA_PDF', v_inv_id, v_main_org_id),
        (v_drive_xml_id, 'gdf_xml_' || v_drive_xml_id, 'fold_fac_' || v_inv_id, 'MATHERRAM/Facturas/F-AUD-100', 'F-AUD-100.xml', 'application/xml', 512, repeat('b', 64), 'FACTURA_XML', v_inv_id, v_main_org_id),
        (v_drive_ev_id,  'gdf_ev_' || v_drive_ev_id,   'fold_ev_' || v_inv_id,  'MATHERRAM/Evidencias/F-AUD-100', 'evidencia_1.jpg', 'image/jpeg', 2048, v_ev_sha, 'EVIDENCIA_FOTO', v_inv_id, v_main_org_id),
        (v_drive_task_ev_id, 'gdf_tev_' || v_drive_task_ev_id, 'fold_tsk_1', 'MATHERRAM/Tareas/T-AUD-1', 'tarea_1.jpg', 'image/jpeg', 2048, repeat('c', 64), 'TAREA_EVIDENCIA', NULL, v_main_org_id),
        (v_drive_other_inv_ev_id, 'gdf_oev_' || v_drive_other_inv_ev_id, 'fold_ev_other', 'MATHERRAM/Evidencias/OTRA', 'otra.jpg', 'image/jpeg', 2048, repeat('e', 64), 'EVIDENCIA_FOTO', 'inv_otra_distinta', v_main_org_id);

    -- Creating an already-PENDING_RECEPTION invoice with an INCOMPATIBLE item must fail on server
    v_blocked := FALSE;
    BEGIN
        PERFORM public.fn_create_invoice_with_items(
            jsonb_build_object(
                'id', 'inv_bad_' || replace(gen_random_uuid()::text, '-', ''),
                'folio', 'F-BAD-COMPAT',
                'supplier_name', 'PROVEEDOR AUDITORIA',
                'supplier_rfc', 'PAU010101AAA',
                'source_type', 'PDF_AND_XML',
                'file_sha256', repeat('1', 64),
                'xml_sha256', repeat('2', 64),
                'drive_pdf_file_id', v_drive_pdf_id,
                'drive_xml_file_id', v_drive_xml_id,
                'storage_pdf_path', 'drive://' || v_drive_pdf_id,
                'storage_xml_path', 'drive://' || v_drive_xml_id,
                'status', 'PENDING_RECEPTION'
            ),
            jsonb_build_array(
                jsonb_build_object(
                    'id', 'inv_bad_item_1',
                    'line_number', 1,
                    'product_code', '99999',
                    'description', 'LLAVE STILSON 24 PULGADAS',
                    'expected_quantity', 5,
                    'internal_product_id', v_prod_id,
                    'association_status', 'MANUAL_MATCHED'
                )
            ),
            '[]'::jsonb,
            NULL,
            'op_bad_compat_' || v_inv_id
        );
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM LIKE '%INCOMPATIBLE_ASSOCIATION_BLOCKED%' THEN
            v_blocked := TRUE;
        ELSE
            RAISE;
        END IF;
    END;
    IF NOT v_blocked THEN
        RAISE EXCEPTION 'SERVER COMPATIBILITY ASSERTION FAILED: incompatible item allowed on intake';
    END IF;

    -- 2E. Create valid invoice in PENDING_VALIDATION containing an unresolved INCOMPATIBLE item + second compatible item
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
                'description', 'DESARMADOR PLANO 1/4 TRUPER',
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
            ),
            jsonb_build_object(
                'id', v_item_reuse_id,
                'line_number', 3,
                'product_code', '00045',
                'description', 'DESARMADOR PHILLIPS #2 TRUPER',
                'expected_quantity', 10,
                'internal_product_id', v_prod_2_id,
                'association_status', 'AUTO_MATCHED'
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
                'description', 'DESARMADOR PLANO 1/4 TRUPER',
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
            ),
            jsonb_build_object(
                'id', v_item_reuse_id,
                'line_number', 3,
                'product_code', '00045',
                'description', 'DESARMADOR PHILLIPS #2 TRUPER',
                'expected_quantity', 10,
                'internal_product_id', v_prod_2_id,
                'association_status', 'AUTO_MATCHED'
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

    -- Associating incompatible product manually MUST also fail via fn_evaluate_product_compatibility_sql
    v_blocked := FALSE;
    BEGIN
        PERFORM public.fn_update_invoice_item_association(v_inv_id, v_item_incompat_id, v_prod_id, NULL, NULL, NULL, 'MANUAL_MATCHED', 'Intentar producto incompatible');
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM LIKE '%INCOMPATIBLE_ASSOCIATION_BLOCKED%' THEN
            v_blocked := TRUE;
        ELSE
            RAISE;
        END IF;
    END;
    IF NOT v_blocked THEN
        RAISE EXCEPTION 'ASSOCIATION ASSERTION FAILED: server allowed associating incompatible product';
    END IF;

    -- Mark incompatible item as NON_INVENTORY and approve pending invoice
    PERFORM public.fn_update_invoice_item_association(v_inv_id, v_item_incompat_id, NULL, NULL, NULL, NULL, 'NON_INVENTORY', 'No inventariable en auditoría');
    PERFORM public.fn_approve_pending_invoice(v_inv_id);

    -- 2F. Strict Evidence Enforcement Tests
    -- (a) Nonexistent drive_file_id MUST be rejected
    v_blocked := FALSE;
    BEGIN
        PERFORM public.fn_record_reception_movement_v2(
            'op_bad_ev_1_' || v_inv_id,
            v_inv_id, v_item_partial_id, 50, 0, 50,
            jsonb_build_array(jsonb_build_object('warehouseId', 'M1', 'quantity', 50, 'evidencePhotoId', 'ph_bad_1')),
            '["ph_bad_1"]'::jsonb, NULL, NULL, FALSE, FALSE, 0, 0, 'sess_audit_1',
            jsonb_build_array(jsonb_build_object('photoId', 'ph_bad_1', 'storagePath', 'drive://nonexistent_drive_row', 'driveFileRowId', 'nonexistent_drive_row', 'warehouseId', 'M1', 'storedQuantity', 50))
        );
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM LIKE '%EVIDENCE_DRIVE_FILE_REQUIRED%' THEN v_blocked := TRUE; ELSE RAISE; END IF;
    END;
    IF NOT v_blocked THEN RAISE EXCEPTION 'EVIDENCE ASSERTION FAILED: nonexistent drive_file_id allowed'; END IF;

    -- (b) TAREA_EVIDENCIA category MUST be rejected
    v_blocked := FALSE;
    BEGIN
        PERFORM public.fn_record_reception_movement_v2(
            'op_bad_ev_2_' || v_inv_id,
            v_inv_id, v_item_partial_id, 50, 0, 50,
            jsonb_build_array(jsonb_build_object('warehouseId', 'M1', 'quantity', 50, 'evidencePhotoId', 'ph_bad_2')),
            '["ph_bad_2"]'::jsonb, NULL, NULL, FALSE, FALSE, 0, 0, 'sess_audit_1',
            jsonb_build_array(jsonb_build_object('photoId', 'ph_bad_2', 'storagePath', 'drive://' || v_drive_task_ev_id, 'driveFileRowId', v_drive_task_ev_id, 'warehouseId', 'M1', 'storedQuantity', 50))
        );
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM LIKE '%EVIDENCE_DRIVE_FILE_REQUIRED%' THEN v_blocked := TRUE; ELSE RAISE; END IF;
    END;
    IF NOT v_blocked THEN RAISE EXCEPTION 'EVIDENCE ASSERTION FAILED: TAREA_EVIDENCIA allowed as reception evidence'; END IF;

    -- (c) Cross-invoice drive_file MUST be rejected
    v_blocked := FALSE;
    BEGIN
        PERFORM public.fn_record_reception_movement_v2(
            'op_bad_ev_3_' || v_inv_id,
            v_inv_id, v_item_partial_id, 50, 0, 50,
            jsonb_build_array(jsonb_build_object('warehouseId', 'M1', 'quantity', 50, 'evidencePhotoId', 'ph_bad_3')),
            '["ph_bad_3"]'::jsonb, NULL, NULL, FALSE, FALSE, 0, 0, 'sess_audit_1',
            jsonb_build_array(jsonb_build_object('photoId', 'ph_bad_3', 'storagePath', 'drive://' || v_drive_other_inv_ev_id, 'driveFileRowId', v_drive_other_inv_ev_id, 'warehouseId', 'M1', 'storedQuantity', 50))
        );
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM LIKE '%EVIDENCE_DRIVE_FILE_REQUIRED%' THEN v_blocked := TRUE; ELSE RAISE; END IF;
    END;
    IF NOT v_blocked THEN RAISE EXCEPTION 'EVIDENCE ASSERTION FAILED: cross-invoice drive_file allowed'; END IF;

    -- (d) Mismatched SHA-256 MUST be rejected
    v_blocked := FALSE;
    BEGIN
        PERFORM public.fn_record_reception_movement_v2(
            'op_bad_ev_4_' || v_inv_id,
            v_inv_id, v_item_partial_id, 50, 0, 50,
            jsonb_build_array(jsonb_build_object('warehouseId', 'M1', 'quantity', 50, 'evidencePhotoId', 'ph_bad_4')),
            '["ph_bad_4"]'::jsonb, NULL, NULL, FALSE, FALSE, 0, 0, 'sess_audit_1',
            jsonb_build_array(jsonb_build_object('photoId', 'ph_bad_4', 'storagePath', 'drive://' || v_drive_ev_id, 'driveFileRowId', v_drive_ev_id, 'sha256Hash', repeat('0', 64), 'warehouseId', 'M1', 'storedQuantity', 50))
        );
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM LIKE '%EVIDENCE_DRIVE_FILE_REQUIRED%' THEN v_blocked := TRUE; ELSE RAISE; END IF;
    END;
    IF NOT v_blocked THEN RAISE EXCEPTION 'EVIDENCE ASSERTION FAILED: SHA-256 mismatch allowed'; END IF;

    -- (e) Valid 95/100 partial movement with real M1 warehouse + real EVIDENCIA_FOTO -> PARTIAL
    v_mov_res := public.fn_record_reception_movement_v2(
        'op_mov_95_' || v_inv_id,
        v_inv_id,
        v_item_partial_id,
        95, 50, 45,
        jsonb_build_array(jsonb_build_object('warehouseId', 'M1', 'quantity', 45, 'evidencePhotoId', 'ph_real_95')),
        '["ph_real_95"]'::jsonb,
        NULL,
        'Llegaron 95 piezas de 100',
        FALSE,
        FALSE,
        0, 0,
        'sess_audit_1',
        jsonb_build_array(jsonb_build_object('photoId', 'ph_real_95', 'storagePath', 'drive://' || v_drive_ev_id, 'driveFileRowId', v_drive_ev_id, 'sha256Hash', v_ev_sha, 'warehouseId', 'M1', 'storedQuantity', 45))
    );
    IF v_mov_res->>'item_status' <> 'PARTIAL' THEN
        RAISE EXCEPTION 'PARTIAL RECEPTION ASSERTION FAILED: expected PARTIAL, got %', v_mov_res;
    END IF;

    -- (f) Same-invoice box photo reuse on item 3 (10/10 -> EXACT) must succeed
    PERFORM public.fn_record_reception_movement_v2(
        'op_mov_reuse_' || v_inv_id,
        v_inv_id,
        v_item_reuse_id,
        10, 0, 10,
        jsonb_build_array(jsonb_build_object('warehouseId', 'M1', 'quantity', 10, 'evidencePhotoId', 'ph_reused_1')),
        '["ph_reused_1"]'::jsonb,
        NULL,
        'Misma caja de factura',
        FALSE,
        FALSE,
        0, 0,
        'sess_audit_1',
        jsonb_build_array(jsonb_build_object('photoId', 'ph_reused_1', 'storagePath', 'drive://' || v_drive_ev_id, 'reusedFromPhotoId', 'ph_real_95', 'warehouseId', 'M1', 'storedQuantity', 10))
    );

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

    PERFORM public.fn_finish_my_participation(v_inv_id);

    -- Check fn_check_operation_status for lost HTTP recovery
    IF NOT COALESCE((public.fn_check_operation_status('op_mov_95_' || v_inv_id, 'RECORD_MOVEMENT')->>'applied')::boolean, FALSE) THEN
        RAISE EXCEPTION 'OP STATUS CHECK FAILED: applied op_mov_95 not reported as applied';
    END IF;
    IF COALESCE((public.fn_check_operation_status('op_never_ran_' || v_inv_id, 'RECORD_MOVEMENT')->>'applied')::boolean, TRUE) THEN
        RAISE EXCEPTION 'OP STATUS CHECK FAILED: unknown op reported as applied';
    END IF;

    -- 2H. Multi-device sync >15 min (NO timeout bypass), session ownership conflict, SUPERVISOR denial, per-invoice ADMIN resolution
    PERFORM set_config('request.jwt.claim.sub', v_emp_id::text, TRUE);
    PERFORM public.fn_report_device_sync_status(
        'sess_emp_offline',
        2,
        0,
        jsonb_build_array(v_inv_id, 'inv_other_still_pending'),
        'Sin conexión temporal'
    );

    -- Backdate heartbeat > 15 minutes (45 minutes old): closure MUST STILL BE BLOCKED
    UPDATE public.device_sync_heartbeats
    SET last_heartbeat_at = NOW() - INTERVAL '45 minutes'
    WHERE organization_id = v_main_org_id
      AND session_id = 'sess_emp_offline';

    -- Another user trying to report under Employee 1's session_id MUST fail with DEVICE_SESSION_OWNERSHIP_CONFLICT
    PERFORM set_config('request.jwt.claim.sub', v_sup_id::text, TRUE);
    v_blocked := FALSE;
    BEGIN
        PERFORM public.fn_report_device_sync_status('sess_emp_offline', 0, 0, '[]'::jsonb, NULL);
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM LIKE '%DEVICE_SESSION_OWNERSHIP_CONFLICT%' THEN
            v_blocked := TRUE;
        ELSE
            RAISE;
        END IF;
    END;
    IF NOT v_blocked THEN
        RAISE EXCEPTION 'DEVICE OWNERSHIP ASSERTION FAILED: foreign user overwrote session_id';
    END IF;

    -- Supervisor sees blocker via fn_list_blocking_device_heartbeats and cannot close or unilaterally override
    v_blockers := public.fn_list_blocking_device_heartbeats(v_inv_id);
    IF jsonb_array_length(v_blockers) < 1 THEN
        RAISE EXCEPTION 'BLOCKING HEARTBEATS ASSERTION FAILED: expected >= 1 blocker, got %', v_blockers;
    END IF;

    v_blocked := FALSE;
    BEGIN
        PERFORM public.fn_close_reception(v_inv_id, 'Intento con heartbeat antiguo > 15m');
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM LIKE '%MULTI_DEVICE_SYNC_PENDING%' THEN
            v_blocked := TRUE;
        ELSE
            RAISE;
        END IF;
    END;
    IF NOT v_blocked THEN
        RAISE EXCEPTION 'HEARTBEAT GATE ASSERTION FAILED: >15m heartbeat bypassed closure gate';
    END IF;

    v_blocked := FALSE;
    BEGIN
        PERFORM public.fn_admin_resolve_unrecoverable_device('sess_emp_offline', v_inv_id, 'Supervisor intentando resolver dispositivo');
    EXCEPTION WHEN OTHERS THEN
        v_blocked := TRUE;
    END;
    IF NOT v_blocked THEN
        RAISE EXCEPTION 'ADMIN ROLE ASSERTION FAILED: SUPERVISOR was allowed to resolve unrecoverable device';
    END IF;

    -- Admin resolves unrecoverable device ONLY for v_inv_id -> v_inv_id closes, while inv_other_still_pending remains blocked!
    PERFORM set_config('request.jwt.claim.sub', v_admin_id::text, TRUE);
    PERFORM public.fn_admin_resolve_unrecoverable_device(
        'sess_emp_offline',
        v_inv_id,
        'Dispositivo dañado físicamente en andén sin respaldo local'
    );
    IF jsonb_array_length(public.fn_list_blocking_device_heartbeats('inv_other_still_pending')) < 1 THEN
        RAISE EXCEPTION 'PER_INVOICE OVERRIDE FAILED: resolving v_inv_id cleared unrelated pending invoice';
    END IF;
    IF (public.fn_close_reception(v_inv_id, 'Cierre tras autorización administrativa de dispositivo irrecuperable'))->>'status' <> 'CLOSED_WITH_INCIDENTS' THEN
        RAISE EXCEPTION 'CLOSURE STATUS ASSERTION FAILED: expected CLOSED_WITH_INCIDENTS';
    END IF;

    -- Verify fn_list_invoices_page pagination returns created invoice cleanly
    IF jsonb_array_length(COALESCE((public.fn_list_invoices_page('ALL', 'F-AUD-100', NULL, NULL, 20, 0))->'items', '[]'::jsonb)) < 1 THEN
        RAISE EXCEPTION 'INVOICE PAGINATION ASSERTION FAILED: fn_list_invoices_page missed F-AUD-100';
    END IF;

    -- 2I. Safe Drive parent folder cleanup check (canonical 7-arg signature ONLY; zero ambiguous overloads)
    IF (
        SELECT COUNT(*) FROM pg_proc p
        JOIN pg_namespace n ON n.oid = p.pronamespace
        WHERE n.nspname = 'public' AND p.proname = 'fn_has_active_or_recent_folder_write'
    ) <> 1 THEN
        RAISE EXCEPTION 'OVERLOAD ASSERTION FAILED: expected single fn_has_active_or_recent_folder_write function';
    END IF;

    v_cleanup_check := public.fn_has_active_or_recent_folder_write(
        v_main_org_id,
        'fold_parent_test',
        'MATHERRAM/Evidencias/2026/Diciembre',
        NULL,
        120,
        NULL,
        TRUE
    );
    IF COALESCE((v_cleanup_check->>'blocked')::boolean, TRUE) THEN
        RAISE EXCEPTION 'DRIVE PARENT CLEANUP ASSERTION FAILED: emptied hierarchy folder unexpectedly blocked: %', v_cleanup_check;
    END IF;

    -- Verify fn_classify_empty_drive_folders succeeds unambiguously under service_role for active ADMIN
    PERFORM set_config('request.jwt.claim.role', 'service_role', TRUE);
    v_cleanup_check := public.fn_classify_empty_drive_folders(
        v_main_org_id,
        jsonb_build_array(
            jsonb_build_object(
                'drive_folder_id', 'fold_prev_1',
                'folder_path', 'MATHERRAM/Evidencias/2026/Diciembre',
                'folder_name', 'Diciembre',
                'parent_drive_id', 'fold_prev_parent',
                'depth', 3,
                'shared', FALSE,
                'owned_by_me', TRUE,
                'matherram_folder_verified', TRUE,
                'app_properties', jsonb_build_object('app', 'MATHERRAM', 'organization_id', v_main_org_id)
            )
        ),
        v_admin_id,
        TRUE,
        FALSE,
        'Verificación preview sin ambigüedad'
    );
    IF (v_cleanup_check->>'empty_folders_found')::int <> 1 THEN
        RAISE EXCEPTION 'ADMIN PREVIEW EMPTY FOLDERS ASSERTION FAILED: %', v_cleanup_check;
    END IF;
    PERFORM set_config('request.jwt.claim.role', 'authenticated', TRUE);

    -- Protected root folder must NEVER be marked deletable
    v_protected_check := public.fn_is_protected_matherram_folder_path('MATHERRAM/Evidencias');
    IF v_protected_check IS NOT TRUE THEN
        RAISE EXCEPTION 'PROTECTED ROOT ASSERTION FAILED: MATHERRAM/Evidencias was not protected';
    END IF;

    -- 2J. Negative Security & RLS checks across roles/statuses/tenants
    -- Pending user must be blocked from privileged RPCs and RLS table reads
    PERFORM set_config('request.jwt.claim.sub', v_pending_id::text, TRUE);
    v_blocked := FALSE;
    BEGIN
        PERFORM public.fn_get_backend_capabilities();
    EXCEPTION WHEN OTHERS THEN
        v_blocked := TRUE;
    END;
    IF NOT v_blocked THEN
        RAISE EXCEPTION 'SECURITY ASSERTION FAILED: PENDING_AUTHORIZATION user accessed fn_get_backend_capabilities';
    END IF;

    SET LOCAL ROLE authenticated;
    SELECT COUNT(*) INTO v_rls_count FROM public.invoices WHERE id = v_inv_id;
    RESET ROLE;
    IF v_rls_count <> 0 THEN
        RAISE EXCEPTION 'RLS ASSERTION FAILED: PENDING_AUTHORIZATION user read invoice rows';
    END IF;

    -- Active EMPLOYEE must be denied supervisor/admin RPCs
    PERFORM set_config('request.jwt.claim.sub', v_emp_id::text, TRUE);
    v_blocked := FALSE;
    BEGIN
        PERFORM public.fn_close_reception(v_inv_id, 'Empleado intentando cerrar');
    EXCEPTION WHEN OTHERS THEN
        v_blocked := TRUE;
    END;
    IF NOT v_blocked THEN
        RAISE EXCEPTION 'RBAC ASSERTION FAILED: EMPLOYEE called fn_close_reception';
    END IF;

    -- Other organization ADMIN must see zero invoices of matherram via RLS
    PERFORM set_config('request.jwt.claim.sub', v_other_admin_id::text, TRUE);
    SET LOCAL ROLE authenticated;
    SELECT COUNT(*) INTO v_rls_count FROM public.invoices WHERE id = v_inv_id;
    RESET ROLE;
    IF v_rls_count <> 0 THEN
        RAISE EXCEPTION 'TENANT ISOLATION RLS ASSERTION FAILED: cross-org admin read matherram invoice';
    END IF;

    -- Anonymous role must have zero direct read/execute access
    PERFORM set_config('request.jwt.claim.sub', '', TRUE);
    PERFORM set_config('request.jwt.claim.role', 'anon', TRUE);
    v_blocked := FALSE;
    BEGIN
        SET LOCAL ROLE anon;
        PERFORM public.fn_get_backend_capabilities();
    EXCEPTION WHEN insufficient_privilege THEN
        v_blocked := TRUE;
    END;
    RESET ROLE;
    IF NOT v_blocked THEN
        RAISE EXCEPTION 'ANON SECURITY ASSERTION FAILED: anon executed fn_get_backend_capabilities';
    END IF;

    v_rls_count := -1;
    BEGIN
        SET LOCAL ROLE anon;
        SELECT COUNT(*) INTO v_rls_count FROM public.products;
        RESET ROLE;
    EXCEPTION WHEN insufficient_privilege THEN
        v_rls_count := 0;
    END;
    RESET ROLE;
    IF v_rls_count <> 0 THEN
        RAISE EXCEPTION 'ANON RLS ASSERTION FAILED: anon read % rows from public.products', v_rls_count;
    END IF;
END $$;

ROLLBACK;
