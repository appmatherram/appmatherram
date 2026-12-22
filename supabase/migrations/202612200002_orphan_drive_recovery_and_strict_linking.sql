-- MATHERRAM Migration 0007:
-- 1. Strict linking RLS & lookup across invoices, invoice_documents, drive_files, and evidence_photos
-- 2. Upgrade fn_is_drive_file_referenced to detect active references across all linking columns & org-scoped hashes
-- 3. Upgrade fn_delete_unstarted_invoice & fn_delete_reception_complete to resolve files via all real references,
--    detect missing links explicitly (unlinked_files / linking_warnings), and never mark incomplete physical deletions as verified
-- 4. Upgrade fn_prune_ephemeral_tables so unreferenced drive_files metadata is queued in drive_deletion_queue before removal
-- 5. Add server-only fn_classify_and_recover_orphans for safe orphan detection & recovery without touching files of active receptions
-- Forward-only migration. Preserves all previous migrations and leaves public.products catalog untouched.

-- ============================================================================
-- 1. ALLOW ACTIVE SUPERVISOR/ADMIN UPSERT (INSERT + UPDATE) ON invoice_documents
-- ============================================================================

DROP POLICY IF EXISTS p_inv_docs_write ON public.invoice_documents;
CREATE POLICY p_inv_docs_write ON public.invoice_documents
    FOR INSERT WITH CHECK (
        public.current_staff_is_supervisor_or_admin()
        AND organization_id = (
            SELECT u.organization_id
            FROM public.users u
            WHERE u.id = auth.uid()
              AND u.active = TRUE
              AND u.status = 'ACTIVE'
            LIMIT 1
        )
    );

DROP POLICY IF EXISTS p_inv_docs_update ON public.invoice_documents;
CREATE POLICY p_inv_docs_update ON public.invoice_documents
    FOR UPDATE
    USING (
        public.current_staff_is_supervisor_or_admin()
        AND organization_id = (
            SELECT u.organization_id
            FROM public.users u
            WHERE u.id = auth.uid()
              AND u.active = TRUE
              AND u.status = 'ACTIVE'
            LIMIT 1
        )
    )
    WITH CHECK (
        public.current_staff_is_supervisor_or_admin()
        AND organization_id = (
            SELECT u.organization_id
            FROM public.users u
            WHERE u.id = auth.uid()
              AND u.active = TRUE
              AND u.status = 'ACTIVE'
            LIMIT 1
        )
    );

-- ============================================================================
-- 2. ENHANCED REFERENCE CHECK FOR GOOGLE DRIVE FILES (PDF, XML, EVIDENCE)
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_is_drive_file_referenced(
    p_drive_row_id TEXT DEFAULT NULL,
    p_drive_file_id TEXT DEFAULT NULL
)
RETURNS BOOLEAN
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_row_id TEXT := NULLIF(TRIM(COALESCE(p_drive_row_id, '')), '');
    v_file_id TEXT := NULLIF(TRIM(COALESCE(p_drive_file_id, '')), '');
    v_df public.drive_files%ROWTYPE;
    v_row_prefix TEXT;
    v_file_prefix TEXT;
