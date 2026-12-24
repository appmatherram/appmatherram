-- =============================================================================
-- MATHERRAM Migration 0018 (202612230005):
-- Operational Settings RPC, Single-Product Admin Upsert RPC,
-- Catalog Import Review Findings RPC, and Catalog Classification Candidate List.
-- Forward-only migration.
-- =============================================================================

-- 1. Operational Settings Update RPC (Admin only)
CREATE OR REPLACE FUNCTION public.fn_update_operational_settings(
    p_lock_duration_seconds BIGINT DEFAULT 300,
    p_require_photo_on_incident BOOLEAN DEFAULT FALSE,
    p_allow_admin_duplicate_override BOOLEAN DEFAULT TRUE
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_setting_id TEXT;
    v_updated public.operational_settings%ROWTYPE;
BEGIN
    IF NOT COALESCE(public.current_staff_is_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo un Administrador activo puede modificar la configuración operativa.';
    END IF;
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;

    IF p_lock_duration_seconds IS NULL OR p_lock_duration_seconds < 60 OR p_lock_duration_seconds > 1800 THEN
        RAISE EXCEPTION 'La vigencia de reserva debe estar entre 60 y 1800 segundos.';
    END IF;

    v_setting_id := CASE
        WHEN v_actor.organization_id = 'matherram' THEN 'warehouse_default'
        ELSE v_actor.organization_id || '_warehouse_default'
    END;

    INSERT INTO public.operational_settings (
        id,
        lock_duration_seconds,
        require_photo_on_incident,
        allow_admin_duplicate_override,
        organization_id,
        updated_by_uid,
        updated_at
    ) VALUES (
        v_setting_id,
        p_lock_duration_seconds,
        COALESCE(p_require_photo_on_incident, FALSE),
        COALESCE(p_allow_admin_duplicate_override, TRUE),
        v_actor.organization_id,
        v_actor.id,
        NOW()
    )
    ON CONFLICT (id) DO UPDATE SET
        lock_duration_seconds = EXCLUDED.lock_duration_seconds,
        require_photo_on_incident = EXCLUDED.require_photo_on_incident,
        allow_admin_duplicate_override = EXCLUDED.allow_admin_duplicate_override,
        updated_by_uid = EXCLUDED.updated_by_uid,
        updated_at = NOW()
    WHERE public.operational_settings.organization_id = v_actor.organization_id
    RETURNING * INTO v_updated;

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role,
        target_collection, target_id, reason, summary, organization_id, created_at
    ) VALUES (
        'aud_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        'SETTINGS_UPDATED',
        v_actor.id,
        v_actor.display_name,
        v_actor.role,
        'operational_settings',
        v_setting_id,
        'Actualización de parámetros operativos',
        'Bloqueo=' || p_lock_duration_seconds || 's, FotoIncidencia=' || COALESCE(p_require_photo_on_incident, FALSE) || ', AnulacionDuplicado=' || COALESCE(p_allow_admin_duplicate_override, TRUE),
        v_actor.organization_id,
        NOW()
    );

    RETURN to_jsonb(v_updated);
END;
$$;

-- 2. Single-Product Admin/Supervisor Upsert + Modification Log RPC
CREATE OR REPLACE FUNCTION public.fn_admin_upsert_single_product(
    p_product JSONB,
    p_action TEXT DEFAULT 'UPDATED',
    p_summary TEXT DEFAULT ''
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_id TEXT := NULLIF(TRIM(COALESCE(p_product->>'internal_product_id', '')), '');
    v_existed BOOLEAN := FALSE;
    v_next_version BIGINT := 1;
    v_cv_id TEXT;
    v_total_count INT := 0;
    v_active_count INT := 0;
    v_row public.products%ROWTYPE;
    v_clean_action TEXT := UPPER(COALESCE(NULLIF(TRIM(p_action), ''), 'UPDATED'));
    v_clean_summary TEXT := NULLIF(TRIM(COALESCE(p_summary, '')), '');
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Permiso denegado: solo Supervisor o Administrador pueden modificar productos del catálogo.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;
    IF v_id IS NULL THEN
        RAISE EXCEPTION 'internal_product_id es obligatorio.';
    END IF;

    v_cv_id := CASE WHEN v_actor.organization_id = 'matherram' THEN 'matherram_main' ELSE v_actor.organization_id || '_main' END;
    PERFORM pg_advisory_xact_lock(hashtext('catalog_ver|' || v_actor.organization_id));

    SELECT current_version INTO v_next_version FROM public.catalog_versions WHERE id = v_cv_id FOR UPDATE;
    IF v_next_version IS NULL THEN
        INSERT INTO public.catalog_versions (id, organization_id, current_version, updated_by_uid, updated_by_name)
        VALUES (v_cv_id, v_actor.organization_id, 0, v_actor.id, v_actor.display_name)
        ON CONFLICT (id) DO NOTHING;
        SELECT current_version INTO v_next_version FROM public.catalog_versions WHERE id = v_cv_id FOR UPDATE;
    END IF;
    v_next_version := COALESCE(v_next_version, 0) + 1;

    SELECT EXISTS (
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
        COALESCE(p_product->>'product_name', ''),
        COALESCE(p_product->>'original_code1', ''),
        COALESCE(p_product->>'original_code2', ''),
        COALESCE(p_product->>'normalized_code1', ''),
        COALESCE(p_product->>'normalized_code2', ''),
        p_product->>'identified_provider_code',
        p_product->>'identified_barcode',
        p_product->>'identified_barcode_format',
        p_product->>'code_classification_note',
        COALESCE(p_product->'additional_equivalences', '[]'::jsonb),
        '[]'::jsonb,
        '[]'::jsonb,
        COALESCE(NULLIF(p_product->>'unit_of_measure', ''), 'PZA'),
        p_product->>'presentation',
        p_product->>'supplier_name',
        COALESCE((p_product->>'active')::boolean, TRUE),
        COALESCE((p_product->>'has_corrupted_code')::boolean, FALSE),
        p_product->>'corruption_note',
        p_product->>'import_batch_id',
        COALESCE((p_product->>'modification_count')::bigint, 0),
        v_next_version,
        v_actor.organization_id,
        NOW(),
        CASE WHEN COALESCE((p_product->>'active')::boolean, TRUE) THEN NULL ELSE NOW() END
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
        unit_of_measure = EXCLUDED.unit_of_measure,
        presentation = EXCLUDED.presentation,
        supplier_name = EXCLUDED.supplier_name,
        active = EXCLUDED.active,
        has_corrupted_code = EXCLUDED.has_corrupted_code,
        corruption_note = EXCLUDED.corruption_note,
        modification_count = public.products.modification_count + 1,
        sync_version = v_next_version,
        updated_at = NOW(),
        deleted_at = CASE WHEN EXCLUDED.active THEN NULL ELSE COALESCE(public.products.deleted_at, NOW()) END
    WHERE public.products.organization_id = v_actor.organization_id
    RETURNING * INTO v_row;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'No tienes acceso a este producto o pertenece a otra organización.';
    END IF;

    SELECT COUNT(*), COUNT(*) FILTER (WHERE active = TRUE)
    INTO v_total_count, v_active_count
    FROM public.products
    WHERE organization_id = v_actor.organization_id;

    UPDATE public.catalog_versions
    SET current_version = v_next_version,
        total_products = v_total_count,
        active_products = v_active_count,
        updated_by_uid = v_actor.id,
        updated_by_name = v_actor.display_name,
        updated_at = NOW()
    WHERE id = v_cv_id;

    INSERT INTO public.product_modification_logs (
        id, internal_product_id, action, summary, actor_uid, actor_name, organization_id, created_at
    ) VALUES (
        'pmod_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        v_id,
        v_clean_action,
        COALESCE(v_clean_summary, (CASE WHEN v_existed THEN 'Producto actualizado: ' ELSE 'Producto creado: ' END) || v_row.product_name),
        v_actor.id,
        v_actor.display_name,
        v_actor.organization_id,
        NOW()
    );

    RETURN jsonb_build_object(
        'product', to_jsonb(v_row),
        'sync_version', v_next_version,
        'existed', v_existed
    );
END;
$$;

-- 3. Record Catalog Import Review Findings (Incidents + Notification) atomically
CREATE OR REPLACE FUNCTION public.fn_record_catalog_import_review_findings(
    p_batch_id TEXT,
    p_file_name TEXT DEFAULT '',
    p_findings JSONB DEFAULT '[]'::jsonb,
    p_conflict_count BIGINT DEFAULT 0,
    p_needs_review_count BIGINT DEFAULT 0
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_item JSONB;
    v_inserted INT := 0;
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Permiso denegado: solo Supervisor o Administrador pueden registrar hallazgos de importación.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    FOR v_item IN SELECT * FROM jsonb_array_elements(COALESCE(p_findings, '[]'::jsonb))
    LOOP
        INSERT INTO public.incidents (
            id, invoice_id, invoice_folio, item_id, movement_id, product_code,
            product_description, incident_type, category, status, reason,
            reported_by_uid, reported_by_name, organization_id, created_at, updated_at
        ) VALUES (
            COALESCE(NULLIF(v_item->>'id', ''), 'inc_' || REPLACE(gen_random_uuid()::TEXT, '-', '')),
            'CATALOG_IMPORT',
            COALESCE(NULLIF(TRIM(p_file_name), ''), p_batch_id, 'CATALOG_IMPORT'),
            NULLIF(v_item->>'item_id', ''),
            NULL,
            COALESCE(v_item->>'product_code', ''),
            NULLIF(v_item->>'product_description', ''),
            COALESCE(NULLIF(v_item->>'incident_type', ''), 'CORRUPTED_CODE'),
            'CATALOG_REVIEW',
            'OPEN',
            COALESCE(v_item->>'reason', 'Hallazgo durante importación de catálogo'),
            v_actor.id,
            v_actor.display_name,
            v_actor.organization_id,
            NOW(),
            NOW()
        )
        ON CONFLICT (id) DO NOTHING;

        IF FOUND THEN
            v_inserted := v_inserted + 1;
        END IF;
    END LOOP;

    IF COALESCE(p_conflict_count, 0) > 0 OR COALESCE(p_needs_review_count, 0) > 0 THEN
        INSERT INTO public.notifications (
            id, target_role, type, title, body, reference_collection, reference_id,
            read_by_uids, created_by_uid, organization_id, created_at
        ) VALUES (
            'ntf_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
            'ADMIN',
            'PRODUCT_CONFLICT',
            'Revisión recomendada tras importar catálogo',
            'Archivo ' || COALESCE(NULLIF(TRIM(p_file_name), ''), p_batch_id) || ': ' ||
                COALESCE(p_conflict_count, 0) || ' conflicto(s), ' ||
                COALESCE(p_needs_review_count, 0) || ' producto(s) por revisar.',
            'inventoryImportBatches',
            COALESCE(p_batch_id, ''),
            '[]'::jsonb,
            v_actor.id,
            v_actor.organization_id,
            NOW()
        );
    END IF;

    RETURN jsonb_build_object('inserted_incidents', v_inserted);
END;
$$;

-- 4. Paginated Catalog Classification Review Candidates (Admin/Supervisor)
CREATE OR REPLACE FUNCTION public.fn_list_catalog_classification_candidates(
    p_query TEXT DEFAULT '',
    p_only_pending BOOLEAN DEFAULT TRUE,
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
    v_org TEXT := public.current_staff_org_id();
    v_q TEXT := LOWER(TRIM(COALESCE(p_query, '')));
    v_safe_limit INT := LEAST(GREATEST(COALESCE(p_limit, 40), 1), 100);
    v_safe_offset INT := GREATEST(COALESCE(p_offset, 0), 0);
    v_items JSONB;
    v_total BIGINT := 0;
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) OR v_org IS NULL THEN
        RAISE EXCEPTION 'Permiso denegado: solo Supervisor o Administrador pueden revisar clasificación de códigos.';
    END IF;

    SELECT COUNT(*)
    INTO v_total
    FROM public.products p
    WHERE p.organization_id = v_org
      AND p.active = TRUE
      AND (
          NOT COALESCE(p_only_pending, TRUE)
          OR p.has_corrupted_code = TRUE
          OR COALESCE(p.identified_provider_code, '') = ''
          OR COALESCE(p.identified_barcode, '') = ''
          OR COALESCE(p.code_classification_note, '') = ''
      )
      AND (
          v_q = ''
          OR LOWER(p.product_name) LIKE '%' || v_q || '%'
          OR LOWER(p.original_code1) LIKE '%' || v_q || '%'
          OR LOWER(p.original_code2) LIKE '%' || v_q || '%'
          OR LOWER(COALESCE(p.identified_provider_code, '')) LIKE '%' || v_q || '%'
          OR LOWER(COALESCE(p.identified_barcode, '')) LIKE '%' || v_q || '%'
      );

    SELECT COALESCE(jsonb_agg(to_jsonb(t)), '[]'::jsonb)
    INTO v_items
    FROM (
        SELECT
            p.internal_product_id,
            p.product_name,
            p.original_code1,
            p.original_code2,
            p.normalized_code1,
            p.normalized_code2,
            p.identified_provider_code,
            p.identified_barcode,
            p.identified_barcode_format,
            p.code_classification_note,
            p.additional_equivalences,
            p.unit_of_measure,
            p.presentation,
            p.supplier_name,
            p.active,
            p.has_corrupted_code,
            p.corruption_note,
            p.import_batch_id,
            p.modification_count,
            p.sync_version,
            p.organization_id,
            p.created_at,
            p.updated_at,
            p.deleted_at
        FROM public.products p
        WHERE p.organization_id = v_org
          AND p.active = TRUE
          AND (
              NOT COALESCE(p_only_pending, TRUE)
              OR p.has_corrupted_code = TRUE
              OR COALESCE(p.identified_provider_code, '') = ''
              OR COALESCE(p.identified_barcode, '') = ''
              OR COALESCE(p.code_classification_note, '') = ''
          )
          AND (
              v_q = ''
              OR LOWER(p.product_name) LIKE '%' || v_q || '%'
              OR LOWER(p.original_code1) LIKE '%' || v_q || '%'
              OR LOWER(p.original_code2) LIKE '%' || v_q || '%'
              OR LOWER(COALESCE(p.identified_provider_code, '')) LIKE '%' || v_q || '%'
              OR LOWER(COALESCE(p.identified_barcode, '')) LIKE '%' || v_q || '%'
          )
        ORDER BY p.has_corrupted_code DESC, p.updated_at DESC, p.internal_product_id ASC
        LIMIT v_safe_limit
        OFFSET v_safe_offset
    ) t;

    RETURN jsonb_build_object(
        'items', v_items,
        'total', v_total,
        'limit', v_safe_limit,
        'offset', v_safe_offset,
        'has_more', (v_safe_offset + jsonb_array_length(v_items)) < v_total
    );
END;
$$;

-- Hardened permissions on all 4 new RPCs
REVOKE EXECUTE ON FUNCTION public.fn_update_operational_settings(BIGINT, BOOLEAN, BOOLEAN) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_update_operational_settings(BIGINT, BOOLEAN, BOOLEAN) TO authenticated, service_role;

REVOKE EXECUTE ON FUNCTION public.fn_admin_upsert_single_product(JSONB, TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_admin_upsert_single_product(JSONB, TEXT, TEXT) TO authenticated, service_role;

REVOKE EXECUTE ON FUNCTION public.fn_record_catalog_import_review_findings(TEXT, TEXT, JSONB, BIGINT, BIGINT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_record_catalog_import_review_findings(TEXT, TEXT, JSONB, BIGINT, BIGINT) TO authenticated, service_role;

REVOKE EXECUTE ON FUNCTION public.fn_list_catalog_classification_candidates(TEXT, BOOLEAN, INT, INT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_list_catalog_classification_candidates(TEXT, BOOLEAN, INT, INT) TO authenticated, service_role;

NOTIFY pgrst, 'reload schema';
