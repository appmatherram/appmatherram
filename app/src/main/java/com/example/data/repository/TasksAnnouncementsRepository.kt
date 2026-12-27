package com.example.data.repository

import android.content.Context
import android.net.Uri
import com.example.data.local.CatalogLocalCache
import com.example.data.media.EvidencePhotoManager
import com.example.data.remote.GoogleDriveEdgeClient
import com.example.data.remote.SupabaseConfig
import com.example.data.remote.SupabaseException
import com.example.data.remote.SupabaseHttpClient
import com.example.data.remote.TaskDeleteResult
import com.example.data.remote.TasksAnnouncementsMappers
import com.example.data.sync.OfflineSyncWorker
import com.example.data.sync.PendingSyncOp
import com.example.data.sync.SyncOpStatus
import com.example.data.sync.SyncOpType
import com.example.domain.model.AnnouncementAudience
import com.example.domain.model.AnnouncementItem
import com.example.domain.model.AnnouncementPriority
import com.example.domain.model.InternalInboxBadges
import com.example.domain.model.MATHERRAM_ORG_ID
import com.example.domain.model.TaskAssignmentStatus
import com.example.domain.model.TaskDueFilter
import com.example.domain.model.TaskFilterStatus
import com.example.domain.model.TaskItem
import com.example.domain.model.TaskPriority
import com.example.domain.model.UserAccount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

sealed interface TaskActionOutcome {
    data class Synced(val message: String) : TaskActionOutcome
    data class QueuedOffline(val message: String) : TaskActionOutcome
}