BEGIN
    IF v_row_id IS NOT NULL THEN
        v_row_prefix := 'drive://' || v_row_id || '/%';
        IF EXISTS (
            SELECT 1 FROM public.invoices i
            WHERE i.drive_pdf_file_id = v_row_id
               OR i.drive_xml_file_id = v_row_id
               OR i.storage_pdf_path = ('drive://' || v_row_id)
               OR i.storage_pdf_path LIKE v_row_prefix
               OR i.storage_xml_path = ('drive://' || v_row_id)
               OR i.storage_xml_path LIKE v_row_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.invoice_documents d
            WHERE d.drive_file_id = v_row_id
               OR d.storage_path = ('drive://' || v_row_id)
               OR d.storage_path LIKE v_row_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.evidence_photos e
            WHERE e.drive_file_id = v_row_id
               OR e.storage_path = ('drive://' || v_row_id)
               OR e.storage_path LIKE v_row_prefix
               OR e.thumbnail_storage_path = ('drive://' || v_row_id)
               OR e.thumbnail_storage_path LIKE v_row_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.backup_manifests b
            WHERE b.drive_file_id = v_row_id
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.incidents inc
            WHERE inc.evidence_photo_uri = ('drive://' || v_row_id)
               OR inc.evidence_photo_uri LIKE v_row_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.reception_allocations ra
            WHERE ra.evidence_storage_path = ('drive://' || v_row_id)
               OR ra.evidence_storage_path LIKE v_row_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        SELECT * INTO v_df FROM public.drive_files df WHERE df.id = v_row_id LIMIT 1;
        IF FOUND THEN
            IF v_df.invoice_id IS NOT NULL AND EXISTS (
                SELECT 1 FROM public.invoices i
                WHERE i.id = v_df.invoice_id
                  AND i.organization_id = v_df.organization_id
            ) THEN
                RETURN TRUE;
            END IF;

            IF COALESCE(TRIM(v_df.drive_file_id), '') <> '' AND EXISTS (
                SELECT 1 FROM public.invoices i
                WHERE i.drive_pdf_file_id = TRIM(v_df.drive_file_id)
                   OR i.drive_xml_file_id = TRIM(v_df.drive_file_id)
            ) THEN
                RETURN TRUE;
            END IF;

            IF COALESCE(TRIM(v_df.sha256_hash), '') <> '' THEN
                IF v_df.category IN ('FACTURA_PDF', 'FACTURA_XML') AND EXISTS (
                    SELECT 1 FROM public.invoices i
                    WHERE i.organization_id = v_df.organization_id
                      AND (i.file_sha256 = v_df.sha256_hash OR i.xml_sha256 = v_df.sha256_hash)
                ) THEN
                    RETURN TRUE;
                END IF;

                IF v_df.category = 'EVIDENCIA_FOTO' AND EXISTS (
                    SELECT 1 FROM public.evidence_photos e
                    WHERE e.organization_id = v_df.organization_id
                      AND e.sha256_hash = v_df.sha256_hash
                ) THEN
                    RETURN TRUE;
                END IF;
            END IF;
        END IF;
    END IF;

    IF v_file_id IS NOT NULL THEN
        v_file_prefix := 'drive://' || v_file_id || '/%';
        IF EXISTS (
            SELECT 1 FROM public.invoices i
            WHERE i.drive_pdf_file_id = v_file_id
               OR i.drive_xml_file_id = v_file_id
               OR i.storage_pdf_path = ('drive://' || v_file_id)
               OR i.storage_pdf_path LIKE v_file_prefix
               OR i.storage_xml_path = ('drive://' || v_file_id)
               OR i.storage_xml_path LIKE v_file_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.invoice_documents d
            WHERE d.drive_file_id = v_file_id
               OR d.storage_path = ('drive://' || v_file_id)
               OR d.storage_path LIKE v_file_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.evidence_photos e
            WHERE e.drive_file_id = v_file_id
               OR e.storage_path = ('drive://' || v_file_id)
               OR e.storage_path LIKE v_file_prefix
               OR e.thumbnail_storage_path = ('drive://' || v_file_id)
               OR e.thumbnail_storage_path LIKE v_file_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.backup_manifests b
            WHERE b.drive_file_id = v_file_id
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.drive_files df
            WHERE df.drive_file_id = v_file_id
              AND (v_row_id IS NULL OR df.id <> v_row_id)
              AND (
                  (df.invoice_id IS NOT NULL AND EXISTS (
                      SELECT 1 FROM public.invoices i
                      WHERE i.id = df.invoice_id
                        AND i.organization_id = df.organization_id
                  ))
                  OR EXISTS (
                      SELECT 1 FROM public.invoices i
                      WHERE i.drive_pdf_file_id = df.id
                         OR i.drive_xml_file_id = df.id
                         OR i.drive_pdf_file_id = df.drive_file_id
                         OR i.drive_xml_file_id = df.drive_file_id
                  )
                  OR EXISTS (
                      SELECT 1 FROM public.invoice_documents d
                      WHERE d.drive_file_id = df.id OR d.drive_file_id = df.drive_file_id
                  )
                  OR EXISTS (
                      SELECT 1 FROM public.evidence_photos e
                      WHERE e.drive_file_id = df.id OR e.drive_file_id = df.drive_file_id
                  )
                  OR EXISTS (
                      SELECT 1 FROM public.backup_manifests b
                      WHERE b.drive_file_id = df.id OR b.drive_file_id = df.drive_file_id
                  )
              )
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.drive_files df
            JOIN public.invoices i
              ON i.organization_id = df.organization_id
             AND (i.file_sha256 = df.sha256_hash OR i.xml_sha256 = df.sha256_hash)
            WHERE df.drive_file_id = v_file_id
              AND COALESCE(TRIM(df.sha256_hash), '') <> ''
              AND df.category IN ('FACTURA_PDF', 'FACTURA_XML')
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.drive_files df
            JOIN public.evidence_photos e
              ON e.organization_id = df.organization_id
             AND e.sha256_hash = df.sha256_hash
            WHERE df.drive_file_id = v_file_id
              AND COALESCE(TRIM(df.sha256_hash), '') <> ''
              AND df.category = 'EVIDENCIA_FOTO'
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.invoice_documents d
            WHERE d.storage_path = ('drive://' || v_file_id)
               OR d.storage_path LIKE v_file_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.evidence_photos e
            WHERE e.storage_path = ('drive://' || v_file_id)
               OR e.storage_path LIKE v_file_prefix
               OR e.thumbnail_storage_path = ('drive://' || v_file_id)
               OR e.thumbnail_storage_path LIKE v_file_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.incidents inc
            WHERE inc.evidence_photo_uri = ('drive://' || v_file_id)
               OR inc.evidence_photo_uri LIKE v_file_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.reception_allocations ra
            WHERE ra.evidence_storage_path = ('drive://' || v_file_id)
               OR ra.evidence_storage_path LIKE v_file_prefix
        ) THEN
            RETURN TRUE;
        END IF;
    END IF;

    RETURN FALSE;
END;
$$;

-- ============================================================================
-- 3. ATOMIC RECEPTION DELETION WITH FULL REFERENCE LOOKUP & LINK VERIFICATION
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
    v_existing_op JSONB;
    v_pending_drive_ids TEXT[] := ARRAY[]::TEXT[];
    v_candidate_row_ids TEXT[] := ARRAY[]::TEXT[];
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
        SELECT o.result_json INTO v_existing_op
        FROM public.operation_ids o
        JOIN public.users u ON u.id = o.actor_uid
        WHERE o.operation_id = v_clean_op_id
          AND o.op_type = 'DELETE_RECEPTION'
          AND u.organization_id = v_actor.organization_id;
        IF FOUND THEN
            SELECT COALESCE(array_agg(q.drive_file_id ORDER BY q.created_at), ARRAY[]::TEXT[])
            INTO v_pending_drive_ids
            FROM public.drive_deletion_queue q
            WHERE q.organization_id = v_actor.organization_id
              AND q.source_invoice_id = p_invoice_id
              AND q.status IN ('PENDING', 'FAILED');

            RETURN v_existing_op || jsonb_build_object(
                'idempotent_replay', TRUE,
                'drive_file_ids_to_delete', to_jsonb(COALESCE(v_pending_drive_ids, ARRAY[]::TEXT[]))
            );
        END IF;
    END IF;

    SELECT * INTO v_inv FROM public.invoices WHERE id = p_invoice_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Recepción/factura no encontrada.';
    END IF;

    IF v_inv.organization_id IS DISTINCT FROM v_actor.organization_id THEN
        RAISE EXCEPTION 'La recepción no pertenece a la organización del usuario.';
    END IF;

    -- Gather all storage paths associated with this reception before deleting records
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

    -- Gather all candidate drive_files row IDs or Google drive_file_ids using EVERY real reference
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

    -- Verify expected documents vs active drive_files links BEFORE deleting records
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

    -- Atomic delete of invoice & cascading child tables
    DELETE FROM public.invoices
    WHERE id = p_invoice_id
      AND organization_id = v_actor.organization_id;

    DELETE FROM public.notifications
    WHERE reference_id = p_invoice_id
      AND organization_id = v_inv.organization_id;

    DELETE FROM public.operation_ids o
    USING public.users u
    WHERE o.actor_uid = u.id
      AND u.organization_id = v_inv.organization_id
      AND o.invoice_id = p_invoice_id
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
        'storage_paths_deleted', to_jsonb(COALESCE(v_storage_paths, ARRAY[]::TEXT[]))
    );

    IF v_clean_op_id IS NOT NULL THEN
        INSERT INTO public.operation_ids (operation_id, op_type, actor_uid, invoice_id, result_json)
        VALUES (v_clean_op_id, 'DELETE_RECEPTION', v_actor.id, p_invoice_id, v_result)
        ON CONFLICT (operation_id) DO NOTHING;
    END IF;

    RETURN v_result;
