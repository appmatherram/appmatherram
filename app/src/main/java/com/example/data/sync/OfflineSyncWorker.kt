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
import com.example.data.media.EvidencePhotoManager
import com.example.data.remote.GoogleDriveEdgeClient
import com.example.data.remote.SupabaseConfig
import com.example.data.remote.SupabaseException
import com.example.data.remote.SupabaseHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.min

private const val TAG = "OfflineSyncWorker"
private const val UNIQUE_WORK_NAME = "matherram_offline_sync"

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
        if (httpClient.session.value == null) {
            return Result.retry()
        }

        val driveClient = GoogleDriveEdgeClient(httpClient)
        val nowMs = System.currentTimeMillis()
        val pendingOps = cache.getPendingSyncOps(limit = 40)
        if (pendingOps.isEmpty()) {
            return Result.success()
        }

        var shouldRetry = false

        for (op in pendingOps) {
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
                            cache.markPendingSyncSuccess(op.operationId)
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

                        httpClient.restUpsert(
                            table = "evidence_photos",
                            bodyJson = JSONArray().put(
                                JSONObject().apply {
                                    put("id", payload.optString("photoId", op.operationId))
                                    put("photo_id", payload.optString("photoId", op.operationId))
                                    put("invoice_id", op.invoiceId)
                                    put("item_id", op.itemId)
                                    put("movement_id", payload.optString("movementId", ""))
                                    put("product_code", payload.optString("productCode", ""))
                                    put("warehouse_id", payload.optString("warehouseId", ""))
                                    put("stored_quantity", payload.optLong("storedQuantity", 0L))
                                    put("employee_uid", httpClient.currentUserId ?: "")
                                    put("employee_name", payload.optString("employeeName", ""))
                                    put("storage_path", uploadRes.storagePath)
                                    put("drive_file_id", uploadRes.fileId)
                                    put("sha256_hash", uploadRes.sha256)
                                    put("compressed_bytes", uploadRes.byteSize)
                                    put("status", "CONFIRMED")
                                    put("organization_id", com.example.domain.model.MATHERRAM_ORG_ID)
                                },
                            ).toString(),
                            onConflict = "id",
                        )
                        EvidencePhotoManager.cleanupLocalPath(localPath)
                        cache.markPendingSyncSuccess(op.operationId)
                    }

                    SyncOpType.RECORD_MOVEMENT -> {
                        val payload = JSONObject(op.payloadJson)
                        val evidencePhotos = payload.optJSONArray("_evidencePhotos")
                        payload.remove("_evidencePhotos")
                        if (evidencePhotos != null && evidencePhotos.length() > 0) {
                            httpClient.restUpsert(
                                table = "evidence_photos",
                                bodyJson = evidencePhotos.toString(),
                                onConflict = "id",
                            )
                        }
                        val lotRes = payload.optJSONObject("_lotReservation")
                        payload.remove("_lotReservation")
                        if (lotRes != null) {
                            val invKey = lotRes.optString("invoice_id", op.invoiceId)
                            val lotKey = lotRes.optString("lot_key", "")
                            if (invKey.isNotBlank() && lotKey.isNotBlank()) {
                                lotRes.put("id", "${invKey}_$lotKey".take(120))
                            }
                            httpClient.restUpsert(
                                table = "physical_lot_reservations",
                                bodyJson = JSONArray().put(lotRes).toString(),
                                onConflict = "id",
                            )
                        }
                        httpClient.rpc("fn_record_reception_movement", payload)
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
                            cache.markPendingSyncSuccess(op.operationId)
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
                        EvidencePhotoManager.cleanupLocalPath(localPath)
                        cache.markPendingSyncSuccess(op.operationId)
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
                }
            } catch (e: SupabaseException) {
                Log.w(TAG, "Deferred op ${op.operationId}: HTTP ${e.httpStatus} - ${e.message}")
                val alreadyRemoved = op.opType in setOf(
                    SyncOpType.DELETE_UNSTARTED_INVOICE,
                    SyncOpType.DELETE_RECEPTION,
                ) && e.httpStatus == 400 && e.message.contains("no encontrada", ignoreCase = true)
                val isPermanentConflictOrPermission = op.opType.isTaskOrAnnouncementOp &&
                    !e.isSchemaMissing &&
                    e.httpStatus in setOf(400, 403, 404, 409)
                if (alreadyRemoved) {
                    cache.clearInvoiceLocalArtifacts(op.invoiceId, emptyList())
                    cache.markPendingSyncSuccess(op.operationId)
                } else {
                    val backoffMs = if (isPermanentConflictOrPermission) Long.MAX_VALUE / 4 else computeBackoffMs(op.retryCount)
                    cache.markPendingSyncRetry(op.operationId, e.message, System.currentTimeMillis() + backoffMs)
                    if (!isPermanentConflictOrPermission && !e.isSchemaMissing && (e.isServerPaused || e.isRateLimited || e.httpStatus == 0 || e.httpStatus >= 500)) {
                        shouldRetry = true
                        if (e.isServerPaused) break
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
