-- MATHERRAM Migration 0005:
-- 1. Optimize PostgreSQL storage (drop unused GIN/trigram/code indexes and redundant search arrays on products)
-- 2. Make fn_upsert_products_batch skip unchanged rows to avoid dead-tuple MVCC bloat
-- 3. Add fn_prune_ephemeral_tables for automatic/on-demand cleanup of temporary rows
-- 4. Add fn_delete_reception_complete so ADMIN can delete any reception and reclaim all associated Drive & DB files
-- Forward-only idempotent migration

-- ============================================================================
-- 1. OPTIMIZE public.products & DROP UNUSED INDEXES
--    (All catalog search, FTS4, and barcode resolution run 100% in local SQLite)
-- ============================================================================

DROP INDEX IF EXISTS public.idx_products_all_codes_gin;
DROP INDEX IF EXISTS public.idx_products_name_trgm;
DROP INDEX IF EXISTS public.idx_products_active_name;
DROP INDEX IF EXISTS public.idx_products_norm_code1;
DROP INDEX IF EXISTS public.idx_products_norm_code2;

DROP INDEX IF EXISTS public.idx_pci_norm_code;
DROP INDEX IF EXISTS public.idx_pci_product;

-- Remove redundant JSONB token/variant arrays already reconstructed locally in SQLite
UPDATE public.products
SET normalized_all_codes = '[]'::jsonb,
    search_tokens = '[]'::jsonb
WHERE normalized_all_codes <> '[]'::jsonb
   OR search_tokens <> '[]'::jsonb;

TRUNCATE TABLE public.product_code_index;