END;
$$;

-- ============================================================================
-- 4. ATOMIC UNSTARTED INVOICE DELETION WITH LINK VERIFICATION
-- ============================================================================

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
    v_existing_op JSONB;
    v_pending_drive_ids TEXT[] := ARRAY[]::TEXT[];
    v_mov_count INT := 0;
    v_candidate_row_ids TEXT[] := ARRAY[]::TEXT[];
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
        SELECT o.result_json INTO v_existing_op
        FROM public.operation_ids o
        JOIN public.users u ON u.id = o.actor_uid
        WHERE o.operation_id = v_clean_op_id
          AND o.op_type = 'DELETE_UNSTARTED_INVOICE'
          AND u.organization_id = v_actor.organization_id;
        IF FOUND THEN
            SELECT COALESCE(array_agg(q.drive_file_id ORDER BY q.created_at), ARRAY[]::TEXT[])
            INTO v_pending_drive_ids
            FROM public.drive_deletion_queue q
            WHERE q.organization_id = v_actor.organization_id
              AND q.source_invoice_id = p_invoice_id
              AND q.status IN ('PENDING', 'FAILED');

            RETURN v_existing_op || jsonb_build_object(
                'idempotent_replay', TRUE,
                'drive_file_ids_to_delete', to_jsonb(COALESCE(v_pending_drive_ids, ARRAY[]::TEXT[]))
            );
        END IF;
    END IF;

    SELECT * INTO v_inv FROM public.invoices WHERE id = p_invoice_id FOR UPDATE;
    IF NOT FOUND THEN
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

    -- Verify expected documents vs active drive_files links BEFORE deleting records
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

    DELETE FROM public.invoices
    WHERE id = p_invoice_id
      AND organization_id = v_actor.organization_id;

    DELETE FROM public.notifications
    WHERE reference_id = p_invoice_id
      AND organization_id = v_inv.organization_id;

    DELETE FROM public.operation_ids o
    USING public.users u
    WHERE o.actor_uid = u.id
      AND u.organization_id = v_inv.organization_id
      AND o.invoice_id = p_invoice_id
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
        'storage_paths_deleted', to_jsonb(COALESCE(v_storage_paths, ARRAY[]::TEXT[]))
    );

    IF v_clean_op_id IS NOT NULL THEN
        INSERT INTO public.operation_ids (operation_id, op_type, actor_uid, invoice_id, result_json)
        VALUES (v_clean_op_id, 'DELETE_UNSTARTED_INVOICE', v_actor.id, p_invoice_id, v_result)
        ON CONFLICT (operation_id) DO NOTHING;
    END IF;

    RETURN v_result;
