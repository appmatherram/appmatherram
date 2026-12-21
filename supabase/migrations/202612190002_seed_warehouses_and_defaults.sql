-- MATHERRAM Seed Data: Default organization, operational settings, catalog version v0, and warehouses M1..M1000
-- Forward-only idempotent seed

INSERT INTO public.organizations (id, name)
VALUES ('matherram', 'MATHERRAM Ferretería')
ON CONFLICT (id) DO NOTHING;

INSERT INTO public.operational_settings (
    id, lock_duration_seconds, require_photo_on_incident, allow_admin_duplicate_override, organization_id
) VALUES (
    'warehouse_default', 300, FALSE, TRUE, 'matherram'
)
ON CONFLICT (id) DO NOTHING;

INSERT INTO public.catalog_versions (
    id, organization_id, current_version, total_products, active_products, supplier_data_version, barcode_mappings_version
) VALUES (
    'matherram_main', 'matherram', 0, 0, 0, 0, 0
)
ON CONFLICT (id) DO NOTHING;

INSERT INTO public.warehouses (id, warehouse_number, display_name, active, organization_id)
SELECT 'M' || gs, gs, 'Bodega M' || gs, TRUE, 'matherram'
FROM generate_series(1, 1000) AS gs
ON CONFLICT (id) DO NOTHING;
