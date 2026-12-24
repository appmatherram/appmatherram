-- =============================================================================
-- MATHERRAM Migration 0014 (202612230001):
-- Core Security Hardening, NULL-Safe Helpers, Profile Tamper Guard,
-- Organization-Isolated RLS (Blocking Direct REST Writes), and Session-Aware Locks.
-- Forward-only migration. Preserves 202612190001..202612220004 & public.products.
-- =============================================================================

-- ============================================================================
-- 1. NULL-SAFE STAFF SECURITY HELPERS
-- ============================================================================

CREATE OR REPLACE FUNCTION public.current_staff_org_id()
RETURNS TEXT
LANGUAGE SQL
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
    SELECT u.organization_id
    FROM public.users u
    WHERE u.id = auth.uid()
      AND u.active = TRUE
      AND u.status = 'ACTIVE'
    LIMIT 1;
$$;

CREATE OR REPLACE FUNCTION public.current_staff_active()
RETURNS BOOLEAN
LANGUAGE SQL
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
    SELECT COALESCE(
        EXISTS (
            SELECT 1
            FROM public.users u
            WHERE u.id = auth.uid()
              AND u.active = TRUE
              AND u.status = 'ACTIVE'
        ),
        FALSE
    );
$$;

CREATE OR REPLACE FUNCTION public.current_staff_role()
RETURNS TEXT
LANGUAGE SQL
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
    SELECT COALESCE(
        (
            SELECT u.role
            FROM public.users u
            WHERE u.id = auth.uid()
              AND u.active = TRUE
              AND u.status = 'ACTIVE'
            LIMIT 1
        ),
        ''
    );
$$;

CREATE OR REPLACE FUNCTION public.current_staff_is_admin()
RETURNS BOOLEAN
LANGUAGE SQL
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
    SELECT COALESCE(public.current_staff_role() = 'ADMIN', FALSE);
$$;

CREATE OR REPLACE FUNCTION public.current_staff_is_supervisor_or_admin()
RETURNS BOOLEAN
LANGUAGE SQL
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
    SELECT COALESCE(public.current_staff_role() IN ('ADMIN', 'SUPERVISOR'), FALSE);
$$;

-- ============================================================================
-- 2. PROFILE TAMPER GUARD TRIGGER & CONTROLLED SELF-PROFILE RPCS
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_guard_users_protected_columns()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
BEGIN
    IF COALESCE(auth.role(), '') = 'service_role'
       OR COALESCE(current_setting('matherram.trusted_rpc', TRUE), '') = '1' THEN
        RETURN NEW;
    END IF;

    IF NEW.id IS DISTINCT FROM OLD.id
       OR NEW.legacy_firebase_uid IS DISTINCT FROM OLD.legacy_firebase_uid
       OR NEW.username IS DISTINCT FROM OLD.username
       OR NEW.role IS DISTINCT FROM OLD.role
       OR NEW.active IS DISTINCT FROM OLD.active
       OR NEW.status IS DISTINCT FROM OLD.status
       OR NEW.status_reason IS DISTINCT FROM OLD.status_reason
       OR NEW.must_change_password IS DISTINCT FROM OLD.must_change_password
       OR NEW.approved_by_uid IS DISTINCT FROM OLD.approved_by_uid
       OR NEW.approved_by_name IS DISTINCT FROM OLD.approved_by_name
       OR NEW.approved_at IS DISTINCT FROM OLD.approved_at
       OR NEW.rejected_by_uid IS DISTINCT FROM OLD.rejected_by_uid
       OR NEW.rejected_by_name IS DISTINCT FROM OLD.rejected_by_name
       OR NEW.suspended_by_uid IS DISTINCT FROM OLD.suspended_by_uid
       OR NEW.suspended_by_name IS DISTINCT FROM OLD.suspended_by_name
       OR NEW.organization_id IS DISTINCT FROM OLD.organization_id
       OR NEW.created_at IS DISTINCT FROM OLD.created_at
       OR NEW.deleted_at IS DISTINCT FROM OLD.deleted_at
       OR NEW.deleted_by_uid IS DISTINCT FROM OLD.deleted_by_uid THEN
        RAISE EXCEPTION 'No tienes permiso para modificar campos de rol, estado, autorización u organización.';
    END IF;

    RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS trg_users_protect_sensitive_columns ON public.users;
CREATE TRIGGER trg_users_protect_sensitive_columns
    BEFORE UPDATE ON public.users
    FOR EACH ROW
    EXECUTE FUNCTION public.fn_guard_users_protected_columns();