END;
$$;

-- ============================================================================
-- 5. SAFE EPHEMERAL PRUNING: ENQUEUE TO drive_deletion_queue BEFORE DELETING METADATA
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
    v_actor public.users%ROWTYPE;
    v_has_org_scope BOOLEAN := FALSE;
    v_op_ids_deleted INT := 0;
    v_locks_deleted INT := 0;
    v_notif_deleted INT := 0;
    v_orphan_drive_deleted INT := 0;
    v_orphan_drive_queued INT := 0;
    v_row RECORD;
BEGIN
    IF COALESCE(auth.role(), '') = 'service_role' THEN
        v_has_org_scope := FALSE;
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
        v_has_org_scope := TRUE;
    END IF;

    IF v_has_org_scope THEN
        DELETE FROM public.operation_ids o
        USING public.users u
        WHERE o.actor_uid = u.id
          AND u.organization_id = v_actor.organization_id
          AND o.created_at < v_cutoff;
        GET DIAGNOSTICS v_op_ids_deleted = ROW_COUNT;

        DELETE FROM public.count_locks
        WHERE organization_id = v_actor.organization_id
          AND (active = FALSE OR expires_at_epoch_ms < (v_now_ms - 86400000));
        GET DIAGNOSTICS v_locks_deleted = ROW_COUNT;

        DELETE FROM public.notifications
        WHERE organization_id = v_actor.organization_id
          AND created_at < v_notif_cutoff;
        GET DIAGNOSTICS v_notif_deleted = ROW_COUNT;
    ELSE
        DELETE FROM public.operation_ids WHERE created_at < v_cutoff;
        GET DIAGNOSTICS v_op_ids_deleted = ROW_COUNT;

        DELETE FROM public.count_locks WHERE active = FALSE OR expires_at_epoch_ms < (v_now_ms - 86400000);
        GET DIAGNOSTICS v_locks_deleted = ROW_COUNT;

        DELETE FROM public.notifications WHERE created_at < v_notif_cutoff;
        GET DIAGNOSTICS v_notif_deleted = ROW_COUNT;
    END IF;

    -- CRITICAL: Queue unreferenced non-backup drive_files rows for Drive deletion BEFORE removing metadata!
    FOR v_row IN
        SELECT df.id, df.drive_file_id, df.organization_id, df.invoice_id, df.reception_label
        FROM public.drive_files df
        WHERE df.category <> 'RESPALDO'
          AND df.created_at < NOW() - INTERVAL '15 minutes'
          AND (NOT v_has_org_scope OR df.organization_id = v_actor.organization_id)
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
        'operation_ids_deleted', v_op_ids_deleted,
        'count_locks_deleted', v_locks_deleted,
        'notifications_deleted', v_notif_deleted,
        'orphan_drive_files_deleted', v_orphan_drive_deleted,
        'orphan_drive_files_queued', v_orphan_drive_queued
    );
END;
$$;

-- ============================================================================
-- 6. SERVER-ONLY PRE-DELETE REFERENCE RE-VERIFICATION (TOCTOU GUARD)
-- ============================================================================

DROP FUNCTION IF EXISTS public.fn_reverify_drive_file_before_delete(TEXT, TEXT, TEXT, UUID);

