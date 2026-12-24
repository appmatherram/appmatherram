-- =============================================================================
-- MATHERRAM Migration 0017 (202612230004):
-- Transactional Catalog Versioning & SHA-256 Batch Idempotency,
-- Admin Code Classification Review, Warehouse Locator & Full-Period Reports RPCs,
-- Task Instruction Versioning & Review Guards, Announcement Revisions,
-- and Complete PUBLIC/anon EXECUTE Revocation Sweep.
-- Forward-only migration.
-- =============================================================================

-- ============================================================================
-- 1. CATALOG VERSIONING, SHA-256 IDEMPOTENCY, DELTA KEYSET & CLASSIFICATION
-- ============================================================================

ALTER TABLE public.inventory_import_batches
    ADD COLUMN IF NOT EXISTS content_sha256 TEXT,
    ADD COLUMN IF NOT EXISTS client_batch_id TEXT;

CREATE UNIQUE INDEX IF NOT EXISTS uq_import_batches_org_client_batch
    ON public.inventory_import_batches (organization_id, client_batch_id)
    WHERE client_batch_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS public.catalog_batch_idempotency (
    id TEXT PRIMARY KEY,
    organization_id TEXT NOT NULL REFERENCES public.organizations(id) ON DELETE CASCADE,
    client_batch_id TEXT NOT NULL,
    content_sha256 TEXT NOT NULL DEFAULT '',
    result_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_by_uid UUID REFERENCES public.users(id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (organization_id, client_batch_id)
);

ALTER TABLE public.catalog_batch_idempotency ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON public.catalog_batch_idempotency FROM PUBLIC, anon, authenticated;
GRANT SELECT ON public.catalog_batch_idempotency TO authenticated;
GRANT ALL PRIVILEGES ON public.catalog_batch_idempotency TO service_role;

DROP POLICY IF EXISTS p_cat_batch_idem_select ON public.catalog_batch_idempotency;
CREATE POLICY p_cat_batch_idem_select ON public.catalog_batch_idempotency FOR SELECT
    USING (COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) AND organization_id = public.current_staff_org_id());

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
    p_client_batch_id TEXT DEFAULT NULL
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
    v_clean_sha TEXT := LOWER(COALESCE(NULLIF(TRIM(COALESCE(p_content_sha256, '')), ''), ''));
    v_prev_result JSONB;
    v_cv_id TEXT;
    v_res JSONB;
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Permiso denegado: solo Supervisor o Administrador pueden actualizar el catálogo.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    IF v_clean_client_batch IS NOT NULL THEN
        SELECT result_json INTO v_prev_result
        FROM public.catalog_batch_idempotency
        WHERE organization_id = v_actor.organization_id
          AND client_batch_id = v_clean_client_batch;
        IF FOUND THEN
            RETURN v_prev_result || jsonb_build_object('idempotent_replay', TRUE);
        END IF;
    END IF;

    v_cv_id := CASE WHEN v_actor.organization_id = 'matherram' THEN 'matherram_main' ELSE v_actor.organization_id || '_main' END;
    PERFORM pg_advisory_xact_lock(hashtext('catalog_ver|' || v_actor.organization_id));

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
        v_id := v_elem->>'internal_product_id';
        IF NULLIF(TRIM(COALESCE(v_id, '')), '') IS NULL THEN
            CONTINUE;
        END IF;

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
            COALESCE(NULLIF(v_elem->>'import_batch_id', ''), v_batch_id),
            COALESCE((v_elem->>'modification_count')::bigint, 0),
            v_next_version,
            v_actor.organization_id,
            NOW(),
            CASE WHEN COALESCE((v_elem->>'active')::boolean, TRUE) THEN NULL ELSE COALESCE(deleted_at, NOW()) END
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

    IF COALESCE(TRIM(p_file_name), '') <> '' THEN
        INSERT INTO public.inventory_import_batches (
            id, file_name, sheet_name, file_format, total_rows_read, valid_rows,
            inserted_count, updated_count, duplicate_count, conflict_count,
            incomplete_count, needs_review_count, imported_by_uid, imported_by_name,
            organization_id, content_sha256, client_batch_id
        ) VALUES (
            v_batch_id, p_file_name, p_sheet_name, p_file_format, p_total_rows, p_valid_rows,
            v_inserted, v_updated, p_duplicate_count, p_conflict_count,
            p_incomplete_count, p_needs_review_count, v_actor.id, v_actor.display_name,
            v_actor.organization_id, NULLIF(v_clean_sha, ''), v_clean_client_batch
        ) ON CONFLICT DO NOTHING;
    END IF;

    v_res := jsonb_build_object(
        'batch_id', v_batch_id,
        'sync_version', COALESCE(v_next_version, 0),
        'inserted_count', v_inserted,
        'updated_count', v_updated,
        'total_products', v_total_count,
        'active_products', v_active_count,
        'idempotent_replay', FALSE
    );

    IF v_clean_client_batch IS NOT NULL THEN
        INSERT INTO public.catalog_batch_idempotency (
            id, organization_id, client_batch_id, content_sha256, result_json, created_by_uid
        ) VALUES (
            'cbi_' || replace(gen_random_uuid()::text, '-', ''),
            v_actor.organization_id, v_clean_client_batch, v_clean_sha, v_res, v_actor.id
        ) ON CONFLICT (organization_id, client_batch_id) DO NOTHING;
    END IF;

    RETURN v_res;
