-- MATHERRAM Migration 0008 (202612210001):
-- 1. Persistent queue public.drive_folder_deletion_queue for empty Google Drive folder cleanup & retries
-- 2. Strict zero-trust RLS + server-only RPCs for enqueuing, claiming deepest-first, pre-delete reverification,
--    cache cleanup (drive_folders_cache), audit logging, and admin empty-folder preview/classification
-- 3. Helper fn_is_protected_matherram_folder_path to permanently protect root & main folders
--    (MATHERRAM, Facturas, Evidencias, Reportes, Respaldos)
-- 4. Upgrade fn_delete_reception_complete and fn_delete_unstarted_invoice to return candidate_folders
--    belonging strictly to the deleted invoice/reception for safe post-file-deletion empty-folder cleanup
-- Forward-only migration. Preserves all previous migrations and leaves public.products catalog untouched.

-- ============================================================================
-- 1. PERSISTENT QUEUE FOR EMPTY GOOGLE DRIVE FOLDERS
-- ============================================================================

CREATE TABLE IF NOT EXISTS public.drive_folder_deletion_queue (
    id TEXT PRIMARY KEY,
    drive_folder_id TEXT NOT NULL,
    folder_path TEXT NOT NULL,
    folder_name TEXT NOT NULL DEFAULT '',
    parent_drive_id TEXT,
    depth INT NOT NULL DEFAULT 0,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    source_invoice_id TEXT,
    source_folio TEXT NOT NULL DEFAULT '',
    reason TEXT NOT NULL DEFAULT '',
    requested_by_uid UUID REFERENCES public.users(id) ON DELETE SET NULL,
    requested_by_name TEXT NOT NULL DEFAULT '',
    status TEXT NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'IN_PROGRESS', 'FAILED', 'COMPLETED', 'SKIPPED')),
    retry_count INT NOT NULL DEFAULT 0,
    last_error TEXT,
    next_retry_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    completed_at TIMESTAMPTZ
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_drive_folder_queue_org_folder_active
    ON public.drive_folder_deletion_queue (organization_id, drive_folder_id)
    WHERE status IN ('PENDING', 'IN_PROGRESS', 'FAILED');

CREATE INDEX IF NOT EXISTS idx_drive_folder_queue_retry
    ON public.drive_folder_deletion_queue (organization_id, status, depth DESC, next_retry_at);

CREATE INDEX IF NOT EXISTS idx_drive_folder_queue_invoice
    ON public.drive_folder_deletion_queue (organization_id, source_invoice_id);

ALTER TABLE public.drive_folder_deletion_queue ENABLE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS p_drive_folder_queue_select ON public.drive_folder_deletion_queue;
CREATE POLICY p_drive_folder_queue_select ON public.drive_folder_deletion_queue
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

DROP POLICY IF EXISTS p_drive_folder_queue_no_direct_insert ON public.drive_folder_deletion_queue;
DROP POLICY IF EXISTS p_drive_folder_queue_no_direct_update ON public.drive_folder_deletion_queue;
DROP POLICY IF EXISTS p_drive_folder_queue_no_direct_delete ON public.drive_folder_deletion_queue;

CREATE POLICY p_drive_folder_queue_no_direct_insert ON public.drive_folder_deletion_queue
    FOR INSERT WITH CHECK (FALSE);
CREATE POLICY p_drive_folder_queue_no_direct_update ON public.drive_folder_deletion_queue
    FOR UPDATE USING (FALSE) WITH CHECK (FALSE);
CREATE POLICY p_drive_folder_queue_no_direct_delete ON public.drive_folder_deletion_queue
    FOR DELETE USING (FALSE);

REVOKE ALL ON public.drive_folder_deletion_queue FROM PUBLIC, anon, authenticated;
GRANT SELECT ON public.drive_folder_deletion_queue TO authenticated;
GRANT ALL PRIVILEGES ON public.drive_folder_deletion_queue TO service_role;

-- ============================================================================
-- 2. PROTECTED ROOT/MAIN FOLDER & REFERENCE GUARDS
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_is_protected_matherram_folder_path(p_folder_path TEXT)
RETURNS BOOLEAN
LANGUAGE SQL
IMMUTABLE
AS $$
    SELECT CASE
        WHEN NULLIF(TRIM(COALESCE(p_folder_path, '')), '') IS NULL THEN TRUE
        WHEN TRIM(BOTH '/' FROM TRIM(p_folder_path)) IN (
            'MATHERRAM',
            'MATHERRAM/Facturas',
            'MATHERRAM/Evidencias',
            'MATHERRAM/Reportes',
            'MATHERRAM/Respaldos'
        ) THEN TRUE
        WHEN LOWER(TRIM(BOTH '/' FROM TRIM(p_folder_path))) IN (
            'matherram',
            'matherram/facturas',
            'matherram/evidencias',
            'matherram/reportes',
            'matherram/respaldos'
        ) THEN TRUE
        WHEN TRIM(BOTH '/' FROM TRIM(p_folder_path)) NOT LIKE 'MATHERRAM/Facturas/%'
         AND TRIM(BOTH '/' FROM TRIM(p_folder_path)) NOT LIKE 'MATHERRAM/Evidencias/%' THEN TRUE
        ELSE FALSE
    END;
$$;

CREATE OR REPLACE FUNCTION public.fn_is_drive_folder_referenced_in_db(
    p_org_id TEXT,
    p_drive_folder_id TEXT DEFAULT NULL,
    p_folder_path TEXT DEFAULT NULL
)
RETURNS BOOLEAN
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_folder_id TEXT := NULLIF(TRIM(COALESCE(p_drive_folder_id, '')), '');
    v_path TEXT := NULLIF(TRIM(BOTH '/' FROM TRIM(COALESCE(p_folder_path, ''))), '');
    v_path_prefix TEXT;
