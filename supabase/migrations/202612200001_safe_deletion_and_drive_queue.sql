-- MATHERRAM Migration 0006:
-- 1. Persistent Google Drive deletion queue (deduplicated per org + drive_file_id, retry backoff, error tracking)
-- 2. Structured reason & metadata on audit_logs (preserving user, timestamp, and mandatory reason)
-- 3. Reference-checked physical Drive file eligibility helper (PDF, XML, photos across all tables)
-- 4. Atomic, idempotent fn_delete_reception_complete (ADMIN only, mandatory reason) and
--    fn_delete_unstarted_invoice (ADMIN or SUPERVISOR only, unstarted guard, mandatory reason)
-- 5. Queue claim/completion/ownership-verification RPCs for drive-proxy
-- Forward-only migration. Does NOT modify previous migrations or touch public.products catalog.

-- ============================================================================
-- 1. AUDIT LOG ENHANCEMENTS (USER, DATE/TIME, REASON, METADATA)
-- ============================================================================

ALTER TABLE public.audit_logs
    ADD COLUMN IF NOT EXISTS reason TEXT,
    ADD COLUMN IF NOT EXISTS metadata JSONB NOT NULL DEFAULT '{}'::jsonb;

-- ============================================================================
-- 2. PERSISTENT DRIVE DELETION QUEUE (NO DUPLICATE ACTIVE ENTRIES)
-- ============================================================================

CREATE TABLE IF NOT EXISTS public.drive_deletion_queue (
    id TEXT PRIMARY KEY,
    drive_file_id TEXT NOT NULL,
    drive_row_id TEXT,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    source_invoice_id TEXT,
    source_folio TEXT NOT NULL DEFAULT '',
    reason TEXT NOT NULL DEFAULT '',
    requested_by_uid UUID REFERENCES public.users(id) ON DELETE SET NULL,
    requested_by_name TEXT NOT NULL DEFAULT '',
    status TEXT NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'IN_PROGRESS', 'FAILED', 'COMPLETED')),
    retry_count INT NOT NULL DEFAULT 0,
    last_error TEXT,
    next_retry_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    completed_at TIMESTAMPTZ
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_drive_deletion_queue_org_file_active
    ON public.drive_deletion_queue (organization_id, drive_file_id)
    WHERE status IN ('PENDING', 'IN_PROGRESS', 'FAILED');

CREATE INDEX IF NOT EXISTS idx_drive_deletion_queue_retry
    ON public.drive_deletion_queue (organization_id, status, next_retry_at);

CREATE INDEX IF NOT EXISTS idx_drive_deletion_queue_invoice
    ON public.drive_deletion_queue (organization_id, source_invoice_id);

