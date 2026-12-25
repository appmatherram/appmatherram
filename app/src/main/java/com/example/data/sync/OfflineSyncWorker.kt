package com.example.data.sync

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.data.local.CatalogLocalCache
import com.example.data.local.LocalPreferencesStore
import com.example.data.media.EvidencePhotoManager
import com.example.data.remote.GoogleDriveEdgeClient
import com.example.data.remote.SupabaseConfig
import com.example.data.remote.SupabaseErrorCategory
import com.example.data.remote.SupabaseException
import com.example.data.remote.SupabaseHttpClient
import com.example.domain.model.MATHERRAM_ORG_ID
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.min

private const val TAG = "OfflineSyncWorker"
private const val UNIQUE_WORK_NAME = "matherram_offline_sync"
private const val MAX_AUTO_SYNC_RETRIES = 12

class OfflineSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        if (!SupabaseConfig.isConfigured) {
            return Result.success()
        }

        val cache = CatalogLocalCache.getInstance(applicationContext)
        val httpClient = SupabaseHttpClient.getInstance(applicationContext)
        val session = httpClient.session.value ?: return Result.retry()

        val driveClient = GoogleDriveEdgeClient(httpClient)
        val nowMs = System.currentTimeMillis()
        val pendingOps = cache.getPendingSyncOps(
            limit = 40,
            ownerUid = session.userId,
            organizationId = MATHERRAM_ORG_ID,
        )
        if (pendingOps.isEmpty()) {
            return Result.success()
        }

        var shouldRetry = false

        for (op in pendingOps) {
            if (op.opType == SyncOpType.UNKNOWN) {
                cache.markPendingSyncPermanentFailure(
                    operationId = op.operationId,
                    category = "INVALID_OPERATION",
                    reasonCode = "UNSUPPORTED_OP_TYPE",
                    error = "Operación local no reconocida; requiere revisión.",
                )
                continue
            }

            if (!op.failureReasonCode.isNullOrBlank()) {
                // Operación ya en cuarentena permanente; nunca reintentar ciegamente ni bloquear otras colas.
                continue
            }

            if (op.ownerUid.isNotBlank() && op.ownerUid != session.userId) {
                continue
            }

            if (!op.dependsOnOpId.isNullOrBlank() && cache.isSyncOpStillPending(op.dependsOnOpId)) {
                // Aísla bloqueo de cabeza de línea: pospone solo esta operación dependiente y procesa las demás.
                shouldRetry = true
                continue
            }

            if (op.retryCount >= MAX_AUTO_SYNC_RETRIES) {
                cache.markPendingSyncPermanentFailure(
                    operationId = op.operationId,
                    category = "RETRY_LIMIT",
                    reasonCode = "PERMANENT_RETRY_LIMIT",
                    error = op.lastError ?: "Se alcanzó el máximo de reintentos automáticos.",
                )
                continue
            }

            if (op.nextRetryAtMs > nowMs) {
                shouldRetry = true
                continue
            }

            try {
                if (op.opType.isDeletionOp) {
                    cache.markPendingSyncInFlight(op.operationId)
                }
                when (op.opType) {
                    SyncOpType.UPLOAD_EVIDENCE_PHOTO -> {
                        val payload = JSONObject(op.payloadJson)
                        val localPath = payload.optString("localFilePath", "")
                        val file = File(localPath)
                        if (!file.exists()) {
                            cache.markPendingSyncPermanentFailure(
                                operationId = op.operationId,
                                category = "MISSING_LOCAL_FILE",
                                reasonCode = "FILE_NOT_FOUND",
                                error = "Falta la fotografía local pendiente de subir; vuelve a capturar la evidencia.",
                            )
                            continue
                        }
                        val bytes = file.readBytes()
                        val uploadRes = driveClient.uploadPrivateFile(
                            bytes = bytes,
                            fileName = payload.optString("fileName", "${op.operationId}.jpg"),
                            mimeType = payload.optString("mimeType", "image/jpeg"),
                            category = "EVIDENCIA_FOTO",
                            invoiceId = op.invoiceId,
                            receptionLabel = payload.optString("receptionLabel", op.invoiceId),
                        ).getOrThrow()

                        val photoId = payload.optString("photoId", op.operationId)
                        val warehouseId = payload.optString("warehouseId", "M1")
                        val storedQuantity = payload.optLong("storedQuantity", 0L)
                        val movementOpId = payload.optString("movementOperationId", payload.optString("movementId", ""))

                        val updatedPendingMove = if (movementOpId.isNotBlank()) {
                            cache.attachUploadedEvidenceToPendingMovement(
                                movementOperationId = movementOpId,
                                photoId = photoId,
                                storagePath = uploadRes.storagePath,
                                driveFileRowId = uploadRes.fileId,
                                sha256 = uploadRes.sha256,
                                byteSize = uploadRes.byteSize,
                                warehouseId = warehouseId,
                                storedQuantity = storedQuantity,
                            )
                        } else false

                        if (!updatedPendingMove) {
                            val attachParams = JSONObject().apply {
                                put("p_photo_id", photoId)
                                put("p_invoice_id", op.invoiceId)
                                put("p_item_id", op.itemId)
                                put("p_movement_id", movementOpId)
                                put("p_warehouse_id", warehouseId)
                                put("p_stored_quantity", storedQuantity)
                                put("p_storage_path", uploadRes.storagePath)
                                put("p_drive_row_id", uploadRes.fileId)
                                put("p_sha256_hash", uploadRes.sha256)
                                put("p_compressed_bytes", uploadRes.byteSize)
                            }
                            try {
                                httpClient.rpc(
                                    "fn_attach_reception_evidence_photo",
                                    attachParams,
                                    suppressMissingSchemaErrorLog = true,
                                )
                            } catch (attachErr: SupabaseException) {
                                if (!attachErr.isSchemaMissing) throw attachErr
                                val legacyPhotoRow = JSONObject().apply {
                                    put("id", photoId)
                                    put("photo_id", photoId)
                                    put("invoice_id", op.invoiceId)
                                    put("item_id", op.itemId)
                                    put("movement_id", movementOpId)
                                    put("product_code", payload.optString("productCode", ""))
                                    put("warehouse_id", warehouseId)
                                    put("stored_quantity", storedQuantity)
                                    put("employee_uid", session.userId)
                                    put("employee_name", payload.optString("employeeName", "").ifBlank { session.email.substringBefore("@") })
                                    put("storage_path", uploadRes.storagePath)
                                    if (uploadRes.fileId.isNotBlank()) put("drive_file_id", uploadRes.fileId)
                                    if (uploadRes.sha256.isNotBlank()) put("sha256_hash", uploadRes.sha256)
                                    put("compressed_bytes", uploadRes.byteSize)
                                    put("status", "CONFIRMED")
                                    put("organization_id", MATHERRAM_ORG_ID)
                                }
                                httpClient.restUpsert("evidence_photos", legacyPhotoRow.toString(), onConflict = "id")
                            }
                        }
                        cache.markPendingSyncSuccess(op.operationId)
                        EvidencePhotoManager.cleanupLocalPath(localPath)
                    }

                    SyncOpType.RECORD_MOVEMENT -> {
                        val payload = JSONObject(op.payloadJson)
                        val legacyPhotos = payload.optJSONArray("_evidencePhotos")
                        payload.remove("_evidencePhotos")
                        payload.remove("_lotReservation")
                        if (!payload.has("p_evidence_photos_payload")) {
                            payload.put("p_evidence_photos_payload", legacyPhotos ?: JSONArray())
                        }
                        val existingSessionId = payload.optString("p_session_id", "").trim()
                        if (existingSessionId.isBlank() || existingSessionId.equals("null", ignoreCase = true)) {
                            val deviceSessionId = LocalPreferencesStore(applicationContext).getOrCreateDeviceSessionId()
                            payload.put("p_session_id", deviceSessionId)
                        }
                        try {
                            httpClient.rpc(
                                "fn_record_reception_movement_v2",
                                payload,
                                suppressMissingSchemaErrorLog = true,
                            )
                        } catch (rpcErr: SupabaseException) {
                            if (!rpcErr.isSchemaMissing) throw rpcErr
                            val embeddedPhotos = payload.optJSONArray("p_evidence_photos_payload")
                            val legacyPayload = JSONObject(payload.toString()).apply {
                                remove("p_session_id")
                                remove("p_evidence_photos_payload")
                            }
                            httpClient.rpc("fn_record_reception_movement", legacyPayload)
                            if (embeddedPhotos != null && embeddedPhotos.length() > 0) {
                                try {
                                    httpClient.restUpsert("evidence_photos", embeddedPhotos.toString(), onConflict = "id")
                                } catch (photoErr: SupabaseException) {
                                    if (!photoErr.isSchemaMissing) throw photoErr
                                }
                            }
                        }
                        cache.markPendingSyncSuccess(op.operationId)
                    }

                    SyncOpType.DELETE_UNSTARTED_INVOICE -> {
                        val payload = JSONObject(op.payloadJson)
                        val reason = payload.optString("reason", "Eliminación de factura")
                        val res = driveClient.deleteUnstartedInvoice(
                            invoiceId = op.invoiceId,
                            reason = reason,
                            operationId = op.operationId,
                        ).getOrThrow()
                        cache.clearInvoiceLocalArtifacts(op.invoiceId, res.storagePathsDeleted)
                        cache.markPendingSyncSuccess(op.operationId)
                        if (res.pendingDriveDeletions > 0 || res.pendingQueueCount > 0 || res.driveErrors.isNotEmpty() ||
                            res.pendingFolderDeletions > 0 || res.pendingFolderQueueCount > 0 || res.folderErrors.isNotEmpty()
                        ) {
                            val firstErr = (res.driveErrors + res.folderErrors).firstOrNull()
                            val totalPending = res.pendingQueueCount + res.pendingFolderQueueCount
                            cache.enqueueDeletionSyncOp(
                                PendingSyncOp(
                                    operationId = "retry_drive_deletions",
                                    invoiceId = "",
                                    itemId = "",
                                    opType = SyncOpType.RETRY_DRIVE_DELETIONS,
                                    payloadJson = JSONObject().put("sourceFolio", res.folio).toString(),
                                    status = SyncOpStatus.FAILED,
                                    lastError = firstErr ?: "$totalPending elemento(s) pendientes por limpiar en Google Drive",
                                    nextRetryAtMs = System.currentTimeMillis() + computeBackoffMs(0),
                                    ownerUid = session.userId,
                                    organizationId = MATHERRAM_ORG_ID,
                                ),
                            )
                            shouldRetry = true
                        }
                    }

                    SyncOpType.DELETE_RECEPTION -> {
                        val payload = JSONObject(op.payloadJson)
                        val reason = payload.optString("reason", "Eliminación de recepción")
                        val res = driveClient.deleteReceptionAndDriveFiles(
                            invoiceId = op.invoiceId,
                            reason = reason,
                            operationId = op.operationId,
                        ).getOrThrow()
                        cache.clearInvoiceLocalArtifacts(op.invoiceId, res.storagePathsDeleted)
                        cache.markPendingSyncSuccess(op.operationId)
                        if (res.pendingDriveDeletions > 0 || res.pendingQueueCount > 0 || res.driveErrors.isNotEmpty() ||
                            res.pendingFolderDeletions > 0 || res.pendingFolderQueueCount > 0 || res.folderErrors.isNotEmpty()
                        ) {
                            val firstErr = (res.driveErrors + res.folderErrors).firstOrNull()
                            val totalPending = res.pendingQueueCount + res.pendingFolderQueueCount
                            cache.enqueueDeletionSyncOp(
                                PendingSyncOp(
                                    operationId = "retry_drive_deletions",
                                    invoiceId = "",
                                    itemId = "",
                                    opType = SyncOpType.RETRY_DRIVE_DELETIONS,
                                    payloadJson = JSONObject().put("sourceFolio", res.folio).toString(),
                                    status = SyncOpStatus.FAILED,
                                    lastError = firstErr ?: "$totalPending elemento(s) pendientes por limpiar en Google Drive",
                                    nextRetryAtMs = System.currentTimeMillis() + computeBackoffMs(0),
                                    ownerUid = session.userId,
                                    organizationId = MATHERRAM_ORG_ID,
                                ),
                            )
                            shouldRetry = true
                        }
                    }

                    SyncOpType.RETRY_DRIVE_DELETIONS -> {
                        val res = driveClient.retryDriveDeletions(force = false).getOrThrow()
                        if (res.pendingCount == 0 && res.driveErrors.isEmpty() &&
                            res.pendingFolderCount == 0 && res.folderErrors.isEmpty()
                        ) {
                            cache.markPendingSyncSuccess(op.operationId)
                        } else {
                            val errMsg = (res.driveErrors + res.folderErrors).firstOrNull()
                                ?: "${res.pendingCount + res.pendingFolderCount} elemento(s) pendientes por eliminar en Google Drive"
                            val backoffMs = computeBackoffMs(op.retryCount)
                            cache.markPendingSyncRetry(
                                op.operationId,
                                errMsg,
                                System.currentTimeMillis() + backoffMs,
                            )
                            shouldRetry = true
                        }
                    }

                    SyncOpType.TASK_UPLOAD_EVIDENCE -> {
                        val payload = JSONObject(op.payloadJson)
                        val localPath = payload.optString("localFilePath", "")
                        val file = File(localPath)
                        if (!file.exists()) {
                            cache.markPendingSyncPermanentFailure(
                                operationId = op.operationId,
                                category = "MISSING_LOCAL_FILE",
                                reasonCode = "FILE_NOT_FOUND",
                                error = "Falta la foto local de evidencia para esta tarea; vuelve a capturarla.",
                            )
                            continue
                        }
                        val bytes = file.readBytes()
                        val sha = payload.optString("sha256Hex", "").ifBlank {
                            EvidencePhotoManager.computeSha256Hex(bytes)
                        }
                        val uploadRes = driveClient.uploadPrivateFile(
                            bytes = bytes,
                            fileName = payload.optString("fileName", "${op.operationId}.jpg"),
                            mimeType = payload.optString("mimeType", "image/jpeg"),
                            category = "TAREA_EVIDENCIA",
                            taskId = payload.optString("taskId", op.invoiceId),
                            taskAssignmentId = payload.optString("assignmentId", op.itemId),
                            taskLabel = payload.optString("taskLabel", op.invoiceId),
                        ).getOrThrow()

                        val rpcParams = JSONObject().apply {
                            put("p_assignment_id", payload.optString("assignmentId", op.itemId))
                            put("p_drive_row_id", uploadRes.fileId)
                            put("p_drive_file_id", uploadRes.driveFileId)
                            put("p_storage_path", uploadRes.storagePath)
                            put("p_sha256_hash", uploadRes.sha256.ifBlank { sha })
                            put("p_compressed_bytes", uploadRes.byteSize.coerceAtLeast(bytes.size.toLong()))
                            put("p_mime_type", payload.optString("mimeType", "image/jpeg"))
                            val cap = payload.optString("caption", "")
                            if (cap.isNotBlank()) put("p_caption", cap) else put("p_caption", JSONObject.NULL)
                            put("p_operation_id", payload.optString("operationId", op.operationId))
                        }
                        httpClient.rpc("fn_attach_task_evidence", rpcParams, suppressMissingSchemaErrorLog = true)
                        cache.markPendingSyncSuccess(op.operationId)
                        EvidencePhotoManager.cleanupLocalPath(localPath)
                    }

                    SyncOpType.TASK_START, SyncOpType.TASK_SUBMIT -> {
                        val payload = JSONObject(op.payloadJson)
                        httpClient.rpc("fn_employee_update_task_assignment", payload, suppressMissingSchemaErrorLog = true)
                        cache.markPendingSyncSuccess(op.operationId)
                    }

                    SyncOpType.ANNOUNCEMENT_READ -> {
                        val payload = JSONObject(op.payloadJson)
                        val rpcParams = payload.optJSONObject("rpcParams") ?: JSONObject().apply {
                            put("p_announcement_id", payload.optString("announcementId", op.invoiceId))
                            put("p_confirm", payload.optBoolean("confirm", false))
                        }
                        httpClient.rpc("fn_mark_announcement_read", rpcParams, suppressMissingSchemaErrorLog = true)
                        cache.markPendingSyncSuccess(op.operationId)
                    }

                    SyncOpType.UNKNOWN -> Unit
                }
            } catch (e: SupabaseException) {
                Log.w(TAG, "Deferred op ${op.operationId}: HTTP ${e.httpStatus} (${e.category}) - ${e.message}")
                val alreadyRemovedInvoice = op.opType in setOf(
                    SyncOpType.DELETE_UNSTARTED_INVOICE,
                    SyncOpType.DELETE_RECEPTION,
                ) && e.httpStatus == 400 && e.message.contains("no encontrada", ignoreCase = true)

                val isTombstonedOrDeletedTaskOrAnn = op.opType.isTaskOrAnnouncementOp && !e.isSchemaMissing && (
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

                val isPermanentClientError = !e.isSchemaMissing &&
                    e.httpStatus in setOf(400, 403, 404, 409, 422) &&
                    e.category != SupabaseErrorCategory.EXPIRED_SESSION

                if (alreadyRemovedInvoice) {
                    cache.clearInvoiceLocalArtifacts(op.invoiceId, emptyList())
                    cache.markPendingSyncSuccess(op.operationId)
                } else if (isTombstonedOrDeletedTaskOrAnn) {
                    if (op.opType == SyncOpType.TASK_UPLOAD_EVIDENCE) {
                        val localPath = runCatching { JSONObject(op.payloadJson).optString("localFilePath", "") }.getOrNull()
                        EvidencePhotoManager.cleanupLocalPath(localPath)
                    }
                    if (op.opType == SyncOpType.ANNOUNCEMENT_READ) {
                        cache.removeAnnouncementFromCache(op.invoiceId)
                    } else {
                        cache.removeTaskFromCache(op.invoiceId)
                    }
                    cache.markPendingSyncSuccess(op.operationId)
                } else if (isPermanentClientError) {
                    val structuredReasonCode = when {
                        e.message.contains("SESSION_LOCK_CONFLICT", ignoreCase = true) -> "SESSION_LOCK_CONFLICT"
                        e.message.contains("IDEMPOTENCY_CONFLICT", ignoreCase = true) -> "IDEMPOTENCY_CONFLICT"
                        e.message.contains("DUPLICATE_INVOICE", ignoreCase = true) -> "DUPLICATE_INVOICE"
                        e.message.contains("TOMBSTONE_DELETED", ignoreCase = true) -> "TOMBSTONE_DELETED"
                        e.message.contains("EVIDENCE_PHOTO_REQUIRED", ignoreCase = true) -> "EVIDENCE_PHOTO_REQUIRED"
                        else -> "HTTP_${e.httpStatus}"
                    }
                    cache.markPendingSyncPermanentFailure(
                        operationId = op.operationId,
                        category = e.category.name,
                        reasonCode = structuredReasonCode,
                        error = e.message,
                    )
                } else {
                    val backoffMs = computeBackoffMs(op.retryCount)
                    cache.markPendingSyncRetry(op.operationId, e.message, System.currentTimeMillis() + backoffMs)
                    if (e.isServerPaused || e.isRateLimited || e.httpStatus == 0 || e.httpStatus >= 500 || e.isAuthExpired) {
                        shouldRetry = true
                        if (e.isServerPaused || e.isAuthExpired) break
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed op ${op.operationId}: ${e.message}")
                val backoffMs = computeBackoffMs(op.retryCount)
                cache.markPendingSyncRetry(op.operationId, e.message ?: "Error de red", System.currentTimeMillis() + backoffMs)
                shouldRetry = true
            }
        }

        return if (shouldRetry) Result.retry() else Result.success()
    }

    companion object {
        fun computeBackoffMs(retryCount: Int): Long {
            val exp = 1L shl min(retryCount, 6)
            return min(15_000L * exp, 15L * 60_000L)
        }

        fun schedule(context: Context, immediate: Boolean = false) {
            runCatching {
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
                val req = OneTimeWorkRequestBuilder<OfflineSyncWorker>()
                    .setConstraints(constraints)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                    .build()
                val policy = if (immediate) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
                WorkManager.getInstance(context.applicationContext)
                    .enqueueUniqueWork(UNIQUE_WORK_NAME, policy, req)
            }
        }
    }
}
