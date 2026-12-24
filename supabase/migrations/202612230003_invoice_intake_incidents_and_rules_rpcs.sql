-- =============================================================================
-- MATHERRAM Migration 0016 (202612230003):
-- Server-Side Duplicate Prevention, Atomic Invoice Creation & Updates,
-- Incidents, Participants, Supplier Rules & Barcode Mappings RPCs.
-- Forward-only migration.
-- =============================================================================

-- Safe duplicate audit log table (documents any historical conflicts before creating partial unique indexes)
CREATE TABLE IF NOT EXISTS public.invoice_duplicate_audit_notes (
    id TEXT PRIMARY KEY,
    organization_id TEXT NOT NULL,
    conflict_kind TEXT NOT NULL,
    conflict_key TEXT NOT NULL,
    invoice_ids JSONB NOT NULL DEFAULT '[]'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Conditionally add partial unique indexes on non-cancelled invoices ONLY if zero legacy conflicts exist
DO $$
DECLARE
    v_sha_conflicts INT := 0;
    v_uuid_conflicts INT := 0;
    v_rec RECORD;
BEGIN
    SELECT COUNT(*) INTO v_sha_conflicts
    FROM (
        SELECT organization_id, LOWER(TRIM(file_sha256))
        FROM public.invoices
        WHERE status <> 'CANCELLED'
          AND NULLIF(TRIM(COALESCE(file_sha256, '')), '') IS NOT NULL
        GROUP BY organization_id, LOWER(TRIM(file_sha256))
        HAVING COUNT(*) > 1
    ) s;

    IF v_sha_conflicts = 0 THEN
        CREATE UNIQUE INDEX IF NOT EXISTS uq_invoices_org_active_sha256
            ON public.invoices (organization_id, LOWER(TRIM(file_sha256)))
            WHERE status <> 'CANCELLED' AND NULLIF(TRIM(COALESCE(file_sha256, '')), '') IS NOT NULL;
    ELSE
        FOR v_rec IN
            SELECT organization_id, LOWER(TRIM(file_sha256)) AS key_val, jsonb_agg(id) AS ids
            FROM public.invoices
            WHERE status <> 'CANCELLED' AND NULLIF(TRIM(COALESCE(file_sha256, '')), '') IS NOT NULL
            GROUP BY organization_id, LOWER(TRIM(file_sha256))
            HAVING COUNT(*) > 1
        LOOP
            INSERT INTO public.invoice_duplicate_audit_notes (id, organization_id, conflict_kind, conflict_key, invoice_ids)
            VALUES ('dupnote_' || replace(gen_random_uuid()::text, '-', ''), v_rec.organization_id, 'FILE_SHA256', v_rec.key_val, v_rec.ids);
        END LOOP;
    END IF;

    SELECT COUNT(*) INTO v_uuid_conflicts
    FROM (
        SELECT organization_id, UPPER(TRIM(fiscal_uuid))
        FROM public.invoices
        WHERE status <> 'CANCELLED'
          AND NULLIF(TRIM(COALESCE(fiscal_uuid, '')), '') IS NOT NULL
        GROUP BY organization_id, UPPER(TRIM(fiscal_uuid))
        HAVING COUNT(*) > 1
    ) s;

    IF v_uuid_conflicts = 0 THEN
        CREATE UNIQUE INDEX IF NOT EXISTS uq_invoices_org_active_fiscal_uuid
            ON public.invoices (organization_id, UPPER(TRIM(fiscal_uuid)))
            WHERE status <> 'CANCELLED' AND NULLIF(TRIM(COALESCE(fiscal_uuid, '')), '') IS NOT NULL;
    ELSE
        FOR v_rec IN
            SELECT organization_id, UPPER(TRIM(fiscal_uuid)) AS key_val, jsonb_agg(id) AS ids
            FROM public.invoices
            WHERE status <> 'CANCELLED' AND NULLIF(TRIM(COALESCE(fiscal_uuid, '')), '') IS NOT NULL
            GROUP BY organization_id, UPPER(TRIM(fiscal_uuid))
            HAVING COUNT(*) > 1
        LOOP
            INSERT INTO public.invoice_duplicate_audit_notes (id, organization_id, conflict_kind, conflict_key, invoice_ids)
            VALUES ('dupnote_' || replace(gen_random_uuid()::text, '-', ''), v_rec.organization_id, 'FISCAL_UUID', v_rec.key_val, v_rec.ids);
        END LOOP;
    END IF;
END $$;

ALTER TABLE public.invoice_duplicate_audit_notes ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON public.invoice_duplicate_audit_notes FROM PUBLIC, anon, authenticated;
GRANT SELECT ON public.invoice_duplicate_audit_notes TO authenticated;
GRANT ALL PRIVILEGES ON public.invoice_duplicate_audit_notes TO service_role;

DROP POLICY IF EXISTS p_dup_notes_select ON public.invoice_duplicate_audit_notes;
CREATE POLICY p_dup_notes_select ON public.invoice_duplicate_audit_notes FOR SELECT
    USING (COALESCE(public.current_staff_is_admin(), FALSE) AND organization_id = public.current_staff_org_id());

-- ============================================================================
-- 1. SERVER DUPLICATE CHECK & ATOMIC INVOICE CREATION
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_check_invoice_duplicate(
    p_file_sha256 TEXT DEFAULT NULL,
    p_fiscal_uuid TEXT DEFAULT NULL,
    p_supplier_rfc TEXT DEFAULT NULL,
    p_serie TEXT DEFAULT NULL,
    p_folio TEXT DEFAULT NULL,
    p_invoice_date TEXT DEFAULT NULL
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

    -- 1. Confirmed duplicate: same normalized fiscal UUID across active/closed invoices in org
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

    -- 2. Confirmed duplicate: same original file SHA-256 across invoices or invoice_documents in org
    IF v_sha IS NOT NULL THEN
        SELECT * INTO v_match
        FROM public.invoices
        WHERE organization_id = v_actor.organization_id
          AND status <> 'CANCELLED'
          AND (
              LOWER(TRIM(COALESCE(file_sha256, ''))) = v_sha
              OR LOWER(TRIM(COALESCE(xml_sha256, ''))) = v_sha
          )
        ORDER BY created_at DESC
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

    -- 3. Probable duplicate: same RFC + serie + folio (or folio + RFC + date)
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

    -- 4. Surface previously cancelled invoice matching key without falsely blocking as active duplicate
    IF v_uuid IS NOT NULL OR v_sha IS NOT NULL THEN
        SELECT * INTO v_cancelled_match
        FROM public.invoices
        WHERE organization_id = v_actor.organization_id
          AND status = 'CANCELLED'
          AND (
              (v_uuid IS NOT NULL AND UPPER(TRIM(COALESCE(fiscal_uuid, ''))) = v_uuid)
              OR (v_sha IS NOT NULL AND (LOWER(TRIM(COALESCE(file_sha256, ''))) = v_sha OR LOWER(TRIM(COALESCE(xml_sha256, ''))) = v_sha))
          )
        ORDER BY created_at DESC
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

CREATE OR REPLACE FUNCTION public.fn_create_invoice_with_items(
    p_invoice JSONB,
    p_items JSONB,
    p_documents JSONB DEFAULT '[]'::jsonb,
    p_override_duplicate_reason TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_inv_id TEXT;
    v_folio TEXT := TRIM(COALESCE(p_invoice->>'folio', ''));
    v_supplier_name TEXT := TRIM(COALESCE(p_invoice->>'supplier_name', p_invoice->>'supplierName', ''));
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
    v_status TEXT;
    v_line BIGINT := 0;
    v_created public.invoices%ROWTYPE;
    v_drive_pdf TEXT;
    v_drive_xml TEXT;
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

    -- Serialize concurrent duplicate invoice uploads on same SHA/UUID/RFC+Folio
    IF v_fiscal_uuid IS NOT NULL THEN
        PERFORM pg_advisory_xact_lock(hashtext(v_actor.organization_id || '|uuid|' || v_fiscal_uuid));
    END IF;
    IF v_file_sha IS NOT NULL THEN
        PERFORM pg_advisory_xact_lock(hashtext(v_actor.organization_id || '|sha|' || v_file_sha));
    END IF;
    IF v_rfc IS NOT NULL THEN
        PERFORM pg_advisory_xact_lock(hashtext(v_actor.organization_id || '|rfc|' || v_rfc || '|' || UPPER(v_folio)));
    END IF;

    v_inv_id := COALESCE(NULLIF(TRIM(COALESCE(p_invoice->>'id', '')), ''), 'inv_' || replace(gen_random_uuid()::text, '-', ''));

    -- Idempotency if exact invoice id already exists in same org
    SELECT * INTO v_created FROM public.invoices WHERE id = v_inv_id AND organization_id = v_actor.organization_id;
    IF FOUND THEN
        RETURN jsonb_build_object('invoice', to_jsonb(v_created), 'idempotent_replay', TRUE);
    END IF;

    v_dup := public.fn_check_invoice_duplicate(v_file_sha, v_fiscal_uuid, v_rfc, v_serie, v_folio, v_date);
    v_dup_status := COALESCE(v_dup->>'status', 'NONE');

    IF v_dup_status IN ('CONFIRMED_DUPLICATE', 'POSSIBLE_DUPLICATE') THEN
        SELECT COALESCE(os.allow_admin_duplicate_override, TRUE) INTO v_allow_override
        FROM public.operational_settings os
        WHERE os.organization_id = v_actor.organization_id
        ORDER BY os.updated_at DESC
        LIMIT 1;

        IF NOT (v_actor.role = 'ADMIN' AND COALESCE(v_allow_override, TRUE) AND v_clean_override IS NOT NULL AND LENGTH(v_clean_override) >= 6) THEN
            RAISE EXCEPTION 'DUPLICATE_INVOICE:%:%', v_dup_status, COALESCE(v_dup->>'matched_folio', v_folio);
        END IF;
    END IF;

    v_drive_pdf := NULLIF(TRIM(COALESCE(p_invoice->>'drive_pdf_file_id', p_invoice->>'drivePdfFileId', '')), '');
    IF v_drive_pdf IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM public.drive_files df WHERE df.id = v_drive_pdf AND df.organization_id = v_actor.organization_id
    ) THEN
        v_drive_pdf := NULL;
    END IF;

    v_drive_xml := NULLIF(TRIM(COALESCE(p_invoice->>'drive_xml_file_id', p_invoice->>'driveXmlFileId', '')), '');
    IF v_drive_xml IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM public.drive_files df WHERE df.id = v_drive_xml AND df.organization_id = v_actor.organization_id
    ) THEN
        v_drive_xml := NULL;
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
        COALESCE(NULLIF(UPPER(TRIM(COALESCE(p_invoice->>'source_type', p_invoice->>'sourceType', ''))), ''), 'PDF'),
        COALESCE(v_file_sha, ''), v_xml_sha,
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
        INSERT INTO public.invoice_documents (
            id, invoice_id, doc_kind, drive_file_id, storage_path, sha256_hash, file_name, byte_size, organization_id
        ) VALUES (
            COALESCE(NULLIF(TRIM(COALESCE(v_doc->>'id', '')), ''), 'idoc_' || replace(gen_random_uuid()::text, '-', '')),
            v_inv_id,
            CASE WHEN UPPER(COALESCE(v_doc->>'doc_kind', v_doc->>'docKind', 'PDF')) = 'XML' THEN 'XML' ELSE 'PDF' END,
            CASE WHEN EXISTS (SELECT 1 FROM public.drive_files df WHERE df.id = COALESCE(v_doc->>'drive_file_id', v_doc->>'driveFileId') AND df.organization_id = v_actor.organization_id)
                 THEN COALESCE(v_doc->>'drive_file_id', v_doc->>'driveFileId') ELSE NULL END,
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
            NULLIF(TRIM(COALESCE(v_item->>'internal_product_id', v_item->>'internalProductId', '')), ''),
            NULLIF(TRIM(COALESCE(v_item->>'matched_product_name', v_item->>'matchedProductName', '')), ''),
            NULLIF(TRIM(COALESCE(v_item->>'catalog_code1', v_item->>'catalogCode1', '')), ''),
            NULLIF(TRIM(COALESCE(v_item->>'catalog_code2', v_item->>'catalogCode2', '')), ''),
            COALESCE(NULLIF(UPPER(TRIM(COALESCE(v_item->>'association_status', v_item->>'associationStatus', ''))), ''), 'PENDING'),
            NULLIF(TRIM(COALESCE(v_item->>'association_justification', v_item->>'associationJustification', '')), ''),
            COALESCE((v_item->>'excluded_non_inventory')::boolean, (v_item->>'excludedNonInventory')::boolean, FALSE),
            NULLIF(TRIM(COALESCE(v_item->>'exclusion_reason', v_item->>'exclusionReason', '')), ''),
            'PENDING'
        );
    END LOOP;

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

    RETURN jsonb_build_object('invoice', to_jsonb(v_created), 'idempotent_replay', FALSE);
END;
$$;

-- ============================================================================
-- 2. INVOICE DOCUMENT ATTACHMENT, APPROVAL & ITEM UPDATES
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_attach_invoice_document(
    p_invoice_id TEXT,
    p_doc_kind TEXT,
    p_drive_row_id TEXT,
    p_storage_path TEXT,
    p_sha256_hash TEXT,
    p_file_name TEXT,
    p_byte_size BIGINT DEFAULT 0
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
    v_doc_id TEXT := 'idoc_' || replace(gen_random_uuid()::text, '-', '');
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden vincular documentos de factura.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    SELECT * INTO v_inv FROM public.invoices WHERE id = p_invoice_id AND organization_id = v_actor.organization_id FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Factura no encontrada.'; END IF;

    IF v_kind NOT IN ('PDF', 'XML') THEN
        RAISE EXCEPTION 'Tipo de documento inválido (%).', v_kind;
    END IF;
    IF v_drive_row_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM public.drive_files df WHERE df.id = v_drive_row_id AND df.organization_id = v_actor.organization_id
    ) THEN
        RAISE EXCEPTION 'Archivo en Drive no pertenece a esta organización.';
    END IF;

    INSERT INTO public.invoice_documents (
        id, invoice_id, doc_kind, drive_file_id, storage_path, sha256_hash, file_name, byte_size, organization_id
    ) VALUES (
        v_doc_id, v_inv.id, v_kind, v_drive_row_id, TRIM(p_storage_path),
        LOWER(TRIM(COALESCE(p_sha256_hash, ''))), LEFT(TRIM(COALESCE(p_file_name, 'documento')), 180),
        GREATEST(0, COALESCE(p_byte_size, 0)), v_actor.organization_id
    );

    IF v_kind = 'PDF' THEN
        UPDATE public.invoices
        SET storage_pdf_path = TRIM(p_storage_path),
            drive_pdf_file_id = COALESCE(v_drive_row_id, drive_pdf_file_id),
            file_sha256 = CASE WHEN NULLIF(TRIM(COALESCE(file_sha256, '')), '') IS NULL THEN LOWER(TRIM(COALESCE(p_sha256_hash, ''))) ELSE file_sha256 END,
            updated_at = NOW()
        WHERE id = v_inv.id;
    ELSE
        UPDATE public.invoices
        SET storage_xml_path = TRIM(p_storage_path),
            drive_xml_file_id = COALESCE(v_drive_row_id, drive_xml_file_id),
            xml_sha256 = LOWER(TRIM(COALESCE(p_sha256_hash, ''))),
            updated_at = NOW()
        WHERE id = v_inv.id;
    END IF;

    RETURN jsonb_build_object('document_id', v_doc_id, 'invoice_id', v_inv.id, 'doc_kind', v_kind);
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

CREATE OR REPLACE FUNCTION public.fn_update_invoice_item_association(
    p_invoice_id TEXT,
    p_item_id TEXT,
    p_internal_product_id TEXT,
    p_matched_product_name TEXT,
    p_catalog_code1 TEXT,
    p_catalog_code2 TEXT,
    p_association_status TEXT DEFAULT 'MANUALLY_ASSOCIATED',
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

    UPDATE public.invoice_items
    SET internal_product_id = NULLIF(TRIM(COALESCE(p_internal_product_id, '')), ''),
        matched_product_name = NULLIF(TRIM(COALESCE(p_matched_product_name, '')), ''),
        catalog_code1 = NULLIF(TRIM(COALESCE(p_catalog_code1, '')), ''),
        catalog_code2 = NULLIF(TRIM(COALESCE(p_catalog_code2, '')), ''),
        association_status = COALESCE(NULLIF(UPPER(TRIM(COALESCE(p_association_status, ''))), ''), 'MANUALLY_ASSOCIATED'),
        association_override_by_uid = v_actor.id,
        association_override_by_name = v_actor.display_name,
        association_override_reason = NULLIF(TRIM(COALESCE(p_reason, '')), ''),
        version = version + 1,
        updated_at = NOW()
    WHERE id = p_item_id AND invoice_id = p_invoice_id AND organization_id = v_actor.organization_id
    RETURNING * INTO v_item;
    IF NOT FOUND THEN RAISE EXCEPTION 'Partida no encontrada.'; END IF;

    RETURN to_jsonb(v_item);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_toggle_item_non_inventory(
    p_invoice_id TEXT,
    p_item_id TEXT,
    p_excluded BOOLEAN,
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
    v_item public.invoice_items%ROWTYPE;
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden excluir partidas de inventario.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    SELECT * INTO v_inv FROM public.invoices WHERE id = p_invoice_id AND organization_id = v_actor.organization_id FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Factura no encontrada.'; END IF;
    IF v_inv.status IN ('CLOSED_CLEAN', 'CLOSED_WITH_INCIDENTS', 'CANCELLED') THEN
        RAISE EXCEPTION 'La recepción ya está cerrada.';
    END IF;

    UPDATE public.invoice_items
    SET excluded_non_inventory = COALESCE(p_excluded, FALSE),
        exclusion_reason = CASE WHEN COALESCE(p_excluded, FALSE) THEN NULLIF(TRIM(COALESCE(p_reason, '')), '') ELSE NULL END,
        version = version + 1,
        updated_at = NOW()
    WHERE id = p_item_id AND invoice_id = p_invoice_id AND organization_id = v_actor.organization_id
    RETURNING * INTO v_item;
    IF NOT FOUND THEN RAISE EXCEPTION 'Partida no encontrada.'; END IF;

    PERFORM public.fn_recompute_invoice_totals(p_invoice_id);
    RETURN to_jsonb(v_item);
END;
$$;

-- ============================================================================
-- 3. INCIDENTS, PARTICIPANTS & SUPPLIER/BARCODE RULES RPCS
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_report_unbilled_merchandise(
    p_invoice_id TEXT,
    p_product_code TEXT,
    p_description TEXT,
    p_quantity BIGINT,
    p_reason TEXT,
    p_evidence_photo_uri TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_inv public.invoices%ROWTYPE;
    v_inc public.incidents%ROWTYPE;
    v_clean_reason TEXT := TRIM(COALESCE(p_reason, ''));
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;
    IF COALESCE(p_quantity, 0) <= 0 OR LENGTH(v_clean_reason) < 4 THEN
        RAISE EXCEPTION 'Indica cantidad mayor a cero y motivo válido.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    SELECT * INTO v_inv FROM public.invoices WHERE id = p_invoice_id AND organization_id = v_actor.organization_id;
    IF NOT FOUND THEN RAISE EXCEPTION 'Factura no encontrada.'; END IF;
    IF v_inv.status IN ('CLOSED_CLEAN', 'CLOSED_WITH_INCIDENTS', 'CANCELLED') THEN
        RAISE EXCEPTION 'No se pueden reportar sobrantes en una recepción cerrada.';
    END IF;

    INSERT INTO public.incidents (
        id, invoice_id, invoice_folio, product_code, product_description,
        incident_type, category, status, expected_quantity, reported_quantity,
        reason, evidence_photo_uri, reported_by_uid, reported_by_name, organization_id
    ) VALUES (
        'inc_' || replace(gen_random_uuid()::text, '-', ''),
        v_inv.id, v_inv.folio, LEFT(TRIM(COALESCE(p_product_code, '')), 80), LEFT(TRIM(COALESCE(p_description, '')), 250),
        'UNBILLED_SURPLUS', 'UNBILLED', 'OPEN', 0, p_quantity,
        LEFT(v_clean_reason, 500), NULLIF(TRIM(COALESCE(p_evidence_photo_uri, '')), ''),
        v_actor.id, v_actor.display_name, v_actor.organization_id
    ) RETURNING * INTO v_inc;

    RETURN to_jsonb(v_inc);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_request_count_correction(
    p_invoice_id TEXT,
    p_item_id TEXT,
    p_proposed_received BIGINT,
    p_proposed_shelf BIGINT,
    p_proposed_warehouse BIGINT,
    p_reason TEXT,
    p_movement_id TEXT DEFAULT NULL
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
    v_inc public.incidents%ROWTYPE;
    v_clean_reason TEXT := TRIM(COALESCE(p_reason, ''));
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;
    IF COALESCE(p_proposed_received, -1) < 0 OR COALESCE(p_proposed_shelf, -1) < 0 OR COALESCE(p_proposed_warehouse, -1) < 0
       OR (p_proposed_shelf + p_proposed_warehouse) <> p_proposed_received THEN
        RAISE EXCEPTION 'Distribución de corrección inválida.';
    END IF;
    IF LENGTH(v_clean_reason) < 4 THEN
        RAISE EXCEPTION 'Indica el motivo de la corrección.';
    END IF;

    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    SELECT * INTO v_inv FROM public.invoices WHERE id = p_invoice_id AND organization_id = v_actor.organization_id;
    IF NOT FOUND THEN RAISE EXCEPTION 'Factura no encontrada.'; END IF;
    IF v_inv.status IN ('CLOSED_CLEAN', 'CLOSED_WITH_INCIDENTS', 'CANCELLED') THEN
        RAISE EXCEPTION 'La recepción ya está cerrada; solicita reapertura primero.';
    END IF;

    SELECT * INTO v_item FROM public.invoice_items WHERE id = p_item_id AND invoice_id = p_invoice_id AND organization_id = v_actor.organization_id;
    IF NOT FOUND THEN RAISE EXCEPTION 'Partida no encontrada.'; END IF;

    INSERT INTO public.incidents (
        id, invoice_id, invoice_folio, item_id, movement_id, product_code, product_description,
        incident_type, category, status, expected_quantity, reported_quantity,
        proposed_received_quantity, proposed_shelf_quantity, proposed_warehouse_quantity,
        reason, reported_by_uid, reported_by_name, organization_id
    ) VALUES (
        'inc_' || replace(gen_random_uuid()::text, '-', ''),
        v_inv.id, v_inv.folio, v_item.id, NULLIF(TRIM(COALESCE(p_movement_id, '')), ''),
        v_item.product_code, v_item.description,
        'CORRECTION_REQUEST', 'CORRECTION_REQUEST', 'OPEN',
        v_item.expected_quantity, COALESCE(v_item.received_quantity, 0),
        p_proposed_received, p_proposed_shelf, p_proposed_warehouse,
        LEFT(v_clean_reason, 500), v_actor.id, v_actor.display_name, v_actor.organization_id
    ) RETURNING * INTO v_inc;

    RETURN to_jsonb(v_inc);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_resolve_incident(
    p_incident_id TEXT,
    p_status TEXT,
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
    v_next TEXT := UPPER(TRIM(COALESCE(p_status, 'RESOLVED')));
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden resolver incidencias.';
    END IF;
    IF v_next NOT IN ('RESOLVED', 'APPROVED', 'REJECTED', 'DISMISSED') THEN
        RAISE EXCEPTION 'Estado de resolución inválido (%).', v_next;
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    UPDATE public.incidents
    SET status = v_next,
        resolved_by_uid = v_actor.id,
        resolved_by_name = v_actor.display_name,
        resolution_note = NULLIF(TRIM(COALESCE(p_note, '')), ''),
        updated_at = NOW()
    WHERE id = p_incident_id AND organization_id = v_actor.organization_id AND status = 'OPEN'
    RETURNING * INTO v_inc;
    IF NOT FOUND THEN RAISE EXCEPTION 'Incidencia no encontrada o ya atendida.'; END IF;

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, summary, organization_id, created_at
    ) VALUES (
        'aud_' || replace(gen_random_uuid()::text, '-', ''),
        'INCIDENT_RESOLVED',
        v_actor.id, v_actor.display_name, v_actor.role, 'incidents', v_inc.id,
        NULLIF(TRIM(COALESCE(p_note, '')), ''),
        'Resolvió incidencia ' || v_inc.incident_type || ' (' || v_inc.product_code || ') como ' || v_next,
        v_actor.organization_id, NOW()
    );

    RETURN to_jsonb(v_inc);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_finish_my_participation(p_invoice_id TEXT)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_part public.reception_participants%ROWTYPE;
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    UPDATE public.reception_participants
    SET status = 'FINISHED',
        finished_at = NOW(),
        updated_at = NOW()
    WHERE invoice_id = p_invoice_id
      AND user_id = v_actor.id
      AND organization_id = v_actor.organization_id
    RETURNING * INTO v_part;

    IF NOT FOUND THEN
        RETURN jsonb_build_object('finished', FALSE);
    END IF;

    RETURN to_jsonb(v_part);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_reactivate_my_participation(p_invoice_id TEXT)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_part public.reception_participants%ROWTYPE;
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    INSERT INTO public.reception_participants (
        id, invoice_id, user_id, display_name, role, status, organization_id, reactivated_at
    ) VALUES (
        p_invoice_id || '__' || v_actor.id::text, p_invoice_id, v_actor.id, v_actor.display_name, v_actor.role, 'ACTIVE', v_actor.organization_id, NOW()
    )
    ON CONFLICT (invoice_id, user_id) DO UPDATE SET
        status = 'REACTIVATED',
        reactivated_at = NOW(),
        updated_at = NOW()
    RETURNING * INTO v_part;

    RETURN to_jsonb(v_part);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_resolve_participant_by_supervisor(
    p_invoice_id TEXT,
    p_participant_user_id UUID,
    p_note TEXT
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_part public.reception_participants%ROWTYPE;
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden cerrar turnos de otros empleados.';
    END IF;
    IF LENGTH(TRIM(COALESCE(p_note, ''))) < 4 THEN
        RAISE EXCEPTION 'Indica el motivo para cerrar el turno del participante.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    UPDATE public.reception_participants
    SET status = 'RESOLVED_BY_SUPERVISOR',
        resolved_by_uid = v_actor.id,
        resolved_by_name = v_actor.display_name,
        resolution_note = LEFT(TRIM(p_note), 300),
        finished_at = COALESCE(finished_at, NOW()),
        updated_at = NOW()
    WHERE invoice_id = p_invoice_id
      AND user_id = p_participant_user_id
      AND organization_id = v_actor.organization_id
    RETURNING * INTO v_part;
    IF NOT FOUND THEN RAISE EXCEPTION 'Participante no encontrado.'; END IF;

    RETURN to_jsonb(v_part);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_save_supplier_mapping(p_mapping JSONB)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_id TEXT;
    v_saved public.supplier_mappings%ROWTYPE;
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden guardar equivalencias de proveedor.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    v_id := COALESCE(NULLIF(TRIM(COALESCE(p_mapping->>'id', '')), ''), 'smap_' || replace(gen_random_uuid()::text, '-', ''));
    INSERT INTO public.supplier_mappings (
        id, supplier_key, supplier_rfc, supplier_name, provider_code, normalized_provider_code,
        internal_product_id, master_product_name, confirmed_by_uid, confirmed_by_name, active, organization_id
    ) VALUES (
        v_id,
        COALESCE(p_mapping->>'supplier_key', p_mapping->>'supplierKey', ''),
        NULLIF(TRIM(COALESCE(p_mapping->>'supplier_rfc', p_mapping->>'supplierRfc', '')), ''),
        COALESCE(p_mapping->>'supplier_name', p_mapping->>'supplierName', ''),
        COALESCE(p_mapping->>'provider_code', p_mapping->>'providerCode', ''),
        COALESCE(p_mapping->>'normalized_provider_code', p_mapping->>'normalizedProviderCode', ''),
        COALESCE(p_mapping->>'internal_product_id', p_mapping->>'internalProductId', ''),
        COALESCE(p_mapping->>'master_product_name', p_mapping->>'masterProductName', ''),
        v_actor.id, v_actor.display_name, TRUE, v_actor.organization_id
    )
    ON CONFLICT (id) DO UPDATE SET
        internal_product_id = EXCLUDED.internal_product_id,
        master_product_name = EXCLUDED.master_product_name,
        confirmed_by_uid = v_actor.id,
        confirmed_by_name = v_actor.display_name,
        active = TRUE,
        updated_at = NOW()
    WHERE public.supplier_mappings.organization_id = v_actor.organization_id
    RETURNING * INTO v_saved;

    RETURN to_jsonb(v_saved);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_save_supplier_parsing_rule(p_rule JSONB)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_id TEXT;
    v_saved public.supplier_parsing_rules%ROWTYPE;
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden guardar reglas de lectura.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    v_id := COALESCE(NULLIF(TRIM(COALESCE(p_rule->>'id', '')), ''), 'srule_' || replace(gen_random_uuid()::text, '-', ''));
    INSERT INTO public.supplier_parsing_rules (
        id, supplier_rfc, supplier_name, template_id, format_version, code_placement, separator,
        code_regex, code_column_index, quantity_column_index, unit_column_index, description_column_index,
        header_markers, date_format_hint, folio_marker, ignored_line_keywords, layout_signature,
        active, prefers_xml_no_identificacion, updated_by_uid, updated_by_name, organization_id
    ) VALUES (
        v_id,
        COALESCE(p_rule->>'supplier_rfc', p_rule->>'supplierRfc', ''),
        COALESCE(p_rule->>'supplier_name', p_rule->>'supplierName', ''),
        COALESCE(NULLIF(p_rule->>'template_id', ''), 'v1'),
        GREATEST(1, COALESCE((p_rule->>'format_version')::bigint, 1)),
        COALESCE(NULLIF(p_rule->>'code_placement', ''), 'COLUMN'),
        p_rule->>'separator', p_rule->>'code_regex',
        (p_rule->>'code_column_index')::bigint, (p_rule->>'quantity_column_index')::bigint,
        (p_rule->>'unit_column_index')::bigint, (p_rule->>'description_column_index')::bigint,
        COALESCE(p_rule->'header_markers', '[]'::jsonb), p_rule->>'date_format_hint',
        p_rule->>'folio_marker', COALESCE(p_rule->'ignored_line_keywords', '[]'::jsonb),
        p_rule->>'layout_signature', TRUE,
        COALESCE((p_rule->>'prefers_xml_no_identificacion')::boolean, TRUE),
        v_actor.id, v_actor.display_name, v_actor.organization_id
    )
    ON CONFLICT (id) DO UPDATE SET
        supplier_name = EXCLUDED.supplier_name,
        format_version = public.supplier_parsing_rules.format_version + 1,
        code_column_index = EXCLUDED.code_column_index,
        quantity_column_index = EXCLUDED.quantity_column_index,
        unit_column_index = EXCLUDED.unit_column_index,
        description_column_index = EXCLUDED.description_column_index,
        prefers_xml_no_identificacion = EXCLUDED.prefers_xml_no_identificacion,
        updated_by_uid = v_actor.id,
        updated_by_name = v_actor.display_name,
        updated_at = NOW()
    WHERE public.supplier_parsing_rules.organization_id = v_actor.organization_id
    RETURNING * INTO v_saved;

    RETURN to_jsonb(v_saved);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_save_barcode_mapping(p_mapping JSONB)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_id TEXT;
    v_saved public.barcode_mappings%ROWTYPE;
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden registrar vínculos de código de barras.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    v_id := COALESCE(NULLIF(TRIM(COALESCE(p_mapping->>'id', '')), ''), 'bm_' || replace(gen_random_uuid()::text, '-', ''));
    INSERT INTO public.barcode_mappings (
        id, barcode, barcode_format, internal_code, internal_product_id, product_description,
        supplier_name, supplier_rfc, unit_of_measure, presentation, verified_by_uid, verified_by_name, organization_id
    ) VALUES (
        v_id,
        TRIM(COALESCE(p_mapping->>'barcode', '')),
        NULLIF(TRIM(COALESCE(p_mapping->>'barcode_format', '')), ''),
        TRIM(COALESCE(p_mapping->>'internal_code', '')),
        NULLIF(TRIM(COALESCE(p_mapping->>'internal_product_id', '')), ''),
        TRIM(COALESCE(p_mapping->>'product_description', '')),
        NULLIF(TRIM(COALESCE(p_mapping->>'supplier_name', '')), ''),
        NULLIF(TRIM(COALESCE(p_mapping->>'supplier_rfc', '')), ''),
        NULLIF(TRIM(COALESCE(p_mapping->>'unit_of_measure', '')), ''),
        NULLIF(TRIM(COALESCE(p_mapping->>'presentation', '')), ''),
        v_actor.id, v_actor.display_name, v_actor.organization_id
    )
    ON CONFLICT (id) DO UPDATE SET
        internal_code = EXCLUDED.internal_code,
        internal_product_id = EXCLUDED.internal_product_id,
        product_description = EXCLUDED.product_description,
        verified_by_uid = v_actor.id,
        verified_by_name = v_actor.display_name,
        updated_at = NOW()
    WHERE public.barcode_mappings.organization_id = v_actor.organization_id
    RETURNING * INTO v_saved;

    RETURN to_jsonb(v_saved);
END;
$$;

REVOKE ALL ON FUNCTION public.fn_check_invoice_duplicate(TEXT, TEXT, TEXT, TEXT, TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_check_invoice_duplicate(TEXT, TEXT, TEXT, TEXT, TEXT, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_create_invoice_with_items(JSONB, JSONB, JSONB, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_create_invoice_with_items(JSONB, JSONB, JSONB, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_attach_invoice_document(TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, BIGINT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_attach_invoice_document(TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, BIGINT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_approve_pending_invoice(TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_approve_pending_invoice(TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_update_invoice_item_association(TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_update_invoice_item_association(TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_toggle_item_non_inventory(TEXT, TEXT, BOOLEAN, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_toggle_item_non_inventory(TEXT, TEXT, BOOLEAN, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_report_unbilled_merchandise(TEXT, TEXT, TEXT, BIGINT, TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_report_unbilled_merchandise(TEXT, TEXT, TEXT, BIGINT, TEXT, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_request_count_correction(TEXT, TEXT, BIGINT, BIGINT, BIGINT, TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_request_count_correction(TEXT, TEXT, BIGINT, BIGINT, BIGINT, TEXT, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_resolve_incident(TEXT, TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_resolve_incident(TEXT, TEXT, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_finish_my_participation(TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_finish_my_participation(TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_reactivate_my_participation(TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_reactivate_my_participation(TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_resolve_participant_by_supervisor(TEXT, UUID, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_resolve_participant_by_supervisor(TEXT, UUID, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_save_supplier_mapping(JSONB) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_save_supplier_mapping(JSONB) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_save_supplier_parsing_rule(JSONB) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_save_supplier_parsing_rule(JSONB) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_save_barcode_mapping(JSONB) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_save_barcode_mapping(JSONB) TO authenticated, service_role;

NOTIFY pgrst, 'reload schema';
