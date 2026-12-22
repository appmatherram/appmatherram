-- MATHERRAM Migration 0009 (202612210002):
-- Concurrency & TOCTOU Hardening for Empty Google Drive Folder Cleanup:
-- 1. Persistent active upload write leases (public.drive_folder_write_leases) + write_epoch fencing
--    and deletion lock columns on public.drive_folders_cache so concurrent uploads cannot be wiped
--    by Google Drive recursive folder DELETE.
-- 2. 'MANUAL_REVIEW' status in public.drive_folder_deletion_queue for any folder where exclusive
--    write quiescence cannot be guaranteed (shared Year/Month/Supplier folders, active write leases,
--    recent write activity, missing cache lock, or concurrent Drive metadata change).
-- 3. Pre-delete atomic lock confirmation RPC (fn_confirm_drive_folder_lock_for_delete) and upgraded
--    claim / reverify / complete / audit / preview RPCs.
-- Forward-only migration. Preserves all previous migrations and leaves public.products catalog untouched.

-- ============================================================================
-- 1. FOLDER WRITE EPOCH & ACTIVE WRITE LEASES (UPLOAD <-> DELETE FENCING)
-- ============================================================================

ALTER TABLE public.drive_folders_cache
    ADD COLUMN IF NOT EXISTS last_write_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    ADD COLUMN IF NOT EXISTS write_epoch BIGINT NOT NULL DEFAULT 1,
    ADD COLUMN IF NOT EXISTS deletion_locked_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS deletion_lock_owner TEXT;

CREATE INDEX IF NOT EXISTS idx_drive_folders_cache_org_id
    ON public.drive_folders_cache (organization_id, drive_folder_id);

CREATE TABLE IF NOT EXISTS public.drive_folder_write_leases (
    id TEXT PRIMARY KEY,
    lease_token TEXT NOT NULL,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    drive_folder_id TEXT,
    folder_path TEXT NOT NULL,
    invoice_id TEXT,
    holder_uid UUID REFERENCES public.users(id) ON DELETE SET NULL,
    operation_kind TEXT NOT NULL DEFAULT 'UPLOAD',
    acquired_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at TIMESTAMPTZ NOT NULL DEFAULT (NOW() + INTERVAL '5 minutes'),
    released_at TIMESTAMPTZ
);

CREATE INDEX IF NOT EXISTS idx_drive_folder_write_leases_active_id
    ON public.drive_folder_write_leases (organization_id, drive_folder_id, expires_at)
    WHERE released_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_drive_folder_write_leases_active_path
    ON public.drive_folder_write_leases (organization_id, folder_path, expires_at)
    WHERE released_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_drive_folder_write_leases_token
    ON public.drive_folder_write_leases (organization_id, lease_token);

ALTER TABLE public.drive_folder_write_leases ENABLE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS p_drive_folder_leases_no_client ON public.drive_folder_write_leases;
CREATE POLICY p_drive_folder_leases_no_client ON public.drive_folder_write_leases
    FOR ALL USING (FALSE) WITH CHECK (FALSE);

REVOKE ALL ON public.drive_folder_write_leases FROM PUBLIC, anon, authenticated;
GRANT ALL PRIVILEGES ON public.drive_folder_write_leases TO service_role;

-- ============================================================================
-- 2. MANUAL_REVIEW STATUS & LOCK METADATA ON FOLDER DELETION QUEUE
-- ============================================================================

ALTER TABLE public.drive_folder_deletion_queue
    ADD COLUMN IF NOT EXISTS manual_review_required BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS review_reason TEXT,
    ADD COLUMN IF NOT EXISTS write_epoch_snapshot BIGINT;

ALTER TABLE public.drive_folder_deletion_queue
    DROP CONSTRAINT IF EXISTS drive_folder_deletion_queue_status_check;

ALTER TABLE public.drive_folder_deletion_queue
    ADD CONSTRAINT drive_folder_deletion_queue_status_check
    CHECK (status IN ('PENDING', 'IN_PROGRESS', 'FAILED', 'COMPLETED', 'SKIPPED', 'MANUAL_REVIEW'));

DROP INDEX IF EXISTS uq_drive_folder_queue_org_folder_active;
CREATE UNIQUE INDEX uq_drive_folder_queue_org_folder_active
    ON public.drive_folder_deletion_queue (organization_id, drive_folder_id)
    WHERE status IN ('PENDING', 'IN_PROGRESS', 'FAILED', 'MANUAL_REVIEW');

-- ============================================================================
-- 3. LEAF EXCLUSIVITY & CONCURRENT WRITE DETECTION HELPERS
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_is_dedicated_leaf_folder_path(
    p_folder_path TEXT,
    p_source_invoice_id TEXT DEFAULT NULL
)
RETURNS BOOLEAN
LANGUAGE plpgsql
IMMUTABLE
AS $$
DECLARE
    v_clean TEXT := NULLIF(TRIM(BOTH '/' FROM TRIM(COALESCE(p_folder_path, ''))), '');
    v_parts TEXT[];
    v_len INT;
    v_section TEXT;
    v_leaf TEXT;