BEGIN
    IF v_path IS NOT NULL THEN
        v_path_prefix := v_path || '/%';
    END IF;

    IF v_folder_id IS NOT NULL THEN
        -- Active file metadata in ANY organization inside this folder
        IF EXISTS (
            SELECT 1 FROM public.drive_files df
            WHERE df.drive_folder_id = v_folder_id
        ) THEN
            RETURN TRUE;
        END IF;

        -- Foreign organization ownership in drive_folders_cache
        IF v_org_id IS NOT NULL AND EXISTS (
            SELECT 1 FROM public.drive_folders_cache fc
            WHERE fc.drive_folder_id = v_folder_id
              AND fc.organization_id IS DISTINCT FROM v_org_id
        ) THEN
            RETURN TRUE;
        END IF;

        -- Foreign organization active queue item
        IF v_org_id IS NOT NULL AND EXISTS (
            SELECT 1 FROM public.drive_folder_deletion_queue fq
            WHERE fq.drive_folder_id = v_folder_id
              AND fq.organization_id IS DISTINCT FROM v_org_id
              AND fq.status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
        ) THEN
            RETURN TRUE;
        END IF;
    END IF;

    IF v_path IS NOT NULL THEN
        IF EXISTS (
            SELECT 1 FROM public.drive_files df
            WHERE df.folder_path = v_path
               OR df.folder_path LIKE v_path_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        -- Any active invoice whose invoice_id suffix matches a segment in the folder path
        IF EXISTS (
            SELECT 1 FROM public.invoices i
            WHERE v_path LIKE ('%_' || i.id)
               OR v_path LIKE ('%_' || i.id || '/%')
               OR v_path LIKE ('%/' || i.id)
               OR v_path LIKE ('%/' || i.id || '/%')
        ) THEN
            RETURN TRUE;
        END IF;
    END IF;

    RETURN FALSE;
END;
$$;

-- ============================================================================
-- 3. SERVER-ONLY FOLDER CLEANUP QUEUE & REVERIFICATION RPCs
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_enqueue_drive_folder_cleanup(
    p_org_id TEXT,
    p_folders JSONB DEFAULT '[]'::jsonb,
    p_source_invoice_id TEXT DEFAULT NULL,
    p_source_folio TEXT DEFAULT '',
    p_reason TEXT DEFAULT 'Limpieza automática de carpeta vacía en Google Drive',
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
    v_clean_reason TEXT := COALESCE(NULLIF(TRIM(COALESCE(p_reason, '')), ''), 'Limpieza automática de carpeta vacía en Google Drive');
    v_item JSONB;
    v_folder_id TEXT;
    v_folder_path TEXT;
    v_folder_name TEXT;
    v_parent_id TEXT;
    v_depth INT;
    v_enqueued INT := 0;
    v_skipped INT := 0;
    v_enqueued_ids TEXT[] := ARRAY[]::TEXT[];
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_enqueue_drive_folder_cleanup solo puede invocarse desde el servidor (service_role).';
    END IF;

    IF v_clean_org_id IS NULL THEN
        RAISE EXCEPTION 'Se requiere p_org_id para encolar limpieza de carpetas.';
    END IF;

    IF p_actor_uid IS NULL THEN
        RAISE EXCEPTION 'Se requiere p_actor_uid para encolar limpieza de carpetas.';
    END IF;

    SELECT * INTO v_actor
    FROM public.users
    WHERE id = p_actor_uid
      AND active = TRUE
      AND status = 'ACTIVE'
      AND role IN ('ADMIN', 'SUPERVISOR');
    IF NOT FOUND OR v_actor.organization_id IS DISTINCT FROM v_clean_org_id THEN
        RAISE EXCEPTION 'Acceso denegado: usuario no autorizado para encolar carpetas de esta organización.';
    END IF;

    FOR v_item IN SELECT * FROM jsonb_array_elements(COALESCE(p_folders, '[]'::jsonb))
    LOOP
        v_folder_id := NULLIF(TRIM(COALESCE(v_item->>'drive_folder_id', '')), '');
        v_folder_path := NULLIF(TRIM(BOTH '/' FROM TRIM(COALESCE(v_item->>'folder_path', ''))), '');
        v_folder_name := COALESCE(NULLIF(TRIM(COALESCE(v_item->>'folder_name', '')), ''), split_part(COALESCE(v_folder_path, ''), '/', array_length(string_to_array(COALESCE(v_folder_path, ''), '/'), 1)));
        v_parent_id := NULLIF(TRIM(COALESCE(v_item->>'parent_drive_id', '')), '');
        v_depth := COALESCE((v_item->>'depth')::int, GREATEST(0, COALESCE(array_length(string_to_array(COALESCE(v_folder_path, ''), '/'), 1), 1) - 1));

        IF v_folder_id IS NULL OR v_folder_path IS NULL THEN
            v_skipped := v_skipped + 1;
            CONTINUE;
        END IF;

        IF public.fn_is_protected_matherram_folder_path(v_folder_path) OR v_depth < 2 THEN
            v_skipped := v_skipped + 1;
            CONTINUE;
        END IF;

        IF public.fn_is_drive_folder_referenced_in_db(v_clean_org_id, v_folder_id, v_folder_path) THEN
            v_skipped := v_skipped + 1;
            CONTINUE;
        END IF;

        INSERT INTO public.drive_folder_deletion_queue (
            id, drive_folder_id, folder_path, folder_name, parent_drive_id, depth,
            organization_id, source_invoice_id, source_folio, reason,
            requested_by_uid, requested_by_name, status, next_retry_at
        ) VALUES (
            'dfq_' || replace(gen_random_uuid()::text, '-', ''),
            v_folder_id,
            v_folder_path,
            v_folder_name,
            v_parent_id,
            v_depth,
            v_clean_org_id,
            NULLIF(TRIM(COALESCE(p_source_invoice_id, '')), ''),
            COALESCE(NULLIF(TRIM(COALESCE(p_source_folio, '')), ''), 'CARPETA_VACIA'),
            v_clean_reason,
            v_actor.id,
            v_actor.display_name,
            'PENDING',
            NOW()
        )
        ON CONFLICT (organization_id, drive_folder_id)
        WHERE status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
        DO NOTHING;

        IF FOUND THEN
            v_enqueued := v_enqueued + 1;
        END IF;
        IF NOT (v_folder_id = ANY(v_enqueued_ids)) THEN
            v_enqueued_ids := array_append(v_enqueued_ids, v_folder_id);
        END IF;
    END LOOP;

    RETURN jsonb_build_object(
        'enqueued_count', v_enqueued,
        'skipped_count', v_skipped,
        'folder_ids', to_jsonb(COALESCE(v_enqueued_ids, ARRAY[]::TEXT[]))
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_claim_drive_folder_cleanup_batch(
    p_org_id TEXT,
    p_drive_folder_ids TEXT[] DEFAULT NULL,
    p_limit INT DEFAULT 100,
    p_force BOOLEAN DEFAULT FALSE,
    p_actor_uid UUID DEFAULT NULL
)
RETURNS TABLE (
    id TEXT,
    drive_folder_id TEXT,
    folder_path TEXT,
    folder_name TEXT,
    parent_drive_id TEXT,
    depth INT,
    source_invoice_id TEXT,
    source_folio TEXT,
    reason TEXT,
    retry_count INT,
    can_delete BOOLEAN,
    defer_reason TEXT
)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_clean_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_rec public.drive_folder_deletion_queue%ROWTYPE;
    v_has_pending_files BOOLEAN;
    v_db_referenced BOOLEAN;
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_claim_drive_folder_cleanup_batch solo puede invocarse desde el servidor (service_role).';
    END IF;

    IF v_clean_org_id IS NULL OR p_actor_uid IS NULL THEN
        RAISE EXCEPTION 'Se requieren p_org_id y p_actor_uid.';
    END IF;

    SELECT * INTO v_actor
    FROM public.users
    WHERE id = p_actor_uid
      AND active = TRUE
      AND status = 'ACTIVE'
      AND role IN ('ADMIN', 'SUPERVISOR');
    IF NOT FOUND OR v_actor.organization_id IS DISTINCT FROM v_clean_org_id THEN
        RAISE EXCEPTION 'Acceso denegado: usuario no autorizado para procesar cola de carpetas en esta organización.';
    END IF;

    -- Order deepest-first so nested subfolders are always processed before parent folders
    FOR v_rec IN
        SELECT q.*
        FROM public.drive_folder_deletion_queue q
        WHERE q.organization_id = v_clean_org_id
          AND q.status IN ('PENDING', 'FAILED', 'IN_PROGRESS')
          AND (
              p_drive_folder_ids IS NULL
              OR array_length(p_drive_folder_ids, 1) IS NULL
              OR q.drive_folder_id = ANY(p_drive_folder_ids)
          )
          AND (
              p_force = TRUE
              OR q.next_retry_at <= NOW()
              OR (q.status = 'IN_PROGRESS' AND q.updated_at < NOW() - INTERVAL '2 minutes')
          )
        ORDER BY q.depth DESC, LENGTH(q.folder_path) DESC, q.created_at ASC
        LIMIT LEAST(GREATEST(COALESCE(p_limit, 100), 1), 200)
        FOR UPDATE SKIP LOCKED
    LOOP
        IF public.fn_is_protected_matherram_folder_path(v_rec.folder_path) OR v_rec.depth < 2 THEN
            UPDATE public.drive_folder_deletion_queue q
            SET status = 'SKIPPED',
                last_error = 'Carpeta raíz o principal protegida de MATHERRAM',
                completed_at = NOW(),
                updated_at = NOW()
            WHERE q.id = v_rec.id
              AND q.organization_id = v_clean_org_id;

            id := v_rec.id;
            drive_folder_id := v_rec.drive_folder_id;
            folder_path := v_rec.folder_path;
            folder_name := v_rec.folder_name;
            parent_drive_id := v_rec.parent_drive_id;
            depth := v_rec.depth;
            source_invoice_id := v_rec.source_invoice_id;
            source_folio := v_rec.source_folio;
            reason := v_rec.reason;
            retry_count := v_rec.retry_count;
            can_delete := FALSE;
            defer_reason := 'Carpeta raíz o principal protegida de MATHERRAM';
            RETURN NEXT;
            CONTINUE;
        END IF;

        v_db_referenced := public.fn_is_drive_folder_referenced_in_db(v_clean_org_id, v_rec.drive_folder_id, v_rec.folder_path);
        IF v_db_referenced THEN
            UPDATE public.drive_folder_deletion_queue q
            SET status = 'SKIPPED',
                last_error = 'Carpeta con referencias activas o pertenencia de otra organización en Supabase',
                completed_at = NOW(),
                updated_at = NOW()
            WHERE q.id = v_rec.id
              AND q.organization_id = v_clean_org_id;

            id := v_rec.id;
            drive_folder_id := v_rec.drive_folder_id;
            folder_path := v_rec.folder_path;
            folder_name := v_rec.folder_name;
            parent_drive_id := v_rec.parent_drive_id;
            depth := v_rec.depth;
            source_invoice_id := v_rec.source_invoice_id;
            source_folio := v_rec.source_folio;
            reason := v_rec.reason;
            retry_count := v_rec.retry_count;
            can_delete := FALSE;
            defer_reason := 'Carpeta con referencias activas en Supabase';
            RETURN NEXT;
            CONTINUE;
        END IF;

        -- Wait until physical deletion of files for the source invoice has completed
        SELECT (
            v_rec.source_invoice_id IS NOT NULL AND EXISTS (
                SELECT 1 FROM public.drive_deletion_queue dq
                WHERE dq.organization_id = v_clean_org_id
                  AND dq.source_invoice_id = v_rec.source_invoice_id
                  AND dq.status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
            )
        ) INTO v_has_pending_files;

        IF v_has_pending_files THEN
            UPDATE public.drive_folder_deletion_queue q
            SET status = 'FAILED',
                last_error = 'En espera de confirmar el borrado físico de los archivos de la factura/recepción',
                next_retry_at = NOW() + INTERVAL '15 seconds',
                updated_at = NOW()
            WHERE q.id = v_rec.id
              AND q.organization_id = v_clean_org_id;

            id := v_rec.id;
            drive_folder_id := v_rec.drive_folder_id;
            folder_path := v_rec.folder_path;
            folder_name := v_rec.folder_name;
            parent_drive_id := v_rec.parent_drive_id;
            depth := v_rec.depth;
            source_invoice_id := v_rec.source_invoice_id;
            source_folio := v_rec.source_folio;
            reason := v_rec.reason;
            retry_count := v_rec.retry_count;
            can_delete := FALSE;
            defer_reason := 'Aún hay archivos pendientes por eliminar para esta recepción';
            RETURN NEXT;
            CONTINUE;
        END IF;

        UPDATE public.drive_folder_deletion_queue q
        SET status = 'IN_PROGRESS',
            updated_at = NOW()
        WHERE q.id = v_rec.id
          AND q.organization_id = v_clean_org_id;

        id := v_rec.id;
        drive_folder_id := v_rec.drive_folder_id;
        folder_path := v_rec.folder_path;
        folder_name := v_rec.folder_name;
        parent_drive_id := v_rec.parent_drive_id;
        depth := v_rec.depth;
        source_invoice_id := v_rec.source_invoice_id;
        source_folio := v_rec.source_folio;
        reason := v_rec.reason;
        retry_count := v_rec.retry_count;
        can_delete := TRUE;
        defer_reason := NULL;
        RETURN NEXT;
    END LOOP;
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_reverify_drive_folder_before_delete(
    p_org_id TEXT,
    p_queue_id TEXT,
    p_drive_folder_id TEXT,
    p_actor_uid UUID DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_item public.drive_folder_deletion_queue%ROWTYPE;
    v_clean_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_clean_folder_id TEXT := NULLIF(TRIM(COALESCE(p_drive_folder_id, '')), '');
    v_has_pending_files BOOLEAN := FALSE;
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_reverify_drive_folder_before_delete solo puede invocarse desde el servidor (service_role).';
    END IF;

    IF v_clean_org_id IS NULL OR v_clean_folder_id IS NULL THEN
        RAISE EXCEPTION 'Se requieren p_org_id y p_drive_folder_id.';
    END IF;

    IF p_actor_uid IS NOT NULL THEN
        SELECT * INTO v_actor
        FROM public.users
        WHERE id = p_actor_uid
          AND active = TRUE
          AND status = 'ACTIVE'
          AND role IN ('ADMIN', 'SUPERVISOR');
        IF NOT FOUND OR v_actor.organization_id IS DISTINCT FROM v_clean_org_id THEN
            RAISE EXCEPTION 'Acceso denegado para reverificar carpeta en esta organización.';
        END IF;
    END IF;

    SELECT * INTO v_item
    FROM public.drive_folder_deletion_queue
    WHERE id = p_queue_id
      AND organization_id = v_clean_org_id
      AND drive_folder_id = v_clean_folder_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RETURN jsonb_build_object('can_delete', FALSE, 'reason', 'Carpeta no encontrada en la cola autorizada');
    END IF;

    IF public.fn_is_protected_matherram_folder_path(v_item.folder_path) OR v_item.depth < 2 THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'SKIPPED',
            last_error = 'Carpeta raíz o principal protegida de MATHERRAM',
            completed_at = NOW(),
            updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object('can_delete', FALSE, 'reason', 'Carpeta raíz o principal protegida');
    END IF;

    IF public.fn_is_drive_folder_referenced_in_db(v_clean_org_id, v_clean_folder_id, v_item.folder_path) THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'SKIPPED',
            last_error = 'Carpeta con referencias activas en Supabase antes de eliminar',
            completed_at = NOW(),
            updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object('can_delete', FALSE, 'reason', 'Carpeta aún referenciada en Supabase');
    END IF;

    SELECT (
        v_item.source_invoice_id IS NOT NULL AND EXISTS (
            SELECT 1 FROM public.drive_deletion_queue dq
            WHERE dq.organization_id = v_clean_org_id
              AND dq.source_invoice_id = v_item.source_invoice_id
              AND dq.status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
        )
    ) INTO v_has_pending_files;

    IF v_has_pending_files THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'FAILED',
            last_error = 'Aún existen archivos pendientes de borrar en Drive para esta factura',
            next_retry_at = NOW() + INTERVAL '15 seconds',
            updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object('can_delete', FALSE, 'defer', TRUE, 'reason', 'Archivos pendientes de borrado físico');
    END IF;

    RETURN jsonb_build_object('can_delete', TRUE);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_complete_drive_folder_cleanup_item(
    p_queue_id TEXT,
    p_success BOOLEAN,
    p_error TEXT DEFAULT NULL,
    p_skipped BOOLEAN DEFAULT FALSE,
    p_actor_uid UUID DEFAULT NULL
)
RETURNS VOID
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_item public.drive_folder_deletion_queue%ROWTYPE;
    v_actor public.users%ROWTYPE;
    v_next_retry INT;
    v_backoff_sec INT;
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_complete_drive_folder_cleanup_item solo puede invocarse desde el servidor (service_role).';
    END IF;

    SELECT * INTO v_item FROM public.drive_folder_deletion_queue WHERE id = p_queue_id FOR UPDATE;
    IF NOT FOUND THEN
        RETURN;
    END IF;

    IF p_actor_uid IS NOT NULL THEN
        SELECT * INTO v_actor
        FROM public.users
        WHERE id = p_actor_uid
          AND active = TRUE
          AND status = 'ACTIVE'
          AND role IN ('ADMIN', 'SUPERVISOR');
        IF NOT FOUND OR v_actor.organization_id IS DISTINCT FROM v_item.organization_id THEN
            RAISE EXCEPTION 'Acceso denegado: el actor no pertenece a la organización del elemento de carpeta.';
        END IF;
    END IF;

    IF p_success THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'COMPLETED',
            last_error = NULL,
            completed_at = NOW(),
            updated_at = NOW()
        WHERE id = p_queue_id;

        -- Purge deleted folder from drive_folders_cache so future uploads recreate it cleanly
        DELETE FROM public.drive_folders_cache
        WHERE organization_id = v_item.organization_id
          AND (drive_folder_id = v_item.drive_folder_id OR folder_path = v_item.folder_path);
    ELSIF p_skipped THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'SKIPPED',
            last_error = COALESCE(NULLIF(TRIM(COALESCE(p_error, '')), ''), 'Omitida por seguridad (no vacía o protegida)'),
            completed_at = NOW(),
            updated_at = NOW()
        WHERE id = p_queue_id;
    ELSE
        v_next_retry := COALESCE(v_item.retry_count, 0) + 1;
        v_backoff_sec := LEAST(900, 15 * (2 ^ LEAST(v_next_retry - 1, 6)));
        UPDATE public.drive_folder_deletion_queue
        SET status = 'FAILED',
            retry_count = v_next_retry,
            last_error = LEFT(COALESCE(NULLIF(TRIM(p_error), ''), 'Error al limpiar carpeta en Google Drive'), 400),
            next_retry_at = NOW() + make_interval(secs => v_backoff_sec),
            updated_at = NOW()
        WHERE id = p_queue_id;
    END IF;
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_record_drive_folder_cleanup_audit(
    p_org_id TEXT,
    p_actor_uid UUID,
    p_action TEXT DEFAULT 'DRIVE_EMPTY_FOLDERS_CLEANUP',
    p_target_id TEXT DEFAULT 'drive_folders',
    p_reason TEXT DEFAULT 'Limpieza automática de carpetas vacías',
    p_deleted_count INT DEFAULT 0,
    p_pending_count INT DEFAULT 0,
    p_skipped_count INT DEFAULT 0,
    p_details JSONB DEFAULT '{}'::jsonb
)
RETURNS TEXT
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_audit_id TEXT := 'aud_' || replace(gen_random_uuid()::text, '-', '');
    v_clean_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_record_drive_folder_cleanup_audit solo puede invocarse desde el servidor (service_role).';
    END IF;

    SELECT * INTO v_actor
    FROM public.users
    WHERE id = p_actor_uid
      AND active = TRUE
      AND status = 'ACTIVE'
      AND role IN ('ADMIN', 'SUPERVISOR');
    IF NOT FOUND OR v_actor.organization_id IS DISTINCT FROM v_clean_org_id THEN
        RAISE EXCEPTION 'Acceso denegado para auditar limpieza de carpetas.';
    END IF;

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, metadata, summary, organization_id, created_at
    ) VALUES (
        v_audit_id,
        COALESCE(NULLIF(TRIM(p_action), ''), 'DRIVE_EMPTY_FOLDERS_CLEANUP'),
        v_actor.id,
        v_actor.display_name,
        v_actor.role,
        'drive_folders_cache',
        COALESCE(NULLIF(TRIM(p_target_id), ''), 'drive_folders'),
        COALESCE(NULLIF(TRIM(p_reason), ''), 'Limpieza segura de carpetas vacías en Google Drive'),
        COALESCE(p_details, '{}'::jsonb) || jsonb_build_object(
            'folders_deleted_count', GREATEST(0, COALESCE(p_deleted_count, 0)),
            'folders_pending_count', GREATEST(0, COALESCE(p_pending_count, 0)),
            'folders_skipped_count', GREATEST(0, COALESCE(p_skipped_count, 0))
        ),
        'Usuario ' || v_actor.display_name || ' (' || v_actor.role || ') ejecutó limpieza de carpetas en Drive: ' ||
            GREATEST(0, COALESCE(p_deleted_count, 0)) || ' eliminada(s), ' ||
            GREATEST(0, COALESCE(p_pending_count, 0)) || ' pendiente(s), ' ||
            GREATEST(0, COALESCE(p_skipped_count, 0)) || ' omitida(s). Motivo: ' ||
            LEFT(COALESCE(NULLIF(TRIM(p_reason), ''), 'Limpieza de carpetas vacías'), 180),
        v_clean_org_id,
        NOW()
    );

    RETURN v_audit_id;
END;
$$;

-- ============================================================================
-- 4. ADMIN PREVIEW & SAFE RECOVERY FOR OLD EMPTY MATHERRAM FOLDERS
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_classify_empty_drive_folders(
    p_org_id TEXT,
    p_candidates JSONB DEFAULT '[]'::jsonb,
    p_actor_uid UUID DEFAULT NULL,
    p_dry_run BOOLEAN DEFAULT TRUE,
    p_confirm_delete BOOLEAN DEFAULT FALSE,
    p_reason TEXT DEFAULT 'Limpieza administrativa de carpetas vacías antiguas de MATHERRAM'
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_clean_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_clean_reason TEXT := COALESCE(NULLIF(TRIM(COALESCE(p_reason, '')), ''), 'Limpieza administrativa de carpetas vacías antiguas de MATHERRAM');
    v_cand JSONB;
    v_folder_id TEXT;
    v_folder_path TEXT;
    v_folder_name TEXT;
    v_parent_id TEXT;
    v_depth INT;
    v_active_children INT;
    v_trashed_children INT;
    v_is_shared BOOLEAN;
    v_app_tag TEXT;
    v_app_org_id TEXT;
    v_tree_verified BOOLEAN;
    v_cache_org_id TEXT;
    v_has_other_org BOOLEAN;
    v_has_verifiable_ownership BOOLEAN;
    v_verified_candidates JSONB := '[]'::jsonb;
    v_verified_folder_ids TEXT[] := ARRAY[]::TEXT[];
    v_verified_folder_paths TEXT[] := ARRAY[]::TEXT[];
    v_manual_review_paths TEXT[] := ARRAY[]::TEXT[];
    v_protected_count INT := 0;
    v_occupied_count INT := 0;
    v_manual_review_count INT := 0;
    v_scanned_count INT := 0;
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_classify_empty_drive_folders solo puede invocarse desde el servidor (service_role).';
    END IF;

    IF v_clean_org_id IS NULL OR p_actor_uid IS NULL THEN
        RAISE EXCEPTION 'Se requieren p_org_id y p_actor_uid.';
    END IF;

    IF NOT COALESCE(p_dry_run, TRUE) AND NOT COALESCE(p_confirm_delete, FALSE) THEN
        RAISE EXCEPTION 'La vista previa es el modo predeterminado; se requiere confirmación explícita (p_confirm_delete = TRUE) para eliminar carpetas vacías.';
    END IF;

    SELECT * INTO v_actor
    FROM public.users
    WHERE id = p_actor_uid
      AND active = TRUE
      AND status = 'ACTIVE'
      AND role = 'ADMIN';
    IF NOT FOUND OR v_actor.organization_id IS DISTINCT FROM v_clean_org_id THEN
        RAISE EXCEPTION 'Solo un Administrador activo de la organización puede revisar y limpiar carpetas vacías.';
    END IF;

    FOR v_cand IN
        SELECT c
        FROM jsonb_array_elements(COALESCE(p_candidates, '[]'::jsonb)) AS c
        ORDER BY COALESCE((c->>'depth')::int, 0) DESC, LENGTH(COALESCE(c->>'folder_path', '')) DESC
    LOOP
        v_folder_id := NULLIF(TRIM(COALESCE(v_cand->>'drive_folder_id', '')), '');
        v_folder_path := NULLIF(TRIM(BOTH '/' FROM TRIM(COALESCE(v_cand->>'folder_path', ''))), '');
        v_folder_name := COALESCE(NULLIF(TRIM(COALESCE(v_cand->>'name', '')), ''), '');
        v_parent_id := NULLIF(TRIM(COALESCE(v_cand->>'parent_drive_id', '')), '');
        v_depth := COALESCE((v_cand->>'depth')::int, 0);

        IF v_folder_id IS NULL OR v_folder_path IS NULL THEN
            CONTINUE;
        END IF;
        v_scanned_count := v_scanned_count + 1;

        -- 1. Never delete root or main MATHERRAM folders
        IF public.fn_is_protected_matherram_folder_path(v_folder_path) OR v_depth < 2 THEN
            v_protected_count := v_protected_count + 1;
            CONTINUE;
        END IF;

        -- 2. Check active or trashed contents discovered in Drive API
        v_active_children := COALESCE((v_cand->>'active_child_count')::int, 0);
        v_trashed_children := COALESCE((v_cand->>'trashed_child_count')::int, 0);
        IF v_active_children > 0 OR v_trashed_children > 0 THEN
            v_occupied_count := v_occupied_count + 1;
            CONTINUE;
        END IF;

        -- 3. Check cross-org / Supabase active references
        v_app_tag := NULLIF(TRIM(COALESCE(v_cand->'app_properties'->>'app', '')), '');
        v_app_org_id := NULLIF(TRIM(COALESCE(v_cand->'app_properties'->>'organization_id', '')), '');
        v_is_shared := COALESCE((v_cand->>'shared')::boolean, FALSE)
            OR NOT COALESCE((v_cand->>'owned_by_me')::boolean, TRUE);
        v_tree_verified := COALESCE((v_cand->>'matherram_folder_verified')::boolean, FALSE);

        SELECT fc.organization_id INTO v_cache_org_id
        FROM public.drive_folders_cache fc
        WHERE fc.drive_folder_id = v_folder_id
        LIMIT 1;

        v_has_other_org := (v_app_org_id IS NOT NULL AND v_app_org_id IS DISTINCT FROM v_actor.organization_id)
            OR (v_cache_org_id IS NOT NULL AND v_cache_org_id IS DISTINCT FROM v_actor.organization_id);

        IF v_has_other_org OR public.fn_is_drive_folder_referenced_in_db(v_actor.organization_id, v_folder_id, v_folder_path) THEN
            v_protected_count := v_protected_count + 1;
            CONTINUE;
        END IF;

        -- 4. Require verifiable MATHERRAM + admin organization ownership & exclusive ownership (not shared)
        v_has_verifiable_ownership :=
            NOT v_is_shared
            AND (v_app_tag IS NULL OR v_app_tag = 'MATHERRAM')
            AND (
                (v_app_tag = 'MATHERRAM' AND v_app_org_id = v_actor.organization_id)
                OR (v_tree_verified AND v_cache_org_id = v_actor.organization_id)
            );

        IF NOT v_has_verifiable_ownership THEN
            v_manual_review_count := v_manual_review_count + 1;
            IF COALESCE(array_length(v_manual_review_paths, 1), 0) < 50 THEN
                v_manual_review_paths := array_append(v_manual_review_paths, v_folder_path);
            END IF;
            CONTINUE;
        END IF;

        v_verified_candidates := v_verified_candidates || jsonb_build_array(
            jsonb_build_object(
                'drive_folder_id', v_folder_id,
                'folder_path', v_folder_path,
                'folder_name', v_folder_name,
                'parent_drive_id', v_parent_id,
                'depth', v_depth
            )
        );
        v_verified_folder_ids := array_append(v_verified_folder_ids, v_folder_id);
        IF COALESCE(array_length(v_verified_folder_paths, 1), 0) < 50 THEN
            v_verified_folder_paths := array_append(v_verified_folder_paths, v_folder_path);
        END IF;
    END LOOP;

    IF NOT p_dry_run AND p_confirm_delete AND COALESCE(array_length(v_verified_folder_ids, 1), 0) > 0 THEN
        PERFORM public.fn_enqueue_drive_folder_cleanup(
            v_actor.organization_id,
            v_verified_candidates,
            NULL,
            'LIMPIEZA_CARPETAS_VACIAS',
            v_clean_reason,
            v_actor.id
        );
    END IF;

    RETURN jsonb_build_object(
        'dry_run', p_dry_run,
        'confirm_delete', p_confirm_delete,
        'scanned_folders', v_scanned_count,
        'empty_folders_found', COALESCE(array_length(v_verified_folder_ids, 1), 0),
        'occupied_or_trashed_count', v_occupied_count,
        'protected_count', v_protected_count,
        'manual_review_count', v_manual_review_count,
        'manual_review_paths', to_jsonb(COALESCE(v_manual_review_paths, ARRAY[]::TEXT[])),
        'empty_folder_ids', to_jsonb(COALESCE(v_verified_folder_ids, ARRAY[]::TEXT[])),
        'empty_folder_paths', to_jsonb(COALESCE(v_verified_folder_paths, ARRAY[]::TEXT[])),
        'empty_folder_items', v_verified_candidates
    );
END;
$$;

-- ============================================================================
-- 5. UPGRADE DELETION RPCs TO INCLUDE candidate_folders FOR THE DELETED INVOICE
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_collect_invoice_candidate_folders(
    p_org_id TEXT,
    p_folder_rows JSONB
)
RETURNS JSONB
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_item JSONB;
    v_path TEXT;
    v_parts TEXT[];
    v_i INT;
    v_subpath TEXT;
    v_cache_row RECORD;
    v_seen_paths TEXT[] := ARRAY[]::TEXT[];
    v_result JSONB := '[]'::jsonb;
BEGIN
    FOR v_item IN SELECT * FROM jsonb_array_elements(COALESCE(p_folder_rows, '[]'::jsonb))
    LOOP
        v_path := NULLIF(TRIM(BOTH '/' FROM TRIM(COALESCE(v_item->>'folder_path', ''))), '');
        IF v_path IS NULL THEN
            CONTINUE;
        END IF;
        v_parts := string_to_array(v_path, '/');
        IF v_parts IS NULL OR array_length(v_parts, 1) IS NULL THEN
            CONTINUE;
        END IF;

        -- Expand from leaf down to depth >= 2 (stopping before Facturas / Evidencias / MATHERRAM)
        FOR v_i IN REVERSE array_length(v_parts, 1) .. 3
        LOOP
            v_subpath := array_to_string(v_parts[1:v_i], '/');
            IF (v_subpath = ANY(v_seen_paths)) OR public.fn_is_protected_matherram_folder_path(v_subpath) THEN
                CONTINUE;
            END IF;
            v_seen_paths := array_append(v_seen_paths, v_subpath);

            SELECT fc.drive_folder_id, fc.parent_drive_id, fc.folder_name
            INTO v_cache_row
            FROM public.drive_folders_cache fc
            WHERE fc.organization_id = p_org_id
              AND fc.folder_path = v_subpath
            LIMIT 1;

            IF FOUND AND COALESCE(TRIM(v_cache_row.drive_folder_id), '') <> '' THEN
                v_result := v_result || jsonb_build_array(
                    jsonb_build_object(
                        'drive_folder_id', v_cache_row.drive_folder_id,
                        'folder_path', v_subpath,
                        'folder_name', v_cache_row.folder_name,
                        'parent_drive_id', v_cache_row.parent_drive_id,
                        'depth', v_i - 1
                    )
                );
            ELSIF v_i = array_length(v_parts, 1) AND NULLIF(TRIM(COALESCE(v_item->>'drive_folder_id', '')), '') IS NOT NULL THEN
                v_result := v_result || jsonb_build_array(
                    jsonb_build_object(
                        'drive_folder_id', TRIM(v_item->>'drive_folder_id'),
                        'folder_path', v_subpath,
                        'folder_name', v_parts[v_i],
                        'parent_drive_id', NULL,
                        'depth', v_i - 1
                    )
                );
            END IF;
        END LOOP;
    END LOOP;

    -- Return sorted deepest-first
    RETURN COALESCE((
        SELECT jsonb_agg(elem ORDER BY (elem->>'depth')::int DESC, LENGTH(elem->>'folder_path') DESC)
        FROM jsonb_array_elements(v_result) AS elem
    ), '[]'::jsonb);
END;
$$;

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
    v_raw_folder_rows JSONB := '[]'::jsonb;
    v_candidate_folders JSONB := '[]'::jsonb;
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

    -- Capture folder metadata associated with this invoice/reception before deleting drive_files
    SELECT COALESCE(jsonb_agg(DISTINCT jsonb_build_object(
        'drive_folder_id', src.drive_folder_id,
        'folder_path', src.folder_path
    )), '[]'::jsonb)
    INTO v_raw_folder_rows
    FROM (
        SELECT df.drive_folder_id, df.folder_path
        FROM public.drive_files df
        WHERE df.organization_id = v_inv.organization_id
          AND df.category <> 'RESPALDO'
          AND (df.id = ANY(COALESCE(v_candidate_row_ids, ARRAY[]::TEXT[]))
               OR df.drive_file_id = ANY(COALESCE(v_candidate_row_ids, ARRAY[]::TEXT[])))
        UNION ALL
        SELECT fc.drive_folder_id, fc.folder_path
        FROM public.drive_folders_cache fc
        WHERE fc.organization_id = v_inv.organization_id
          AND (fc.folder_path LIKE ('%_' || p_invoice_id)
               OR fc.folder_path LIKE ('%_' || p_invoice_id || '/%'))
    ) src;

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

    v_candidate_folders := public.fn_collect_invoice_candidate_folders(v_inv.organization_id, v_raw_folder_rows);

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
            'candidate_folders_count', jsonb_array_length(v_candidate_folders),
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
        'storage_paths_deleted', to_jsonb(COALESCE(v_storage_paths, ARRAY[]::TEXT[])),
        'candidate_folders', v_candidate_folders
    );

    IF v_clean_op_id IS NOT NULL THEN
        INSERT INTO public.operation_ids (operation_id, op_type, actor_uid, invoice_id, result_json)
        VALUES (v_clean_op_id, 'DELETE_RECEPTION', v_actor.id, p_invoice_id, v_result)
        ON CONFLICT (operation_id) DO NOTHING;
    END IF;

    RETURN v_result;
END;
$$;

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
    v_raw_folder_rows JSONB := '[]'::jsonb;
    v_candidate_folders JSONB := '[]'::jsonb;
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

    -- Capture folder metadata before deleting drive_files rows
    SELECT COALESCE(jsonb_agg(DISTINCT jsonb_build_object(
        'drive_folder_id', src.drive_folder_id,
        'folder_path', src.folder_path
    )), '[]'::jsonb)
    INTO v_raw_folder_rows
    FROM (
        SELECT df.drive_folder_id, df.folder_path
        FROM public.drive_files df
        WHERE df.organization_id = v_inv.organization_id
          AND df.category <> 'RESPALDO'
          AND (df.id = ANY(COALESCE(v_candidate_row_ids, ARRAY[]::TEXT[]))
               OR df.drive_file_id = ANY(COALESCE(v_candidate_row_ids, ARRAY[]::TEXT[])))
        UNION ALL
        SELECT fc.drive_folder_id, fc.folder_path
        FROM public.drive_folders_cache fc
        WHERE fc.organization_id = v_inv.organization_id
          AND (fc.folder_path LIKE ('%_' || p_invoice_id)
               OR fc.folder_path LIKE ('%_' || p_invoice_id || '/%'))
    ) src;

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

    v_candidate_folders := public.fn_collect_invoice_candidate_folders(v_inv.organization_id, v_raw_folder_rows);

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
            'candidate_folders_count', jsonb_array_length(v_candidate_folders),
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
        'storage_paths_deleted', to_jsonb(COALESCE(v_storage_paths, ARRAY[]::TEXT[])),
        'candidate_folders', v_candidate_folders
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
-- 6. LOCK DOWN ALL SERVER-ONLY FOLDER CLEANUP FUNCTIONS
-- ============================================================================

REVOKE ALL ON FUNCTION public.fn_is_drive_folder_referenced_in_db(TEXT, TEXT, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_is_drive_folder_referenced_in_db(TEXT, TEXT, TEXT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_enqueue_drive_folder_cleanup(TEXT, JSONB, TEXT, TEXT, TEXT, UUID) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_enqueue_drive_folder_cleanup(TEXT, JSONB, TEXT, TEXT, TEXT, UUID) TO service_role;

REVOKE ALL ON FUNCTION public.fn_claim_drive_folder_cleanup_batch(TEXT, TEXT[], INT, BOOLEAN, UUID) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_claim_drive_folder_cleanup_batch(TEXT, TEXT[], INT, BOOLEAN, UUID) TO service_role;

REVOKE ALL ON FUNCTION public.fn_reverify_drive_folder_before_delete(TEXT, TEXT, TEXT, UUID) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_reverify_drive_folder_before_delete(TEXT, TEXT, TEXT, UUID) TO service_role;

REVOKE ALL ON FUNCTION public.fn_complete_drive_folder_cleanup_item(TEXT, BOOLEAN, TEXT, BOOLEAN, UUID) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_complete_drive_folder_cleanup_item(TEXT, BOOLEAN, TEXT, BOOLEAN, UUID) TO service_role;

REVOKE ALL ON FUNCTION public.fn_record_drive_folder_cleanup_audit(TEXT, UUID, TEXT, TEXT, TEXT, INT, INT, INT, JSONB) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_record_drive_folder_cleanup_audit(TEXT, UUID, TEXT, TEXT, TEXT, INT, INT, INT, JSONB) TO service_role;

REVOKE ALL ON FUNCTION public.fn_classify_empty_drive_folders(TEXT, JSONB, UUID, BOOLEAN, BOOLEAN, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_classify_empty_drive_folders(TEXT, JSONB, UUID, BOOLEAN, BOOLEAN, TEXT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_collect_invoice_candidate_folders(TEXT, JSONB) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_collect_invoice_candidate_folders(TEXT, JSONB) TO service_role;

NOTIFY pgrst, 'reload schema';