END;
$$;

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
BEGIN
    RETURN public.fn_upsert_products_batch_v2(
        p_batch, p_file_name, p_file_format, p_sheet_name,
        p_total_rows, p_valid_rows, p_duplicate_count,
        p_conflict_count, p_incomplete_count, p_needs_review_count,
        NULL, NULL
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_get_catalog_delta_keyset(
    p_since_version BIGINT DEFAULT 0,
    p_after_sync_version BIGINT DEFAULT 0,
    p_after_product_id TEXT DEFAULT '',
    p_limit INT DEFAULT 1000
)
RETURNS JSONB
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_meta public.catalog_versions%ROWTYPE;
    v_items JSONB;
    v_last_ver BIGINT;
    v_last_id TEXT;
    v_safe_limit INT := LEAST(GREATEST(COALESCE(p_limit, 1000), 1), 2000);
    v_cv_id TEXT;
    v_cursor_ver BIGINT := GREATEST(COALESCE(p_since_version, 0), COALESCE(p_after_sync_version, 0));
    v_cursor_id TEXT := COALESCE(p_after_product_id, '');
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Permiso denegado: cuenta no operativa.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    v_cv_id := CASE WHEN v_actor.organization_id = 'matherram' THEN 'matherram_main' ELSE v_actor.organization_id || '_main' END;
    SELECT * INTO v_meta FROM public.catalog_versions WHERE id = v_cv_id;

    WITH page AS (
        SELECT p.*
        FROM public.products p
        WHERE p.organization_id = v_actor.organization_id
          AND p.sync_version > COALESCE(p_since_version, 0)
          AND (
              p_after_sync_version = 0
              OR (p.sync_version, p.internal_product_id) > (v_cursor_ver, v_cursor_id)
          )
        ORDER BY p.sync_version ASC, p.internal_product_id ASC
        LIMIT v_safe_limit
    )
    SELECT
        COALESCE(jsonb_agg(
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
                'sync_version', p.sync_version,
                'organization_id', p.organization_id,
                'created_at', p.created_at,
                'updated_at', p.updated_at,
                'deleted_at', p.deleted_at
            ) ORDER BY p.sync_version ASC, p.internal_product_id ASC
        ), '[]'::jsonb),
        MAX(p.sync_version),
        (ARRAY_AGG(p.internal_product_id ORDER BY p.sync_version DESC, p.internal_product_id DESC))[1]
    INTO v_items, v_last_ver, v_last_id
    FROM page p;

    RETURN jsonb_build_object(
        'current_version', COALESCE(v_meta.current_version, 0),
        'total_products', COALESCE(v_meta.total_products, 0),
        'active_products', COALESCE(v_meta.active_products, 0),
        'supplier_data_version', COALESCE(v_meta.supplier_data_version, 0),
        'barcode_mappings_version', COALESCE(v_meta.barcode_mappings_version, 0),
        'last_sync_version', v_last_ver,
        'last_product_id', v_last_id,
        'has_more', (jsonb_array_length(v_items) >= v_safe_limit),
        'items', v_items
    );