CREATE OR REPLACE FUNCTION public.fn_reverify_drive_file_before_delete(
    p_org_id TEXT,
    p_queue_id TEXT,
    p_drive_file_id TEXT,
    p_actor_uid UUID DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_item public.drive_deletion_queue%ROWTYPE;
    v_clean_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_clean_drive_id TEXT := NULLIF(TRIM(COALESCE(p_drive_file_id, '')), '');
    v_referenced BOOLEAN := FALSE;
    v_cross_org BOOLEAN := FALSE;
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_reverify_drive_file_before_delete solo puede invocarse desde el servidor (service_role).';
    END IF;

    IF v_clean_org_id IS NULL OR v_clean_drive_id IS NULL THEN
        RAISE EXCEPTION 'Se requieren p_org_id y p_drive_file_id para reverificar antes de borrar.';
    END IF;

    IF p_actor_uid IS NOT NULL THEN
        SELECT * INTO v_actor
        FROM public.users
        WHERE id = p_actor_uid
          AND active = TRUE
          AND status = 'ACTIVE'
          AND role IN ('ADMIN', 'SUPERVISOR');
        IF NOT FOUND OR v_actor.organization_id IS DISTINCT FROM v_clean_org_id THEN
            RAISE EXCEPTION 'Acceso denegado: usuario no autorizado para reverificar borrado en esta organización.';
        END IF;
    END IF;

    SELECT * INTO v_item
    FROM public.drive_deletion_queue
    WHERE id = p_queue_id
      AND organization_id = v_clean_org_id
      AND drive_file_id = v_clean_drive_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RETURN jsonb_build_object(
            'can_delete', FALSE,
            'reason', 'Elemento de cola no encontrado en la organización autorizada'
        );
    END IF;

    v_referenced := public.fn_is_drive_file_referenced(NULL, v_clean_drive_id);

    SELECT EXISTS (
        SELECT 1 FROM public.drive_files df
        WHERE df.drive_file_id = v_clean_drive_id
          AND df.organization_id IS DISTINCT FROM v_clean_org_id
    ) OR EXISTS (
        SELECT 1 FROM public.drive_deletion_queue q
        WHERE q.drive_file_id = v_clean_drive_id
          AND q.organization_id IS DISTINCT FROM v_clean_org_id
          AND q.status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
    ) INTO v_cross_org;

    IF v_referenced OR v_cross_org THEN
        UPDATE public.drive_deletion_queue
        SET status = 'COMPLETED',
            last_error = 'Omitido en reverificación previa al borrado: archivo aún utilizado',
            completed_at = NOW(),
            updated_at = NOW()
        WHERE id = v_item.id
          AND organization_id = v_clean_org_id;

        RETURN jsonb_build_object(
            'can_delete', FALSE,
            'reason', CASE
                WHEN v_cross_org THEN 'Archivo asociado a otra organización; borrado cancelado'
                ELSE 'Archivo aún utilizado por un registro activo; borrado cancelado'
            END
        );
    END IF;

    RETURN jsonb_build_object('can_delete', TRUE);
END;
$$;

-- ============================================================================
-- 7. SERVER-ONLY SAFE ORPHAN RECOVERY RPC (STRICT OWNERSHIP + MANUAL REVIEW)
-- ============================================================================

DROP FUNCTION IF EXISTS public.fn_classify_and_recover_orphans(TEXT, JSONB, UUID, BOOLEAN, TEXT);
DROP FUNCTION IF EXISTS public.fn_classify_and_recover_orphans(TEXT, JSONB, UUID, BOOLEAN, BOOLEAN, TEXT);

CREATE OR REPLACE FUNCTION public.fn_classify_and_recover_orphans(
    p_org_id TEXT,
    p_candidates JSONB DEFAULT '[]'::jsonb,
    p_actor_uid UUID DEFAULT NULL,
    p_dry_run BOOLEAN DEFAULT TRUE,
    p_confirm_delete BOOLEAN DEFAULT FALSE,
    p_reason TEXT DEFAULT 'Recuperación segura de archivos huérfanos en Google Drive'
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_clean_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_clean_reason TEXT := COALESCE(NULLIF(TRIM(p_reason), ''), 'Recuperación segura de archivos huérfanos en Google Drive');
    v_db_row RECORD;
    v_cand JSONB;
    v_drive_id TEXT;
    v_file_name TEXT;
    v_photo_stem TEXT;
    v_is_protected BOOLEAN;
    v_is_shared BOOLEAN;
    v_app_tag TEXT;
    v_app_org_id TEXT;
    v_folder_verified BOOLEAN;
    v_has_server_org_history BOOLEAN;
    v_has_other_org_history BOOLEAN;
    v_has_verifiable_ownership BOOLEAN;
    v_manual_reason TEXT;
    v_in_own_queue BOOLEAN;
    v_in_other_queue BOOLEAN;
    v_matched_cand JSONB;
    v_orphan_drive_ids TEXT[] := ARRAY[]::TEXT[];
    v_orphan_names TEXT[] := ARRAY[]::TEXT[];
    v_manual_review_names TEXT[] := ARRAY[]::TEXT[];
    v_manual_review_items JSONB := '[]'::jsonb;
    v_protected_count INT := 0;
    v_manual_review_count INT := 0;
    v_db_orphans_found INT := 0;
    v_drive_orphans_found INT := 0;
    v_scanned_candidates INT := 0;
    v_audit_id TEXT := 'aud_' || replace(gen_random_uuid()::text, '-', '');
BEGIN
    IF v_clean_org_id IS NULL THEN
        RAISE EXCEPTION 'Se requiere p_org_id para clasificar archivos huérfanos.';
    END IF;

    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_classify_and_recover_orphans solo puede invocarse desde el servidor (service_role).';
    END IF;

    IF NOT COALESCE(p_dry_run, TRUE) AND NOT COALESCE(p_confirm_delete, FALSE) THEN
        RAISE EXCEPTION 'La vista previa es el modo predeterminado; se requiere confirmación explícita (p_confirm_delete = TRUE) para encolar o eliminar huérfanos.';
    END IF;

    IF p_actor_uid IS NULL THEN
        RAISE EXCEPTION 'Se requiere p_actor_uid para ejecutar recuperación de huérfanos.';
    END IF;

    SELECT * INTO v_actor
    FROM public.users
    WHERE id = p_actor_uid
      AND active = TRUE
      AND status = 'ACTIVE'
      AND role = 'ADMIN';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Solo un Administrador activo puede ejecutar recuperación de huérfanos.';
    END IF;

    IF v_actor.organization_id IS DISTINCT FROM v_clean_org_id THEN
        RAISE EXCEPTION 'Acceso denegado: no puedes recuperar archivos de otra organización.';
    END IF;

    -- Phase A: DB drive_files orphans scoped strictly to actor's organization (non-backup, >15m old)
    FOR v_db_row IN
        SELECT df.id, df.drive_file_id, df.file_name, df.invoice_id, df.reception_label
        FROM public.drive_files df
        WHERE df.organization_id = v_actor.organization_id
          AND df.category <> 'RESPALDO'
          AND df.created_at < NOW() - INTERVAL '15 minutes'
          AND NOT public.fn_is_drive_file_referenced(df.id, df.drive_file_id)
        FOR UPDATE SKIP LOCKED
    LOOP
        IF COALESCE(TRIM(v_db_row.drive_file_id), '') <> '' THEN
            SELECT EXISTS (
                SELECT 1 FROM public.drive_files df_other
                WHERE df_other.drive_file_id = v_db_row.drive_file_id
                  AND df_other.organization_id IS DISTINCT FROM v_actor.organization_id
            ) OR EXISTS (
                SELECT 1 FROM public.drive_deletion_queue q_other
                WHERE q_other.drive_file_id = v_db_row.drive_file_id
                  AND q_other.organization_id IS DISTINCT FROM v_actor.organization_id
                  AND q_other.status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
            ) INTO v_in_other_queue;

            IF v_in_other_queue THEN
                v_protected_count := v_protected_count + 1;
                CONTINUE;
            END IF;

            SELECT c INTO v_matched_cand
            FROM jsonb_array_elements(COALESCE(p_candidates, '[]'::jsonb)) AS c
            WHERE NULLIF(TRIM(COALESCE(c->>'drive_file_id', '')), '') = v_db_row.drive_file_id
            LIMIT 1;

            IF v_matched_cand IS NOT NULL THEN
                v_is_shared := COALESCE((v_matched_cand->>'shared')::boolean, FALSE)
                    OR NOT COALESCE((v_matched_cand->>'owned_by_me')::boolean, TRUE);
                v_app_org_id := NULLIF(TRIM(COALESCE(v_matched_cand->'app_properties'->>'organization_id', '')), '');
                IF v_app_org_id IS NOT NULL AND v_app_org_id IS DISTINCT FROM v_actor.organization_id THEN
                    v_protected_count := v_protected_count + 1;
                    CONTINUE;
                END IF;
                IF v_is_shared THEN
                    v_manual_review_count := v_manual_review_count + 1;
                    IF COALESCE(TRIM(v_db_row.file_name), '') <> '' AND COALESCE(array_length(v_manual_review_names, 1), 0) < 50 THEN
                        v_manual_review_names := array_append(v_manual_review_names, v_db_row.file_name);
                    END IF;
                    v_manual_review_items := v_manual_review_items || jsonb_build_array(
                        jsonb_build_object(
                            'drive_file_id', v_db_row.drive_file_id,
                            'name', COALESCE(v_db_row.file_name, v_db_row.drive_file_id),
                            'reason', 'Archivo compartido o sin propiedad exclusiva en Drive; requiere revisión manual'
                        )
                    );
                    CONTINUE;
                END IF;
            END IF;
        END IF;

        v_db_orphans_found := v_db_orphans_found + 1;
        IF COALESCE(TRIM(v_db_row.file_name), '') <> '' AND COALESCE(array_length(v_orphan_names, 1), 0) < 50 THEN
            v_orphan_names := array_append(v_orphan_names, v_db_row.file_name);
        END IF;

        IF COALESCE(TRIM(v_db_row.drive_file_id), '') <> '' THEN
            IF NOT (v_db_row.drive_file_id = ANY(v_orphan_drive_ids)) THEN
                v_orphan_drive_ids := array_append(v_orphan_drive_ids, v_db_row.drive_file_id);
            END IF;
        END IF;

        IF NOT p_dry_run AND p_confirm_delete THEN
            DELETE FROM public.drive_files
            WHERE id = v_db_row.id
              AND organization_id = v_actor.organization_id;

            IF COALESCE(TRIM(v_db_row.drive_file_id), '') <> ''
               AND NOT public.fn_is_drive_file_referenced(NULL, v_db_row.drive_file_id) THEN
                INSERT INTO public.drive_deletion_queue (
                    id, drive_file_id, drive_row_id, organization_id,
                    source_invoice_id, source_folio, reason,
                    requested_by_uid, requested_by_name, status, next_retry_at
                ) VALUES (
                    'ddq_' || replace(gen_random_uuid()::text, '-', ''),
                    v_db_row.drive_file_id,
                    v_db_row.id,
                    v_actor.organization_id,
                    v_db_row.invoice_id,
                    COALESCE(v_db_row.reception_label, 'HUERFANO_BD'),
                    v_clean_reason,
                    v_actor.id,
                    v_actor.display_name,
                    'PENDING',
                    NOW()
                )
                ON CONFLICT (organization_id, drive_file_id)
                WHERE status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
                DO NOTHING;
            END IF;
        END IF;
    END LOOP;

    -- Phase B: Classify Google Drive candidates requiring BOTH global reference safety AND verifiable MATHERRAM + admin org ownership
    FOR v_cand IN SELECT * FROM jsonb_array_elements(COALESCE(p_candidates, '[]'::jsonb))
    LOOP
        v_drive_id := NULLIF(TRIM(COALESCE(v_cand->>'drive_file_id', '')), '');
        IF v_drive_id IS NULL THEN
            CONTINUE;
        END IF;
        v_scanned_candidates := v_scanned_candidates + 1;
        v_file_name := COALESCE(TRIM(v_cand->>'name'), '');
        v_photo_stem := split_part(v_file_name, '.', 1);
        v_app_tag := NULLIF(TRIM(COALESCE(v_cand->'app_properties'->>'app', '')), '');
        v_app_org_id := NULLIF(TRIM(COALESCE(v_cand->'app_properties'->>'organization_id', '')), '');
        v_is_shared := COALESCE((v_cand->>'shared')::boolean, FALSE)
            OR NOT COALESCE((v_cand->>'owned_by_me')::boolean, TRUE);
        v_folder_verified := COALESCE((v_cand->>'matherram_folder_verified')::boolean, FALSE);

        -- Cross-check global references, foreign org metadata, and active reception folders
        v_is_protected := FALSE;

        IF public.fn_is_drive_file_referenced(NULL, v_drive_id) THEN
            v_is_protected := TRUE;
        END IF;

        IF NOT v_is_protected AND v_app_org_id IS NOT NULL AND v_app_org_id IS DISTINCT FROM v_actor.organization_id THEN
            v_is_protected := TRUE;
        END IF;

        IF NOT v_is_protected AND EXISTS (
            SELECT 1 FROM public.drive_files df
            WHERE df.drive_file_id = v_drive_id
              AND df.organization_id IS DISTINCT FROM v_actor.organization_id
        ) THEN
            v_is_protected := TRUE;
        END IF;

        IF NOT v_is_protected THEN
            SELECT EXISTS (
                SELECT 1 FROM public.drive_deletion_queue q
                WHERE q.drive_file_id = v_drive_id
                  AND q.organization_id IS DISTINCT FROM v_actor.organization_id
                  AND q.status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
            ) INTO v_in_other_queue;
            IF v_in_other_queue THEN
                v_is_protected := TRUE;
            END IF;
        END IF;

        IF NOT v_is_protected AND EXISTS (
            SELECT 1
            FROM jsonb_array_elements_text(COALESCE(v_cand->'parent_names', '[]'::jsonb)) AS p(folder_name),
                 public.invoices i
            WHERE p.folder_name = i.id
               OR p.folder_name LIKE ('%_' || i.id)
        ) THEN
            v_is_protected := TRUE;
        END IF;

        IF NOT v_is_protected AND v_photo_stem LIKE 'ev_%' AND EXISTS (
            SELECT 1 FROM public.evidence_photos e
            WHERE e.photo_id = v_photo_stem
        ) THEN
            v_is_protected := TRUE;
        END IF;

        IF v_is_protected THEN
            v_protected_count := v_protected_count + 1;
            CONTINUE;
        END IF;

        -- Skip if already handled in Phase A DB orphans or classified into manual review
        IF v_drive_id = ANY(v_orphan_drive_ids) THEN
            CONTINUE;
        END IF;
        IF EXISTS (
            SELECT 1 FROM jsonb_array_elements(v_manual_review_items) AS m
            WHERE m->>'drive_file_id' = v_drive_id
        ) THEN
            CONTINUE;
        END IF;

        -- Require verifiable MATHERRAM + organization ownership AND no sharing ambiguity
        SELECT EXISTS (
            SELECT 1 FROM public.drive_deletion_queue q
            WHERE q.drive_file_id = v_drive_id
              AND q.organization_id = v_actor.organization_id
        ) INTO v_has_server_org_history;

        SELECT EXISTS (
            SELECT 1 FROM public.drive_deletion_queue q
            WHERE q.drive_file_id = v_drive_id
              AND q.organization_id IS DISTINCT FROM v_actor.organization_id
        ) INTO v_has_other_org_history;

        v_has_verifiable_ownership :=
            NOT v_is_shared
            AND NOT v_has_other_org_history
            AND (v_app_tag IS NULL OR v_app_tag = 'MATHERRAM')
            AND (
                (v_app_tag = 'MATHERRAM' AND v_app_org_id = v_actor.organization_id)
                OR (v_folder_verified AND v_has_server_org_history)
            );

        IF NOT v_has_verifiable_ownership THEN
            v_manual_review_count := v_manual_review_count + 1;
            IF v_file_name <> '' AND COALESCE(array_length(v_manual_review_names, 1), 0) < 50 THEN
                v_manual_review_names := array_append(v_manual_review_names, v_file_name);
            END IF;
            v_manual_reason := CASE
                WHEN v_is_shared THEN 'Archivo compartido o sin propiedad exclusiva en Drive; requiere revisión manual'
                WHEN v_app_tag IS DISTINCT FROM 'MATHERRAM' AND NOT v_has_server_org_history
                    THEN 'Sin etiqueta verificable de pertenencia a MATHERRAM; requiere revisión manual'
                WHEN v_app_org_id IS DISTINCT FROM v_actor.organization_id AND NOT v_has_server_org_history
                    THEN 'Organización propietaria no verificada en Drive/BD; requiere revisión manual'
                ELSE 'Pertenencia organizacional ambigua; requiere revisión manual'
            END;
            v_manual_review_items := v_manual_review_items || jsonb_build_array(
                jsonb_build_object(
                    'drive_file_id', v_drive_id,
                    'name', COALESCE(NULLIF(v_file_name, ''), v_drive_id),
                    'reason', v_manual_reason
                )
            );
            CONTINUE;
        END IF;

        v_drive_orphans_found := v_drive_orphans_found + 1;
        IF v_file_name <> '' AND COALESCE(array_length(v_orphan_names, 1), 0) < 50 THEN
            v_orphan_names := array_append(v_orphan_names, v_file_name);
        END IF;
        v_orphan_drive_ids := array_append(v_orphan_drive_ids, v_drive_id);

        IF NOT p_dry_run AND p_confirm_delete THEN
            SELECT EXISTS (
                SELECT 1 FROM public.drive_deletion_queue q
                WHERE q.organization_id = v_actor.organization_id
                  AND q.drive_file_id = v_drive_id
                  AND q.status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
            ) INTO v_in_own_queue;

            IF NOT v_in_own_queue THEN
                INSERT INTO public.drive_deletion_queue (
                    id, drive_file_id, drive_row_id, organization_id,
                    source_invoice_id, source_folio, reason,
                    requested_by_uid, requested_by_name, status, next_retry_at
                ) VALUES (
                    'ddq_' || replace(gen_random_uuid()::text, '-', ''),
                    v_drive_id,
                    NULL,
                    v_actor.organization_id,
                    NULL,
                    'HUERFANO_DRIVE',
                    v_clean_reason,
                    v_actor.id,
                    v_actor.display_name,
                    'PENDING',
                    NOW()
                )
                ON CONFLICT (organization_id, drive_file_id)
                WHERE status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
                DO NOTHING;
            END IF;
        END IF;
    END LOOP;

    IF NOT p_dry_run AND p_confirm_delete AND (v_db_orphans_found > 0 OR v_drive_orphans_found > 0 OR v_manual_review_count > 0) THEN
        INSERT INTO public.audit_logs (
            id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
            reason, metadata, summary, organization_id, created_at
        ) VALUES (
            v_audit_id,
            'ORPHAN_DRIVE_RECOVERY',
            v_actor.id,
            v_actor.display_name,
            v_actor.role,
            'drive_files',
            'orphan_recovery',
            v_clean_reason,
            jsonb_build_object(
                'scanned_candidates', v_scanned_candidates,
                'db_orphans_found', v_db_orphans_found,
                'drive_orphans_found', v_drive_orphans_found,
                'protected_count', v_protected_count,
                'manual_review_count', v_manual_review_count,
                'queued_drive_ids_count', COALESCE(array_length(v_orphan_drive_ids, 1), 0)
            ),
            'Usuario ' || v_actor.display_name || ' ejecutó recuperación de huérfanos: ' ||
                COALESCE(array_length(v_orphan_drive_ids, 1), 0) || ' huérfano(s) verificados (' ||
                v_db_orphans_found || ' en BD, ' || v_drive_orphans_found || ' en Drive), ' ||
                v_protected_count || ' protegido(s), ' ||
                v_manual_review_count || ' a revisión manual.',
            v_actor.organization_id,
            NOW()
        );
    END IF;

    RETURN jsonb_build_object(
        'dry_run', p_dry_run,
        'confirm_delete', p_confirm_delete,
        'scanned_candidates', v_scanned_candidates,
        'db_orphans_found', v_db_orphans_found,
        'drive_orphans_found', v_drive_orphans_found,
        'total_orphans_found', COALESCE(array_length(v_orphan_drive_ids, 1), 0),
        'protected_count', v_protected_count,
        'manual_review_count', v_manual_review_count,
        'manual_review_names', to_jsonb(COALESCE(v_manual_review_names, ARRAY[]::TEXT[])),
        'manual_review_items', v_manual_review_items,
        'orphan_drive_ids', to_jsonb(COALESCE(v_orphan_drive_ids, ARRAY[]::TEXT[])),
        'orphan_names', to_jsonb(COALESCE(v_orphan_names, ARRAY[]::TEXT[]))
    );
END;
$$;

-- Strictly lock down server-only functions (override 0003 default privileges)
REVOKE ALL ON FUNCTION public.fn_is_drive_file_referenced(TEXT, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_is_drive_file_referenced(TEXT, TEXT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_reverify_drive_file_before_delete(TEXT, TEXT, TEXT, UUID) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_reverify_drive_file_before_delete(TEXT, TEXT, TEXT, UUID) TO service_role;

REVOKE ALL ON FUNCTION public.fn_classify_and_recover_orphans(TEXT, JSONB, UUID, BOOLEAN, BOOLEAN, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_classify_and_recover_orphans(TEXT, JSONB, UUID, BOOLEAN, BOOLEAN, TEXT) TO service_role;

NOTIFY pgrst, 'reload schema';
