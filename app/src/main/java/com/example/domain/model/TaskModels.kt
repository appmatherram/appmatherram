package com.example.domain.model

enum class TaskPriority(val labelEs: String) {
    LOW("Baja"),
    NORMAL("Normal"),
    HIGH("Alta"),
    URGENT("Urgente");

    companion object {
        fun fromRaw(raw: String?): TaskPriority =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: NORMAL
    }
}

enum class TaskStatus(val labelEs: String) {
    ACTIVE("Activa"),
    CANCELLED("Cancelada");

    companion object {
        fun fromRaw(raw: String?): TaskStatus =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: ACTIVE
    }
}

enum class TaskAssignmentStatus(val labelEs: String) {
    PENDING("Pendiente"),
    IN_PROGRESS("Iniciada"),
    SUBMITTED("Entregada"),
    CORRECTION_REQUESTED("Corrección"),
    APPROVED("Aprobada"),
    CANCELLED("Cancelada");

    val isCompletedByEmployee: Boolean
        get() = this == SUBMITTED || this == APPROVED

    val isEditableByEmployee: Boolean
        get() = this == PENDING || this == IN_PROGRESS || this == CORRECTION_REQUESTED

    companion object {
        fun fromRaw(raw: String?): TaskAssignmentStatus =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: PENDING
    }
}

enum class TaskFilterStatus(val apiValue: String, val labelEs: String) {
    ALL("ALL", "Todas"),
    PENDING("PENDING", "Pendientes"),
    IN_PROGRESS("IN_PROGRESS", "Iniciadas"),
    SUBMITTED("SUBMITTED", "Entregadas"),
    OVERDUE("OVERDUE", "Vencidas"),
    CORRECTION_REQUESTED("CORRECTION_REQUESTED", "Corrección"),
    APPROVED("APPROVED", "Aprobadas"),
    CANCELLED("CANCELLED", "Canceladas"),
}

enum class TaskDueFilter(val apiValue: String, val labelEs: String) {
    ALL("ALL", "Cualquier fecha"),
    OVERDUE("OVERDUE", "Vencidas"),
    TODAY("TODAY", "Hoy"),
    NO_DUE("NO_DUE", "Sin fecha límite"),
}

enum class LocalSyncBadge(val labelEs: String) {
    SYNCED("Sincronizado"),
    PENDING("Pendiente de sincronizar"),
    ERROR("Error al sincronizar"),
}

data class TaskEvidence(
    val id: String,
    val assignmentId: String,
    val driveRowId: String? = null,
    val driveFileId: String? = null,
    val storagePath: String,
    val sha256Hash: String = "",
    val compressedBytes: Long = 0L,
    val mimeType: String = "image/jpeg",
    val caption: String? = null,
    val uploadedByUid: String = "",
    val uploadedByName: String = "",
    val createdAtIso: String = "",
    val localPendingPath: String? = null,
)

data class TaskEvent(
    val id: String,
    val assignmentId: String? = null,
    val eventType: String,
    val actorUid: String = "",
    val actorName: String = "",
    val actorRole: String = "",
    val comment: String? = null,
    val createdAtIso: String = "",
)

data class TaskAssignment(
    val id: String,
    val taskId: String,
    val assigneeUid: String,
    val assigneeName: String,
    val status: TaskAssignmentStatus = TaskAssignmentStatus.PENDING,
    val startedAtIso: String? = null,
    val submittedAtIso: String? = null,
    val reviewedAtIso: String? = null,
    val reviewedByUid: String? = null,
    val reviewedByName: String? = null,
    val reviewComment: String? = null,
    val employeeComment: String? = null,
    val version: Int = 1,
    val updatedAtIso: String = "",
    val evidences: List<TaskEvidence> = emptyList(),
    val localSyncBadge: LocalSyncBadge = LocalSyncBadge.SYNCED,
    val localSyncError: String? = null,
)

data class TaskItem(
    val id: String,
    val organizationId: String = MATHERRAM_ORG_ID,
    val title: String,
    val description: String = "",
    val priority: TaskPriority = TaskPriority.NORMAL,
    val status: TaskStatus = TaskStatus.ACTIVE,
    val requiresPhotoEvidence: Boolean = true,
    val dueAtIso: String? = null,
    val createdByUid: String = "",
    val createdByName: String = "",
    val cancellationReason: String? = null,
    val version: Int = 1,
    val createdAtIso: String = "",
    val updatedAtIso: String = "",
    val assignments: List<TaskAssignment> = emptyList(),
    val events: List<TaskEvent> = emptyList(),
) {
    val completedCount: Int
        get() = assignments.count { it.status.isCompletedByEmployee }

    val pendingCount: Int
        get() = assignments.count { it.status.isEditableByEmployee }

    fun assignmentForUser(uid: String): TaskAssignment? =
        assignments.firstOrNull { it.assigneeUid == uid }
}

enum class AnnouncementPriority(val labelEs: String) {
    NORMAL("Normal"),
    IMPORTANT("Importante");

    companion object {
        fun fromRaw(raw: String?): AnnouncementPriority =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: NORMAL
    }
}

enum class AnnouncementAudience(val labelEs: String) {
    ALL("Todo el personal"),
    SELECTED("Empleados seleccionados");

    companion object {
        fun fromRaw(raw: String?): AnnouncementAudience =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: ALL
    }
}

data class AnnouncementReadReceipt(
    val userId: String,
    val userName: String,
    val readAtIso: String = "",
    val confirmedAtIso: String? = null,
)

data class AnnouncementItem(
    val id: String,
    val organizationId: String = MATHERRAM_ORG_ID,
    val title: String,
    val message: String,
    val priority: AnnouncementPriority = AnnouncementPriority.NORMAL,
    val audienceType: AnnouncementAudience = AnnouncementAudience.ALL,
    val requiresReadConfirmation: Boolean = false,
    val isActive: Boolean = true,
    val createdByUid: String = "",
    val createdByName: String = "",
    val createdAtIso: String = "",
    val updatedAtIso: String = "",
    val targetUids: List<String> = emptyList(),
    val readCount: Int = 0,
    val myReadAtIso: String? = null,
    val myConfirmedAtIso: String? = null,
    val reads: List<AnnouncementReadReceipt> = emptyList(),
    val localSyncBadge: LocalSyncBadge = LocalSyncBadge.SYNCED,
) {
    val isReadByCurrentUser: Boolean
        get() = !myReadAtIso.isNullOrBlank()

    val isUnreadByCurrentUser: Boolean
        get() = !isReadByCurrentUser

    val isConfirmationPending: Boolean
        get() = isReadByCurrentUser && requiresReadConfirmation && myConfirmedAtIso.isNullOrBlank()

    val isConfirmedByCurrentUser: Boolean
        get() = !requiresReadConfirmation || !myConfirmedAtIso.isNullOrBlank()

    val needsUserAction: Boolean
        get() = !isReadByCurrentUser || (requiresReadConfirmation && myConfirmedAtIso.isNullOrBlank())

    val canAdminEdit: Boolean
        get() = readCount == 0 && reads.isEmpty()
}

data class InternalInboxBadges(
    val pendingTasks: Int = 0,
    val reviewTasks: Int = 0,
    val unreadAnnouncements: Int = 0,
    val pendingConfirmAnnouncements: Int = 0,
)