CREATE OR REPLACE FUNCTION public.fn_update_own_profile(
    p_display_name TEXT DEFAULT NULL,
    p_fcm_token TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_clean_name TEXT := NULLIF(TRIM(COALESCE(p_display_name, '')), '');
    v_updated public.users%ROWTYPE;
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Tu cuenta debe estar activa para actualizar tu perfil.';
    END IF;

    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid()
      AND active = TRUE
      AND status = 'ACTIVE'
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Usuario no encontrado o inactivo.';
    END IF;

    IF v_clean_name IS NOT NULL AND LENGTH(v_clean_name) < 2 THEN
        RAISE EXCEPTION 'El nombre visible debe tener al menos 2 caracteres.';
    END IF;

    PERFORM set_config('matherram.trusted_rpc', '1', TRUE);

    UPDATE public.users
    SET display_name = COALESCE(LEFT(v_clean_name, 120), display_name),
        fcm_token = COALESCE(NULLIF(TRIM(COALESCE(p_fcm_token, '')), ''), fcm_token),
        updated_at = NOW()
    WHERE id = v_actor.id
    RETURNING * INTO v_updated;

    RETURN to_jsonb(v_updated);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_complete_password_change()
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_updated public.users%ROWTYPE;
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Tu cuenta debe estar activa.';
    END IF;

    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid()
      AND active = TRUE
      AND status = 'ACTIVE'
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;

    PERFORM set_config('matherram.trusted_rpc', '1', TRUE);

    UPDATE public.users
    SET must_change_password = FALSE,
        updated_at = NOW()
    WHERE id = v_actor.id
    RETURNING * INTO v_updated;

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, summary, organization_id, created_at
    ) VALUES (
        'aud_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        'PASSWORD_CHANGE_COMPLETED',
        v_actor.id, v_actor.display_name, v_actor.role, 'users', v_actor.id::TEXT,
        'Cambio obligatorio de contraseña completado por el usuario',
        'Usuario @' || v_actor.username || ' completó el cambio obligatorio de contraseña.',
        v_actor.organization_id, NOW()
    );

    RETURN to_jsonb(v_updated);
END;
$$;

