package com.example.data.remote

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

data class DriveUploadResult(
    val fileId: String,
    val driveFileId: String,
    val storagePath: String,
    val folderPath: String,
    val sha256: String,
    val byteSize: Long,
    val deduplicated: Boolean,
)

data class DriveQuotaSnapshot(
    val configured: Boolean = false,
    val limitBytes: Long = 0L,
    val usageBytes: Long = 0L,
    val usageInDriveBytes: Long = 0L,
    val availableBytes: Long = 0L,
    val error: String? = null,
)

data class BackupExportResult(
    val manifestId: String,
    val driveFileId: String,
    val folderPath: String,
    val fileName: String,
    val sha256: String,
    val byteSize: Long,
    val backupScope: String = "OPERATIONAL",
    val verifiedRestoreReady: Boolean = false,
    val tableCounts: Map<String, Int> = emptyMap(),
    val warnings: List<String> = emptyList(),
)

data class FolderCleanupItem(
    val id: String = "",
    val name: String = "",
    val reason: String = "",
    val path: String = "",
)

fun formatFriendlyDriveFolderName(rawPathOrName: String): String {
    val leaf = rawPathOrName.trim().substringAfterLast('/').trim()
    if (leaf.isBlank()) return "Carpeta"
    return leaf
        .replace(Regex("_(inv|tsk|rec)_[0-9a-zA-Z_-]+$"), "")
        .replace(Regex("_[0-9a-fA-F]{12,}$"), "")
        .trim()
        .ifBlank { leaf }
}

data class DeleteReceptionResult(
    val invoiceId: String,
    val folio: String,
    val driveRowsDeleted: Int,
    val driveFilesDeleted: Int,
    val driveErrors: List<String>,
    val storagePathsDeleted: List<String>,
    val idempotentReplay: Boolean = false,
    val pendingDriveDeletions: Int = 0,
    val pendingQueueCount: Int = 0,
    val queuedOffline: Boolean = false,
    val operationId: String? = null,
    val expectedDocumentsCount: Int = 0,
    val linkedDriveFilesFound: Int = 0,
    val unlinkedDocuments: List<String> = emptyList(),
    val physicalDeletionComplete: Boolean = true,
    val foldersDeleted: Int = 0,
    val pendingFolderDeletions: Int = 0,
    val foldersSkipped: Int = 0,
    val foldersPendingReview: Int = 0,
    val pendingFolderQueueCount: Int = 0,
    val folderErrors: List<String> = emptyList(),
    val deletedFolderPaths: List<String> = emptyList(),
    val manualReviewFolderPaths: List<String> = emptyList(),
    val deletedFolderItems: List<FolderCleanupItem> = emptyList(),
    val manualReviewFolderItems: List<FolderCleanupItem> = emptyList(),
)

data class OrphanRecoveryResult(
    val dryRun: Boolean = true,
    val confirmDelete: Boolean = false,
    val driveConfigured: Boolean = true,
    val scannedDriveFiles: Int = 0,
    val dbOrphansFound: Int = 0,
    val driveOrphansFound: Int = 0,
    val orphansFound: Int = 0,
    val protectedCount: Int = 0,
    val manualReviewCount: Int = 0,
    val manualReviewNames: List<String> = emptyList(),
    val queuedForDeletion: Int = 0,
    val driveFilesDeleted: Int = 0,
    val pendingDriveDeletions: Int = 0,
    val pendingQueueCount: Int = 0,
    val driveErrors: List<String> = emptyList(),
    val orphanNames: List<String> = emptyList(),
)

data class EmptyFolderCleanupResult(
    val dryRun: Boolean = true,
    val confirmDelete: Boolean = false,
    val driveConfigured: Boolean = true,
    val scannedFolders: Int = 0,
    val emptyFoldersFound: Int = 0,
    val occupiedOrTrashedCount: Int = 0,
    val protectedCount: Int = 0,
    val manualReviewCount: Int = 0,
    val manualReviewPaths: List<String> = emptyList(),
    val emptyFolderPaths: List<String> = emptyList(),
    val foldersDeleted: Int = 0,
    val pendingFolderDeletions: Int = 0,
    val foldersSkipped: Int = 0,
    val pendingFolderCount: Int = 0,
    val folderErrors: List<String> = emptyList(),
    val deletedFolderPaths: List<String> = emptyList(),
    val emptyFolderItems: List<FolderCleanupItem> = emptyList(),
    val manualReviewItems: List<FolderCleanupItem> = emptyList(),
    val deletedFolderItems: List<FolderCleanupItem> = emptyList(),
    val recoveredOwnershipCount: Int = 0,
)

