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
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.min

private const val TAG = "OfflineSyncWorker"
private const val UNIQUE_WORK_NAME = "matherram_offline_sync"
private const val MAX_AUTO_SYNC_RETRIES = 12
private const val MAX_WORKER_PASSES = 50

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
        val ownerUid = session.userId.trim()
        if (ownerUid.isBlank()) return Result.retry()

        val prefsStore = LocalPreferencesStore(applicationContext)
        val deviceSessionId = runCatching { prefsStore.getOrCreateDeviceSessionId(ownerUid) }
            .getOrDefault("dev_${ownerUid.take(8)}")

        return executeSyncQueue(
            cache = cache,
            httpClient = httpClient,
            prefsStore = prefsStore,
            ownerUid = ownerUid,
            deviceSessionId = deviceSessionId,
        )
    }

    companion object {
        fun computeBackoffMs(retryCount: Int): Long {
            val exp = 1L shl min(retryCount, 6)
            return min(15_000L * exp, 15L * 60_000L)
        }

        internal suspend fun executeSyncQueue(
            cache: CatalogLocalCache,
            httpClient: SupabaseHttpClient,
            prefsStore: LocalPreferencesStore,
            ownerUid: String,
            deviceSessionId: String,
        ): Result {
            val driveClient = GoogleDriveEdgeClient(httpClient)
            val initialOps = cache.getAllPendingSyncOpsForUser(ownerUid, MATHERRAM_ORG_ID)
            reportUserSyncStatus(httpClient, cache, ownerUid, deviceSessionId, initialOps)
            if (initialOps.isEmpty()) {
                return Result.success()
            }

            var shouldRetry = false
            var stopWorkerForAuthOrPause = false
            val executedOrTerminalIds = mutableSetOf<String>()
            var pass = 0

            while (pass < MAX_WORKER_PASSES && !stopWorkerForAuthOrPause) {
                pass++
                val nowMs = System.currentTimeMillis()
                val pendingBatch = cache.getAllPendingSyncOpsForUser(ownerUid, MATHERRAM_ORG_ID)
                    .filter { it.operationId !in executedOrTerminalIds }
                if (pendingBatch.isEmpty()) break

                var madeProgress = false

                for (opSummary in pendingBatch) {
                    if (opSummary.opType == SyncOpType.UNKNOWN) {
                        executedOrTerminalIds.add(opSummary.operationId)
                        cache.markPendingSyncPermanentFailure(
                            operationId = opSummary.operationId,
                            category = "INVALID_OPERATION",
                            reasonCode = "UNSUPPORTED_OP_TYPE",
                            error = "Operación local no reconocida; requiere revisión.",
                        )
                        continue
                    }

                    if (opSummary.status == SyncOpStatus.CONFLICT || !opSummary.failureReasonCode.isNullOrBlank()) {
                        executedOrTerminalIds.add(opSummary.operationId)
                        continue
                    }

                    if (opSummary.ownerUid != ownerUid) {
                        executedOrTerminalIds.add(opSummary.operationId)
                        continue
                    }

                    if (!opSummary.dependsOnOpId.isNullOrBlank() && cache.isSyncOpStillPending(opSummary.dependsOnOpId)) {
                        val depOp = cache.getSyncOpById(opSummary.dependsOnOpId)
                        if (depOp != null && (depOp.status == SyncOpStatus.CONFLICT || !depOp.failureReasonCode.isNullOrBlank())) {
                            executedOrTerminalIds.add(opSummary.operationId)
                        } else {
                            shouldRetry = true
                        }
                        continue
                    }

                    if (opSummary.retryCount >= MAX_AUTO_SYNC_RETRIES) {
                        executedOrTerminalIds.add(opSummary.operationId)
                        cache.markPendingSyncPermanentFailure(
                            operationId = opSummary.operationId,
                            category = "RETRY_LIMIT",
                            reasonCode = "PERMANENT_RETRY_LIMIT",
                            error = opSummary.lastError ?: "Se alcanzó el máximo de reintentos automáticos.",
                        )
                        continue
                    }

                    if (opSummary.nextRetryAtMs > nowMs) {
                        executedOrTerminalIds.add(opSummary.operationId)
                        shouldRetry = true
                        continue
                    }

                    executedOrTerminalIds.add(opSummary.operationId)
                    // Re-read fresh payload from SQLite in case a prior op in this same pass (e.g. TASK_START)
                    // updated p_expected_version or attached uploaded Drive evidence IDs.
                    val op = cache.getSyncOpById(opSummary.operationId) ?: opSummary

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
                                    httpClient.rpc("fn_attach_reception_evidence_photo", attachParams)
                                }
                                cache.markPendingSyncSuccess(op.operationId)
                                EvidencePhotoManager.cleanupLocalPath(localPath)
                                madeProgress = true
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
                                    payload.put("p_session_id", deviceSessionId)
                                }
                                httpClient.rpc("fn_record_reception_movement_v2", payload)
                                cache.markPendingSyncSuccess(op.operationId)
                                runCatching {
                                    prefsStore.clearCountDraft(
                                        invoiceId = op.invoiceId,
                                        itemId = op.itemId,
                                        ownerUid = ownerUid,
                                        organizationId = op.organizationId,
                                    )
                                }
                                madeProgress = true
                            }

                            SyncOpType.FINALIZE_SHORTAGE -> {
                                val payload = JSONObject(op.payloadJson)
                                val existingSessionId = payload.optString("p_session_id", "").trim()
                                if (existingSessionId.isBlank() || existingSessionId.equals("null", ignoreCase = true)) {
                                    payload.put("p_session_id", deviceSessionId)
                                }
                                httpClient.rpc("fn_finalize_item_shortage", payload)
                                cache.markPendingSyncSuccess(op.operationId)
                                madeProgress = true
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
                                madeProgress = true
                                if (res.pendingDriveDeletions > 0 || res.pendingQueueCount > 0 || res.driveErrors.isNotEmpty() ||
                                    res.pendingFolderDeletions > 0 || res.pendingFolderQueueCount > 0 || res.folderErrors.isNotEmpty()
                                ) {
                                    val firstErr = (res.driveErrors + res.folderErrors).firstOrNull()
                                    val totalPending = res.pendingQueueCount + res.pendingFolderQueueCount
                                    cache.enqueueDeletionSyncOp(
                                        PendingSyncOp(
                                            operationId = "retry_drive_deletions_$ownerUid",
                                            invoiceId = "",
                                            itemId = "",
                                            opType = SyncOpType.RETRY_DRIVE_DELETIONS,
                                            payloadJson = JSONObject().put("sourceFolio", res.folio).toString(),
                                            status = SyncOpStatus.FAILED,
                                            lastError = firstErr ?: "$totalPending elemento(s) pendientes por limpiar en Google Drive",
                                            nextRetryAtMs = System.currentTimeMillis() + computeBackoffMs(0),
                                            ownerUid = ownerUid,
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
                                madeProgress = true
                                if (res.pendingDriveDeletions > 0 || res.pendingQueueCount > 0 || res.driveErrors.isNotEmpty() ||
                                    res.pendingFolderDeletions > 0 || res.pendingFolderQueueCount > 0 || res.folderErrors.isNotEmpty()
                                ) {
                                    val firstErr = (res.driveErrors + res.folderErrors).firstOrNull()
                                    val totalPending = res.pendingQueueCount + res.pendingFolderQueueCount
                                    cache.enqueueDeletionSyncOp(
                                        PendingSyncOp(
                                            operationId = "retry_drive_deletions_$ownerUid",
                                            invoiceId = "",
                                            itemId = "",
                                            opType = SyncOpType.RETRY_DRIVE_DELETIONS,
                                            payloadJson = JSONObject().put("sourceFolio", res.folio).toString(),
                                            status = SyncOpStatus.FAILED,
                                            lastError = firstErr ?: "$totalPending elemento(s) pendientes por limpiar en Google Drive",
                                            nextRetryAtMs = System.currentTimeMillis() + computeBackoffMs(0),
                                            ownerUid = ownerUid,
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
                                    madeProgress = true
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
                                madeProgress = true
                            }

                            SyncOpType.TASK_START, SyncOpType.TASK_SUBMIT -> {
                                val payload = JSONObject(op.payloadJson)
                                val rawResp = httpClient.rpc("fn_employee_update_task_assignment", payload, suppressMissingSchemaErrorLog = true)
                                val confirmedVer = runCatching { JSONObject(rawResp).optInt("version", 0) }.getOrDefault(0)
                                if (op.opType == SyncOpType.TASK_START && confirmedVer > 0) {
                                    cache.updatePendingTaskExpectedVersion(
                                        parentOrAssignmentId = op.operationId,
                                        confirmedVersion = confirmedVer,
                                        assignmentId = op.itemId,
                                    )
                                }
                                cache.markPendingSyncSuccess(op.operationId)
                                madeProgress = true
                            }

                            SyncOpType.ANNOUNCEMENT_READ -> {
                                val payload = JSONObject(op.payloadJson)
                                val rpcParams = payload.optJSONObject("rpcParams") ?: JSONObject().apply {
                                    put("p_announcement_id", payload.optString("announcementId", op.invoiceId))
                                    put("p_confirm", payload.optBoolean("confirm", false))
                                }
                                httpClient.rpc("fn_mark_announcement_read", rpcParams, suppressMissingSchemaErrorLog = true)
                                cache.markPendingSyncSuccess(op.operationId)
                                madeProgress = true
                            }

                            SyncOpType.UNKNOWN -> Unit
                        }
                    } catch (e: CancellationException) {
                        throw e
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
                            madeProgress = true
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
                            madeProgress = true
                        } else if (isPermanentClientError) {
                            val structuredReasonCode = e.errorCode ?: when {
                                e.message.contains("SESSION_LOCK_CONFLICT", ignoreCase = true) -> "SESSION_LOCK_CONFLICT"
                                e.message.contains("IDEMPOTENCY_CONFLICT", ignoreCase = true) -> "IDEMPOTENCY_CONFLICT"
                                e.message.contains("INCOMPATIBLE_ASSOCIATION_BLOCKED", ignoreCase = true) -> "INCOMPATIBLE_ASSOCIATION_BLOCKED"
                                e.message.contains("EVIDENCE_DRIVE_FILE_REQUIRED", ignoreCase = true) -> "EVIDENCE_DRIVE_FILE_REQUIRED"
                                e.message.contains("DUPLICATE_INVOICE", ignoreCase = true) -> "DUPLICATE_INVOICE"
                                e.message.contains("TOMBSTONE_DELETED", ignoreCase = true) -> "TOMBSTONE_DELETED"
                                e.message.contains("EVIDENCE_PHOTO_REQUIRED", ignoreCase = true) -> "EVIDENCE_PHOTO_REQUIRED"
                                else -> "HTTP_${e.httpStatus}"
                            }
                            if (structuredReasonCode == "IDEMPOTENCY_CONFLICT" &&
                                confirmAppliedViaStatusCheck(httpClient, cache, prefsStore, ownerUid, op)
                            ) {
                                madeProgress = true
                            } else if (structuredReasonCode == "SESSION_LOCK_CONFLICT" || structuredReasonCode == "IDEMPOTENCY_CONFLICT") {
                                cache.markPendingSyncConflict(
                                    operationId = op.operationId,
                                    reasonCode = structuredReasonCode,
                                    error = e.message,
                                )
                            } else {
                                cache.markPendingSyncPermanentFailure(
                                    operationId = op.operationId,
                                    category = e.category.name,
                                    reasonCode = structuredReasonCode,
                                    error = e.message,
                                )
                            }
                        } else {
                            if ((e.httpStatus == 0 || e.httpStatus >= 500) &&
                                confirmAppliedViaStatusCheck(httpClient, cache, prefsStore, ownerUid, op)
                            ) {
                                madeProgress = true
                            } else {
                                val backoffMs = computeBackoffMs(op.retryCount)
                                cache.markPendingSyncRetry(op.operationId, e.message, System.currentTimeMillis() + backoffMs)
                                if (e.isServerPaused || e.isRateLimited || e.httpStatus == 0 || e.httpStatus >= 500 || e.isAuthExpired) {
                                    shouldRetry = true
                                    if (e.isServerPaused || e.isAuthExpired) {
                                        stopWorkerForAuthOrPause = true
                                        break
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed op ${op.operationId}: ${e.message}")
                        if (confirmAppliedViaStatusCheck(httpClient, cache, prefsStore, ownerUid, op)) {
                            madeProgress = true
                        } else {
                            val backoffMs = computeBackoffMs(op.retryCount)
                            cache.markPendingSyncRetry(op.operationId, e.message ?: "Error de red", System.currentTimeMillis() + backoffMs)
                            shouldRetry = true
                        }
                    }
                }

                if (!madeProgress) break
            }

            val finalRemaining = cache.getAllPendingSyncOpsForUser(ownerUid, MATHERRAM_ORG_ID)
            reportUserSyncStatus(httpClient, cache, ownerUid, deviceSessionId, finalRemaining)

            return if (shouldRetry) Result.retry() else Result.success()
        }

        private suspend fun reportUserSyncStatus(
            httpClient: SupabaseHttpClient,
            cache: CatalogLocalCache,
            ownerUid: String,
            deviceSessionId: String,
            userOps: List<PendingSyncOp>,
        ) {
            runCatching {
                val activeRemaining = userOps.filter { it.status != SyncOpStatus.CONFLICT && it.failureReasonCode.isNullOrBlank() }
                val conflictsRemaining = cache.getConflictSyncOps(ownerUid, MATHERRAM_ORG_ID)
                httpClient.reportDeviceSyncStatus(
                    sessionId = deviceSessionId,
                    pendingOpsCount = activeRemaining.size,
                    conflictOpsCount = conflictsRemaining.size,
                    pendingInvoiceIds = (activeRemaining + conflictsRemaining).map { it.invoiceId }.filter { it.isNotBlank() }.distinct(),
                    lastError = conflictsRemaining.firstOrNull()?.lastError,
                )
            }
        }

        private suspend fun confirmAppliedViaStatusCheck(
            httpClient: SupabaseHttpClient,
            cache: CatalogLocalCache,
            prefsStore: LocalPreferencesStore,
            ownerUid: String,
            op: PendingSyncOp,
        ): Boolean {
            val statusJson = checkServerOperationStatus(httpClient, op) ?: return false
            if (!statusJson.optBoolean("applied", false)) return false
            if (op.opType == SyncOpType.TASK_START) {
                val confirmedVer = statusJson.optJSONObject("result")?.optInt("version", 0) ?: 0
                if (confirmedVer > 0) {
                    cache.updatePendingTaskExpectedVersion(
                        parentOrAssignmentId = op.operationId,
                        confirmedVersion = confirmedVer,
                        assignmentId = op.itemId,
                    )
                }
            }
            cache.markPendingSyncSuccess(op.operationId)
            if (op.opType == SyncOpType.RECORD_MOVEMENT) {
                runCatching {
                    prefsStore.clearCountDraft(
                        invoiceId = op.invoiceId,
                        itemId = op.itemId,
                        ownerUid = ownerUid,
                        organizationId = op.organizationId,
                    )
                }
            }
            return true
        }

        private suspend fun checkServerOperationStatus(
            httpClient: SupabaseHttpClient,
            op: PendingSyncOp,
        ): JSONObject? = runCatching {
            val raw = httpClient.rpc(
                functionName = "fn_check_operation_status",
                params = JSONObject().apply {
                    put("p_operation_id", op.operationId)
                    put("p_op_type", op.opType.name)
                },
                suppressMissingSchemaErrorLog = true,
            )
            if (raw.isBlank()) null else JSONObject(raw)
        }.getOrNull()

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
