package com.example.data.sync

const val SUPABASE_FREE_DB_LIMIT_BYTES = 500L * 1024L * 1024L // 500 MB

enum class StorageAlertThreshold(val percentMin: Int, val labelEs: String) {
    NORMAL(0, "Saludable"),
    WARNING_70(70, "Preventivo (≥70%)"),
    HIGH_85(85, "Alerta alta (≥85%)"),
    CRITICAL_95(95, "Crítico (≥95%): requiere respaldo/depuración"),
}

fun evaluateStorageThreshold(usedBytes: Long, limitBytes: Long): StorageAlertThreshold {
    if (limitBytes <= 0L || usedBytes <= 0L) return StorageAlertThreshold.NORMAL
    val pct = (usedBytes.toDouble() / limitBytes.toDouble()) * 100.0
    return when {
        pct >= 95.0 -> StorageAlertThreshold.CRITICAL_95
        pct >= 85.0 -> StorageAlertThreshold.HIGH_85
        pct >= 70.0 -> StorageAlertThreshold.WARNING_70
        else -> StorageAlertThreshold.NORMAL
    }
}

enum class SyncOpType {
    RECORD_MOVEMENT,
    FINALIZE_SHORTAGE,
    UPLOAD_EVIDENCE_PHOTO,
    DELETE_UNSTARTED_INVOICE,
    DELETE_RECEPTION,
    RETRY_DRIVE_DELETIONS,
    TASK_UPLOAD_EVIDENCE,
    TASK_START,
    TASK_SUBMIT,
    ANNOUNCEMENT_READ,
    UNKNOWN,
    ;

    val isDeletionOp: Boolean
        get() = this == DELETE_UNSTARTED_INVOICE ||
            this == DELETE_RECEPTION ||
            this == RETRY_DRIVE_DELETIONS

    val isTaskOrAnnouncementOp: Boolean
        get() = this == TASK_UPLOAD_EVIDENCE ||
            this == TASK_START ||
            this == TASK_SUBMIT ||
            this == ANNOUNCEMENT_READ
}

enum class SyncOpStatus {
    PENDING,
    IN_FLIGHT,
    CONFLICT,
    FAILED,
}

data class PendingSyncOp(
    val operationId: String,
    val invoiceId: String,
    val itemId: String,
    val opType: SyncOpType,
    val payloadJson: String,
    val status: SyncOpStatus = SyncOpStatus.PENDING,
    val retryCount: Int = 0,
    val lastError: String? = null,
    val nextRetryAtMs: Long = 0L,
    val createdAtMs: Long = System.currentTimeMillis(),
    val ownerUid: String = "",
    val organizationId: String = com.example.domain.model.MATHERRAM_ORG_ID,
    val dependsOnOpId: String? = null,
    val errorCategory: String? = null,
    val failureReasonCode: String? = null,
)

data class CachedDriveFile(
    val fileKey: String,
    val driveFileId: String,
    val sha256: String,
    val localPath: String,
    val mimeType: String,
    val byteSize: Long,
    val lastAccessedMs: Long,
)

data class LocalStorageStats(
    val sqliteDbBytes: Long = 0L,
    val driveCacheBytes: Long = 0L,
    val pendingSyncOpsCount: Int = 0,
    val localProductCount: Int = 0,
    val lastCatalogSyncMs: Long = 0L,
    val catalogVersion: Long = 0L,
)

data class SystemHealthUiState(
    val isLoading: Boolean = false,
    val backendModeLabel: String = "Nube + Google Drive",
    val isSupabaseConfigured: Boolean = false,
    val isDriveConfigured: Boolean = false,
    val isServerPaused: Boolean = false,
    val dbUsedBytes: Long? = null,
    val dbLimitBytes: Long = SUPABASE_FREE_DB_LIMIT_BYTES,
    val dbThreshold: StorageAlertThreshold = StorageAlertThreshold.NORMAL,
    val driveUsedBytes: Long? = null,
    val driveLimitBytes: Long? = null,
    val driveAvailableBytes: Long? = null,
    val sqliteDbBytes: Long = 0L,
    val driveLocalCacheBytes: Long = 0L,
    val pendingSyncCount: Int = 0,
    val activeRealtimeConnections: Int = 0,
    val sessionUploadedBytes: Long = 0L,
    val sessionDownloadedBytes: Long = 0L,
    val localProductCount: Int = 0,
    val catalogVersion: Long = 0L,
    val lastCatalogSyncMs: Long = 0L,
    val lastBackupFileName: String? = null,
    val lastBackupCreatedAt: String? = null,
    val lastBackupSha256: String? = null,
    val lastCheckedAtMs: Long = 0L,
    val errorMessage: String? = null,
) {
    val dbUsagePercent: Float
        get() = if (dbUsedBytes != null && dbLimitBytes > 0L) {
            (dbUsedBytes.toFloat() / dbLimitBytes.toFloat()).coerceIn(0f, 1f)
        } else 0f

    val driveUsagePercent: Float
        get() = if (driveUsedBytes != null && driveLimitBytes != null && driveLimitBytes > 0L) {
            (driveUsedBytes.toFloat() / driveLimitBytes.toFloat()).coerceIn(0f, 1f)
        } else 0f
}