data class ServerDriveDeletionItem(
    val id: String,
    val driveFileId: String,
    val sourceInvoiceId: String?,
    val sourceFolio: String,
    val status: String,
    val retryCount: Int,
    val lastError: String?,
    val nextRetryAt: String?,
)

data class RetryDriveDeletionsResult(
    val processed: Int,
    val driveFilesDeleted: Int,
    val pendingCount: Int,
    val driveErrors: List<String>,
    val items: List<ServerDriveDeletionItem>,
    val foldersDeleted: Int = 0,
    val pendingFolderDeletions: Int = 0,
    val foldersSkipped: Int = 0,
    val foldersPendingReview: Int = 0,
    val pendingFolderCount: Int = 0,
    val folderErrors: List<String> = emptyList(),
    val deletedFolderPaths: List<String> = emptyList(),
    val manualReviewFolderPaths: List<String> = emptyList(),
    val deletedFolderItems: List<FolderCleanupItem> = emptyList(),
    val manualReviewFolderItems: List<FolderCleanupItem> = emptyList(),
)

data class TaskDeleteResult(
    val taskId: String,
    val title: String = "",
    val driveRowsDeleted: Int = 0,
    val driveFilesDeleted: Int = 0,
    val pendingQueueCount: Int = 0,
    val foldersDeleted: Int = 0,
    val pendingFolderQueueCount: Int = 0,
    val foldersPendingReview: Int = 0,
    val alreadyDeleted: Boolean = false,
)

data class UserDeleteResult(
    val targetUserId: String,
    val mode: String = "SOFT_DELETED_TOMBSTONE",
    val authDeleted: Boolean = true,
    val sessionsRevoked: Boolean = true,
)

