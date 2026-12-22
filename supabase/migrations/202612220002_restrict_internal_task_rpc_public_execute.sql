-- =============================================================================
-- MATHERRAM — restrict_internal_task_rpc_public_execute
-- Nueva migración SQL versionada (NO modifica migraciones anteriores).
-- Revoca EXECUTE a PUBLIC y anon en funciones internas de Tareas y Comunicados,
-- conservando los permisos explícitos necesarios para authenticated y service_role.
-- No modifica funciones de eliminación ni protección de Google Drive.
-- =============================================================================

-- 1. Trigger helper de inmutabilidad de comunicados leídos (uso interno exclusivo de trigger/BD)
REVOKE ALL ON FUNCTION public.fn_guard_announcement_immutable_once_read()
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_guard_announcement_immutable_once_read()
    TO service_role;

-- 2. Funciones RPC de Tareas (creación, edición, cancelación, asignaciones, evidencias, revisión y listado)
REVOKE ALL ON FUNCTION public.fn_create_task(TEXT, TEXT, TEXT, BOOLEAN, TIMESTAMPTZ, UUID[], TEXT)
    FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_create_task(TEXT, TEXT, TEXT, BOOLEAN, TIMESTAMPTZ, UUID[], TEXT)
    TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_update_task(TEXT, TEXT, TEXT, TEXT, BOOLEAN, TIMESTAMPTZ, UUID[], TEXT, INT)
    FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_update_task(TEXT, TEXT, TEXT, TEXT, BOOLEAN, TIMESTAMPTZ, UUID[], TEXT, INT)
    TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_cancel_task(TEXT, TEXT)
    FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_cancel_task(TEXT, TEXT)
    TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_employee_update_task_assignment(TEXT, TEXT, TEXT, INT, TEXT)
    FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_employee_update_task_assignment(TEXT, TEXT, TEXT, INT, TEXT)
    TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_attach_task_evidence(TEXT, TEXT, TEXT, TEXT, TEXT, BIGINT, TEXT, TEXT, TEXT)
    FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_attach_task_evidence(TEXT, TEXT, TEXT, TEXT, TEXT, BIGINT, TEXT, TEXT, TEXT)
    TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_review_task_assignment(TEXT, TEXT, TEXT, INT)
    FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_review_task_assignment(TEXT, TEXT, TEXT, INT)
    TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_list_tasks_page(TEXT, UUID, TEXT, INT, INT)
    FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_list_tasks_page(TEXT, UUID, TEXT, INT, INT)
    TO authenticated, service_role;

-- 3. Funciones RPC de Comunicados e Indicadores (creación, edición, lecturas, listado e inbox badges)
REVOKE ALL ON FUNCTION public.fn_create_announcement(TEXT, TEXT, TEXT, TEXT, BOOLEAN, UUID[], TEXT)
    FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_create_announcement(TEXT, TEXT, TEXT, TEXT, BOOLEAN, UUID[], TEXT)
    TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_update_announcement(TEXT, TEXT, TEXT, TEXT, BOOLEAN)
    FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_update_announcement(TEXT, TEXT, TEXT, TEXT, BOOLEAN)
    TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_mark_announcement_read(TEXT, BOOLEAN)
    FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_mark_announcement_read(TEXT, BOOLEAN)
    TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_list_announcements_page(INT, INT)
    FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_list_announcements_page(INT, INT)
    TO authenticated, service_role;

REVOKE ALL ON FUNCTION public.fn_get_internal_inbox_badges()
    FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.fn_get_internal_inbox_badges()
    TO authenticated, service_role;

-- Refrescar esquema de PostgREST
NOTIFY pgrst, 'reload schema';
