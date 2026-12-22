-- =============================================================================
-- MATHERRAM — Tareas Internas, Comunicados y Protección Drive/Deduplicación
-- Migración incremental (NO modifica migraciones anteriores ni public.products)
-- =============================================================================

-- 1. Ampliar categorías y vínculos en drive_files para evidencias de tareas
ALTER TABLE public.drive_files
    ADD COLUMN IF NOT EXISTS task_id TEXT,
    ADD COLUMN IF NOT EXISTS task_assignment_id TEXT;

ALTER TABLE public.drive_files
    DROP CONSTRAINT IF EXISTS drive_files_category_check;

ALTER TABLE public.drive_files
    ADD CONSTRAINT drive_files_category_check
    CHECK (category IN ('FACTURA_PDF', 'FACTURA_XML', 'EVIDENCIA_FOTO', 'TAREA_EVIDENCIA', 'REPORTE', 'RESPALDO'));

CREATE INDEX IF NOT EXISTS idx_drive_files_org_task
    ON public.drive_files (organization_id, task_id)
    WHERE task_id IS NOT NULL;

-- 2. Tablas del módulo Tareas
CREATE TABLE IF NOT EXISTS public.tasks (
    id TEXT PRIMARY KEY,
    organization_id TEXT NOT NULL REFERENCES public.organizations(id) ON DELETE RESTRICT,
    title TEXT NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    priority TEXT NOT NULL DEFAULT 'NORMAL' CHECK (priority IN ('LOW', 'NORMAL', 'HIGH', 'URGENT')),
    status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'CANCELLED')),
    requires_photo_evidence BOOLEAN NOT NULL DEFAULT TRUE,
    due_at TIMESTAMPTZ,
    created_by_uid UUID NOT NULL REFERENCES public.users(id) ON DELETE RESTRICT,
    created_by_name TEXT NOT NULL DEFAULT '',
    updated_by_uid UUID REFERENCES public.users(id) ON DELETE SET NULL,
    cancelled_by_uid UUID REFERENCES public.users(id) ON DELETE SET NULL,
    cancelled_at TIMESTAMPTZ,
    cancellation_reason TEXT,
    version INT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
ALTER TABLE public.tasks ENABLE ROW LEVEL SECURITY;

CREATE INDEX IF NOT EXISTS idx_tasks_org_status_due
    ON public.tasks (organization_id, status, due_at, created_at DESC);

CREATE TABLE IF NOT EXISTS public.task_assignments (
    id TEXT PRIMARY KEY,
    task_id TEXT NOT NULL REFERENCES public.tasks(id) ON DELETE CASCADE,
    organization_id TEXT NOT NULL REFERENCES public.organizations(id) ON DELETE RESTRICT,
    assignee_uid UUID NOT NULL REFERENCES public.users(id) ON DELETE RESTRICT,
    assignee_name TEXT NOT NULL DEFAULT '',
    status TEXT NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'IN_PROGRESS', 'SUBMITTED', 'CORRECTION_REQUESTED', 'APPROVED', 'CANCELLED')),
    started_at TIMESTAMPTZ,
    submitted_at TIMESTAMPTZ,
    reviewed_at TIMESTAMPTZ,
    reviewed_by_uid UUID REFERENCES public.users(id) ON DELETE SET NULL,
    reviewed_by_name TEXT,
    review_comment TEXT,
    employee_comment TEXT,
    version INT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (task_id, assignee_uid)
);
ALTER TABLE public.task_assignments ENABLE ROW LEVEL SECURITY;

