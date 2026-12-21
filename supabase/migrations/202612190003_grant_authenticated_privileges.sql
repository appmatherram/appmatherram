-- MATHERRAM Forward-Only Migration: Explicit PostgreSQL GRANTS for authenticated & service_role
-- Fixes SQLSTATE 42501 ("permission denied for table ...") across all public tables/functions/sequences
-- while keeping Row Level Security (RLS) zero-trust policies enforced on every table.

GRANT USAGE ON SCHEMA public TO authenticated, service_role;

-- Ensure anon cannot directly access operational tables even before RLS evaluation
REVOKE ALL ON ALL TABLES IN SCHEMA public FROM anon;
REVOKE ALL ON ALL SEQUENCES IN SCHEMA public FROM anon;

-- Grant table CRUD to authenticated (RLS policies restrict rows by current_staff_active / role)
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO authenticated;
GRANT ALL PRIVILEGES ON ALL TABLES IN SCHEMA public TO service_role;

-- Grant sequences & RPC execution
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO authenticated, service_role;
GRANT EXECUTE ON ALL FUNCTIONS IN SCHEMA public TO authenticated, service_role;

-- Future tables/sequences/functions in public created by postgres inherit the same grants
ALTER DEFAULT PRIVILEGES IN SCHEMA public
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO authenticated;
ALTER DEFAULT PRIVILEGES IN SCHEMA public
    GRANT ALL ON TABLES TO service_role;
ALTER DEFAULT PRIVILEGES IN SCHEMA public
    GRANT USAGE, SELECT ON SEQUENCES TO authenticated, service_role;
ALTER DEFAULT PRIVILEGES IN SCHEMA public
    GRANT EXECUTE ON FUNCTIONS TO authenticated, service_role;

-- Catalog import incidents reference import batchId in invoice_id (category = 'CATALOG_REVIEW'),
-- so invoice_id must not enforce a strict FK to public.invoices(id).
ALTER TABLE public.incidents
    DROP CONSTRAINT IF EXISTS incidents_invoice_id_fkey;

NOTIFY pgrst, 'reload schema';