class GoogleDriveEdgeClient(
    private val httpClient: SupabaseHttpClient,
) {

    suspend fun uploadPrivateFile(
        bytes: ByteArray,
        fileName: String,
        mimeType: String,
        category: String,
        supplierName: String = "",
        invoiceLabel: String = "",
        receptionLabel: String = "",
        invoiceId: String = "",
        taskId: String = "",
        taskAssignmentId: String = "",
        taskLabel: String = "",
    ): Result<DriveUploadResult> = runCatching {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("fileName", fileName)
            .addFormDataPart("mimeType", mimeType)
            .addFormDataPart("category", category)
            .addFormDataPart("supplierName", supplierName)
            .addFormDataPart("invoiceLabel", invoiceLabel)
            .addFormDataPart("receptionLabel", receptionLabel)
            .addFormDataPart("invoiceId", invoiceId)
            .apply {
                if (taskId.isNotBlank()) addFormDataPart("taskId", taskId)
                if (taskAssignmentId.isNotBlank()) addFormDataPart("taskAssignmentId", taskAssignmentId)
                if (taskLabel.isNotBlank()) addFormDataPart("taskLabel", taskLabel)
            }
            .addFormDataPart("file", fileName, bytes.toRequestBody(mimeType.toMediaType()))
            .build()

        val raw = httpClient.callEdgeFunctionRaw(
            functionName = "drive-proxy",
            queryParams = mapOf("action" to "upload"),
            method = "POST",
            body = body,
        ).decodeToString()

        val json = JSONObject(raw)
        DriveUploadResult(
            fileId = json.getString("fileId"),
            driveFileId = json.getString("driveFileId"),
            storagePath = json.getString("storagePath"),
            folderPath = json.optString("folderPath", "MATHERRAM"),
            sha256 = json.optString("sha256", ""),
            byteSize = json.optLong("byteSize", bytes.size.toLong()),
            deduplicated = json.optBoolean("deduplicated", false),
        )
    }

    suspend fun downloadPrivateFile(storagePathOrId: String): Result<ByteArray> = runCatching {
        val query = if (storagePathOrId.startsWith("drv_") && !storagePathOrId.contains("/")) {
            mapOf("action" to "download", "fileId" to storagePathOrId)
        } else {
            mapOf("action" to "download", "storagePath" to storagePathOrId)
        }
        httpClient.callEdgeFunctionRaw(
            functionName = "drive-proxy",
            queryParams = query,
            method = "GET",
        )
    }

    suspend fun fetchAdminSystemMetrics(): Result<JSONObject> = runCatching {
        val payload = JSONObject().put("action", "system_metrics").toString()
        val raw = httpClient.callEdgeFunctionRaw(
            functionName = "admin-users",
            method = "POST",
            body = payload.toRequestBody(JSON_MEDIA),
        ).decodeToString()
        JSONObject(raw)
    }

    suspend fun adminCreateEmployee(
        username: String,
        displayName: String,
        role: String,
        temporaryPassword: String,
    ): Result<JSONObject> = runCatching {
        val payload = JSONObject().apply {
            put("action", "create_employee")
            put("username", username)
            put("displayName", displayName)
            put("role", role)
            put("temporaryPassword", temporaryPassword)
        }.toString()
        val raw = httpClient.callEdgeFunctionRaw(
            functionName = "admin-users",
            method = "POST",
            body = payload.toRequestBody(JSON_MEDIA),
        ).decodeToString()
        JSONObject(raw)
    }

    suspend fun adminResetEmployeePassword(
        targetUserId: String,
        newTemporaryPassword: String,
    ): Result<Unit> = runCatching {
        val payload = JSONObject().apply {
            put("action", "reset_password")
            put("targetUserId", targetUserId)
            put("newTemporaryPassword", newTemporaryPassword)
        }.toString()
        httpClient.callEdgeFunctionRaw(
            functionName = "admin-users",
            method = "POST",
            body = payload.toRequestBody(JSON_MEDIA),
        )
        Unit
    }

    suspend fun adminUpdateEmployee(
        targetUserId: String,
        displayName: String,
        role: String,
        active: Boolean,
        statusReason: String?,
    ): Result<JSONObject> = runCatching {
        val payload = JSONObject().apply {
            put("action", "update_employee")
            put("targetUserId", targetUserId)
            put("displayName", displayName)
            put("role", role)
            put("active", active)
            if (!statusReason.isNullOrBlank()) put("statusReason", statusReason)
        }.toString()
        val raw = httpClient.callEdgeFunctionRaw(
            functionName = "admin-users",
            method = "POST",
            body = payload.toRequestBody(JSON_MEDIA),
        ).decodeToString()
        JSONObject(raw)
    }

    suspend fun adminDeleteEmployee(
        targetUserId: String,
        reason: String,
    ): Result<UserDeleteResult> = runCatching {
        val payload = JSONObject().apply {
            put("action", "delete_user")
            put("targetUserId", targetUserId)
            put("reason", reason)
        }.toString()
        val raw = httpClient.callEdgeFunctionRaw(
            functionName = "admin-users",
            method = "POST",
            body = payload.toRequestBody(JSON_MEDIA),
        ).decodeToString()
        val json = JSONObject(raw)
        UserDeleteResult(
            targetUserId = json.optString("targetUserId", targetUserId),
            mode = json.optString("deletionMode").ifBlank { json.optString("mode", "TOMBSTONE") },
            authDeleted = json.optBoolean("authDeleted", true),
            sessionsRevoked = json.optBoolean("sessionsRevoked", true),
        )
    }

    suspend fun triggerBackupToDrive(
        scope: String = "OPERATIONAL",
        verifyRoundtrip: Boolean = true,
    ): Result<BackupExportResult> = runCatching {
        val cleanScope = if (scope.equals("FULL", ignoreCase = true)) "FULL" else "OPERATIONAL"
        val payload = JSONObject().apply {
            put("scope", cleanScope)
            put("backupScope", cleanScope)
            put("verify", verifyRoundtrip)
        }.toString()
        val raw = httpClient.callEdgeFunctionRaw(
            functionName = "backup-export",
            method = "POST",
            body = payload.toRequestBody(JSON_MEDIA),
        ).decodeToString()
        val json = JSONObject(raw)
        val countsObj = json.optJSONObject("tableCounts") ?: json.optJSONObject("rowCounts")
        val countsMap = buildMap<String, Int> {
            countsObj?.keys()?.forEach { key ->
                put(key, countsObj.optInt(key, 0))
            }
        }
        val warningsArr = json.optJSONArray("warnings")
        val warningsList = if (warningsArr != null) {
            List(warningsArr.length()) { idx -> warningsArr.optString(idx, "") }.filter { it.isNotBlank() }
        } else emptyList()
        BackupExportResult(
            manifestId = json.getString("manifestId"),
            driveFileId = json.getString("driveFileId"),
            folderPath = json.optString("folderPath", "MATHERRAM/Respaldos"),
            fileName = json.getString("fileName"),
            sha256 = json.optString("sha256", ""),
            byteSize = json.optLong("compressedBytes", json.optLong("byteSize", 0L)),
            backupScope = json.optString("backupScope", cleanScope),
            verifiedRestoreReady = json.optBoolean("verifiedRestoreReady", json.optBoolean("verified", false)),
            tableCounts = countsMap,
            warnings = warningsList,
        )
    }

    suspend fun deleteUnstartedInvoice(
        invoiceId: String,
        reason: String,
        operationId: String? = null,
    ): Result<DeleteReceptionResult> = runCatching {
        val payload = JSONObject().apply {
            put("invoiceId", invoiceId)
            put("reason", reason)
            if (!operationId.isNullOrBlank()) put("operationId", operationId)
        }.toString()
        val raw = try {
            httpClient.callEdgeFunctionRaw(
                functionName = "drive-proxy",
                queryParams = mapOf("action" to "delete_unstarted_invoice"),
                method = "POST",
                body = payload.toRequestBody(JSON_MEDIA),
            ).decodeToString()
        } catch (err: SupabaseException) {
            throw mapDriveProxyError(
                err,
                "Despliega la Edge Function actualizada 'drive-proxy' en Supabase para eliminar facturas y sus archivos de Google Drive.",
            )
        }
        parseDeleteResult(raw, invoiceId, operationId)
    }

    suspend fun deleteReceptionAndDriveFiles(
        invoiceId: String,
        reason: String,
        operationId: String? = null,
    ): Result<DeleteReceptionResult> = runCatching {
        val payload = JSONObject().apply {
            put("invoiceId", invoiceId)
            put("reason", reason)
            if (!operationId.isNullOrBlank()) put("operationId", operationId)
        }.toString()
        val raw = try {
            httpClient.callEdgeFunctionRaw(
                functionName = "drive-proxy",
                queryParams = mapOf("action" to "delete_reception"),
                method = "POST",
                body = payload.toRequestBody(JSON_MEDIA),
            ).decodeToString()
        } catch (err: SupabaseException) {
            throw mapDriveProxyError(
                err,
                "Despliega la Edge Function actualizada 'drive-proxy' en Supabase para eliminar la recepción junto con sus archivos de Google Drive.",
            )
        }
        parseDeleteResult(raw, invoiceId, operationId)
    }

    suspend fun deleteTask(
        taskId: String,
        reason: String,
        operationId: String? = null,
    ): Result<TaskDeleteResult> = runCatching {
        val payload = JSONObject().apply {
            put("taskId", taskId)
            put("reason", reason)
            if (!operationId.isNullOrBlank()) put("operationId", operationId)
        }.toString()
        val raw = try {
            httpClient.callEdgeFunctionRaw(
                functionName = "drive-proxy",
                queryParams = mapOf("action" to "delete_task"),
                method = "POST",
                body = payload.toRequestBody(JSON_MEDIA),
            ).decodeToString()
        } catch (err: SupabaseException) {
            throw mapDriveProxyError(
                err,
                "Despliega la Edge Function actualizada 'drive-proxy' y la migración '202612220004_security_deletions_and_sync_hardening.sql' en Supabase para eliminar tareas.",
            )
        }
        val json = JSONObject(raw)
        TaskDeleteResult(
            taskId = json.optString("taskId", taskId),
            title = json.optString("title", ""),
            driveRowsDeleted = json.optInt("driveRowsDeleted", 0),
            driveFilesDeleted = json.optInt("driveFilesDeleted", 0),
            pendingQueueCount = json.optInt("pendingQueueCount", 0),
            foldersDeleted = json.optInt("foldersDeleted", 0),
            pendingFolderQueueCount = json.optInt("pendingFolderQueueCount", 0),
            foldersPendingReview = json.optInt("foldersPendingReview", 0),
            alreadyDeleted = json.optBoolean("alreadyDeleted", false),
        )
    }

    private fun mapDriveProxyError(
        err: SupabaseException,
        unsupportedActionMsg: String,
    ): SupabaseException {
        if (err.isSchemaMissing || (err.httpStatus == 400 && err.message.contains("evidence_storage_path", ignoreCase = true))) {
            return SupabaseException(
                httpStatus = 400,
                message = "El servicio de almacenamiento requiere una actualización del servidor para completar esta operación.",
                isSchemaMissing = true,
                category = SupabaseErrorCategory.SCHEMA_MISSING,
                errorCode = "BACKEND_CAPABILITY_MISSING",
            )
        }
        if (err.httpStatus == 400 && err.message.contains("Acción no soportada", ignoreCase = true)) {
            return SupabaseException(
                httpStatus = 400,
                message = unsupportedActionMsg,
                category = SupabaseErrorCategory.VALIDATION_ERROR,
            )
        }
        return err
    }

    private fun parseDeleteResult(
        raw: String,
        invoiceId: String,
        operationId: String?,
    ): DeleteReceptionResult {
        val json = JSONObject(raw)
        val errArr = json.optJSONArray("driveErrors")
        val errors = if (errArr != null) {
            List(errArr.length()) { idx -> errArr.optString(idx, "") }.filter { it.isNotBlank() }
        } else emptyList()
        val pathsArr = json.optJSONArray("storagePathsDeleted")
        val paths = if (pathsArr != null) {
            List(pathsArr.length()) { idx -> pathsArr.optString(idx, "") }.filter { it.isNotBlank() }
        } else emptyList()
        val unlinkedArr = json.optJSONArray("unlinkedDocuments") ?: json.optJSONArray("linkingWarnings")
        val unlinked = if (unlinkedArr != null) {
            List(unlinkedArr.length()) { idx -> unlinkedArr.optString(idx, "") }.filter { it.isNotBlank() }
        } else emptyList()
        val folderErrArr = json.optJSONArray("folderErrors")
        val folderErrors = if (folderErrArr != null) {
            List(folderErrArr.length()) { idx -> folderErrArr.optString(idx, "") }.filter { it.isNotBlank() }
        } else emptyList()
        val deletedFoldersArr = json.optJSONArray("deletedFolderPaths")
        val deletedFolderPaths = if (deletedFoldersArr != null) {
            List(deletedFoldersArr.length()) { idx -> deletedFoldersArr.optString(idx, "") }.filter { it.isNotBlank() }
        } else emptyList()
        val manualFoldersArr = json.optJSONArray("manualReviewFolderPaths")
        val manualReviewFolderPaths = if (manualFoldersArr != null) {
            List(manualFoldersArr.length()) { idx -> manualFoldersArr.optString(idx, "") }.filter { it.isNotBlank() }
        } else emptyList()
        val deletedFolderItems = parseFolderCleanupItems(
            arr = json.optJSONArray("deletedFolderItems"),
            fallbackPaths = deletedFolderPaths,
        )
        val manualReviewFolderItems = parseFolderCleanupItems(
            arr = json.optJSONArray("manualReviewFolderItems") ?: json.optJSONArray("manualReviewItems"),
            fallbackPaths = manualReviewFolderPaths,
            defaultReason = "Requiere revisión del administrador.",
        )
        val pendingCount = json.optInt("pendingQueueCount", 0)
        val defaultComplete = unlinked.isEmpty() && pendingCount == 0 && errors.isEmpty()
        return DeleteReceptionResult(
            invoiceId = json.optString("invoiceId", invoiceId),
            folio = json.optString("folio", ""),
            driveRowsDeleted = json.optInt("driveRowsDeleted", 0),
            driveFilesDeleted = json.optInt("driveFilesDeleted", 0),
            driveErrors = errors,
            storagePathsDeleted = paths,
            idempotentReplay = json.optBoolean("idempotentReplay", false),
            pendingDriveDeletions = json.optInt("pendingDriveDeletions", 0),
            pendingQueueCount = pendingCount,
            queuedOffline = false,
            operationId = operationId,
            expectedDocumentsCount = json.optInt("expectedDocumentsCount", 0),
            linkedDriveFilesFound = json.optInt("linkedDriveFilesFound", 0),
            unlinkedDocuments = unlinked,
            physicalDeletionComplete = json.optBoolean("physicalDeletionComplete", defaultComplete) && unlinked.isEmpty(),
            foldersDeleted = json.optInt("foldersDeleted", 0),
            pendingFolderDeletions = json.optInt("pendingFolderDeletions", 0),
            foldersSkipped = json.optInt("foldersSkipped", 0),
            foldersPendingReview = json.optInt("foldersPendingReview", 0),
            pendingFolderQueueCount = json.optInt("pendingFolderQueueCount", 0),
            folderErrors = folderErrors,
            deletedFolderPaths = deletedFolderPaths,
            manualReviewFolderPaths = manualReviewFolderPaths,
            deletedFolderItems = deletedFolderItems,
            manualReviewFolderItems = manualReviewFolderItems,
        )
    }

    suspend fun recoverOrphanDriveFiles(
        dryRun: Boolean = true,
        confirmDelete: Boolean = false,
        reason: String = "Recuperación segura de archivos huérfanos en Google Drive",
        minAgeMinutes: Int = 15,
    ): Result<OrphanRecoveryResult> = runCatching {
        require(dryRun || confirmDelete) {
            "La vista previa es el modo predeterminado. Se requiere confirmación explícita para eliminar huérfanos."
        }
        val payload = JSONObject().apply {
            put("dryRun", dryRun)
            put("confirmDelete", !dryRun && confirmDelete)
            put("reason", reason)
            put("minAgeMinutes", minAgeMinutes.coerceAtLeast(5))
        }.toString()
        val raw = try {
            httpClient.callEdgeFunctionRaw(
                functionName = "drive-proxy",
                queryParams = mapOf("action" to "recover_orphans"),
                method = "POST",
                body = payload.toRequestBody(JSON_MEDIA),
            ).decodeToString()
        } catch (err: SupabaseException) {
            throw mapDriveProxyError(
                err,
                "Despliega la Edge Function actualizada 'drive-proxy' en Supabase para ejecutar recuperación de huérfanos.",
            )
        }
        val json = JSONObject(raw)
        val errArr = json.optJSONArray("driveErrors")
        val errors = if (errArr != null) {
            List(errArr.length()) { idx -> errArr.optString(idx, "") }.filter { it.isNotBlank() }
        } else emptyList()
        val namesArr = json.optJSONArray("orphanNames")
        val names = if (namesArr != null) {
            List(namesArr.length()) { idx -> namesArr.optString(idx, "") }.filter { it.isNotBlank() }
        } else emptyList()
        val manualNamesArr = json.optJSONArray("manualReviewNames")
        val manualNames = if (manualNamesArr != null) {
            List(manualNamesArr.length()) { idx -> manualNamesArr.optString(idx, "") }.filter { it.isNotBlank() }
        } else emptyList()
        OrphanRecoveryResult(
            dryRun = json.optBoolean("dryRun", dryRun),
            confirmDelete = json.optBoolean("confirmDelete", !dryRun && confirmDelete),
            driveConfigured = json.optBoolean("driveConfigured", true),
            scannedDriveFiles = json.optInt("scannedDriveFiles", 0),
            dbOrphansFound = json.optInt("dbOrphansFound", 0),
            driveOrphansFound = json.optInt("driveOrphansFound", 0),
            orphansFound = json.optInt("orphansFound", 0),
            protectedCount = json.optInt("protectedCount", 0),
            manualReviewCount = json.optInt("manualReviewCount", 0),
            manualReviewNames = manualNames,
            queuedForDeletion = json.optInt("queuedForDeletion", 0),
            driveFilesDeleted = json.optInt("driveFilesDeleted", 0),
            pendingDriveDeletions = json.optInt("pendingDriveDeletions", 0),
            pendingQueueCount = json.optInt("pendingQueueCount", 0),
            driveErrors = errors,
            orphanNames = names,
        )
    }

    suspend fun recoverEmptyDriveFolders(
        dryRun: Boolean = true,
        confirmDelete: Boolean = false,
        reason: String = "Limpieza administrativa de carpetas vacías antiguas de MATHERRAM",
        minAgeMinutes: Int = 15,
    ): Result<EmptyFolderCleanupResult> = runCatching {
        require(dryRun || confirmDelete) {
            "La vista previa es el modo predeterminado. Se requiere confirmación explícita para eliminar carpetas vacías."
        }
        val payload = JSONObject().apply {
            put("dryRun", dryRun)
            put("confirmDelete", !dryRun && confirmDelete)
            put("reason", reason)
            put("minAgeMinutes", minAgeMinutes.coerceAtLeast(5))
        }.toString()
        val raw = try {
            httpClient.callEdgeFunctionRaw(
                functionName = "drive-proxy",
                queryParams = mapOf("action" to "recover_empty_folders"),
                method = "POST",
                body = payload.toRequestBody(JSON_MEDIA),
            ).decodeToString()
        } catch (err: SupabaseException) {
            throw mapDriveProxyError(
                err,
                "Despliega la Edge Function actualizada 'drive-proxy' y la migración '202612210001_empty_drive_folder_cleanup.sql' en Supabase para limpiar carpetas vacías.",
            )
        }
        val json = JSONObject(raw)
        fun parseStringArray(key: String): List<String> {
            val arr = json.optJSONArray(key) ?: return emptyList()
            return List(arr.length()) { idx -> arr.optString(idx, "") }.filter { it.isNotBlank() }
        }
        val emptyPaths = parseStringArray("emptyFolderPaths")
        val manualPaths = parseStringArray("manualReviewPaths")
        val deletedPaths = parseStringArray("deletedFolderPaths")
        EmptyFolderCleanupResult(
            dryRun = json.optBoolean("dryRun", dryRun),
            confirmDelete = json.optBoolean("confirmDelete", !dryRun && confirmDelete),
            driveConfigured = json.optBoolean("driveConfigured", true),
            scannedFolders = json.optInt("scannedFolders", 0),
            emptyFoldersFound = json.optInt("emptyFoldersFound", 0),
            occupiedOrTrashedCount = json.optInt("occupiedOrTrashedCount", 0),
            protectedCount = json.optInt("protectedCount", 0),
            manualReviewCount = json.optInt("manualReviewCount", 0),
            manualReviewPaths = manualPaths,
            emptyFolderPaths = emptyPaths,
            foldersDeleted = json.optInt("foldersDeleted", 0),
            pendingFolderDeletions = json.optInt("pendingFolderDeletions", 0),
            foldersSkipped = json.optInt("foldersSkipped", 0),
            pendingFolderCount = json.optInt("pendingFolderCount", 0),
            folderErrors = parseStringArray("folderErrors"),
            deletedFolderPaths = deletedPaths,
            emptyFolderItems = parseFolderCleanupItems(json.optJSONArray("emptyFolderItems"), emptyPaths),
            manualReviewItems = parseFolderCleanupItems(
                json.optJSONArray("manualReviewItems"),
                manualPaths,
                defaultReason = "No se pudo comprobar que esta carpeta pertenece a MATHERRAM.",
            ),
            deletedFolderItems = parseFolderCleanupItems(json.optJSONArray("deletedFolderItems"), deletedPaths),
            recoveredOwnershipCount = json.optInt("recoveredOwnershipCount", 0),
        )
    }

    suspend fun deleteDriveFiles(driveFileIds: List<String>): Result<Int> = runCatching {
        if (driveFileIds.isEmpty()) return@runCatching 0
        val payload = JSONObject().apply {
            put("driveFileIds", JSONArray(driveFileIds))
        }.toString()
        val raw = try {
            httpClient.callEdgeFunctionRaw(
                functionName = "drive-proxy",
                queryParams = mapOf("action" to "delete_files"),
                method = "POST",
                body = payload.toRequestBody(JSON_MEDIA),
            ).decodeToString()
        } catch (err: SupabaseException) {
            throw mapDriveProxyError(
                err,
                "Despliega la Edge Function actualizada 'drive-proxy' en Supabase para eliminar archivos en Google Drive.",
            )
        }
        JSONObject(raw).optInt("driveFilesDeleted", 0)
    }

    suspend fun retryDriveDeletions(
        force: Boolean = false,
        driveFileIds: List<String> = emptyList(),
    ): Result<RetryDriveDeletionsResult> = runCatching {
        val payload = JSONObject().apply {
            put("force", force)
            if (driveFileIds.isNotEmpty()) put("driveFileIds", JSONArray(driveFileIds))
        }.toString()
        val raw = try {
            httpClient.callEdgeFunctionRaw(
                functionName = "drive-proxy",
                queryParams = mapOf("action" to "retry_deletions"),
                method = "POST",
                body = payload.toRequestBody(JSON_MEDIA),
            ).decodeToString()
        } catch (err: SupabaseException) {
            throw mapDriveProxyError(
                err,
                "Despliega la Edge Function actualizada 'drive-proxy' en Supabase para reintentar eliminaciones en Google Drive.",
            )
        }
        val json = JSONObject(raw)
        val errArr = json.optJSONArray("driveErrors")
        val errors = if (errArr != null) {
            List(errArr.length()) { idx -> errArr.optString(idx, "") }.filter { it.isNotBlank() }
        } else emptyList()
        val folderErrArr = json.optJSONArray("folderErrors")
        val folderErrors = if (folderErrArr != null) {
            List(folderErrArr.length()) { idx -> folderErrArr.optString(idx, "") }.filter { it.isNotBlank() }
        } else emptyList()
        val deletedFoldersArr = json.optJSONArray("deletedFolderPaths")
        val deletedFolderPaths = if (deletedFoldersArr != null) {
            List(deletedFoldersArr.length()) { idx -> deletedFoldersArr.optString(idx, "") }.filter { it.isNotBlank() }
        } else emptyList()
        val manualFoldersArr = json.optJSONArray("manualReviewFolderPaths")
        val manualReviewFolderPaths = if (manualFoldersArr != null) {
            List(manualFoldersArr.length()) { idx -> manualFoldersArr.optString(idx, "") }.filter { it.isNotBlank() }
        } else emptyList()
        val deletedFolderItems = parseFolderCleanupItems(
            json.optJSONArray("deletedFolderItems"),
            deletedFolderPaths,
        )
        val manualReviewFolderItems = parseFolderCleanupItems(
            json.optJSONArray("manualReviewFolderItems") ?: json.optJSONArray("manualReviewItems"),
            manualReviewFolderPaths,
            defaultReason = "Requiere revisión del administrador.",
        )
        RetryDriveDeletionsResult(
            processed = json.optInt("processed", 0),
            driveFilesDeleted = json.optInt("driveFilesDeleted", 0),
            pendingCount = json.optInt("pendingCount", 0),
            driveErrors = errors,
            items = parseServerQueueItems(json.optJSONArray("items")),
            foldersDeleted = json.optInt("foldersDeleted", 0),
            pendingFolderDeletions = json.optInt("pendingFolderDeletions", 0),
            foldersSkipped = json.optInt("foldersSkipped", 0),
            foldersPendingReview = json.optInt("foldersPendingReview", 0),
            pendingFolderCount = json.optInt("pendingFolderCount", 0),
            folderErrors = folderErrors,
            deletedFolderPaths = deletedFolderPaths,
            manualReviewFolderPaths = manualReviewFolderPaths,
            deletedFolderItems = deletedFolderItems,
            manualReviewFolderItems = manualReviewFolderItems,
        )
    }

    suspend fun fetchDriveDeletionQueueStatus(): Result<List<ServerDriveDeletionItem>> = runCatching {
        val raw = httpClient.callEdgeFunctionRaw(
            functionName = "drive-proxy",
            queryParams = mapOf("action" to "deletion_queue_status"),
            method = "GET",
        ).decodeToString()
        val json = JSONObject(raw)
        parseServerQueueItems(json.optJSONArray("items"))
    }

    private fun parseFolderCleanupItems(
        arr: JSONArray?,
        fallbackPaths: List<String>,
        defaultReason: String = "",
    ): List<FolderCleanupItem> {
        if (arr != null && arr.length() > 0) {
            return List(arr.length()) { idx ->
                val obj = arr.optJSONObject(idx)
                if (obj != null) {
                    val path = obj.optString("path", "")
                    val rawName = obj.optString("name", "")
                    val friendly = rawName.ifBlank { formatFriendlyDriveFolderName(path) }
                    FolderCleanupItem(
                        id = obj.optString("id", obj.optString("driveFolderId", "")),
                        name = friendly,
                        reason = obj.optString("reason", defaultReason),
                        path = path,
                    )
                } else {
                    val raw = arr.optString(idx, "")
                    FolderCleanupItem(
                        name = formatFriendlyDriveFolderName(raw),
                        reason = defaultReason,
                        path = raw,
                    )
                }
            }.filter { it.name.isNotBlank() || it.path.isNotBlank() }
        }
        return fallbackPaths.map { path ->
            FolderCleanupItem(
                name = formatFriendlyDriveFolderName(path),
                reason = defaultReason,
                path = path,
            )
        }
    }

    private fun parseServerQueueItems(arr: JSONArray?): List<ServerDriveDeletionItem> {
        if (arr == null) return emptyList()
        return List(arr.length()) { idx ->
            val obj = arr.getJSONObject(idx)
            ServerDriveDeletionItem(
                id = obj.optString("id", ""),
                driveFileId = obj.optString("drive_file_id", ""),
                sourceInvoiceId = obj.optString("source_invoice_id", "").takeIf { it.isNotBlank() },
                sourceFolio = obj.optString("source_folio", ""),
                status = obj.optString("status", "PENDING"),
                retryCount = obj.optInt("retry_count", 0),
                lastError = obj.optString("last_error", "").takeIf { it.isNotBlank() },
                nextRetryAt = obj.optString("next_retry_at", "").takeIf { it.isNotBlank() },
            )
        }
    }

    suspend fun pruneDatabaseStorage(retentionDays: Int = 14): Result<JSONObject> = runCatching {
        val rpcRaw = httpClient.rpc(
            functionName = "fn_prune_ephemeral_tables",
            params = JSONObject().put("p_retention_days", retentionDays),
        )
        val prunedJson = if (rpcRaw.isBlank()) JSONObject() else JSONObject(rpcRaw)
        JSONObject().put("pruned", prunedJson)
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
