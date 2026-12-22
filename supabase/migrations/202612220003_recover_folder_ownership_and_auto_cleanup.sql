-- MATHERRAM Migration 0012 (202612220003):
-- 1. Historical folder ownership recovery (fn_recover_drive_folder_ownership) using trustworthy
--    organization-scoped records in drive_folders_cache, drive_folder_deletion_queue, drive_deletion_queue,
--    drive_files, invoices, and audit_logs so legacy folders proven to belong to MATHERRAM get
--    registered cleanly and tagged with appProperties on Drive.
-- 2. Friendly display name helper (strips internal _inv_... suffixes) & plain Spanish review reasons.
-- 3. Automatic cleanup of verified empty dedicated invoice/reception leaf folders immediately after
--    physical file deletion without blocking on the deleted invoice's own upload timestamp, while
--    preserving all concurrency guards (active write leases, write_epoch fencing, shared/foreign-org,
--    DB references, 2-pass Drive empty+version verification) and routing shared occupied parents cleanly
--    to SKIPPED instead of false MANUAL_REVIEW.
-- Forward-only migration. Preserves all previous migrations and leaves public.products catalog untouched.

-- ============================================================================
-- 1. FRIENDLY FOLDER NAME & HISTORICAL ID EXTRACTION HELPERS
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_extract_matherram_invoice_id_from_text(p_text TEXT)
RETURNS TEXT
LANGUAGE SQL
IMMUTABLE
AS $$
    SELECT (regexp_match(COALESCE(p_text, ''), '(inv_[0-9a-zA-Z-]{6,64})'))[1];
$$;

CREATE OR REPLACE FUNCTION public.fn_format_friendly_matherram_folder_name(
    p_folder_name TEXT,
    p_folder_path TEXT DEFAULT NULL
)
RETURNS TEXT
LANGUAGE plpgsql
IMMUTABLE
AS $$
DECLARE
    v_path TEXT := NULLIF(TRIM(BOTH '/' FROM TRIM(COALESCE(p_folder_path, ''))), '');
    v_parts TEXT[];
    v_raw TEXT := NULLIF(TRIM(COALESCE(p_folder_name, '')), '');
    v_cleaned TEXT;
BEGIN
    IF v_raw IS NULL AND v_path IS NOT NULL THEN
        v_parts := string_to_array(v_path, '/');
        IF v_parts IS NOT NULL AND array_length(v_parts, 1) >= 1 THEN
            v_raw := TRIM(COALESCE(v_parts[array_length(v_parts, 1)], ''));
        END IF;
    END IF;

    IF v_raw IS NULL OR v_raw = '' THEN
        RETURN 'Carpeta sin nombre';
    END IF;

    v_cleaned := regexp_replace(v_raw, '_(inv|tsk|rec)_[0-9a-zA-Z-]+$', '', 'i');
    v_cleaned := TRIM(BOTH ' _-' FROM COALESCE(v_cleaned, ''));
    IF v_cleaned = '' THEN
        v_cleaned := v_raw;
    END IF;
    RETURN v_cleaned;
END;
$$;