END;
$$;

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
    v_actor public.users%ROWTYPE;
    v_meta public.catalog_versions%ROWTYPE;
    v_items JSONB;
    v_cv_id TEXT;
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Permiso denegado: cuenta no operativa.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    v_cv_id := CASE WHEN v_actor.organization_id = 'matherram' THEN 'matherram_main' ELSE v_actor.organization_id || '_main' END;
    SELECT * INTO v_meta FROM public.catalog_versions WHERE id = v_cv_id;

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
            'sync_version', p.sync_version,
            'organization_id', p.organization_id,
            'created_at', p.created_at,
            'updated_at', p.updated_at,
            'deleted_at', p.deleted_at
        )
    ), '[]'::jsonb)
    INTO v_items
    FROM (
        SELECT *
        FROM public.products
        WHERE organization_id = v_actor.organization_id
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

CREATE OR REPLACE FUNCTION public.fn_admin_confirm_product_classification(
    p_internal_product_id TEXT,
    p_provider_code TEXT DEFAULT NULL,
    p_barcode TEXT DEFAULT NULL,
    p_barcode_format TEXT DEFAULT NULL,
    p_note TEXT DEFAULT 'Confirmación administrativa de clasificación'
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_prod public.products%ROWTYPE;
    v_cv_id TEXT;
    v_next_ver BIGINT;
    v_clean_prov TEXT := NULLIF(TRIM(COALESCE(p_provider_code, '')), '');
    v_clean_bar TEXT := NULLIF(TRIM(COALESCE(p_barcode, '')), '');
    v_clean_fmt TEXT := NULLIF(TRIM(COALESCE(p_barcode_format, '')), '');
    v_clean_note TEXT := COALESCE(NULLIF(TRIM(COALESCE(p_note, '')), ''), 'Confirmación administrativa de clasificación');
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden confirmar clasificación de códigos.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    v_cv_id := CASE WHEN v_actor.organization_id = 'matherram' THEN 'matherram_main' ELSE v_actor.organization_id || '_main' END;
    PERFORM pg_advisory_xact_lock(hashtext('catalog_ver|' || v_actor.organization_id));

    SELECT * INTO v_prod
    FROM public.products
    WHERE internal_product_id = p_internal_product_id
      AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Producto no encontrado.'; END IF;

    UPDATE public.catalog_versions
    SET current_version = current_version + 1,
        updated_by_uid = v_actor.id,
        updated_by_name = v_actor.display_name,
        updated_at = NOW()
    WHERE id = v_cv_id
    RETURNING current_version INTO v_next_ver;
    v_next_ver := COALESCE(v_next_ver, v_prod.sync_version + 1);

    -- Preserves original_code1 & original_code2 intact; updates identified classification only
    UPDATE public.products
    SET identified_provider_code = v_clean_prov,
        identified_barcode = v_clean_bar,
        identified_barcode_format = v_clean_fmt,
        code_classification_note = LEFT(v_clean_note, 300),
        modification_count = modification_count + 1,
        sync_version = v_next_ver,
        updated_at = NOW()
    WHERE internal_product_id = v_prod.internal_product_id
    RETURNING * INTO v_prod;

    INSERT INTO public.product_modification_logs (
        id, internal_product_id, action, summary, actor_uid, actor_name, organization_id
    ) VALUES (
        'pml_' || replace(gen_random_uuid()::text, '-', ''),
        v_prod.internal_product_id,
        'CLASSIFICATION_CONFIRMED',
        'Proveedor: ' || COALESCE(v_clean_prov, 'N/A') || ' · Barras: ' || COALESCE(v_clean_bar, 'N/A') || ' (' || LEFT(v_clean_note, 120) || ')',
        v_actor.id, v_actor.display_name, v_actor.organization_id
    );

    RETURN jsonb_build_object('product', to_jsonb(v_prod), 'sync_version', v_next_ver);
END;
$$;

-- ============================================================================
-- 2. LOCATOR & FULL-PERIOD REPORTS SERVER RPCS (NO 3/30/60 CAPS)
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_locate_merchandise(
    p_query TEXT DEFAULT '',
    p_warehouse_id TEXT DEFAULT NULL,
    p_limit INT DEFAULT 40,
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
    v_q TEXT := TRIM(COALESCE(p_query, ''));
    v_wh TEXT := UPPER(NULLIF(TRIM(COALESCE(p_warehouse_id, '')), ''));
    v_inferred_wh TEXT := NULL;
    v_safe_limit INT := LEAST(GREATEST(COALESCE(p_limit, 40), 1), 100);
    v_safe_offset INT := GREATEST(COALESCE(p_offset, 0), 0);
    v_items JSONB;
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    IF v_wh IS NULL AND UPPER(v_q) ~ '^M([1-9]|[1-9][0-9]{1,2}|1000)$' THEN
        v_inferred_wh := UPPER(v_q);
    END IF;

    SELECT COALESCE(jsonb_agg(row_data), '[]'::jsonb)
    INTO v_items
    FROM (
        SELECT jsonb_build_object(
            'allocation_id', ra.id,
            'movement_id', ra.movement_id,
            'invoice_id', ra.invoice_id,
            'invoice_folio', rm.invoice_folio,
            'item_id', ra.item_id,
            'internal_product_id', rm.internal_product_id,
            'provider_code', rm.provider_code,
            'catalog_code1', rm.catalog_code1,
            'catalog_code2', rm.catalog_code2,
            'product_name', COALESCE(NULLIF(rm.master_product_name, ''), rm.invoice_description),
            'warehouse_id', ra.warehouse_id,
            'warehouse_name', ra.warehouse_name,
            'quantity', ra.quantity,
            'shelf_quantity', rm.shelf_quantity,
            'box_or_lot_id', COALESCE(ra.box_or_lot_id, rm.box_or_lot_id),
            'evidence_photo_id', ra.evidence_photo_id,
            'evidence_storage_path', ra.evidence_storage_path,
            'employee_name', rm.employee_name,
            'recorded_at', rm.created_at
        ) AS row_data
        FROM public.reception_allocations ra
        JOIN public.reception_movements rm ON rm.id = ra.movement_id
        LEFT JOIN public.products p ON p.internal_product_id = rm.internal_product_id AND p.organization_id = v_actor.organization_id
        WHERE ra.organization_id = v_actor.organization_id
          AND rm.status <> 'SUPERSEDED'
          AND ra.quantity > 0
          AND (
              v_wh IS NULL OR UPPER(ra.warehouse_id) = v_wh
          )
          AND (
              v_q = ''
              OR (v_inferred_wh IS NOT NULL AND UPPER(ra.warehouse_id) = v_inferred_wh)
              OR LOWER(rm.provider_code) LIKE '%' || LOWER(v_q) || '%'
              OR LOWER(COALESCE(rm.catalog_code1, '')) LIKE '%' || LOWER(v_q) || '%'
              OR LOWER(COALESCE(rm.catalog_code2, '')) LIKE '%' || LOWER(v_q) || '%'
              OR LOWER(COALESCE(p.identified_barcode, '')) LIKE '%' || LOWER(v_q) || '%'
              OR LOWER(COALESCE(p.identified_provider_code, '')) LIKE '%' || LOWER(v_q) || '%'
              OR LOWER(COALESCE(rm.master_product_name, '')) LIKE '%' || LOWER(v_q) || '%'
              OR LOWER(COALESCE(rm.invoice_description, '')) LIKE '%' || LOWER(v_q) || '%'
              OR LOWER(ra.warehouse_id) = LOWER(v_q)
              OR EXISTS (
                  SELECT 1 FROM public.barcode_mappings bm
                  WHERE bm.organization_id = v_actor.organization_id
                    AND LOWER(bm.barcode) LIKE '%' || LOWER(v_q) || '%'
                    AND (bm.internal_product_id = rm.internal_product_id OR bm.internal_code = rm.provider_code)
              )
          )
        ORDER BY rm.created_at DESC, ra.warehouse_id ASC
        LIMIT v_safe_limit OFFSET v_safe_offset
    ) sub;

    RETURN jsonb_build_object(
        'items', v_items,
        'limit', v_safe_limit,
        'offset', v_safe_offset,
        'has_more', (jsonb_array_length(v_items) >= v_safe_limit),
        'location_scope', 'HISTORICAL_RECEPTION_ALLOCATIONS'
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_report_analytics_summary(
    p_date_from TIMESTAMPTZ DEFAULT NULL,
    p_date_to TIMESTAMPTZ DEFAULT NULL,
    p_supplier TEXT DEFAULT NULL,
    p_employee_uid UUID DEFAULT NULL,
    p_status TEXT DEFAULT NULL,
    p_invoice_id TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_sup TEXT := NULLIF(LOWER(TRIM(COALESCE(p_supplier, ''))), '');
    v_status TEXT := NULLIF(UPPER(TRIM(COALESCE(p_status, ''))), '');
    v_inv_id TEXT := NULLIF(TRIM(COALESCE(p_invoice_id, '')), '');
    v_inv_count BIGINT := 0;
    v_closed_clean BIGINT := 0;
    v_closed_inc BIGINT := 0;
    v_active_inv BIGINT := 0;
    v_expected BIGINT := 0;
    v_received BIGINT := 0;
    v_shelf BIGINT := 0;
    v_warehouse BIGINT := 0;
    v_shortage BIGINT := 0;
    v_overage BIGINT := 0;
    v_mov_count BIGINT := 0;
    v_open_inc BIGINT := 0;
    v_resolved_inc BIGINT := 0;
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    SELECT
        COUNT(*),
        COUNT(*) FILTER (WHERE i.status = 'CLOSED_CLEAN'),
        COUNT(*) FILTER (WHERE i.status = 'CLOSED_WITH_INCIDENTS'),
        COUNT(*) FILTER (WHERE i.status IN ('PENDING_RECEPTION', 'IN_PROGRESS', 'PENDING_CLOSURE')),
        COALESCE(SUM(i.total_expected_pieces), 0),
        COALESCE(SUM(i.total_received_pieces), 0),
        COALESCE(SUM(i.total_shelf_pieces), 0),
        COALESCE(SUM(i.total_warehouse_pieces), 0),
        COALESCE(SUM(i.total_shortage_pieces), 0),
        COALESCE(SUM(i.total_overage_pieces), 0)
    INTO
        v_inv_count, v_closed_clean, v_closed_inc, v_active_inv,
        v_expected, v_received, v_shelf, v_warehouse, v_shortage, v_overage
    FROM public.invoices i
    WHERE i.organization_id = v_actor.organization_id
      AND i.status <> 'CANCELLED'
      AND (p_date_from IS NULL OR i.created_at >= p_date_from)
      AND (p_date_to IS NULL OR i.created_at <= p_date_to)
      AND (v_sup IS NULL OR LOWER(i.supplier_name) LIKE '%' || v_sup || '%' OR LOWER(COALESCE(i.supplier_rfc, '')) LIKE '%' || v_sup || '%')
      AND (v_status IS NULL OR v_status = 'ALL' OR i.status = v_status)
      AND (v_inv_id IS NULL OR i.id = v_inv_id)
      AND (p_employee_uid IS NULL OR EXISTS (
          SELECT 1 FROM public.reception_participants rp WHERE rp.invoice_id = i.id AND rp.user_id = p_employee_uid
      ));

    SELECT COUNT(*) INTO v_mov_count
    FROM public.reception_movements rm
    JOIN public.invoices i ON i.id = rm.invoice_id
    WHERE rm.organization_id = v_actor.organization_id
      AND rm.status <> 'SUPERSEDED'
      AND i.status <> 'CANCELLED'
      AND (p_date_from IS NULL OR rm.created_at >= p_date_from)
      AND (p_date_to IS NULL OR rm.created_at <= p_date_to)
      AND (v_sup IS NULL OR LOWER(i.supplier_name) LIKE '%' || v_sup || '%')
      AND (v_status IS NULL OR v_status = 'ALL' OR i.status = v_status)
      AND (v_inv_id IS NULL OR i.id = v_inv_id)
      AND (p_employee_uid IS NULL OR rm.employee_uid = p_employee_uid);

    SELECT
        COUNT(*) FILTER (WHERE inc.status = 'OPEN'),
        COUNT(*) FILTER (WHERE inc.status IN ('RESOLVED', 'APPROVED', 'REJECTED', 'DISMISSED'))
    INTO v_open_inc, v_resolved_inc
    FROM public.incidents inc
    LEFT JOIN public.invoices i ON i.id = inc.invoice_id
    WHERE inc.organization_id = v_actor.organization_id
      AND (p_date_from IS NULL OR inc.created_at >= p_date_from)
      AND (p_date_to IS NULL OR inc.created_at <= p_date_to)
      AND (v_sup IS NULL OR LOWER(COALESCE(i.supplier_name, '')) LIKE '%' || v_sup || '%')
      AND (v_inv_id IS NULL OR inc.invoice_id = v_inv_id)
      AND (p_employee_uid IS NULL OR inc.reported_by_uid = p_employee_uid);

    RETURN jsonb_build_object(
        'invoices_count', v_inv_count,
        'closed_clean_count', v_closed_clean,
        'closed_with_incidents_count', v_closed_inc,
        'active_invoices_count', v_active_inv,
        'total_expected_pieces', v_expected,
        'total_received_pieces', v_received,
        'total_shelf_pieces', v_shelf,
        'total_warehouse_pieces', v_warehouse,
        'total_shortage_pieces', v_shortage,
        'total_overage_pieces', v_overage,
        'movements_count', v_mov_count,
        'open_incidents_count', v_open_inc,
        'resolved_incidents_count', v_resolved_inc
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_list_movements_page(
    p_date_from TIMESTAMPTZ DEFAULT NULL,
    p_date_to TIMESTAMPTZ DEFAULT NULL,
    p_supplier TEXT DEFAULT NULL,
    p_employee_uid UUID DEFAULT NULL,
    p_invoice_id TEXT DEFAULT NULL,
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
    v_sup TEXT := NULLIF(LOWER(TRIM(COALESCE(p_supplier, ''))), '');
    v_inv_id TEXT := NULLIF(TRIM(COALESCE(p_invoice_id, '')), '');
    v_safe_limit INT := LEAST(GREATEST(COALESCE(p_limit, 50), 1), 200);
    v_safe_offset INT := GREATEST(COALESCE(p_offset, 0), 0);
    v_items JSONB;
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    SELECT COALESCE(jsonb_agg(to_jsonb(rm_row)), '[]'::jsonb)
    INTO v_items
    FROM (
        SELECT rm.*, i.supplier_name
        FROM public.reception_movements rm
        JOIN public.invoices i ON i.id = rm.invoice_id
        WHERE rm.organization_id = v_actor.organization_id
          AND (p_date_from IS NULL OR rm.created_at >= p_date_from)
          AND (p_date_to IS NULL OR rm.created_at <= p_date_to)
          AND (v_sup IS NULL OR LOWER(i.supplier_name) LIKE '%' || v_sup || '%')
          AND (p_employee_uid IS NULL OR rm.employee_uid = p_employee_uid)
          AND (v_inv_id IS NULL OR rm.invoice_id = v_inv_id)
        ORDER BY rm.created_at DESC
        LIMIT v_safe_limit OFFSET v_safe_offset
    ) rm_row;

    RETURN jsonb_build_object(
        'items', v_items,
        'limit', v_safe_limit,
        'offset', v_safe_offset,
        'has_more', (jsonb_array_length(v_items) >= v_safe_limit)
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_list_incidents_page(
    p_status TEXT DEFAULT 'OPEN',
    p_date_from TIMESTAMPTZ DEFAULT NULL,
    p_date_to TIMESTAMPTZ DEFAULT NULL,
    p_invoice_id TEXT DEFAULT NULL,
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
    v_status TEXT := UPPER(TRIM(COALESCE(p_status, 'OPEN')));
    v_inv_id TEXT := NULLIF(TRIM(COALESCE(p_invoice_id, '')), '');
    v_safe_limit INT := LEAST(GREATEST(COALESCE(p_limit, 50), 1), 200);
    v_safe_offset INT := GREATEST(COALESCE(p_offset, 0), 0);
    v_items JSONB;
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    SELECT COALESCE(jsonb_agg(to_jsonb(inc_row)), '[]'::jsonb)
    INTO v_items
    FROM (
        SELECT inc.*
        FROM public.incidents inc
        WHERE inc.organization_id = v_actor.organization_id
          AND (v_status = 'ALL' OR inc.status = v_status)
          AND (p_date_from IS NULL OR inc.created_at >= p_date_from)
          AND (p_date_to IS NULL OR inc.created_at <= p_date_to)
          AND (v_inv_id IS NULL OR inc.invoice_id = v_inv_id)
        ORDER BY inc.created_at DESC
        LIMIT v_safe_limit OFFSET v_safe_offset
    ) inc_row;

    RETURN jsonb_build_object(
        'items', v_items,
        'limit', v_safe_limit,
        'offset', v_safe_offset,
        'has_more', (jsonb_array_length(v_items) >= v_safe_limit)
    );
END;
$$;

-- ============================================================================
-- 3. TASKS & ANNOUNCEMENTS HARDENING (INSTRUCTION VERSIONS, REVIEW GUARD, REVISIONS)
-- ============================================================================

CREATE TABLE IF NOT EXISTS public.task_instruction_versions (
    id TEXT PRIMARY KEY,
    task_id TEXT NOT NULL REFERENCES public.tasks(id) ON DELETE CASCADE,
    organization_id TEXT NOT NULL REFERENCES public.organizations(id) ON DELETE CASCADE,
    version_number INT NOT NULL,
    title TEXT NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    priority TEXT NOT NULL,
    requires_photo_evidence BOOLEAN NOT NULL,
    due_at TIMESTAMPTZ,
    edited_by_uid UUID REFERENCES public.users(id) ON DELETE SET NULL,
    edited_by_name TEXT NOT NULL DEFAULT '',
    edit_reason TEXT NOT NULL DEFAULT '',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

ALTER TABLE public.task_instruction_versions ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON public.task_instruction_versions FROM PUBLIC, anon, authenticated;
GRANT SELECT ON public.task_instruction_versions TO authenticated;
GRANT ALL PRIVILEGES ON public.task_instruction_versions TO service_role;

DROP POLICY IF EXISTS p_task_inst_versions_select ON public.task_instruction_versions;
CREATE POLICY p_task_inst_versions_select ON public.task_instruction_versions FOR SELECT
    USING (
        COALESCE(public.current_staff_active(), FALSE)
        AND organization_id = public.current_staff_org_id()
    );

CREATE OR REPLACE FUNCTION public.fn_update_task(
    p_task_id TEXT,
    p_title TEXT,
    p_description TEXT DEFAULT '',
    p_priority TEXT DEFAULT 'NORMAL',
    p_requires_photo BOOLEAN DEFAULT TRUE,
    p_due_at TIMESTAMPTZ DEFAULT NULL,
    p_assignee_uids UUID[] DEFAULT ARRAY[]::UUID[],
    p_audit_reason TEXT DEFAULT 'Actualización administrativa de tarea',
    p_expected_version INT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_task public.tasks%ROWTYPE;
    v_clean_title TEXT := TRIM(COALESCE(p_title, ''));
    v_clean_reason TEXT := TRIM(COALESCE(p_audit_reason, ''));
    v_priority TEXT := UPPER(TRIM(COALESCE(p_priority, 'NORMAL')));
    v_valid_assignees UUID[];
    v_assignee RECORD;
    v_has_progress BOOLEAN := FALSE;
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND OR v_actor.role <> 'ADMIN' THEN
        RAISE EXCEPTION 'Solo un Administrador activo puede editar tareas.';
    END IF;

    SELECT * INTO v_task
    FROM public.tasks
    WHERE id = p_task_id AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Tarea no encontrada.'; END IF;
    IF v_task.status = 'CANCELLED' THEN
        RAISE EXCEPTION 'No se puede editar una tarea cancelada.';
    END IF;
    IF p_expected_version IS NOT NULL AND v_task.version <> p_expected_version THEN
        RAISE EXCEPTION 'CONFLICT: La tarea fue actualizada por otro usuario (versión %).', v_task.version;
    END IF;
    IF LENGTH(v_clean_title) < 3 THEN
        RAISE EXCEPTION 'El título es obligatorio.';
    END IF;
    IF LENGTH(v_clean_reason) < 4 THEN
        RAISE EXCEPTION 'Indica el motivo del cambio (mínimo 4 caracteres).';
    END IF;
    IF v_priority NOT IN ('LOW', 'NORMAL', 'HIGH', 'URGENT') THEN
        RAISE EXCEPTION 'Prioridad inválida.';
    END IF;

    SELECT EXISTS (
        SELECT 1 FROM public.task_assignments ta
        WHERE ta.task_id = v_task.id
          AND ta.status IN ('IN_PROGRESS', 'SUBMITTED', 'CORRECTION_REQUESTED', 'APPROVED')
    ) INTO v_has_progress;

    IF v_has_progress THEN
        INSERT INTO public.task_instruction_versions (
            id, task_id, organization_id, version_number, title, description, priority,
            requires_photo_evidence, due_at, edited_by_uid, edited_by_name, edit_reason
        ) VALUES (
            'tver_' || replace(gen_random_uuid()::text, '-', ''),
            v_task.id, v_actor.organization_id, v_task.version,
            v_task.title, v_task.description, v_task.priority,
            v_task.requires_photo_evidence, v_task.due_at,
            v_actor.id, v_actor.display_name, LEFT(v_clean_reason, 300)
        );
    END IF;

    UPDATE public.tasks
    SET title = LEFT(v_clean_title, 180),
        description = LEFT(TRIM(COALESCE(p_description, '')), 2000),
        priority = v_priority,
        requires_photo_evidence = COALESCE(p_requires_photo, TRUE),
        due_at = p_due_at,
        updated_by_uid = v_actor.id,
        version = v_task.version + 1,
        updated_at = NOW()
    WHERE id = v_task.id;

    IF p_assignee_uids IS NOT NULL AND CARDINALITY(p_assignee_uids) > 0 THEN
        SELECT ARRAY_AGG(DISTINCT u.id)
        INTO v_valid_assignees
        FROM public.users u
        WHERE u.id = ANY(p_assignee_uids)
          AND u.organization_id = v_actor.organization_id
          AND u.active = TRUE
          AND u.status = 'ACTIVE';

        IF v_valid_assignees IS NOT NULL AND CARDINALITY(v_valid_assignees) > 0 THEN
            -- Cancel unapproved / unsubmitted removed assignments; keep APPROVED untouched and flag SUBMITTED as CANCELLED_AFTER_SUBMISSION note
            UPDATE public.task_assignments
            SET status = 'CANCELLED',
                review_comment = CASE
                    WHEN status = 'SUBMITTED' THEN 'Entrega cerrada por reasignación administrativa: ' || LEFT(v_clean_reason, 180)
                    ELSE 'Reasignación administrativa: ' || LEFT(v_clean_reason, 200)
                END,
                version = version + 1,
                updated_at = NOW()
            WHERE task_id = v_task.id
              AND organization_id = v_actor.organization_id
              AND status IN ('PENDING', 'IN_PROGRESS', 'CORRECTION_REQUESTED', 'SUBMITTED')
              AND NOT (assignee_uid = ANY(v_valid_assignees));

            FOR v_assignee IN
                SELECT u.id, u.display_name
                FROM public.users u
                WHERE u.id = ANY(v_valid_assignees)
                  AND u.organization_id = v_actor.organization_id
            LOOP
                INSERT INTO public.task_assignments (
                    id, task_id, organization_id, assignee_uid, assignee_name, status, version
                )
                VALUES (
                    'tsa_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
                    v_task.id, v_actor.organization_id, v_assignee.id, v_assignee.display_name, 'PENDING', 1
                )
                ON CONFLICT (task_id, assignee_uid) DO UPDATE
                SET assignee_name = EXCLUDED.assignee_name,
                    status = CASE WHEN public.task_assignments.status = 'CANCELLED' THEN 'PENDING' ELSE public.task_assignments.status END,
                    version = public.task_assignments.version + 1,
                    updated_at = NOW();
            END LOOP;
        END IF;
    END IF;

    INSERT INTO public.task_events (
        id, task_id, assignment_id, organization_id, event_type,
        actor_uid, actor_name, actor_role, comment, metadata
    ) VALUES (
        'tev_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        v_task.id, NULL, v_actor.organization_id, 'TASK_EDITED',
        v_actor.id, v_actor.display_name, v_actor.role,
        LEFT(v_clean_reason, 400),
        jsonb_build_object('new_version', v_task.version + 1, 'priority', v_priority, 'instruction_archived', v_has_progress)
    );

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, summary, organization_id, created_at
    ) VALUES (
        'aud_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        'TASK_EDITED',
        v_actor.id, v_actor.display_name, v_actor.role, 'tasks', v_task.id,
        LEFT(v_clean_reason, 300),
        'Tarea editada: ' || LEFT(v_clean_title, 120),
        v_actor.organization_id, NOW()
    );

    RETURN jsonb_build_object('task_id', v_task.id, 'version', v_task.version + 1, 'instruction_archived', v_has_progress);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_review_task_assignment(
    p_assignment_id TEXT,
    p_decision TEXT,
    p_comment TEXT DEFAULT NULL,
    p_expected_version INT DEFAULT NULL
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
    v_decision TEXT := UPPER(TRIM(COALESCE(p_decision, '')));
    v_clean_comment TEXT := TRIM(COALESCE(p_comment, ''));
    v_ev_count INT := 0;
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND OR v_actor.role <> 'ADMIN' THEN
        RAISE EXCEPTION 'Solo un Administrador activo puede aprobar entregas o solicitar correcciones.';
    END IF;

    IF v_decision NOT IN ('APPROVED', 'CORRECTION_REQUESTED') THEN
        RAISE EXCEPTION 'Decisión inválida. Usa APPROVED o CORRECTION_REQUESTED.';
    END IF;

    SELECT * INTO v_assignment
    FROM public.task_assignments
    WHERE id = p_assignment_id AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Asignación no encontrada.'; END IF;

    SELECT * INTO v_task FROM public.tasks WHERE id = v_assignment.task_id AND organization_id = v_actor.organization_id;
    IF NOT FOUND OR v_task.status = 'CANCELLED' THEN
        RAISE EXCEPTION 'La tarea fue cancelada o no existe.';
    END IF;

    IF v_assignment.assignee_uid = v_actor.id THEN
        RAISE EXCEPTION 'Un usuario no puede aprobar ni dictaminar sus propias entregas.';
    END IF;
    IF v_assignment.status IN ('CANCELLED', 'APPROVED') THEN
        RAISE EXCEPTION 'Esta asignación ya está cerrada (%).', v_assignment.status;
    END IF;
    IF v_assignment.status <> 'SUBMITTED' THEN
        RAISE EXCEPTION 'Solo se puede aprobar o dictaminar una tarea que ya fue enviada a revisión.';
    END IF;
    IF p_expected_version IS NOT NULL AND v_assignment.version > p_expected_version THEN
        RAISE EXCEPTION 'CONFLICT: La entrega cambió recientemente en el servidor (versión %).', v_assignment.version;
    END IF;
    IF v_decision = 'CORRECTION_REQUESTED' AND LENGTH(v_clean_comment) < 4 THEN
        RAISE EXCEPTION 'Debes indicar el motivo de corrección (mínimo 4 caracteres).';
    END IF;

    IF v_decision = 'APPROVED' AND v_task.requires_photo_evidence THEN
        SELECT COUNT(*) INTO v_ev_count
        FROM public.task_evidences te
        WHERE te.assignment_id = v_assignment.id AND te.organization_id = v_actor.organization_id;
        IF v_ev_count = 0 THEN
            RAISE EXCEPTION 'Esta tarea exige evidencia fotográfica antes de poder aprobarse.';
        END IF;
    END IF;

    UPDATE public.task_assignments
    SET status = v_decision,
        reviewed_at = NOW(),
        reviewed_by_uid = v_actor.id,
        reviewed_by_name = v_actor.display_name,
        review_comment = NULLIF(LEFT(v_clean_comment, 1000), ''),
        version = v_assignment.version + 1,
        updated_at = NOW()
    WHERE id = v_assignment.id;

    INSERT INTO public.task_events (
        id, task_id, assignment_id, organization_id, event_type,
        actor_uid, actor_name, actor_role, comment, metadata
    ) VALUES (
        'tev_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        v_assignment.task_id, v_assignment.id, v_actor.organization_id,
        CASE WHEN v_decision = 'APPROVED' THEN 'ASSIGNMENT_APPROVED' ELSE 'CORRECTION_REQUESTED' END,
        v_actor.id, v_actor.display_name, v_actor.role,
        NULLIF(LEFT(v_clean_comment, 500), ''),
        jsonb_build_object('assignee_uid', v_assignment.assignee_uid)
    );

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, summary, organization_id, created_at
    ) VALUES (
        'aud_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        CASE WHEN v_decision = 'APPROVED' THEN 'TASK_ASSIGNMENT_APPROVED' ELSE 'TASK_CORRECTION_REQUESTED' END,
        v_actor.id, v_actor.display_name, v_actor.role, 'task_assignments', v_assignment.id,
        NULLIF(LEFT(v_clean_comment, 300), ''),
        'Entrega de ' || v_assignment.assignee_name || ': ' || v_decision,
        v_actor.organization_id, NOW()
    );

    RETURN jsonb_build_object('assignment_id', v_assignment.id, 'status', v_decision, 'version', v_assignment.version + 1);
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
    IF NOT FOUND THEN RAISE EXCEPTION 'Usuario inactivo.'; END IF;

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
    ) VALUES (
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
    ) VALUES (
        'tev_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        v_assignment.task_id, v_assignment.id, v_actor.organization_id, 'EVIDENCE_ATTACHED',
        v_actor.id, v_actor.display_name, v_actor.role,
        COALESCE(NULLIF(TRIM(COALESCE(p_caption, '')), ''), 'Evidencia fotográfica adjunta'),
        jsonb_build_object('evidence_id', v_ev_id, 'bytes', COALESCE(p_compressed_bytes, 0))
    );

    RETURN jsonb_build_object('evidence_id', v_ev_id, 'idempotent_replay', FALSE);
END;
$$;

ALTER TABLE public.announcements
    ADD COLUMN IF NOT EXISTS parent_announcement_id TEXT REFERENCES public.announcements(id) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS revision_number INT NOT NULL DEFAULT 1;

CREATE OR REPLACE FUNCTION public.fn_update_announcement(
    p_announcement_id TEXT,
    p_title TEXT,
    p_message TEXT,
    p_priority TEXT DEFAULT 'NORMAL',
    p_requires_confirmation BOOLEAN DEFAULT FALSE
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_ann public.announcements%ROWTYPE;
    v_read_count INT := 0;
    v_title TEXT := TRIM(COALESCE(p_title, ''));
    v_msg TEXT := TRIM(COALESCE(p_message, ''));
    v_priority TEXT := UPPER(TRIM(COALESCE(p_priority, 'NORMAL')));
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND OR v_actor.role <> 'ADMIN' THEN
        RAISE EXCEPTION 'Solo un Administrador activo puede editar comunicados.';
    END IF;
    IF LENGTH(v_title) < 3 OR LENGTH(v_msg) < 3 THEN
        RAISE EXCEPTION 'El título y el mensaje del comunicado son obligatorios (mínimo 3 caracteres).';
    END IF;
    IF v_priority NOT IN ('NORMAL', 'IMPORTANT') THEN
        RAISE EXCEPTION 'Prioridad inválida para comunicado.';
    END IF;

    SELECT * INTO v_ann
    FROM public.announcements
    WHERE id = p_announcement_id AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Comunicado no encontrado.'; END IF;
    IF NOT v_ann.is_active THEN RAISE EXCEPTION 'No se puede editar un comunicado eliminado.'; END IF;

    SELECT COUNT(*) INTO v_read_count
    FROM public.announcement_reads ar
    WHERE ar.announcement_id = v_ann.id;
    IF v_read_count > 0 THEN
        RAISE EXCEPTION 'Este comunicado ya fue leído por % empleado(s). Publica una nueva versión vinculada si necesitas corregir información.', v_read_count;
    END IF;

    UPDATE public.announcements
    SET title = LEFT(v_title, 180),
        message = LEFT(v_msg, 3000),
        priority = v_priority,
        requires_read_confirmation = COALESCE(p_requires_confirmation, v_ann.requires_read_confirmation),
        updated_by_uid = v_actor.id,
        updated_at = NOW()
    WHERE id = v_ann.id;

    RETURN jsonb_build_object('announcement_id', v_ann.id, 'updated', TRUE);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_create_announcement_revision(
    p_parent_announcement_id TEXT,
    p_title TEXT,
    p_message TEXT,
    p_priority TEXT DEFAULT 'NORMAL',
    p_audience_type TEXT DEFAULT 'ALL',
    p_requires_confirmation BOOLEAN DEFAULT FALSE,
    p_target_uids UUID[] DEFAULT ARRAY[]::UUID[],
    p_operation_id TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_parent public.announcements%ROWTYPE;
    v_created JSONB;
    v_new_id TEXT;
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND OR v_actor.role <> 'ADMIN' THEN
        RAISE EXCEPTION 'Solo un Administrador activo puede publicar correcciones de comunicados.';
    END IF;

    SELECT * INTO v_parent
    FROM public.announcements
    WHERE id = p_parent_announcement_id AND organization_id = v_actor.organization_id;
    IF NOT FOUND THEN RAISE EXCEPTION 'Comunicado original no encontrado.'; END IF;

    v_created := public.fn_create_announcement(
        p_title, p_message, p_priority, p_audience_type, p_requires_confirmation, p_target_uids, p_operation_id
    );
    v_new_id := v_created->>'announcement_id';

    UPDATE public.announcements
    SET parent_announcement_id = v_parent.id,
        revision_number = COALESCE(v_parent.revision_number, 1) + 1
    WHERE id = v_new_id AND organization_id = v_actor.organization_id;

    RETURN v_created || jsonb_build_object(
        'parent_announcement_id', v_parent.id,
        'revision_number', COALESCE(v_parent.revision_number, 1) + 1
    );
END;
$$;

-- ============================================================================
-- 4. GLOBAL PUBLIC / ANON FUNCTION PRIVILEGE SWEEP & EXPLICIT GRANTS
-- ============================================================================

REVOKE ALL ON FUNCTION public.fn_upsert_products_batch_v2(JSONB, TEXT, TEXT, TEXT, BIGINT, BIGINT, BIGINT, BIGINT, BIGINT, BIGINT, TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_upsert_products_batch_v2(JSONB, TEXT, TEXT, TEXT, BIGINT, BIGINT, BIGINT, BIGINT, BIGINT, BIGINT, TEXT, TEXT) TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.fn_upsert_products_batch(JSONB, TEXT, TEXT, TEXT, BIGINT, BIGINT, BIGINT, BIGINT, BIGINT, BIGINT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_upsert_products_batch(JSONB, TEXT, TEXT, TEXT, BIGINT, BIGINT, BIGINT, BIGINT, BIGINT, BIGINT) TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.fn_get_catalog_delta_keyset(BIGINT, BIGINT, TEXT, INT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_get_catalog_delta_keyset(BIGINT, BIGINT, TEXT, INT) TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.fn_get_catalog_delta(BIGINT, INT, INT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_get_catalog_delta(BIGINT, INT, INT) TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.fn_admin_confirm_product_classification(TEXT, TEXT, TEXT, TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_admin_confirm_product_classification(TEXT, TEXT, TEXT, TEXT, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_locate_merchandise(TEXT, TEXT, INT, INT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_locate_merchandise(TEXT, TEXT, INT, INT) TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.fn_report_analytics_summary(TIMESTAMPTZ, TIMESTAMPTZ, TEXT, UUID, TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_report_analytics_summary(TIMESTAMPTZ, TIMESTAMPTZ, TEXT, UUID, TEXT, TEXT) TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.fn_list_movements_page(TIMESTAMPTZ, TIMESTAMPTZ, TEXT, UUID, TEXT, INT, INT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_list_movements_page(TIMESTAMPTZ, TIMESTAMPTZ, TEXT, UUID, TEXT, INT, INT) TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.fn_list_incidents_page(TEXT, TIMESTAMPTZ, TIMESTAMPTZ, TEXT, INT, INT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_list_incidents_page(TEXT, TIMESTAMPTZ, TIMESTAMPTZ, TEXT, INT, INT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_update_task(TEXT, TEXT, TEXT, TEXT, BOOLEAN, TIMESTAMPTZ, UUID[], TEXT, INT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_update_task(TEXT, TEXT, TEXT, TEXT, BOOLEAN, TIMESTAMPTZ, UUID[], TEXT, INT) TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.fn_review_task_assignment(TEXT, TEXT, TEXT, INT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_review_task_assignment(TEXT, TEXT, TEXT, INT) TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.fn_attach_task_evidence(TEXT, TEXT, TEXT, TEXT, TEXT, BIGINT, TEXT, TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_attach_task_evidence(TEXT, TEXT, TEXT, TEXT, TEXT, BIGINT, TEXT, TEXT, TEXT) TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.fn_update_announcement(TEXT, TEXT, TEXT, TEXT, BOOLEAN) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_update_announcement(TEXT, TEXT, TEXT, TEXT, BOOLEAN) TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.fn_create_announcement_revision(TEXT, TEXT, TEXT, TEXT, TEXT, BOOLEAN, UUID[], TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_create_announcement_revision(TEXT, TEXT, TEXT, TEXT, TEXT, BOOLEAN, UUID[], TEXT) TO authenticated, service_role;

-- Ensure ZERO user-defined functions in public retain PUBLIC or anon EXECUTE privileges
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

NOTIFY pgrst, 'reload schema';