-- ============================================================================
-- 3. HARDEN ACCESS REQUEST APPROVAL / REJECTION (ORG-ISOLATED + NULL-SAFE)
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_approve_access_request(
    p_target_user_id UUID,
    p_role TEXT DEFAULT 'EMPLOYEE',
    p_note TEXT DEFAULT ''
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_target public.users%ROWTYPE;
    v_role TEXT := UPPER(COALESCE(NULLIF(TRIM(p_role), ''), 'EMPLOYEE'));
BEGIN
    IF NOT COALESCE(public.current_staff_is_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo un Administrador activo puede autorizar cuentas.';
    END IF;
    IF v_role NOT IN ('ADMIN', 'SUPERVISOR', 'EMPLOYEE') THEN
        RAISE EXCEPTION 'Rol inválido.';
    END IF;

    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE' AND role = 'ADMIN';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Cuenta de Administrador inactiva.';
    END IF;

    SELECT * INTO v_target
    FROM public.users
    WHERE id = p_target_user_id
      AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Usuario no encontrado en tu organización.';
    END IF;
    IF v_target.status = 'DELETED' THEN
        RAISE EXCEPTION 'No se puede reactivar una cuenta eliminada.';
    END IF;

    PERFORM set_config('matherram.trusted_rpc', '1', TRUE);

    UPDATE public.users
    SET role = v_role,
        active = TRUE,
        status = 'ACTIVE',
        status_reason = NULLIF(TRIM(COALESCE(p_note, '')), ''),
        approved_by_uid = v_actor.id,
        approved_by_name = v_actor.display_name,
        approved_at = NOW(),
        updated_at = NOW()
    WHERE id = v_target.id
      AND organization_id = v_actor.organization_id
    RETURNING * INTO v_target;

    UPDATE public.access_requests
    SET status = 'ACTIVE',
        assigned_role = v_role,
        decision_reason = NULLIF(TRIM(COALESCE(p_note, '')), ''),
        reviewed_by_uid = v_actor.id,
        reviewed_by_name = v_actor.display_name,
        updated_at = NOW()
    WHERE user_id = v_target.id
      AND organization_id = v_actor.organization_id;

    INSERT INTO public.notifications (
        id, target_role, target_uid, type, title, body, reference_collection, reference_id, created_by_uid, organization_id
    ) VALUES (
        'notif_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        'USER', v_target.id, 'ACCOUNT_APPROVED',
        'Cuenta autorizada',
        'Tu acceso en MATHERRAM fue autorizado con rol ' || v_role || '.',
        'users', v_target.id::TEXT, v_actor.id, v_actor.organization_id
    );

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, summary, organization_id, created_at
    ) VALUES (
        'aud_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        'ACCESS_REQUEST_APPROVED', v_actor.id, v_actor.display_name, v_actor.role,
        'users', v_target.id::TEXT, NULLIF(TRIM(COALESCE(p_note, '')), ''),
        'Autorizó acceso de @' || v_target.username || ' con rol ' || v_role,
        v_actor.organization_id, NOW()
    );

    RETURN to_jsonb(v_target);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_reject_access_request(
    p_target_user_id UUID,
    p_reason TEXT
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_target public.users%ROWTYPE;
BEGIN
    IF NOT COALESCE(public.current_staff_is_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo un Administrador activo puede rechazar solicitudes.';
    END IF;
    IF LENGTH(TRIM(COALESCE(p_reason, ''))) < 4 THEN
        RAISE EXCEPTION 'Debes especificar el motivo del rechazo.';
    END IF;

    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE' AND role = 'ADMIN';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Cuenta de Administrador inactiva.';
    END IF;

    SELECT * INTO v_target
    FROM public.users
    WHERE id = p_target_user_id
      AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Usuario no encontrado en tu organización.';
    END IF;
    IF v_target.id = v_actor.id THEN
        RAISE EXCEPTION 'No puedes rechazar tu propia cuenta.';
    END IF;

    PERFORM set_config('matherram.trusted_rpc', '1', TRUE);

    UPDATE public.users
    SET active = FALSE,
        status = 'REJECTED',
        status_reason = LEFT(TRIM(p_reason), 300),
        rejected_by_uid = v_actor.id,
        rejected_by_name = v_actor.display_name,
        updated_at = NOW()
    WHERE id = v_target.id
      AND organization_id = v_actor.organization_id
    RETURNING * INTO v_target;

    UPDATE public.access_requests
    SET status = 'REJECTED',
        decision_reason = LEFT(TRIM(p_reason), 300),
        reviewed_by_uid = v_actor.id,
        reviewed_by_name = v_actor.display_name,
        updated_at = NOW()
    WHERE user_id = v_target.id
      AND organization_id = v_actor.organization_id;

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, summary, organization_id, created_at
    ) VALUES (
        'aud_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        'ACCESS_REQUEST_REJECTED', v_actor.id, v_actor.display_name, v_actor.role,
        'users', v_target.id::TEXT, LEFT(TRIM(p_reason), 300),
        'Rechazó solicitud de @' || v_target.username || ': ' || LEFT(TRIM(p_reason), 200),
        v_actor.organization_id, NOW()
    );

    RETURN to_jsonb(v_target);
END;
$$;

-- ============================================================================
-- 4. LOCK DOWN DIRECT REST WRITES & ISOLATE ALL RLS POLICIES BY ORGANIZATION
-- ============================================================================

-- Revoke broad client CRUD on all operational tables; reads stay open via org-scoped RLS SELECT,
-- while mutations run through validated SECURITY DEFINER RPCs or service_role Edge Functions.
REVOKE INSERT, UPDATE, DELETE ON
    public.organizations,
    public.warehouses,
    public.operational_settings,
    public.access_requests,
    public.drive_folders_cache,
    public.drive_files,
    public.catalog_versions,
    public.products,
    public.product_code_index,
    public.product_modification_logs,
    public.inventory_import_batches,
    public.supplier_mappings,
    public.supplier_parsing_rules,
    public.barcode_mappings,
    public.invoices,
    public.invoice_documents,
    public.invoice_items,
    public.count_locks,
    public.reception_participants,
    public.reception_movements,
    public.reception_allocations,
    public.physical_lot_reservations,
    public.evidence_photos,
    public.incidents,
    public.notifications,
    public.audit_logs,
    public.operation_ids,
    public.backup_manifests
FROM PUBLIC, anon, authenticated;

-- Users table only allows self-SELECT / org-SELECT; mutations go through fn_update_own_profile / admin Edge Function
REVOKE INSERT, DELETE ON public.users FROM PUBLIC, anon, authenticated;
REVOKE UPDATE ON public.users FROM PUBLIC, anon, authenticated;

GRANT SELECT ON
    public.organizations,
    public.users,
    public.warehouses,
    public.operational_settings,
    public.access_requests,
    public.drive_folders_cache,
    public.drive_files,
    public.catalog_versions,
    public.products,
    public.product_code_index,
    public.product_modification_logs,
    public.inventory_import_batches,
    public.supplier_mappings,
    public.supplier_parsing_rules,
    public.barcode_mappings,
    public.invoices,
    public.invoice_documents,
    public.invoice_items,
    public.count_locks,
    public.reception_participants,
    public.reception_movements,
    public.reception_allocations,
    public.physical_lot_reservations,
    public.evidence_photos,
    public.incidents,
    public.notifications,
    public.audit_logs,
    public.operation_ids,
    public.backup_manifests
TO authenticated;

-- Re-create clean org-isolated RLS policies (no permissive FOR ALL policies left behind)
DROP POLICY IF EXISTS p_org_select ON public.organizations;
CREATE POLICY p_org_select ON public.organizations FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_warehouses_select ON public.warehouses;
CREATE POLICY p_warehouses_select ON public.warehouses FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_settings_select ON public.operational_settings;
DROP POLICY IF EXISTS p_settings_admin_write ON public.operational_settings;
CREATE POLICY p_settings_select ON public.operational_settings FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_users_select ON public.users;
DROP POLICY IF EXISTS p_users_self_update ON public.users;
DROP POLICY IF EXISTS p_users_admin_all ON public.users;
CREATE POLICY p_users_select ON public.users FOR SELECT
    USING (
        auth.uid() = id
        OR (
            COALESCE(public.current_staff_active(), FALSE)
            AND organization_id = public.current_staff_org_id()
            AND status <> 'DELETED'
        )
    );

DROP POLICY IF EXISTS p_access_req_select ON public.access_requests;
DROP POLICY IF EXISTS p_access_req_admin ON public.access_requests;
CREATE POLICY p_access_req_select ON public.access_requests FOR SELECT
    USING (
        auth.uid() = user_id
        OR (COALESCE(public.current_staff_is_admin(), FALSE) AND organization_id = public.current_staff_org_id())
    );

DROP POLICY IF EXISTS p_drive_folders_select ON public.drive_folders_cache;
DROP POLICY IF EXISTS p_drive_folders_admin ON public.drive_folders_cache;
CREATE POLICY p_drive_folders_select ON public.drive_folders_cache FOR SELECT
    USING (COALESCE(public.current_staff_is_admin(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_drive_files_select ON public.drive_files;
DROP POLICY IF EXISTS p_drive_files_admin ON public.drive_files;
CREATE POLICY p_drive_files_select ON public.drive_files FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_cat_ver_select ON public.catalog_versions;
DROP POLICY IF EXISTS p_cat_ver_sup ON public.catalog_versions;
CREATE POLICY p_cat_ver_select ON public.catalog_versions FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_products_select ON public.products;
DROP POLICY IF EXISTS p_products_sup ON public.products;
CREATE POLICY p_products_select ON public.products FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_pci_select ON public.product_code_index;
DROP POLICY IF EXISTS p_pci_sup ON public.product_code_index;
CREATE POLICY p_pci_select ON public.product_code_index FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_prod_mods_select ON public.product_modification_logs;
DROP POLICY IF EXISTS p_prod_mods_sup ON public.product_modification_logs;
CREATE POLICY p_prod_mods_select ON public.product_modification_logs FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_imp_batches_select ON public.inventory_import_batches;
DROP POLICY IF EXISTS p_imp_batches_sup ON public.inventory_import_batches;
CREATE POLICY p_imp_batches_select ON public.inventory_import_batches FOR SELECT
    USING (COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_smap_select ON public.supplier_mappings;
DROP POLICY IF EXISTS p_smap_sup ON public.supplier_mappings;
CREATE POLICY p_smap_select ON public.supplier_mappings FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_srules_select ON public.supplier_parsing_rules;
DROP POLICY IF EXISTS p_srules_sup ON public.supplier_parsing_rules;
CREATE POLICY p_srules_select ON public.supplier_parsing_rules FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_barcodes_select ON public.barcode_mappings;
DROP POLICY IF EXISTS p_barcodes_sup ON public.barcode_mappings;
CREATE POLICY p_barcodes_select ON public.barcode_mappings FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_invoices_select ON public.invoices;
DROP POLICY IF EXISTS p_invoices_write ON public.invoices;
DROP POLICY IF EXISTS p_invoices_update ON public.invoices;
DROP POLICY IF EXISTS p_invoices_delete ON public.invoices;
CREATE POLICY p_invoices_select ON public.invoices FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_inv_docs_select ON public.invoice_documents;
DROP POLICY IF EXISTS p_inv_docs_write ON public.invoice_documents;
CREATE POLICY p_inv_docs_select ON public.invoice_documents FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_items_select ON public.invoice_items;
DROP POLICY IF EXISTS p_items_insert ON public.invoice_items;
DROP POLICY IF EXISTS p_items_update ON public.invoice_items;
CREATE POLICY p_items_select ON public.invoice_items FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_locks_select ON public.count_locks;
DROP POLICY IF EXISTS p_locks_write ON public.count_locks;
CREATE POLICY p_locks_select ON public.count_locks FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_part_select ON public.reception_participants;
DROP POLICY IF EXISTS p_part_write ON public.reception_participants;
CREATE POLICY p_part_select ON public.reception_participants FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_mov_select ON public.reception_movements;
DROP POLICY IF EXISTS p_mov_insert ON public.reception_movements;
CREATE POLICY p_mov_select ON public.reception_movements FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_alloc_select ON public.reception_allocations;
DROP POLICY IF EXISTS p_alloc_insert ON public.reception_allocations;
CREATE POLICY p_alloc_select ON public.reception_allocations FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_lot_select ON public.physical_lot_reservations;
DROP POLICY IF EXISTS p_lot_write ON public.physical_lot_reservations;
CREATE POLICY p_lot_select ON public.physical_lot_reservations FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_ev_select ON public.evidence_photos;
DROP POLICY IF EXISTS p_ev_insert ON public.evidence_photos;
CREATE POLICY p_ev_select ON public.evidence_photos FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_inc_select ON public.incidents;
DROP POLICY IF EXISTS p_inc_insert ON public.incidents;
DROP POLICY IF EXISTS p_inc_update ON public.incidents;
CREATE POLICY p_inc_select ON public.incidents FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_notif_select ON public.notifications;
DROP POLICY IF EXISTS p_notif_insert ON public.notifications;
DROP POLICY IF EXISTS p_notif_update ON public.notifications;
CREATE POLICY p_notif_select ON public.notifications FOR SELECT
    USING (
        COALESCE(public.current_staff_active(), FALSE)
        AND organization_id = public.current_staff_org_id()
        AND (
            target_uid IS NULL
            OR target_uid = auth.uid()
            OR COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE)
        )
    );

DROP POLICY IF EXISTS p_audit_select ON public.audit_logs;
DROP POLICY IF EXISTS p_audit_insert ON public.audit_logs;
CREATE POLICY p_audit_select ON public.audit_logs FOR SELECT
    USING (COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) AND organization_id = public.current_staff_org_id());

DROP POLICY IF EXISTS p_opids_select ON public.operation_ids;
DROP POLICY IF EXISTS p_opids_insert ON public.operation_ids;
CREATE POLICY p_opids_select ON public.operation_ids FOR SELECT
    USING (COALESCE(public.current_staff_active(), FALSE) AND actor_uid = auth.uid());

DROP POLICY IF EXISTS p_backup_select ON public.backup_manifests;
DROP POLICY IF EXISTS p_backup_admin ON public.backup_manifests;
CREATE POLICY p_backup_select ON public.backup_manifests FOR SELECT
    USING (COALESCE(public.current_staff_is_admin(), FALSE) AND organization_id = public.current_staff_org_id());

-- ============================================================================
-- 5. TRANSACTIONAL DEVICE-SESSION COUNT LOCKS & SERVER TIME EXPIRY
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_acquire_count_lock(
    p_invoice_id TEXT,
    p_item_id TEXT,
    p_session_id TEXT,
    p_duration_seconds BIGINT DEFAULT NULL,
    p_box_or_lot_id TEXT DEFAULT NULL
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
    v_existing public.count_locks%ROWTYPE;
    v_lot public.physical_lot_reservations%ROWTYPE;
    v_clean_session TEXT := NULLIF(TRIM(COALESCE(p_session_id, '')), '');
    v_clean_lot TEXT := NULLIF(TRIM(COALESCE(p_box_or_lot_id, '')), '');
    v_lot_key TEXT;
    v_duration_sec BIGINT;
    v_now TIMESTAMPTZ := NOW();
    v_now_ms BIGINT := (EXTRACT(EPOCH FROM v_now) * 1000)::BIGINT;
    v_expires_ms BIGINT;
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Tu cuenta no está activa.';
    END IF;
    IF v_clean_session IS NULL THEN
        RAISE EXCEPTION 'Se requiere identificador de sesión de dispositivo.';
    END IF;

    SELECT * INTO v_actor FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    SELECT * INTO v_inv FROM public.invoices
    WHERE id = p_invoice_id AND organization_id = v_actor.organization_id;
    IF NOT FOUND THEN RAISE EXCEPTION 'Factura no encontrada en tu organización.'; END IF;
    IF v_inv.status NOT IN ('PENDING_RECEPTION', 'IN_PROGRESS', 'PENDING_CLOSURE') THEN
        RAISE EXCEPTION 'La recepción ya está cerrada o cancelada.';
    END IF;

    SELECT * INTO v_item FROM public.invoice_items
    WHERE id = p_item_id AND invoice_id = p_invoice_id AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Partida no encontrada.'; END IF;
    IF v_item.excluded_non_inventory THEN
        RAISE EXCEPTION 'Esta partida está excluida de inventario.';
    END IF;

    SELECT COALESCE(os.lock_duration_seconds, 300) INTO v_duration_sec
    FROM public.operational_settings os
    WHERE os.organization_id = v_actor.organization_id
    ORDER BY os.updated_at DESC
    LIMIT 1;

    v_duration_sec := LEAST(GREATEST(COALESCE(p_duration_seconds, v_duration_sec, 300), 60), 1800);
    v_expires_ms := v_now_ms + (v_duration_sec * 1000);

    SELECT * INTO v_existing
    FROM public.count_locks
    WHERE invoice_id = p_invoice_id AND item_id = p_item_id
    FOR UPDATE;

    IF FOUND
       AND v_existing.active = TRUE
       AND v_existing.expires_at_epoch_ms > v_now_ms
       AND (v_existing.locked_by_uid <> v_actor.id OR v_existing.session_id IS DISTINCT FROM v_clean_session) THEN
        RETURN jsonb_build_object(
            'acquired', FALSE,
            'state', 'OCCUPIED',
            'locked_by_uid', v_existing.locked_by_uid,
            'locked_by_name', v_existing.locked_by_name,
            'session_id', v_existing.session_id,
            'expires_at_epoch_ms', v_existing.expires_at_epoch_ms,
            'server_now_epoch_ms', v_now_ms
        );
    END IF;

    IF v_clean_lot IS NOT NULL THEN
        v_lot_key := p_item_id || '__' || LOWER(REGEXP_REPLACE(v_clean_lot, '\s+', '', 'g'));
        SELECT * INTO v_lot
        FROM public.physical_lot_reservations
        WHERE invoice_id = p_invoice_id AND lot_key = v_lot_key
        FOR UPDATE;

        IF FOUND THEN
            IF v_lot.status = 'CONFIRMED' THEN
                RAISE EXCEPTION 'La caja o tarima "%" ya fue confirmada en otro movimiento.', v_clean_lot;
            ELSIF v_lot.status = 'IN_PROCESS' AND v_lot.reserved_by_uid <> v_actor.id THEN
                RAISE EXCEPTION 'La caja o tarima "%" está reservada por %.', v_clean_lot, v_lot.reserved_by_name;
            END IF;
        END IF;

        INSERT INTO public.physical_lot_reservations (
            id, invoice_id, item_id, lot_key, raw_lot_label, status,
            reserved_by_uid, reserved_by_name, quantity, organization_id, created_at, updated_at
        ) VALUES (
            p_invoice_id || '__' || v_lot_key,
            p_invoice_id, p_item_id, v_lot_key, LEFT(v_clean_lot, 120), 'IN_PROCESS',
            v_actor.id, v_actor.display_name, 0, v_actor.organization_id, v_now, v_now
        )
        ON CONFLICT (invoice_id, lot_key) DO UPDATE SET
            status = CASE WHEN public.physical_lot_reservations.status = 'CONFIRMED' THEN 'CONFIRMED' ELSE 'IN_PROCESS' END,
            reserved_by_uid = EXCLUDED.reserved_by_uid,
            reserved_by_name = EXCLUDED.reserved_by_name,
            raw_lot_label = EXCLUDED.raw_lot_label,
            updated_at = v_now
        WHERE public.physical_lot_reservations.status <> 'CONFIRMED';
    END IF;

    INSERT INTO public.count_locks (
        id, invoice_id, item_id, organization_id,
        locked_by_uid, locked_by_name, session_id, active,
        expires_at_epoch_ms, acquired_at, updated_at
    ) VALUES (
        p_invoice_id || '__' || p_item_id,
        p_invoice_id, p_item_id, v_actor.organization_id,
        v_actor.id, v_actor.display_name, v_clean_session, TRUE,
        v_expires_ms, v_now, v_now
    )
    ON CONFLICT (invoice_id, item_id) DO UPDATE SET
        locked_by_uid = v_actor.id,
        locked_by_name = v_actor.display_name,
        session_id = v_clean_session,
        active = TRUE,
        expires_at_epoch_ms = v_expires_ms,
        acquired_at = v_now,
        updated_at = v_now;

    UPDATE public.invoice_items
    SET locked_by_uid = v_actor.id,
        locked_by_name = v_actor.display_name,
        lock_session_id = v_clean_session,
        lock_expires_at_epoch_ms = v_expires_ms,
        updated_at = v_now
    WHERE id = p_item_id AND invoice_id = p_invoice_id;

    RETURN jsonb_build_object(
        'acquired', TRUE,
        'state', 'OWNED',
        'locked_by_uid', v_actor.id,
        'locked_by_name', v_actor.display_name,
        'session_id', v_clean_session,
        'expires_at_epoch_ms', v_expires_ms,
        'server_now_epoch_ms', v_now_ms
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_renew_count_lock(
    p_invoice_id TEXT,
    p_item_id TEXT,
    p_session_id TEXT,
    p_duration_seconds BIGINT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_existing public.count_locks%ROWTYPE;
    v_clean_session TEXT := NULLIF(TRIM(COALESCE(p_session_id, '')), '');
    v_duration_sec BIGINT;
    v_now TIMESTAMPTZ := NOW();
    v_now_ms BIGINT := (EXTRACT(EPOCH FROM v_now) * 1000)::BIGINT;
    v_expires_ms BIGINT;
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;
    IF v_clean_session IS NULL THEN
        RAISE EXCEPTION 'Se requiere sesión de dispositivo para renovar la reserva.';
    END IF;

    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    SELECT COALESCE(os.lock_duration_seconds, 300) INTO v_duration_sec
    FROM public.operational_settings os
    WHERE os.organization_id = v_actor.organization_id
    ORDER BY os.updated_at DESC
    LIMIT 1;
    v_duration_sec := LEAST(GREATEST(COALESCE(p_duration_seconds, v_duration_sec, 300), 60), 1800);
    v_expires_ms := v_now_ms + (v_duration_sec * 1000);

    SELECT * INTO v_existing
    FROM public.count_locks
    WHERE invoice_id = p_invoice_id
      AND item_id = p_item_id
      AND organization_id = v_actor.organization_id
    FOR UPDATE;

    IF NOT FOUND THEN
        RETURN jsonb_build_object('renewed', FALSE, 'state', 'NOT_FOUND', 'server_now_epoch_ms', v_now_ms);
    END IF;

    IF NOT v_existing.active THEN
        RETURN jsonb_build_object('renewed', FALSE, 'state', 'RELEASED', 'server_now_epoch_ms', v_now_ms);
    END IF;

    IF v_existing.locked_by_uid <> v_actor.id OR v_existing.session_id IS DISTINCT FROM v_clean_session THEN
        RETURN jsonb_build_object(
            'renewed', FALSE,
            'state', 'TAKEN_BY_OTHER',
            'locked_by_name', v_existing.locked_by_name,
            'server_now_epoch_ms', v_now_ms
        );
    END IF;

    IF v_existing.expires_at_epoch_ms <= v_now_ms THEN
        RETURN jsonb_build_object(
            'renewed', FALSE,
            'state', 'EXPIRED',
            'expires_at_epoch_ms', v_existing.expires_at_epoch_ms,
            'server_now_epoch_ms', v_now_ms
        );
    END IF;

    UPDATE public.count_locks
    SET expires_at_epoch_ms = v_expires_ms,
        updated_at = v_now
    WHERE id = v_existing.id
      AND locked_by_uid = v_actor.id
      AND session_id = v_clean_session
      AND active = TRUE;

    IF NOT FOUND THEN
        RETURN jsonb_build_object('renewed', FALSE, 'state', 'CONFLICT', 'server_now_epoch_ms', v_now_ms);
    END IF;

    UPDATE public.invoice_items
    SET lock_expires_at_epoch_ms = v_expires_ms,
        updated_at = v_now
    WHERE id = p_item_id AND invoice_id = p_invoice_id AND lock_session_id = v_clean_session;

    RETURN jsonb_build_object(
        'renewed', TRUE,
        'state', 'OWNED',
        'expires_at_epoch_ms', v_expires_ms,
        'server_now_epoch_ms', v_now_ms
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_release_count_lock(
    p_invoice_id TEXT,
    p_item_id TEXT,
    p_session_id TEXT
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_clean_session TEXT := NULLIF(TRIM(COALESCE(p_session_id, '')), '');
    v_released BOOLEAN := FALSE;
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;
    IF v_clean_session IS NULL THEN
        RAISE EXCEPTION 'Se requiere sesión de dispositivo para liberar la reserva.';
    END IF;

    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    UPDATE public.count_locks
    SET active = FALSE,
        updated_at = NOW()
    WHERE invoice_id = p_invoice_id
      AND item_id = p_item_id
      AND organization_id = v_actor.organization_id
      AND locked_by_uid = v_actor.id
      AND session_id = v_clean_session
      AND active = TRUE;
    v_released := FOUND;

    IF v_released THEN
        UPDATE public.invoice_items
        SET locked_by_uid = NULL,
            locked_by_name = NULL,
            lock_session_id = NULL,
            lock_expires_at_epoch_ms = NULL,
            updated_at = NOW()
        WHERE id = p_item_id
          AND invoice_id = p_invoice_id
          AND locked_by_uid = v_actor.id
          AND lock_session_id = v_clean_session;

        DELETE FROM public.physical_lot_reservations
        WHERE invoice_id = p_invoice_id
          AND item_id = p_item_id
          AND reserved_by_uid = v_actor.id
          AND status = 'IN_PROCESS';
    END IF;

    RETURN jsonb_build_object('released', v_released);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_admin_force_release_count_lock(
    p_invoice_id TEXT,
    p_item_id TEXT,
    p_reason TEXT DEFAULT 'Liberación administrativa de partida'
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_existing public.count_locks%ROWTYPE;
    v_clean_reason TEXT := TRIM(COALESCE(p_reason, ''));
BEGIN
    IF NOT COALESCE(public.current_staff_is_supervisor_or_admin(), FALSE) THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden liberar reservas de otro empleado.';
    END IF;
    IF LENGTH(v_clean_reason) < 4 THEN
        RAISE EXCEPTION 'Indica el motivo de liberación (mínimo 4 caracteres).';
    END IF;

    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    SELECT * INTO v_existing
    FROM public.count_locks
    WHERE invoice_id = p_invoice_id
      AND item_id = p_item_id
      AND organization_id = v_actor.organization_id
    FOR UPDATE;

    IF NOT FOUND THEN
        RETURN jsonb_build_object('released', FALSE, 'already_free', TRUE);
    END IF;

    UPDATE public.count_locks
    SET active = FALSE,
        updated_at = NOW()
    WHERE id = v_existing.id;

    UPDATE public.invoice_items
    SET locked_by_uid = NULL,
        locked_by_name = NULL,
        lock_session_id = NULL,
        lock_expires_at_epoch_ms = NULL,
        updated_at = NOW()
    WHERE id = p_item_id AND invoice_id = p_invoice_id;

    DELETE FROM public.physical_lot_reservations
    WHERE invoice_id = p_invoice_id AND item_id = p_item_id AND status = 'IN_PROCESS';

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, metadata, summary, organization_id, created_at
    ) VALUES (
        'aud_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        'COUNT_LOCK_FORCE_RELEASED',
        v_actor.id, v_actor.display_name, v_actor.role, 'count_locks', v_existing.id,
        LEFT(v_clean_reason, 300),
        jsonb_build_object('previous_holder_uid', v_existing.locked_by_uid, 'previous_holder_name', v_existing.locked_by_name, 'invoice_id', p_invoice_id, 'item_id', p_item_id),
        'Liberó reserva de partida ' || p_item_id || ' (ocupada por ' || v_existing.locked_by_name || '): ' || LEFT(v_clean_reason, 160),
        v_actor.organization_id, NOW()
    );

    RETURN jsonb_build_object('released', TRUE, 'previous_holder', v_existing.locked_by_name);
END;
$$;

-- ============================================================================
-- 6. SERVER NOTIFICATION READ HELPER
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_mark_notification_read(p_notification_id TEXT)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_notif public.notifications%ROWTYPE;
    v_updated_reads JSONB;
BEGIN
    IF NOT COALESCE(public.current_staff_active(), FALSE) THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;

    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN RAISE EXCEPTION 'Cuenta no operativa.'; END IF;

    SELECT * INTO v_notif
    FROM public.notifications
    WHERE id = p_notification_id
      AND organization_id = v_actor.organization_id
      AND (target_uid IS NULL OR target_uid = v_actor.id OR v_actor.role IN ('ADMIN', 'SUPERVISOR'))
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Notificación no encontrada.';
    END IF;

    IF NOT COALESCE(v_notif.read_by_uids, '[]'::jsonb) ? v_actor.id::TEXT THEN
        v_updated_reads := COALESCE(v_notif.read_by_uids, '[]'::jsonb) || jsonb_build_array(v_actor.id::TEXT);
        UPDATE public.notifications
        SET read_by_uids = v_updated_reads
        WHERE id = v_notif.id;
    ELSE
        v_updated_reads := v_notif.read_by_uids;
    END IF;

    RETURN jsonb_build_object('id', v_notif.id, 'read_by_uids', v_updated_reads);
END;
$$;

REVOKE ALL ON FUNCTION public.current_staff_org_id() FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.current_staff_org_id() TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.current_staff_active() FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.current_staff_active() TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.current_staff_role() FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.current_staff_role() TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.current_staff_is_admin() FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.current_staff_is_admin() TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.current_staff_is_supervisor_or_admin() FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.current_staff_is_supervisor_or_admin() TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_update_own_profile(TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_update_own_profile(TEXT, TEXT) TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.fn_complete_password_change() FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_complete_password_change() TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.fn_approve_access_request(UUID, TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_approve_access_request(UUID, TEXT, TEXT) TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.fn_reject_access_request(UUID, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_reject_access_request(UUID, TEXT) TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.fn_acquire_count_lock(TEXT, TEXT, TEXT, BIGINT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_acquire_count_lock(TEXT, TEXT, TEXT, BIGINT, TEXT) TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.fn_renew_count_lock(TEXT, TEXT, TEXT, BIGINT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_renew_count_lock(TEXT, TEXT, TEXT, BIGINT) TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.fn_release_count_lock(TEXT, TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_release_count_lock(TEXT, TEXT, TEXT) TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.fn_admin_force_release_count_lock(TEXT, TEXT, TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_admin_force_release_count_lock(TEXT, TEXT, TEXT) TO authenticated, service_role;
REVOKE ALL ON FUNCTION public.fn_mark_notification_read(TEXT) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_mark_notification_read(TEXT) TO authenticated, service_role;

NOTIFY pgrst, 'reload schema';