ALTER TABLE public.drive_deletion_queue ENABLE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS p_drive_deletion_queue_select ON public.drive_deletion_queue;
CREATE POLICY p_drive_deletion_queue_select ON public.drive_deletion_queue
    FOR SELECT USING (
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

DROP POLICY IF EXISTS p_drive_deletion_queue_admin ON public.drive_deletion_queue;
DROP POLICY IF EXISTS p_drive_deletion_queue_no_direct_insert ON public.drive_deletion_queue;
DROP POLICY IF EXISTS p_drive_deletion_queue_no_direct_update ON public.drive_deletion_queue;
DROP POLICY IF EXISTS p_drive_deletion_queue_no_direct_delete ON public.drive_deletion_queue;

CREATE POLICY p_drive_deletion_queue_no_direct_insert ON public.drive_deletion_queue
    FOR INSERT WITH CHECK (FALSE);
CREATE POLICY p_drive_deletion_queue_no_direct_update ON public.drive_deletion_queue
    FOR UPDATE USING (FALSE) WITH CHECK (FALSE);
CREATE POLICY p_drive_deletion_queue_no_direct_delete ON public.drive_deletion_queue
    FOR DELETE USING (FALSE);

REVOKE ALL ON public.drive_deletion_queue FROM PUBLIC, anon, authenticated;
GRANT SELECT ON public.drive_deletion_queue TO authenticated;
GRANT ALL PRIVILEGES ON public.drive_deletion_queue TO service_role;

-- ============================================================================
-- 3. REFERENCE CHECK HELPER FOR GOOGLE DRIVE FILES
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
            SELECT 1 FROM public.reception_movements rm
            WHERE rm.evidence_storage_path = ('drive://' || v_row_id)
               OR rm.evidence_storage_path LIKE v_row_prefix
        ) THEN
            RETURN TRUE;
        END IF;
    END IF;

    IF v_file_id IS NOT NULL THEN
        v_file_prefix := 'drive://' || v_file_id || '/%';
        IF EXISTS (
            SELECT 1 FROM public.drive_files df
            WHERE df.drive_file_id = v_file_id
              AND (v_row_id IS NULL OR df.id <> v_row_id)
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.invoices i
            WHERE i.storage_pdf_path = ('drive://' || v_file_id)
               OR i.storage_pdf_path LIKE v_file_prefix
               OR i.storage_xml_path = ('drive://' || v_file_id)
               OR i.storage_xml_path LIKE v_file_prefix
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
    END IF;

    RETURN FALSE;
END;
$$;

-- ============================================================================
-- 4. ATOMIC & IDEMPOTENT RECEPTION DELETION (ADMIN ONLY, MANDATORY REASON)
-- ============================================================================

DROP FUNCTION IF EXISTS public.fn_delete_reception_complete(TEXT, TEXT, UUID);
DROP FUNCTION IF EXISTS public.fn_delete_reception_complete(TEXT, TEXT, UUID, TEXT);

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
    v_drive_ids_to_delete TEXT[] := ARRAY[]::TEXT[];
    v_drive_rows_deleted INT := 0;
    v_effective_uid UUID;
    v_row RECORD;
    v_still_referenced BOOLEAN;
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

    -- Idempotency replay check scoped to the actor's organization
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
        UNION ALL
        SELECT NULLIF(inc.evidence_photo_uri, '') FROM public.incidents inc WHERE inc.invoice_id = p_invoice_id
        UNION ALL
        SELECT NULLIF(rm.evidence_storage_path, '') FROM public.reception_movements rm WHERE rm.invoice_id = p_invoice_id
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

    -- Atomic delete of invoice (cascades items, documents, locks, participants, movements, allocations, lots, evidence_photos, incidents)
    DELETE FROM public.invoices
    WHERE id = p_invoice_id
      AND organization_id = v_actor.organization_id;

    -- Clean up notifications & historical operation_ids linked to this reception & organization
    DELETE FROM public.notifications
    WHERE reference_id = p_invoice_id
      AND organization_id = v_inv.organization_id;
    DELETE FROM public.operation_ids o
    USING public.users u
    WHERE o.actor_uid = u.id
      AND u.organization_id = v_inv.organization_id
      AND o.invoice_id = p_invoice_id
      AND (v_clean_op_id IS NULL OR o.operation_id <> v_clean_op_id);

    -- Remove unreferenced drive_files metadata rows and durably queue physical Drive IDs not used by any other record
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
            'drive_rows_deleted', v_drive_rows_deleted,
            'drive_files_queued', COALESCE(array_length(v_drive_ids_to_delete, 1), 0),
            'deleted_at_utc', to_char(v_deleted_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"'),
            'operation_id', v_clean_op_id
        ),
        'Usuario ' || v_actor.display_name || ' (' || v_actor.role || ') eliminó recepción folio ' ||
            v_inv.folio || ' (' || v_inv.supplier_name || ', estado ' || v_inv.status ||
            ', fecha ' || to_char(v_deleted_at AT TIME ZONE 'UTC', 'YYYY-MM-DD HH24:MI:SS "UTC"') ||
            ', archivos depurados=' || v_drive_rows_deleted || '). Motivo: ' || LEFT(v_clean_reason, 240),
        v_inv.organization_id,
        v_deleted_at
    );

    v_result := jsonb_build_object(
        'deleted', TRUE,
        'idempotent_replay', FALSE,
        'invoice_id', p_invoice_id,
        'folio', v_inv.folio,
        'audit_id', v_audit_id,
        'drive_rows_deleted', v_drive_rows_deleted,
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
-- 5. ATOMIC & IDEMPOTENT UNSTARTED INVOICE DELETION (ADMIN OR SUPERVISOR)
-- ============================================================================

DROP FUNCTION IF EXISTS public.fn_delete_unstarted_invoice(TEXT);
DROP FUNCTION IF EXISTS public.fn_delete_unstarted_invoice(TEXT, TEXT, UUID, TEXT);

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
    v_drive_rows_deleted INT := 0;
    v_effective_uid UUID;
    v_row RECORD;
    v_still_referenced BOOLEAN;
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
            'drive_rows_deleted', v_drive_rows_deleted,
            'drive_files_queued', COALESCE(array_length(v_drive_ids_to_delete, 1), 0),
            'deleted_at_utc', to_char(v_deleted_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"'),
            'operation_id', v_clean_op_id
        ),
        'Usuario ' || v_actor.display_name || ' (' || v_actor.role || ') eliminó factura sin recepción iniciada folio ' ||
            v_inv.folio || ' (' || v_inv.supplier_name || ', fecha ' ||
            to_char(v_deleted_at AT TIME ZONE 'UTC', 'YYYY-MM-DD HH24:MI:SS "UTC"') ||
            ', archivos depurados=' || v_drive_rows_deleted || '). Motivo: ' || LEFT(v_clean_reason, 240),
        v_inv.organization_id,
        v_deleted_at
    );

    v_result := jsonb_build_object(
        'deleted', TRUE,
        'idempotent_replay', FALSE,
        'invoice_id', p_invoice_id,
        'folio', v_inv.folio,
        'audit_id', v_audit_id,
        'drive_rows_deleted', v_drive_rows_deleted,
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
-- 6. SERVER-ONLY PERSISTENT DRIVE DELETION QUEUE RPCS (STRICT TENANT ISOLATION)
-- ============================================================================

DROP FUNCTION IF EXISTS public.fn_claim_drive_deletion_batch(TEXT, TEXT[], INT, BOOLEAN);
DROP FUNCTION IF EXISTS public.fn_claim_drive_deletion_batch(TEXT, TEXT[], INT, BOOLEAN, UUID);

CREATE OR REPLACE FUNCTION public.fn_claim_drive_deletion_batch(
    p_org_id TEXT,
    p_drive_file_ids TEXT[] DEFAULT NULL,
    p_limit INT DEFAULT 25,
    p_force BOOLEAN DEFAULT FALSE,
    p_actor_uid UUID DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_clean_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_items JSONB := '[]'::jsonb;
    v_row RECORD;
    v_can_delete BOOLEAN;
BEGIN
    IF v_clean_org_id IS NULL THEN
        RAISE EXCEPTION 'Se requiere p_org_id para procesar la cola de eliminación.';
    END IF;

    IF COALESCE(auth.role(), '') = 'service_role' THEN
        IF p_actor_uid IS NOT NULL THEN
            SELECT * INTO v_actor
            FROM public.users
            WHERE id = p_actor_uid
              AND active = TRUE
              AND status = 'ACTIVE'
              AND role IN ('ADMIN', 'SUPERVISOR');
            IF NOT FOUND THEN
                RAISE EXCEPTION 'Solo Administrador o Supervisor activos pueden procesar la cola de eliminación en Drive.';
            END IF;
            IF v_actor.organization_id IS DISTINCT FROM v_clean_org_id THEN
                RAISE EXCEPTION 'Acceso denegado: el usuario no pertenece a la organización de la cola.';
            END IF;
        END IF;
    ELSE
        SELECT * INTO v_actor
        FROM public.users
        WHERE id = auth.uid()
          AND active = TRUE
          AND status = 'ACTIVE'
          AND role IN ('ADMIN', 'SUPERVISOR');
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Solo Administrador o Supervisor activos pueden procesar la cola de eliminación en Drive.';
        END IF;
        IF p_actor_uid IS NOT NULL AND p_actor_uid IS DISTINCT FROM v_actor.id THEN
            RAISE EXCEPTION 'Suplantación detectada: p_actor_uid no coincide con el usuario autenticado.';
        END IF;
        IF v_actor.organization_id IS DISTINCT FROM v_clean_org_id THEN
            RAISE EXCEPTION 'Acceso denegado: no puedes reclamar elementos de otra organización.';
        END IF;
    END IF;

    -- Recover stale IN_PROGRESS leases older than 5 minutes after crashed Edge calls
    UPDATE public.drive_deletion_queue
    SET status = 'FAILED',
        last_error = COALESCE(last_error, 'Tiempo de espera agotado en proceso previo'),
        next_retry_at = NOW(),
        updated_at = NOW()
    WHERE organization_id = v_clean_org_id
      AND status = 'IN_PROGRESS'
      AND updated_at < NOW() - INTERVAL '5 minutes';

    FOR v_row IN
        SELECT q.*
        FROM public.drive_deletion_queue q
        WHERE q.organization_id = v_clean_org_id
          AND (
              q.status = 'PENDING'
              OR (q.status = 'FAILED' AND (p_force OR q.next_retry_at <= NOW()))
          )
          AND (
              p_drive_file_ids IS NULL
              OR array_length(p_drive_file_ids, 1) IS NULL
              OR q.drive_file_id = ANY(p_drive_file_ids)
          )
        ORDER BY q.created_at ASC
        LIMIT LEAST(GREATEST(COALESCE(p_limit, 25), 1), 100)
        FOR UPDATE SKIP LOCKED
    LOOP
        v_can_delete := NOT public.fn_is_drive_file_referenced(NULL, v_row.drive_file_id);

        IF NOT v_can_delete THEN
            UPDATE public.drive_deletion_queue
            SET status = 'COMPLETED',
                last_error = 'Omitido: archivo aún utilizado por otro registro',
                completed_at = NOW(),
                updated_at = NOW()
            WHERE id = v_row.id
              AND organization_id = v_clean_org_id;
        ELSE
            UPDATE public.drive_deletion_queue
            SET status = 'IN_PROGRESS',
                updated_at = NOW()
            WHERE id = v_row.id
              AND organization_id = v_clean_org_id;
        END IF;

        v_items := v_items || jsonb_build_array(
            jsonb_build_object(
                'id', v_row.id,
                'drive_file_id', v_row.drive_file_id,
                'retry_count', v_row.retry_count,
                'can_delete', v_can_delete,
                'source_invoice_id', v_row.source_invoice_id,
                'source_folio', v_row.source_folio
            )
        );
    END LOOP;

    RETURN v_items;
END;
$$;

DROP FUNCTION IF EXISTS public.fn_complete_drive_deletion_item(TEXT, BOOLEAN, TEXT);
DROP FUNCTION IF EXISTS public.fn_complete_drive_deletion_item(TEXT, BOOLEAN, TEXT, UUID);

CREATE OR REPLACE FUNCTION public.fn_complete_drive_deletion_item(
    p_queue_id TEXT,
    p_success BOOLEAN,
    p_error TEXT DEFAULT NULL,
    p_actor_uid UUID DEFAULT NULL
)
RETURNS VOID
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_has_actor_scope BOOLEAN := FALSE;
    v_item public.drive_deletion_queue%ROWTYPE;
    v_delay_secs INT;
BEGIN
    IF COALESCE(auth.role(), '') = 'service_role' THEN
        IF p_actor_uid IS NOT NULL THEN
            SELECT * INTO v_actor
            FROM public.users
            WHERE id = p_actor_uid
              AND active = TRUE
              AND status = 'ACTIVE'
              AND role IN ('ADMIN', 'SUPERVISOR');
            IF NOT FOUND THEN
                RAISE EXCEPTION 'Solo Administrador o Supervisor activos pueden actualizar la cola de eliminación.';
            END IF;
            v_has_actor_scope := TRUE;
        END IF;
    ELSE
        SELECT * INTO v_actor
        FROM public.users
        WHERE id = auth.uid()
          AND active = TRUE
          AND status = 'ACTIVE'
          AND role IN ('ADMIN', 'SUPERVISOR');
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Permiso denegado para actualizar la cola de eliminación.';
        END IF;
        IF p_actor_uid IS NOT NULL AND p_actor_uid IS DISTINCT FROM v_actor.id THEN
            RAISE EXCEPTION 'Suplantación detectada: p_actor_uid no coincide con el usuario autenticado.';
        END IF;
        v_has_actor_scope := TRUE;
    END IF;

    IF v_has_actor_scope THEN
        SELECT * INTO v_item
        FROM public.drive_deletion_queue
        WHERE id = p_queue_id
          AND organization_id = v_actor.organization_id
        FOR UPDATE;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Elemento de cola de eliminación no encontrado o acceso denegado para tu organización.';
        END IF;
    ELSE
        SELECT * INTO v_item
        FROM public.drive_deletion_queue
        WHERE id = p_queue_id
        FOR UPDATE;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Elemento de cola de eliminación no encontrado.';
        END IF;
    END IF;

    IF p_success THEN
        UPDATE public.drive_deletion_queue
        SET status = 'COMPLETED',
            last_error = NULL,
            completed_at = NOW(),
            updated_at = NOW()
        WHERE id = v_item.id
          AND organization_id = v_item.organization_id;
    ELSE
        v_delay_secs := LEAST(3600, (15 * power(2, LEAST(COALESCE(v_item.retry_count, 0), 8)))::INT);

        UPDATE public.drive_deletion_queue
        SET status = 'FAILED',
            retry_count = COALESCE(v_item.retry_count, 0) + 1,
            last_error = LEFT(COALESCE(NULLIF(TRIM(p_error), ''), 'Error al eliminar archivo en Google Drive'), 500),
            next_retry_at = NOW() + make_interval(secs => v_delay_secs),
            updated_at = NOW()
        WHERE id = v_item.id
          AND organization_id = v_item.organization_id;
    END IF;
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_verify_and_enqueue_drive_files(
    p_org_id TEXT,
    p_drive_file_ids TEXT[],
    p_actor_uid UUID,
    p_actor_name TEXT,
    p_reason TEXT DEFAULT 'Depuración manual de archivos'
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_clean_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_id TEXT;
    v_df public.drive_files%ROWTYPE;
    v_allowed_ids TEXT[] := ARRAY[]::TEXT[];
    v_rejected_ids TEXT[] := ARRAY[]::TEXT[];
    v_in_queue BOOLEAN;
BEGIN
    IF v_clean_org_id IS NULL THEN
        RAISE EXCEPTION 'Se requiere p_org_id para verificar archivos.';
    END IF;

    IF COALESCE(auth.role(), '') = 'service_role' THEN
        IF p_actor_uid IS NULL THEN
            RAISE EXCEPTION 'Se requiere p_actor_uid cuando se invoca con service_role.';
        END IF;
        SELECT * INTO v_actor
        FROM public.users
        WHERE id = p_actor_uid
          AND active = TRUE
          AND status = 'ACTIVE'
          AND role IN ('ADMIN', 'SUPERVISOR');
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Solo Administrador o Supervisor activos pueden depurar archivos.';
        END IF;
    ELSE
        SELECT * INTO v_actor
        FROM public.users
        WHERE id = auth.uid()
          AND active = TRUE
          AND status = 'ACTIVE'
          AND role IN ('ADMIN', 'SUPERVISOR');
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Solo Administrador o Supervisor activos pueden depurar archivos.';
        END IF;
        IF p_actor_uid IS NOT NULL AND p_actor_uid IS DISTINCT FROM v_actor.id THEN
            RAISE EXCEPTION 'Suplantación detectada: p_actor_uid no coincide con el usuario autenticado.';
        END IF;
    END IF;

    IF v_actor.organization_id IS DISTINCT FROM v_clean_org_id THEN
        RAISE EXCEPTION 'Acceso denegado: no puedes manipular archivos ni cola de otra organización.';
    END IF;

    IF p_drive_file_ids IS NULL OR array_length(p_drive_file_ids, 1) IS NULL THEN
        RETURN jsonb_build_object('allowed_ids', '[]'::jsonb, 'rejected_ids', '[]'::jsonb);
    END IF;

    FOREACH v_id IN ARRAY p_drive_file_ids
    LOOP
        v_id := TRIM(COALESCE(v_id, ''));
        IF v_id = '' THEN
            CONTINUE;
        END IF;

        SELECT EXISTS (
            SELECT 1 FROM public.drive_deletion_queue q
            WHERE q.organization_id = v_actor.organization_id
              AND q.drive_file_id = v_id
              AND q.status IN ('PENDING', 'FAILED')
        ) INTO v_in_queue;

        IF v_in_queue THEN
            IF NOT public.fn_is_drive_file_referenced(NULL, v_id) THEN
                v_allowed_ids := array_append(v_allowed_ids, v_id);
            ELSE
                v_rejected_ids := array_append(v_rejected_ids, v_id);
            END IF;
            CONTINUE;
        END IF;

        SELECT * INTO v_df
        FROM public.drive_files
        WHERE drive_file_id = v_id
          AND organization_id = v_actor.organization_id
        LIMIT 1
        FOR UPDATE;

        IF NOT FOUND THEN
            v_rejected_ids := array_append(v_rejected_ids, v_id);
            CONTINUE;
        END IF;

        IF public.fn_is_drive_file_referenced(v_df.id, NULL) THEN
            v_rejected_ids := array_append(v_rejected_ids, v_id);
            CONTINUE;
        END IF;

        DELETE FROM public.drive_files
        WHERE id = v_df.id
          AND organization_id = v_actor.organization_id;

        IF NOT public.fn_is_drive_file_referenced(NULL, v_df.drive_file_id) THEN
            INSERT INTO public.drive_deletion_queue (
                id, drive_file_id, drive_row_id, organization_id,
                source_invoice_id, source_folio, reason,
                requested_by_uid, requested_by_name, status, next_retry_at
            ) VALUES (
                'ddq_' || replace(gen_random_uuid()::text, '-', ''),
                v_df.drive_file_id,
                v_df.id,
                v_actor.organization_id,
                v_df.invoice_id,
                COALESCE(v_df.reception_label, ''),
                LEFT(COALESCE(NULLIF(TRIM(p_reason), ''), 'Depuración de archivos'), 240),
                v_actor.id,
                COALESCE(NULLIF(TRIM(v_actor.display_name), ''), p_actor_name),
                'PENDING',
                NOW()
            )
            ON CONFLICT (organization_id, drive_file_id)
            WHERE status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
            DO NOTHING;

            v_allowed_ids := array_append(v_allowed_ids, v_df.drive_file_id);
        ELSE
            v_rejected_ids := array_append(v_rejected_ids, v_id);
        END IF;
    END LOOP;

    RETURN jsonb_build_object(
        'allowed_ids', to_jsonb(COALESCE(v_allowed_ids, ARRAY[]::TEXT[])),
        'rejected_ids', to_jsonb(COALESCE(v_rejected_ids, ARRAY[]::TEXT[]))
    );
END;
$$;

-- Restrict internal server-only functions strictly to service_role (override schema default privileges)
REVOKE ALL ON FUNCTION public.fn_is_drive_file_referenced(TEXT, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_is_drive_file_referenced(TEXT, TEXT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_claim_drive_deletion_batch(TEXT, TEXT[], INT, BOOLEAN, UUID) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_claim_drive_deletion_batch(TEXT, TEXT[], INT, BOOLEAN, UUID) TO service_role;

REVOKE ALL ON FUNCTION public.fn_complete_drive_deletion_item(TEXT, BOOLEAN, TEXT, UUID) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_complete_drive_deletion_item(TEXT, BOOLEAN, TEXT, UUID) TO service_role;

REVOKE ALL ON FUNCTION public.fn_verify_and_enqueue_drive_files(TEXT, TEXT[], UUID, TEXT, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_verify_and_enqueue_drive_files(TEXT, TEXT[], UUID, TEXT, TEXT) TO service_role;

-- Deletion RPCs remain gated by active staff, role, and same-organization checks (typically called via drive-proxy)
REVOKE ALL ON FUNCTION public.fn_delete_reception_complete(TEXT, TEXT, UUID, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_delete_reception_complete(TEXT, TEXT, UUID, TEXT) TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_delete_unstarted_invoice(TEXT, TEXT, UUID, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_delete_unstarted_invoice(TEXT, TEXT, UUID, TEXT) TO authenticated, service_role;

NOTIFY pgrst, 'reload schema';