class TasksAnnouncementsRepository(
    private val appContext: Context,
    private val localCache: CatalogLocalCache = CatalogLocalCache.getInstance(appContext),
    private val httpClientOverride: SupabaseHttpClient? = null,
) {
    private fun http(): SupabaseHttpClient = httpClientOverride ?: SupabaseHttpClient.getInstance(appContext)
    private fun isRemoteConfigured(): Boolean = httpClientOverride != null || SupabaseConfig.isConfigured

    private val _tasks = MutableStateFlow<List<TaskItem>>(emptyList())
    val tasks: StateFlow<List<TaskItem>> = _tasks.asStateFlow()

    private val _announcements = MutableStateFlow<List<AnnouncementItem>>(emptyList())
    val announcements: StateFlow<List<AnnouncementItem>> = _announcements.asStateFlow()

    private val _badges = MutableStateFlow(InternalInboxBadges())
    val badges: StateFlow<InternalInboxBadges> = _badges.asStateFlow()

    private val _backendMigrationPending = MutableStateFlow(false)
    val backendMigrationPending: StateFlow<Boolean> = _backendMigrationPending.asStateFlow()

    private val _hasMoreTasks = MutableStateFlow(false)
    val hasMoreTasks: StateFlow<Boolean> = _hasMoreTasks.asStateFlow()

    private val _hasMoreAnnouncements = MutableStateFlow(false)
    val hasMoreAnnouncements: StateFlow<Boolean> = _hasMoreAnnouncements.asStateFlow()

    private fun isMissingSchemaError(err: Throwable): Boolean =
        err is SupabaseException && (
            err.isSchemaMissing ||
                (err.httpStatus == 404 && (
                    err.message.contains("PGRST202", ignoreCase = true) ||
                        err.message.contains("schema cache", ignoreCase = true) ||
                        err.message.contains("Could not find the function", ignoreCase = true)
                    ))
            )

    fun clearSessionState() {
        _tasks.value = emptyList()
        _announcements.value = emptyList()
        _badges.value = InternalInboxBadges()
        _hasMoreTasks.value = false
        _hasMoreAnnouncements.value = false
        _backendMigrationPending.value = false
    }

    suspend fun loadLocalSnapshot(account: UserAccount) = withContext(Dispatchers.IO) {
        val orgId = account.organizationId.ifBlank { MATHERRAM_ORG_ID }
        val cachedTasks = localCache.getCachedTasks(orgId, userId = account.uid)
        val cachedAnn = localCache.getCachedAnnouncements(orgId, userId = account.uid)
        val cachedBadges = localCache.getCachedInboxBadges(account.uid)
        _tasks.value = cachedTasks
        _announcements.value = cachedAnn
        _badges.value = cachedBadges
    }

    suspend fun refreshInboxBadges(
        account: UserAccount,
        forceProbe: Boolean = false,
    ): Result<InternalInboxBadges> =
        withContext(Dispatchers.IO) {
            if (!isRemoteConfigured() || (_backendMigrationPending.value && !forceProbe)) {
                val cached = localCache.getCachedInboxBadges(account.uid)
                _badges.value = cached
                return@withContext Result.success(cached)
            }
            try {
                val raw = http().rpc(
                    functionName = "fn_get_internal_inbox_badges",
                    params = JSONObject(),
                    suppressMissingSchemaErrorLog = true,
                )
                val parsed = TasksAnnouncementsMappers.parseBadges(raw)
                _backendMigrationPending.value = false
                localCache.saveInboxBadges(account.uid, parsed)
                _badges.value = parsed
                Result.success(parsed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val cached = localCache.getCachedInboxBadges(account.uid)
                _badges.value = cached
                if (isMissingSchemaError(e)) {
                    _backendMigrationPending.value = true
                    Result.success(cached)
                } else {
                    Result.failure(e)
                }
            }
        }

    suspend fun refreshTasks(
        account: UserAccount,
        statusFilter: TaskFilterStatus = TaskFilterStatus.ALL,
        assigneeUid: String? = null,
        dueFilter: TaskDueFilter = TaskDueFilter.ALL,
        limit: Int = 35,
        offset: Int = 0,
        forceProbe: Boolean = false,
    ): Result<List<TaskItem>> = withContext(Dispatchers.IO) {
        val orgId = account.organizationId.ifBlank { MATHERRAM_ORG_ID }
        if (!isRemoteConfigured() || (_backendMigrationPending.value && !forceProbe)) {
            val cached = localCache.getCachedTasks(orgId, limit + offset, 0, userId = account.uid)
            _tasks.value = cached
            _hasMoreTasks.value = false
            return@withContext Result.success(cached)
        }
        try {
            val params = JSONObject().apply {
                put("p_status", statusFilter.apiValue)
                if (!assigneeUid.isNullOrBlank()) put("p_assignee_uid", assigneeUid) else put("p_assignee_uid", JSONObject.NULL)
                put("p_due_filter", dueFilter.apiValue)
                put("p_limit", limit)
                put("p_offset", offset)
            }
            val raw = http().rpc(
                functionName = "fn_list_tasks_page",
                params = params,
                suppressMissingSchemaErrorLog = true,
            )
            _backendMigrationPending.value = false
            val root = JSONObject(raw)
            val arr = root.optJSONArray("items") ?: JSONArray()
            val hasMore = root.optBoolean("has_more", arr.length() >= limit)
            _hasMoreTasks.value = hasMore
            val shouldReplace = offset == 0 &&
                statusFilter == TaskFilterStatus.ALL &&
                assigneeUid.isNullOrBlank() &&
                dueFilter == TaskDueFilter.ALL
            localCache.saveTasksPageCache(arr, orgId, replaceExistingForOrg = shouldReplace)

            val parsed = TasksAnnouncementsMappers.parseTasksArray(arr)
            _tasks.value = if (offset <= 0) {
                if (shouldReplace) localCache.getCachedTasks(orgId, limit, 0, userId = account.uid) else parsed
            } else {
                (_tasks.value + parsed).distinctBy { it.id }
            }
            Result.success(_tasks.value)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val cached = localCache.getCachedTasks(orgId, limit + offset, 0, userId = account.uid)
            _tasks.value = cached
            _hasMoreTasks.value = false
            if (isMissingSchemaError(e)) {
                _backendMigrationPending.value = true
                Result.success(cached)
            } else {
                Result.failure(e)
            }
        }
    }

    suspend fun createTask(
        actor: UserAccount,
        title: String,
        description: String,
        priority: TaskPriority,
        requiresPhotoEvidence: Boolean,
        dueAtIso: String?,
        assigneeUids: List<String>,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(actor.isOperational && actor.roleEnum.canManageEmployees()) {
                "Solo un Administrador activo puede crear tareas."
            }
            require(title.trim().length >= 3) {
                "Escribe un título válido para la tarea."
            }
            require(assigneeUids.isNotEmpty()) {
                "Selecciona al menos un empleado responsable."
            }
            val opId = "tsk_${UUID.randomUUID().toString().replace("-", "").take(24)}"
            val params = JSONObject().apply {
                put("p_title", title.trim())
                put("p_description", description.trim())
                put("p_priority", priority.name)
                put("p_requires_photo", requiresPhotoEvidence)
                if (!dueAtIso.isNullOrBlank()) put("p_due_at", dueAtIso.trim()) else put("p_due_at", JSONObject.NULL)
                put("p_assignee_uids", JSONArray(assigneeUids.distinct()))
                put("p_operation_id", opId)
            }
            val raw = http().rpc("fn_create_task", params, suppressMissingSchemaErrorLog = true)
            _backendMigrationPending.value = false
            val taskId = JSONObject(raw).optString("task_id", opId)
            refreshTasks(actor)
            refreshInboxBadges(actor)
            taskId
        }
    }

    suspend fun updateTask(
        actor: UserAccount,
        taskId: String,
        title: String,
        description: String,
        priority: TaskPriority,
        requiresPhotoEvidence: Boolean,
        dueAtIso: String?,
        assigneeUids: List<String>,
        auditReason: String,
        expectedVersion: Int,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            require(actor.isOperational && actor.roleEnum.canManageEmployees()) {
                "Solo un Administrador activo puede editar tareas."
            }
            require(auditReason.trim().length >= 4) {
                "Indica el motivo del cambio (mínimo 4 caracteres)."
            }
            val params = JSONObject().apply {
                put("p_task_id", taskId)
                put("p_title", title.trim())
                put("p_description", description.trim())
                put("p_priority", priority.name)
                put("p_requires_photo", requiresPhotoEvidence)
                if (!dueAtIso.isNullOrBlank()) put("p_due_at", dueAtIso.trim()) else put("p_due_at", JSONObject.NULL)
                put("p_assignee_uids", JSONArray(assigneeUids.distinct()))
                put("p_audit_reason", auditReason.trim())
                put("p_expected_version", expectedVersion)
            }
            http().rpc("fn_update_task", params, suppressMissingSchemaErrorLog = true)
            _backendMigrationPending.value = false
            refreshTasks(actor)
            refreshInboxBadges(actor)
            Unit
        }
    }

    suspend fun cancelTask(
        actor: UserAccount,
        taskId: String,
        reason: String,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            require(actor.isOperational && actor.roleEnum.canManageEmployees()) {
                "Solo un Administrador activo puede cancelar tareas."
            }
            require(reason.trim().length >= 4) {
                "Indica el motivo de cancelación (mínimo 4 caracteres)."
            }
            val params = JSONObject().apply {
                put("p_task_id", taskId)
                put("p_reason", reason.trim())
            }
            http().rpc("fn_cancel_task", params, suppressMissingSchemaErrorLog = true)
            _backendMigrationPending.value = false
            refreshTasks(actor)
            refreshInboxBadges(actor)
            Unit
        }
    }

    suspend fun deleteTask(
        actor: UserAccount,
        taskId: String,
        reason: String,
    ): Result<TaskDeleteResult> = withContext(Dispatchers.IO) {
        runCatching {
            require(actor.isOperational && actor.roleEnum.canManageEmployees()) {
                "Solo un Administrador activo puede eliminar tareas."
            }
            val cleanReason = reason.trim()
            require(cleanReason.length >= 4) {
                "Indica el motivo de eliminación (mínimo 4 caracteres)."
            }
            val res = GoogleDriveEdgeClient(http()).deleteTask(taskId, cleanReason).getOrThrow()
            localCache.removeTaskFromCache(taskId)
            _tasks.value = _tasks.value.filterNot { it.id == taskId }
            refreshTasks(actor)
            refreshInboxBadges(actor)
            res
        }
    }

    suspend fun reviewTaskAssignment(
        actor: UserAccount,
        assignmentId: String,
        assigneeUid: String,
        approve: Boolean,
        comment: String,
        expectedVersion: Int,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            require(actor.isOperational && actor.roleEnum.canManageEmployees()) {
                "Solo un Administrador activo puede dictaminar entregas."
            }
            require(assigneeUid != actor.uid) {
                "No puedes aprobar ni dictaminar tus propias entregas."
            }
            val decision = if (approve) TaskAssignmentStatus.APPROVED.name else TaskAssignmentStatus.CORRECTION_REQUESTED.name
            if (!approve) {
                require(comment.trim().length >= 4) {
                    "Escribe el motivo de corrección (mínimo 4 caracteres)."
                }
            }
            val params = JSONObject().apply {
                put("p_assignment_id", assignmentId)
                put("p_decision", decision)
                put("p_comment", comment.trim())
                put("p_expected_version", expectedVersion)
            }
            http().rpc("fn_review_task_assignment", params, suppressMissingSchemaErrorLog = true)
            _backendMigrationPending.value = false
            refreshTasks(actor)
            refreshInboxBadges(actor)
            Unit
        }
    }

    suspend fun employeeUpdateAssignment(
        actor: UserAccount,
        task: TaskItem,
        assignmentId: String,
        targetStatus: TaskAssignmentStatus,
        comment: String?,
        expectedVersion: Int,
    ): Result<TaskActionOutcome> = withContext(Dispatchers.IO) {
        val assignment = task.assignments.firstOrNull { it.id == assignmentId }
            ?: return@withContext Result.failure(IllegalArgumentException("Asignación no encontrada."))
        if (assignment.assigneeUid != actor.uid) {
            return@withContext Result.failure(SecurityException("No puedes modificar una tarea asignada a otro compañero."))
        }
        if (targetStatus != TaskAssignmentStatus.IN_PROGRESS && targetStatus != TaskAssignmentStatus.SUBMITTED) {
            return@withContext Result.failure(IllegalArgumentException("El empleado solo puede iniciar o enviar a revisión."))
        }

        val orgId = actor.organizationId.ifBlank { MATHERRAM_ORG_ID }
        val userOpsForAssignment = localCache.getAllPendingSyncOpsForUser(actor.uid, orgId)
            .filter { it.itemId == assignmentId }

        if (targetStatus == TaskAssignmentStatus.SUBMITTED && task.requiresPhotoEvidence) {
            val totalPhotos = assignment.evidences.size +
                userOpsForAssignment.count { it.opType == SyncOpType.TASK_UPLOAD_EVIDENCE }
            if (totalPhotos == 0) {
                return@withContext Result.failure(
                    IllegalStateException("Esta tarea exige adjuntar al menos una fotografía comprimida antes de enviarla."),
                )
            }
        }

        val hasPendingStartForAssignment = targetStatus == TaskAssignmentStatus.SUBMITTED &&
            userOpsForAssignment.any { it.opType == SyncOpType.TASK_START }
        val effectiveExpectedVersion = expectedVersion + if (hasPendingStartForAssignment) 1 else 0

        val opId = "tskop_${UUID.randomUUID().toString().replace("-", "").take(20)}"
        val opType = if (targetStatus == TaskAssignmentStatus.IN_PROGRESS) SyncOpType.TASK_START else SyncOpType.TASK_SUBMIT
        val params = JSONObject().apply {
            put("p_assignment_id", assignmentId)
            put("p_target_status", targetStatus.name)
            if (!comment.isNullOrBlank()) put("p_comment", comment.trim()) else put("p_comment", JSONObject.NULL)
            put("p_expected_version", effectiveExpectedVersion)
            put("p_operation_id", opId)
        }

        val blockingDepOpId = if (targetStatus == TaskAssignmentStatus.SUBMITTED) {
            userOpsForAssignment.lastOrNull {
                it.opType == SyncOpType.TASK_UPLOAD_EVIDENCE || it.opType == SyncOpType.TASK_START
            }?.operationId
        } else null
        val hasPendingUploadsForAssignment = blockingDepOpId != null

        if (!isRemoteConfigured() || _backendMigrationPending.value || (targetStatus == TaskAssignmentStatus.SUBMITTED && hasPendingUploadsForAssignment)) {
            localCache.enqueuePendingSyncOp(
                PendingSyncOp(
                    operationId = opId,
                    invoiceId = task.id,
                    itemId = assignmentId,
                    opType = opType,
                    payloadJson = params.toString(),
                    status = SyncOpStatus.PENDING,
                    ownerUid = actor.uid,
                    organizationId = orgId,
                    dependsOnOpId = blockingDepOpId,
                ),
            )
            _tasks.value = localCache.getCachedTasks(orgId, userId = actor.uid)
            if (!_backendMigrationPending.value) {
                OfflineSyncWorker.schedule(appContext, immediate = true)
            }
            return@withContext Result.success(
                TaskActionOutcome.QueuedOffline("Operación guardada sin conexión. Se enviará al sincronizar."),
            )
        }

        try {
            http().rpc("fn_employee_update_task_assignment", params, suppressMissingSchemaErrorLog = true)
            _backendMigrationPending.value = false
            refreshTasks(actor)
            refreshInboxBadges(actor)
            val label = if (targetStatus == TaskAssignmentStatus.IN_PROGRESS) "Tarea iniciada." else "Entrega enviada a revisión."
            Result.success(TaskActionOutcome.Synced(label))
        } catch (e: SupabaseException) {
            if (isMissingSchemaError(e)) _backendMigrationPending.value = true
            if (isTombstonedTaskError(e)) {
                localCache.removeTaskFromCache(task.id)
                _tasks.value = localCache.getCachedTasks(orgId, userId = actor.uid)
                runCatching { refreshInboxBadges(actor) }
                Result.failure(IllegalStateException("Esta tarea ya fue eliminada por administración."))
            } else if (isTransientNetworkOrPause(e) || isMissingSchemaError(e)) {
                localCache.enqueuePendingSyncOp(
                    PendingSyncOp(
                        operationId = opId,
                        invoiceId = task.id,
                        itemId = assignmentId,
                        opType = opType,
                        payloadJson = params.toString(),
                        status = SyncOpStatus.PENDING,
                        lastError = e.message,
                        ownerUid = actor.uid,
                        organizationId = orgId,
                        dependsOnOpId = blockingDepOpId,
                    ),
                )
                _tasks.value = localCache.getCachedTasks(orgId, userId = actor.uid)
                OfflineSyncWorker.schedule(appContext)
                Result.success(
                    TaskActionOutcome.QueuedOffline("Sin conexión estable: cambio guardado en cola local pendiente."),
                )
            } else {
                Result.failure(e)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isTransientIoException(e)) {
                localCache.enqueuePendingSyncOp(
                    PendingSyncOp(
                        operationId = opId,
                        invoiceId = task.id,
                        itemId = assignmentId,
                        opType = opType,
                        payloadJson = params.toString(),
                        status = SyncOpStatus.PENDING,
                        lastError = e.message,
                        ownerUid = actor.uid,
                        organizationId = orgId,
                        dependsOnOpId = blockingDepOpId,
                    ),
                )
                _tasks.value = localCache.getCachedTasks(orgId, userId = actor.uid)
                OfflineSyncWorker.schedule(appContext)
                Result.success(
                    TaskActionOutcome.QueuedOffline("Guardado localmente como pendiente de sincronización."),
                )
            } else {
                Result.failure(e)
            }
        }
    }

    suspend fun attachTaskPhotoEvidence(
        actor: UserAccount,
        task: TaskItem,
        assignmentId: String,
        sourceUri: Uri,
        caption: String? = null,
        allowLegibilityException: Boolean = false,
    ): Result<TaskActionOutcome> = withContext(Dispatchers.IO) {
        val assignment = task.assignments.firstOrNull { it.id == assignmentId }
            ?: return@withContext Result.failure(IllegalArgumentException("Asignación no encontrada."))
        if (!actor.roleEnum.canManageEmployees() && assignment.assigneeUid != actor.uid) {
            return@withContext Result.failure(SecurityException("No puedes adjuntar fotos en tareas ajenas."))
        }

        val compressed = EvidencePhotoManager.compressEvidencePhoto(
            context = appContext,
            sourceUri = sourceUri,
            allowLegibilityException = allowLegibilityException,
        ).getOrElse { return@withContext Result.failure(it) }

        val opId = "tevop_${UUID.randomUUID().toString().replace("-", "").take(20)}"
        val safeTitle = task.title.trim().take(32).ifBlank { "Tarea" }
        val taskLabel = "${safeTitle}_${task.id}"
        val queuePayload = JSONObject().apply {
            put("taskId", task.id)
            put("assignmentId", assignmentId)
            put("taskLabel", taskLabel)
            put("localFilePath", compressed.compressedFile.absolutePath)
            put("fileName", "${compressed.photoId}.jpg")
            put("mimeType", compressed.mimeType)
            put("sha256Hex", compressed.sha256Hex)
            put("compressedBytes", compressed.compressedBytes)
            put("caption", caption?.trim() ?: "")
            put("operationId", opId)
        }

        val orgId = actor.organizationId.ifBlank { MATHERRAM_ORG_ID }
        val pendingTaskStartDep = localCache.getAllPendingSyncOpsForUser(actor.uid, orgId)
            .lastOrNull { it.itemId == assignmentId && it.opType == SyncOpType.TASK_START }
            ?.operationId

        if (!isRemoteConfigured() || _backendMigrationPending.value || pendingTaskStartDep != null) {
            localCache.enqueuePendingSyncOp(
                PendingSyncOp(
                    operationId = opId,
                    invoiceId = task.id,
                    itemId = assignmentId,
                    opType = SyncOpType.TASK_UPLOAD_EVIDENCE,
                    payloadJson = queuePayload.toString(),
                    status = SyncOpStatus.PENDING,
                    ownerUid = actor.uid,
                    organizationId = orgId,
                    dependsOnOpId = pendingTaskStartDep,
                ),
            )
            _tasks.value = localCache.getCachedTasks(orgId, userId = actor.uid)
            if (!_backendMigrationPending.value) {
                OfflineSyncWorker.schedule(appContext, immediate = false)
            }
            return@withContext Result.success(
                TaskActionOutcome.QueuedOffline(
                    "Foto optimizada (${compressed.compressedBytes / 1024} KB, EXIF limpio) en cola local.",
                ),
            )
        }

        try {
            val uploaded = EvidencePhotoManager.uploadTaskEvidence(
                context = appContext,
                taskId = task.id,
                taskAssignmentId = assignmentId,
                taskLabel = taskLabel,
                result = compressed,
                httpClientOverride = http(),
            ).getOrThrow()

            val googleDriveId = uploaded.googleDriveFileId?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Google Drive no devolvió el identificador del archivo subido.")

            val rpcParams = JSONObject().apply {
                put("p_assignment_id", assignmentId)
                put("p_drive_row_id", uploaded.driveFileId ?: "")
                put("p_drive_file_id", googleDriveId)
                put("p_storage_path", uploaded.storagePath)
                put("p_sha256_hash", uploaded.sha256Hex ?: compressed.sha256Hex)
                put("p_compressed_bytes", compressed.compressedBytes)
                put("p_mime_type", compressed.mimeType)
                if (!caption.isNullOrBlank()) put("p_caption", caption.trim()) else put("p_caption", JSONObject.NULL)
                put("p_operation_id", opId)
            }
            http().rpc("fn_attach_task_evidence", rpcParams, suppressMissingSchemaErrorLog = true)
            _backendMigrationPending.value = false
            EvidencePhotoManager.cleanupLocalFiles(compressed.compressedFile)
            refreshTasks(actor)
            val savedKb = ((compressed.originalBytes - compressed.compressedBytes).coerceAtLeast(0L) / 1024L)
            val dedupNote = if (uploaded.deduplicated) " (reutilizada SHA-256)" else ""
            Result.success(
                TaskActionOutcome.Synced(
                    "Evidencia optimizada (${compressed.compressedBytes / 1024} KB, -$savedKb KB)$dedupNote adjunta.",
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: SupabaseException) {
            if (isMissingSchemaError(e)) _backendMigrationPending.value = true
            if (isTombstonedTaskError(e)) {
                EvidencePhotoManager.cleanupLocalFiles(compressed.compressedFile)
                localCache.removeTaskFromCache(task.id)
                _tasks.value = localCache.getCachedTasks(orgId, userId = actor.uid)
                runCatching { refreshInboxBadges(actor) }
                Result.failure(IllegalStateException("Esta tarea ya fue eliminada por administración."))
            } else if (isTransientNetworkOrPause(e) || isMissingSchemaError(e)) {
                localCache.enqueuePendingSyncOp(
                    PendingSyncOp(
                        operationId = opId,
                        invoiceId = task.id,
                        itemId = assignmentId,
                        opType = SyncOpType.TASK_UPLOAD_EVIDENCE,
                        payloadJson = queuePayload.toString(),
                        status = SyncOpStatus.PENDING,
                        lastError = e.message,
                        ownerUid = actor.uid,
                        organizationId = orgId,
                        dependsOnOpId = pendingTaskStartDep,
                    ),
                )
                _tasks.value = localCache.getCachedTasks(orgId, userId = actor.uid)
                OfflineSyncWorker.schedule(appContext)
                Result.success(
                    TaskActionOutcome.QueuedOffline(
                        "Foto comprimida (${compressed.compressedBytes / 1024} KB) guardada offline para subir al reconectar.",
                    ),
                )
            } else {
                EvidencePhotoManager.cleanupLocalFiles(compressed.compressedFile)
                Result.failure(e)
            }
        } catch (e: Exception) {
            if (isTransientIoException(e)) {
                localCache.enqueuePendingSyncOp(
                    PendingSyncOp(
                        operationId = opId,
                        invoiceId = task.id,
                        itemId = assignmentId,
                        opType = SyncOpType.TASK_UPLOAD_EVIDENCE,
                        payloadJson = queuePayload.toString(),
                        status = SyncOpStatus.PENDING,
                        lastError = e.message,
                        ownerUid = actor.uid,
                        organizationId = orgId,
                        dependsOnOpId = pendingTaskStartDep,
                    ),
                )
                _tasks.value = localCache.getCachedTasks(orgId, userId = actor.uid)
                OfflineSyncWorker.schedule(appContext)
                Result.success(
                    TaskActionOutcome.QueuedOffline(
                        "Foto comprimida (${compressed.compressedBytes / 1024} KB) guardada offline para subir al reconectar.",
                    ),
                )
            } else {
                EvidencePhotoManager.cleanupLocalFiles(compressed.compressedFile)
                Result.failure(e)
            }
        }
    }

    suspend fun loadTaskEvidenceThumbnail(
        storagePath: String,
        localPendingPath: String? = null,
        sha256: String = "",
    ): File? = withContext(Dispatchers.IO) {
        if (!localPendingPath.isNullOrBlank()) {
            val localFile = File(localPendingPath)
            if (localFile.exists()) {
                return@withContext EvidencePhotoManager.getOrCreateLocalThumbnail(
                    context = appContext,
                    key = sha256.ifBlank { localFile.nameWithoutExtension },
                    sourceFile = localFile,
                )
            }
        }
        val key = sha256.ifBlank { storagePath.hashCode().toString() }
        val existingThumb = EvidencePhotoManager.getOrCreateLocalThumbnail(appContext, key)
        if (existingThumb != null) return@withContext existingThumb

        val bytes = EvidencePhotoManager.fetchEvidenceBytes(
            storagePath = storagePath,
            maxBytes = 1024L * 1024L,
            context = appContext,
        ).getOrNull() ?: return@withContext null

        EvidencePhotoManager.getOrCreateLocalThumbnail(
            context = appContext,
            key = key,
            rawBytes = bytes,
        )
    }

    // --- COMUNICADOS INTERNOS ---

    suspend fun refreshAnnouncements(
        account: UserAccount,
        limit: Int = 35,
        offset: Int = 0,
        forceProbe: Boolean = false,
    ): Result<List<AnnouncementItem>> = withContext(Dispatchers.IO) {
        val orgId = account.organizationId.ifBlank { MATHERRAM_ORG_ID }
        if (!isRemoteConfigured() || (_backendMigrationPending.value && !forceProbe)) {
            val cached = localCache.getCachedAnnouncements(orgId, limit + offset, 0, userId = account.uid)
            _announcements.value = cached
            _hasMoreAnnouncements.value = false
            return@withContext Result.success(cached)
        }
        try {
            val params = JSONObject().apply {
                put("p_limit", limit)
                put("p_offset", offset)
            }
            val raw = http().rpc(
                functionName = "fn_list_announcements_page",
                params = params,
                suppressMissingSchemaErrorLog = true,
            )
            _backendMigrationPending.value = false
            val root = JSONObject(raw)
            val arr = root.optJSONArray("items") ?: JSONArray()
            val hasMore = root.optBoolean("has_more", arr.length() >= limit)
            _hasMoreAnnouncements.value = hasMore
            localCache.saveAnnouncementsPageCache(arr, orgId, replaceExistingForOrg = (offset == 0))
            val list = localCache.getCachedAnnouncements(orgId, limit + offset, 0, userId = account.uid)
            _announcements.value = list
            Result.success(list)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val cached = localCache.getCachedAnnouncements(orgId, limit + offset, 0, userId = account.uid)
            _announcements.value = cached
            _hasMoreAnnouncements.value = false
            if (isMissingSchemaError(e)) {
                _backendMigrationPending.value = true
                Result.success(cached)
            } else {
                Result.failure(e)
            }
        }
    }

    suspend fun createAnnouncement(
        actor: UserAccount,
        title: String,
        message: String,
        priority: AnnouncementPriority,
        audienceType: AnnouncementAudience,
        requiresReadConfirmation: Boolean,
        targetUids: List<String>,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(actor.isOperational && actor.roleEnum.canManageEmployees()) {
                "Solo un Administrador activo puede publicar comunicados."
            }
            require(title.trim().length >= 3 && message.trim().length >= 3) {
                "Título y mensaje son obligatorios."
            }
            if (audienceType == AnnouncementAudience.SELECTED) {
                require(targetUids.isNotEmpty()) {
                    "Selecciona al menos un empleado destinatario."
                }
            }
            val opId = "ann_${UUID.randomUUID().toString().replace("-", "").take(24)}"
            val params = JSONObject().apply {
                put("p_title", title.trim())
                put("p_message", message.trim())
                put("p_priority", priority.name)
                put("p_audience_type", audienceType.name)
                put("p_requires_confirmation", requiresReadConfirmation)
                put("p_target_uids", JSONArray(targetUids.distinct()))
                put("p_operation_id", opId)
            }
            val raw = http().rpc("fn_create_announcement", params, suppressMissingSchemaErrorLog = true)
            _backendMigrationPending.value = false
            val annId = JSONObject(raw).optString("announcement_id", opId)
            refreshAnnouncements(actor)
            refreshInboxBadges(actor)
            annId
        }
    }

    suspend fun updateAnnouncement(
        actor: UserAccount,
        announcement: AnnouncementItem,
        title: String,
        message: String,
        priority: AnnouncementPriority,
        requiresReadConfirmation: Boolean,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            require(actor.isOperational && actor.roleEnum.canManageEmployees()) {
                "Solo un Administrador activo puede editar comunicados."
            }
            require(announcement.canAdminEdit) {
                "Este comunicado ya fue leído y no puede editarse silenciosamente; publica un nuevo comunicado."
            }
            val params = JSONObject().apply {
                put("p_announcement_id", announcement.id)
                put("p_title", title.trim())
                put("p_message", message.trim())
                put("p_priority", priority.name)
                put("p_requires_confirmation", requiresReadConfirmation)
            }
            http().rpc("fn_update_announcement", params, suppressMissingSchemaErrorLog = true)
            _backendMigrationPending.value = false
            refreshAnnouncements(actor)
            Unit
        }
    }

    suspend fun createAnnouncementRevision(
        actor: UserAccount,
        parentAnnouncementId: String,
        title: String,
        message: String,
        priority: AnnouncementPriority,
        audienceType: AnnouncementAudience,
        requiresReadConfirmation: Boolean,
        targetUids: List<String>,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(actor.isOperational && actor.roleEnum.canManageEmployees()) {
                "Solo un Administrador activo puede publicar correcciones de comunicados."
            }
            require(title.trim().length >= 3 && message.trim().length >= 3) {
                "Título y mensaje son obligatorios."
            }
            if (audienceType == AnnouncementAudience.SELECTED) {
                require(targetUids.isNotEmpty()) {
                    "Selecciona al menos un empleado destinatario."
                }
            }
            val opId = "annrev_${UUID.randomUUID().toString().replace("-", "").take(22)}"
            val params = JSONObject().apply {
                put("p_parent_announcement_id", parentAnnouncementId)
                put("p_title", title.trim())
                put("p_message", message.trim())
                put("p_priority", priority.name)
                put("p_audience_type", audienceType.name)
                put("p_requires_confirmation", requiresReadConfirmation)
                put("p_target_uids", JSONArray(targetUids.distinct()))
                put("p_operation_id", opId)
            }
            val raw = try {
                http().rpc("fn_create_announcement_revision", params, suppressMissingSchemaErrorLog = true)
            } catch (e: SupabaseException) {
                if (!e.isSchemaMissing) throw e
                val fallbackParams = JSONObject().apply {
                    put("p_title", title.trim())
                    put("p_message", message.trim())
                    put("p_priority", priority.name)
                    put("p_audience_type", audienceType.name)
                    put("p_requires_confirmation", requiresReadConfirmation)
                    put("p_target_uids", JSONArray(targetUids.distinct()))
                    put("p_operation_id", opId)
                }
                http().rpc("fn_create_announcement", fallbackParams, suppressMissingSchemaErrorLog = true)
            }
            _backendMigrationPending.value = false
            val annId = JSONObject(raw).optString("announcement_id", opId)
            refreshAnnouncements(actor)
            refreshInboxBadges(actor)
            annId
        }
    }

    suspend fun deleteAnnouncement(
        actor: UserAccount,
        announcementId: String,
        reason: String,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            require(actor.isOperational && actor.roleEnum.canManageEmployees()) {
                "Solo un Administrador activo puede eliminar comunicados."
            }
            val cleanReason = reason.trim().ifBlank { "Eliminado por administración" }
            require(cleanReason.length >= 4) {
                "Indica el motivo de eliminación (mínimo 4 caracteres)."
            }
            val params = JSONObject().apply {
                put("p_announcement_id", announcementId)
                put("p_reason", cleanReason)
            }
            http().rpc("fn_delete_announcement", params, suppressMissingSchemaErrorLog = true)
            _backendMigrationPending.value = false
            localCache.removeAnnouncementFromCache(announcementId)
            _announcements.value = _announcements.value.filterNot { it.id == announcementId }
            refreshAnnouncements(actor)
            refreshInboxBadges(actor)
            Unit
        }
    }

    suspend fun markAnnouncementRead(
        actor: UserAccount,
        announcement: AnnouncementItem,
        confirm: Boolean,
    ): Result<TaskActionOutcome> = withContext(Dispatchers.IO) {
        val opId = "annrd_${announcement.id}_${actor.uid}".take(48)
        val effectiveConfirm = confirm || !announcement.myConfirmedAtIso.isNullOrBlank()
        val params = JSONObject().apply {
            put("p_announcement_id", announcement.id)
            put("p_confirm", effectiveConfirm)
        }
        val offlinePayload = JSONObject().apply {
            put("announcementId", announcement.id)
            put("confirm", effectiveConfirm)
            put("rpcParams", params)
        }
        val orgId = actor.organizationId.ifBlank { MATHERRAM_ORG_ID }
        val nowIso = java.time.Instant.now().toString()
        localCache.markAnnouncementReadOptimistically(
            announcementId = announcement.id,
            userId = actor.uid,
            userName = actor.displayName.ifBlank { actor.username },
            confirm = effectiveConfirm,
            nowIso = nowIso,
        )
        _announcements.value = localCache.getCachedAnnouncements(orgId, userId = actor.uid)
        _badges.value = localCache.getCachedInboxBadges(actor.uid)

        if (!isRemoteConfigured() || _backendMigrationPending.value) {
            localCache.enqueuePendingSyncOp(
                PendingSyncOp(
                    operationId = opId,
                    invoiceId = announcement.id,
                    itemId = actor.uid,
                    opType = SyncOpType.ANNOUNCEMENT_READ,
                    payloadJson = offlinePayload.toString(),
                    status = SyncOpStatus.PENDING,
                    ownerUid = actor.uid,
                    organizationId = orgId,
                ),
            )
            _announcements.value = localCache.getCachedAnnouncements(orgId, userId = actor.uid)
            return@withContext Result.success(TaskActionOutcome.QueuedOffline("Lectura guardada localmente."))
        }

        try {
            http().rpc("fn_mark_announcement_read", params, suppressMissingSchemaErrorLog = true)
            _backendMigrationPending.value = false
            refreshAnnouncements(actor)
            refreshInboxBadges(actor)
            val msg = if (effectiveConfirm) "Lectura confirmada." else "Comunicado marcado como leído."
            Result.success(TaskActionOutcome.Synced(msg))
        } catch (e: CancellationException) {
            throw e
        } catch (e: SupabaseException) {
            val isPermissionOrAuthError = e.httpStatus == 403 ||
                e.httpStatus == 401 ||
                e.category == com.example.data.remote.SupabaseErrorCategory.PERMISSION_DENIED ||
                e.category == com.example.data.remote.SupabaseErrorCategory.SUSPENDED_ACCOUNT ||
                e.category == com.example.data.remote.SupabaseErrorCategory.EXPIRED_SESSION
            if (isPermissionOrAuthError) {
                refreshAnnouncements(actor)
                refreshInboxBadges(actor)
                return@withContext Result.failure(e)
            }
            val isDeleted = e.message.contains("TOMBSTONE_DELETED", ignoreCase = true) ||
                e.httpStatus == 404 ||
                e.httpStatus == 410 ||
                (e.httpStatus == 400 && (e.message.contains("eliminado", ignoreCase = true) || e.message.contains("no encontrado", ignoreCase = true)))
            if (isDeleted && !e.isSchemaMissing) {
                localCache.removeAnnouncementFromCache(announcement.id)
                _announcements.value = localCache.getCachedAnnouncements(orgId, userId = actor.uid)
                refreshInboxBadges(actor)
                return@withContext Result.failure(IllegalStateException("Este comunicado ya fue eliminado por administración."))
            }
            if (isMissingSchemaError(e)) _backendMigrationPending.value = true
            localCache.enqueuePendingSyncOp(
                PendingSyncOp(
                    operationId = opId,
                    invoiceId = announcement.id,
                    itemId = actor.uid,
                    opType = SyncOpType.ANNOUNCEMENT_READ,
                    payloadJson = offlinePayload.toString(),
                    status = SyncOpStatus.PENDING,
                    lastError = e.message,
                    ownerUid = actor.uid,
                    organizationId = orgId,
                ),
            )
            _announcements.value = localCache.getCachedAnnouncements(orgId, userId = actor.uid)
            if (!_backendMigrationPending.value) {
                OfflineSyncWorker.schedule(appContext)
            }
            Result.success(
                TaskActionOutcome.QueuedOffline("Guardado sin conexión; se sincronizará al reconectar."),
            )
        } catch (e: Exception) {
            localCache.enqueuePendingSyncOp(
                PendingSyncOp(
                    operationId = opId,
                    invoiceId = announcement.id,
                    itemId = actor.uid,
                    opType = SyncOpType.ANNOUNCEMENT_READ,
                    payloadJson = offlinePayload.toString(),
                    status = SyncOpStatus.PENDING,
                    lastError = e.message,
                    ownerUid = actor.uid,
                    organizationId = orgId,
                ),
            )
            _announcements.value = localCache.getCachedAnnouncements(orgId, userId = actor.uid)
            if (!_backendMigrationPending.value) {
                OfflineSyncWorker.schedule(appContext)
            }
            Result.success(
                TaskActionOutcome.QueuedOffline("Guardado sin conexión; se sincronizará al reconectar."),
            )
        }
    }

    private fun isTransientNetworkOrPause(e: SupabaseException): Boolean =
        e.httpStatus == 0 || e.isServerPaused || e.isRateLimited || e.httpStatus >= 500

    private fun isTombstonedTaskError(e: SupabaseException): Boolean =
        !e.isSchemaMissing && (
            e.message.contains("TOMBSTONE_DELETED", ignoreCase = true) ||
                e.httpStatus == 404 ||
                e.httpStatus == 410 ||
                (e.httpStatus in setOf(400, 409) && (
                    e.message.contains("eliminada", ignoreCase = true) ||
                        e.message.contains("eliminado", ignoreCase = true) ||
                        e.message.contains("no encontrada", ignoreCase = true) ||
                        e.message.contains("no encontrado", ignoreCase = true)
                    ))
            )

    private fun isTransientIoException(e: Throwable): Boolean =
        generateSequence(e) { it.cause }.any { it is java.io.IOException }
}
