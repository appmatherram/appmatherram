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
)

data class DeleteReceptionResult(
    val invoiceId: String,
    val folio: String,
    val driveRowsDeleted: Int,
    val driveFilesDeleted: Int,
    val driveErrors: List<String>,
    val storagePathsDeleted: List<String>,
    val drivePending: Boolean = false,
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

    suspend fun triggerBackupToDrive(): Result<BackupExportResult> = runCatching {
        val raw = httpClient.callEdgeFunctionRaw(
            functionName = "backup-export",
            method = "POST",
            body = "{}".toRequestBody(JSON_MEDIA),
        ).decodeToString()
        val json = JSONObject(raw)
        BackupExportResult(
            manifestId = json.getString("manifestId"),
            driveFileId = json.getString("driveFileId"),
            folderPath = json.optString("folderPath", "MATHERRAM/Respaldos"),
            fileName = json.getString("fileName"),
            sha256 = json.optString("sha256", ""),
            byteSize = json.optLong("byteSize", 0L),
        )
    }

    suspend fun deleteReceptionAndDriveFiles(
        invoiceId: String,
        reason: String,
    ): Result<DeleteReceptionResult> = runCatching {
        val payload = JSONObject().apply {
            put("invoiceId", invoiceId)
            put("reason", reason)
        }.toString()
        val raw = try {
            httpClient.callEdgeFunctionRaw(
                functionName = "drive-proxy",
                queryParams = mapOf("action" to "delete_reception"),
                method = "POST",
                body = payload.toRequestBody(JSON_MEDIA),
            ).decodeToString()
        } catch (err: SupabaseException) {
            if (err.httpStatus == 400 && err.message.contains("Acción no soportada", ignoreCase = true)) {
                throw SupabaseException(
                    httpStatus = 400,
                    message = "Despliega la Edge Function actualizada 'drive-proxy' en Supabase para eliminar la recepción junto con sus archivos de Google Drive.",
                )
            }
            throw err
        }
        val json = JSONObject(raw)
        val errArr = json.optJSONArray("driveErrors")
        val errors = if (errArr != null) {
            List(errArr.length()) { idx -> errArr.optString(idx, "") }.filter { it.isNotBlank() }
        } else emptyList()
        val pathsArr = json.optJSONArray("storagePathsDeleted")
        val paths = if (pathsArr != null) {
            List(pathsArr.length()) { idx -> pathsArr.optString(idx, "") }.filter { it.isNotBlank() }
        } else emptyList()
        DeleteReceptionResult(
            invoiceId = json.optString("invoiceId", invoiceId),
            folio = json.optString("folio", ""),
            driveRowsDeleted = json.optInt("driveRowsDeleted", 0),
            driveFilesDeleted = json.optInt("driveFilesDeleted", 0),
            driveErrors = errors,
            storagePathsDeleted = paths,
            drivePending = json.optBoolean("pending", true),
        )
    }

    suspend fun deleteDriveFiles(driveFileIds: List<String>): Result<Boolean> = runCatching {
        if (driveFileIds.isEmpty()) return@runCatching false
        val payload = JSONObject().apply {
            put("driveFileIds", JSONArray(driveFileIds))
        }.toString()
        val raw = httpClient.callEdgeFunctionRaw(
            functionName = "drive-proxy",
            queryParams = mapOf("action" to "delete_files"),
            method = "POST",
            body = payload.toRequestBody(JSON_MEDIA),
        ).decodeToString()
        JSONObject(raw).optBoolean("pending", true)
    }

    suspend fun retryDriveDeletions(): Result<Boolean> = runCatching {
        val raw = httpClient.callEdgeFunctionRaw(
            functionName = "drive-proxy",
            queryParams = mapOf("action" to "retry_drive_deletions"),
            method = "POST",
            body = "{}".toRequestBody(JSON_MEDIA),
        ).decodeToString()
        JSONObject(raw).optBoolean("pending", true)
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