BEGIN
    IF v_clean IS NULL OR public.fn_is_protected_matherram_folder_path(v_clean) THEN
        RETURN FALSE;
    END IF;

    v_parts := string_to_array(v_clean, '/');
    v_len := COALESCE(array_length(v_parts, 1), 0);
    IF v_len < 5 THEN
        RETURN FALSE;
    END IF;

    v_section := LOWER(COALESCE(v_parts[2], ''));
    v_leaf := COALESCE(v_parts[v_len], '');

    -- Dedicated invoice document folder: MATHERRAM/Facturas/<Año>/<Mes>/<Proveedor>/<Factura> (6 segments, depth 5)
    IF v_section = 'facturas' AND v_len = 6 THEN
        IF NULLIF(TRIM(COALESCE(p_source_invoice_id, '')), '') IS NOT NULL THEN
            RETURN (
                v_leaf = TRIM(p_source_invoice_id)
                OR v_leaf LIKE ('%_' || TRIM(p_source_invoice_id))
            );
        END IF;
        RETURN TRUE;
    END IF;

    -- Dedicated evidence folder: MATHERRAM/Evidencias/<Año>/<Mes>/<Recepcion> (5 segments, depth 4)
    IF v_section = 'evidencias' AND v_len = 5 THEN
        IF NULLIF(TRIM(COALESCE(p_source_invoice_id, '')), '') IS NOT NULL THEN
            RETURN (
                v_leaf = TRIM(p_source_invoice_id)
                OR v_leaf LIKE ('%_' || TRIM(p_source_invoice_id))
            );
        END IF;
        RETURN TRUE;
    END IF;

    -- Year, Month, and Supplier ancestor folders are shared across multiple invoices; never auto-delete permanently
    RETURN FALSE;
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_has_active_or_recent_folder_write(
    p_org_id TEXT,
    p_drive_folder_id TEXT,
    p_folder_path TEXT,
    p_source_invoice_id TEXT DEFAULT NULL,
    p_quiet_window_seconds INT DEFAULT 120
)
RETURNS JSONB
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_folder_id TEXT := NULLIF(TRIM(COALESCE(p_drive_folder_id, '')), '');
    v_path TEXT := NULLIF(TRIM(BOTH '/' FROM TRIM(COALESCE(p_folder_path, ''))), '');
    v_invoice_id TEXT := NULLIF(TRIM(COALESCE(p_source_invoice_id, '')), '');
    v_quiet_sec INT := LEAST(GREATEST(COALESCE(p_quiet_window_seconds, 120), 10), 3600);
    v_has_active_lease BOOLEAN := FALSE;
    v_has_recent_write BOOLEAN := FALSE;
    v_reason TEXT := NULL;
BEGIN
    IF v_org_id IS NULL THEN
        RETURN jsonb_build_object(
            'blocked', TRUE,
            'has_active_lease', FALSE,
            'has_recent_write', FALSE,
            'reason', 'Falta organization_id para validar concurrencia de escritura'
        );
    END IF;

    -- 1. Any live unexpired write lease targeting this folder, any ancestor/descendant, or the source invoice
    SELECT EXISTS (
        SELECT 1
        FROM public.drive_folder_write_leases wl
        WHERE wl.organization_id = v_org_id
          AND wl.released_at IS NULL
          AND wl.expires_at > NOW()
          AND (
              (v_folder_id IS NOT NULL AND wl.drive_folder_id = v_folder_id)
              OR (v_invoice_id IS NOT NULL AND wl.invoice_id = v_invoice_id)
              OR (
                  v_path IS NOT NULL AND (
                      wl.folder_path = v_path
                      OR wl.folder_path LIKE (v_path || '/%')
                      OR v_path LIKE (wl.folder_path || '/%')
                  )
              )
          )
    ) INTO v_has_active_lease;

    IF v_has_active_lease THEN
        v_reason := 'Escritura o subida concurrente activa en la carpeta; conservada y pendiente de revisión';
        RETURN jsonb_build_object(
            'blocked', TRUE,
            'has_active_lease', TRUE,
            'has_recent_write', TRUE,
            'reason', v_reason
        );
    END IF;

    -- 2. Recent write or released upload lease within quiet window
    SELECT EXISTS (
        SELECT 1
        FROM public.drive_folders_cache fc
        WHERE fc.organization_id = v_org_id
          AND fc.last_write_at > NOW() - make_interval(secs => v_quiet_sec)
          AND (
              (v_folder_id IS NOT NULL AND fc.drive_folder_id = v_folder_id)
              OR (
                  v_path IS NOT NULL AND (
                      fc.folder_path = v_path
                      OR fc.folder_path LIKE (v_path || '/%')
                  )
              )
          )
    ) OR EXISTS (
        SELECT 1
        FROM public.drive_folder_write_leases wl
        WHERE wl.organization_id = v_org_id
          AND wl.released_at IS NOT NULL
          AND wl.released_at > NOW() - make_interval(secs => v_quiet_sec)
          AND (
              (v_folder_id IS NOT NULL AND wl.drive_folder_id = v_folder_id)
              OR (v_invoice_id IS NOT NULL AND wl.invoice_id = v_invoice_id)
              OR (
                  v_path IS NOT NULL AND (
                      wl.folder_path = v_path
                      OR wl.folder_path LIKE (v_path || '/%')
                  )
              )
          )
    ) INTO v_has_recent_write;

    IF v_has_recent_write THEN
        v_reason := 'Actividad de escritura reciente dentro de la ventana de seguridad; pendiente de revisión';
        RETURN jsonb_build_object(
            'blocked', TRUE,
            'has_active_lease', FALSE,
            'has_recent_write', TRUE,
            'reason', v_reason
        );
    END IF;

    RETURN jsonb_build_object(
        'blocked', FALSE,
        'has_active_lease', FALSE,
        'has_recent_write', FALSE,
        'reason', NULL
    );
END;
$$;

