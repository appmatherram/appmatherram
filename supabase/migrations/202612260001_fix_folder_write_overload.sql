-- =============================================================================
-- MATHERRAM Migration 0022 (202612260001):
-- Fix ambiguous overload on public.fn_has_active_or_recent_folder_write
--
-- Root cause:
--   202612250002_third_audit_fixes.sql added the 7-parameter overload
--   (TEXT, TEXT, TEXT, TEXT, INT, TEXT, BOOLEAN DEFAULT FALSE) without
--   dropping the 6-parameter signature (TEXT, TEXT, TEXT, TEXT, INT, TEXT).
--   Legacy 6-arg callers such as fn_classify_empty_drive_folders
--   (..., NULL, 120, NULL) therefore raised SQLSTATE 42725:
--   "function public.fn_has_active_or_recent_folder_write(text, text, text,
--   unknown, integer, unknown) is not unique".
--
-- Forward-only fix: drop legacy 5-arg and 6-arg overloads so only the single
-- canonical 7-arg function (with DEFAULT FALSE) remains.
-- =============================================================================

DROP FUNCTION IF EXISTS public.fn_has_active_or_recent_folder_write(TEXT, TEXT, TEXT, TEXT, INT);
DROP FUNCTION IF EXISTS public.fn_has_active_or_recent_folder_write(TEXT, TEXT, TEXT, TEXT, INT, TEXT);

REVOKE ALL ON FUNCTION public.fn_has_active_or_recent_folder_write(
    TEXT, TEXT, TEXT, TEXT, INT, TEXT, BOOLEAN
) FROM PUBLIC, anon, authenticated;

GRANT EXECUTE ON FUNCTION public.fn_has_active_or_recent_folder_write(
    TEXT, TEXT, TEXT, TEXT, INT, TEXT, BOOLEAN
) TO service_role;

DO $$
DECLARE
    v_overload_count INT := 0;
BEGIN
    SELECT COUNT(*) INTO v_overload_count
    FROM pg_proc p
    JOIN pg_namespace n ON n.oid = p.pronamespace
    WHERE n.nspname = 'public'
      AND p.proname = 'fn_has_active_or_recent_folder_write';

    IF v_overload_count <> 1 THEN
        RAISE EXCEPTION 'Expected exactly 1 overload for fn_has_active_or_recent_folder_write, found %', v_overload_count;
    END IF;
END $$;

NOTIFY pgrst, 'reload schema';
