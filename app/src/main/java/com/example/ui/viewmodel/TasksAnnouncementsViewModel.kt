package com.example.ui.viewmodel

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.repository.TaskActionOutcome
import com.example.data.repository.TasksAnnouncementsRepository
import com.example.domain.model.AnnouncementAudience
import com.example.domain.model.AnnouncementItem
import com.example.domain.model.AnnouncementPriority
import com.example.domain.model.InternalInboxBadges
import com.example.domain.model.TaskAssignmentStatus
import com.example.domain.model.TaskDueFilter
import com.example.domain.model.TaskFilterStatus
import com.example.domain.model.TaskItem
import com.example.domain.model.TaskPriority
import com.example.domain.model.UserAccount
import com.example.security.toUserFacingErrorMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

class TasksAnnouncementsViewModel(
    private val appContext: Context,
    private val currentAccountProvider: () -> UserAccount?,
    private val repository: TasksAnnouncementsRepository = TasksAnnouncementsRepository(appContext),
) : ViewModel() {

    val tasks: StateFlow<List<TaskItem>> = repository.tasks
    val announcements: StateFlow<List<AnnouncementItem>> = repository.announcements
    val badges: StateFlow<InternalInboxBadges> = repository.badges
    val backendMigrationPending: StateFlow<Boolean> = repository.backendMigrationPending
    val hasMoreTasks: StateFlow<Boolean> = repository.hasMoreTasks
    val hasMoreAnnouncements: StateFlow<Boolean> = repository.hasMoreAnnouncements

    private val _isLoadingTasks = MutableStateFlow(false)
    val isLoadingTasks: StateFlow<Boolean> = _isLoadingTasks.asStateFlow()

    private val _isLoadingMoreTasks = MutableStateFlow(false)
    val isLoadingMoreTasks: StateFlow<Boolean> = _isLoadingMoreTasks.asStateFlow()

    private val _isLoadingAnnouncements = MutableStateFlow(false)
    val isLoadingAnnouncements: StateFlow<Boolean> = _isLoadingAnnouncements.asStateFlow()

    private val _isLoadingMoreAnnouncements = MutableStateFlow(false)
    val isLoadingMoreAnnouncements: StateFlow<Boolean> = _isLoadingMoreAnnouncements.asStateFlow()

    private val _isSaving = MutableStateFlow(false)
    val isSaving: StateFlow<Boolean> = _isSaving.asStateFlow()

    private val _statusFilter = MutableStateFlow(TaskFilterStatus.ALL)
    val statusFilter: StateFlow<TaskFilterStatus> = _statusFilter.asStateFlow()

    private val _dueFilter = MutableStateFlow(TaskDueFilter.ALL)
    val dueFilter: StateFlow<TaskDueFilter> = _dueFilter.asStateFlow()

    private val _assigneeFilterUid = MutableStateFlow<String?>(null)
    val assigneeFilterUid: StateFlow<String?> = _assigneeFilterUid.asStateFlow()

    private val _feedbackMessage = MutableStateFlow<String?>(null)
    val feedbackMessage: StateFlow<String?> = _feedbackMessage.asStateFlow()

    fun clearFeedbackMessage() {
        _feedbackMessage.value = null
    }

    fun clearSessionState() {
        repository.clearSessionState()
        _statusFilter.value = TaskFilterStatus.ALL
        _dueFilter.value = TaskDueFilter.ALL
        _assigneeFilterUid.value = null
    }

    fun syncOnLoginOrManualRefresh(
        account: UserAccount? = currentAccountProvider(),
        userInitiated: Boolean = false,
    ) {
        val actor = account ?: return
        viewModelScope.launch {
            repository.loadLocalSnapshot(actor)
            repository.refreshInboxBadges(actor, forceProbe = userInitiated)
            if (repository.backendMigrationPending.value) {
                repository.refreshTasks(
                    account = actor,
                    statusFilter = _statusFilter.value,
                    assigneeUid = _assigneeFilterUid.value,
                    dueFilter = _dueFilter.value,
                    forceProbe = false,
                )
                repository.refreshAnnouncements(actor, forceProbe = false)
                if (userInitiated) {
                    _feedbackMessage.value = "Mostrando la información guardada en este equipo. Se actualizará cuando el servicio esté disponible."
                }
                return@launch
            }
            repository.refreshTasks(
                account = actor,
                statusFilter = _statusFilter.value,
                assigneeUid = _assigneeFilterUid.value,
                dueFilter = _dueFilter.value,
                forceProbe = false,
            )
            repository.refreshAnnouncements(actor, forceProbe = false)
        }
    }

    fun refreshBadgesOnly(account: UserAccount? = currentAccountProvider()) {
        val actor = account ?: return
        viewModelScope.launch {
            repository.refreshInboxBadges(actor)
        }
    }

    fun setTaskFilters(
        status: TaskFilterStatus = _statusFilter.value,
        due: TaskDueFilter = _dueFilter.value,
        assigneeUid: String? = _assigneeFilterUid.value,
    ) {
        _statusFilter.value = status
        _dueFilter.value = due
        _assigneeFilterUid.value = assigneeUid
        refreshTasks()
    }

    fun refreshTasks(
        account: UserAccount? = currentAccountProvider(),
        forceProbe: Boolean = false,
    ) {
        val actor = account ?: return
        viewModelScope.launch {
            _isLoadingTasks.value = true
            repository.refreshTasks(
                account = actor,
                statusFilter = _statusFilter.value,
                assigneeUid = _assigneeFilterUid.value,
                dueFilter = _dueFilter.value,
                forceProbe = forceProbe,
            ).onFailure { err ->
                if (tasks.value.isEmpty()) {
                    _feedbackMessage.value = toUserFacingErrorMessage(err, "No se pudieron cargar las tareas.")
                }
            }
            if (!repository.backendMigrationPending.value) {
                repository.refreshInboxBadges(actor)
            }
            _isLoadingTasks.value = false
        }
    }

    fun loadMoreTasks(account: UserAccount? = currentAccountProvider()) {
        val actor = account ?: return
        if (_isLoadingMoreTasks.value || !hasMoreTasks.value) return
        viewModelScope.launch {
            _isLoadingMoreTasks.value = true
            repository.refreshTasks(
                account = actor,
                statusFilter = _statusFilter.value,
                assigneeUid = _assigneeFilterUid.value,
                dueFilter = _dueFilter.value,
                limit = 35,
                offset = tasks.value.size,
                forceProbe = false,
            ).onFailure { err ->
                _feedbackMessage.value = toUserFacingErrorMessage(err, "No se pudieron cargar más tareas.")
            }
            _isLoadingMoreTasks.value = false
        }
    }

    fun refreshAnnouncements(
        account: UserAccount? = currentAccountProvider(),
        forceProbe: Boolean = false,
    ) {
        val actor = account ?: return
        viewModelScope.launch {
            _isLoadingAnnouncements.value = true
            repository.refreshAnnouncements(actor, forceProbe = forceProbe).onFailure { err ->
                if (announcements.value.isEmpty()) {
                    _feedbackMessage.value = toUserFacingErrorMessage(err, "No se pudieron cargar los comunicados.")
                }
            }
            if (!repository.backendMigrationPending.value) {
                repository.refreshInboxBadges(actor)
            }
            _isLoadingAnnouncements.value = false
        }
    }

    fun loadMoreAnnouncements(account: UserAccount? = currentAccountProvider()) {
        val actor = account ?: return
        if (_isLoadingMoreAnnouncements.value || !hasMoreAnnouncements.value) return
        viewModelScope.launch {
            _isLoadingMoreAnnouncements.value = true
            repository.refreshAnnouncements(
                account = actor,
                limit = 35,
                offset = announcements.value.size,
                forceProbe = false,
            ).onFailure { err ->
                _feedbackMessage.value = toUserFacingErrorMessage(err, "No se pudieron cargar más comunicados.")
            }
            _isLoadingMoreAnnouncements.value = false
        }
    }

    fun createTask(
        title: String,
        description: String,
        priority: TaskPriority,
        requiresPhotoEvidence: Boolean,
        dueAtIso: String?,
        assigneeUids: List<String>,
        onSuccess: () -> Unit = {},
    ) {
        val actor = currentAccountProvider() ?: return
        viewModelScope.launch {
            _isSaving.value = true
            repository.createTask(
                actor = actor,
                title = title,
                description = description,
                priority = priority,
                requiresPhotoEvidence = requiresPhotoEvidence,
                dueAtIso = dueAtIso,
                assigneeUids = assigneeUids,
            ).onSuccess {
                _feedbackMessage.value = "Tarea creada y asignada."
                onSuccess()
            }.onFailure { err ->
                _feedbackMessage.value = toUserFacingErrorMessage(err, "No se pudo crear la tarea.")
            }
            _isSaving.value = false
        }
    }

    fun updateTask(
        task: TaskItem,
        title: String,
        description: String,
        priority: TaskPriority,
        requiresPhotoEvidence: Boolean,
        dueAtIso: String?,
        assigneeUids: List<String>,
        auditReason: String,
        onSuccess: () -> Unit = {},
    ) {
        val actor = currentAccountProvider() ?: return
        viewModelScope.launch {
            _isSaving.value = true
            repository.updateTask(
                actor = actor,
                taskId = task.id,
                title = title,
                description = description,
                priority = priority,
                requiresPhotoEvidence = requiresPhotoEvidence,
                dueAtIso = dueAtIso,
                assigneeUids = assigneeUids,
                auditReason = auditReason,
                expectedVersion = task.version,
            ).onSuccess {
                _feedbackMessage.value = "Tarea actualizada."
                onSuccess()
            }.onFailure { err ->
                _feedbackMessage.value = toUserFacingErrorMessage(err, "No se pudo editar la tarea.")
            }
            _isSaving.value = false
        }
    }

    fun cancelTask(
        task: TaskItem,
        reason: String,
        onSuccess: () -> Unit = {},
    ) {
        val actor = currentAccountProvider() ?: return
        viewModelScope.launch {
            _isSaving.value = true
            repository.cancelTask(actor, task.id, reason)
                .onSuccess {
                    _feedbackMessage.value = "Tarea cancelada."
                    onSuccess()
                }
                .onFailure { err ->
                    _feedbackMessage.value = toUserFacingErrorMessage(err, "No se pudo cancelar la tarea.")
                }
            _isSaving.value = false
        }
    }

    fun deleteTask(
        task: TaskItem,
        reason: String,
        onSuccess: () -> Unit = {},
    ) {
        val actor = currentAccountProvider() ?: return
        viewModelScope.launch {
            _isSaving.value = true
            repository.deleteTask(actor, task.id, reason)
                .onSuccess { res ->
                    val summary = buildString {
                        append("Tarea eliminada.")
                        if (res.driveFilesDeleted > 0 || res.foldersDeleted > 0) {
                            append(" Drive: ${res.driveFilesDeleted} foto(s) y ${res.foldersDeleted} carpeta(s) vacía(s) eliminada(s).")
                        }
                        if (res.pendingFolderQueueCount > 0 || res.pendingQueueCount > 0) {
                            append(" Limpieza en segundo plano pendiente: ${res.pendingQueueCount + res.pendingFolderQueueCount}.")
                        }
                    }
                    _feedbackMessage.value = summary
                    onSuccess()
                }
                .onFailure { err ->
                    _feedbackMessage.value = toUserFacingErrorMessage(err, "No se pudo eliminar la tarea.")
                }
            _isSaving.value = false
        }
    }

    fun reviewAssignment(
        assignmentId: String,
        assigneeUid: String,
        approve: Boolean,
        comment: String,
        expectedVersion: Int,
        onSuccess: () -> Unit = {},
    ) {
        val actor = currentAccountProvider() ?: return
        viewModelScope.launch {
            _isSaving.value = true
            repository.reviewTaskAssignment(
                actor = actor,
                assignmentId = assignmentId,
                assigneeUid = assigneeUid,
                approve = approve,
                comment = comment,
                expectedVersion = expectedVersion,
            ).onSuccess {
                _feedbackMessage.value = if (approve) "Entrega aprobada." else "Corrección solicitada al empleado."
                onSuccess()
            }.onFailure { err ->
                _feedbackMessage.value = toUserFacingErrorMessage(err, "No se pudo registrar la revisión.")
            }
            _isSaving.value = false
        }
    }

    fun startAssignment(
        task: TaskItem,
        assignmentId: String,
        expectedVersion: Int,
    ) {
        val actor = currentAccountProvider() ?: return
        viewModelScope.launch {
            _isSaving.value = true
            repository.employeeUpdateAssignment(
                actor = actor,
                task = task,
                assignmentId = assignmentId,
                targetStatus = TaskAssignmentStatus.IN_PROGRESS,
                comment = null,
                expectedVersion = expectedVersion,
            ).onSuccess { outcome ->
                _feedbackMessage.value = when (outcome) {
                    is TaskActionOutcome.Synced -> outcome.message
                    is TaskActionOutcome.QueuedOffline -> outcome.message
                }
            }.onFailure { err ->
                _feedbackMessage.value = toUserFacingErrorMessage(err, "No se pudo iniciar la tarea.")
            }
            _isSaving.value = false
        }
    }

    fun submitAssignment(
        task: TaskItem,
        assignmentId: String,
        comment: String,
        expectedVersion: Int,
        onSuccess: () -> Unit = {},
    ) {
        val actor = currentAccountProvider() ?: return
        viewModelScope.launch {
            _isSaving.value = true
            repository.employeeUpdateAssignment(
                actor = actor,
                task = task,
                assignmentId = assignmentId,
                targetStatus = TaskAssignmentStatus.SUBMITTED,
                comment = comment,
                expectedVersion = expectedVersion,
            ).onSuccess { outcome ->
                _feedbackMessage.value = when (outcome) {
                    is TaskActionOutcome.Synced -> outcome.message
                    is TaskActionOutcome.QueuedOffline -> outcome.message
                }
                onSuccess()
            }.onFailure { err ->
                _feedbackMessage.value = toUserFacingErrorMessage(err, "No se pudo enviar a revisión.")
            }
            _isSaving.value = false
        }
    }

    fun attachTaskPhoto(
        task: TaskItem,
        assignmentId: String,
        sourceUri: Uri,
        caption: String? = null,
        allowLegibilityException: Boolean = false,
    ) {
        val actor = currentAccountProvider() ?: return
        viewModelScope.launch {
            _isSaving.value = true
            repository.attachTaskPhotoEvidence(
                actor = actor,
                task = task,
                assignmentId = assignmentId,
                sourceUri = sourceUri,
                caption = caption,
                allowLegibilityException = allowLegibilityException,
            ).onSuccess { outcome ->
                _feedbackMessage.value = when (outcome) {
                    is TaskActionOutcome.Synced -> outcome.message
                    is TaskActionOutcome.QueuedOffline -> outcome.message
                }
            }.onFailure { err ->
                _feedbackMessage.value = toUserFacingErrorMessage(err, "No se pudo adjuntar la fotografía.")
            }
            _isSaving.value = false
        }
    }

    suspend fun loadEvidenceThumbnail(
        storagePath: String,
        localPendingPath: String?,
        sha256: String,
    ): File? = repository.loadTaskEvidenceThumbnail(storagePath, localPendingPath, sha256)

    // --- COMUNICADOS ---

    fun createAnnouncement(
        title: String,
        message: String,
        priority: AnnouncementPriority,
        audienceType: AnnouncementAudience,
        requiresReadConfirmation: Boolean,
        targetUids: List<String>,
        onSuccess: () -> Unit = {},
    ) {
        val actor = currentAccountProvider() ?: return
        viewModelScope.launch {
            _isSaving.value = true
            repository.createAnnouncement(
                actor = actor,
                title = title,
                message = message,
                priority = priority,
                audienceType = audienceType,
                requiresReadConfirmation = requiresReadConfirmation,
                targetUids = targetUids,
            ).onSuccess {
                _feedbackMessage.value = "Comunicado publicado."
                onSuccess()
            }.onFailure { err ->
                _feedbackMessage.value = toUserFacingErrorMessage(err, "No se pudo publicar el comunicado.")
            }
            _isSaving.value = false
        }
    }

    fun updateAnnouncement(
        announcement: AnnouncementItem,
        title: String,
        message: String,
        priority: AnnouncementPriority,
        requiresReadConfirmation: Boolean,
        onSuccess: () -> Unit = {},
    ) {
        val actor = currentAccountProvider() ?: return
        viewModelScope.launch {
            _isSaving.value = true
            repository.updateAnnouncement(
                actor = actor,
                announcement = announcement,
                title = title,
                message = message,
                priority = priority,
                requiresReadConfirmation = requiresReadConfirmation,
            ).onSuccess {
                _feedbackMessage.value = "Comunicado actualizado."
                onSuccess()
            }.onFailure { err ->
                _feedbackMessage.value = toUserFacingErrorMessage(err, "No se pudo actualizar el comunicado.")
            }
            _isSaving.value = false
        }
    }

    fun createAnnouncementRevision(
        parentAnnouncement: AnnouncementItem,
        title: String,
        message: String,
        priority: AnnouncementPriority,
        audienceType: AnnouncementAudience,
        requiresReadConfirmation: Boolean,
        targetUids: List<String>,
        onSuccess: () -> Unit = {},
    ) {
        val actor = currentAccountProvider() ?: return
        viewModelScope.launch {
            _isSaving.value = true
            repository.createAnnouncementRevision(
                actor = actor,
                parentAnnouncementId = parentAnnouncement.id,
                title = title,
                message = message,
                priority = priority,
                audienceType = audienceType,
                requiresReadConfirmation = requiresReadConfirmation,
                targetUids = targetUids,
            ).onSuccess {
                _feedbackMessage.value = "Corrección del comunicado publicada."
                onSuccess()
            }.onFailure { err ->
                _feedbackMessage.value = toUserFacingErrorMessage(err, "No se pudo publicar la corrección del comunicado.")
            }
            _isSaving.value = false
        }
    }

    fun deleteAnnouncement(
        announcement: AnnouncementItem,
        reason: String,
        onSuccess: () -> Unit = {},
    ) {
        val actor = currentAccountProvider() ?: return
        viewModelScope.launch {
            _isSaving.value = true
            repository.deleteAnnouncement(actor, announcement.id, reason)
                .onSuccess {
                    _feedbackMessage.value = "Comunicado eliminado."
                    onSuccess()
                }
                .onFailure { err ->
                    _feedbackMessage.value = toUserFacingErrorMessage(err, "No se pudo eliminar el comunicado.")
                }
            _isSaving.value = false
        }
    }

    fun markAnnouncementRead(
        announcement: AnnouncementItem,
        confirm: Boolean,
    ) {
        val actor = currentAccountProvider() ?: return
        viewModelScope.launch {
            repository.markAnnouncementRead(actor, announcement, confirm)
                .onSuccess { outcome ->
                    if (confirm) {
                        _feedbackMessage.value = when (outcome) {
                            is TaskActionOutcome.Synced -> outcome.message
                            is TaskActionOutcome.QueuedOffline -> outcome.message
                        }
                    }
                }
                .onFailure { err ->
                    _feedbackMessage.value = toUserFacingErrorMessage(err, "No se pudo registrar la lectura.")
                }
        }
    }
}