-- ============================================================================
-- 2. OPTIMIZED fn_upsert_products_batch (NO REDUNDANT TOKENS, NO DEAD TUPLES)
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_upsert_products_batch(
    p_batch JSONB,
    p_file_name TEXT DEFAULT '',
    p_file_format TEXT DEFAULT 'XLSX',
    p_sheet_name TEXT DEFAULT NULL,
    p_total_rows BIGINT DEFAULT 0,
    p_valid_rows BIGINT DEFAULT 0,
    p_duplicate_count BIGINT DEFAULT 0,
    p_conflict_count BIGINT DEFAULT 0,
    p_incomplete_count BIGINT DEFAULT 0,
    p_needs_review_count BIGINT DEFAULT 0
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
BEGIN
    IF NOT public.current_staff_is_supervisor_or_admin() THEN
        RAISE EXCEPTION 'Permiso denegado: solo Supervisor o Administrador pueden actualizar el catálogo.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid();

    SELECT current_version INTO v_next_version
    FROM public.catalog_versions
    WHERE id = 'matherram_main';

    IF v_next_version IS NULL THEN
        INSERT INTO public.catalog_versions (id, organization_id, current_version, updated_by_uid, updated_by_name)
        VALUES ('matherram_main', 'matherram', 0, v_actor.id, v_actor.display_name)
        ON CONFLICT (id) DO NOTHING;
        SELECT current_version INTO v_next_version FROM public.catalog_versions WHERE id = 'matherram_main';
    END IF;

    IF v_batch_len > 0 THEN
        v_next_version := v_next_version + 1;
    END IF;

    FOR v_elem IN SELECT * FROM jsonb_array_elements(COALESCE(p_batch, '[]'::jsonb))
    LOOP
        v_id := v_elem->>'internal_product_id';
        SELECT EXISTS(SELECT 1 FROM public.products WHERE internal_product_id = v_id) INTO v_existed;

        INSERT INTO public.products (
            internal_product_id, product_name, original_code1, original_code2,
            normalized_code1, normalized_code2, identified_provider_code, identified_barcode,
            identified_barcode_format, code_classification_note, additional_equivalences,
            normalized_all_codes, search_tokens, unit_of_measure, presentation, supplier_name,
            active, has_corrupted_code, corruption_note, import_batch_id, modification_count,
            sync_version, organization_id, updated_at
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
            COALESCE(NULLIF(v_elem->>'import_batch_id', ''), v_batch_id),
            COALESCE((v_elem->>'modification_count')::bigint, 0),
            v_next_version,
            'matherram',
            NOW()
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
            updated_at = NOW()
        WHERE (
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
            IF v_existed THEN
                v_updated := v_updated + 1;
            ELSE
                v_inserted := v_inserted + 1;
            END IF;
        END IF;
    END LOOP;

    SELECT COUNT(*), COUNT(*) FILTER (WHERE active = TRUE)
    INTO v_total_count, v_active_count
    FROM public.products
    WHERE organization_id = 'matherram';

    IF v_inserted > 0 OR v_updated > 0 THEN
        UPDATE public.catalog_versions
        SET current_version = v_next_version,
            total_products = v_total_count,
            active_products = v_active_count,
            updated_by_uid = v_actor.id,
            updated_by_name = v_actor.display_name,
            updated_at = NOW()
        WHERE id = 'matherram_main';
    ELSE
        SELECT current_version INTO v_next_version FROM public.catalog_versions WHERE id = 'matherram_main';
    END IF;

    IF COALESCE(TRIM(p_file_name), '') <> '' THEN
        INSERT INTO public.inventory_import_batches (
            id, file_name, sheet_name, file_format, total_rows_read, valid_rows,
            inserted_count, updated_count, duplicate_count, conflict_count,
            incomplete_count, needs_review_count, imported_by_uid, imported_by_name, organization_id
        ) VALUES (
            v_batch_id, p_file_name, p_sheet_name, p_file_format, p_total_rows, p_valid_rows,
            v_inserted, v_updated, p_duplicate_count, p_conflict_count,
            p_incomplete_count, p_needs_review_count, v_actor.id, v_actor.display_name, 'matherram'
        );
    END IF;

    RETURN jsonb_build_object(
        'batch_id', v_batch_id,
        'sync_version', COALESCE(v_next_version, 0),
        'inserted_count', v_inserted,
        'updated_count', v_updated,
        'total_products', v_total_count,
        'active_products', v_active_count
    );
END;
$$;

-- ============================================================================
-- 3. COMPACT fn_get_catalog_delta (OMIT EMPTY SEARCH TOKEN ARRAYS)
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_get_catalog_delta(
    p_since_version BIGINT DEFAULT 0,
    p_limit INT DEFAULT 1000,
    p_offset INT DEFAULT 0
)
RETURNS JSONB
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_meta public.catalog_versions%ROWTYPE;
    v_items JSONB;
BEGIN
    IF NOT public.current_staff_active() THEN
        RAISE EXCEPTION 'Permiso denegado: cuenta no operativa.';
    END IF;

    SELECT * INTO v_meta FROM public.catalog_versions WHERE id = 'matherram_main';

    SELECT COALESCE(jsonb_agg(
        jsonb_build_object(
            'internal_product_id', p.internal_product_id,
            'product_name', p.product_name,
            'original_code1', p.original_code1,
            'original_code2', p.original_code2,
            'normalized_code1', p.normalized_code1,
            'normalized_code2', p.normalized_code2,
            'identified_provider_code', p.identified_provider_code,
            'identified_barcode', p.identified_barcode,
            'identified_barcode_format', p.identified_barcode_format,
            'code_classification_note', p.code_classification_note,
            'additional_equivalences', p.additional_equivalences,
            'unit_of_measure', p.unit_of_measure,
            'presentation', p.presentation,
            'supplier_name', p.supplier_name,
            'active', p.active,
            'has_corrupted_code', p.has_corrupted_code,
            'corruption_note', p.corruption_note,
            'import_batch_id', p.import_batch_id,
            'modification_count', p.modification_count,
            'organization_id', p.organization_id,
            'created_at', p.created_at,
            'updated_at', p.updated_at
        )
    ), '[]'::jsonb)
    INTO v_items
    FROM (
        SELECT *
        FROM public.products
        WHERE organization_id = 'matherram'
          AND sync_version > COALESCE(p_since_version, 0)
        ORDER BY sync_version ASC, internal_product_id ASC
        LIMIT LEAST(GREATEST(p_limit, 1), 2000)
        OFFSET GREATEST(p_offset, 0)
    ) p;

    RETURN jsonb_build_object(
        'current_version', COALESCE(v_meta.current_version, 0),
        'total_products', COALESCE(v_meta.total_products, 0),
        'active_products', COALESCE(v_meta.active_products, 0),
        'supplier_data_version', COALESCE(v_meta.supplier_data_version, 0),
        'barcode_mappings_version', COALESCE(v_meta.barcode_mappings_version, 0),
        'items', v_items
    );
END;
$$;

-- ============================================================================
-- 4. EPHEMERAL HOUSEKEEPING RPC: fn_prune_ephemeral_tables
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_prune_ephemeral_tables(p_retention_days INT DEFAULT 14)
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
    v_op_ids_deleted INT := 0;
    v_locks_deleted INT := 0;
    v_notif_deleted INT := 0;
    v_orphan_drive_deleted INT := 0;
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role' AND NOT public.current_staff_is_admin() THEN
        RAISE EXCEPTION 'Solo el Administrador puede depurar tablas temporales.';
    END IF;

    DELETE FROM public.operation_ids
    WHERE created_at < v_cutoff;
    GET DIAGNOSTICS v_op_ids_deleted = ROW_COUNT;

    DELETE FROM public.count_locks
    WHERE active = FALSE OR expires_at_epoch_ms < (v_now_ms - 86400000);
    GET DIAGNOSTICS v_locks_deleted = ROW_COUNT;

    DELETE FROM public.notifications
    WHERE created_at < v_notif_cutoff;
    GET DIAGNOSTICS v_notif_deleted = ROW_COUNT;

    DELETE FROM public.drive_files df
    WHERE df.invoice_id IS NOT NULL
      AND NOT EXISTS (SELECT 1 FROM public.invoices i WHERE i.id = df.invoice_id)
      AND NOT EXISTS (SELECT 1 FROM public.invoices i WHERE i.drive_pdf_file_id = df.id OR i.drive_xml_file_id = df.id)
      AND NOT EXISTS (SELECT 1 FROM public.invoice_documents d WHERE d.drive_file_id = df.id)
      AND NOT EXISTS (SELECT 1 FROM public.evidence_photos e WHERE e.drive_file_id = df.id)
      AND NOT EXISTS (SELECT 1 FROM public.backup_manifests b WHERE b.drive_file_id = df.id);
    GET DIAGNOSTICS v_orphan_drive_deleted = ROW_COUNT;

    RETURN jsonb_build_object(
        'operation_ids_deleted', v_op_ids_deleted,
        'count_locks_deleted', v_locks_deleted,
        'notifications_deleted', v_notif_deleted,
        'orphan_drive_files_deleted', v_orphan_drive_deleted
    );
END;
$$;

-- ============================================================================
-- 5. ADMIN COMPLETE RECEPTION DELETE + FILE REFERENCE COLLECTION
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_delete_reception_complete(
    p_invoice_id TEXT,
    p_reason TEXT DEFAULT '',
    p_actor_uid UUID DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_inv public.invoices%ROWTYPE;
    v_candidate_row_ids TEXT[] := ARRAY[]::TEXT[];
    v_storage_paths TEXT[] := ARRAY[]::TEXT[];
    v_drive_ids_to_delete TEXT[] := ARRAY[]::TEXT[];
    v_drive_rows_deleted INT := 0;
    v_effective_uid UUID;
    v_row RECORD;
    v_still_referenced BOOLEAN;
    v_other_df_exists BOOLEAN;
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
            RAISE EXCEPTION 'Solo un Administrador activo puede eliminar recepciones.';
        END IF;
    ELSE
        IF NOT public.current_staff_is_admin() THEN
            RAISE EXCEPTION 'Solo el Administrador puede eliminar recepciones completas.';
        END IF;
        SELECT * INTO v_actor FROM public.users WHERE id = auth.uid();
    END IF;

    SELECT * INTO v_inv FROM public.invoices WHERE id = p_invoice_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Recepción/factura no encontrada.';
    END IF;

    -- Gather all storage paths associated with this reception (for local device cache cleanup)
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
    ) s
    WHERE path_val IS NOT NULL;

    -- Gather all drive_files row IDs linked via FK, invoice_id, or drive:// path prefix
    SELECT COALESCE(array_agg(DISTINCT row_id), ARRAY[]::TEXT[])
    INTO v_candidate_row_ids
    FROM (
        SELECT df.id AS row_id FROM public.drive_files df WHERE df.invoice_id = p_invoice_id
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

    -- Delete invoice row (cascades items, documents, locks, participants, movements, allocations, lots, evidence_photos, incidents)
    DELETE FROM public.invoices WHERE id = p_invoice_id;

    -- Clean up notifications & idempotency operation_ids linked to this reception
    DELETE FROM public.notifications WHERE reference_id = p_invoice_id;
    DELETE FROM public.operation_ids WHERE invoice_id = p_invoice_id;

    -- Remove unreferenced drive_files metadata rows and list Google Drive file IDs safe to delete
    IF array_length(v_candidate_row_ids, 1) IS NOT NULL THEN
        FOR v_row IN
            SELECT id, drive_file_id
            FROM public.drive_files
            WHERE id = ANY(v_candidate_row_ids)
        LOOP
            SELECT (
                EXISTS (SELECT 1 FROM public.invoices i WHERE i.drive_pdf_file_id = v_row.id OR i.drive_xml_file_id = v_row.id)
                OR EXISTS (SELECT 1 FROM public.invoice_documents d WHERE d.drive_file_id = v_row.id)
                OR EXISTS (SELECT 1 FROM public.evidence_photos e WHERE e.drive_file_id = v_row.id)
                OR EXISTS (SELECT 1 FROM public.backup_manifests b WHERE b.drive_file_id = v_row.id)
            ) INTO v_still_referenced;

            IF NOT v_still_referenced THEN
                DELETE FROM public.drive_files WHERE id = v_row.id;
                v_drive_rows_deleted := v_drive_rows_deleted + 1;

                IF v_row.drive_file_id IS NOT NULL AND v_row.drive_file_id <> '' THEN
                    SELECT EXISTS (
                        SELECT 1 FROM public.drive_files df WHERE df.drive_file_id = v_row.drive_file_id
                    ) INTO v_other_df_exists;
                    IF NOT v_other_df_exists AND NOT (v_row.drive_file_id = ANY(v_drive_ids_to_delete)) THEN
                        v_drive_ids_to_delete := array_append(v_drive_ids_to_delete, v_row.drive_file_id);
                    END IF;
                END IF;
            END IF;
        END LOOP;
    END IF;

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id, summary, organization_id
    ) VALUES (
        'aud_' || replace(gen_random_uuid()::text, '-', ''),
        'RECEPTION_DELETED',
        v_actor.id,
        v_actor.display_name,
        v_actor.role,
        'invoices',
        p_invoice_id,
        'Eliminó recepción folio ' || v_inv.folio || ' (' || v_inv.supplier_name || ', estado ' || v_inv.status || ', archivos depurados=' || v_drive_rows_deleted || ')' ||
            CASE WHEN NULLIF(TRIM(p_reason), '') IS NOT NULL THEN '. Motivo: ' || LEFT(TRIM(p_reason), 240) ELSE '' END,
        v_inv.organization_id
    );

    RETURN jsonb_build_object(
        'deleted', TRUE,
        'invoice_id', p_invoice_id,
        'folio', v_inv.folio,
        'drive_rows_deleted', v_drive_rows_deleted,
        'drive_file_ids_to_delete', to_jsonb(COALESCE(v_drive_ids_to_delete, ARRAY[]::TEXT[])),
        'storage_paths_deleted', to_jsonb(COALESCE(v_storage_paths, ARRAY[]::TEXT[]))
    );
END;
$$;

-- Also upgrade fn_delete_unstarted_invoice to collect/delete unreferenced drive_files metadata
CREATE OR REPLACE FUNCTION public.fn_delete_unstarted_invoice(p_invoice_id TEXT)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_inv public.invoices%ROWTYPE;
    v_mov_count INT := 0;
    v_candidate_row_ids TEXT[] := ARRAY[]::TEXT[];
    v_drive_ids_to_delete TEXT[] := ARRAY[]::TEXT[];
    v_storage_paths TEXT[] := ARRAY[]::TEXT[];
    v_row RECORD;
    v_still_referenced BOOLEAN;
BEGIN
    IF NOT public.current_staff_is_supervisor_or_admin() THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden eliminar facturas sin avance.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid();
    SELECT * INTO v_inv FROM public.invoices WHERE id = p_invoice_id FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Factura no encontrada.'; END IF;

    SELECT COUNT(*) INTO v_mov_count FROM public.reception_movements WHERE invoice_id = p_invoice_id;
    IF v_mov_count > 0 OR v_inv.status NOT IN ('PENDING_VALIDATION', 'PENDING_RECEPTION') THEN
        RAISE EXCEPTION 'Solo se pueden eliminar facturas que aún no tengan movimientos registrados.';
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
        SELECT df.id AS row_id FROM public.drive_files df WHERE df.invoice_id = p_invoice_id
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

    DELETE FROM public.invoices WHERE id = p_invoice_id;
    DELETE FROM public.notifications WHERE reference_id = p_invoice_id;
    DELETE FROM public.operation_ids WHERE invoice_id = p_invoice_id;

    IF array_length(v_candidate_row_ids, 1) IS NOT NULL THEN
        FOR v_row IN SELECT id, drive_file_id FROM public.drive_files WHERE id = ANY(v_candidate_row_ids)
        LOOP
            SELECT (
                EXISTS (SELECT 1 FROM public.invoices i WHERE i.drive_pdf_file_id = v_row.id OR i.drive_xml_file_id = v_row.id)
                OR EXISTS (SELECT 1 FROM public.invoice_documents d WHERE d.drive_file_id = v_row.id)
                OR EXISTS (SELECT 1 FROM public.evidence_photos e WHERE e.drive_file_id = v_row.id)
                OR EXISTS (SELECT 1 FROM public.backup_manifests b WHERE b.drive_file_id = v_row.id)
            ) INTO v_still_referenced;
            IF NOT v_still_referenced THEN
                DELETE FROM public.drive_files WHERE id = v_row.id;
                IF v_row.drive_file_id IS NOT NULL AND v_row.drive_file_id <> '' THEN
                    v_drive_ids_to_delete := array_append(v_drive_ids_to_delete, v_row.drive_file_id);
                END IF;
            END IF;
        END LOOP;
    END IF;

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id, summary, organization_id
    ) VALUES (
        'aud_' || replace(gen_random_uuid()::text, '-', ''),
        'INVOICE_DELETED', v_actor.id, v_actor.display_name, v_actor.role,
        'invoices', p_invoice_id,
        'Eliminó factura sin avance folio ' || v_inv.folio, v_inv.organization_id
    );

    RETURN jsonb_build_object(
        'deleted', TRUE,
        'invoice_id', p_invoice_id,
        'drive_file_ids_to_delete', to_jsonb(COALESCE(v_drive_ids_to_delete, ARRAY[]::TEXT[])),
        'storage_paths_deleted', to_jsonb(COALESCE(v_storage_paths, ARRAY[]::TEXT[]))
    );
END;
$$;

GRANT EXECUTE ON FUNCTION public.fn_prune_ephemeral_tables(INT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_delete_reception_complete(TEXT, TEXT, UUID) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_delete_unstarted_invoice(TEXT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_upsert_products_batch(JSONB, TEXT, TEXT, TEXT, BIGINT, BIGINT, BIGINT, BIGINT, BIGINT, BIGINT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_get_catalog_delta(BIGINT, INT, INT) TO authenticated, service_role;
