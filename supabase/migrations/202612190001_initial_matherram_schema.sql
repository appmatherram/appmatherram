-- MATHERRAM Initial PostgreSQL Schema, Indexes, Atomic RPCs, and Zero-Trust RLS
-- Compatible with Supabase Free (PostgreSQL 15+)
-- Forward-only idempotent migration

CREATE EXTENSION IF NOT EXISTS pgcrypto;
CREATE EXTENSION IF NOT EXISTS pg_trgm;

-- ============================================================================
-- 1. CORE ORGANIZATION & AUTHENTICATED STAFF TABLES
-- ============================================================================

CREATE TABLE IF NOT EXISTS public.organizations (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS public.users (
    id UUID PRIMARY KEY REFERENCES auth.users(id) ON DELETE CASCADE,
    legacy_firebase_uid TEXT UNIQUE,
    username TEXT NOT NULL UNIQUE,
    display_name TEXT NOT NULL,
    role TEXT NOT NULL DEFAULT 'EMPLOYEE' CHECK (role IN ('ADMIN', 'SUPERVISOR', 'EMPLOYEE')),
    active BOOLEAN NOT NULL DEFAULT FALSE,
    status TEXT NOT NULL DEFAULT 'PENDING_AUTHORIZATION' CHECK (status IN ('PENDING_AUTHORIZATION', 'ACTIVE', 'REJECTED', 'SUSPENDED')),
    status_reason TEXT,
    must_change_password BOOLEAN NOT NULL DEFAULT FALSE,
    approved_by_uid UUID REFERENCES public.users(id) ON DELETE SET NULL,
    approved_by_name TEXT,
    approved_at TIMESTAMPTZ,
    rejected_by_uid UUID REFERENCES public.users(id) ON DELETE SET NULL,
    rejected_by_name TEXT,
    suspended_by_uid UUID REFERENCES public.users(id) ON DELETE SET NULL,
    suspended_by_name TEXT,
    fcm_token TEXT,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_users_org_status ON public.users (organization_id, status, active);
CREATE INDEX IF NOT EXISTS idx_users_username ON public.users (username);

CREATE TABLE IF NOT EXISTS public.access_requests (
    id TEXT PRIMARY KEY,
    user_id UUID NOT NULL UNIQUE REFERENCES public.users(id) ON DELETE CASCADE,
    username TEXT NOT NULL,
    display_name TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'PENDING_AUTHORIZATION' CHECK (status IN ('PENDING_AUTHORIZATION', 'ACTIVE', 'REJECTED', 'SUSPENDED')),
    decision_reason TEXT,
    reviewed_by_uid UUID REFERENCES public.users(id) ON DELETE SET NULL,
    reviewed_by_name TEXT,
    assigned_role TEXT CHECK (assigned_role IS NULL OR assigned_role IN ('ADMIN', 'SUPERVISOR', 'EMPLOYEE')),
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_access_requests_status ON public.access_requests (organization_id, status, updated_at DESC);

CREATE TABLE IF NOT EXISTS public.operational_settings (
    id TEXT PRIMARY KEY,
    lock_duration_seconds BIGINT NOT NULL DEFAULT 300 CHECK (lock_duration_seconds BETWEEN 60 AND 1800),
    require_photo_on_incident BOOLEAN NOT NULL DEFAULT FALSE,
    allow_admin_duplicate_override BOOLEAN NOT NULL DEFAULT TRUE,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    updated_by_uid UUID,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- ============================================================================
-- 2. WAREHOUSES (M1..M1000) & GOOGLE DRIVE METADATA (NO BLOBS IN POSTGRES)
-- ============================================================================

CREATE TABLE IF NOT EXISTS public.warehouses (
    id TEXT PRIMARY KEY,
    warehouse_number INT NOT NULL UNIQUE CHECK (warehouse_number BETWEEN 1 AND 1000),
    display_name TEXT NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id)
);

CREATE TABLE IF NOT EXISTS public.drive_folders_cache (
    folder_path TEXT PRIMARY KEY,
    drive_folder_id TEXT NOT NULL,
    parent_drive_id TEXT,
    folder_name TEXT NOT NULL,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS public.drive_files (
    id TEXT PRIMARY KEY,
    drive_file_id TEXT NOT NULL UNIQUE,
    drive_folder_id TEXT NOT NULL,
    folder_path TEXT NOT NULL,
    file_name TEXT NOT NULL,
    mime_type TEXT NOT NULL,
    byte_size BIGINT NOT NULL DEFAULT 0,
    sha256_hash TEXT NOT NULL,
    category TEXT NOT NULL CHECK (category IN ('FACTURA_PDF', 'FACTURA_XML', 'EVIDENCIA_FOTO', 'REPORTE', 'RESPALDO')),
    invoice_id TEXT,
    reception_label TEXT,
    uploaded_by_uid UUID REFERENCES public.users(id) ON DELETE SET NULL,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_drive_files_sha256 ON public.drive_files (organization_id, sha256_hash);
CREATE INDEX IF NOT EXISTS idx_drive_files_invoice ON public.drive_files (invoice_id, category);

-- ============================================================================
-- 3. MASTER CATALOG (16,000+ PRODUCTS, DELTA SYNC, SUPPLIER RULES & BARCODES)
-- ============================================================================

CREATE TABLE IF NOT EXISTS public.catalog_versions (
    id TEXT PRIMARY KEY,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    current_version BIGINT NOT NULL DEFAULT 0,
    total_products INT NOT NULL DEFAULT 0,
    active_products INT NOT NULL DEFAULT 0,
    supplier_data_version BIGINT NOT NULL DEFAULT 0,
    barcode_mappings_version BIGINT NOT NULL DEFAULT 0,
    updated_by_uid UUID,
    updated_by_name TEXT,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS public.products (
    internal_product_id TEXT PRIMARY KEY,
    product_name TEXT NOT NULL,
    original_code1 TEXT NOT NULL,
    original_code2 TEXT NOT NULL DEFAULT '',
    normalized_code1 TEXT NOT NULL,
    normalized_code2 TEXT NOT NULL DEFAULT '',
    identified_provider_code TEXT,
    identified_barcode TEXT,
    identified_barcode_format TEXT,
    code_classification_note TEXT,
    additional_equivalences JSONB NOT NULL DEFAULT '[]'::jsonb,
    normalized_all_codes JSONB NOT NULL DEFAULT '[]'::jsonb,
    search_tokens JSONB NOT NULL DEFAULT '[]'::jsonb,
    unit_of_measure TEXT NOT NULL DEFAULT 'PZA',
    presentation TEXT,
    supplier_name TEXT,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    has_corrupted_code BOOLEAN NOT NULL DEFAULT FALSE,
    corruption_note TEXT,
    import_batch_id TEXT,
    modification_count BIGINT NOT NULL DEFAULT 0,
    sync_version BIGINT NOT NULL DEFAULT 1,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    deleted_at TIMESTAMPTZ
);

CREATE INDEX IF NOT EXISTS idx_products_sync_version ON public.products (organization_id, sync_version, internal_product_id);
CREATE INDEX IF NOT EXISTS idx_products_active_name ON public.products (organization_id, active, product_name);
CREATE INDEX IF NOT EXISTS idx_products_norm_code1 ON public.products (normalized_code1);
CREATE INDEX IF NOT EXISTS idx_products_norm_code2 ON public.products (normalized_code2);
CREATE INDEX IF NOT EXISTS idx_products_all_codes_gin ON public.products USING GIN (normalized_all_codes);
CREATE INDEX IF NOT EXISTS idx_products_name_trgm ON public.products USING GIN (product_name gin_trgm_ops);

CREATE TABLE IF NOT EXISTS public.product_code_index (
    code_key TEXT PRIMARY KEY,
    normalized_code TEXT NOT NULL,
    raw_code TEXT NOT NULL,
    internal_product_id TEXT NOT NULL REFERENCES public.products(internal_product_id) ON DELETE CASCADE,
    code_kind TEXT NOT NULL DEFAULT 'AMBIGUOUS',
    barcode_format TEXT,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_pci_norm_code ON public.product_code_index (normalized_code, active);
CREATE INDEX IF NOT EXISTS idx_pci_product ON public.product_code_index (internal_product_id);

CREATE TABLE IF NOT EXISTS public.product_modification_logs (
    id TEXT PRIMARY KEY,
    internal_product_id TEXT NOT NULL REFERENCES public.products(internal_product_id) ON DELETE CASCADE,
    action TEXT NOT NULL,
    summary TEXT NOT NULL,
    actor_uid UUID,
    actor_name TEXT NOT NULL,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_prod_mod_logs_prod ON public.product_modification_logs (internal_product_id, created_at DESC);

CREATE TABLE IF NOT EXISTS public.inventory_import_batches (
    id TEXT PRIMARY KEY,
    file_name TEXT NOT NULL,
    sheet_name TEXT,
    file_format TEXT NOT NULL,
    total_rows_read BIGINT NOT NULL DEFAULT 0,
    valid_rows BIGINT NOT NULL DEFAULT 0,
    inserted_count BIGINT NOT NULL DEFAULT 0,
    updated_count BIGINT NOT NULL DEFAULT 0,
    duplicate_count BIGINT NOT NULL DEFAULT 0,
    conflict_count BIGINT NOT NULL DEFAULT 0,
    incomplete_count BIGINT NOT NULL DEFAULT 0,
    needs_review_count BIGINT NOT NULL DEFAULT 0,
    imported_by_uid UUID,
    imported_by_name TEXT NOT NULL,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS public.supplier_mappings (
    id TEXT PRIMARY KEY,
    supplier_key TEXT NOT NULL,
    supplier_rfc TEXT,
    supplier_name TEXT NOT NULL,
    provider_code TEXT NOT NULL,
    normalized_provider_code TEXT NOT NULL,
    internal_product_id TEXT NOT NULL,
    master_product_name TEXT NOT NULL,
    confirmed_by_uid UUID,
    confirmed_by_name TEXT NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_smap_lookup ON public.supplier_mappings (normalized_provider_code, active);

CREATE TABLE IF NOT EXISTS public.supplier_parsing_rules (
    id TEXT PRIMARY KEY,
    supplier_rfc TEXT NOT NULL,
    supplier_name TEXT NOT NULL,
    template_id TEXT NOT NULL DEFAULT 'v1',
    format_version BIGINT NOT NULL DEFAULT 1,
    code_placement TEXT NOT NULL DEFAULT 'COLUMN',
    separator TEXT,
    code_regex TEXT,
    code_column_index BIGINT,
    quantity_column_index BIGINT,
    unit_column_index BIGINT,
    description_column_index BIGINT,
    header_markers JSONB NOT NULL DEFAULT '[]'::jsonb,
    date_format_hint TEXT,
    folio_marker TEXT,
    ignored_line_keywords JSONB NOT NULL DEFAULT '[]'::jsonb,
    layout_signature TEXT,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    prefers_xml_no_identificacion BOOLEAN NOT NULL DEFAULT TRUE,
    updated_by_uid UUID,
    updated_by_name TEXT NOT NULL,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS public.barcode_mappings (
    id TEXT PRIMARY KEY,
    barcode TEXT NOT NULL,
    barcode_format TEXT,
    internal_code TEXT NOT NULL,
    internal_product_id TEXT,
    product_description TEXT NOT NULL,
    supplier_name TEXT,
    supplier_rfc TEXT,
    unit_of_measure TEXT,
    presentation TEXT,
    verified_by_uid UUID,
    verified_by_name TEXT NOT NULL,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_barcode_mappings_code ON public.barcode_mappings (barcode);

-- ============================================================================
-- 4. RECEPTION WORKFLOW: INVOICES, ITEMS, LOCKS, MOVEMENTS, INCIDENTS & PHOTOS
-- ============================================================================

CREATE TABLE IF NOT EXISTS public.invoices (
    id TEXT PRIMARY KEY,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    folio TEXT NOT NULL,
    serie TEXT,
    supplier_name TEXT NOT NULL,
    supplier_rfc TEXT,
    invoice_date TEXT NOT NULL,
    fiscal_uuid TEXT,
    source_type TEXT NOT NULL DEFAULT 'PDF',
    file_sha256 TEXT NOT NULL DEFAULT '',
    xml_sha256 TEXT,
    pdf_file_name TEXT,
    xml_file_name TEXT,
    local_pdf_path TEXT,
    storage_pdf_path TEXT,
    storage_xml_path TEXT,
    drive_pdf_file_id TEXT REFERENCES public.drive_files(id) ON DELETE SET NULL,
    drive_xml_file_id TEXT REFERENCES public.drive_files(id) ON DELETE SET NULL,
    import_audit_summary TEXT,
    page_count BIGINT NOT NULL DEFAULT 1,
    status TEXT NOT NULL DEFAULT 'PENDING_RECEPTION',
    total_codes BIGINT NOT NULL DEFAULT 0,
    total_expected_pieces BIGINT NOT NULL DEFAULT 0,
    reviewed_codes BIGINT NOT NULL DEFAULT 0,
    partial_codes BIGINT NOT NULL DEFAULT 0,
    correct_codes BIGINT NOT NULL DEFAULT 0,
    shortage_codes BIGINT NOT NULL DEFAULT 0,
    overage_codes BIGINT NOT NULL DEFAULT 0,
    discrepancy_codes BIGINT NOT NULL DEFAULT 0,
    pending_codes BIGINT NOT NULL DEFAULT 0,
    total_received_pieces BIGINT NOT NULL DEFAULT 0,
    total_shortage_pieces BIGINT NOT NULL DEFAULT 0,
    total_overage_pieces BIGINT NOT NULL DEFAULT 0,
    total_shelf_pieces BIGINT NOT NULL DEFAULT 0,
    total_warehouse_pieces BIGINT NOT NULL DEFAULT 0,
    movement_count BIGINT NOT NULL DEFAULT 0,
    participant_uids JSONB NOT NULL DEFAULT '[]'::jsonb,
    participant_names JSONB NOT NULL DEFAULT '[]'::jsonb,
    started_at TIMESTAMPTZ,
    closed_at TIMESTAMPTZ,
    closed_by_uid UUID,
    closed_by_name TEXT,
    closure_notes TEXT,
    reopen_count BIGINT NOT NULL DEFAULT 0,
    created_by_uid UUID,
    created_by_name TEXT NOT NULL DEFAULT '',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_invoices_status_created ON public.invoices (organization_id, status, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_invoices_sha256 ON public.invoices (organization_id, file_sha256);
CREATE INDEX IF NOT EXISTS idx_invoices_fiscal_uuid ON public.invoices (organization_id, fiscal_uuid);

CREATE TABLE IF NOT EXISTS public.invoice_documents (
    id TEXT PRIMARY KEY,
    invoice_id TEXT NOT NULL REFERENCES public.invoices(id) ON DELETE CASCADE,
    doc_kind TEXT NOT NULL CHECK (doc_kind IN ('PDF', 'XML')),
    drive_file_id TEXT REFERENCES public.drive_files(id) ON DELETE SET NULL,
    storage_path TEXT NOT NULL,
    sha256_hash TEXT NOT NULL,
    file_name TEXT NOT NULL,
    byte_size BIGINT NOT NULL DEFAULT 0,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS public.invoice_items (
    id TEXT PRIMARY KEY,
    invoice_id TEXT NOT NULL REFERENCES public.invoices(id) ON DELETE CASCADE,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    line_number BIGINT NOT NULL DEFAULT 1,
    source_page BIGINT NOT NULL DEFAULT 1,
    product_code TEXT NOT NULL DEFAULT '',
    alternative_codes JSONB NOT NULL DEFAULT '[]'::jsonb,
    scanned_barcode TEXT,
    sat_clave_prod_serv TEXT,
    sat_clave_unidad TEXT,
    description TEXT NOT NULL DEFAULT '',
    unit_of_measure TEXT,
    original_invoice_quantity BIGINT,
    original_invoice_unit TEXT,
    conversion_factor BIGINT NOT NULL DEFAULT 1,
    conversion_validated_by_uid UUID,
    conversion_validated_by_name TEXT,
    expected_quantity BIGINT NOT NULL DEFAULT 0,
    doubtful_data BOOLEAN NOT NULL DEFAULT FALSE,
    doubtful_reason TEXT,
    consolidated_count BIGINT NOT NULL DEFAULT 1,
    internal_product_id TEXT,
    matched_product_name TEXT,
    catalog_code1 TEXT,
    catalog_code2 TEXT,
    association_status TEXT NOT NULL DEFAULT 'PENDING',
    association_justification TEXT,
    association_override_by_uid UUID,
    association_override_by_name TEXT,
    association_override_reason TEXT,
    excluded_non_inventory BOOLEAN NOT NULL DEFAULT FALSE,
    exclusion_reason TEXT,
    status TEXT NOT NULL DEFAULT 'PENDING',
    received_quantity BIGINT,
    shelf_quantity BIGINT,
    warehouse_quantity BIGINT,
    difference BIGINT,
    movement_count BIGINT NOT NULL DEFAULT 0,
    zero_confirmed BOOLEAN NOT NULL DEFAULT FALSE,
    counted_by_uid UUID,
    counted_by_name TEXT,
    counted_at TIMESTAMPTZ,
    observations TEXT,
    evidence_photo_uri TEXT,
    warehouse_summary TEXT,
    locked_by_uid UUID,
    locked_by_name TEXT,
    lock_session_id TEXT,
    lock_expires_at_epoch_ms BIGINT,
    last_operation_id TEXT,
    version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_invoice_items_inv_line ON public.invoice_items (invoice_id, line_number);

CREATE TABLE IF NOT EXISTS public.count_locks (
    id TEXT PRIMARY KEY,
    invoice_id TEXT NOT NULL REFERENCES public.invoices(id) ON DELETE CASCADE,
    item_id TEXT NOT NULL REFERENCES public.invoice_items(id) ON DELETE CASCADE,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    locked_by_uid UUID NOT NULL,
    locked_by_name TEXT NOT NULL,
    session_id TEXT NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    expires_at_epoch_ms BIGINT NOT NULL,
    acquired_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (invoice_id, item_id)
);

CREATE TABLE IF NOT EXISTS public.reception_participants (
    id TEXT PRIMARY KEY,
    invoice_id TEXT NOT NULL REFERENCES public.invoices(id) ON DELETE CASCADE,
    user_id UUID NOT NULL,
    display_name TEXT NOT NULL,
    role TEXT NOT NULL DEFAULT 'EMPLOYEE',
    status TEXT NOT NULL DEFAULT 'ACTIVE',
    movement_count BIGINT NOT NULL DEFAULT 0,
    distinct_items_count BIGINT NOT NULL DEFAULT 0,
    total_received_pieces BIGINT NOT NULL DEFAULT 0,
    total_shelf_pieces BIGINT NOT NULL DEFAULT 0,
    total_warehouse_pieces BIGINT NOT NULL DEFAULT 0,
    resolved_by_uid UUID,
    resolved_by_name TEXT,
    resolution_note TEXT,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    started_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    finished_at TIMESTAMPTZ,
    reactivated_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (invoice_id, user_id)
);

CREATE TABLE IF NOT EXISTS public.reception_movements (
    id TEXT PRIMARY KEY,
    operation_id TEXT NOT NULL UNIQUE,
    invoice_id TEXT NOT NULL REFERENCES public.invoices(id) ON DELETE CASCADE,
    invoice_folio TEXT NOT NULL,
    item_id TEXT NOT NULL REFERENCES public.invoice_items(id) ON DELETE CASCADE,
    internal_product_id TEXT,
    provider_code TEXT NOT NULL,
    catalog_code1 TEXT,
    catalog_code2 TEXT,
    invoice_description TEXT NOT NULL,
    master_product_name TEXT,
    expected_invoice_quantity BIGINT NOT NULL DEFAULT 0,
    received_quantity BIGINT NOT NULL DEFAULT 0,
    shelf_quantity BIGINT NOT NULL DEFAULT 0,
    warehouse_quantity BIGINT NOT NULL DEFAULT 0,
    allocations JSONB NOT NULL DEFAULT '[]'::jsonb,
    warehouse_ids JSONB NOT NULL DEFAULT '[]'::jsonb,
    evidence_photo_ids JSONB NOT NULL DEFAULT '[]'::jsonb,
    box_or_lot_id TEXT,
    employee_uid UUID NOT NULL,
    employee_name TEXT NOT NULL,
    received_at_device_ms BIGINT NOT NULL DEFAULT 0,
    accommodated_at_device_ms BIGINT NOT NULL DEFAULT 0,
    record_type TEXT NOT NULL DEFAULT 'PARTIAL_RECEPTION',
    observations TEXT,
    authorized_by_uid UUID,
    authorized_by_name TEXT,
    status TEXT NOT NULL DEFAULT 'CONFIRMED',
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_movements_inv_created ON public.reception_movements (invoice_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_movements_product ON public.reception_movements (internal_product_id, provider_code);
CREATE INDEX IF NOT EXISTS idx_movements_warehouses ON public.reception_movements USING GIN (warehouse_ids);

CREATE TABLE IF NOT EXISTS public.reception_allocations (
    id TEXT PRIMARY KEY,
    movement_id TEXT NOT NULL REFERENCES public.reception_movements(id) ON DELETE CASCADE,
    invoice_id TEXT NOT NULL REFERENCES public.invoices(id) ON DELETE CASCADE,
    item_id TEXT NOT NULL REFERENCES public.invoice_items(id) ON DELETE CASCADE,
    warehouse_id TEXT NOT NULL,
    warehouse_name TEXT NOT NULL,
    quantity BIGINT NOT NULL DEFAULT 0,
    box_or_lot_id TEXT,
    evidence_photo_id TEXT,
    evidence_storage_path TEXT,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_allocations_warehouse ON public.reception_allocations (warehouse_id, created_at DESC);

CREATE TABLE IF NOT EXISTS public.physical_lot_reservations (
    id TEXT PRIMARY KEY,
    invoice_id TEXT NOT NULL REFERENCES public.invoices(id) ON DELETE CASCADE,
    item_id TEXT NOT NULL REFERENCES public.invoice_items(id) ON DELETE CASCADE,
    lot_key TEXT NOT NULL,
    raw_lot_label TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'IN_PROCESS',
    reserved_by_uid UUID NOT NULL,
    reserved_by_name TEXT NOT NULL,
    operation_id TEXT,
    quantity BIGINT NOT NULL DEFAULT 0,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS public.evidence_photos (
    id TEXT PRIMARY KEY,
    photo_id TEXT NOT NULL,
    invoice_id TEXT NOT NULL REFERENCES public.invoices(id) ON DELETE CASCADE,
    item_id TEXT NOT NULL,
    movement_id TEXT NOT NULL,
    product_code TEXT NOT NULL,
    internal_product_id TEXT,
    warehouse_id TEXT NOT NULL,
    box_or_lot_id TEXT,
    stored_quantity BIGINT NOT NULL DEFAULT 0,
    employee_uid UUID NOT NULL,
    employee_name TEXT NOT NULL,
    storage_path TEXT NOT NULL,
    drive_file_id TEXT REFERENCES public.drive_files(id) ON DELETE SET NULL,
    sha256_hash TEXT,
    thumbnail_storage_path TEXT,
    local_preview_path TEXT,
    compressed_bytes BIGINT NOT NULL DEFAULT 0,
    width_px BIGINT NOT NULL DEFAULT 0,
    height_px BIGINT NOT NULL DEFAULT 0,
    legibility_exception_used BOOLEAN NOT NULL DEFAULT FALSE,
    reused_from_photo_id TEXT,
    status TEXT NOT NULL DEFAULT 'CONFIRMED',
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_evidence_invoice ON public.evidence_photos (invoice_id, created_at DESC);

CREATE TABLE IF NOT EXISTS public.incidents (
    id TEXT PRIMARY KEY,
    invoice_id TEXT NOT NULL REFERENCES public.invoices(id) ON DELETE CASCADE,
    invoice_folio TEXT NOT NULL,
    item_id TEXT,
    movement_id TEXT,
    product_code TEXT NOT NULL DEFAULT '',
    product_description TEXT,
    incident_type TEXT NOT NULL,
    category TEXT NOT NULL DEFAULT 'SUPPLIER_VARIANCE',
    status TEXT NOT NULL DEFAULT 'OPEN',
    expected_quantity BIGINT,
    reported_quantity BIGINT,
    proposed_received_quantity BIGINT,
    proposed_shelf_quantity BIGINT,
    proposed_warehouse_quantity BIGINT,
    reason TEXT NOT NULL DEFAULT '',
    evidence_photo_uri TEXT,
    reported_by_uid UUID,
    reported_by_name TEXT NOT NULL DEFAULT '',
    resolved_by_uid UUID,
    resolved_by_name TEXT,
    resolution_note TEXT,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_incidents_invoice_status ON public.incidents (invoice_id, status, created_at DESC);

CREATE TABLE IF NOT EXISTS public.notifications (
    id TEXT PRIMARY KEY,
    target_role TEXT NOT NULL DEFAULT 'ADMIN',
    target_uid UUID,
    type TEXT NOT NULL,
    title TEXT NOT NULL,
    body TEXT NOT NULL,
    reference_collection TEXT NOT NULL DEFAULT '',
    reference_id TEXT NOT NULL DEFAULT '',
    read_by_uids JSONB NOT NULL DEFAULT '[]'::jsonb,
    created_by_uid UUID,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS public.audit_logs (
    id TEXT PRIMARY KEY,
    action TEXT NOT NULL,
    actor_uid UUID,
    actor_name TEXT NOT NULL,
    actor_role TEXT NOT NULL,
    target_collection TEXT NOT NULL,
    target_id TEXT NOT NULL,
    summary TEXT NOT NULL,
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_audit_logs_created ON public.audit_logs (organization_id, created_at DESC);

CREATE TABLE IF NOT EXISTS public.operation_ids (
    operation_id TEXT PRIMARY KEY,
    op_type TEXT NOT NULL,
    actor_uid UUID NOT NULL,
    invoice_id TEXT,
    result_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS public.backup_manifests (
    id TEXT PRIMARY KEY,
    drive_file_id TEXT REFERENCES public.drive_files(id) ON DELETE SET NULL,
    file_name TEXT NOT NULL,
    sha256_hash TEXT NOT NULL,
    byte_size BIGINT NOT NULL DEFAULT 0,
    row_counts JSONB NOT NULL DEFAULT '{}'::jsonb,
    triggered_by_uid UUID,
    triggered_by_source TEXT NOT NULL DEFAULT 'ADMIN',
    organization_id TEXT NOT NULL DEFAULT 'matherram' REFERENCES public.organizations(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- ============================================================================
-- 5. SECURITY HELPER FUNCTIONS FOR RLS (ZERO-TRUST)
-- ============================================================================

CREATE OR REPLACE FUNCTION public.current_staff_active()
RETURNS BOOLEAN
LANGUAGE SQL
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
    SELECT EXISTS (
        SELECT 1
        FROM public.users u
        WHERE u.id = auth.uid()
          AND u.active = TRUE
          AND u.status = 'ACTIVE'
    );
$$;

CREATE OR REPLACE FUNCTION public.current_staff_role()
RETURNS TEXT
LANGUAGE SQL
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
    SELECT u.role
    FROM public.users u
    WHERE u.id = auth.uid()
      AND u.active = TRUE
      AND u.status = 'ACTIVE'
    LIMIT 1;
$$;

CREATE OR REPLACE FUNCTION public.current_staff_is_admin()
RETURNS BOOLEAN
LANGUAGE SQL
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
    SELECT public.current_staff_role() = 'ADMIN';
$$;

CREATE OR REPLACE FUNCTION public.current_staff_is_supervisor_or_admin()
RETURNS BOOLEAN
LANGUAGE SQL
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
    SELECT public.current_staff_role() IN ('ADMIN', 'SUPERVISOR');
$$;

-- ============================================================================
-- 6. ATOMIC SERVER-SIDE PL/PGSQL RPCS
-- ============================================================================

CREATE OR REPLACE FUNCTION public.fn_register_access_request(
    p_username TEXT,
    p_display_name TEXT
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_uid UUID := auth.uid();
    v_clean_username TEXT := LOWER(REGEXP_REPLACE(TRIM(p_username), '\s+', '', 'g'));
    v_clean_name TEXT := TRIM(p_display_name);
    v_admin_count INT := 0;
    v_existing public.users%ROWTYPE;
    v_result public.users%ROWTYPE;
BEGIN
    IF v_uid IS NULL THEN
        RAISE EXCEPTION 'Sesión no autenticada.';
    END IF;
    IF v_clean_username !~ '^[a-z0-9._-]{3,32}$' THEN
        RAISE EXCEPTION 'Formato de usuario inválido.';
    END IF;
    IF LENGTH(v_clean_name) < 2 THEN
        RAISE EXCEPTION 'El nombre debe tener al menos 2 caracteres.';
    END IF;

    PERFORM pg_advisory_xact_lock(hashtext('matherram_bootstrap_admin'));

    SELECT * INTO v_existing FROM public.users WHERE id = v_uid;
    IF FOUND THEN
        RETURN to_jsonb(v_existing);
    END IF;

    SELECT COUNT(*) INTO v_admin_count
    FROM public.users
    WHERE organization_id = 'matherram' AND role = 'ADMIN' AND active = TRUE AND status = 'ACTIVE';

    IF v_admin_count = 0 THEN
        INSERT INTO public.users (
            id, username, display_name, role, active, status, must_change_password,
            approved_by_uid, approved_by_name, approved_at, organization_id
        ) VALUES (
            v_uid, v_clean_username, v_clean_name, 'ADMIN', TRUE, 'ACTIVE', FALSE,
            v_uid, v_clean_name, NOW(), 'matherram'
        )
        RETURNING * INTO v_result;

        INSERT INTO public.audit_logs (
            id, action, actor_uid, actor_name, actor_role, target_collection, target_id, summary, organization_id
        ) VALUES (
            'aud_' || replace(gen_random_uuid()::text, '-', ''),
            'ADMIN_BOOTSTRAP', v_uid, v_clean_name, 'ADMIN', 'users', v_uid::text,
            'Primer administrador MATHERRAM inicializado: @' || v_clean_username, 'matherram'
        );
        RETURN to_jsonb(v_result);
    ELSE
        INSERT INTO public.users (
            id, username, display_name, role, active, status, must_change_password, organization_id
        ) VALUES (
            v_uid, v_clean_username, v_clean_name, 'EMPLOYEE', FALSE, 'PENDING_AUTHORIZATION', FALSE, 'matherram'
        )
        RETURNING * INTO v_result;

        INSERT INTO public.access_requests (
            id, user_id, username, display_name, status, organization_id
        ) VALUES (
            v_uid::text, v_uid, v_clean_username, v_clean_name, 'PENDING_AUTHORIZATION', 'matherram'
        )
        ON CONFLICT (user_id) DO UPDATE SET
            username = EXCLUDED.username,
            display_name = EXCLUDED.display_name,
            status = 'PENDING_AUTHORIZATION',
            updated_at = NOW();

        INSERT INTO public.notifications (
            id, target_role, type, title, body, reference_collection, reference_id, created_by_uid, organization_id
        ) VALUES (
            'notif_' || replace(gen_random_uuid()::text, '-', ''),
            'ADMIN', 'ACCESS_REQUEST',
            'Nueva solicitud de acceso',
            v_clean_name || ' (@' || v_clean_username || ') solicita autorización para ingresar.',
            'access_requests', v_uid::text, v_uid, 'matherram'
        );

        RETURN to_jsonb(v_result);
    END IF;
END;
$$;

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
    v_role TEXT := COALESCE(NULLIF(TRIM(p_role), ''), 'EMPLOYEE');
BEGIN
    IF NOT public.current_staff_is_admin() THEN
        RAISE EXCEPTION 'Solo un Administrador puede autorizar cuentas.';
    END IF;
    IF v_role NOT IN ('ADMIN', 'SUPERVISOR', 'EMPLOYEE') THEN
        RAISE EXCEPTION 'Rol inválido.';
    END IF;

    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid();

    UPDATE public.users
    SET role = v_role,
        active = TRUE,
        status = 'ACTIVE',
        status_reason = NULLIF(TRIM(p_note), ''),
        approved_by_uid = v_actor.id,
        approved_by_name = v_actor.display_name,
        approved_at = NOW(),
        updated_at = NOW()
    WHERE id = p_target_user_id
    RETURNING * INTO v_target;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Usuario no encontrado.';
    END IF;

    UPDATE public.access_requests
    SET status = 'ACTIVE',
        assigned_role = v_role,
        decision_reason = NULLIF(TRIM(p_note), ''),
        reviewed_by_uid = v_actor.id,
        reviewed_by_name = v_actor.display_name,
        updated_at = NOW()
    WHERE user_id = p_target_user_id;

    INSERT INTO public.notifications (
        id, target_role, target_uid, type, title, body, reference_collection, reference_id, created_by_uid, organization_id
    ) VALUES (
        'notif_' || replace(gen_random_uuid()::text, '-', ''),
        'USER', p_target_user_id, 'ACCOUNT_APPROVED',
        'Cuenta autorizada',
        'Tu acceso en MATHERRAM fue autorizado con rol ' || v_role || '.',
        'users', p_target_user_id::text, v_actor.id, v_target.organization_id
    );

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id, summary, organization_id
    ) VALUES (
        'aud_' || replace(gen_random_uuid()::text, '-', ''),
        'ACCESS_REQUEST_APPROVED', v_actor.id, v_actor.display_name, v_actor.role,
        'users', p_target_user_id::text,
        'Autorizó acceso de @' || v_target.username || ' con rol ' || v_role, v_target.organization_id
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
    IF NOT public.current_staff_is_admin() THEN
        RAISE EXCEPTION 'Solo un Administrador puede rechazar solicitudes.';
    END IF;
    IF LENGTH(TRIM(COALESCE(p_reason, ''))) < 4 THEN
        RAISE EXCEPTION 'Debes especificar el motivo del rechazo.';
    END IF;

    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid();

    UPDATE public.users
    SET active = FALSE,
        status = 'REJECTED',
        status_reason = TRIM(p_reason),
        rejected_by_uid = v_actor.id,
        rejected_by_name = v_actor.display_name,
        updated_at = NOW()
    WHERE id = p_target_user_id
    RETURNING * INTO v_target;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Usuario no encontrado.';
    END IF;

    UPDATE public.access_requests
    SET status = 'REJECTED',
        decision_reason = TRIM(p_reason),
        reviewed_by_uid = v_actor.id,
        reviewed_by_name = v_actor.display_name,
        updated_at = NOW()
    WHERE user_id = p_target_user_id;

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id, summary, organization_id
    ) VALUES (
        'aud_' || replace(gen_random_uuid()::text, '-', ''),
        'ACCESS_REQUEST_REJECTED', v_actor.id, v_actor.display_name, v_actor.role,
        'users', p_target_user_id::text,
        'Rechazó solicitud de @' || v_target.username || ': ' || TRIM(p_reason), v_target.organization_id
    );

    RETURN to_jsonb(v_target);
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
BEGIN
    IF NOT public.current_staff_is_supervisor_or_admin() THEN
        RAISE EXCEPTION 'Permiso denegado: solo Supervisor o Administrador pueden actualizar el catálogo.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid();

    UPDATE public.catalog_versions
    SET current_version = current_version + 1,
        updated_by_uid = v_actor.id,
        updated_by_name = v_actor.display_name,
        updated_at = NOW()
    WHERE id = 'matherram_main'
    RETURNING current_version INTO v_next_version;

    IF v_next_version IS NULL THEN
        INSERT INTO public.catalog_versions (id, organization_id, current_version, updated_by_uid, updated_by_name)
        VALUES ('matherram_main', 'matherram', 1, v_actor.id, v_actor.display_name)
        RETURNING current_version INTO v_next_version;
    END IF;

    FOR v_elem IN SELECT * FROM jsonb_array_elements(COALESCE(p_batch, '[]'::jsonb))
    LOOP
        v_id := v_elem->>'internal_product_id';
        SELECT EXISTS(SELECT 1 FROM public.products WHERE internal_product_id = v_id) INTO v_existed;
        IF v_existed THEN v_updated := v_updated + 1; ELSE v_inserted := v_inserted + 1; END IF;

        INSERT INTO public.products (
            internal_product_id, product_name, original_code1, original_code2,
            normalized_code1, normalized_code2, identified_provider_code, identified_barcode,
            identified_barcode_format, code_classification_note, additional_equivalences,
            normalized_all_codes, search_tokens, unit_of_measure, presentation, supplier_name,
            active, has_corrupted_code, corruption_note, import_batch_id, modification_count,
            sync_version, organization_id, updated_at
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
            COALESCE(v_elem->'normalized_all_codes', '[]'::jsonb),
            COALESCE(v_elem->'search_tokens', '[]'::jsonb),
            COALESCE(NULLIF(v_elem->>'unit_of_measure', ''), 'PZA'),
            v_elem->>'presentation',
            v_elem->>'supplier_name',
            COALESCE((v_elem->>'active')::boolean, TRUE),
            COALESCE((v_elem->>'has_corrupted_code')::boolean, FALSE),
            v_elem->>'corruption_note',
            COALESCE(NULLIF(v_elem->>'import_batch_id', ''), v_batch_id),
            COALESCE((v_elem->>'modification_count')::bigint, 0),
            v_next_version,
            'matherram',
            NOW()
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
            normalized_all_codes = EXCLUDED.normalized_all_codes,
            search_tokens = EXCLUDED.search_tokens,
            unit_of_measure = EXCLUDED.unit_of_measure,
            presentation = EXCLUDED.presentation,
            supplier_name = EXCLUDED.supplier_name,
            active = EXCLUDED.active,
            has_corrupted_code = EXCLUDED.has_corrupted_code,
            corruption_note = EXCLUDED.corruption_note,
            import_batch_id = EXCLUDED.import_batch_id,
            modification_count = public.products.modification_count + 1,
            sync_version = v_next_version,
            updated_at = NOW();
    END LOOP;

    SELECT COUNT(*), COUNT(*) FILTER (WHERE active = TRUE)
    INTO v_total_count, v_active_count
    FROM public.products
    WHERE organization_id = 'matherram';

    UPDATE public.catalog_versions
    SET total_products = v_total_count,
        active_products = v_active_count,
        updated_at = NOW()
    WHERE id = 'matherram_main';

    IF COALESCE(TRIM(p_file_name), '') <> '' THEN
        INSERT INTO public.inventory_import_batches (
            id, file_name, sheet_name, file_format, total_rows_read, valid_rows,
            inserted_count, updated_count, duplicate_count, conflict_count,
            incomplete_count, needs_review_count, imported_by_uid, imported_by_name, organization_id
        ) VALUES (
            v_batch_id, p_file_name, p_sheet_name, p_file_format, p_total_rows, p_valid_rows,
            v_inserted, v_updated, p_duplicate_count, p_conflict_count,
            p_incomplete_count, p_needs_review_count, v_actor.id, v_actor.display_name, 'matherram'
        );
    END IF;

    RETURN jsonb_build_object(
        'batch_id', v_batch_id,
        'sync_version', v_next_version,
        'inserted_count', v_inserted,
        'updated_count', v_updated,
        'total_products', v_total_count,
        'active_products', v_active_count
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
    v_meta public.catalog_versions%ROWTYPE;
    v_items JSONB;
BEGIN
    IF NOT public.current_staff_active() THEN
        RAISE EXCEPTION 'Permiso denegado: cuenta no operativa.';
    END IF;

    SELECT * INTO v_meta FROM public.catalog_versions WHERE id = 'matherram_main';

    SELECT COALESCE(jsonb_agg(to_jsonb(p)), '[]'::jsonb)
    INTO v_items
    FROM (
        SELECT *
        FROM public.products
        WHERE organization_id = 'matherram'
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

CREATE OR REPLACE FUNCTION public.fn_recompute_invoice_totals(p_invoice_id TEXT)
RETURNS VOID
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_total_codes BIGINT := 0;
    v_total_expected BIGINT := 0;
    v_reviewed BIGINT := 0;
    v_partial BIGINT := 0;
    v_correct BIGINT := 0;
    v_shortage BIGINT := 0;
    v_overage BIGINT := 0;
    v_discrepancy BIGINT := 0;
    v_pending BIGINT := 0;
    v_total_received BIGINT := 0;
    v_total_shortage BIGINT := 0;
    v_total_overage BIGINT := 0;
    v_total_shelf BIGINT := 0;
    v_total_warehouse BIGINT := 0;
    v_movement_count BIGINT := 0;
    v_participant_uids JSONB := '[]'::jsonb;
    v_participant_names JSONB := '[]'::jsonb;
    v_inv_status TEXT;
    v_next_status TEXT;
BEGIN
    SELECT status INTO v_inv_status FROM public.invoices WHERE id = p_invoice_id;
    IF NOT FOUND THEN RETURN; END IF;

    SELECT
        COUNT(*) FILTER (WHERE excluded_non_inventory = FALSE),
        COALESCE(SUM(expected_quantity) FILTER (WHERE excluded_non_inventory = FALSE), 0),
        COUNT(*) FILTER (WHERE excluded_non_inventory = FALSE AND status IN ('EXACT', 'DISCREPANCY')),
        COUNT(*) FILTER (WHERE excluded_non_inventory = FALSE AND status = 'PARTIAL'),
        COUNT(*) FILTER (WHERE excluded_non_inventory = FALSE AND status = 'EXACT'),
        COUNT(*) FILTER (WHERE excluded_non_inventory = FALSE AND status = 'DISCREPANCY' AND COALESCE(difference, 0) < 0),
        COUNT(*) FILTER (WHERE excluded_non_inventory = FALSE AND status = 'DISCREPANCY' AND COALESCE(difference, 0) > 0),
        COUNT(*) FILTER (WHERE excluded_non_inventory = FALSE AND status = 'DISCREPANCY'),
        COUNT(*) FILTER (WHERE excluded_non_inventory = FALSE AND status IN ('PENDING', 'IN_REVIEW')),
        COALESCE(SUM(COALESCE(received_quantity, 0)) FILTER (WHERE excluded_non_inventory = FALSE), 0),
        COALESCE(SUM(CASE WHEN status = 'DISCREPANCY' AND COALESCE(difference, 0) < 0 THEN ABS(difference) ELSE 0 END) FILTER (WHERE excluded_non_inventory = FALSE), 0),
        COALESCE(SUM(CASE WHEN status = 'DISCREPANCY' AND COALESCE(difference, 0) > 0 THEN difference ELSE 0 END) FILTER (WHERE excluded_non_inventory = FALSE), 0),
        COALESCE(SUM(COALESCE(shelf_quantity, 0)) FILTER (WHERE excluded_non_inventory = FALSE), 0),
        COALESCE(SUM(COALESCE(warehouse_quantity, 0)) FILTER (WHERE excluded_non_inventory = FALSE), 0),
        COALESCE(SUM(movement_count), 0)
    INTO
        v_total_codes, v_total_expected, v_reviewed, v_partial, v_correct,
        v_shortage, v_overage, v_discrepancy, v_pending, v_total_received,
        v_total_shortage, v_total_overage, v_total_shelf, v_total_warehouse, v_movement_count
    FROM public.invoice_items
    WHERE invoice_id = p_invoice_id;

    SELECT
        COALESCE(jsonb_agg(user_id::text ORDER BY started_at), '[]'::jsonb),
        COALESCE(jsonb_agg(display_name ORDER BY started_at), '[]'::jsonb)
    INTO v_participant_uids, v_participant_names
    FROM public.reception_participants
    WHERE invoice_id = p_invoice_id;

    v_next_status := v_inv_status;
    IF v_inv_status IN ('PENDING_RECEPTION', 'IN_PROGRESS', 'PENDING_CLOSURE') THEN
        IF v_total_codes > 0 AND v_pending = 0 AND v_partial = 0 THEN
            v_next_status := 'PENDING_CLOSURE';
        ELSIF v_movement_count > 0 OR v_reviewed > 0 OR v_partial > 0 THEN
            v_next_status := 'IN_PROGRESS';
        END IF;
    END IF;

    UPDATE public.invoices
    SET status = v_next_status,
        total_codes = v_total_codes,
        total_expected_pieces = v_total_expected,
        reviewed_codes = v_reviewed,
        partial_codes = v_partial,
        correct_codes = v_correct,
        shortage_codes = v_shortage,
        overage_codes = v_overage,
        discrepancy_codes = v_discrepancy,
        pending_codes = v_pending,
        total_received_pieces = v_total_received,
        total_shortage_pieces = v_total_shortage,
        total_overage_pieces = v_total_overage,
        total_shelf_pieces = v_total_shelf,
        total_warehouse_pieces = v_total_warehouse,
        movement_count = v_movement_count,
        participant_uids = v_participant_uids,
        participant_names = v_participant_names,
        started_at = COALESCE(started_at, CASE WHEN v_movement_count > 0 THEN NOW() ELSE NULL END),
        updated_at = NOW()
    WHERE id = p_invoice_id;
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_record_reception_movement(
    p_operation_id TEXT,
    p_invoice_id TEXT,
    p_item_id TEXT,
    p_received_delta BIGINT,
    p_shelf_delta BIGINT,
    p_warehouse_delta BIGINT,
    p_allocations JSONB DEFAULT '[]'::jsonb,
    p_evidence_photo_ids JSONB DEFAULT '[]'::jsonb,
    p_box_or_lot_id TEXT DEFAULT NULL,
    p_observations TEXT DEFAULT NULL,
    p_mark_complete BOOLEAN DEFAULT FALSE,
    p_zero_confirmed BOOLEAN DEFAULT FALSE,
    p_received_at_device_ms BIGINT DEFAULT 0,
    p_accommodated_at_device_ms BIGINT DEFAULT 0
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_existing_op JSONB;
    v_actor public.users%ROWTYPE;
    v_inv public.invoices%ROWTYPE;
    v_item public.invoice_items%ROWTYPE;
    v_lock public.count_locks%ROWTYPE;
    v_now_ms BIGINT := (EXTRACT(EPOCH FROM NOW()) * 1000)::BIGINT;
    v_new_received BIGINT;
    v_new_shelf BIGINT;
    v_new_warehouse BIGINT;
    v_diff BIGINT;
    v_item_status TEXT;
    v_mov_id TEXT := 'mov_' || replace(gen_random_uuid()::text, '-', '');
    v_wh_ids JSONB := '[]'::jsonb;
    v_wh_summary TEXT;
    v_record_type TEXT;
    v_alloc JSONB;
BEGIN
    IF NOT public.current_staff_active() THEN
        RAISE EXCEPTION 'Cuenta no operativa.';
    END IF;

    -- Idempotency check
    SELECT result_json INTO v_existing_op
    FROM public.operation_ids
    WHERE operation_id = p_operation_id;
    IF FOUND THEN
        RETURN v_existing_op;
    END IF;

    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid();
    SELECT * INTO v_inv FROM public.invoices WHERE id = p_invoice_id FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Factura no encontrada.'; END IF;
    IF v_inv.status NOT IN ('PENDING_RECEPTION', 'IN_PROGRESS', 'PENDING_CLOSURE') THEN
        RAISE EXCEPTION 'La recepción ya se encuentra cerrada o cancelada.';
    END IF;

    SELECT * INTO v_item FROM public.invoice_items WHERE id = p_item_id AND invoice_id = p_invoice_id FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Partida no encontrada.'; END IF;

    SELECT * INTO v_lock FROM public.count_locks WHERE invoice_id = p_invoice_id AND item_id = p_item_id;
    IF FOUND AND v_lock.active AND v_lock.expires_at_epoch_ms > v_now_ms AND v_lock.locked_by_uid <> v_actor.id THEN
        RAISE EXCEPTION 'La partida está reservada temporalmente por %.', v_lock.locked_by_name;
    END IF;

    IF p_received_delta < 0 OR p_shelf_delta < 0 OR p_warehouse_delta < 0 THEN
        RAISE EXCEPTION 'Las cantidades no pueden ser negativas.';
    END IF;
    IF (p_shelf_delta + p_warehouse_delta) <> p_received_delta THEN
        RAISE EXCEPTION 'La suma de exhibidor y bodega debe igualar la cantidad recibida.';
    END IF;

    v_new_received := COALESCE(v_item.received_quantity, 0) + p_received_delta;
    v_new_shelf := COALESCE(v_item.shelf_quantity, 0) + p_shelf_delta;
    v_new_warehouse := COALESCE(v_item.warehouse_quantity, 0) + p_warehouse_delta;
    v_diff := v_new_received - v_item.expected_quantity;

    IF p_zero_confirmed AND v_new_received = 0 THEN
        v_item_status := 'DISCREPANCY';
        v_record_type := 'NO_ARRIVAL_CONFIRMATION';
    ELSIF NOT p_mark_complete AND v_new_received < v_item.expected_quantity THEN
        v_item_status := 'PARTIAL';
        v_record_type := 'PARTIAL_RECEPTION';
    ELSIF v_diff = 0 THEN
        v_item_status := 'EXACT';
        v_record_type := 'PARTIAL_RECEPTION';
    ELSE
        v_item_status := 'DISCREPANCY';
        v_record_type := 'PARTIAL_RECEPTION';
    END IF;

    SELECT COALESCE(jsonb_agg(DISTINCT elem->>'warehouseId'), '[]'::jsonb),
           string_agg(DISTINCT (elem->>'warehouseName' || ': ' || (elem->>'quantity')), ' · ')
    INTO v_wh_ids, v_wh_summary
    FROM jsonb_array_elements(COALESCE(p_allocations, '[]'::jsonb)) elem
    WHERE COALESCE(elem->>'warehouseId', '') <> '';

    INSERT INTO public.reception_movements (
        id, operation_id, invoice_id, invoice_folio, item_id, internal_product_id,
        provider_code, catalog_code1, catalog_code2, invoice_description, master_product_name,
        expected_invoice_quantity, received_quantity, shelf_quantity, warehouse_quantity,
        allocations, warehouse_ids, evidence_photo_ids, box_or_lot_id,
        employee_uid, employee_name, received_at_device_ms, accommodated_at_device_ms,
        record_type, observations, status, organization_id
    ) VALUES (
        v_mov_id, p_operation_id, p_invoice_id, v_inv.folio, p_item_id, v_item.internal_product_id,
        v_item.product_code, v_item.catalog_code1, v_item.catalog_code2, v_item.description, v_item.matched_product_name,
        v_item.expected_quantity, p_received_delta, p_shelf_delta, p_warehouse_delta,
        COALESCE(p_allocations, '[]'::jsonb), v_wh_ids, COALESCE(p_evidence_photo_ids, '[]'::jsonb), p_box_or_lot_id,
        v_actor.id, v_actor.display_name, p_received_at_device_ms, p_accommodated_at_device_ms,
        v_record_type, p_observations, 'CONFIRMED', v_inv.organization_id
    );

    FOR v_alloc IN SELECT * FROM jsonb_array_elements(COALESCE(p_allocations, '[]'::jsonb))
    LOOP
        INSERT INTO public.reception_allocations (
            id, movement_id, invoice_id, item_id, warehouse_id, warehouse_name, quantity,
            box_or_lot_id, evidence_photo_id, evidence_storage_path, organization_id
        ) VALUES (
            'alloc_' || replace(gen_random_uuid()::text, '-', ''),
            v_mov_id, p_invoice_id, p_item_id,
            COALESCE(v_alloc->>'warehouseId', ''),
            COALESCE(v_alloc->>'warehouseName', v_alloc->>'warehouseId', ''),
            COALESCE((v_alloc->>'quantity')::bigint, 0),
            v_alloc->>'boxOrLotId',
            v_alloc->>'evidencePhotoId',
            v_alloc->>'evidenceStoragePath',
            v_inv.organization_id
        );
    END LOOP;

    UPDATE public.invoice_items
    SET status = v_item_status,
        received_quantity = v_new_received,
        shelf_quantity = v_new_shelf,
        warehouse_quantity = v_new_warehouse,
        difference = v_diff,
        movement_count = movement_count + 1,
        zero_confirmed = (p_zero_confirmed AND v_new_received = 0),
        counted_by_uid = v_actor.id,
        counted_by_name = v_actor.display_name,
        counted_at = NOW(),
        observations = COALESCE(NULLIF(TRIM(p_observations), ''), observations),
        warehouse_summary = COALESCE(NULLIF(v_wh_summary, ''), warehouse_summary),
        locked_by_uid = NULL,
        locked_by_name = NULL,
        lock_session_id = NULL,
        lock_expires_at_epoch_ms = NULL,
        last_operation_id = p_operation_id,
        version = version + 1,
        updated_at = NOW()
    WHERE id = p_item_id;

    UPDATE public.count_locks
    SET active = FALSE, updated_at = NOW()
    WHERE invoice_id = p_invoice_id AND item_id = p_item_id AND locked_by_uid = v_actor.id;

    INSERT INTO public.reception_participants (
        id, invoice_id, user_id, display_name, role, status,
        movement_count, distinct_items_count, total_received_pieces, total_shelf_pieces, total_warehouse_pieces,
        organization_id
    ) VALUES (
        p_invoice_id || '__' || v_actor.id::text, p_invoice_id, v_actor.id, v_actor.display_name, v_actor.role, 'ACTIVE',
        1, 1, p_received_delta, p_shelf_delta, p_warehouse_delta, v_inv.organization_id
    )
    ON CONFLICT (invoice_id, user_id) DO UPDATE SET
        status = CASE WHEN public.reception_participants.status = 'FINISHED' THEN 'REACTIVATED' ELSE public.reception_participants.status END,
        movement_count = public.reception_participants.movement_count + 1,
        total_received_pieces = public.reception_participants.total_received_pieces + p_received_delta,
        total_shelf_pieces = public.reception_participants.total_shelf_pieces + p_shelf_delta,
        total_warehouse_pieces = public.reception_participants.total_warehouse_pieces + p_warehouse_delta,
        updated_at = NOW();

    IF v_item_status = 'DISCREPANCY' AND v_diff <> 0 THEN
        INSERT INTO public.incidents (
            id, invoice_id, invoice_folio, item_id, movement_id, product_code, product_description,
            incident_type, category, status, expected_quantity, reported_quantity,
            reason, reported_by_uid, reported_by_name, organization_id
        ) VALUES (
            'inc_' || replace(gen_random_uuid()::text, '-', ''),
            p_invoice_id, v_inv.folio, p_item_id, v_mov_id, v_item.product_code, v_item.description,
            CASE WHEN v_diff < 0 THEN 'SHORTAGE' ELSE 'OVERAGE' END,
            'SUPPLIER_VARIANCE', 'OPEN', v_item.expected_quantity, v_new_received,
            COALESCE(NULLIF(TRIM(p_observations), ''), CASE WHEN v_diff < 0 THEN 'Faltante detectado en recepción' ELSE 'Sobrante detectado en recepción' END),
            v_actor.id, v_actor.display_name, v_inv.organization_id
        );
    END IF;

    PERFORM public.fn_recompute_invoice_totals(p_invoice_id);

    v_existing_op := jsonb_build_object(
        'movement_id', v_mov_id,
        'operation_id', p_operation_id,
        'item_status', v_item_status,
        'new_received', v_new_received
    );

    INSERT INTO public.operation_ids (operation_id, op_type, actor_uid, invoice_id, result_json)
    VALUES (p_operation_id, 'RECORD_MOVEMENT', v_actor.id, p_invoice_id, v_existing_op);

    RETURN v_existing_op;
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_close_reception(
    p_invoice_id TEXT,
    p_closure_notes TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_inv public.invoices%ROWTYPE;
    v_open_participants INT := 0;
    v_pending_items INT := 0;
    v_open_incidents INT := 0;
    v_final_status TEXT;
BEGIN
    IF NOT public.current_staff_is_supervisor_or_admin() THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden cerrar recepciones.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid();
    SELECT * INTO v_inv FROM public.invoices WHERE id = p_invoice_id FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Factura no encontrada.'; END IF;
    IF v_inv.status IN ('CLOSED_CLEAN', 'CLOSED_WITH_INCIDENTS', 'CANCELLED') THEN
        RETURN to_jsonb(v_inv);
    END IF;

    PERFORM public.fn_recompute_invoice_totals(p_invoice_id);
    SELECT * INTO v_inv FROM public.invoices WHERE id = p_invoice_id;

    SELECT COUNT(*) INTO v_pending_items
    FROM public.invoice_items
    WHERE invoice_id = p_invoice_id AND excluded_non_inventory = FALSE AND status IN ('PENDING', 'IN_REVIEW', 'PARTIAL');
    IF v_pending_items > 0 THEN
        RAISE EXCEPTION 'Aún hay % partidas pendientes o parciales por concluir.', v_pending_items;
    END IF;

    SELECT COUNT(*) INTO v_open_participants
    FROM public.reception_participants
    WHERE invoice_id = p_invoice_id AND status IN ('ACTIVE', 'REACTIVATED');
    IF v_open_participants > 0 THEN
        RAISE EXCEPTION 'Todos los participantes deben concluir su turno antes de cerrar.';
    END IF;

    SELECT COUNT(*) INTO v_open_incidents
    FROM public.incidents
    WHERE invoice_id = p_invoice_id AND status = 'OPEN';

    v_final_status := CASE
        WHEN v_inv.discrepancy_codes > 0 OR v_open_incidents > 0 THEN 'CLOSED_WITH_INCIDENTS'
        ELSE 'CLOSED_CLEAN'
    END;

    UPDATE public.invoices
    SET status = v_final_status,
        closed_at = NOW(),
        closed_by_uid = v_actor.id,
        closed_by_name = v_actor.display_name,
        closure_notes = NULLIF(TRIM(COALESCE(p_closure_notes, '')), ''),
        updated_at = NOW()
    WHERE id = p_invoice_id
    RETURNING * INTO v_inv;

    UPDATE public.count_locks SET active = FALSE, updated_at = NOW() WHERE invoice_id = p_invoice_id;

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id, summary, organization_id
    ) VALUES (
        'aud_' || replace(gen_random_uuid()::text, '-', ''),
        'RECEPTION_CLOSED', v_actor.id, v_actor.display_name, v_actor.role,
        'invoices', p_invoice_id,
        'Cerró recepción folio ' || v_inv.folio || ' como ' || v_final_status, v_inv.organization_id
    );

    RETURN to_jsonb(v_inv);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_reopen_reception(
    p_invoice_id TEXT,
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
BEGIN
    IF NOT public.current_staff_is_supervisor_or_admin() THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden reabrir recepciones.';
    END IF;
    IF LENGTH(TRIM(COALESCE(p_reason, ''))) < 4 THEN
        RAISE EXCEPTION 'Debes indicar el motivo de reapertura.';
    END IF;

    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid();
    UPDATE public.invoices
    SET status = 'IN_PROGRESS',
        reopen_count = reopen_count + 1,
        closed_at = NULL,
        updated_at = NOW()
    WHERE id = p_invoice_id
    RETURNING * INTO v_inv;
    IF NOT FOUND THEN RAISE EXCEPTION 'Factura no encontrada.'; END IF;

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id, summary, organization_id
    ) VALUES (
        'aud_' || replace(gen_random_uuid()::text, '-', ''),
        'RECEPTION_REOPENED', v_actor.id, v_actor.display_name, v_actor.role,
        'invoices', p_invoice_id,
        'Reabrió recepción folio ' || v_inv.folio || ': ' || TRIM(p_reason), v_inv.organization_id
    );

    RETURN to_jsonb(v_inv);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_delete_unstarted_invoice(p_invoice_id TEXT)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_inv public.invoices%ROWTYPE;
    v_mov_count INT := 0;
BEGIN
    IF NOT public.current_staff_is_supervisor_or_admin() THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden eliminar facturas sin avance.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid();
    SELECT * INTO v_inv FROM public.invoices WHERE id = p_invoice_id FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Factura no encontrada.'; END IF;

    SELECT COUNT(*) INTO v_mov_count FROM public.reception_movements WHERE invoice_id = p_invoice_id;
    IF v_mov_count > 0 OR v_inv.status NOT IN ('PENDING_VALIDATION', 'PENDING_RECEPTION') THEN
        RAISE EXCEPTION 'Solo se pueden eliminar facturas que aún no tengan movimientos registrados.';
    END IF;

    DELETE FROM public.invoices WHERE id = p_invoice_id;

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id, summary, organization_id
    ) VALUES (
        'aud_' || replace(gen_random_uuid()::text, '-', ''),
        'INVOICE_DELETED', v_actor.id, v_actor.display_name, v_actor.role,
        'invoices', p_invoice_id,
        'Eliminó factura sin avance folio ' || v_inv.folio, v_inv.organization_id
    );

    RETURN jsonb_build_object('deleted', TRUE, 'invoice_id', p_invoice_id);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_approve_correction(
    p_incident_id TEXT,
    p_approve BOOLEAN,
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
BEGIN
    IF NOT public.current_staff_is_supervisor_or_admin() THEN
        RAISE EXCEPTION 'Solo Supervisor o Administrador pueden resolver correcciones.';
    END IF;
    SELECT * INTO v_actor FROM public.users WHERE id = auth.uid();
    SELECT * INTO v_inc FROM public.incidents WHERE id = p_incident_id FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Incidencia no encontrada.'; END IF;

    UPDATE public.incidents
    SET status = CASE WHEN p_approve THEN 'APPROVED' ELSE 'REJECTED' END,
        resolved_by_uid = v_actor.id,
        resolved_by_name = v_actor.display_name,
        resolution_note = NULLIF(TRIM(p_note), ''),
        updated_at = NOW()
    WHERE id = p_incident_id
    RETURNING * INTO v_inc;

    IF p_approve AND v_inc.item_id IS NOT NULL AND v_inc.proposed_received_quantity IS NOT NULL THEN
        UPDATE public.invoice_items
        SET received_quantity = v_inc.proposed_received_quantity,
            shelf_quantity = COALESCE(v_inc.proposed_shelf_quantity, shelf_quantity),
            warehouse_quantity = COALESCE(v_inc.proposed_warehouse_quantity, warehouse_quantity),
            difference = v_inc.proposed_received_quantity - expected_quantity,
            status = CASE WHEN v_inc.proposed_received_quantity = expected_quantity THEN 'EXACT' ELSE 'DISCREPANCY' END,
            version = version + 1,
            updated_at = NOW()
        WHERE id = v_inc.item_id;
        PERFORM public.fn_recompute_invoice_totals(v_inc.invoice_id);
    END IF;

    RETURN to_jsonb(v_inc);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_get_system_health_metrics()
RETURNS JSONB
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_db_bytes BIGINT;
    v_products BIGINT;
    v_invoices BIGINT;
    v_movements BIGINT;
    v_photos BIGINT;
    v_docs BIGINT;
    v_last_backup JSONB;
    v_catalog_ver BIGINT := 0;
BEGIN
    IF NOT public.current_staff_is_admin() THEN
        RAISE EXCEPTION 'Solo el Administrador puede consultar métricas de sistema.';
    END IF;

    SELECT pg_database_size(current_database()) INTO v_db_bytes;
    SELECT COUNT(*) INTO v_products FROM public.products WHERE organization_id = 'matherram';
    SELECT COUNT(*) INTO v_invoices FROM public.invoices WHERE organization_id = 'matherram';
    SELECT COUNT(*) INTO v_movements FROM public.reception_movements WHERE organization_id = 'matherram';
    SELECT COUNT(*) INTO v_photos FROM public.evidence_photos WHERE organization_id = 'matherram';
    SELECT COUNT(*) INTO v_docs FROM public.invoice_documents WHERE organization_id = 'matherram';
    SELECT COALESCE(current_version, 0) INTO v_catalog_ver FROM public.catalog_versions WHERE id = 'matherram_main';
    SELECT to_jsonb(b) INTO v_last_backup FROM public.backup_manifests b ORDER BY created_at DESC LIMIT 1;

    RETURN jsonb_build_object(
        'db_size_bytes', v_db_bytes,
        'db_free_limit_bytes', 524288000,
        'products_count', v_products,
        'invoices_count', v_invoices,
        'movements_count', v_movements,
        'evidence_photos_count', v_photos,
        'invoice_documents_count', v_docs,
        'catalog_version', v_catalog_ver,
        'last_backup', v_last_backup,
        'measured_at', NOW()
    );
END;
$$;

-- ============================================================================
-- 7. ZERO-TRUST ROW LEVEL SECURITY (ENABLED ON 100% OF PUBLIC TABLES)
-- ============================================================================

ALTER TABLE public.organizations ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.users ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.access_requests ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.operational_settings ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.warehouses ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.drive_folders_cache ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.drive_files ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.catalog_versions ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.products ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.product_code_index ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.product_modification_logs ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.inventory_import_batches ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.supplier_mappings ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.supplier_parsing_rules ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.barcode_mappings ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.invoices ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.invoice_documents ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.invoice_items ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.count_locks ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.reception_participants ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.reception_movements ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.reception_allocations ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.physical_lot_reservations ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.evidence_photos ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.incidents ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.notifications ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.audit_logs ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.operation_ids ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.backup_manifests ENABLE ROW LEVEL SECURITY;

-- Organizations & Warehouses & Settings
DROP POLICY IF EXISTS p_org_select ON public.organizations;
CREATE POLICY p_org_select ON public.organizations FOR SELECT USING (public.current_staff_active());

DROP POLICY IF EXISTS p_warehouses_select ON public.warehouses;
CREATE POLICY p_warehouses_select ON public.warehouses FOR SELECT USING (public.current_staff_active());

DROP POLICY IF EXISTS p_settings_select ON public.operational_settings;
CREATE POLICY p_settings_select ON public.operational_settings FOR SELECT USING (public.current_staff_active());
DROP POLICY IF EXISTS p_settings_admin_write ON public.operational_settings;
CREATE POLICY p_settings_admin_write ON public.operational_settings FOR ALL
    USING (public.current_staff_is_admin()) WITH CHECK (public.current_staff_is_admin());

-- Users & Access Requests
DROP POLICY IF EXISTS p_users_select ON public.users;
CREATE POLICY p_users_select ON public.users FOR SELECT
    USING (auth.uid() = id OR public.current_staff_active());
DROP POLICY IF EXISTS p_users_self_update ON public.users;
CREATE POLICY p_users_self_update ON public.users FOR UPDATE
    USING (auth.uid() = id AND public.current_staff_active())
    WITH CHECK (
        auth.uid() = id
        AND role = (SELECT role FROM public.users WHERE id = auth.uid())
        AND active = (SELECT active FROM public.users WHERE id = auth.uid())
        AND status = (SELECT status FROM public.users WHERE id = auth.uid())
    );
DROP POLICY IF EXISTS p_users_admin_all ON public.users;
CREATE POLICY p_users_admin_all ON public.users FOR ALL
    USING (public.current_staff_is_admin()) WITH CHECK (public.current_staff_is_admin());

DROP POLICY IF EXISTS p_access_req_select ON public.access_requests;
CREATE POLICY p_access_req_select ON public.access_requests FOR SELECT
    USING (auth.uid() = user_id OR public.current_staff_is_admin());
DROP POLICY IF EXISTS p_access_req_admin ON public.access_requests;
CREATE POLICY p_access_req_admin ON public.access_requests FOR ALL
    USING (public.current_staff_is_admin()) WITH CHECK (public.current_staff_is_admin());

-- Drive metadata (server Edge Function uses service role; staff can read active file refs)
DROP POLICY IF EXISTS p_drive_folders_select ON public.drive_folders_cache;
CREATE POLICY p_drive_folders_select ON public.drive_folders_cache FOR SELECT USING (public.current_staff_is_admin());
DROP POLICY IF EXISTS p_drive_folders_admin ON public.drive_folders_cache;
CREATE POLICY p_drive_folders_admin ON public.drive_folders_cache FOR ALL
    USING (public.current_staff_is_admin()) WITH CHECK (public.current_staff_is_admin());

DROP POLICY IF EXISTS p_drive_files_select ON public.drive_files;
CREATE POLICY p_drive_files_select ON public.drive_files FOR SELECT USING (public.current_staff_active());
DROP POLICY IF EXISTS p_drive_files_admin ON public.drive_files;
CREATE POLICY p_drive_files_admin ON public.drive_files FOR ALL
    USING (public.current_staff_is_admin()) WITH CHECK (public.current_staff_is_admin());

-- Catalog & Rules
DROP POLICY IF EXISTS p_cat_ver_select ON public.catalog_versions;
CREATE POLICY p_cat_ver_select ON public.catalog_versions FOR SELECT USING (public.current_staff_active());
DROP POLICY IF EXISTS p_cat_ver_sup ON public.catalog_versions;
CREATE POLICY p_cat_ver_sup ON public.catalog_versions FOR ALL
    USING (public.current_staff_is_supervisor_or_admin()) WITH CHECK (public.current_staff_is_supervisor_or_admin());

DROP POLICY IF EXISTS p_products_select ON public.products;
CREATE POLICY p_products_select ON public.products FOR SELECT USING (public.current_staff_active());
DROP POLICY IF EXISTS p_products_sup ON public.products;
CREATE POLICY p_products_sup ON public.products FOR ALL
    USING (public.current_staff_is_supervisor_or_admin()) WITH CHECK (public.current_staff_is_supervisor_or_admin());

DROP POLICY IF EXISTS p_pci_select ON public.product_code_index;
CREATE POLICY p_pci_select ON public.product_code_index FOR SELECT USING (public.current_staff_active());
DROP POLICY IF EXISTS p_pci_sup ON public.product_code_index;
CREATE POLICY p_pci_sup ON public.product_code_index FOR ALL
    USING (public.current_staff_is_supervisor_or_admin()) WITH CHECK (public.current_staff_is_supervisor_or_admin());

DROP POLICY IF EXISTS p_prod_mods_select ON public.product_modification_logs;
CREATE POLICY p_prod_mods_select ON public.product_modification_logs FOR SELECT USING (public.current_staff_active());
DROP POLICY IF EXISTS p_prod_mods_sup ON public.product_modification_logs;
CREATE POLICY p_prod_mods_sup ON public.product_modification_logs FOR INSERT
    WITH CHECK (public.current_staff_is_supervisor_or_admin());

DROP POLICY IF EXISTS p_imp_batches_select ON public.inventory_import_batches;
CREATE POLICY p_imp_batches_select ON public.inventory_import_batches FOR SELECT USING (public.current_staff_is_supervisor_or_admin());
DROP POLICY IF EXISTS p_imp_batches_sup ON public.inventory_import_batches;
CREATE POLICY p_imp_batches_sup ON public.inventory_import_batches FOR INSERT
    WITH CHECK (public.current_staff_is_supervisor_or_admin());

DROP POLICY IF EXISTS p_smap_select ON public.supplier_mappings;
CREATE POLICY p_smap_select ON public.supplier_mappings FOR SELECT USING (public.current_staff_active());
DROP POLICY IF EXISTS p_smap_sup ON public.supplier_mappings;
CREATE POLICY p_smap_sup ON public.supplier_mappings FOR ALL
    USING (public.current_staff_is_supervisor_or_admin()) WITH CHECK (public.current_staff_is_supervisor_or_admin());

DROP POLICY IF EXISTS p_srules_select ON public.supplier_parsing_rules;
CREATE POLICY p_srules_select ON public.supplier_parsing_rules FOR SELECT USING (public.current_staff_active());
DROP POLICY IF EXISTS p_srules_sup ON public.supplier_parsing_rules;
CREATE POLICY p_srules_sup ON public.supplier_parsing_rules FOR ALL
    USING (public.current_staff_is_supervisor_or_admin()) WITH CHECK (public.current_staff_is_supervisor_or_admin());

DROP POLICY IF EXISTS p_barcodes_select ON public.barcode_mappings;
CREATE POLICY p_barcodes_select ON public.barcode_mappings FOR SELECT USING (public.current_staff_active());
DROP POLICY IF EXISTS p_barcodes_sup ON public.barcode_mappings;
CREATE POLICY p_barcodes_sup ON public.barcode_mappings FOR ALL
    USING (public.current_staff_is_supervisor_or_admin()) WITH CHECK (public.current_staff_is_supervisor_or_admin());

-- Invoices & Reception workflow
DROP POLICY IF EXISTS p_invoices_select ON public.invoices;
CREATE POLICY p_invoices_select ON public.invoices FOR SELECT USING (public.current_staff_active());
DROP POLICY IF EXISTS p_invoices_write ON public.invoices;
CREATE POLICY p_invoices_write ON public.invoices FOR INSERT
    WITH CHECK (public.current_staff_is_supervisor_or_admin());
DROP POLICY IF EXISTS p_invoices_update ON public.invoices;
CREATE POLICY p_invoices_update ON public.invoices FOR UPDATE
    USING (public.current_staff_active()) WITH CHECK (public.current_staff_active());
DROP POLICY IF EXISTS p_invoices_delete ON public.invoices;
CREATE POLICY p_invoices_delete ON public.invoices FOR DELETE
    USING (public.current_staff_is_supervisor_or_admin());

DROP POLICY IF EXISTS p_inv_docs_select ON public.invoice_documents;
CREATE POLICY p_inv_docs_select ON public.invoice_documents FOR SELECT USING (public.current_staff_active());
DROP POLICY IF EXISTS p_inv_docs_write ON public.invoice_documents;
CREATE POLICY p_inv_docs_write ON public.invoice_documents FOR INSERT
    WITH CHECK (public.current_staff_is_supervisor_or_admin());

DROP POLICY IF EXISTS p_items_select ON public.invoice_items;
CREATE POLICY p_items_select ON public.invoice_items FOR SELECT USING (public.current_staff_active());
DROP POLICY IF EXISTS p_items_insert ON public.invoice_items;
CREATE POLICY p_items_insert ON public.invoice_items FOR INSERT
    WITH CHECK (public.current_staff_is_supervisor_or_admin());
DROP POLICY IF EXISTS p_items_update ON public.invoice_items;
CREATE POLICY p_items_update ON public.invoice_items FOR UPDATE
    USING (public.current_staff_active()) WITH CHECK (public.current_staff_active());

DROP POLICY IF EXISTS p_locks_select ON public.count_locks;
CREATE POLICY p_locks_select ON public.count_locks FOR SELECT USING (public.current_staff_active());
DROP POLICY IF EXISTS p_locks_write ON public.count_locks;
CREATE POLICY p_locks_write ON public.count_locks FOR ALL
    USING (public.current_staff_active()) WITH CHECK (public.current_staff_active());

DROP POLICY IF EXISTS p_part_select ON public.reception_participants;
CREATE POLICY p_part_select ON public.reception_participants FOR SELECT USING (public.current_staff_active());
DROP POLICY IF EXISTS p_part_write ON public.reception_participants;
CREATE POLICY p_part_write ON public.reception_participants FOR ALL
    USING (public.current_staff_active()) WITH CHECK (public.current_staff_active());

DROP POLICY IF EXISTS p_mov_select ON public.reception_movements;
CREATE POLICY p_mov_select ON public.reception_movements FOR SELECT USING (public.current_staff_active());
DROP POLICY IF EXISTS p_mov_insert ON public.reception_movements;
CREATE POLICY p_mov_insert ON public.reception_movements FOR INSERT
    WITH CHECK (public.current_staff_active() AND employee_uid = auth.uid());

DROP POLICY IF EXISTS p_alloc_select ON public.reception_allocations;
CREATE POLICY p_alloc_select ON public.reception_allocations FOR SELECT USING (public.current_staff_active());
DROP POLICY IF EXISTS p_alloc_insert ON public.reception_allocations;
CREATE POLICY p_alloc_insert ON public.reception_allocations FOR INSERT
    WITH CHECK (public.current_staff_active());

DROP POLICY IF EXISTS p_lot_select ON public.physical_lot_reservations;
CREATE POLICY p_lot_select ON public.physical_lot_reservations FOR SELECT USING (public.current_staff_active());
DROP POLICY IF EXISTS p_lot_write ON public.physical_lot_reservations;
CREATE POLICY p_lot_write ON public.physical_lot_reservations FOR ALL
    USING (public.current_staff_active()) WITH CHECK (public.current_staff_active());

DROP POLICY IF EXISTS p_ev_select ON public.evidence_photos;
CREATE POLICY p_ev_select ON public.evidence_photos FOR SELECT USING (public.current_staff_active());
DROP POLICY IF EXISTS p_ev_insert ON public.evidence_photos;
CREATE POLICY p_ev_insert ON public.evidence_photos FOR INSERT
    WITH CHECK (public.current_staff_active() AND employee_uid = auth.uid());

DROP POLICY IF EXISTS p_inc_select ON public.incidents;
CREATE POLICY p_inc_select ON public.incidents FOR SELECT USING (public.current_staff_active());
DROP POLICY IF EXISTS p_inc_insert ON public.incidents;
CREATE POLICY p_inc_insert ON public.incidents FOR INSERT
    WITH CHECK (public.current_staff_active());
DROP POLICY IF EXISTS p_inc_update ON public.incidents;
CREATE POLICY p_inc_update ON public.incidents FOR UPDATE
    USING (public.current_staff_is_supervisor_or_admin()) WITH CHECK (public.current_staff_is_supervisor_or_admin());

DROP POLICY IF EXISTS p_notif_select ON public.notifications;
CREATE POLICY p_notif_select ON public.notifications FOR SELECT USING (public.current_staff_active());
DROP POLICY IF EXISTS p_notif_insert ON public.notifications;
CREATE POLICY p_notif_insert ON public.notifications FOR INSERT WITH CHECK (public.current_staff_active());
DROP POLICY IF EXISTS p_notif_update ON public.notifications;
CREATE POLICY p_notif_update ON public.notifications FOR UPDATE
    USING (public.current_staff_active()) WITH CHECK (public.current_staff_active());

DROP POLICY IF EXISTS p_audit_select ON public.audit_logs;
CREATE POLICY p_audit_select ON public.audit_logs FOR SELECT USING (public.current_staff_is_supervisor_or_admin());
DROP POLICY IF EXISTS p_audit_insert ON public.audit_logs;
CREATE POLICY p_audit_insert ON public.audit_logs FOR INSERT WITH CHECK (public.current_staff_active());

DROP POLICY IF EXISTS p_opids_select ON public.operation_ids;
CREATE POLICY p_opids_select ON public.operation_ids FOR SELECT USING (public.current_staff_active());
DROP POLICY IF EXISTS p_opids_insert ON public.operation_ids;
CREATE POLICY p_opids_insert ON public.operation_ids FOR INSERT
    WITH CHECK (public.current_staff_active() AND actor_uid = auth.uid());

DROP POLICY IF EXISTS p_backup_select ON public.backup_manifests;
CREATE POLICY p_backup_select ON public.backup_manifests FOR SELECT USING (public.current_staff_is_admin());
DROP POLICY IF EXISTS p_backup_admin ON public.backup_manifests;
CREATE POLICY p_backup_admin ON public.backup_manifests FOR ALL
    USING (public.current_staff_is_admin()) WITH CHECK (public.current_staff_is_admin());

-- ============================================================================
-- 8. SCOPED REALTIME PUBLICATION (LIVE RECEPTION TABLES ONLY)
-- ============================================================================
-- Client only subscribes on INVOICE_DETAIL, COUNT_CAPTURE, RECEPTION_CLOSURE, SCANNER
-- and never streams full 16,000+ catalog over Realtime.

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_publication WHERE pubname = 'supabase_realtime') THEN
        ALTER PUBLICATION supabase_realtime ADD TABLE
            public.invoices,
            public.invoice_items,
            public.reception_movements,
            public.count_locks,
            public.reception_participants,
            public.incidents,
            public.evidence_photos,
            public.users,
            public.access_requests,
            public.notifications;
    END IF;
EXCEPTION WHEN duplicate_object THEN
    NULL;
END $$;