-- ============================================================================
-- 4. UPLOAD WRITE LEASE ACQUISITION, BINDING & RELEASE RPCs
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_acquire_drive_folder_write_lease(
    p_org_id TEXT,
    p_folder_paths TEXT[],
    p_invoice_id TEXT DEFAULT NULL,
    p_holder_uid UUID DEFAULT NULL,
    p_operation_kind TEXT DEFAULT 'UPLOAD',
    p_ttl_seconds INT DEFAULT 300
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_clean_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_clean_invoice_id TEXT := NULLIF(TRIM(COALESCE(p_invoice_id, '')), '');
    v_lease_token TEXT := 'wls_' || replace(gen_random_uuid()::text, '-', '');
    v_ttl_sec INT := LEAST(GREATEST(COALESCE(p_ttl_seconds, 300), 30), 900);
    v_expires TIMESTAMPTZ := NOW() + make_interval(secs => v_ttl_sec);
    v_raw_path TEXT;
    v_clean_path TEXT;
    v_count INT := 0;
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_acquire_drive_folder_write_lease solo puede invocarse desde el servidor (service_role).';
    END IF;

    IF v_clean_org_id IS NULL THEN
        RAISE EXCEPTION 'Se requiere p_org_id para adquirir bloqueo de escritura.';
    END IF;

    -- Break any active deletion locks & bump write_epoch on matching cached folders
    UPDATE public.drive_folders_cache fc
    SET deletion_locked_at = NULL,
        deletion_lock_owner = NULL,
        last_write_at = NOW(),
        write_epoch = COALESCE(fc.write_epoch, 1) + 1,
        updated_at = NOW()
    WHERE fc.organization_id = v_clean_org_id
      AND fc.folder_path = ANY(COALESCE(p_folder_paths, ARRAY[]::TEXT[]));

    -- Move any pending/in-progress folder deletion targeting these paths into MANUAL_REVIEW
    UPDATE public.drive_folder_deletion_queue fq
    SET status = 'MANUAL_REVIEW',
        manual_review_required = TRUE,
        review_reason = 'Escritura o subida concurrente iniciada en la carpeta; borrado automático cancelado',
        last_error = 'Escritura concurrente iniciada en la carpeta; pendiente de revisión',
        completed_at = NULL,
        updated_at = NOW()
    WHERE fq.organization_id = v_clean_org_id
      AND fq.status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
      AND (
          fq.folder_path = ANY(COALESCE(p_folder_paths, ARRAY[]::TEXT[]))
          OR (v_clean_invoice_id IS NOT NULL AND fq.source_invoice_id = v_clean_invoice_id)
      );

    FOREACH v_raw_path IN ARRAY COALESCE(p_folder_paths, ARRAY[]::TEXT[])
    LOOP
        v_clean_path := NULLIF(TRIM(BOTH '/' FROM TRIM(COALESCE(v_raw_path, ''))), '');
        IF v_clean_path IS NULL THEN
            CONTINUE;
        END IF;

        INSERT INTO public.drive_folder_write_leases (
            id, lease_token, organization_id, drive_folder_id, folder_path,
            invoice_id, holder_uid, operation_kind, acquired_at, expires_at, released_at
        )
        SELECT
            'lse_' || replace(gen_random_uuid()::text, '-', ''),
            v_lease_token,
            v_clean_org_id,
            fc.drive_folder_id,
            v_clean_path,
            v_clean_invoice_id,
            p_holder_uid,
            COALESCE(NULLIF(TRIM(p_operation_kind), ''), 'UPLOAD'),
            NOW(),
            v_expires,
            NULL
        FROM (SELECT 1) dummy
        LEFT JOIN public.drive_folders_cache fc
          ON fc.organization_id = v_clean_org_id
         AND fc.folder_path = v_clean_path;

        v_count := v_count + 1;
    END LOOP;

    RETURN jsonb_build_object(
        'lease_token', v_lease_token,
        'expires_at', v_expires,
        'paths_locked', v_count
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_bind_drive_folder_write_lease_ids(
    p_lease_token TEXT,
    p_org_id TEXT,
    p_folder_entries JSONB DEFAULT '[]'::jsonb
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_clean_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_entry JSONB;
    v_path TEXT;
    v_folder_id TEXT;
    v_bound INT := 0;
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_bind_drive_folder_write_lease_ids solo puede invocarse desde el servidor (service_role).';
    END IF;

    IF NULLIF(TRIM(COALESCE(p_lease_token, '')), '') IS NULL OR v_clean_org_id IS NULL THEN
        RETURN jsonb_build_object('bound', 0);
    END IF;

    FOR v_entry IN SELECT * FROM jsonb_array_elements(COALESCE(p_folder_entries, '[]'::jsonb))
    LOOP
        v_path := NULLIF(TRIM(BOTH '/' FROM TRIM(COALESCE(v_entry->>'folder_path', ''))), '');
        v_folder_id := NULLIF(TRIM(COALESCE(v_entry->>'drive_folder_id', '')), '');
        IF v_path IS NULL OR v_folder_id IS NULL THEN
            CONTINUE;
        END IF;

        UPDATE public.drive_folder_write_leases wl
        SET drive_folder_id = v_folder_id
        WHERE wl.lease_token = p_lease_token
          AND wl.organization_id = v_clean_org_id
          AND wl.folder_path = v_path
          AND wl.released_at IS NULL;

        UPDATE public.drive_folders_cache fc
        SET deletion_locked_at = NULL,
            deletion_lock_owner = NULL,
            last_write_at = NOW(),
            write_epoch = COALESCE(fc.write_epoch, 1) + 1,
            updated_at = NOW()
        WHERE fc.organization_id = v_clean_org_id
          AND (fc.drive_folder_id = v_folder_id OR fc.folder_path = v_path);

        UPDATE public.drive_folder_deletion_queue fq
        SET status = 'MANUAL_REVIEW',
            manual_review_required = TRUE,
            review_reason = 'Escritura concurrente vinculada a esta carpeta en Google Drive; borrado automático detenido',
            last_error = 'Escritura concurrente en esta carpeta; pendiente de revisión',
            updated_at = NOW()
        WHERE fq.organization_id = v_clean_org_id
          AND fq.status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
          AND (fq.drive_folder_id = v_folder_id OR fq.folder_path = v_path);

        v_bound := v_bound + 1;
    END LOOP;

    RETURN jsonb_build_object('bound', v_bound);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_release_drive_folder_write_lease(
    p_lease_token TEXT,
    p_org_id TEXT
)
RETURNS VOID
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_clean_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_release_drive_folder_write_lease solo puede invocarse desde el servidor (service_role).';
    END IF;

    IF NULLIF(TRIM(COALESCE(p_lease_token, '')), '') IS NULL OR v_clean_org_id IS NULL THEN
        RETURN;
    END IF;

    UPDATE public.drive_folders_cache fc
    SET last_write_at = NOW(),
        updated_at = NOW()
    FROM public.drive_folder_write_leases wl
    WHERE wl.lease_token = p_lease_token
      AND wl.organization_id = v_clean_org_id
      AND fc.organization_id = v_clean_org_id
      AND (fc.folder_path = wl.folder_path OR (wl.drive_folder_id IS NOT NULL AND fc.drive_folder_id = wl.drive_folder_id));

    UPDATE public.drive_folder_write_leases
    SET released_at = NOW()
    WHERE lease_token = p_lease_token
      AND organization_id = v_clean_org_id
      AND released_at IS NULL;
END;
$$;

-- ============================================================================
-- 5. UPGRADE CLEANUP BATCH, REVERIFY, ATOMIC LOCK CONFIRMATION & AUDIT RPCs
-- ============================================================================

DROP FUNCTION IF EXISTS public.fn_claim_drive_folder_cleanup_batch(TEXT, TEXT[], INT, BOOLEAN, UUID);

CREATE OR REPLACE FUNCTION public.fn_claim_drive_folder_cleanup_batch(
    p_org_id TEXT,
    p_drive_folder_ids TEXT[] DEFAULT NULL,
    p_limit INT DEFAULT 100,
    p_force BOOLEAN DEFAULT FALSE,
    p_actor_uid UUID DEFAULT NULL,
    p_mode TEXT DEFAULT 'AUTO',
    p_quiet_window_seconds INT DEFAULT 120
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
    manual_review BOOLEAN,
    defer_reason TEXT
)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_clean_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_mode TEXT := CASE WHEN UPPER(TRIM(COALESCE(p_mode, 'AUTO'))) = 'ADMIN_CONFIRMED' THEN 'ADMIN_CONFIRMED' ELSE 'AUTO' END;
    v_rec public.drive_folder_deletion_queue%ROWTYPE;
    v_has_pending_files BOOLEAN;
    v_db_referenced BOOLEAN;
    v_write_check JSONB;
    v_has_cache_lock BOOLEAN;
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_claim_drive_folder_cleanup_batch solo puede invocarse desde el servidor (service_role).';
    END IF;

    IF v_clean_org_id IS NULL OR p_actor_uid IS NULL THEN
        RAISE EXCEPTION 'Se requieren p_org_id y p_actor_uid.';
    END IF;

    SELECT * INTO v_actor
    FROM public.users
    WHERE users.id = p_actor_uid
      AND active = TRUE
      AND status = 'ACTIVE'
      AND (
          (v_mode = 'ADMIN_CONFIRMED' AND role = 'ADMIN')
          OR (v_mode = 'AUTO' AND role IN ('ADMIN', 'SUPERVISOR'))
      );
    IF NOT FOUND OR v_actor.organization_id IS DISTINCT FROM v_clean_org_id THEN
        RAISE EXCEPTION 'Acceso denegado: usuario no autorizado para procesar cola de carpetas en esta organización.';
    END IF;

    FOR v_rec IN
        SELECT q.*
        FROM public.drive_folder_deletion_queue q
        WHERE q.organization_id = v_clean_org_id
          AND (
              q.status IN ('PENDING', 'FAILED', 'IN_PROGRESS')
              OR (v_mode = 'ADMIN_CONFIRMED' AND q.status = 'MANUAL_REVIEW'
                  AND p_drive_folder_ids IS NOT NULL AND q.drive_folder_id = ANY(p_drive_folder_ids))
          )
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
            WHERE q.id = v_rec.id AND q.organization_id = v_clean_org_id;

            id := v_rec.id; drive_folder_id := v_rec.drive_folder_id; folder_path := v_rec.folder_path;
            folder_name := v_rec.folder_name; parent_drive_id := v_rec.parent_drive_id; depth := v_rec.depth;
            source_invoice_id := v_rec.source_invoice_id; source_folio := v_rec.source_folio;
            reason := v_rec.reason; retry_count := v_rec.retry_count;
            can_delete := FALSE; manual_review := FALSE;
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
            WHERE q.id = v_rec.id AND q.organization_id = v_clean_org_id;

            id := v_rec.id; drive_folder_id := v_rec.drive_folder_id; folder_path := v_rec.folder_path;
            folder_name := v_rec.folder_name; parent_drive_id := v_rec.parent_drive_id; depth := v_rec.depth;
            source_invoice_id := v_rec.source_invoice_id; source_folio := v_rec.source_folio;
            reason := v_rec.reason; retry_count := v_rec.retry_count;
            can_delete := FALSE; manual_review := FALSE;
            defer_reason := 'Carpeta con referencias activas en Supabase';
            RETURN NEXT;
            CONTINUE;
        END IF;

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
            WHERE q.id = v_rec.id AND q.organization_id = v_clean_org_id;

            id := v_rec.id; drive_folder_id := v_rec.drive_folder_id; folder_path := v_rec.folder_path;
            folder_name := v_rec.folder_name; parent_drive_id := v_rec.parent_drive_id; depth := v_rec.depth;
            source_invoice_id := v_rec.source_invoice_id; source_folio := v_rec.source_folio;
            reason := v_rec.reason; retry_count := v_rec.retry_count;
            can_delete := FALSE; manual_review := FALSE;
            defer_reason := 'Aún hay archivos pendientes por eliminar para esta recepción';
            RETURN NEXT;
            CONTINUE;
        END IF;

        -- Concurrent write lease or recent activity guard
        v_write_check := public.fn_has_active_or_recent_folder_write(
            v_clean_org_id, v_rec.drive_folder_id, v_rec.folder_path, v_rec.source_invoice_id, p_quiet_window_seconds
        );
        IF COALESCE((v_write_check->>'blocked')::boolean, TRUE) THEN
            UPDATE public.drive_folder_deletion_queue q
            SET status = 'MANUAL_REVIEW',
                manual_review_required = TRUE,
                review_reason = COALESCE(v_write_check->>'reason', 'Posible escritura concurrente; pendiente de revisión'),
                last_error = COALESCE(v_write_check->>'reason', 'Posible escritura concurrente; pendiente de revisión'),
                completed_at = NULL,
                updated_at = NOW()
            WHERE q.id = v_rec.id AND q.organization_id = v_clean_org_id;

            id := v_rec.id; drive_folder_id := v_rec.drive_folder_id; folder_path := v_rec.folder_path;
            folder_name := v_rec.folder_name; parent_drive_id := v_rec.parent_drive_id; depth := v_rec.depth;
            source_invoice_id := v_rec.source_invoice_id; source_folio := v_rec.source_folio;
            reason := v_rec.reason; retry_count := v_rec.retry_count;
            can_delete := FALSE; manual_review := TRUE;
            defer_reason := COALESCE(v_write_check->>'reason', 'Posible escritura concurrente; pendiente de revisión');
            RETURN NEXT;
            CONTINUE;
        END IF;

        -- In AUTO mode, only dedicated single-invoice leaf folders with an exclusive DB cache lock can be permanently deleted automatically
        SELECT EXISTS (
            SELECT 1 FROM public.drive_folders_cache fc
            WHERE fc.organization_id = v_clean_org_id
              AND fc.drive_folder_id = v_rec.drive_folder_id
        ) INTO v_has_cache_lock;

        IF v_mode = 'AUTO' AND (
            NOT public.fn_is_dedicated_leaf_folder_path(v_rec.folder_path, v_rec.source_invoice_id)
            OR NOT v_has_cache_lock
        ) THEN
            UPDATE public.drive_folder_deletion_queue q
            SET status = 'MANUAL_REVIEW',
                manual_review_required = TRUE,
                review_reason = CASE
                    WHEN NOT v_has_cache_lock THEN 'Sin bloqueo exclusivo en caché de MATHERRAM; pendiente de revisión manual'
                    ELSE 'Carpeta compartida entre facturas (Año/Mes/Proveedor); no se garantiza exclusividad de escritura y queda pendiente de revisión'
                END,
                last_error = 'Carpeta preservada para revisión administrativa (sin garantía exclusiva contra escrituras concurrentes)',
                completed_at = NULL,
                updated_at = NOW()
            WHERE q.id = v_rec.id AND q.organization_id = v_clean_org_id;

            id := v_rec.id; drive_folder_id := v_rec.drive_folder_id; folder_path := v_rec.folder_path;
            folder_name := v_rec.folder_name; parent_drive_id := v_rec.parent_drive_id; depth := v_rec.depth;
            source_invoice_id := v_rec.source_invoice_id; source_folio := v_rec.source_folio;
            reason := v_rec.reason; retry_count := v_rec.retry_count;
            can_delete := FALSE; manual_review := TRUE;
            defer_reason := CASE
                WHEN NOT v_has_cache_lock THEN 'Sin bloqueo exclusivo en caché de MATHERRAM; pendiente de revisión manual'
                ELSE 'Carpeta compartida (Año/Mes/Proveedor); pendiente de revisión administrativa'
            END;
            RETURN NEXT;
            CONTINUE;
        END IF;

        UPDATE public.drive_folder_deletion_queue q
        SET status = 'IN_PROGRESS',
            updated_at = NOW()
        WHERE q.id = v_rec.id AND q.organization_id = v_clean_org_id;

        id := v_rec.id; drive_folder_id := v_rec.drive_folder_id; folder_path := v_rec.folder_path;
        folder_name := v_rec.folder_name; parent_drive_id := v_rec.parent_drive_id; depth := v_rec.depth;
        source_invoice_id := v_rec.source_invoice_id; source_folio := v_rec.source_folio;
        reason := v_rec.reason; retry_count := v_rec.retry_count;
        can_delete := TRUE; manual_review := FALSE; defer_reason := NULL;
        RETURN NEXT;
    END LOOP;
END;
$$;

DROP FUNCTION IF EXISTS public.fn_reverify_drive_folder_before_delete(TEXT, TEXT, TEXT, UUID);

CREATE OR REPLACE FUNCTION public.fn_reverify_drive_folder_before_delete(
    p_org_id TEXT,
    p_queue_id TEXT,
    p_drive_folder_id TEXT,
    p_actor_uid UUID DEFAULT NULL,
    p_mode TEXT DEFAULT 'AUTO',
    p_quiet_window_seconds INT DEFAULT 120
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_item public.drive_folder_deletion_queue%ROWTYPE;
    v_cache public.drive_folders_cache%ROWTYPE;
    v_clean_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_clean_folder_id TEXT := NULLIF(TRIM(COALESCE(p_drive_folder_id, '')), '');
    v_mode TEXT := CASE WHEN UPPER(TRIM(COALESCE(p_mode, 'AUTO'))) = 'ADMIN_CONFIRMED' THEN 'ADMIN_CONFIRMED' ELSE 'AUTO' END;
    v_has_pending_files BOOLEAN := FALSE;
    v_write_check JSONB;
    v_has_cache_row BOOLEAN := FALSE;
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
          AND (
              (v_mode = 'ADMIN_CONFIRMED' AND role = 'ADMIN')
              OR (v_mode = 'AUTO' AND role IN ('ADMIN', 'SUPERVISOR'))
          );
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

    SELECT * INTO v_cache
    FROM public.drive_folders_cache fc
    WHERE fc.organization_id = v_clean_org_id
      AND fc.drive_folder_id = v_clean_folder_id
    FOR UPDATE;
    v_has_cache_row := FOUND;

    v_write_check := public.fn_has_active_or_recent_folder_write(
        v_clean_org_id, v_clean_folder_id, v_item.folder_path, v_item.source_invoice_id, p_quiet_window_seconds
    );
    IF COALESCE((v_write_check->>'blocked')::boolean, TRUE) THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'MANUAL_REVIEW',
            manual_review_required = TRUE,
            review_reason = COALESCE(v_write_check->>'reason', 'Posible escritura concurrente; pendiente de revisión'),
            last_error = COALESCE(v_write_check->>'reason', 'Posible escritura concurrente; pendiente de revisión'),
            completed_at = NULL,
            updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object(
            'can_delete', FALSE,
            'manual_review', TRUE,
            'reason', COALESCE(v_write_check->>'reason', 'Posible escritura concurrente; pendiente de revisión')
        );
    END IF;

    IF v_mode = 'AUTO' AND (
        NOT public.fn_is_dedicated_leaf_folder_path(v_item.folder_path, v_item.source_invoice_id)
        OR NOT v_has_cache_row
    ) THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'MANUAL_REVIEW',
            manual_review_required = TRUE,
            review_reason = 'No es posible garantizar exclusividad de escritura en borrado automático; pendiente de revisión',
            last_error = 'No se garantiza ausencia de escrituras concurrentes; pendiente de revisión',
            completed_at = NULL,
            updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object(
            'can_delete', FALSE,
            'manual_review', TRUE,
            'reason', 'Carpeta compartida o sin bloqueo exclusivo; pendiente de revisión'
        );
    END IF;

    IF v_has_cache_row THEN
        UPDATE public.drive_folders_cache
        SET deletion_locked_at = NOW(),
            deletion_lock_owner = p_queue_id,
            updated_at = NOW()
        WHERE folder_path = v_cache.folder_path
          AND organization_id = v_clean_org_id;

        UPDATE public.drive_folder_deletion_queue
        SET write_epoch_snapshot = COALESCE(v_cache.write_epoch, 1),
            updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
    END IF;

    RETURN jsonb_build_object(
        'can_delete', TRUE,
        'has_cache_lock', v_has_cache_row,
        'write_epoch', CASE WHEN v_has_cache_row THEN COALESCE(v_cache.write_epoch, 1) ELSE NULL END
    );
END;
$$;

-- Called RIGHT BEFORE Drive DELETE /files/{folderId} after live Drive verification finishes
CREATE OR REPLACE FUNCTION public.fn_confirm_drive_folder_lock_for_delete(
    p_org_id TEXT,
    p_queue_id TEXT,
    p_drive_folder_id TEXT,
    p_expected_write_epoch BIGINT DEFAULT NULL,
    p_actor_uid UUID DEFAULT NULL,
    p_mode TEXT DEFAULT 'AUTO',
    p_quiet_window_seconds INT DEFAULT 120
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_clean_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_clean_folder_id TEXT := NULLIF(TRIM(COALESCE(p_drive_folder_id, '')), '');
    v_mode TEXT := CASE WHEN UPPER(TRIM(COALESCE(p_mode, 'AUTO'))) = 'ADMIN_CONFIRMED' THEN 'ADMIN_CONFIRMED' ELSE 'AUTO' END;
    v_item public.drive_folder_deletion_queue%ROWTYPE;
    v_cache public.drive_folders_cache%ROWTYPE;
    v_write_check JSONB;
    v_epoch_broken BOOLEAN := FALSE;
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_confirm_drive_folder_lock_for_delete solo puede invocarse desde el servidor (service_role).';
    END IF;

    IF v_clean_org_id IS NULL OR v_clean_folder_id IS NULL THEN
        RETURN jsonb_build_object('can_delete', FALSE, 'manual_review', TRUE, 'reason', 'Parámetros incompletos para confirmar bloqueo');
    END IF;

    SELECT * INTO v_item
    FROM public.drive_folder_deletion_queue
    WHERE id = p_queue_id
      AND organization_id = v_clean_org_id
      AND drive_folder_id = v_clean_folder_id
    FOR UPDATE;
    IF NOT FOUND OR v_item.status <> 'IN_PROGRESS' THEN
        RETURN jsonb_build_object('can_delete', FALSE, 'manual_review', TRUE, 'reason', 'El elemento ya no conserva estado IN_PROGRESS exclusivo');
    END IF;

    IF public.fn_is_protected_matherram_folder_path(v_item.folder_path)
       OR public.fn_is_drive_folder_referenced_in_db(v_clean_org_id, v_clean_folder_id, v_item.folder_path) THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'SKIPPED',
            last_error = 'Carpeta protegida o referenciada al confirmar bloqueo previo a DELETE',
            completed_at = NOW(),
            updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object('can_delete', FALSE, 'manual_review', FALSE, 'reason', 'Carpeta referenciada o protegida');
    END IF;

    SELECT * INTO v_cache
    FROM public.drive_folders_cache fc
    WHERE fc.organization_id = v_clean_org_id
      AND fc.drive_folder_id = v_clean_folder_id
    FOR UPDATE;

    IF FOUND THEN
        v_epoch_broken := (v_cache.deletion_lock_owner IS DISTINCT FROM p_queue_id)
            OR (v_cache.deletion_locked_at IS NULL)
            OR (p_expected_write_epoch IS NOT NULL AND v_cache.write_epoch IS DISTINCT FROM p_expected_write_epoch);
    ELSIF v_mode = 'AUTO' THEN
        v_epoch_broken := TRUE;
    END IF;

    v_write_check := public.fn_has_active_or_recent_folder_write(
        v_clean_org_id, v_clean_folder_id, v_item.folder_path, v_item.source_invoice_id, p_quiet_window_seconds
    );

    IF v_epoch_broken OR COALESCE((v_write_check->>'blocked')::boolean, TRUE) THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'MANUAL_REVIEW',
            manual_review_required = TRUE,
            review_reason = COALESCE(
                v_write_check->>'reason',
                'Un proceso concurrente modificó o reutilizó la carpeta antes del borrado físico; conservada para revisión'
            ),
            last_error = 'Escritura concurrente detectada inmediatamente antes de DELETE; carpeta protegida',
            completed_at = NULL,
            updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;

        UPDATE public.drive_folders_cache
        SET deletion_locked_at = NULL,
            deletion_lock_owner = NULL,
            updated_at = NOW()
        WHERE organization_id = v_clean_org_id
          AND deletion_lock_owner = p_queue_id;

        RETURN jsonb_build_object(
            'can_delete', FALSE,
            'manual_review', TRUE,
            'reason', COALESCE(
                v_write_check->>'reason',
                'Escritura concurrente detectada inmediatamente antes de DELETE; carpeta dejada pendiente de revisión'
            )
        );
    END IF;

    RETURN jsonb_build_object('can_delete', TRUE, 'manual_review', FALSE);
END;
$$;

DROP FUNCTION IF EXISTS public.fn_complete_drive_folder_cleanup_item(TEXT, BOOLEAN, TEXT, BOOLEAN, UUID);

CREATE OR REPLACE FUNCTION public.fn_complete_drive_folder_cleanup_item(
    p_queue_id TEXT,
    p_success BOOLEAN,
    p_error TEXT DEFAULT NULL,
    p_skipped BOOLEAN DEFAULT FALSE,
    p_actor_uid UUID DEFAULT NULL,
    p_manual_review BOOLEAN DEFAULT FALSE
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
            manual_review_required = FALSE,
            review_reason = NULL,
            last_error = NULL,
            completed_at = NOW(),
            updated_at = NOW()
        WHERE id = p_queue_id;

        DELETE FROM public.drive_folders_cache
        WHERE organization_id = v_item.organization_id
          AND (drive_folder_id = v_item.drive_folder_id OR folder_path = v_item.folder_path);
    ELSIF p_manual_review THEN
        UPDATE public.drive_folders_cache
        SET deletion_locked_at = NULL,
            deletion_lock_owner = NULL,
            updated_at = NOW()
        WHERE organization_id = v_item.organization_id
          AND deletion_lock_owner = p_queue_id;

        UPDATE public.drive_folder_deletion_queue
        SET status = 'MANUAL_REVIEW',
            manual_review_required = TRUE,
            review_reason = COALESCE(NULLIF(TRIM(COALESCE(p_error, '')), ''), 'No se pudo garantizar exclusividad de escritura; pendiente de revisión'),
            last_error = COALESCE(NULLIF(TRIM(COALESCE(p_error, '')), ''), 'Pendiente de revisión manual por posible concurrencia'),
            completed_at = NULL,
            updated_at = NOW()
        WHERE id = p_queue_id;
    ELSIF p_skipped THEN
        UPDATE public.drive_folders_cache
        SET deletion_locked_at = NULL,
            deletion_lock_owner = NULL,
            updated_at = NOW()
        WHERE organization_id = v_item.organization_id
          AND deletion_lock_owner = p_queue_id;

        UPDATE public.drive_folder_deletion_queue
        SET status = 'SKIPPED',
            last_error = COALESCE(NULLIF(TRIM(COALESCE(p_error, '')), ''), 'Omitida por seguridad (no vacía o protegida)'),
            completed_at = NOW(),
            updated_at = NOW()
        WHERE id = p_queue_id;
    ELSE
        UPDATE public.drive_folders_cache
        SET deletion_locked_at = NULL,
            deletion_lock_owner = NULL,
            updated_at = NOW()
        WHERE organization_id = v_item.organization_id
          AND deletion_lock_owner = p_queue_id;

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

DROP FUNCTION IF EXISTS public.fn_record_drive_folder_cleanup_audit(TEXT, UUID, TEXT, TEXT, TEXT, INT, INT, INT, JSONB);

CREATE OR REPLACE FUNCTION public.fn_record_drive_folder_cleanup_audit(
    p_org_id TEXT,
    p_actor_uid UUID,
    p_action TEXT DEFAULT 'DRIVE_EMPTY_FOLDERS_CLEANUP',
    p_target_id TEXT DEFAULT 'drive_folders',
    p_reason TEXT DEFAULT 'Limpieza automática de carpetas vacías',
    p_deleted_count INT DEFAULT 0,
    p_pending_count INT DEFAULT 0,
    p_skipped_count INT DEFAULT 0,
    p_details JSONB DEFAULT '{}'::jsonb,
    p_manual_review_count INT DEFAULT 0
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
            'folders_manual_review_count', GREATEST(0, COALESCE(p_manual_review_count, 0)),
            'folders_skipped_count', GREATEST(0, COALESCE(p_skipped_count, 0))
        ),
        'Usuario ' || v_actor.display_name || ' (' || v_actor.role || ') ejecutó limpieza de carpetas en Drive: ' ||
            GREATEST(0, COALESCE(p_deleted_count, 0)) || ' eliminada(s), ' ||
            GREATEST(0, COALESCE(p_pending_count, 0)) || ' pendiente(s), ' ||
            GREATEST(0, COALESCE(p_manual_review_count, 0)) || ' pendiente(s) de revisión manual, ' ||
            GREATEST(0, COALESCE(p_skipped_count, 0)) || ' omitida(s). Motivo: ' ||
            LEFT(COALESCE(NULLIF(TRIM(p_reason), ''), 'Limpieza de carpetas vacías'), 180),
        v_clean_org_id,
        NOW()
    );

    RETURN v_audit_id;
END;
$$;

-- Upgrade fn_classify_empty_drive_folders so active write leases or recent writes stay in manual review even in preview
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
    v_write_check JSONB;
    v_verified_candidates JSONB := '[]'::jsonb;
    v_verified_folder_ids TEXT[] := ARRAY[]::TEXT[];
    v_verified_folder_paths TEXT[] := ARRAY[]::TEXT[];
    v_manual_review_paths TEXT[] := ARRAY[]::TEXT[];
    v_protected_count INT := 0;
    v_occupied_count INT := 0;
    v_manual_review_count INT := 0;
    v_scanned_count INT := 0;
    v_item_rec JSONB;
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

        IF public.fn_is_protected_matherram_folder_path(v_folder_path) OR v_depth < 2 THEN
            v_protected_count := v_protected_count + 1;
            CONTINUE;
        END IF;

        v_active_children := COALESCE((v_cand->>'active_child_count')::int, 0);
        v_trashed_children := COALESCE((v_cand->>'trashed_child_count')::int, 0);
        IF v_active_children > 0 OR v_trashed_children > 0 THEN
            v_occupied_count := v_occupied_count + 1;
            CONTINUE;
        END IF;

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

        -- Never mark a folder with an active write lease or recent write activity as safe to delete
        v_write_check := public.fn_has_active_or_recent_folder_write(
            v_actor.organization_id, v_folder_id, v_folder_path, NULL, 120
        );
        IF COALESCE((v_write_check->>'blocked')::boolean, FALSE) THEN
            v_manual_review_count := v_manual_review_count + 1;
            IF COALESCE(array_length(v_manual_review_paths, 1), 0) < 50 THEN
                v_manual_review_paths := array_append(v_manual_review_paths, v_folder_path || ' (escritura concurrente o reciente)');
            END IF;
            CONTINUE;
        END IF;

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

    -- Include any folders queued in MANUAL_REVIEW from automatic cleanup if NOT already covered above
    FOR v_item_rec IN
        SELECT jsonb_build_object(
            'drive_folder_id', fq.drive_folder_id,
            'folder_path', fq.folder_path,
            'review_reason', COALESCE(fq.review_reason, fq.last_error, 'Pendiente de revisión manual')
        )
        FROM public.drive_folder_deletion_queue fq
        WHERE fq.organization_id = v_actor.organization_id
          AND fq.status = 'MANUAL_REVIEW'
          AND NOT (fq.drive_folder_id = ANY(COALESCE(v_verified_folder_ids, ARRAY[]::TEXT[])))
    LOOP
        IF NOT (
            (v_item_rec->>'folder_path') = ANY(COALESCE(v_manual_review_paths, ARRAY[]::TEXT[]))
        ) THEN
            v_manual_review_count := v_manual_review_count + 1;
            IF COALESCE(array_length(v_manual_review_paths, 1), 0) < 50 THEN
                v_manual_review_paths := array_append(
                    v_manual_review_paths,
                    (v_item_rec->>'folder_path') || ' [' || (v_item_rec->>'review_reason') || ']'
                );
            END IF;
        END IF;
    END LOOP;

    IF NOT p_dry_run AND p_confirm_delete AND COALESCE(array_length(v_verified_folder_ids, 1), 0) > 0 THEN
        -- Reactivate any MANUAL_REVIEW queue rows for the admin-confirmed empty folders
        UPDATE public.drive_folder_deletion_queue fq
        SET status = 'PENDING',
            manual_review_required = FALSE,
            review_reason = NULL,
            last_error = NULL,
            reason = v_clean_reason,
            requested_by_uid = v_actor.id,
            requested_by_name = v_actor.display_name,
            next_retry_at = NOW(),
            updated_at = NOW()
        WHERE fq.organization_id = v_actor.organization_id
          AND fq.drive_folder_id = ANY(v_verified_folder_ids)
          AND fq.status = 'MANUAL_REVIEW';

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
-- 6. LOCK DOWN NEW & UPGRADED CONCURRENCY RPCs TO service_role ONLY
-- ============================================================================

REVOKE ALL ON FUNCTION public.fn_has_active_or_recent_folder_write(TEXT, TEXT, TEXT, TEXT, INT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_has_active_or_recent_folder_write(TEXT, TEXT, TEXT, TEXT, INT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_acquire_drive_folder_write_lease(TEXT, TEXT[], TEXT, UUID, TEXT, INT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_acquire_drive_folder_write_lease(TEXT, TEXT[], TEXT, UUID, TEXT, INT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_bind_drive_folder_write_lease_ids(TEXT, TEXT, JSONB) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_bind_drive_folder_write_lease_ids(TEXT, TEXT, JSONB) TO service_role;

REVOKE ALL ON FUNCTION public.fn_release_drive_folder_write_lease(TEXT, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_release_drive_folder_write_lease(TEXT, TEXT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_claim_drive_folder_cleanup_batch(TEXT, TEXT[], INT, BOOLEAN, UUID, TEXT, INT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_claim_drive_folder_cleanup_batch(TEXT, TEXT[], INT, BOOLEAN, UUID, TEXT, INT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_reverify_drive_folder_before_delete(TEXT, TEXT, TEXT, UUID, TEXT, INT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_reverify_drive_folder_before_delete(TEXT, TEXT, TEXT, UUID, TEXT, INT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_confirm_drive_folder_lock_for_delete(TEXT, TEXT, TEXT, BIGINT, UUID, TEXT, INT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_confirm_drive_folder_lock_for_delete(TEXT, TEXT, TEXT, BIGINT, UUID, TEXT, INT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_complete_drive_folder_cleanup_item(TEXT, BOOLEAN, TEXT, BOOLEAN, UUID, BOOLEAN) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_complete_drive_folder_cleanup_item(TEXT, BOOLEAN, TEXT, BOOLEAN, UUID, BOOLEAN) TO service_role;

REVOKE ALL ON FUNCTION public.fn_record_drive_folder_cleanup_audit(TEXT, UUID, TEXT, TEXT, TEXT, INT, INT, INT, JSONB, INT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_record_drive_folder_cleanup_audit(TEXT, UUID, TEXT, TEXT, TEXT, INT, INT, INT, JSONB, INT) TO service_role;

NOTIFY pgrst, 'reload schema';