-- ============================================================================
-- 2. HISTORICAL OWNERSHIP RECOVERY FOR LEGACY MATHERRAM FOLDERS
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_recover_drive_folder_ownership(
    p_org_id TEXT,
    p_candidates JSONB DEFAULT '[]'::jsonb,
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
    v_cand JSONB;
    v_folder_id TEXT;
    v_folder_path TEXT;
    v_folder_name TEXT;
    v_friendly_name TEXT;
    v_parent_id TEXT;
    v_depth INT;
    v_is_shared BOOLEAN;
    v_app_tag TEXT;
    v_app_org_id TEXT;
    v_tree_verified BOOLEAN;
    v_inferred_invoice_id TEXT;
    v_foreign_cache BOOLEAN;
    v_foreign_file BOOLEAN;
    v_foreign_queue BOOLEAN;
    v_foreign_invoice BOOLEAN;
    v_recovery_source TEXT;
    v_needs_patch BOOLEAN;
    v_recovered_ids TEXT[] := ARRAY[]::TEXT[];
    v_recovered_items JSONB := '[]'::jsonb;
    v_unverified_items JSONB := '[]'::jsonb;
    v_newly_linked_count INT := 0;
BEGIN
    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_recover_drive_folder_ownership solo puede invocarse desde el servidor (service_role).';
    END IF;

    IF v_clean_org_id IS NULL THEN
        RAISE EXCEPTION 'Se requiere p_org_id para recuperar pertenencia de carpetas.';
    END IF;

    IF p_actor_uid IS NOT NULL THEN
        SELECT * INTO v_actor
        FROM public.users
        WHERE id = p_actor_uid
          AND active = TRUE
          AND status = 'ACTIVE'
          AND role IN ('ADMIN', 'SUPERVISOR');
        IF NOT FOUND OR v_actor.organization_id IS DISTINCT FROM v_clean_org_id THEN
            RAISE EXCEPTION 'Acceso denegado: usuario no autorizado para verificar carpetas de esta organización.';
        END IF;
    END IF;

    FOR v_cand IN
        SELECT c
        FROM jsonb_array_elements(COALESCE(p_candidates, '[]'::jsonb)) AS c
        ORDER BY COALESCE((c->>'depth')::int, 0) DESC, LENGTH(COALESCE(c->>'folder_path', '')) DESC
    LOOP
        v_folder_id := NULLIF(TRIM(COALESCE(v_cand->>'drive_folder_id', '')), '');
        v_folder_path := NULLIF(TRIM(BOTH '/' FROM TRIM(COALESCE(v_cand->>'folder_path', ''))), '');
        v_folder_name := COALESCE(NULLIF(TRIM(COALESCE(v_cand->>'folder_name', v_cand->>'name', '')), ''), '');
        v_parent_id := NULLIF(TRIM(COALESCE(v_cand->>'parent_drive_id', '')), '');
        v_depth := COALESCE((v_cand->>'depth')::int, GREATEST(0, COALESCE(array_length(string_to_array(COALESCE(v_folder_path, ''), '/'), 1), 1) - 1));

        IF v_folder_id IS NULL OR v_folder_path IS NULL THEN
            CONTINUE;
        END IF;

        IF public.fn_is_protected_matherram_folder_path(v_folder_path) OR v_depth < 2 THEN
            CONTINUE;
        END IF;

        v_friendly_name := public.fn_format_friendly_matherram_folder_name(v_folder_name, v_folder_path);
        IF v_folder_name = '' THEN
            v_folder_name := v_friendly_name;
        END IF;

        v_is_shared := COALESCE((v_cand->>'shared')::boolean, FALSE)
            OR NOT COALESCE((v_cand->>'owned_by_me')::boolean, TRUE);
        IF v_is_shared THEN
            v_unverified_items := v_unverified_items || jsonb_build_array(
                jsonb_build_object(
                    'drive_folder_id', v_folder_id,
                    'folder_path', v_folder_path,
                    'folder_name', v_friendly_name,
                    'reason', 'Carpeta compartida o sin propiedad exclusiva'
                )
            );
            CONTINUE;
        END IF;

        v_app_tag := NULLIF(TRIM(COALESCE(v_cand->'app_properties'->>'app', '')), '');
        v_app_org_id := NULLIF(TRIM(COALESCE(v_cand->'app_properties'->>'organization_id', '')), '');
        v_tree_verified := COALESCE((v_cand->>'matherram_folder_verified')::boolean, FALSE)
            OR v_folder_path LIKE 'MATHERRAM/Facturas/%'
            OR v_folder_path LIKE 'MATHERRAM/Evidencias/%'
            OR v_folder_path LIKE 'MATHERRAM/Tareas/%';

        v_inferred_invoice_id := COALESCE(
            NULLIF(TRIM(COALESCE(v_cand->>'source_invoice_id', '')), ''),
            public.fn_extract_matherram_invoice_id_from_text(v_folder_path)
        );

        -- Reject immediately if explicit Drive metadata or DB references belong to another org/app
        IF (v_app_tag IS NOT NULL AND v_app_tag <> 'MATHERRAM')
           OR (v_app_org_id IS NOT NULL AND v_app_org_id IS DISTINCT FROM v_clean_org_id) THEN
            v_unverified_items := v_unverified_items || jsonb_build_array(
                jsonb_build_object(
                    'drive_folder_id', v_folder_id,
                    'folder_path', v_folder_path,
                    'folder_name', v_friendly_name,
                    'reason', 'Pertenece a otra organización'
                )
            );
            CONTINUE;
        END IF;

        SELECT EXISTS (
            SELECT 1 FROM public.drive_folders_cache fc
            WHERE (fc.drive_folder_id = v_folder_id OR fc.folder_path = v_folder_path)
              AND fc.organization_id IS DISTINCT FROM v_clean_org_id
        ) INTO v_foreign_cache;

        SELECT EXISTS (
            SELECT 1 FROM public.drive_files df
            WHERE (df.drive_folder_id = v_folder_id OR df.folder_path = v_folder_path)
              AND df.organization_id IS DISTINCT FROM v_clean_org_id
        ) INTO v_foreign_file;

        SELECT EXISTS (
            SELECT 1 FROM public.drive_folder_deletion_queue fq
            WHERE fq.drive_folder_id = v_folder_id
              AND fq.organization_id IS DISTINCT FROM v_clean_org_id
        ) INTO v_foreign_queue;

        SELECT (
            v_inferred_invoice_id IS NOT NULL AND EXISTS (
                SELECT 1 FROM public.invoices i
                WHERE i.id = v_inferred_invoice_id
                  AND i.organization_id IS DISTINCT FROM v_clean_org_id
            )
        ) INTO v_foreign_invoice;

        IF v_foreign_cache OR v_foreign_file OR v_foreign_queue OR v_foreign_invoice THEN
            v_unverified_items := v_unverified_items || jsonb_build_array(
                jsonb_build_object(
                    'drive_folder_id', v_folder_id,
                    'folder_path', v_folder_path,
                    'folder_name', v_friendly_name,
                    'reason', 'Pertenece a otra organización'
                )
            );
            CONTINUE;
        END IF;

        v_recovery_source := NULL;

        IF v_app_tag = 'MATHERRAM' AND v_app_org_id = v_clean_org_id THEN
            v_recovery_source := 'drive_app_properties';
        ELSIF v_tree_verified AND EXISTS (
            SELECT 1 FROM public.drive_folders_cache fc
            WHERE fc.organization_id = v_clean_org_id
              AND (fc.drive_folder_id = v_folder_id OR fc.folder_path = v_folder_path)
        ) THEN
            v_recovery_source := 'drive_folders_cache';
        ELSIF v_tree_verified AND EXISTS (
            SELECT 1 FROM public.drive_files df
            WHERE df.organization_id = v_clean_org_id
              AND (df.drive_folder_id = v_folder_id OR df.folder_path = v_folder_path)
        ) THEN
            v_recovery_source := 'drive_files';
        ELSIF v_tree_verified AND EXISTS (
            SELECT 1
            FROM public.drive_folder_deletion_queue fq
            LEFT JOIN public.users u ON u.id = fq.requested_by_uid
            WHERE fq.organization_id = v_clean_org_id
              AND fq.drive_folder_id = v_folder_id
              AND (
                  NULLIF(TRIM(COALESCE(fq.source_invoice_id, '')), '') IS NOT NULL
                  OR u.organization_id = v_clean_org_id
              )
        ) THEN
            v_recovery_source := 'drive_folder_deletion_queue';
        ELSIF v_tree_verified AND v_inferred_invoice_id IS NOT NULL AND (
            EXISTS (
                SELECT 1 FROM public.invoices i
                WHERE i.id = v_inferred_invoice_id
                  AND i.organization_id = v_clean_org_id
            )
            OR EXISTS (
                SELECT 1 FROM public.drive_deletion_queue dq
                WHERE dq.organization_id = v_clean_org_id
                  AND dq.source_invoice_id = v_inferred_invoice_id
            )
            OR EXISTS (
                SELECT 1 FROM public.drive_folder_deletion_queue fq
                WHERE fq.organization_id = v_clean_org_id
                  AND fq.source_invoice_id = v_inferred_invoice_id
            )
            OR EXISTS (
                SELECT 1 FROM public.audit_logs al
                WHERE al.organization_id = v_clean_org_id
                  AND (
                      al.target_id = v_inferred_invoice_id
                      OR al.target_id = v_folder_id
                      OR al.metadata::text LIKE ('%' || v_inferred_invoice_id || '%')
                      OR al.metadata::text LIKE ('%' || v_folder_id || '%')
                  )
            )
        ) THEN
            v_recovery_source := 'historical_invoice_reference';
        ELSIF v_tree_verified AND EXISTS (
            SELECT 1 FROM public.audit_logs al
            WHERE al.organization_id = v_clean_org_id
              AND (
                  al.target_id = v_folder_id
                  OR al.metadata::text LIKE ('%' || v_folder_id || '%')
              )
        ) THEN
            v_recovery_source := 'audit_logs';
        END IF;

        IF v_recovery_source IS NULL THEN
            v_unverified_items := v_unverified_items || jsonb_build_array(
                jsonb_build_object(
                    'drive_folder_id', v_folder_id,
                    'folder_path', v_folder_path,
                    'folder_name', v_friendly_name,
                    'reason', 'No se pudo comprobar que esta carpeta pertenece a MATHERRAM'
                )
            );
            CONTINUE;
        END IF;

        -- Proven MATHERRAM ownership: upsert into drive_folders_cache (preserving older last_write_at
        -- for historical items so legacy folders aren't falsely stalled in write cooldown)
        INSERT INTO public.drive_folders_cache (
            folder_path, drive_folder_id, parent_drive_id, folder_name,
            organization_id, created_at, updated_at, last_write_at
        ) VALUES (
            v_folder_path,
            v_folder_id,
            v_parent_id,
            v_folder_name,
            v_clean_org_id,
            NOW(),
            NOW(),
            NOW() - INTERVAL '1 hour'
        )
        ON CONFLICT (folder_path) DO UPDATE
        SET drive_folder_id = EXCLUDED.drive_folder_id,
            parent_drive_id = COALESCE(EXCLUDED.parent_drive_id, public.drive_folders_cache.parent_drive_id),
            folder_name = COALESCE(NULLIF(EXCLUDED.folder_name, ''), public.drive_folders_cache.folder_name),
            updated_at = NOW()
        WHERE public.drive_folders_cache.organization_id = v_clean_org_id;

        v_needs_patch := NOT (v_app_tag = 'MATHERRAM' AND v_app_org_id = v_clean_org_id);
        IF v_recovery_source NOT IN ('drive_app_properties', 'drive_folders_cache') OR v_needs_patch THEN
            v_newly_linked_count := v_newly_linked_count + 1;
        END IF;

        v_recovered_ids := array_append(v_recovered_ids, v_folder_id);
        v_recovered_items := v_recovered_items || jsonb_build_array(
            jsonb_build_object(
                'drive_folder_id', v_folder_id,
                'folder_path', v_folder_path,
                'folder_name', v_friendly_name,
                'recovery_source', v_recovery_source,
                'needs_drive_patch', v_needs_patch
            )
        );
    END LOOP;

    IF v_newly_linked_count > 0 AND p_actor_uid IS NOT NULL AND v_actor.id IS NOT NULL THEN
        INSERT INTO public.audit_logs (
            id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
            reason, metadata, summary, organization_id, created_at
        ) VALUES (
            'aud_' || replace(gen_random_uuid()::text, '-', ''),
            'DRIVE_FOLDER_OWNERSHIP_RECOVERED',
            v_actor.id,
            v_actor.display_name,
            v_actor.role,
            'drive_folders_cache',
            'drive_folders',
            'Recuperación de vinculación de carpetas antiguas de MATHERRAM con registros confiables',
            jsonb_build_object(
                'recovered_count', COALESCE(array_length(v_recovered_ids, 1), 0),
                'newly_linked_count', v_newly_linked_count,
                'recovered_items', v_recovered_items
            ),
            'Se recuperó la vinculación de ' || COALESCE(array_length(v_recovered_ids, 1), 0) ||
                ' carpeta(s) de MATHERRAM mediante historial confiable.',
            v_clean_org_id,
            NOW()
        );
    END IF;

    RETURN jsonb_build_object(
        'recovered_count', COALESCE(array_length(v_recovered_ids, 1), 0),
        'newly_linked_count', v_newly_linked_count,
        'recovered_folder_ids', to_jsonb(COALESCE(v_recovered_ids, ARRAY[]::TEXT[])),
        'recovered_items', v_recovered_items,
        'unverified_items', v_unverified_items
    );
END;
$$;

-- ============================================================================
-- 3. SELF-CLEANUP COOLDOWN REFINEMENT & ACCURATE SHARED-PARENT CLASSIFICATION
-- ============================================================================

DROP FUNCTION IF EXISTS public.fn_has_active_or_recent_folder_write(TEXT, TEXT, TEXT, TEXT, INT);

CREATE OR REPLACE FUNCTION public.fn_has_active_or_recent_folder_write(
    p_org_id TEXT,
    p_drive_folder_id TEXT,
    p_folder_path TEXT,
    p_source_invoice_id TEXT DEFAULT NULL,
    p_quiet_window_seconds INT DEFAULT 120,
    p_self_cleanup_invoice_id TEXT DEFAULT NULL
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
    v_self_invoice_id TEXT := NULLIF(TRIM(COALESCE(p_self_cleanup_invoice_id, '')), '');
    v_quiet_sec INT := LEAST(GREATEST(COALESCE(p_quiet_window_seconds, 120), 10), 3600);
    v_is_self_leaf_cleanup BOOLEAN := FALSE;
    v_has_active_lease BOOLEAN := FALSE;
    v_has_recent_write BOOLEAN := FALSE;
    v_has_foreign_recent_lease BOOLEAN := FALSE;
BEGIN
    IF v_org_id IS NULL THEN
        RETURN jsonb_build_object(
            'blocked', TRUE,
            'has_active_lease', FALSE,
            'has_recent_write', FALSE,
            'is_self_leaf_cleanup', FALSE,
            'reason', 'Falta identificar la organización para validar la carpeta.'
        );
    END IF;

    -- 1. Any active unexpired upload write lease ALWAYS blocks deletion (including same invoice)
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
        RETURN jsonb_build_object(
            'blocked', TRUE,
            'has_active_lease', TRUE,
            'has_recent_write', TRUE,
            'is_self_leaf_cleanup', FALSE,
            'reason', 'Hay una subida en curso en esta carpeta.'
        );
    END IF;

    -- Self-cleanup for the deleted invoice's own dedicated leaf folder should not be blocked
    -- just because the deleted invoice uploaded files within the last 2 minutes; pre-delete
    -- Drive metadata/version checks + atomic write_epoch lock still catch any live concurrent race.
    v_is_self_leaf_cleanup := (
        v_self_invoice_id IS NOT NULL
        AND v_invoice_id IS NOT DISTINCT FROM v_self_invoice_id
        AND v_path IS NOT NULL
        AND public.fn_is_dedicated_leaf_folder_path(v_path, v_invoice_id)
    );

    IF v_is_self_leaf_cleanup THEN
        SELECT EXISTS (
            SELECT 1
            FROM public.drive_folder_write_leases wl
            WHERE wl.organization_id = v_org_id
              AND wl.released_at IS NOT NULL
              AND wl.released_at > NOW() - make_interval(secs => v_quiet_sec)
              AND (wl.invoice_id IS NULL OR wl.invoice_id IS DISTINCT FROM v_self_invoice_id)
              AND (
                  (v_folder_id IS NOT NULL AND wl.drive_folder_id = v_folder_id)
                  OR (v_path IS NOT NULL AND (wl.folder_path = v_path OR wl.folder_path LIKE (v_path || '/%')))
              )
        ) INTO v_has_foreign_recent_lease;

        IF v_has_foreign_recent_lease THEN
            RETURN jsonb_build_object(
                'blocked', TRUE,
                'has_active_lease', FALSE,
                'has_recent_write', TRUE,
                'is_self_leaf_cleanup', TRUE,
                'reason', 'Otro movimiento reciente usó esta carpeta; conservada para revisión.'
            );
        END IF;

        RETURN jsonb_build_object(
            'blocked', FALSE,
            'has_active_lease', FALSE,
            'has_recent_write', FALSE,
            'is_self_leaf_cleanup', TRUE,
            'reason', NULL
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
        RETURN jsonb_build_object(
            'blocked', TRUE,
            'has_active_lease', FALSE,
            'has_recent_write', TRUE,
            'is_self_leaf_cleanup', FALSE,
            'reason', 'Tuvo cambios recientes; conservada para revisión.'
        );
    END IF;

    RETURN jsonb_build_object(
        'blocked', FALSE,
        'has_active_lease', FALSE,
        'has_recent_write', FALSE,
        'is_self_leaf_cleanup', FALSE,
        'reason', NULL
    );
END;
$$;

DROP FUNCTION IF EXISTS public.fn_claim_drive_folder_cleanup_batch(TEXT, TEXT[], INT, BOOLEAN, UUID, TEXT, INT);

CREATE OR REPLACE FUNCTION public.fn_claim_drive_folder_cleanup_batch(
    p_org_id TEXT,
    p_drive_folder_ids TEXT[] DEFAULT NULL,
    p_limit INT DEFAULT 100,
    p_force BOOLEAN DEFAULT FALSE,
    p_actor_uid UUID DEFAULT NULL,
    p_mode TEXT DEFAULT 'AUTO',
    p_quiet_window_seconds INT DEFAULT 120,
    p_self_cleanup_invoice_id TEXT DEFAULT NULL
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
    v_is_dedicated_leaf BOOLEAN;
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
                last_error = 'Carpeta principal de MATHERRAM protegida',
                completed_at = NOW(),
                updated_at = NOW()
            WHERE q.id = v_rec.id AND q.organization_id = v_clean_org_id;

            id := v_rec.id; drive_folder_id := v_rec.drive_folder_id; folder_path := v_rec.folder_path;
            folder_name := v_rec.folder_name; parent_drive_id := v_rec.parent_drive_id; depth := v_rec.depth;
            source_invoice_id := v_rec.source_invoice_id; source_folio := v_rec.source_folio;
            reason := v_rec.reason; retry_count := v_rec.retry_count;
            can_delete := FALSE; manual_review := FALSE;
            defer_reason := 'Carpeta principal de MATHERRAM protegida';
            RETURN NEXT;
            CONTINUE;
        END IF;

        v_db_referenced := public.fn_is_drive_folder_referenced_in_db(v_clean_org_id, v_rec.drive_folder_id, v_rec.folder_path);
        IF v_db_referenced THEN
            UPDATE public.drive_folder_deletion_queue q
            SET status = 'SKIPPED',
                last_error = 'Conservada porque aún tiene documentos o facturas vinculadas',
                completed_at = NOW(),
                updated_at = NOW()
            WHERE q.id = v_rec.id AND q.organization_id = v_clean_org_id;

            id := v_rec.id; drive_folder_id := v_rec.drive_folder_id; folder_path := v_rec.folder_path;
            folder_name := v_rec.folder_name; parent_drive_id := v_rec.parent_drive_id; depth := v_rec.depth;
            source_invoice_id := v_rec.source_invoice_id; source_folio := v_rec.source_folio;
            reason := v_rec.reason; retry_count := v_rec.retry_count;
            can_delete := FALSE; manual_review := FALSE;
            defer_reason := 'Conservada porque aún tiene documentos o facturas vinculadas';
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
                last_error = 'En espera de confirmar que los archivos se eliminaron de Drive',
                next_retry_at = NOW() + INTERVAL '15 seconds',
                updated_at = NOW()
            WHERE q.id = v_rec.id AND q.organization_id = v_clean_org_id;

            id := v_rec.id; drive_folder_id := v_rec.drive_folder_id; folder_path := v_rec.folder_path;
            folder_name := v_rec.folder_name; parent_drive_id := v_rec.parent_drive_id; depth := v_rec.depth;
            source_invoice_id := v_rec.source_invoice_id; source_folio := v_rec.source_folio;
            reason := v_rec.reason; retry_count := v_rec.retry_count;
            can_delete := FALSE; manual_review := FALSE;
            defer_reason := 'Aún hay archivos pendientes de eliminar para esta recepción';
            RETURN NEXT;
            CONTINUE;
        END IF;

        v_write_check := public.fn_has_active_or_recent_folder_write(
            v_clean_org_id,
            v_rec.drive_folder_id,
            v_rec.folder_path,
            v_rec.source_invoice_id,
            p_quiet_window_seconds,
            p_self_cleanup_invoice_id
        );
        IF COALESCE((v_write_check->>'blocked')::boolean, TRUE) THEN
            UPDATE public.drive_folder_deletion_queue q
            SET status = 'MANUAL_REVIEW',
                manual_review_required = TRUE,
                review_reason = COALESCE(v_write_check->>'reason', 'Tuvo actividad reciente; conservada para revisión'),
                last_error = COALESCE(v_write_check->>'reason', 'Tuvo actividad reciente; conservada para revisión'),
                completed_at = NULL,
                updated_at = NOW()
            WHERE q.id = v_rec.id AND q.organization_id = v_clean_org_id;

            id := v_rec.id; drive_folder_id := v_rec.drive_folder_id; folder_path := v_rec.folder_path;
            folder_name := v_rec.folder_name; parent_drive_id := v_rec.parent_drive_id; depth := v_rec.depth;
            source_invoice_id := v_rec.source_invoice_id; source_folio := v_rec.source_folio;
            reason := v_rec.reason; retry_count := v_rec.retry_count;
            can_delete := FALSE; manual_review := TRUE;
            defer_reason := COALESCE(v_write_check->>'reason', 'Tuvo actividad reciente; conservada para revisión');
            RETURN NEXT;
            CONTINUE;
        END IF;

        SELECT EXISTS (
            SELECT 1 FROM public.drive_folders_cache fc
            WHERE fc.organization_id = v_clean_org_id
              AND fc.drive_folder_id = v_rec.drive_folder_id
        ) INTO v_has_cache_lock;

        v_is_dedicated_leaf := public.fn_is_dedicated_leaf_folder_path(v_rec.folder_path, v_rec.source_invoice_id);

        -- For shared ancestors (Year/Month/Supplier) in AUTO mode, allow drive-proxy to inspect
        -- whether they still contain sibling items (so occupied parents become SKIPPED cleanly
        -- instead of false MANUAL_REVIEW) while fn_reverify/fn_confirm still forbid AUTO deletion.
        IF v_mode = 'AUTO' AND v_is_dedicated_leaf AND NOT v_has_cache_lock THEN
            UPDATE public.drive_folder_deletion_queue q
            SET status = 'MANUAL_REVIEW',
                manual_review_required = TRUE,
                review_reason = 'No se pudo comprobar que esta carpeta pertenece a MATHERRAM',
                last_error = 'No se pudo comprobar la pertenencia de la carpeta',
                completed_at = NULL,
                updated_at = NOW()
            WHERE q.id = v_rec.id AND q.organization_id = v_clean_org_id;

            id := v_rec.id; drive_folder_id := v_rec.drive_folder_id; folder_path := v_rec.folder_path;
            folder_name := v_rec.folder_name; parent_drive_id := v_rec.parent_drive_id; depth := v_rec.depth;
            source_invoice_id := v_rec.source_invoice_id; source_folio := v_rec.source_folio;
            reason := v_rec.reason; retry_count := v_rec.retry_count;
            can_delete := FALSE; manual_review := TRUE;
            defer_reason := 'No se pudo comprobar que esta carpeta pertenece a MATHERRAM';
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
        can_delete := TRUE; manual_review := FALSE;
        defer_reason := CASE WHEN v_mode = 'AUTO' AND NOT v_is_dedicated_leaf THEN 'INSPECT_SHARED_ANCESTOR' ELSE NULL END;
        RETURN NEXT;
    END LOOP;
END;
$$;

DROP FUNCTION IF EXISTS public.fn_reverify_drive_folder_before_delete(TEXT, TEXT, TEXT, UUID, TEXT, INT);

CREATE OR REPLACE FUNCTION public.fn_reverify_drive_folder_before_delete(
    p_org_id TEXT,
    p_queue_id TEXT,
    p_drive_folder_id TEXT,
    p_actor_uid UUID DEFAULT NULL,
    p_mode TEXT DEFAULT 'AUTO',
    p_quiet_window_seconds INT DEFAULT 120,
    p_self_cleanup_invoice_id TEXT DEFAULT NULL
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
    v_is_dedicated_leaf BOOLEAN := FALSE;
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
        RETURN jsonb_build_object('can_delete', FALSE, 'reason', 'Carpeta no encontrada en la cola');
    END IF;

    IF public.fn_is_protected_matherram_folder_path(v_item.folder_path) OR v_item.depth < 2 THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'SKIPPED',
            last_error = 'Carpeta principal de MATHERRAM protegida',
            completed_at = NOW(),
            updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object('can_delete', FALSE, 'reason', 'Carpeta principal protegida');
    END IF;

    IF public.fn_is_drive_folder_referenced_in_db(v_clean_org_id, v_clean_folder_id, v_item.folder_path) THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'SKIPPED',
            last_error = 'Conservada porque aún tiene documentos vinculados',
            completed_at = NOW(),
            updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object('can_delete', FALSE, 'reason', 'Conservada porque aún tiene documentos vinculados');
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
            last_error = 'Aún hay archivos pendientes por eliminar para esta factura',
            next_retry_at = NOW() + INTERVAL '15 seconds',
            updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object('can_delete', FALSE, 'defer', TRUE, 'reason', 'Archivos pendientes por eliminar');
    END IF;

    SELECT * INTO v_cache
    FROM public.drive_folders_cache fc
    WHERE fc.organization_id = v_clean_org_id
      AND fc.drive_folder_id = v_clean_folder_id
    FOR UPDATE;
    v_has_cache_row := FOUND;

    v_write_check := public.fn_has_active_or_recent_folder_write(
        v_clean_org_id,
        v_clean_folder_id,
        v_item.folder_path,
        v_item.source_invoice_id,
        p_quiet_window_seconds,
        p_self_cleanup_invoice_id
    );
    IF COALESCE((v_write_check->>'blocked')::boolean, TRUE) THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'MANUAL_REVIEW',
            manual_review_required = TRUE,
            review_reason = COALESCE(v_write_check->>'reason', 'Tuvo cambios recientes; conservada para revisión'),
            last_error = COALESCE(v_write_check->>'reason', 'Tuvo cambios recientes; conservada para revisión'),
            completed_at = NULL,
            updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object(
            'can_delete', FALSE,
            'manual_review', TRUE,
            'reason', COALESCE(v_write_check->>'reason', 'Tuvo cambios recientes; conservada para revisión')
        );
    END IF;

    v_is_dedicated_leaf := public.fn_is_dedicated_leaf_folder_path(v_item.folder_path, v_item.source_invoice_id);

    IF v_mode = 'AUTO' AND (NOT v_is_dedicated_leaf OR NOT v_has_cache_row) THEN
        -- Do NOT mark SKIPPED/MANUAL_REVIEW prematurely if non-dedicated ancestor hasn't been inspected
        -- on Drive yet; return inspect_only so drive-proxy checks whether it has children first.
        IF NOT v_is_dedicated_leaf THEN
            RETURN jsonb_build_object(
                'can_delete', FALSE,
                'inspect_only', TRUE,
                'manual_review', FALSE,
                'has_cache_lock', v_has_cache_row,
                'is_self_leaf_cleanup', FALSE,
                'reason', 'Carpeta compartida entre facturas; se verificará si sigue ocupada en Drive'
            );
        END IF;

        UPDATE public.drive_folder_deletion_queue
        SET status = 'MANUAL_REVIEW',
            manual_review_required = TRUE,
            review_reason = 'No se pudo comprobar que esta carpeta pertenece a MATHERRAM',
            last_error = 'No se pudo comprobar la pertenencia de la carpeta',
            completed_at = NULL,
            updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object(
            'can_delete', FALSE,
            'manual_review', TRUE,
            'reason', 'No se pudo comprobar que esta carpeta pertenece a MATHERRAM'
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
        'is_self_leaf_cleanup', COALESCE((v_write_check->>'is_self_leaf_cleanup')::boolean, FALSE),
        'write_epoch', CASE WHEN v_has_cache_row THEN COALESCE(v_cache.write_epoch, 1) ELSE NULL END
    );
END;
$$;

DROP FUNCTION IF EXISTS public.fn_confirm_drive_folder_lock_for_delete(TEXT, TEXT, TEXT, BIGINT, UUID, TEXT, INT);

CREATE OR REPLACE FUNCTION public.fn_confirm_drive_folder_lock_for_delete(
    p_org_id TEXT,
    p_queue_id TEXT,
    p_drive_folder_id TEXT,
    p_expected_write_epoch BIGINT DEFAULT NULL,
    p_actor_uid UUID DEFAULT NULL,
    p_mode TEXT DEFAULT 'AUTO',
    p_quiet_window_seconds INT DEFAULT 120,
    p_self_cleanup_invoice_id TEXT DEFAULT NULL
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
        RETURN jsonb_build_object('can_delete', FALSE, 'manual_review', TRUE, 'reason', 'Datos incompletos para confirmar el borrado');
    END IF;

    SELECT * INTO v_item
    FROM public.drive_folder_deletion_queue
    WHERE id = p_queue_id
      AND organization_id = v_clean_org_id
      AND drive_folder_id = v_clean_folder_id
    FOR UPDATE;
    IF NOT FOUND OR v_item.status <> 'IN_PROGRESS' THEN
        RETURN jsonb_build_object('can_delete', FALSE, 'manual_review', TRUE, 'reason', 'La carpeta perdió su turno exclusivo de limpieza');
    END IF;

    IF v_mode = 'AUTO' AND NOT public.fn_is_dedicated_leaf_folder_path(v_item.folder_path, v_item.source_invoice_id) THEN
        RETURN jsonb_build_object('can_delete', FALSE, 'manual_review', TRUE, 'reason', 'Carpeta compartida entre facturas; requiere confirmación del administrador');
    END IF;

    IF public.fn_is_protected_matherram_folder_path(v_item.folder_path)
       OR public.fn_is_drive_folder_referenced_in_db(v_clean_org_id, v_clean_folder_id, v_item.folder_path) THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'SKIPPED',
            last_error = 'Carpeta protegida o aún con documentos vinculados',
            completed_at = NOW(),
            updated_at = NOW()
        WHERE id = v_item.id AND organization_id = v_clean_org_id;
        RETURN jsonb_build_object('can_delete', FALSE, 'manual_review', FALSE, 'reason', 'Carpeta protegida o con documentos vinculados');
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
        v_clean_org_id,
        v_clean_folder_id,
        v_item.folder_path,
        v_item.source_invoice_id,
        p_quiet_window_seconds,
        p_self_cleanup_invoice_id
    );

    IF v_epoch_broken OR COALESCE((v_write_check->>'blocked')::boolean, TRUE) THEN
        UPDATE public.drive_folder_deletion_queue
        SET status = 'MANUAL_REVIEW',
            manual_review_required = TRUE,
            review_reason = COALESCE(
                v_write_check->>'reason',
                'Otro usuario modificó la carpeta justo antes de borrarla; se conserva para revisión'
            ),
            last_error = 'Cambio concurrente detectado antes de eliminar',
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
                'Otro usuario modificó la carpeta justo antes de borrarla; se conserva para revisión'
            )
        );
    END IF;

    RETURN jsonb_build_object('can_delete', TRUE, 'manual_review', FALSE);
END;
$$;

-- ============================================================================
-- 4. UPGRADED CLASSIFICATION FOR ADMIN EMPTY-FOLDER PREVIEW (FRIENDLY + RECOVERABLE)
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_classify_empty_drive_folders(
    p_org_id TEXT,
    p_candidates JSONB DEFAULT '[]'::jsonb,
    p_actor_uid UUID DEFAULT NULL,
    p_dry_run BOOLEAN DEFAULT TRUE,
    p_confirm_delete BOOLEAN DEFAULT FALSE,
    p_reason TEXT DEFAULT 'Limpieza administrativa de carpetas vacías de MATHERRAM'
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_clean_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_clean_reason TEXT := COALESCE(NULLIF(TRIM(COALESCE(p_reason, '')), ''), 'Limpieza administrativa de carpetas vacías de MATHERRAM');
    v_cand JSONB;
    v_folder_id TEXT;
    v_folder_path TEXT;
    v_folder_name TEXT;
    v_friendly_name TEXT;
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
    v_manual_review_items JSONB := '[]'::jsonb;
    v_protected_count INT := 0;
    v_occupied_count INT := 0;
    v_manual_review_count INT := 0;
    v_scanned_count INT := 0;
    v_item_rec JSONB;
    v_reason_text TEXT;
    v_manual_seen_ids TEXT[] := ARRAY[]::TEXT[];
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
        v_folder_name := COALESCE(NULLIF(TRIM(COALESCE(v_cand->>'name', v_cand->>'folder_name', '')), ''), '');
        v_parent_id := NULLIF(TRIM(COALESCE(v_cand->>'parent_drive_id', '')), '');
        v_depth := COALESCE((v_cand->>'depth')::int, GREATEST(0, COALESCE(array_length(string_to_array(COALESCE(v_folder_path, ''), '/'), 1), 1) - 1));

        IF v_folder_id IS NULL OR v_folder_path IS NULL THEN
            CONTINUE;
        END IF;
        v_scanned_count := v_scanned_count + 1;
        v_friendly_name := public.fn_format_friendly_matherram_folder_name(v_folder_name, v_folder_path);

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

        v_write_check := public.fn_has_active_or_recent_folder_write(
            v_actor.organization_id, v_folder_id, v_folder_path, NULL, 120, NULL
        );
        IF COALESCE((v_write_check->>'blocked')::boolean, FALSE) THEN
            v_reason_text := COALESCE(v_write_check->>'reason', 'Tuvo cambios recientes; conservada para revisión.');
            v_manual_review_count := v_manual_review_count + 1;
            v_manual_seen_ids := array_append(v_manual_seen_ids, v_folder_id);
            IF COALESCE(array_length(v_manual_review_paths, 1), 0) < 50 THEN
                v_manual_review_paths := array_append(v_manual_review_paths, v_folder_path || ' (' || v_reason_text || ')');
            END IF;
            IF jsonb_array_length(v_manual_review_items) < 50 THEN
                v_manual_review_items := v_manual_review_items || jsonb_build_array(
                    jsonb_build_object(
                        'drive_folder_id', v_folder_id,
                        'folder_path', v_folder_path,
                        'folder_name', v_friendly_name,
                        'reason', v_reason_text
                    )
                );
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
            v_reason_text := CASE
                WHEN v_is_shared THEN 'Carpeta compartida; se conserva para evitar borrar archivos de otros usuarios.'
                ELSE 'No se pudo comprobar que esta carpeta pertenece a MATHERRAM.'
            END;
            v_manual_review_count := v_manual_review_count + 1;
            v_manual_seen_ids := array_append(v_manual_seen_ids, v_folder_id);
            IF COALESCE(array_length(v_manual_review_paths, 1), 0) < 50 THEN
                v_manual_review_paths := array_append(v_manual_review_paths, v_folder_path);
            END IF;
            IF jsonb_array_length(v_manual_review_items) < 50 THEN
                v_manual_review_items := v_manual_review_items || jsonb_build_array(
                    jsonb_build_object(
                        'drive_folder_id', v_folder_id,
                        'folder_path', v_folder_path,
                        'folder_name', v_friendly_name,
                        'reason', v_reason_text
                    )
                );
            END IF;
            CONTINUE;
        END IF;

        v_verified_candidates := v_verified_candidates || jsonb_build_array(
            jsonb_build_object(
                'drive_folder_id', v_folder_id,
                'folder_path', v_folder_path,
                'folder_name', v_folder_name,
                'friendly_name', v_friendly_name,
                'parent_drive_id', v_parent_id,
                'depth', v_depth
            )
        );
        v_verified_folder_ids := array_append(v_verified_folder_ids, v_folder_id);
        IF COALESCE(array_length(v_verified_folder_paths, 1), 0) < 50 THEN
            v_verified_folder_paths := array_append(v_verified_folder_paths, v_folder_path);
        END IF;
    END LOOP;

    -- Include any remaining MANUAL_REVIEW queue rows NOT covered in Drive scan above
    FOR v_item_rec IN
        SELECT jsonb_build_object(
            'drive_folder_id', fq.drive_folder_id,
            'folder_path', fq.folder_path,
            'folder_name', public.fn_format_friendly_matherram_folder_name(fq.folder_name, fq.folder_path),
            'review_reason', COALESCE(NULLIF(TRIM(COALESCE(fq.review_reason, '')), ''), 'No se pudo comprobar que pertenece a MATHERRAM.')
        )
        FROM public.drive_folder_deletion_queue fq
        WHERE fq.organization_id = v_actor.organization_id
          AND fq.status = 'MANUAL_REVIEW'
          AND NOT (fq.drive_folder_id = ANY(COALESCE(v_verified_folder_ids, ARRAY[]::TEXT[])))
          AND NOT (fq.drive_folder_id = ANY(COALESCE(v_manual_seen_ids, ARRAY[]::TEXT[])))
    LOOP
        v_manual_review_count := v_manual_review_count + 1;
        IF COALESCE(array_length(v_manual_review_paths, 1), 0) < 50 THEN
            v_manual_review_paths := array_append(
                v_manual_review_paths,
                (v_item_rec->>'folder_path') || ' [' || (v_item_rec->>'review_reason') || ']'
            );
        END IF;
        IF jsonb_array_length(v_manual_review_items) < 50 THEN
            v_manual_review_items := v_manual_review_items || jsonb_build_array(
                jsonb_build_object(
                    'drive_folder_id', v_item_rec->>'drive_folder_id',
                    'folder_path', v_item_rec->>'folder_path',
                    'folder_name', v_item_rec->>'folder_name',
                    'reason', v_item_rec->>'review_reason'
                )
            );
        END IF;
    END LOOP;

    IF NOT p_dry_run AND p_confirm_delete AND COALESCE(array_length(v_verified_folder_ids, 1), 0) > 0 THEN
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
        'manual_review_items', v_manual_review_items,
        'empty_folder_ids', to_jsonb(COALESCE(v_verified_folder_ids, ARRAY[]::TEXT[])),
        'empty_folder_paths', to_jsonb(COALESCE(v_verified_folder_paths, ARRAY[]::TEXT[])),
        'empty_folder_items', v_verified_candidates
    );
END;
$$;

-- ============================================================================
-- 5. LOCK DOWN ALL NEW & UPGRADED FUNCTIONS TO service_role ONLY
-- ============================================================================

REVOKE ALL ON FUNCTION public.fn_recover_drive_folder_ownership(TEXT, JSONB, UUID) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_recover_drive_folder_ownership(TEXT, JSONB, UUID) TO service_role;

REVOKE ALL ON FUNCTION public.fn_has_active_or_recent_folder_write(TEXT, TEXT, TEXT, TEXT, INT, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_has_active_or_recent_folder_write(TEXT, TEXT, TEXT, TEXT, INT, TEXT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_claim_drive_folder_cleanup_batch(TEXT, TEXT[], INT, BOOLEAN, UUID, TEXT, INT, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_claim_drive_folder_cleanup_batch(TEXT, TEXT[], INT, BOOLEAN, UUID, TEXT, INT, TEXT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_reverify_drive_folder_before_delete(TEXT, TEXT, TEXT, UUID, TEXT, INT, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_reverify_drive_folder_before_delete(TEXT, TEXT, TEXT, UUID, TEXT, INT, TEXT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_confirm_drive_folder_lock_for_delete(TEXT, TEXT, TEXT, BIGINT, UUID, TEXT, INT, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_confirm_drive_folder_lock_for_delete(TEXT, TEXT, TEXT, BIGINT, UUID, TEXT, INT, TEXT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_classify_empty_drive_folders(TEXT, JSONB, UUID, BOOLEAN, BOOLEAN, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_classify_empty_drive_folders(TEXT, JSONB, UUID, BOOLEAN, BOOLEAN, TEXT) TO service_role;

NOTIFY pgrst, 'reload schema';