CREATE INDEX IF NOT EXISTS idx_task_assignments_org_assignee_status
    ON public.task_assignments (organization_id, assignee_uid, status, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_task_assignments_task_status
    ON public.task_assignments (task_id, status);

CREATE TABLE IF NOT EXISTS public.task_evidences (
    id TEXT PRIMARY KEY,
    task_id TEXT NOT NULL REFERENCES public.tasks(id) ON DELETE CASCADE,
    assignment_id TEXT NOT NULL REFERENCES public.task_assignments(id) ON DELETE CASCADE,
    organization_id TEXT NOT NULL REFERENCES public.organizations(id) ON DELETE RESTRICT,
    uploaded_by_uid UUID NOT NULL REFERENCES public.users(id) ON DELETE RESTRICT,
    uploaded_by_name TEXT NOT NULL DEFAULT '',
    drive_row_id TEXT REFERENCES public.drive_files(id) ON DELETE SET NULL,
    drive_file_id TEXT,
    storage_path TEXT NOT NULL,
    sha256_hash TEXT NOT NULL DEFAULT '',
    compressed_bytes BIGINT NOT NULL DEFAULT 0,
    mime_type TEXT NOT NULL DEFAULT 'image/jpeg',
    caption TEXT,
    operation_id TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
ALTER TABLE public.task_evidences ENABLE ROW LEVEL SECURITY;

CREATE INDEX IF NOT EXISTS idx_task_evidences_assignment
    ON public.task_evidences (assignment_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_task_evidences_org_drive
    ON public.task_evidences (organization_id, drive_file_id)
    WHERE drive_file_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_task_evidences_org_sha
    ON public.task_evidences (organization_id, sha256_hash)
    WHERE sha256_hash <> '';

CREATE UNIQUE INDEX IF NOT EXISTS uq_task_evidences_org_operation
    ON public.task_evidences (organization_id, operation_id)
    WHERE operation_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS public.task_events (
    id TEXT PRIMARY KEY,
    task_id TEXT NOT NULL REFERENCES public.tasks(id) ON DELETE CASCADE,
    assignment_id TEXT REFERENCES public.task_assignments(id) ON DELETE CASCADE,
    organization_id TEXT NOT NULL REFERENCES public.organizations(id) ON DELETE RESTRICT,
    event_type TEXT NOT NULL,
    actor_uid UUID NOT NULL REFERENCES public.users(id) ON DELETE RESTRICT,
    actor_name TEXT NOT NULL DEFAULT '',
    actor_role TEXT NOT NULL DEFAULT '',
    comment TEXT,
    metadata JSONB NOT NULL DEFAULT '{}'::JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
ALTER TABLE public.task_events ENABLE ROW LEVEL SECURITY;

CREATE INDEX IF NOT EXISTS idx_task_events_task_created
    ON public.task_events (task_id, created_at DESC);

-- 3. Tablas del módulo Comunicados Internos (sin notificaciones push ni FCM)
CREATE TABLE IF NOT EXISTS public.announcements (
    id TEXT PRIMARY KEY,
    organization_id TEXT NOT NULL REFERENCES public.organizations(id) ON DELETE RESTRICT,
    title TEXT NOT NULL,
    message TEXT NOT NULL,
    priority TEXT NOT NULL DEFAULT 'NORMAL' CHECK (priority IN ('NORMAL', 'IMPORTANT')),
    audience_type TEXT NOT NULL DEFAULT 'ALL' CHECK (audience_type IN ('ALL', 'SELECTED')),
    requires_read_confirmation BOOLEAN NOT NULL DEFAULT FALSE,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    created_by_uid UUID NOT NULL REFERENCES public.users(id) ON DELETE RESTRICT,
    created_by_name TEXT NOT NULL DEFAULT '',
    updated_by_uid UUID REFERENCES public.users(id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
ALTER TABLE public.announcements ENABLE ROW LEVEL SECURITY;

CREATE INDEX IF NOT EXISTS idx_announcements_org_created
    ON public.announcements (organization_id, is_active, created_at DESC);

CREATE TABLE IF NOT EXISTS public.announcement_targets (
    announcement_id TEXT NOT NULL REFERENCES public.announcements(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    organization_id TEXT NOT NULL REFERENCES public.organizations(id) ON DELETE RESTRICT,
    PRIMARY KEY (announcement_id, user_id)
);
ALTER TABLE public.announcement_targets ENABLE ROW LEVEL SECURITY;

CREATE INDEX IF NOT EXISTS idx_announcement_targets_user
    ON public.announcement_targets (organization_id, user_id);

CREATE TABLE IF NOT EXISTS public.announcement_reads (
    id TEXT PRIMARY KEY,
    announcement_id TEXT NOT NULL REFERENCES public.announcements(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES public.users(id) ON DELETE RESTRICT,
    user_name TEXT NOT NULL DEFAULT '',
    organization_id TEXT NOT NULL REFERENCES public.organizations(id) ON DELETE RESTRICT,
    read_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    confirmed_at TIMESTAMPTZ,
    UNIQUE (announcement_id, user_id)
);
ALTER TABLE public.announcement_reads ENABLE ROW LEVEL SECURITY;

CREATE INDEX IF NOT EXISTS idx_announcement_reads_ann
    ON public.announcement_reads (announcement_id, read_at DESC);

CREATE INDEX IF NOT EXISTS idx_announcement_reads_org_user
    ON public.announcement_reads (organization_id, user_id);

-- 4. RLS estricto con aislamiento por organización y rol (escrituras directas bloqueadas; todo pasa por RPCs validados)
REVOKE ALL ON public.tasks FROM PUBLIC, anon, authenticated;
REVOKE ALL ON public.task_assignments FROM PUBLIC, anon, authenticated;
REVOKE ALL ON public.task_evidences FROM PUBLIC, anon, authenticated;
REVOKE ALL ON public.task_events FROM PUBLIC, anon, authenticated;
REVOKE ALL ON public.announcements FROM PUBLIC, anon, authenticated;
REVOKE ALL ON public.announcement_targets FROM PUBLIC, anon, authenticated;
REVOKE ALL ON public.announcement_reads FROM PUBLIC, anon, authenticated;

GRANT SELECT ON public.tasks, public.task_assignments, public.task_evidences, public.task_events,
    public.announcements, public.announcement_targets, public.announcement_reads TO authenticated;
GRANT ALL PRIVILEGES ON public.tasks, public.task_assignments, public.task_evidences, public.task_events,
    public.announcements, public.announcement_targets, public.announcement_reads TO service_role;

DROP POLICY IF EXISTS p_tasks_select ON public.tasks;
CREATE POLICY p_tasks_select ON public.tasks
FOR SELECT USING (
    EXISTS (
        SELECT 1 FROM public.users u
        WHERE u.id = auth.uid()
          AND u.active = TRUE
          AND u.status = 'ACTIVE'
          AND u.organization_id = tasks.organization_id
          AND (
              u.role = 'ADMIN'
              OR EXISTS (
                  SELECT 1 FROM public.task_assignments ta
                  WHERE ta.task_id = tasks.id
                    AND ta.assignee_uid = u.id
                    AND ta.organization_id = u.organization_id
              )
          )
    )
);

DROP POLICY IF EXISTS p_tasks_block_insert ON public.tasks;
CREATE POLICY p_tasks_block_insert ON public.tasks FOR INSERT WITH CHECK (FALSE);
DROP POLICY IF EXISTS p_tasks_block_update ON public.tasks;
CREATE POLICY p_tasks_block_update ON public.tasks FOR UPDATE USING (FALSE) WITH CHECK (FALSE);
DROP POLICY IF EXISTS p_tasks_block_delete ON public.tasks;
CREATE POLICY p_tasks_block_delete ON public.tasks FOR DELETE USING (FALSE);

DROP POLICY IF EXISTS p_task_assignments_select ON public.task_assignments;
CREATE POLICY p_task_assignments_select ON public.task_assignments
FOR SELECT USING (
    EXISTS (
        SELECT 1 FROM public.users u
        WHERE u.id = auth.uid()
          AND u.active = TRUE
          AND u.status = 'ACTIVE'
          AND u.organization_id = task_assignments.organization_id
          AND (u.role = 'ADMIN' OR task_assignments.assignee_uid = u.id)
    )
);
DROP POLICY IF EXISTS p_task_assignments_block_insert ON public.task_assignments;
CREATE POLICY p_task_assignments_block_insert ON public.task_assignments FOR INSERT WITH CHECK (FALSE);
DROP POLICY IF EXISTS p_task_assignments_block_update ON public.task_assignments;
CREATE POLICY p_task_assignments_block_update ON public.task_assignments FOR UPDATE USING (FALSE) WITH CHECK (FALSE);
DROP POLICY IF EXISTS p_task_assignments_block_delete ON public.task_assignments;
CREATE POLICY p_task_assignments_block_delete ON public.task_assignments FOR DELETE USING (FALSE);

DROP POLICY IF EXISTS p_task_evidences_select ON public.task_evidences;
CREATE POLICY p_task_evidences_select ON public.task_evidences
FOR SELECT USING (
    EXISTS (
        SELECT 1 FROM public.users u
        WHERE u.id = auth.uid()
          AND u.active = TRUE
          AND u.status = 'ACTIVE'
          AND u.organization_id = task_evidences.organization_id
          AND (
              u.role = 'ADMIN'
              OR EXISTS (
                  SELECT 1 FROM public.task_assignments ta
                  WHERE ta.id = task_evidences.assignment_id
                    AND ta.assignee_uid = u.id
              )
          )
    )
);
DROP POLICY IF EXISTS p_task_evidences_block_insert ON public.task_evidences;
CREATE POLICY p_task_evidences_block_insert ON public.task_evidences FOR INSERT WITH CHECK (FALSE);
DROP POLICY IF EXISTS p_task_evidences_block_update ON public.task_evidences;
CREATE POLICY p_task_evidences_block_update ON public.task_evidences FOR UPDATE USING (FALSE) WITH CHECK (FALSE);
DROP POLICY IF EXISTS p_task_evidences_block_delete ON public.task_evidences;
CREATE POLICY p_task_evidences_block_delete ON public.task_evidences FOR DELETE USING (FALSE);

DROP POLICY IF EXISTS p_task_events_select ON public.task_events;
CREATE POLICY p_task_events_select ON public.task_events
FOR SELECT USING (
    EXISTS (
        SELECT 1 FROM public.users u
        WHERE u.id = auth.uid()
          AND u.active = TRUE
          AND u.status = 'ACTIVE'
          AND u.organization_id = task_events.organization_id
          AND (
              u.role = 'ADMIN'
              OR EXISTS (
                  SELECT 1 FROM public.task_assignments ta
                  WHERE ta.task_id = task_events.task_id
                    AND ta.assignee_uid = u.id
              )
          )
    )
);
DROP POLICY IF EXISTS p_task_events_block_insert ON public.task_events;
CREATE POLICY p_task_events_block_insert ON public.task_events FOR INSERT WITH CHECK (FALSE);
DROP POLICY IF EXISTS p_task_events_block_update ON public.task_events;
CREATE POLICY p_task_events_block_update ON public.task_events FOR UPDATE USING (FALSE) WITH CHECK (FALSE);
DROP POLICY IF EXISTS p_task_events_block_delete ON public.task_events;
CREATE POLICY p_task_events_block_delete ON public.task_events FOR DELETE USING (FALSE);

DROP POLICY IF EXISTS p_announcements_select ON public.announcements;
CREATE POLICY p_announcements_select ON public.announcements
FOR SELECT USING (
    EXISTS (
        SELECT 1 FROM public.users u
        WHERE u.id = auth.uid()
          AND u.active = TRUE
          AND u.status = 'ACTIVE'
          AND u.organization_id = announcements.organization_id
          AND (
              u.role = 'ADMIN'
              OR announcements.audience_type = 'ALL'
              OR EXISTS (
                  SELECT 1 FROM public.announcement_targets t
                  WHERE t.announcement_id = announcements.id
                    AND t.user_id = u.id
                    AND t.organization_id = u.organization_id
              )
          )
    )
);
DROP POLICY IF EXISTS p_announcements_block_insert ON public.announcements;
CREATE POLICY p_announcements_block_insert ON public.announcements FOR INSERT WITH CHECK (FALSE);
DROP POLICY IF EXISTS p_announcements_block_update ON public.announcements;
CREATE POLICY p_announcements_block_update ON public.announcements FOR UPDATE USING (FALSE) WITH CHECK (FALSE);
DROP POLICY IF EXISTS p_announcements_block_delete ON public.announcements;
CREATE POLICY p_announcements_block_delete ON public.announcements FOR DELETE USING (FALSE);

DROP POLICY IF EXISTS p_announcement_targets_select ON public.announcement_targets;
CREATE POLICY p_announcement_targets_select ON public.announcement_targets
FOR SELECT USING (
    EXISTS (
        SELECT 1 FROM public.users u
        WHERE u.id = auth.uid()
          AND u.active = TRUE
          AND u.status = 'ACTIVE'
          AND u.organization_id = announcement_targets.organization_id
          AND (u.role = 'ADMIN' OR announcement_targets.user_id = u.id)
    )
);
DROP POLICY IF EXISTS p_announcement_targets_block_insert ON public.announcement_targets;
CREATE POLICY p_announcement_targets_block_insert ON public.announcement_targets FOR INSERT WITH CHECK (FALSE);
DROP POLICY IF EXISTS p_announcement_targets_block_update ON public.announcement_targets;
CREATE POLICY p_announcement_targets_block_update ON public.announcement_targets FOR UPDATE USING (FALSE) WITH CHECK (FALSE);
DROP POLICY IF EXISTS p_announcement_targets_block_delete ON public.announcement_targets;
CREATE POLICY p_announcement_targets_block_delete ON public.announcement_targets FOR DELETE USING (FALSE);

DROP POLICY IF EXISTS p_announcement_reads_select ON public.announcement_reads;
CREATE POLICY p_announcement_reads_select ON public.announcement_reads
FOR SELECT USING (
    EXISTS (
        SELECT 1 FROM public.users u
        WHERE u.id = auth.uid()
          AND u.active = TRUE
          AND u.status = 'ACTIVE'
          AND u.organization_id = announcement_reads.organization_id
          AND (u.role = 'ADMIN' OR announcement_reads.user_id = u.id)
    )
);
DROP POLICY IF EXISTS p_announcement_reads_block_insert ON public.announcement_reads;
CREATE POLICY p_announcement_reads_block_insert ON public.announcement_reads FOR INSERT WITH CHECK (FALSE);
DROP POLICY IF EXISTS p_announcement_reads_block_update ON public.announcement_reads;
CREATE POLICY p_announcement_reads_block_update ON public.announcement_reads FOR UPDATE USING (FALSE) WITH CHECK (FALSE);
DROP POLICY IF EXISTS p_announcement_reads_block_delete ON public.announcement_reads;
CREATE POLICY p_announcement_reads_block_delete ON public.announcement_reads FOR DELETE USING (FALSE);

-- Trigger de protección: impide editar título/mensaje/prioridad/confirmación de comunicado ya leído
CREATE OR REPLACE FUNCTION public.fn_guard_announcement_immutable_once_read()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    IF (
        NEW.title IS DISTINCT FROM OLD.title
        OR NEW.message IS DISTINCT FROM OLD.message
        OR NEW.priority IS DISTINCT FROM OLD.priority
        OR NEW.audience_type IS DISTINCT FROM OLD.audience_type
        OR NEW.requires_read_confirmation IS DISTINCT FROM OLD.requires_read_confirmation
    ) THEN
        IF EXISTS (
            SELECT 1 FROM public.announcement_reads ar
            WHERE ar.announcement_id = OLD.id
        ) THEN
            RAISE EXCEPTION 'No se puede modificar un comunicado que ya fue leído por el personal.';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS trg_announcements_no_silent_edit ON public.announcements;
CREATE TRIGGER trg_announcements_no_silent_edit
BEFORE UPDATE ON public.announcements
FOR EACH ROW
EXECUTE FUNCTION public.fn_guard_announcement_immutable_once_read();

-- =============================================================================
-- 5. RPCs transaccionales y seguros para Tareas y Comunicados
-- =============================================================================

CREATE OR REPLACE FUNCTION public.fn_create_task(
    p_title TEXT,
    p_description TEXT DEFAULT '',
    p_priority TEXT DEFAULT 'NORMAL',
    p_requires_photo BOOLEAN DEFAULT TRUE,
    p_due_at TIMESTAMPTZ DEFAULT NULL,
    p_assignee_uids UUID[] DEFAULT ARRAY[]::UUID[],
    p_operation_id TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_task_id TEXT;
    v_clean_title TEXT := TRIM(COALESCE(p_title, ''));
    v_clean_desc TEXT := TRIM(COALESCE(p_description, ''));
    v_priority TEXT := UPPER(TRIM(COALESCE(p_priority, 'NORMAL')));
    v_valid_assignees UUID[];
    v_assignee RECORD;
    v_assigned_count INT := 0;
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND OR v_actor.role <> 'ADMIN' THEN
        RAISE EXCEPTION 'Solo un Administrador activo puede crear tareas.';
    END IF;

    IF LENGTH(v_clean_title) < 3 THEN
        RAISE EXCEPTION 'El título de la tarea es obligatorio (mínimo 3 caracteres).';
    END IF;
    IF v_priority NOT IN ('LOW', 'NORMAL', 'HIGH', 'URGENT') THEN
        RAISE EXCEPTION 'Prioridad inválida: %', v_priority;
    END IF;

    SELECT ARRAY_AGG(DISTINCT u.id)
    INTO v_valid_assignees
    FROM public.users u
    WHERE u.id = ANY(COALESCE(p_assignee_uids, ARRAY[]::UUID[]))
      AND u.organization_id = v_actor.organization_id
      AND u.active = TRUE
      AND u.status = 'ACTIVE';

    IF v_valid_assignees IS NULL OR CARDINALITY(v_valid_assignees) = 0 THEN
        RAISE EXCEPTION 'Debes asignar la tarea al menos a un empleado activo de la organización.';
    END IF;

    v_task_id := COALESCE(
        NULLIF(TRIM(COALESCE(p_operation_id, '')), ''),
        'tsk_' || REPLACE(gen_random_uuid()::TEXT, '-', '')
    );

    -- Idempotencia si se reintenta con el mismo operation_id
    IF EXISTS (
        SELECT 1 FROM public.tasks t
        WHERE t.id = v_task_id AND t.organization_id = v_actor.organization_id
    ) THEN
        RETURN jsonb_build_object('task_id', v_task_id, 'idempotent_replay', TRUE);
    END IF;

    INSERT INTO public.tasks (
        id, organization_id, title, description, priority, status,
        requires_photo_evidence, due_at, created_by_uid, created_by_name,
        updated_by_uid, version
    )
    VALUES (
        v_task_id, v_actor.organization_id, LEFT(v_clean_title, 180), LEFT(v_clean_desc, 2000),
        v_priority, 'ACTIVE', COALESCE(p_requires_photo, TRUE), p_due_at,
        v_actor.id, v_actor.display_name, v_actor.id, 1
    );

    FOR v_assignee IN
        SELECT u.id, u.display_name
        FROM public.users u
        WHERE u.id = ANY(v_valid_assignees)
          AND u.organization_id = v_actor.organization_id
    LOOP
        INSERT INTO public.task_assignments (
            id, task_id, organization_id, assignee_uid, assignee_name, status, version
        )
        VALUES (
            'tsa_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
            v_task_id,
            v_actor.organization_id,
            v_assignee.id,
            v_assignee.display_name,
            'PENDING',
            1
        )
        ON CONFLICT (task_id, assignee_uid) DO NOTHING;
        v_assigned_count := v_assigned_count + 1;
    END LOOP;

    INSERT INTO public.task_events (
        id, task_id, assignment_id, organization_id, event_type,
        actor_uid, actor_name, actor_role, comment, metadata
    )
    VALUES (
        'tev_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        v_task_id, NULL, v_actor.organization_id, 'TASK_CREATED',
        v_actor.id, v_actor.display_name, v_actor.role,
        LEFT(v_clean_title, 180),
        jsonb_build_object('assigned_count', v_assigned_count, 'priority', v_priority)
    );

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, metadata, summary, organization_id, created_at
    )
    VALUES (
        'aud_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        'TASK_CREATED',
        v_actor.id,
        v_actor.display_name,
        v_actor.role,
        'tasks',
        v_task_id,
        'Creación administrativa de tarea',
        jsonb_build_object('priority', v_priority, 'assigned_count', v_assigned_count),
        'Tarea creada: ' || LEFT(v_clean_title, 120) || ' (' || v_assigned_count || ' asignado(s))',
        v_actor.organization_id,
        NOW()
    );

    RETURN jsonb_build_object(
        'task_id', v_task_id,
        'assigned_count', v_assigned_count,
        'idempotent_replay', FALSE
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_update_task(
    p_task_id TEXT,
    p_title TEXT,
    p_description TEXT DEFAULT '',
    p_priority TEXT DEFAULT 'NORMAL',
    p_requires_photo BOOLEAN DEFAULT TRUE,
    p_due_at TIMESTAMPTZ DEFAULT NULL,
    p_assignee_uids UUID[] DEFAULT ARRAY[]::UUID[],
    p_audit_reason TEXT DEFAULT 'Actualización administrativa de tarea',
    p_expected_version INT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_task public.tasks%ROWTYPE;
    v_clean_title TEXT := TRIM(COALESCE(p_title, ''));
    v_clean_reason TEXT := TRIM(COALESCE(p_audit_reason, ''));
    v_priority TEXT := UPPER(TRIM(COALESCE(p_priority, 'NORMAL')));
    v_valid_assignees UUID[];
    v_assignee RECORD;
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND OR v_actor.role <> 'ADMIN' THEN
        RAISE EXCEPTION 'Solo un Administrador activo puede editar tareas.';
    END IF;

    SELECT * INTO v_task
    FROM public.tasks
    WHERE id = p_task_id AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Tarea no encontrada.';
    END IF;
    IF v_task.status = 'CANCELLED' THEN
        RAISE EXCEPTION 'No se puede editar una tarea cancelada.';
    END IF;
    IF p_expected_version IS NOT NULL AND v_task.version <> p_expected_version THEN
        RAISE EXCEPTION 'CONFLICT: La tarea fue actualizada por otro usuario (versión %).', v_task.version;
    END IF;
    IF LENGTH(v_clean_title) < 3 THEN
        RAISE EXCEPTION 'El título es obligatorio.';
    END IF;
    IF LENGTH(v_clean_reason) < 4 THEN
        RAISE EXCEPTION 'Indica el motivo del cambio (mínimo 4 caracteres).';
    END IF;
    IF v_priority NOT IN ('LOW', 'NORMAL', 'HIGH', 'URGENT') THEN
        RAISE EXCEPTION 'Prioridad inválida.';
    END IF;

    UPDATE public.tasks
    SET title = LEFT(v_clean_title, 180),
        description = LEFT(TRIM(COALESCE(p_description, '')), 2000),
        priority = v_priority,
        requires_photo_evidence = COALESCE(p_requires_photo, TRUE),
        due_at = p_due_at,
        updated_by_uid = v_actor.id,
        version = v_task.version + 1,
        updated_at = NOW()
    WHERE id = v_task.id;

    IF p_assignee_uids IS NOT NULL AND CARDINALITY(p_assignee_uids) > 0 THEN
        SELECT ARRAY_AGG(DISTINCT u.id)
        INTO v_valid_assignees
        FROM public.users u
        WHERE u.id = ANY(p_assignee_uids)
          AND u.organization_id = v_actor.organization_id
          AND u.active = TRUE
          AND u.status = 'ACTIVE';

        IF v_valid_assignees IS NOT NULL AND CARDINALITY(v_valid_assignees) > 0 THEN
            -- Cancela asignaciones removidas que aún no hayan sido aprobadas
            UPDATE public.task_assignments
            SET status = 'CANCELLED',
                review_comment = 'Reasignación administrativa: ' || LEFT(v_clean_reason, 200),
                version = version + 1,
                updated_at = NOW()
            WHERE task_id = v_task.id
              AND organization_id = v_actor.organization_id
              AND status IN ('PENDING', 'IN_PROGRESS', 'CORRECTION_REQUESTED')
              AND NOT (assignee_uid = ANY(v_valid_assignees));

            FOR v_assignee IN
                SELECT u.id, u.display_name
                FROM public.users u
                WHERE u.id = ANY(v_valid_assignees)
                  AND u.organization_id = v_actor.organization_id
            LOOP
                INSERT INTO public.task_assignments (
                    id, task_id, organization_id, assignee_uid, assignee_name, status, version
                )
                VALUES (
                    'tsa_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
                    v_task.id,
                    v_actor.organization_id,
                    v_assignee.id,
                    v_assignee.display_name,
                    'PENDING',
                    1
                )
                ON CONFLICT (task_id, assignee_uid) DO UPDATE
                SET assignee_name = EXCLUDED.assignee_name,
                    status = CASE WHEN public.task_assignments.status = 'CANCELLED' THEN 'PENDING' ELSE public.task_assignments.status END,
                    version = public.task_assignments.version + 1,
                    updated_at = NOW();
            END LOOP;
        END IF;
    END IF;

    INSERT INTO public.task_events (
        id, task_id, assignment_id, organization_id, event_type,
        actor_uid, actor_name, actor_role, comment, metadata
    )
    VALUES (
        'tev_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        v_task.id, NULL, v_actor.organization_id, 'TASK_EDITED',
        v_actor.id, v_actor.display_name, v_actor.role,
        LEFT(v_clean_reason, 400),
        jsonb_build_object('new_version', v_task.version + 1, 'priority', v_priority)
    );

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, summary, organization_id, created_at
    )
    VALUES (
        'aud_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        'TASK_EDITED',
        v_actor.id,
        v_actor.display_name,
        v_actor.role,
        'tasks',
        v_task.id,
        LEFT(v_clean_reason, 300),
        'Tarea editada: ' || LEFT(v_clean_title, 120),
        v_actor.organization_id,
        NOW()
    );

    RETURN jsonb_build_object('task_id', v_task.id, 'version', v_task.version + 1);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_cancel_task(
    p_task_id TEXT,
    p_reason TEXT
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_task public.tasks%ROWTYPE;
    v_clean_reason TEXT := TRIM(COALESCE(p_reason, ''));
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND OR v_actor.role <> 'ADMIN' THEN
        RAISE EXCEPTION 'Solo un Administrador activo puede cancelar tareas.';
    END IF;
    IF LENGTH(v_clean_reason) < 4 THEN
        RAISE EXCEPTION 'El motivo de cancelación es obligatorio (mínimo 4 caracteres).';
    END IF;

    SELECT * INTO v_task
    FROM public.tasks
    WHERE id = p_task_id AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Tarea no encontrada.';
    END IF;
    IF v_task.status = 'CANCELLED' THEN
        RETURN jsonb_build_object('task_id', v_task.id, 'already_cancelled', TRUE);
    END IF;

    UPDATE public.tasks
    SET status = 'CANCELLED',
        cancelled_by_uid = v_actor.id,
        cancelled_at = NOW(),
        cancellation_reason = LEFT(v_clean_reason, 400),
        updated_by_uid = v_actor.id,
        version = v_task.version + 1,
        updated_at = NOW()
    WHERE id = v_task.id;

    UPDATE public.task_assignments
    SET status = 'CANCELLED',
        review_comment = 'Cancelada: ' || LEFT(v_clean_reason, 300),
        version = version + 1,
        updated_at = NOW()
    WHERE task_id = v_task.id
      AND organization_id = v_actor.organization_id
      AND status <> 'APPROVED';

    INSERT INTO public.task_events (
        id, task_id, assignment_id, organization_id, event_type,
        actor_uid, actor_name, actor_role, comment
    )
    VALUES (
        'tev_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        v_task.id, NULL, v_actor.organization_id, 'TASK_CANCELLED',
        v_actor.id, v_actor.display_name, v_actor.role,
        LEFT(v_clean_reason, 400)
    );

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, summary, organization_id, created_at
    )
    VALUES (
        'aud_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        'TASK_CANCELLED',
        v_actor.id,
        v_actor.display_name,
        v_actor.role,
        'tasks',
        v_task.id,
        LEFT(v_clean_reason, 300),
        'Tarea cancelada: ' || LEFT(v_task.title, 120),
        v_actor.organization_id,
        NOW()
    );

    RETURN jsonb_build_object('task_id', v_task.id, 'cancelled', TRUE);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_employee_update_task_assignment(
    p_assignment_id TEXT,
    p_target_status TEXT,
    p_comment TEXT DEFAULT NULL,
    p_expected_version INT DEFAULT NULL,
    p_operation_id TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_assignment public.task_assignments%ROWTYPE;
    v_task public.tasks%ROWTYPE;
    v_target TEXT := UPPER(TRIM(COALESCE(p_target_status, '')));
    v_clean_comment TEXT := NULLIF(TRIM(COALESCE(p_comment, '')), '');
    v_ev_count INT := 0;
    v_event_type TEXT;
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Tu cuenta debe estar activa en MATHERRAM.';
    END IF;

    IF v_target NOT IN ('IN_PROGRESS', 'SUBMITTED') THEN
        RAISE EXCEPTION 'El empleado solo puede marcar inicio o enviar a revisión.';
    END IF;

    SELECT * INTO v_assignment
    FROM public.task_assignments
    WHERE id = p_assignment_id AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Asignación no encontrada.';
    END IF;

    IF v_assignment.assignee_uid <> v_actor.id THEN
        RAISE EXCEPTION 'No tienes permiso para modificar asignaciones de otro empleado.';
    END IF;

    SELECT * INTO v_task
    FROM public.tasks
    WHERE id = v_assignment.task_id AND organization_id = v_actor.organization_id;
    IF NOT FOUND OR v_task.status = 'CANCELLED' THEN
        RAISE EXCEPTION 'La tarea fue cancelada o no existe.';
    END IF;

    IF v_assignment.status IN ('APPROVED', 'CANCELLED') THEN
        RAISE EXCEPTION 'Esta asignación ya no admite cambios (estado actual: %).', v_assignment.status;
    END IF;

    IF p_expected_version IS NOT NULL AND v_assignment.version > p_expected_version THEN
        RAISE EXCEPTION 'CONFLICT: La asignación cambió en el servidor (versión %). Sincroniza antes de continuar.', v_assignment.version;
    END IF;

    IF v_target = 'SUBMITTED' AND v_task.requires_photo_evidence THEN
        SELECT COUNT(*) INTO v_ev_count
        FROM public.task_evidences te
        WHERE te.assignment_id = v_assignment.id
          AND te.organization_id = v_actor.organization_id;
        IF v_ev_count = 0 THEN
            RAISE EXCEPTION 'Esta tarea requiere adjuntar al menos una fotografía de evidencia antes de enviarla a revisión.';
        END IF;
    END IF;

    UPDATE public.task_assignments
    SET status = v_target,
        started_at = CASE WHEN started_at IS NULL AND v_target IN ('IN_PROGRESS', 'SUBMITTED') THEN NOW() ELSE started_at END,
        submitted_at = CASE WHEN v_target = 'SUBMITTED' THEN NOW() ELSE submitted_at END,
        employee_comment = COALESCE(LEFT(v_clean_comment, 1000), employee_comment),
        version = v_assignment.version + 1,
        updated_at = NOW()
    WHERE id = v_assignment.id;

    v_event_type := CASE WHEN v_target = 'IN_PROGRESS' THEN 'ASSIGNMENT_STARTED' ELSE 'ASSIGNMENT_SUBMITTED' END;

    INSERT INTO public.task_events (
        id, task_id, assignment_id, organization_id, event_type,
        actor_uid, actor_name, actor_role, comment, metadata
    )
    VALUES (
        'tev_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        v_task.id, v_assignment.id, v_actor.organization_id, v_event_type,
        v_actor.id, v_actor.display_name, v_actor.role,
        LEFT(COALESCE(v_clean_comment, v_event_type), 500),
        jsonb_build_object('operation_id', p_operation_id, 'evidence_count', v_ev_count)
    );

    RETURN jsonb_build_object(
        'assignment_id', v_assignment.id,
        'status', v_target,
        'version', v_assignment.version + 1
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_attach_task_evidence(
    p_assignment_id TEXT,
    p_drive_row_id TEXT,
    p_drive_file_id TEXT,
    p_storage_path TEXT,
    p_sha256_hash TEXT,
    p_compressed_bytes BIGINT,
    p_mime_type TEXT DEFAULT 'image/jpeg',
    p_caption TEXT DEFAULT NULL,
    p_operation_id TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_assignment public.task_assignments%ROWTYPE;
    v_task public.tasks%ROWTYPE;
    v_existing_id TEXT;
    v_ev_id TEXT;
    v_drive_row public.drive_files%ROWTYPE;
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Usuario inactivo.';
    END IF;

    IF p_operation_id IS NOT NULL AND TRIM(p_operation_id) <> '' THEN
        SELECT id INTO v_existing_id
        FROM public.task_evidences
        WHERE organization_id = v_actor.organization_id
          AND operation_id = TRIM(p_operation_id)
        LIMIT 1;
        IF v_existing_id IS NOT NULL THEN
            RETURN jsonb_build_object('evidence_id', v_existing_id, 'idempotent_replay', TRUE);
        END IF;
    END IF;

    SELECT * INTO v_assignment
    FROM public.task_assignments
    WHERE id = p_assignment_id AND organization_id = v_actor.organization_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Asignación no encontrada.';
    END IF;

    IF v_actor.role <> 'ADMIN' AND v_assignment.assignee_uid <> v_actor.id THEN
        RAISE EXCEPTION 'No puedes adjuntar evidencias a tareas de otro empleado.';
    END IF;

    SELECT * INTO v_task
    FROM public.tasks
    WHERE id = v_assignment.task_id AND organization_id = v_actor.organization_id;
    IF NOT FOUND OR v_task.status = 'CANCELLED' THEN
        RAISE EXCEPTION 'La tarea está cancelada.';
    END IF;

    IF p_drive_row_id IS NOT NULL AND TRIM(p_drive_row_id) <> '' THEN
        SELECT * INTO v_drive_row
        FROM public.drive_files
        WHERE id = TRIM(p_drive_row_id) AND organization_id = v_actor.organization_id;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Referencia de archivo en Google Drive inválida para esta organización.';
        END IF;
    END IF;

    v_ev_id := 'tev_img_' || REPLACE(gen_random_uuid()::TEXT, '-', '');

    INSERT INTO public.task_evidences (
        id, task_id, assignment_id, organization_id,
        uploaded_by_uid, uploaded_by_name,
        drive_row_id, drive_file_id, storage_path,
        sha256_hash, compressed_bytes, mime_type, caption, operation_id
    )
    VALUES (
        v_ev_id, v_assignment.task_id, v_assignment.id, v_actor.organization_id,
        v_actor.id, v_actor.display_name,
        NULLIF(TRIM(COALESCE(p_drive_row_id, '')), ''),
        NULLIF(TRIM(COALESCE(p_drive_file_id, '')), ''),
        p_storage_path,
        LOWER(TRIM(COALESCE(p_sha256_hash, ''))),
        GREATEST(0, COALESCE(p_compressed_bytes, 0)),
        COALESCE(NULLIF(TRIM(COALESCE(p_mime_type, '')), ''), 'image/jpeg'),
        NULLIF(TRIM(COALESCE(p_caption, '')), ''),
        NULLIF(TRIM(COALESCE(p_operation_id, '')), '')
    );

    INSERT INTO public.task_events (
        id, task_id, assignment_id, organization_id, event_type,
        actor_uid, actor_name, actor_role, comment, metadata
    )
    VALUES (
        'tev_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        v_assignment.task_id, v_assignment.id, v_actor.organization_id, 'EVIDENCE_ATTACHED',
        v_actor.id, v_actor.display_name, v_actor.role,
        COALESCE(NULLIF(TRIM(COALESCE(p_caption, '')), ''), 'Evidencia fotográfica adjunta'),
        jsonb_build_object('evidence_id', v_ev_id, 'bytes', COALESCE(p_compressed_bytes, 0))
    );

    RETURN jsonb_build_object('evidence_id', v_ev_id, 'idempotent_replay', FALSE);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_review_task_assignment(
    p_assignment_id TEXT,
    p_decision TEXT,
    p_comment TEXT DEFAULT NULL,
    p_expected_version INT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_assignment public.task_assignments%ROWTYPE;
    v_decision TEXT := UPPER(TRIM(COALESCE(p_decision, '')));
    v_clean_comment TEXT := TRIM(COALESCE(p_comment, ''));
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND OR v_actor.role <> 'ADMIN' THEN
        RAISE EXCEPTION 'Solo un Administrador activo puede aprobar entregas o solicitar correcciones.';
    END IF;

    IF v_decision NOT IN ('APPROVED', 'CORRECTION_REQUESTED') THEN
        RAISE EXCEPTION 'Decisión inválida. Usa APPROVED o CORRECTION_REQUESTED.';
    END IF;

    SELECT * INTO v_assignment
    FROM public.task_assignments
    WHERE id = p_assignment_id AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Asignación no encontrada.';
    END IF;

    IF v_assignment.assignee_uid = v_actor.id THEN
        RAISE EXCEPTION 'Un usuario no puede aprobar ni dictaminar sus propias entregas.';
    END IF;

    IF v_assignment.status = 'CANCELLED' THEN
        RAISE EXCEPTION 'No se puede revisar una asignación cancelada.';
    END IF;

    IF p_expected_version IS NOT NULL AND v_assignment.version > p_expected_version THEN
        RAISE EXCEPTION 'CONFLICT: La entrega cambió recientemente en el servidor (versión %).', v_assignment.version;
    END IF;

    IF v_decision = 'CORRECTION_REQUESTED' AND LENGTH(v_clean_comment) < 4 THEN
        RAISE EXCEPTION 'Debes indicar el motivo de corrección (mínimo 4 caracteres).';
    END IF;

    UPDATE public.task_assignments
    SET status = v_decision,
        reviewed_at = NOW(),
        reviewed_by_uid = v_actor.id,
        reviewed_by_name = v_actor.display_name,
        review_comment = NULLIF(LEFT(v_clean_comment, 1000), ''),
        version = v_assignment.version + 1,
        updated_at = NOW()
    WHERE id = v_assignment.id;

    INSERT INTO public.task_events (
        id, task_id, assignment_id, organization_id, event_type,
        actor_uid, actor_name, actor_role, comment, metadata
    )
    VALUES (
        'tev_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        v_assignment.task_id, v_assignment.id, v_actor.organization_id,
        CASE WHEN v_decision = 'APPROVED' THEN 'ASSIGNMENT_APPROVED' ELSE 'CORRECTION_REQUESTED' END,
        v_actor.id, v_actor.display_name, v_actor.role,
        NULLIF(LEFT(v_clean_comment, 500), ''),
        jsonb_build_object('assignee_uid', v_assignment.assignee_uid)
    );

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, summary, organization_id, created_at
    )
    VALUES (
        'aud_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        CASE WHEN v_decision = 'APPROVED' THEN 'TASK_ASSIGNMENT_APPROVED' ELSE 'TASK_CORRECTION_REQUESTED' END,
        v_actor.id,
        v_actor.display_name,
        v_actor.role,
        'task_assignments',
        v_assignment.id,
        NULLIF(LEFT(v_clean_comment, 300), ''),
        'Entrega de ' || v_assignment.assignee_name || ': ' || v_decision,
        v_actor.organization_id,
        NOW()
    );

    RETURN jsonb_build_object(
        'assignment_id', v_assignment.id,
        'status', v_decision,
        'version', v_assignment.version + 1
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_list_tasks_page(
    p_status TEXT DEFAULT 'ALL',
    p_assignee_uid UUID DEFAULT NULL,
    p_due_filter TEXT DEFAULT 'ALL',
    p_limit INT DEFAULT 25,
    p_offset INT DEFAULT 0
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_safe_limit INT := LEAST(GREATEST(COALESCE(p_limit, 25), 1), 60);
    v_safe_offset INT := GREATEST(COALESCE(p_offset, 0), 0);
    v_status TEXT := UPPER(TRIM(COALESCE(p_status, 'ALL')));
    v_due TEXT := UPPER(TRIM(COALESCE(p_due_filter, 'ALL')));
    v_items JSONB;
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Usuario no autorizado.';
    END IF;

    WITH visible_tasks AS (
        SELECT t.*
        FROM public.tasks t
        WHERE t.organization_id = v_actor.organization_id
          AND (
              v_actor.role = 'ADMIN'
              OR EXISTS (
                  SELECT 1 FROM public.task_assignments ta_self
                  WHERE ta_self.task_id = t.id
                    AND ta_self.assignee_uid = v_actor.id
                    AND ta_self.organization_id = v_actor.organization_id
              )
          )
          AND (
              p_assignee_uid IS NULL
              OR EXISTS (
                  SELECT 1 FROM public.task_assignments ta_flt
                  WHERE ta_flt.task_id = t.id
                    AND ta_flt.assignee_uid = p_assignee_uid
              )
          )
          AND (
              v_due = 'ALL'
              OR (v_due = 'OVERDUE' AND t.status = 'ACTIVE' AND t.due_at IS NOT NULL AND t.due_at < NOW()
                  AND EXISTS (
                      SELECT 1 FROM public.task_assignments ta_ov
                      WHERE ta_ov.task_id = t.id
                        AND ta_ov.status IN ('PENDING', 'IN_PROGRESS', 'CORRECTION_REQUESTED')
                        AND (v_actor.role = 'ADMIN' OR ta_ov.assignee_uid = v_actor.id)
                  ))
              OR (v_due = 'TODAY' AND t.due_at IS NOT NULL AND t.due_at >= date_trunc('day', NOW()) AND t.due_at < date_trunc('day', NOW()) + INTERVAL '1 day')
              OR (v_due = 'NO_DUE' AND t.due_at IS NULL)
          )
          AND (
              v_status = 'ALL'
              OR (v_status = 'CANCELLED' AND t.status = 'CANCELLED')
              OR (v_status = 'OVERDUE' AND t.status = 'ACTIVE' AND t.due_at IS NOT NULL AND t.due_at < NOW()
                  AND EXISTS (
                      SELECT 1 FROM public.task_assignments ta_ov2
                      WHERE ta_ov2.task_id = t.id
                        AND ta_ov2.status IN ('PENDING', 'IN_PROGRESS', 'CORRECTION_REQUESTED')
                        AND (v_actor.role = 'ADMIN' OR ta_ov2.assignee_uid = v_actor.id)
                  ))
              OR (v_status IN ('PENDING', 'IN_PROGRESS', 'SUBMITTED', 'CORRECTION_REQUESTED', 'APPROVED')
                  AND EXISTS (
                      SELECT 1 FROM public.task_assignments ta_st
                      WHERE ta_st.task_id = t.id
                        AND ta_st.status = v_status
                        AND (v_actor.role = 'ADMIN' OR ta_st.assignee_uid = v_actor.id)
                        AND (p_assignee_uid IS NULL OR ta_st.assignee_uid = p_assignee_uid)
                  ))
          )
        ORDER BY
            CASE WHEN t.status = 'ACTIVE' THEN 0 ELSE 1 END,
            t.due_at ASC NULLS LAST,
            t.created_at DESC
        LIMIT v_safe_limit OFFSET v_safe_offset
    )
    SELECT COALESCE(
        jsonb_agg(
            jsonb_build_object(
                'id', vt.id,
                'organization_id', vt.organization_id,
                'title', vt.title,
                'description', vt.description,
                'priority', vt.priority,
                'status', vt.status,
                'requires_photo_evidence', vt.requires_photo_evidence,
                'due_at', vt.due_at,
                'created_by_uid', vt.created_by_uid,
                'created_by_name', vt.created_by_name,
                'cancellation_reason', vt.cancellation_reason,
                'version', vt.version,
                'created_at', vt.created_at,
                'updated_at', vt.updated_at,
                'assignments', COALESCE((
                    SELECT jsonb_agg(
                        jsonb_build_object(
                            'id', ta.id,
                            'task_id', ta.task_id,
                            'assignee_uid', ta.assignee_uid,
                            'assignee_name', ta.assignee_name,
                            'status', ta.status,
                            'started_at', ta.started_at,
                            'submitted_at', ta.submitted_at,
                            'reviewed_at', ta.reviewed_at,
                            'reviewed_by_uid', ta.reviewed_by_uid,
                            'reviewed_by_name', ta.reviewed_by_name,
                            'review_comment', ta.review_comment,
                            'employee_comment', ta.employee_comment,
                            'version', ta.version,
                            'updated_at', ta.updated_at,
                            'evidences', COALESCE((
                                SELECT jsonb_agg(
                                    jsonb_build_object(
                                        'id', te.id,
                                        'assignment_id', te.assignment_id,
                                        'drive_row_id', te.drive_row_id,
                                        'drive_file_id', te.drive_file_id,
                                        'storage_path', te.storage_path,
                                        'sha256_hash', te.sha256_hash,
                                        'compressed_bytes', te.compressed_bytes,
                                        'mime_type', te.mime_type,
                                        'caption', te.caption,
                                        'uploaded_by_uid', te.uploaded_by_uid,
                                        'uploaded_by_name', te.uploaded_by_name,
                                        'created_at', te.created_at
                                    ) ORDER BY te.created_at ASC
                                )
                                FROM public.task_evidences te
                                WHERE te.assignment_id = ta.id
                            ), '[]'::JSONB)
                        ) ORDER BY ta.assignee_name ASC
                    )
                    FROM public.task_assignments ta
                    WHERE ta.task_id = vt.id
                      AND (v_actor.role = 'ADMIN' OR ta.assignee_uid = v_actor.id)
                ), '[]'::JSONB),
                'events', COALESCE((
                    SELECT jsonb_agg(
                        jsonb_build_object(
                            'id', ev.id,
                            'assignment_id', ev.assignment_id,
                            'event_type', ev.event_type,
                            'actor_uid', ev.actor_uid,
                            'actor_name', ev.actor_name,
                            'actor_role', ev.actor_role,
                            'comment', ev.comment,
                            'created_at', ev.created_at
                        ) ORDER BY ev.created_at DESC
                    )
                    FROM (
                        SELECT * FROM public.task_events e2
                        WHERE e2.task_id = vt.id
                        ORDER BY e2.created_at DESC
                        LIMIT 20
                    ) ev
                ), '[]'::JSONB)
            )
        ),
        '[]'::JSONB
    ) INTO v_items
    FROM visible_tasks vt;

    RETURN jsonb_build_object('items', v_items, 'limit', v_safe_limit, 'offset', v_safe_offset);
END;
$$;

-- Comunicados internos RPCs
CREATE OR REPLACE FUNCTION public.fn_create_announcement(
    p_title TEXT,
    p_message TEXT,
    p_priority TEXT DEFAULT 'NORMAL',
    p_audience_type TEXT DEFAULT 'ALL',
    p_requires_confirmation BOOLEAN DEFAULT FALSE,
    p_target_uids UUID[] DEFAULT ARRAY[]::UUID[],
    p_operation_id TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_id TEXT;
    v_title TEXT := TRIM(COALESCE(p_title, ''));
    v_msg TEXT := TRIM(COALESCE(p_message, ''));
    v_priority TEXT := UPPER(TRIM(COALESCE(p_priority, 'NORMAL')));
    v_audience TEXT := UPPER(TRIM(COALESCE(p_audience_type, 'ALL')));
    v_valid_targets UUID[];
    v_target UUID;
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND OR v_actor.role <> 'ADMIN' THEN
        RAISE EXCEPTION 'Solo un Administrador activo puede publicar comunicados.';
    END IF;
    IF LENGTH(v_title) < 3 OR LENGTH(v_msg) < 3 THEN
        RAISE EXCEPTION 'El título y el mensaje del comunicado son obligatorios.';
    END IF;
    IF v_priority NOT IN ('NORMAL', 'IMPORTANT') THEN
        RAISE EXCEPTION 'Prioridad inválida para comunicado.';
    END IF;
    IF v_audience NOT IN ('ALL', 'SELECTED') THEN
        RAISE EXCEPTION 'Tipo de audiencia inválido.';
    END IF;

    IF v_audience = 'SELECTED' THEN
        SELECT ARRAY_AGG(DISTINCT u.id)
        INTO v_valid_targets
        FROM public.users u
        WHERE u.id = ANY(COALESCE(p_target_uids, ARRAY[]::UUID[]))
          AND u.organization_id = v_actor.organization_id
          AND u.active = TRUE
          AND u.status = 'ACTIVE';
        IF v_valid_targets IS NULL OR CARDINALITY(v_valid_targets) = 0 THEN
            RAISE EXCEPTION 'Selecciona al menos un empleado activo como destinatario.';
        END IF;
    END IF;

    v_id := COALESCE(
        NULLIF(TRIM(COALESCE(p_operation_id, '')), ''),
        'ann_' || REPLACE(gen_random_uuid()::TEXT, '-', '')
    );

    IF EXISTS (SELECT 1 FROM public.announcements a WHERE a.id = v_id AND a.organization_id = v_actor.organization_id) THEN
        RETURN jsonb_build_object('announcement_id', v_id, 'idempotent_replay', TRUE);
    END IF;

    INSERT INTO public.announcements (
        id, organization_id, title, message, priority, audience_type,
        requires_read_confirmation, is_active, created_by_uid, created_by_name, updated_by_uid
    )
    VALUES (
        v_id, v_actor.organization_id, LEFT(v_title, 180), LEFT(v_msg, 3000),
        v_priority, v_audience, COALESCE(p_requires_confirmation, FALSE),
        TRUE, v_actor.id, v_actor.display_name, v_actor.id
    );

    IF v_audience = 'SELECTED' THEN
        FOREACH v_target IN ARRAY v_valid_targets LOOP
            INSERT INTO public.announcement_targets (announcement_id, user_id, organization_id)
            VALUES (v_id, v_target, v_actor.organization_id)
            ON CONFLICT DO NOTHING;
        END LOOP;
    END IF;

    INSERT INTO public.audit_logs (
        id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
        reason, summary, organization_id, created_at
    )
    VALUES (
        'aud_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        'ANNOUNCEMENT_CREATED',
        v_actor.id,
        v_actor.display_name,
        v_actor.role,
        'announcements',
        v_id,
        'Comunicado interno (' || v_audience || ')',
        'Comunicado publicado: ' || LEFT(v_title, 120),
        v_actor.organization_id,
        NOW()
    );

    RETURN jsonb_build_object('announcement_id', v_id, 'idempotent_replay', FALSE);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_update_announcement(
    p_announcement_id TEXT,
    p_title TEXT,
    p_message TEXT,
    p_priority TEXT DEFAULT 'NORMAL',
    p_requires_confirmation BOOLEAN DEFAULT FALSE
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_ann public.announcements%ROWTYPE;
    v_read_count INT := 0;
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND OR v_actor.role <> 'ADMIN' THEN
        RAISE EXCEPTION 'Solo un Administrador activo puede editar comunicados.';
    END IF;

    SELECT * INTO v_ann
    FROM public.announcements
    WHERE id = p_announcement_id AND organization_id = v_actor.organization_id
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Comunicado no encontrado.';
    END IF;

    SELECT COUNT(*) INTO v_read_count
    FROM public.announcement_reads ar
    WHERE ar.announcement_id = v_ann.id;
    IF v_read_count > 0 THEN
        RAISE EXCEPTION 'No se puede editar este comunicado porque ya fue leído por % empleado(s). Publica un nuevo comunicado si necesitas corregir información.', v_read_count;
    END IF;

    UPDATE public.announcements
    SET title = LEFT(TRIM(COALESCE(p_title, v_ann.title)), 180),
        message = LEFT(TRIM(COALESCE(p_message, v_ann.message)), 3000),
        priority = UPPER(TRIM(COALESCE(p_priority, v_ann.priority))),
        requires_read_confirmation = COALESCE(p_requires_confirmation, v_ann.requires_read_confirmation),
        updated_by_uid = v_actor.id,
        updated_at = NOW()
    WHERE id = v_ann.id;

    RETURN jsonb_build_object('announcement_id', v_ann.id, 'updated', TRUE);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_mark_announcement_read(
    p_announcement_id TEXT,
    p_confirm BOOLEAN DEFAULT FALSE
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_ann public.announcements%ROWTYPE;
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Usuario inactivo.';
    END IF;

    SELECT * INTO v_ann
    FROM public.announcements
    WHERE id = p_announcement_id AND organization_id = v_actor.organization_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Comunicado no encontrado.';
    END IF;

    IF v_ann.audience_type = 'SELECTED' AND v_actor.role <> 'ADMIN' THEN
        IF NOT EXISTS (
            SELECT 1 FROM public.announcement_targets t
            WHERE t.announcement_id = v_ann.id AND t.user_id = v_actor.id
        ) THEN
            RAISE EXCEPTION 'Este comunicado no está dirigido a tu usuario.';
        END IF;
    END IF;

    INSERT INTO public.announcement_reads (
        id, announcement_id, user_id, user_name, organization_id, read_at, confirmed_at
    )
    VALUES (
        'anr_' || REPLACE(gen_random_uuid()::TEXT, '-', ''),
        v_ann.id,
        v_actor.id,
        v_actor.display_name,
        v_actor.organization_id,
        NOW(),
        CASE WHEN COALESCE(p_confirm, FALSE) OR NOT v_ann.requires_read_confirmation THEN NOW() ELSE NULL END
    )
    ON CONFLICT (announcement_id, user_id) DO UPDATE
    SET confirmed_at = COALESCE(
            public.announcement_reads.confirmed_at,
            CASE WHEN COALESCE(p_confirm, FALSE) THEN NOW() ELSE NULL END
        ),
        user_name = EXCLUDED.user_name;

    RETURN jsonb_build_object('announcement_id', v_ann.id, 'read', TRUE, 'confirmed', COALESCE(p_confirm, FALSE));
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_list_announcements_page(
    p_limit INT DEFAULT 25,
    p_offset INT DEFAULT 0
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_safe_limit INT := LEAST(GREATEST(COALESCE(p_limit, 25), 1), 60);
    v_safe_offset INT := GREATEST(COALESCE(p_offset, 0), 0);
    v_items JSONB;
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Usuario no autorizado.';
    END IF;

    WITH visible_ann AS (
        SELECT a.*
        FROM public.announcements a
        WHERE a.organization_id = v_actor.organization_id
          AND a.is_active = TRUE
          AND (
              v_actor.role = 'ADMIN'
              OR a.audience_type = 'ALL'
              OR EXISTS (
                  SELECT 1 FROM public.announcement_targets t
                  WHERE t.announcement_id = a.id AND t.user_id = v_actor.id
              )
          )
        ORDER BY
            CASE WHEN a.priority = 'IMPORTANT' THEN 0 ELSE 1 END,
            a.created_at DESC
        LIMIT v_safe_limit OFFSET v_safe_offset
    )
    SELECT COALESCE(
        jsonb_agg(
            jsonb_build_object(
                'id', va.id,
                'organization_id', va.organization_id,
                'title', va.title,
                'message', va.message,
                'priority', va.priority,
                'audience_type', va.audience_type,
                'requires_read_confirmation', va.requires_read_confirmation,
                'is_active', va.is_active,
                'created_by_uid', va.created_by_uid,
                'created_by_name', va.created_by_name,
                'created_at', va.created_at,
                'updated_at', va.updated_at,
                'target_uids', CASE WHEN v_actor.role = 'ADMIN' THEN COALESCE((
                    SELECT jsonb_agg(t.user_id)
                    FROM public.announcement_targets t
                    WHERE t.announcement_id = va.id
                ), '[]'::JSONB) ELSE '[]'::JSONB END,
                'read_count', (
                    SELECT COUNT(*) FROM public.announcement_reads ar
                    WHERE ar.announcement_id = va.id
                ),
                'my_read', (
                    SELECT jsonb_build_object('read_at', ar_me.read_at, 'confirmed_at', ar_me.confirmed_at)
                    FROM public.announcement_reads ar_me
                    WHERE ar_me.announcement_id = va.id AND ar_me.user_id = v_actor.id
                    LIMIT 1
                ),
                'reads', CASE WHEN v_actor.role = 'ADMIN' THEN COALESCE((
                    SELECT jsonb_agg(
                        jsonb_build_object(
                            'user_id', ar.user_id,
                            'user_name', ar.user_name,
                            'read_at', ar.read_at,
                            'confirmed_at', ar.confirmed_at
                        ) ORDER BY ar.read_at DESC
                    )
                    FROM public.announcement_reads ar
                    WHERE ar.announcement_id = va.id
                ), '[]'::JSONB) ELSE '[]'::JSONB END
            )
        ),
        '[]'::JSONB
    ) INTO v_items
    FROM visible_ann va;

    RETURN jsonb_build_object('items', v_items, 'limit', v_safe_limit, 'offset', v_safe_offset);
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_get_internal_inbox_badges()
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_pending_tasks INT := 0;
    v_review_tasks INT := 0;
    v_unread_announcements INT := 0;
BEGIN
    SELECT * INTO v_actor
    FROM public.users
    WHERE id = auth.uid() AND active = TRUE AND status = 'ACTIVE';
    IF NOT FOUND THEN
        RETURN jsonb_build_object('pending_tasks', 0, 'review_tasks', 0, 'unread_announcements', 0);
    END IF;

    SELECT COUNT(*)
    INTO v_pending_tasks
    FROM public.task_assignments ta
    JOIN public.tasks t ON t.id = ta.task_id
    WHERE ta.organization_id = v_actor.organization_id
      AND ta.assignee_uid = v_actor.id
      AND t.status = 'ACTIVE'
      AND ta.status IN ('PENDING', 'IN_PROGRESS', 'CORRECTION_REQUESTED');

    IF v_actor.role = 'ADMIN' THEN
        SELECT COUNT(*)
        INTO v_review_tasks
        FROM public.task_assignments ta
        JOIN public.tasks t ON t.id = ta.task_id
        WHERE ta.organization_id = v_actor.organization_id
          AND t.status = 'ACTIVE'
          AND ta.status = 'SUBMITTED';
    END IF;

    SELECT COUNT(*)
    INTO v_unread_announcements
    FROM public.announcements a
    WHERE a.organization_id = v_actor.organization_id
      AND a.is_active = TRUE
      AND (
          a.audience_type = 'ALL'
          OR EXISTS (
              SELECT 1 FROM public.announcement_targets t
              WHERE t.announcement_id = a.id AND t.user_id = v_actor.id
          )
      )
      AND NOT EXISTS (
          SELECT 1 FROM public.announcement_reads ar
          WHERE ar.announcement_id = a.id
            AND ar.user_id = v_actor.id
            AND (NOT a.requires_read_confirmation OR ar.confirmed_at IS NOT NULL)
      );

    RETURN jsonb_build_object(
        'pending_tasks', COALESCE(v_pending_tasks, 0),
        'review_tasks', COALESCE(v_review_tasks, 0),
        'unread_announcements', COALESCE(v_unread_announcements, 0)
    );
END;
$$;

-- =============================================================================
-- 6. Actualizar protección de referencias Drive y carpetas para Tareas & SHA-256
-- =============================================================================

-- Mantiene exactamente la firma y semántica de fn_is_drive_file_referenced(p_drive_row_id, p_drive_file_id)
-- para preservar 100% la compatibilidad con 202612200002 / 202612210001 / 202612210002,
-- ampliando sus validaciones para incluir task_evidences y deduplicación SHA-256 cruzada.
CREATE OR REPLACE FUNCTION public.fn_is_drive_file_referenced(
    p_drive_row_id TEXT DEFAULT NULL,
    p_drive_file_id TEXT DEFAULT NULL
)
RETURNS BOOLEAN
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_row_id TEXT := NULLIF(TRIM(COALESCE(p_drive_row_id, '')), '');
    v_file_id TEXT := NULLIF(TRIM(COALESCE(p_drive_file_id, '')), '');
    v_df public.drive_files%ROWTYPE;
    v_row_prefix TEXT;
    v_file_prefix TEXT;
BEGIN
    IF v_row_id IS NOT NULL THEN
        v_row_prefix := 'drive://' || v_row_id || '/%';
        IF EXISTS (
            SELECT 1 FROM public.invoices i
            WHERE i.drive_pdf_file_id = v_row_id
               OR i.drive_xml_file_id = v_row_id
               OR i.storage_pdf_path = ('drive://' || v_row_id)
               OR i.storage_pdf_path LIKE v_row_prefix
               OR i.storage_xml_path = ('drive://' || v_row_id)
               OR i.storage_xml_path LIKE v_row_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.invoice_documents d
            WHERE d.drive_file_id = v_row_id
               OR d.storage_path = ('drive://' || v_row_id)
               OR d.storage_path LIKE v_row_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.evidence_photos e
            WHERE e.drive_file_id = v_row_id
               OR e.storage_path = ('drive://' || v_row_id)
               OR e.storage_path LIKE v_row_prefix
               OR e.thumbnail_storage_path = ('drive://' || v_row_id)
               OR e.thumbnail_storage_path LIKE v_row_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.task_evidences te
            WHERE te.drive_row_id = v_row_id
               OR te.drive_file_id = v_row_id
               OR te.storage_path = ('drive://' || v_row_id)
               OR te.storage_path LIKE v_row_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.backup_manifests b
            WHERE b.drive_file_id = v_row_id
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.incidents inc
            WHERE inc.evidence_photo_uri = ('drive://' || v_row_id)
               OR inc.evidence_photo_uri LIKE v_row_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.reception_allocations ra
            WHERE ra.evidence_storage_path = ('drive://' || v_row_id)
               OR ra.evidence_storage_path LIKE v_row_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        SELECT * INTO v_df FROM public.drive_files df WHERE df.id = v_row_id LIMIT 1;
        IF FOUND THEN
            IF v_df.invoice_id IS NOT NULL AND EXISTS (
                SELECT 1 FROM public.invoices i
                WHERE i.id = v_df.invoice_id
                  AND i.organization_id = v_df.organization_id
            ) THEN
                RETURN TRUE;
            END IF;

            IF v_df.task_id IS NOT NULL AND EXISTS (
                SELECT 1 FROM public.task_evidences te
                WHERE te.organization_id = v_df.organization_id
                  AND (
                      te.drive_row_id = v_df.id
                      OR (COALESCE(TRIM(v_df.drive_file_id), '') <> '' AND te.drive_file_id = TRIM(v_df.drive_file_id))
                  )
            ) THEN
                RETURN TRUE;
            END IF;

            IF COALESCE(TRIM(v_df.drive_file_id), '') <> '' AND (
                EXISTS (
                    SELECT 1 FROM public.invoices i
                    WHERE i.drive_pdf_file_id = TRIM(v_df.drive_file_id)
                       OR i.drive_xml_file_id = TRIM(v_df.drive_file_id)
                )
                OR EXISTS (
                    SELECT 1 FROM public.task_evidences te
                    WHERE te.drive_file_id = TRIM(v_df.drive_file_id)
                       OR te.storage_path = ('drive://' || TRIM(v_df.drive_file_id))
                       OR te.storage_path LIKE ('drive://' || TRIM(v_df.drive_file_id) || '/%')
                )
            ) THEN
                RETURN TRUE;
            END IF;

            IF COALESCE(TRIM(v_df.sha256_hash), '') <> '' THEN
                IF v_df.category IN ('FACTURA_PDF', 'FACTURA_XML') AND EXISTS (
                    SELECT 1 FROM public.invoices i
                    WHERE i.organization_id = v_df.organization_id
                      AND (i.file_sha256 = v_df.sha256_hash OR i.xml_sha256 = v_df.sha256_hash)
                ) THEN
                    RETURN TRUE;
                END IF;

                IF v_df.category IN ('FACTURA_PDF', 'FACTURA_XML') AND EXISTS (
                    SELECT 1 FROM public.invoice_documents d2
                    WHERE d2.organization_id = v_df.organization_id
                      AND d2.sha256_hash = v_df.sha256_hash
                ) THEN
                    RETURN TRUE;
                END IF;

                IF v_df.category IN ('EVIDENCIA_FOTO', 'TAREA_EVIDENCIA') AND EXISTS (
                    SELECT 1 FROM public.evidence_photos e
                    WHERE e.organization_id = v_df.organization_id
                      AND e.sha256_hash = v_df.sha256_hash
                ) THEN
                    RETURN TRUE;
                END IF;

                IF v_df.category IN ('EVIDENCIA_FOTO', 'TAREA_EVIDENCIA') AND EXISTS (
                    SELECT 1 FROM public.task_evidences te2
                    WHERE te2.organization_id = v_df.organization_id
                      AND te2.sha256_hash = v_df.sha256_hash
                ) THEN
                    RETURN TRUE;
                END IF;
            END IF;
        END IF;
    END IF;

    IF v_file_id IS NOT NULL THEN
        v_file_prefix := 'drive://' || v_file_id || '/%';
        IF EXISTS (
            SELECT 1 FROM public.invoices i
            WHERE i.drive_pdf_file_id = v_file_id
               OR i.drive_xml_file_id = v_file_id
               OR i.storage_pdf_path = ('drive://' || v_file_id)
               OR i.storage_pdf_path LIKE v_file_prefix
               OR i.storage_xml_path = ('drive://' || v_file_id)
               OR i.storage_xml_path LIKE v_file_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.invoice_documents d
            WHERE d.drive_file_id = v_file_id
               OR d.storage_path = ('drive://' || v_file_id)
               OR d.storage_path LIKE v_file_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.evidence_photos e
            WHERE e.drive_file_id = v_file_id
               OR e.storage_path = ('drive://' || v_file_id)
               OR e.storage_path LIKE v_file_prefix
               OR e.thumbnail_storage_path = ('drive://' || v_file_id)
               OR e.thumbnail_storage_path LIKE v_file_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.task_evidences te
            WHERE te.drive_file_id = v_file_id
               OR te.storage_path = ('drive://' || v_file_id)
               OR te.storage_path LIKE v_file_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.backup_manifests b
            WHERE b.drive_file_id = v_file_id
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.drive_files df
            WHERE df.drive_file_id = v_file_id
              AND (v_row_id IS NULL OR df.id <> v_row_id)
              AND (
                  (df.invoice_id IS NOT NULL AND EXISTS (
                      SELECT 1 FROM public.invoices i
                      WHERE i.id = df.invoice_id
                        AND i.organization_id = df.organization_id
                  ))
                  OR EXISTS (
                      SELECT 1 FROM public.invoices i
                      WHERE i.drive_pdf_file_id = df.id
                         OR i.drive_xml_file_id = df.id
                         OR i.drive_pdf_file_id = df.drive_file_id
                         OR i.drive_xml_file_id = df.drive_file_id
                  )
                  OR EXISTS (
                      SELECT 1 FROM public.invoice_documents d
                      WHERE d.drive_file_id = df.id OR d.drive_file_id = df.drive_file_id
                  )
                  OR EXISTS (
                      SELECT 1 FROM public.evidence_photos e
                      WHERE e.drive_file_id = df.id OR e.drive_file_id = df.drive_file_id
                  )
                  OR EXISTS (
                      SELECT 1 FROM public.task_evidences te
                      WHERE te.drive_row_id = df.id
                         OR te.drive_file_id = df.id
                         OR te.drive_file_id = df.drive_file_id
                         OR te.storage_path = ('drive://' || df.id)
                         OR te.storage_path LIKE ('drive://' || df.id || '/%')
                  )
                  OR EXISTS (
                      SELECT 1 FROM public.backup_manifests b
                      WHERE b.drive_file_id = df.id OR b.drive_file_id = df.drive_file_id
                  )
              )
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.drive_files df
            JOIN public.invoices i
              ON i.organization_id = df.organization_id
             AND (i.file_sha256 = df.sha256_hash OR i.xml_sha256 = df.sha256_hash)
            WHERE df.drive_file_id = v_file_id
              AND COALESCE(TRIM(df.sha256_hash), '') <> ''
              AND df.category IN ('FACTURA_PDF', 'FACTURA_XML')
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.drive_files df
            JOIN public.invoice_documents d2
              ON d2.organization_id = df.organization_id
             AND d2.sha256_hash = df.sha256_hash
            WHERE df.drive_file_id = v_file_id
              AND COALESCE(TRIM(df.sha256_hash), '') <> ''
              AND df.category IN ('FACTURA_PDF', 'FACTURA_XML')
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.drive_files df
            JOIN public.evidence_photos e
              ON e.organization_id = df.organization_id
             AND e.sha256_hash = df.sha256_hash
            WHERE df.drive_file_id = v_file_id
              AND COALESCE(TRIM(df.sha256_hash), '') <> ''
              AND df.category IN ('EVIDENCIA_FOTO', 'TAREA_EVIDENCIA')
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.drive_files df
            JOIN public.task_evidences te2
              ON te2.organization_id = df.organization_id
             AND te2.sha256_hash = df.sha256_hash
            WHERE df.drive_file_id = v_file_id
              AND COALESCE(TRIM(df.sha256_hash), '') <> ''
              AND df.category IN ('EVIDENCIA_FOTO', 'TAREA_EVIDENCIA')
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.invoice_documents d
            WHERE d.storage_path = ('drive://' || v_file_id)
               OR d.storage_path LIKE v_file_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.evidence_photos e
            WHERE e.storage_path = ('drive://' || v_file_id)
               OR e.storage_path LIKE v_file_prefix
               OR e.thumbnail_storage_path = ('drive://' || v_file_id)
               OR e.thumbnail_storage_path LIKE v_file_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.incidents inc
            WHERE inc.evidence_photo_uri = ('drive://' || v_file_id)
               OR inc.evidence_photo_uri LIKE v_file_prefix
        ) THEN
            RETURN TRUE;
        END IF;

        IF EXISTS (
            SELECT 1 FROM public.reception_allocations ra
            WHERE ra.evidence_storage_path = ('drive://' || v_file_id)
               OR ra.evidence_storage_path LIKE v_file_prefix
        ) THEN
            RETURN TRUE;
        END IF;
    END IF;

    RETURN FALSE;
END;
$$;

-- Función explícitamente delimitada por organización para verificaciones multi-tenant
CREATE OR REPLACE FUNCTION public.fn_is_org_drive_file_referenced(
    p_org_id TEXT,
    p_drive_file_id TEXT
)
RETURNS BOOLEAN
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_clean_org TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_file_id TEXT := NULLIF(TRIM(COALESCE(p_drive_file_id, '')), '');
    v_file_prefix TEXT;
BEGIN
    IF v_clean_org IS NULL OR v_file_id IS NULL THEN
        RETURN TRUE;
    END IF;

    v_file_prefix := 'drive://' || v_file_id || '/%';

    IF EXISTS (
        SELECT 1 FROM public.invoices i
        WHERE i.organization_id = v_clean_org
          AND (
              i.drive_pdf_file_id = v_file_id
              OR i.drive_xml_file_id = v_file_id
              OR i.storage_pdf_path = ('drive://' || v_file_id)
              OR i.storage_pdf_path LIKE v_file_prefix
              OR i.storage_xml_path = ('drive://' || v_file_id)
              OR i.storage_xml_path LIKE v_file_prefix
              OR EXISTS (
                  SELECT 1 FROM public.drive_files df
                  WHERE df.organization_id = v_clean_org
                    AND df.drive_file_id = v_file_id
                    AND (
                        i.drive_pdf_file_id = df.id
                        OR i.drive_xml_file_id = df.id
                        OR i.storage_pdf_path = ('drive://' || df.id || '/' || df.file_name)
                        OR i.storage_xml_path = ('drive://' || df.id || '/' || df.file_name)
                        OR (df.sha256_hash <> '' AND (i.file_sha256 = df.sha256_hash OR i.xml_sha256 = df.sha256_hash))
                    )
              )
          )
    ) THEN
        RETURN TRUE;
    END IF;

    IF EXISTS (
        SELECT 1 FROM public.invoice_documents d
        WHERE d.organization_id = v_clean_org
          AND (
              d.drive_file_id = v_file_id
              OR d.storage_path = ('drive://' || v_file_id)
              OR d.storage_path LIKE v_file_prefix
              OR EXISTS (
                  SELECT 1 FROM public.drive_files df
                  WHERE df.organization_id = v_clean_org
                    AND df.drive_file_id = v_file_id
                    AND (
                        d.drive_file_id = df.id
                        OR d.storage_path = ('drive://' || df.id || '/' || df.file_name)
                        OR (df.sha256_hash <> '' AND d.sha256_hash = df.sha256_hash)
                    )
              )
          )
    ) THEN
        RETURN TRUE;
    END IF;

    IF EXISTS (
        SELECT 1 FROM public.evidence_photos e
        WHERE e.organization_id = v_clean_org
          AND (
              e.drive_file_id = v_file_id
              OR e.storage_path = ('drive://' || v_file_id)
              OR e.storage_path LIKE v_file_prefix
              OR e.thumbnail_storage_path = ('drive://' || v_file_id)
              OR e.thumbnail_storage_path LIKE v_file_prefix
              OR EXISTS (
                  SELECT 1 FROM public.drive_files df
                  WHERE df.organization_id = v_clean_org
                    AND df.drive_file_id = v_file_id
                    AND (
                        e.drive_file_id = df.id
                        OR e.storage_path = ('drive://' || df.id || '/' || df.file_name)
                        OR (df.sha256_hash <> '' AND e.sha256_hash = df.sha256_hash)
                    )
              )
          )
    ) THEN
        RETURN TRUE;
    END IF;

    IF EXISTS (
        SELECT 1 FROM public.task_evidences te
        WHERE te.organization_id = v_clean_org
          AND (
              te.drive_file_id = v_file_id
              OR te.storage_path = ('drive://' || v_file_id)
              OR te.storage_path LIKE v_file_prefix
              OR EXISTS (
                  SELECT 1 FROM public.drive_files df
                  WHERE df.organization_id = v_clean_org
                    AND df.drive_file_id = v_file_id
                    AND (
                        te.drive_row_id = df.id
                        OR te.drive_file_id = df.id
                        OR te.storage_path = ('drive://' || df.id)
                        OR te.storage_path LIKE ('drive://' || df.id || '/%')
                        OR (COALESCE(TRIM(df.sha256_hash), '') <> '' AND te.sha256_hash = df.sha256_hash)
                    )
              )
          )
    ) THEN
        RETURN TRUE;
    END IF;

    IF EXISTS (
        SELECT 1 FROM public.backup_manifests bm
        WHERE bm.organization_id = v_clean_org
          AND bm.drive_file_id = v_file_id
    ) THEN
        RETURN TRUE;
    END IF;

    IF EXISTS (
        SELECT 1 FROM public.incidents inc
        WHERE inc.organization_id = v_clean_org
          AND (
              inc.evidence_photo_uri = ('drive://' || v_file_id)
              OR inc.evidence_photo_uri LIKE v_file_prefix
          )
    ) THEN
        RETURN TRUE;
    END IF;

    IF EXISTS (
        SELECT 1 FROM public.reception_allocations ra
        WHERE ra.organization_id = v_clean_org
          AND (
              ra.evidence_storage_path = ('drive://' || v_file_id)
              OR ra.evidence_storage_path LIKE v_file_prefix
          )
    ) THEN
        RETURN TRUE;
    END IF;

    RETURN FALSE;
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_is_protected_matherram_folder_path(
    p_folder_path TEXT
)
RETURNS BOOLEAN
LANGUAGE plpgsql
IMMUTABLE
AS $$
DECLARE
    v_clean TEXT := TRIM(BOTH '/' FROM COALESCE(p_folder_path, ''));
    v_lower TEXT := LOWER(v_clean);
    v_parts TEXT[];
BEGIN
    IF v_clean = '' THEN
        RETURN TRUE;
    END IF;
    IF v_lower IN (
        'matherram',
        'matherram/facturas',
        'matherram/evidencias',
        'matherram/tareas',
        'matherram/reportes',
        'matherram/respaldos'
    ) THEN
        RETURN TRUE;
    END IF;
    v_parts := regexp_split_to_array(v_clean, '/+');
    IF COALESCE(array_length(v_parts, 1), 0) <= 2 THEN
        RETURN TRUE;
    END IF;
    IF LOWER(v_parts[1]) <> 'matherram' THEN
        RETURN TRUE;
    END IF;
    RETURN LOWER(v_parts[2]) NOT IN ('facturas', 'evidencias', 'tareas');
END;
$$;

CREATE OR REPLACE FUNCTION public.fn_classify_and_recover_orphans(
    p_org_id TEXT,
    p_candidates JSONB DEFAULT '[]'::jsonb,
    p_actor_uid UUID DEFAULT NULL,
    p_dry_run BOOLEAN DEFAULT TRUE,
    p_confirm_delete BOOLEAN DEFAULT FALSE,
    p_reason TEXT DEFAULT 'Recuperación segura de archivos huérfanos en Google Drive'
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_actor public.users%ROWTYPE;
    v_clean_org_id TEXT := NULLIF(TRIM(COALESCE(p_org_id, '')), '');
    v_clean_reason TEXT := COALESCE(NULLIF(TRIM(COALESCE(p_reason, '')), ''), 'Recuperación segura de archivos huérfanos en Google Drive');
    v_effective_dry_run BOOLEAN := COALESCE(p_dry_run, TRUE);
    v_db_row RECORD;
    v_cand JSONB;
    v_drive_id TEXT;
    v_file_name TEXT;
    v_photo_stem TEXT;
    v_is_protected BOOLEAN;
    v_is_shared BOOLEAN;
    v_is_owned_by_me BOOLEAN;
    v_app_tag TEXT;
    v_app_org_id TEXT;
    v_folder_verified BOOLEAN;
    v_has_server_org_history BOOLEAN;
    v_has_other_org_history BOOLEAN;
    v_has_verifiable_ownership BOOLEAN;
    v_manual_reason TEXT;
    v_in_own_queue BOOLEAN;
    v_in_other_queue BOOLEAN;
    v_matched_cand JSONB;
    v_orphan_drive_ids TEXT[] := ARRAY[]::TEXT[];
    v_orphan_names TEXT[] := ARRAY[]::TEXT[];
    v_manual_review_names TEXT[] := ARRAY[]::TEXT[];
    v_manual_review_items JSONB := '[]'::jsonb;
    v_protected_count INT := 0;
    v_manual_review_count INT := 0;
    v_db_orphans_found INT := 0;
    v_drive_orphans_found INT := 0;
    v_scanned_candidates INT := 0;
    v_audit_id TEXT := 'aud_' || replace(gen_random_uuid()::text, '-', '');
BEGIN
    IF v_clean_org_id IS NULL THEN
        RAISE EXCEPTION 'Se requiere p_org_id para clasificar archivos huérfanos.';
    END IF;

    IF COALESCE(auth.role(), '') <> 'service_role' THEN
        RAISE EXCEPTION 'fn_classify_and_recover_orphans solo puede invocarse desde el servidor (service_role).';
    END IF;

    IF NOT v_effective_dry_run AND NOT COALESCE(p_confirm_delete, FALSE) THEN
        RAISE EXCEPTION 'La vista previa es el modo predeterminado; se requiere confirmación explícita (p_confirm_delete = TRUE) para encolar o eliminar huérfanos.';
    END IF;

    IF p_actor_uid IS NULL THEN
        RAISE EXCEPTION 'Se requiere p_actor_uid para ejecutar recuperación de huérfanos.';
    END IF;

    SELECT * INTO v_actor
    FROM public.users
    WHERE id = p_actor_uid
      AND active = TRUE
      AND status = 'ACTIVE'
      AND role = 'ADMIN';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Solo un Administrador activo puede ejecutar recuperación de huérfanos.';
    END IF;

    IF v_actor.organization_id IS DISTINCT FROM v_clean_org_id THEN
        RAISE EXCEPTION 'Acceso denegado: no puedes recuperar archivos de otra organización.';
    END IF;

    -- Fase A: Huérfanos en drive_files de la organización sin referencias globales ni en Tareas/SHA-256 (> 15 min)
    FOR v_db_row IN
        SELECT df.id, df.drive_file_id, df.file_name, df.invoice_id, df.reception_label
        FROM public.drive_files df
        WHERE df.organization_id = v_actor.organization_id
          AND df.category <> 'RESPALDO'
          AND df.created_at < NOW() - INTERVAL '15 minutes'
          AND NOT public.fn_is_drive_file_referenced(df.id, df.drive_file_id)
          AND NOT public.fn_is_org_drive_file_referenced(v_actor.organization_id, df.drive_file_id)
        ORDER BY df.created_at ASC
        LIMIT 200
        FOR UPDATE SKIP LOCKED
    LOOP
        IF COALESCE(TRIM(v_db_row.drive_file_id), '') <> '' THEN
            SELECT EXISTS (
                SELECT 1 FROM public.drive_files df_other
                WHERE df_other.drive_file_id = v_db_row.drive_file_id
                  AND df_other.organization_id IS DISTINCT FROM v_actor.organization_id
            ) OR EXISTS (
                SELECT 1 FROM public.drive_deletion_queue q_other
                WHERE q_other.drive_file_id = v_db_row.drive_file_id
                  AND q_other.organization_id IS DISTINCT FROM v_actor.organization_id
                  AND q_other.status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
            ) INTO v_in_other_queue;

            IF v_in_other_queue THEN
                v_protected_count := v_protected_count + 1;
                CONTINUE;
            END IF;

            SELECT c INTO v_matched_cand
            FROM jsonb_array_elements(COALESCE(p_candidates, '[]'::jsonb)) AS c
            WHERE NULLIF(TRIM(COALESCE(c->>'drive_file_id', '')), '') = v_db_row.drive_file_id
            LIMIT 1;

            IF v_matched_cand IS NOT NULL THEN
                v_is_shared := COALESCE((v_matched_cand->>'shared')::boolean, FALSE)
                    OR NOT COALESCE((v_matched_cand->>'owned_by_me')::boolean, TRUE);
                v_app_org_id := NULLIF(TRIM(COALESCE(v_matched_cand->'app_properties'->>'organization_id', '')), '');
                IF v_app_org_id IS NOT NULL AND v_app_org_id IS DISTINCT FROM v_actor.organization_id THEN
                    v_protected_count := v_protected_count + 1;
                    CONTINUE;
                END IF;
                IF v_is_shared THEN
                    v_manual_review_count := v_manual_review_count + 1;
                    IF COALESCE(TRIM(v_db_row.file_name), '') <> '' AND COALESCE(array_length(v_manual_review_names, 1), 0) < 50 THEN
                        v_manual_review_names := array_append(v_manual_review_names, v_db_row.file_name);
                    END IF;
                    v_manual_review_items := v_manual_review_items || jsonb_build_array(
                        jsonb_build_object(
                            'drive_file_id', v_db_row.drive_file_id,
                            'name', COALESCE(v_db_row.file_name, v_db_row.drive_file_id),
                            'reason', 'Archivo compartido o sin propiedad exclusiva en Drive; requiere revisión manual'
                        )
                    );
                    CONTINUE;
                END IF;
            END IF;
        END IF;

        v_db_orphans_found := v_db_orphans_found + 1;
        IF COALESCE(TRIM(v_db_row.file_name), '') <> '' AND COALESCE(array_length(v_orphan_names, 1), 0) < 50 THEN
            v_orphan_names := array_append(v_orphan_names, v_db_row.file_name);
        END IF;

        IF COALESCE(TRIM(v_db_row.drive_file_id), '') <> '' THEN
            IF NOT (v_db_row.drive_file_id = ANY(v_orphan_drive_ids)) THEN
                v_orphan_drive_ids := array_append(v_orphan_drive_ids, v_db_row.drive_file_id);
            END IF;
        END IF;

        IF NOT v_effective_dry_run AND COALESCE(p_confirm_delete, FALSE) THEN
            DELETE FROM public.drive_files
            WHERE id = v_db_row.id
              AND organization_id = v_actor.organization_id;

            IF COALESCE(TRIM(v_db_row.drive_file_id), '') <> ''
               AND NOT public.fn_is_drive_file_referenced(NULL, v_db_row.drive_file_id)
               AND NOT public.fn_is_org_drive_file_referenced(v_actor.organization_id, v_db_row.drive_file_id) THEN
                INSERT INTO public.drive_deletion_queue (
                    id, drive_file_id, drive_row_id, organization_id,
                    source_invoice_id, source_folio, reason,
                    requested_by_uid, requested_by_name, status, next_retry_at
                ) VALUES (
                    'ddq_' || replace(gen_random_uuid()::text, '-', ''),
                    v_db_row.drive_file_id,
                    v_db_row.id,
                    v_actor.organization_id,
                    v_db_row.invoice_id,
                    COALESCE(v_db_row.reception_label, 'HUERFANO_BD'),
                    LEFT(v_clean_reason, 300),
                    v_actor.id,
                    v_actor.display_name,
                    'PENDING',
                    NOW()
                )
                ON CONFLICT (organization_id, drive_file_id)
                WHERE status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
                DO NOTHING;
            END IF;
        END IF;
    END LOOP;

    -- Fase B: Candidatos escaneados en Drive con protección global/org y propiedad verificable MATHERRAM
    FOR v_cand IN SELECT * FROM jsonb_array_elements(COALESCE(p_candidates, '[]'::jsonb))
    LOOP
        v_drive_id := NULLIF(TRIM(COALESCE(v_cand->>'drive_file_id', '')), '');
        IF v_drive_id IS NULL THEN
            CONTINUE;
        END IF;
        v_scanned_candidates := v_scanned_candidates + 1;
        v_file_name := COALESCE(TRIM(v_cand->>'name'), '');
        v_photo_stem := split_part(v_file_name, '.', 1);
        v_app_tag := NULLIF(TRIM(COALESCE(v_cand->'app_properties'->>'app', '')), '');
        v_app_org_id := NULLIF(TRIM(COALESCE(v_cand->'app_properties'->>'organization_id', '')), '');
        v_is_owned_by_me := COALESCE((v_cand->>'owned_by_me')::boolean, FALSE);
        v_is_shared := COALESCE((v_cand->>'shared')::boolean, FALSE) OR NOT v_is_owned_by_me;
        v_folder_verified := COALESCE((v_cand->>'matherram_folder_verified')::boolean, FALSE);

        v_is_protected := FALSE;

        IF public.fn_is_drive_file_referenced(NULL, v_drive_id)
           OR public.fn_is_org_drive_file_referenced(v_actor.organization_id, v_drive_id) THEN
            v_is_protected := TRUE;
        END IF;

        IF NOT v_is_protected AND v_app_org_id IS NOT NULL AND v_app_org_id IS DISTINCT FROM v_actor.organization_id THEN
            v_is_protected := TRUE;
        END IF;

        IF NOT v_is_protected AND EXISTS (
            SELECT 1 FROM public.drive_files df
            WHERE df.drive_file_id = v_drive_id
              AND df.organization_id IS DISTINCT FROM v_actor.organization_id
        ) THEN
            v_is_protected := TRUE;
        END IF;

        IF NOT v_is_protected THEN
            SELECT EXISTS (
                SELECT 1 FROM public.drive_deletion_queue q
                WHERE q.drive_file_id = v_drive_id
                  AND q.organization_id IS DISTINCT FROM v_actor.organization_id
                  AND q.status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
            ) INTO v_in_other_queue;
            IF v_in_other_queue THEN
                v_is_protected := TRUE;
            END IF;
        END IF;

        IF NOT v_is_protected AND EXISTS (
            SELECT 1
            FROM jsonb_array_elements_text(COALESCE(v_cand->'parent_names', '[]'::jsonb)) AS p(folder_name),
                 public.invoices i
            WHERE p.folder_name = i.id
               OR p.folder_name LIKE ('%_' || i.id)
        ) THEN
            v_is_protected := TRUE;
        END IF;

        IF NOT v_is_protected AND v_photo_stem LIKE 'ev_%' AND EXISTS (
            SELECT 1 FROM public.evidence_photos e
            WHERE e.photo_id = v_photo_stem
        ) THEN
            v_is_protected := TRUE;
        END IF;

        IF v_is_protected THEN
            v_protected_count := v_protected_count + 1;
            CONTINUE;
        END IF;

        IF v_drive_id = ANY(v_orphan_drive_ids) THEN
            CONTINUE;
        END IF;
        IF EXISTS (
            SELECT 1 FROM jsonb_array_elements(v_manual_review_items) AS m
            WHERE m->>'drive_file_id' = v_drive_id
        ) THEN
            CONTINUE;
        END IF;

        SELECT (
            EXISTS (
                SELECT 1 FROM public.drive_deletion_queue q
                WHERE q.drive_file_id = v_drive_id
                  AND q.organization_id = v_actor.organization_id
            )
            OR EXISTS (
                SELECT 1 FROM public.drive_files df_me
                WHERE df_me.drive_file_id = v_drive_id
                  AND df_me.organization_id = v_actor.organization_id
            )
        ) INTO v_has_server_org_history;

        SELECT EXISTS (
            SELECT 1 FROM public.drive_deletion_queue q
            WHERE q.drive_file_id = v_drive_id
              AND q.organization_id IS DISTINCT FROM v_actor.organization_id
        ) INTO v_has_other_org_history;

        v_has_verifiable_ownership :=
            NOT v_is_shared
            AND NOT v_has_other_org_history
            AND v_folder_verified
            AND (v_app_tag IS NULL OR v_app_tag = 'MATHERRAM')
            AND (
                (v_app_tag = 'MATHERRAM' AND v_app_org_id = v_actor.organization_id)
                OR v_has_server_org_history
            );

        IF NOT v_has_verifiable_ownership THEN
            v_manual_review_count := v_manual_review_count + 1;
            IF v_file_name <> '' AND COALESCE(array_length(v_manual_review_names, 1), 0) < 50 THEN
                v_manual_review_names := array_append(v_manual_review_names, v_file_name);
            END IF;
            v_manual_reason := CASE
                WHEN v_is_shared THEN 'Archivo compartido o sin propiedad exclusiva en Drive; requiere revisión manual'
                WHEN NOT v_folder_verified THEN 'Ubicación fuera de jerarquía verificada MATHERRAM'
                WHEN v_app_tag IS DISTINCT FROM 'MATHERRAM' AND NOT v_has_server_org_history
                    THEN 'Sin etiqueta verificable de pertenencia a MATHERRAM; requiere revisión manual'
                WHEN v_app_org_id IS DISTINCT FROM v_actor.organization_id AND NOT v_has_server_org_history
                    THEN 'Organización propietaria no verificada en Drive/BD; requiere revisión manual'
                ELSE 'Pertenencia organizacional ambigua; requiere revisión manual'
            END;
            v_manual_review_items := v_manual_review_items || jsonb_build_array(
                jsonb_build_object(
                    'drive_file_id', v_drive_id,
                    'name', COALESCE(NULLIF(v_file_name, ''), v_drive_id),
                    'reason', v_manual_reason
                )
            );
            CONTINUE;
        END IF;

        v_drive_orphans_found := v_drive_orphans_found + 1;
        IF v_file_name <> '' AND COALESCE(array_length(v_orphan_names, 1), 0) < 50 THEN
            v_orphan_names := array_append(v_orphan_names, v_file_name);
        END IF;
        v_orphan_drive_ids := array_append(v_orphan_drive_ids, v_drive_id);

        IF NOT v_effective_dry_run AND COALESCE(p_confirm_delete, FALSE) THEN
            SELECT EXISTS (
                SELECT 1 FROM public.drive_deletion_queue q
                WHERE q.organization_id = v_actor.organization_id
                  AND q.drive_file_id = v_drive_id
                  AND q.status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
            ) INTO v_in_own_queue;

            IF NOT v_in_own_queue THEN
                INSERT INTO public.drive_deletion_queue (
                    id, drive_file_id, drive_row_id, organization_id,
                    source_invoice_id, source_folio, reason,
                    requested_by_uid, requested_by_name, status, next_retry_at
                ) VALUES (
                    'ddq_' || replace(gen_random_uuid()::text, '-', ''),
                    v_drive_id,
                    NULL,
                    v_actor.organization_id,
                    NULL,
                    'HUERFANO_DRIVE',
                    LEFT(v_clean_reason, 300),
                    v_actor.id,
                    v_actor.display_name,
                    'PENDING',
                    NOW()
                )
                ON CONFLICT (organization_id, drive_file_id)
                WHERE status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
                DO NOTHING;
            END IF;
        END IF;
    END LOOP;

    IF NOT v_effective_dry_run AND COALESCE(p_confirm_delete, FALSE) AND (v_db_orphans_found > 0 OR v_drive_orphans_found > 0 OR v_manual_review_count > 0) THEN
        INSERT INTO public.audit_logs (
            id, action, actor_uid, actor_name, actor_role, target_collection, target_id,
            reason, metadata, summary, organization_id, created_at
        ) VALUES (
            v_audit_id,
            'ORPHAN_DRIVE_RECOVERY',
            v_actor.id,
            v_actor.display_name,
            v_actor.role,
            'drive_files',
            'orphan_recovery',
            LEFT(v_clean_reason, 300),
            jsonb_build_object(
                'scanned_candidates', v_scanned_candidates,
                'db_orphans_found', v_db_orphans_found,
                'drive_orphans_found', v_drive_orphans_found,
                'protected_count', v_protected_count,
                'manual_review_count', v_manual_review_count,
                'queued_drive_ids_count', COALESCE(array_length(v_orphan_drive_ids, 1), 0)
            ),
            'Usuario ' || v_actor.display_name || ' ejecutó recuperación de huérfanos: ' ||
                COALESCE(array_length(v_orphan_drive_ids, 1), 0) || ' huérfano(s) verificados (' ||
                v_db_orphans_found || ' en BD, ' || v_drive_orphans_found || ' en Drive), ' ||
                v_protected_count || ' protegido(s), ' ||
                v_manual_review_count || ' a revisión manual.',
            v_actor.organization_id,
            NOW()
        );
    END IF;

    RETURN jsonb_build_object(
        'dry_run', v_effective_dry_run,
        'confirm_delete', COALESCE(p_confirm_delete, FALSE),
        'scanned_candidates', v_scanned_candidates,
        'db_orphans_found', v_db_orphans_found,
        'drive_orphans_found', v_drive_orphans_found,
        'total_orphans_found', COALESCE(array_length(v_orphan_drive_ids, 1), 0),
        'protected_count', v_protected_count,
        'manual_review_count', v_manual_review_count,
        'manual_review_names', to_jsonb(COALESCE(v_manual_review_names, ARRAY[]::TEXT[])),
        'manual_review_items', v_manual_review_items,
        'orphan_drive_ids', to_jsonb(COALESCE(v_orphan_drive_ids, ARRAY[]::TEXT[])),
        'orphan_names', to_jsonb(COALESCE(v_orphan_names, ARRAY[]::TEXT[]))
    );
END;
$$;

-- Asegurar permisos EXECUTE estrictos:
-- RPCs internos exclusivos de service_role:
REVOKE ALL ON FUNCTION public.fn_is_drive_file_referenced(TEXT, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_is_drive_file_referenced(TEXT, TEXT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_is_org_drive_file_referenced(TEXT, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_is_org_drive_file_referenced(TEXT, TEXT) TO service_role;

REVOKE ALL ON FUNCTION public.fn_classify_and_recover_orphans(TEXT, JSONB, UUID, BOOLEAN, BOOLEAN, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.fn_classify_and_recover_orphans(TEXT, JSONB, UUID, BOOLEAN, BOOLEAN, TEXT) TO service_role;

-- RPCs de usuario autenticado (validan rol, estado ACTIVE y organization_id internamente):
GRANT EXECUTE ON FUNCTION public.fn_create_task(TEXT, TEXT, TEXT, BOOLEAN, TIMESTAMPTZ, UUID[], TEXT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_update_task(TEXT, TEXT, TEXT, TEXT, BOOLEAN, TIMESTAMPTZ, UUID[], TEXT, INT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_cancel_task(TEXT, TEXT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_employee_update_task_assignment(TEXT, TEXT, TEXT, INT, TEXT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_attach_task_evidence(TEXT, TEXT, TEXT, TEXT, TEXT, BIGINT, TEXT, TEXT, TEXT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_review_task_assignment(TEXT, TEXT, TEXT, INT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_list_tasks_page(TEXT, UUID, TEXT, INT, INT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_create_announcement(TEXT, TEXT, TEXT, TEXT, BOOLEAN, UUID[], TEXT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_update_announcement(TEXT, TEXT, TEXT, TEXT, BOOLEAN) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_mark_announcement_read(TEXT, BOOLEAN) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_list_announcements_page(INT, INT) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.fn_get_internal_inbox_badges() TO authenticated, service_role;

NOTIFY pgrst, 'reload schema';
