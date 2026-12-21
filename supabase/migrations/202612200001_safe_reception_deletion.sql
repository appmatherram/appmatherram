-- MATHERRAM: conservative deletion-only replacement for migration 0005.
-- Requires the existing MATHERRAM base schema. Do not apply 0005 blindly.
BEGIN;

CREATE TABLE IF NOT EXISTS public.deleted_invoice_ids (
 invoice_id TEXT PRIMARY KEY, organization_id TEXT NOT NULL, deleted_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
ALTER TABLE public.deleted_invoice_ids ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON public.deleted_invoice_ids FROM PUBLIC, anon, authenticated;
GRANT SELECT ON public.deleted_invoice_ids TO service_role;

CREATE TABLE IF NOT EXISTS public.drive_delete_queue (
    drive_file_id TEXT PRIMARY KEY,
    row_ids TEXT[] NOT NULL,
    organization_id TEXT NOT NULL,
    requested_by UUID NOT NULL,
    invoice_id TEXT NOT NULL,
    expected_parent_id TEXT NOT NULL,
    state TEXT NOT NULL DEFAULT 'pending' CHECK (state IN ('pending','processing','retry','deleted','review')),
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    lease_until TIMESTAMPTZ,
    claim_token UUID,
    last_error TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at TIMESTAMPTZ
);
ALTER TABLE public.drive_delete_queue ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON TABLE public.drive_delete_queue FROM PUBLIC, anon, authenticated;
GRANT SELECT, INSERT, UPDATE ON TABLE public.drive_delete_queue TO service_role;
CREATE INDEX IF NOT EXISTS idx_drive_delete_queue_due
ON public.drive_delete_queue (organization_id, state, next_attempt_at);
CREATE INDEX IF NOT EXISTS idx_drive_delete_queue_aliases
ON public.drive_delete_queue USING gin(row_ids);

-- Reject stale Drive references, including from an offline client, once a file is queued.
-- The deletion RPCs take a short table lock during reference checks/enqueue.
CREATE OR REPLACE FUNCTION public.fn_guard_queued_drive_reference()
RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp AS $$
DECLARE
    j jsonb := to_jsonb(NEW);
    ids TEXT[] := ARRAY[]::TEXT[];
    k TEXT;
    val TEXT;
    inv_id TEXT;
    elt JSONB;
BEGIN
    IF TG_TABLE_NAME = 'invoices' THEN inv_id := j->>'id';
    ELSE inv_id := j->>'invoice_id'; END IF;
    IF inv_id IS NOT NULL AND EXISTS (SELECT 1 FROM public.deleted_invoice_ids x WHERE x.invoice_id=inv_id) THEN
      RAISE EXCEPTION 'Factura eliminada: una operación antigua no puede volver a crearla.';
    END IF;
    FOREACH k IN ARRAY ARRAY['drive_file_id','drive_pdf_file_id','drive_xml_file_id',
        'storage_pdf_path','storage_xml_path','storage_path','thumbnail_storage_path','evidence_storage_path','evidence_photo_uri']
    LOOP
        val := j->>k;
        IF val LIKE 'drive://%' THEN val := split_part(substr(val, 9), '/', 1); END IF;
        IF val IS NOT NULL AND val <> '' THEN ids := array_append(ids, val); END IF;
    END LOOP;
    IF TG_TABLE_NAME = 'reception_movements' THEN
      FOR elt IN SELECT * FROM jsonb_array_elements(coalesce(j->'allocations','[]'::jsonb)) LOOP
        val := coalesce(elt->>'evidenceStoragePath',elt->>'evidence_storage_path');
        IF val LIKE 'drive://%' THEN ids := array_append(ids,split_part(substr(val,9),'/',1)); END IF;
      END LOOP;
    END IF;
    IF TG_TABLE_NAME = 'drive_files' THEN ids := array_append(ids, j->>'id'); END IF;
    IF EXISTS (SELECT 1 FROM public.drive_delete_queue q
        WHERE q.drive_file_id = ANY(ids) OR q.row_ids && ids) THEN
        RAISE EXCEPTION 'El archivo está eliminado o pendiente de eliminación. Vuelve a cargarlo.';
    END IF;
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION public.fn_guard_queued_drive_reference() FROM PUBLIC, anon, authenticated;
DO $$
DECLARE t TEXT;
BEGIN
    FOREACH t IN ARRAY ARRAY['drive_files','invoices','invoice_documents','evidence_photos','backup_manifests','invoice_items','incidents','reception_allocations','reception_movements'] LOOP
        EXECUTE format('DROP TRIGGER IF EXISTS guard_queued_drive_reference ON public.%I', t);
        EXECUTE format('CREATE TRIGGER guard_queued_drive_reference BEFORE INSERT OR UPDATE ON public.%I FOR EACH ROW EXECUTE FUNCTION public.fn_guard_queued_drive_reference()', t);
    END LOOP;
END;
$$;

-- Called only inside the deletion transaction, after invoice cascading deletes.
-- Conservative: retain the physical file if ANY known alias is still referenced.
CREATE OR REPLACE FUNCTION public.fn_enqueue_unreferenced_drive_files(
    p_candidates TEXT[], p_org TEXT, p_actor UUID, p_invoice TEXT
) RETURNS TEXT[]
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp AS $$
DECLARE
    f RECORD;
    aliases TEXT[];
    all_ids TEXT[];
    physical_ids TEXT[] := ARRAY[]::TEXT[];
    parent_id TEXT;
BEGIN
    FOR f IN SELECT DISTINCT df.drive_file_id FROM public.drive_files df
      WHERE (df.id = ANY(p_candidates) OR df.drive_file_id = ANY(p_candidates))
        AND df.organization_id = p_org AND COALESCE(df.drive_file_id, '') <> ''
    LOOP
        SELECT array_agg(df.id), min(df.drive_folder_id) INTO aliases, parent_id
        FROM public.drive_files df WHERE df.drive_file_id = f.drive_file_id;
        IF COALESCE(parent_id, '') = '' OR EXISTS (
            SELECT 1 FROM public.drive_files df WHERE df.drive_file_id = f.drive_file_id
              AND (df.organization_id IS DISTINCT FROM p_org OR df.drive_folder_id IS DISTINCT FROM parent_id
                   OR EXISTS (SELECT 1 FROM public.invoices i WHERE i.id = df.invoice_id))
        ) THEN CONTINUE; END IF;
        all_ids := array_append(aliases, f.drive_file_id);
        IF EXISTS (SELECT 1 FROM public.invoices i WHERE
             i.drive_pdf_file_id = ANY(all_ids) OR i.drive_xml_file_id = ANY(all_ids)
             OR (i.storage_pdf_path LIKE 'drive://%' AND split_part(substr(i.storage_pdf_path,9),'/',1) = ANY(all_ids))
             OR (i.storage_xml_path LIKE 'drive://%' AND split_part(substr(i.storage_xml_path,9),'/',1) = ANY(all_ids)))
        OR EXISTS (SELECT 1 FROM public.invoice_documents d WHERE
             d.drive_file_id = ANY(all_ids) OR
             (d.storage_path LIKE 'drive://%' AND split_part(substr(d.storage_path,9),'/',1) = ANY(all_ids)))
        OR EXISTS (SELECT 1 FROM public.evidence_photos e WHERE
             e.drive_file_id = ANY(all_ids) OR
             (e.storage_path LIKE 'drive://%' AND split_part(substr(e.storage_path,9),'/',1) = ANY(all_ids)) OR
             (e.thumbnail_storage_path LIKE 'drive://%' AND split_part(substr(e.thumbnail_storage_path,9),'/',1) = ANY(all_ids)))
        OR EXISTS (SELECT 1 FROM public.invoice_items i WHERE i.evidence_photo_uri LIKE 'drive://%' AND split_part(substr(i.evidence_photo_uri,9),'/',1)=ANY(all_ids))
        OR EXISTS (SELECT 1 FROM public.incidents i WHERE i.evidence_photo_uri LIKE 'drive://%' AND split_part(substr(i.evidence_photo_uri,9),'/',1)=ANY(all_ids))
        OR EXISTS (SELECT 1 FROM public.reception_allocations a WHERE a.evidence_storage_path LIKE 'drive://%' AND split_part(substr(a.evidence_storage_path,9),'/',1)=ANY(all_ids))
        OR EXISTS (SELECT 1 FROM public.reception_movements m CROSS JOIN LATERAL jsonb_array_elements(m.allocations) a
          WHERE coalesce(a->>'evidenceStoragePath',a->>'evidence_storage_path') LIKE 'drive://%'
          AND split_part(substr(coalesce(a->>'evidenceStoragePath',a->>'evidence_storage_path'),9),'/',1)=ANY(all_ids))
        OR EXISTS (SELECT 1 FROM public.backup_manifests b WHERE b.drive_file_id = ANY(all_ids))
        THEN CONTINUE; END IF;

        INSERT INTO public.drive_delete_queue(drive_file_id,row_ids,organization_id,requested_by,invoice_id,expected_parent_id)
        VALUES(f.drive_file_id,aliases,p_org,p_actor,p_invoice,parent_id);
        DELETE FROM public.drive_files WHERE id = ANY(aliases);
        physical_ids := array_append(physical_ids,f.drive_file_id);
    END LOOP;
    RETURN physical_ids;
END;
$$;
REVOKE ALL ON FUNCTION public.fn_enqueue_unreferenced_drive_files(TEXT[],TEXT,UUID,TEXT) FROM PUBLIC, anon, authenticated, service_role;

CREATE OR REPLACE FUNCTION public.fn_delete_reception_complete(
    p_invoice_id TEXT,
    p_reason TEXT DEFAULT '',
    p_actor_uid UUID DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, pg_temp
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
    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'Invoca la eliminación completa mediante drive-proxy.';
    END IF;
    IF length(trim(coalesce(p_reason,''))) < 4 THEN
        RAISE EXCEPTION 'Indica el motivo de eliminación.';
    END IF;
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

    LOCK TABLE public.backup_manifests, public.count_locks, public.drive_files, public.evidence_photos,
        public.incidents, public.invoice_documents, public.invoice_items, public.invoices,
        public.reception_allocations, public.reception_movements, public.reception_participants IN SHARE ROW EXCLUSIVE MODE;
    SELECT * INTO v_inv FROM public.invoices WHERE id = p_invoice_id
      AND organization_id = v_actor.organization_id FOR UPDATE;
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
        UNION ALL SELECT NULLIF(i.evidence_photo_uri,'') FROM public.invoice_items i WHERE i.invoice_id=p_invoice_id
        UNION ALL SELECT NULLIF(i.evidence_photo_uri,'') FROM public.incidents i WHERE i.invoice_id=p_invoice_id
        UNION ALL SELECT NULLIF(a.evidence_storage_path,'') FROM public.reception_allocations a WHERE a.invoice_id=p_invoice_id
        UNION ALL SELECT NULLIF(coalesce(a->>'evidenceStoragePath',a->>'evidence_storage_path'),'')
        FROM public.reception_movements m CROSS JOIN LATERAL jsonb_array_elements(m.allocations) a WHERE m.invoice_id=p_invoice_id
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
    INSERT INTO public.deleted_invoice_ids(invoice_id,organization_id) VALUES(p_invoice_id,v_actor.organization_id);
    DELETE FROM public.invoices WHERE id = p_invoice_id;

    -- Clean up notifications & idempotency operation_ids linked to this reception
    DELETE FROM public.notifications WHERE reference_id = p_invoice_id;
    -- Keep operation IDs if the base schema permits; stale retries must not recreate data.

    v_drive_ids_to_delete := public.fn_enqueue_unreferenced_drive_files(
        v_candidate_row_ids, v_actor.organization_id, v_actor.id, p_invoice_id);
    SELECT coalesce(sum(cardinality(row_ids)),0)::int INTO v_drive_rows_deleted
        FROM public.drive_delete_queue WHERE drive_file_id = ANY(v_drive_ids_to_delete);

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
SET search_path = public, pg_temp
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
    LOCK TABLE public.backup_manifests, public.count_locks, public.drive_files, public.evidence_photos,
        public.incidents, public.invoice_documents, public.invoice_items, public.invoices,
        public.reception_allocations, public.reception_movements, public.reception_participants IN SHARE ROW EXCLUSIVE MODE;
    SELECT * INTO v_inv FROM public.invoices WHERE id = p_invoice_id
      AND organization_id = v_actor.organization_id FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Factura no encontrada.'; END IF;

    SELECT COUNT(*) INTO v_mov_count FROM public.reception_movements WHERE invoice_id = p_invoice_id;
    IF v_mov_count > 0 OR v_inv.started_at IS NOT NULL OR v_inv.reviewed_codes > 0
        OR v_inv.movement_count > 0 OR v_inv.total_received_pieces > 0
        OR EXISTS (SELECT 1 FROM public.reception_participants WHERE invoice_id=p_invoice_id)
        OR EXISTS (
        SELECT 1 FROM public.count_locks WHERE invoice_id = p_invoice_id AND active = TRUE
          AND expires_at_epoch_ms > (extract(epoch FROM now()) * 1000)::bigint)
        OR v_inv.status NOT IN ('PENDING_VALIDATION', 'PENDING_RECEPTION') THEN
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

    INSERT INTO public.deleted_invoice_ids(invoice_id,organization_id) VALUES(p_invoice_id,v_actor.organization_id);
    DELETE FROM public.invoices WHERE id = p_invoice_id;
    DELETE FROM public.notifications WHERE reference_id = p_invoice_id;
    -- Keep operation IDs if the base schema permits; stale retries must not recreate data.

    v_drive_ids_to_delete := public.fn_enqueue_unreferenced_drive_files(
        v_candidate_row_ids, v_actor.organization_id, v_actor.id, p_invoice_id);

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


-- All app deletions must go through RPC (existing supervisor policy would bypass it).
DROP POLICY IF EXISTS p_invoices_delete ON public.invoices;
REVOKE DELETE ON public.invoices FROM authenticated, anon;
DROP POLICY IF EXISTS p_drive_files_admin ON public.drive_files;
REVOKE INSERT, UPDATE, DELETE ON public.drive_files FROM authenticated, anon;

-- Only the trusted Edge Function may claim/finish jobs. Supervisor may process
-- jobs created by that supervisor; administrator may process all in own org.
CREATE OR REPLACE FUNCTION public.fn_claim_drive_deletions(
  p_actor_uid UUID, p_requested_ids TEXT[] DEFAULT ARRAY[]::TEXT[], p_limit INT DEFAULT 10
) RETURNS TABLE (drive_file_id TEXT, expected_parent_id TEXT, claim_token UUID)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp AS $$
DECLARE actor public.users%ROWTYPE;
BEGIN
  IF coalesce(auth.role(),'') <> 'service_role' THEN RAISE EXCEPTION 'Acceso de servidor requerido'; END IF;
  SELECT * INTO actor FROM public.users u WHERE u.id = p_actor_uid AND u.active = TRUE
    AND u.status = 'ACTIVE' AND u.role IN ('ADMIN','SUPERVISOR');
  IF NOT FOUND THEN RAISE EXCEPTION 'Permiso denegado'; END IF;
  UPDATE public.drive_delete_queue q SET state='review', claim_token=NULL, lease_until=NULL,
    last_error='Se agotaron los intentos sin confirmación.'
  WHERE q.organization_id=actor.organization_id
    AND (actor.role='ADMIN' OR q.requested_by=actor.id)
    AND q.state='processing' AND q.lease_until < now() AND q.attempts >= 5;
  RETURN QUERY
  WITH picked AS (
    SELECT q.drive_file_id FROM public.drive_delete_queue q
    WHERE q.organization_id = actor.organization_id
      AND (actor.role = 'ADMIN' OR q.requested_by = actor.id)
      AND (coalesce(cardinality(p_requested_ids),0)=0 OR q.drive_file_id = ANY(p_requested_ids))
      AND (q.state IN ('pending','retry') AND q.next_attempt_at <= now()
           OR q.state = 'processing' AND q.lease_until < now())
      AND q.attempts < 5
    ORDER BY q.created_at
    LIMIT least(greatest(coalesce(p_limit,10),1),10)
    FOR UPDATE SKIP LOCKED
  )
  UPDATE public.drive_delete_queue q SET state='processing', attempts=q.attempts+1,
    claim_token=gen_random_uuid(), lease_until=now()+interval '5 minutes'
  FROM picked WHERE q.drive_file_id=picked.drive_file_id
  RETURNING q.drive_file_id,q.expected_parent_id,q.claim_token;
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_finish_drive_deletion(
  p_drive_file_id TEXT,p_claim_token UUID,p_success BOOLEAN,p_error TEXT DEFAULT NULL
) RETURNS BOOLEAN LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp AS $$
DECLARE n INT;
BEGIN
  IF coalesce(auth.role(),'') <> 'service_role' THEN RAISE EXCEPTION 'Acceso de servidor requerido'; END IF;
  UPDATE public.drive_delete_queue q SET
    state=CASE WHEN p_success THEN 'deleted' WHEN q.attempts >= 5 THEN 'review' ELSE 'retry' END,
    last_error=CASE WHEN p_success THEN NULL ELSE left(coalesce(p_error,'Error de Drive'),500) END,
    next_attempt_at=now()+make_interval(mins=>least(60, q.attempts*q.attempts)),
    finished_at=CASE WHEN p_success THEN now() ELSE NULL END,
    lease_until=NULL,claim_token=NULL
  WHERE q.drive_file_id=p_drive_file_id AND q.claim_token=p_claim_token AND q.state='processing';
  GET DIAGNOSTICS n=ROW_COUNT;
  RETURN n=1;
END;
$$;

REVOKE ALL ON FUNCTION public.fn_delete_reception_complete(TEXT,TEXT,UUID) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_delete_reception_complete(TEXT,TEXT,UUID) TO service_role;
REVOKE ALL ON FUNCTION public.fn_delete_unstarted_invoice(TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_delete_unstarted_invoice(TEXT) TO authenticated;
REVOKE ALL ON FUNCTION public.fn_claim_drive_deletions(UUID,TEXT[],INT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_claim_drive_deletions(UUID,TEXT[],INT) TO service_role;
REVOKE ALL ON FUNCTION public.fn_finish_drive_deletion(TEXT,UUID,BOOLEAN,TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_finish_drive_deletion(TEXT,UUID,BOOLEAN,TEXT) TO service_role;

-- Keep the existing admin UI's cleanup endpoint but only remove inactive locks
-- and old read notifications. Never drop idempotency keys or Drive metadata here.
CREATE OR REPLACE FUNCTION public.fn_prune_ephemeral_tables(p_retention_days INT DEFAULT 14)
RETURNS JSONB LANGUAGE plpgsql SECURITY DEFINER SET search_path=public,pg_temp AS $$
DECLARE actor public.users%ROWTYPE; locks INT; notifs INT;
BEGIN
  IF NOT public.current_staff_is_admin() THEN RAISE EXCEPTION 'Solo el Administrador puede depurar tablas temporales.'; END IF;
  SELECT * INTO actor FROM public.users WHERE id=auth.uid();
  DELETE FROM public.count_locks WHERE organization_id=actor.organization_id
    AND (active=FALSE OR expires_at_epoch_ms < (extract(epoch FROM now())*1000)::bigint - 86400000);
  GET DIAGNOSTICS locks=ROW_COUNT;
  -- Notifications retention intentionally unchanged until read-state semantics are verified.
  notifs:=0;
  RETURN jsonb_build_object('operation_ids_deleted',0,'count_locks_deleted',locks,
    'notifications_deleted',notifs,'orphan_drive_files_deleted',0);
END;
$$;
REVOKE ALL ON FUNCTION public.fn_prune_ephemeral_tables(INT) FROM PUBLIC, anon, service_role;
GRANT EXECUTE ON FUNCTION public.fn_prune_ephemeral_tables(INT) TO authenticated;
COMMIT;
