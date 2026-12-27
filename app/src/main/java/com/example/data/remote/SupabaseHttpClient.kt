package com.example.data.remote

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.example.domain.model.BackendCapabilities
import com.example.domain.model.MATHERRAM_ORG_ID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val TAG = "SupabaseHttpClient"
private const val PREFS_NAME = "matherram_supabase_auth_prefs"

data class SupabaseAuthSession(
    val userId: String,
    val email: String,
    val accessToken: String,
    val refreshToken: String,
    val expiresAtEpochSec: Long,
) {
    fun isNearExpiry(nowSec: Long = System.currentTimeMillis() / 1000L): Boolean =
        expiresAtEpochSec <= nowSec + 60L
}

data class NetworkTransferMetrics(
    val bytesUploaded: Long = 0L,
    val bytesDownloaded: Long = 0L,
    val totalRequests: Long = 0L,
    val serverPausedDetected: Boolean = false,
)

class SupabaseHttpClient private constructor(
    context: Context,
    customOkHttpClient: OkHttpClient? = null,
    private val baseUrlOverride: String? = null,
    private val anonKeyOverride: String? = null,
) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val refreshMutex = Mutex()
    private val sessionGeneration = AtomicLong(0L)

    val okHttpClient: OkHttpClient = customOkHttpClient ?: OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .build()

    private fun effectiveBaseUrl(): String = baseUrlOverride?.trimEnd('/') ?: SupabaseConfig.baseUrl
    private fun effectiveAnonKey(): String = anonKeyOverride ?: SupabaseConfig.anonKey

    private val _session = MutableStateFlow<SupabaseAuthSession?>(loadPersistedSession())
    val session: StateFlow<SupabaseAuthSession?> = _session.asStateFlow()

    private val bytesUp = AtomicLong(0L)
    private val bytesDown = AtomicLong(0L)
    private val reqCount = AtomicLong(0L)
    private val _transferMetrics = MutableStateFlow(NetworkTransferMetrics())
    val transferMetrics: StateFlow<NetworkTransferMetrics> = _transferMetrics.asStateFlow()

    private val _isServerPaused = MutableStateFlow(false)
    val isServerPaused: StateFlow<Boolean> = _isServerPaused.asStateFlow()

    private val _backendCapabilities = MutableStateFlow<BackendCapabilities?>(null)
    val backendCapabilities: StateFlow<BackendCapabilities?> = _backendCapabilities.asStateFlow()

    val currentUserId: String?
        get() = _session.value?.userId

    fun resetTransferMetrics() {
        bytesUp.set(0L)
        bytesDown.set(0L)
        reqCount.set(0L)
        _transferMetrics.value = NetworkTransferMetrics(serverPausedDetected = _isServerPaused.value)
    }

    private fun recordTransfer(upBytes: Long, downBytes: Long, paused: Boolean? = null) {
        if (upBytes > 0) bytesUp.addAndGet(upBytes)
        if (downBytes > 0) bytesDown.addAndGet(downBytes)
        reqCount.incrementAndGet()
        if (paused != null) _isServerPaused.value = paused
        _transferMetrics.value = NetworkTransferMetrics(
            bytesUploaded = bytesUp.get(),
            bytesDownloaded = bytesDown.get(),
            totalRequests = reqCount.get(),
            serverPausedDetected = _isServerPaused.value,
        )
    }

    private fun getOrCreateTokenKey(): SecretKey? = runCatching {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey
        if (existing != null) return@runCatching existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        gen.generateKey()
    }.getOrNull()

    private fun encryptTokenValue(plain: String): String {
        val key = getOrCreateTokenKey() ?: return plain
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val cipherBytes = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
            val ctB64 = Base64.encodeToString(cipherBytes, Base64.NO_WRAP)
            "$ENC_PREFIX$ivB64:$ctB64"
        }.getOrDefault(plain)
    }

    private fun decryptTokenValue(stored: String?): Pair<String?, Boolean> {
        if (stored.isNullOrBlank()) return null to false
        if (!stored.startsWith(ENC_PREFIX)) {
            return stored to true // legacy plaintext token needing migration
        }
        return runCatching {
            val payload = stored.removePrefix(ENC_PREFIX)
            val parts = payload.split(":", limit = 2)
            if (parts.size != 2) return@runCatching null to false
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ct = Base64.decode(parts[1], Base64.NO_WRAP)
            val key = getOrCreateTokenKey() ?: return@runCatching null to false
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8) to false
        }.getOrDefault(null to false)
    }

    private fun loadPersistedSession(): SupabaseAuthSession? {
        val uid = prefs.getString("user_id", null)?.takeIf { it.isNotBlank() } ?: return null
        val rawAccess = prefs.getString("access_token", null)
        val rawRefresh = prefs.getString("refresh_token", null)
        val (access, accessWasLegacy) = decryptTokenValue(rawAccess)
        val (refresh, refreshWasLegacy) = decryptTokenValue(rawRefresh)
        if (access.isNullOrBlank() || refresh.isNullOrBlank()) {
            prefs.edit().clear().apply()
            return null
        }
        val email = prefs.getString("email", "") ?: ""
        val exp = prefs.getLong("expires_at_sec", 0L)
        val session = SupabaseAuthSession(uid, email, access, refresh, exp)
        if (accessWasLegacy || refreshWasLegacy) {
            runCatching {
                prefs.edit()
                    .putString("access_token", encryptTokenValue(access))
                    .putString("refresh_token", encryptTokenValue(refresh))
                    .apply()
            }
        }
        return session
    }

    private fun saveSession(session: SupabaseAuthSession?) {
        _session.value = session
        prefs.edit().apply {
            if (session == null) {
                clear()
            } else {
                putString("user_id", session.userId)
                putString("email", session.email)
                putString("access_token", encryptTokenValue(session.accessToken))
                putString("refresh_token", encryptTokenValue(session.refreshToken))
                putLong("expires_at_sec", session.expiresAtEpochSec)
            }
        }.apply()
    }

    suspend fun signInWithPassword(email: String, password: String): Result<SupabaseAuthSession> =
        withContext(Dispatchers.IO) {
            try {
                ensureConfigured()
                val body = JSONObject().apply {
                    put("email", email)
                    put("password", password)
                }.toString()
                val json = executeAuthRequest("/auth/v1/token?grant_type=password", body)
                val parsed = parseAuthSession(json)
                saveSession(parsed)
                Result.success(parsed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun signUp(email: String, password: String): Result<SupabaseAuthSession> =
        withContext(Dispatchers.IO) {
            try {
                ensureConfigured()
                val body = JSONObject().apply {
                    put("email", email)
                    put("password", password)
                }.toString()
                val json = executeAuthRequest("/auth/v1/signup", body)
                val parsed = parseAuthSession(json)
                saveSession(parsed)
                Result.success(parsed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun updateOwnPassword(newPassword: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                val token = requireValidAccessToken()
                val body = JSONObject().apply { put("password", newPassword) }.toString()
                val req = Request.Builder()
                    .url("${effectiveBaseUrl()}/auth/v1/user")
                    .put(body.toRequestBody(JSON_MEDIA))
                    .header("apikey", effectiveAnonKey())
                    .header("Authorization", "Bearer $token")
                    .build()
                executeJsonRequest(req)
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun signOut() {
        withContext(Dispatchers.IO) {
            val tokenToRevoke = refreshMutex.withLock {
                sessionGeneration.incrementAndGet()
                val t = _session.value?.accessToken
                saveSession(null)
                _backendCapabilities.value = null
                t
            }
            if (!tokenToRevoke.isNullOrBlank() && (baseUrlOverride != null || SupabaseConfig.isConfigured)) {
                runCatching {
                    val req = Request.Builder()
                        .url("${effectiveBaseUrl()}/auth/v1/logout")
                        .post("{}".toRequestBody(JSON_MEDIA))
                        .header("apikey", effectiveAnonKey())
                        .header("Authorization", "Bearer $tokenToRevoke")
                        .build()
                    okHttpClient.newCall(req).execute().close()
                }
            }
        }
    }

    suspend fun requireValidAccessToken(): String {
        ensureConfigured()
        val observedGen = sessionGeneration.get()
        val current = _session.value
            ?: throw SupabaseException(
                httpStatus = 401,
                message = "No hay sesión activa en MATHERRAM.",
                isAuthExpired = true,
                category = SupabaseErrorCategory.EXPIRED_SESSION,
            )
        if (!current.isNearExpiry()) {
            return current.accessToken
        }
        return refreshMutex.withLock {
            val latest = _session.value
                ?: throw SupabaseException(
                    httpStatus = 401,
                    message = "Tu sesión se cerró. Inicia sesión nuevamente.",
                    isAuthExpired = true,
                    category = SupabaseErrorCategory.EXPIRED_SESSION,
                )
            if (sessionGeneration.get() != observedGen) {
                throw SupabaseException(
                    httpStatus = 401,
                    message = "Tu sesión cambió o se cerró. Inicia sesión nuevamente.",
                    isAuthExpired = true,
                    category = SupabaseErrorCategory.EXPIRED_SESSION,
                )
            }
            if (!latest.isNearExpiry()) return@withLock latest.accessToken
            if (latest.refreshToken.isBlank()) {
                saveSession(null)
                throw SupabaseException(
                    httpStatus = 401,
                    message = "Tu sesión expiró. Inicia sesión nuevamente.",
                    isAuthExpired = true,
                    category = SupabaseErrorCategory.EXPIRED_SESSION,
                )
            }
            val refreshedJson = try {
                executeAuthRequest(
                    "/auth/v1/token?grant_type=refresh_token",
                    JSONObject().apply { put("refresh_token", latest.refreshToken) }.toString(),
                )
            } catch (e: SupabaseException) {
                if (e.httpStatus in setOf(400, 401, 403)) {
                    // Limpia únicamente el token de autenticación sin tocar la cola local de operaciones pendientes.
                    saveSession(null)
                    throw SupabaseException(
                        httpStatus = if (e.httpStatus == 403) 403 else 401,
                        message = if (e.category == SupabaseErrorCategory.SUSPENDED_ACCOUNT || e.httpStatus == 403) {
                            "Tu cuenta fue suspendida o perdió autorización. Tus datos pendientes siguen seguros en este teléfono."
                        } else {
                            "Tu sesión venció. Inicia sesión nuevamente para continuar."
                        },
                        isAuthExpired = true,
                        category = if (e.category == SupabaseErrorCategory.SUSPENDED_ACCOUNT) {
                            SupabaseErrorCategory.SUSPENDED_ACCOUNT
                        } else {
                            SupabaseErrorCategory.EXPIRED_SESSION
                        },
                    )
                }
                throw e
            }
            val updated = parseAuthSession(refreshedJson)
            if (sessionGeneration.get() != observedGen || _session.value == null) {
                throw SupabaseException(
                    httpStatus = 401,
                    message = "Tu sesión se cerró durante la renovación.",
                    isAuthExpired = true,
                    category = SupabaseErrorCategory.EXPIRED_SESSION,
                )
            }
            saveSession(updated)
            updated.accessToken
        }
    }

    suspend fun rpc(
        functionName: String,
        params: JSONObject = JSONObject(),
        suppressMissingSchemaErrorLog: Boolean = false,
    ): String =
        withContext(Dispatchers.IO) {
            val token = requireValidAccessToken()
            val raw = params.toString()
            val req = Request.Builder()
                .url("${effectiveBaseUrl()}/rest/v1/rpc/$functionName")
                .post(raw.toRequestBody(JSON_MEDIA))
                .header("apikey", effectiveAnonKey())
                .header("Authorization", "Bearer $token")
                .header("Content-Type", "application/json")
                .build()
            executeRawRequest(req, raw.length.toLong(), suppressMissingSchemaErrorLog)
        }

    suspend fun fetchBackendCapabilities(forceRefresh: Boolean = false): Result<BackendCapabilities> =
        withContext(Dispatchers.IO) {
            try {
                if (!forceRefresh) {
                    _backendCapabilities.value?.let { cached ->
                        if ((System.currentTimeMillis() - cached.checkedAtEpochMs) < 60_000L && cached.isAudit20261225Ready) {
                            return@withContext Result.success(cached)
                        }
                    }
                }
                val raw = rpc("fn_get_backend_capabilities", JSONObject(), suppressMissingSchemaErrorLog = true)
                val obj = JSONObject(raw)
                val caps = BackendCapabilities(
                    schemaVersion = obj.optString("schema_version", ""),
                    organizationId = obj.optString("organization_id", MATHERRAM_ORG_ID),
                    supportsDefinitiveShortage = obj.optBoolean("supports_definitive_shortage", false),
                    supportsBackendCapabilities = obj.optBoolean("supports_backend_capabilities", false),
                    supportsDualShaDuplicateCheck = obj.optBoolean("supports_dual_sha_duplicate_check", false),
                    supportsDeviceSyncHeartbeats = obj.optBoolean("supports_device_sync_heartbeats", false),
                    supportsFullIdempotency = obj.optBoolean("supports_full_idempotency", false),
                    supportsCanonicalAssociations = obj.optBoolean("supports_canonical_associations", false),
                    supportsCatalogDeltaKeyset = obj.optBoolean("supports_catalog_delta_keyset", false),
                    supportsChunkManifestImport = obj.optBoolean("supports_chunk_manifest_import", false),
                    supportsCompactBatchResponse = obj.optBoolean("supports_compact_batch_response", false),
                    supportsServerCompatibilityCheck = obj.optBoolean("supports_server_compatibility_check", false),
                    supportsAdminUnrecoverableDevice = obj.optBoolean("supports_admin_unrecoverable_device", false),
                    supportsStrictEvidenceCategory = obj.optBoolean("supports_strict_evidence_category", false),
                    supportsInvoicePagination = obj.optBoolean("supports_invoice_pagination", false),
                    supportsOperationStatusCheck = obj.optBoolean("supports_operation_status_check", false),
                    supportsPerInvoiceDeviceOverride = obj.optBoolean("supports_per_invoice_device_override", false),
                    supportsScopedBackups = obj.optBoolean("supports_scoped_backups", false),
                    checkedAtEpochMs = System.currentTimeMillis(),
                )
                _backendCapabilities.value = caps
                Result.success(caps)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SupabaseException) {
                if (e.isSchemaMissing) {
                    val missing = BackendCapabilities(
                        schemaVersion = "missing",
                        organizationId = MATHERRAM_ORG_ID,
                        checkedAtEpochMs = System.currentTimeMillis(),
                    )
                    _backendCapabilities.value = missing
                    Result.failure(
                        SupabaseException(
                            httpStatus = e.httpStatus,
                            message = "El servidor requiere una actualización de mantenimiento antes de continuar.",
                            isSchemaMissing = true,
                            category = SupabaseErrorCategory.BACKEND_CAPABILITY_MISSING,
                            errorCode = "BACKEND_CAPABILITY_MISSING",
                        ),
                    )
                } else {
                    Result.failure(e)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun requireBackendCapability(
        check: (BackendCapabilities) -> Boolean,
        featureName: String,
    ): BackendCapabilities {
        val caps = fetchBackendCapabilities(forceRefresh = _backendCapabilities.value?.isAudit20261225Ready != true).getOrThrow()
        if (!check(caps)) {
            throw SupabaseException(
                httpStatus = 428,
                message = "El backend actual no soporta '$featureName' (versión ${caps.schemaVersion.ifBlank { "desconocida" }}). Aplica las migraciones pendientes.",
                isSchemaMissing = true,
                category = SupabaseErrorCategory.BACKEND_CAPABILITY_MISSING,
                errorCode = "BACKEND_CAPABILITY_MISSING",
            )
        }
        return caps
    }

    suspend fun reportDeviceSyncStatus(
        sessionId: String,
        pendingOpsCount: Int,
        conflictOpsCount: Int,
        pendingInvoiceIds: List<String>,
        lastError: String? = null,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val cleanSession = sessionId.trim().take(128).ifBlank { "device_unknown" }
            val params = JSONObject().apply {
                put("p_session_id", cleanSession)
                put("p_pending_ops_count", pendingOpsCount.coerceAtLeast(0))
                put("p_conflict_ops_count", conflictOpsCount.coerceAtLeast(0))
                put("p_pending_invoice_ids", JSONArray(pendingInvoiceIds.filter { it.isNotBlank() }.distinct().take(100)))
                put("p_last_error", lastError?.trim()?.take(240)?.ifBlank { null } ?: JSONObject.NULL)
            }
            rpc("fn_report_device_sync_status", params, suppressMissingSchemaErrorLog = true)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun restGet(table: String, queryParams: Map<String, String> = emptyMap()): JSONArray =
        withContext(Dispatchers.IO) {
            val token = requireValidAccessToken()
            val url = buildRestUrl(table, queryParams)
            val req = Request.Builder()
                .url(url)
                .get()
                .header("apikey", effectiveAnonKey())
                .header("Authorization", "Bearer $token")
                .build()
            val raw = executeRawRequest(req, 0L)
            if (raw.isBlank()) JSONArray() else JSONArray(raw)
        }

    suspend fun restUpsert(
        table: String,
        bodyJson: String,
        onConflict: String? = null,
        preferRepresentation: Boolean = false,
    ): String = withContext(Dispatchers.IO) {
        val token = requireValidAccessToken()
        val query = if (!onConflict.isNullOrBlank()) mapOf("on_conflict" to onConflict) else emptyMap()
        val prefer = buildString {
            append("resolution=merge-duplicates")
            if (preferRepresentation) append(",return=representation") else append(",return=minimal")
        }
        val req = Request.Builder()
            .url(buildRestUrl(table, query))
            .post(bodyJson.toRequestBody(JSON_MEDIA))
            .header("apikey", effectiveAnonKey())
            .header("Authorization", "Bearer $token")
            .header("Prefer", prefer)
            .build()
        executeRawRequest(req, bodyJson.length.toLong())
    }

    suspend fun restPatch(
        table: String,
        queryParams: Map<String, String>,
        bodyJson: String,
        preferRepresentation: Boolean = false,
    ): String = withContext(Dispatchers.IO) {
        val token = requireValidAccessToken()
        val req = Request.Builder()
            .url(buildRestUrl(table, queryParams))
            .patch(bodyJson.toRequestBody(JSON_MEDIA))
            .header("apikey", effectiveAnonKey())
            .header("Authorization", "Bearer $token")
            .header("Prefer", if (preferRepresentation) "return=representation" else "return=minimal")
            .build()
        executeRawRequest(req, bodyJson.length.toLong())
    }

    suspend fun restDelete(table: String, queryParams: Map<String, String>) =
        withContext(Dispatchers.IO) {
            val token = requireValidAccessToken()
            val req = Request.Builder()
                .url(buildRestUrl(table, queryParams))
                .delete()
                .header("apikey", effectiveAnonKey())
                .header("Authorization", "Bearer $token")
                .build()
            executeRawRequest(req, 0L)
        }

    suspend fun callEdgeFunctionRaw(
        functionName: String,
        queryParams: Map<String, String> = emptyMap(),
        method: String = "POST",
        body: RequestBody? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): ByteArray = withContext(Dispatchers.IO) {
        val token = requireValidAccessToken()
        val qs = if (queryParams.isEmpty()) "" else {
            queryParams.entries.joinToString("&", prefix = "?") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }
        }
        val builder = Request.Builder()
            .url("${effectiveBaseUrl()}/functions/v1/$functionName$qs")
            .header("apikey", effectiveAnonKey())
            .header("Authorization", "Bearer $token")
        extraHeaders.forEach { (k, v) -> builder.header(k, v) }
        when (method.uppercase()) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete(body)
            else -> builder.method(method.uppercase(), body ?: "{}".toRequestBody(JSON_MEDIA))
        }
        val req = builder.build()
        val upBytes = runCatching { body?.contentLength()?.coerceAtLeast(0L) ?: 0L }.getOrDefault(0L)
        okHttpClient.newCall(req).execute().use { res ->
            val rawBytes = res.body?.bytes() ?: ByteArray(0)
            val paused = res.code == 540 || res.code == 503
            recordTransfer(upBytes, rawBytes.size.toLong(), paused = paused)
            if (!res.isSuccessful) {
                throw mapHttpError(res.code, rawBytes.decodeToString())
            }
            rawBytes
        }
    }

    private fun buildRestUrl(table: String, queryParams: Map<String, String>): String {
        val base = effectiveBaseUrl()
        if (queryParams.isEmpty()) return "$base/rest/v1/$table"
        val qs = queryParams.entries.joinToString("&") { (k, v) ->
            "$k=${URLEncoder.encode(v, "UTF-8").replace("+", "%20")}"
        }
        return "$base/rest/v1/$table?$qs"
    }

    private fun executeAuthRequest(path: String, bodyJson: String): JSONObject {
        val req = Request.Builder()
            .url("${effectiveBaseUrl()}$path")
            .post(bodyJson.toRequestBody(JSON_MEDIA))
            .header("apikey", effectiveAnonKey())
            .header("Content-Type", "application/json")
            .build()
        return executeJsonRequest(req, bodyJson.length.toLong())
    }

    private fun executeJsonRequest(req: Request, upBytes: Long = 0L): JSONObject {
        val raw = executeRawRequest(req, upBytes)
        return if (raw.isBlank()) JSONObject() else JSONObject(raw)
    }

    private fun executeRawRequest(
        req: Request,
        upBytes: Long,
        suppressMissingSchemaErrorLog: Boolean = false,
    ): String {
        try {
            okHttpClient.newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                val paused = res.code == 540 || res.code == 503
                recordTransfer(upBytes, raw.toByteArray().size.toLong(), paused = paused)
                if (!res.isSuccessful) {
                    throw mapHttpError(res.code, raw, suppressMissingSchemaErrorLog)
                }
                return raw
            }
        } catch (e: IOException) {
            Log.w(TAG, "Network error calling Supabase: ${e.message}")
            val category = when (e) {
                is SocketTimeoutException -> SupabaseErrorCategory.SERVER_UNREACHABLE
                is UnknownHostException -> SupabaseErrorCategory.NO_NETWORK
                else -> SupabaseErrorCategory.NO_NETWORK
            }
            val msg = if (category == SupabaseErrorCategory.SERVER_UNREACHABLE) {
                "El servidor tardó demasiado en responder. Tus datos locales siguen seguros."
            } else {
                "Sin conexión con el servidor MATHERRAM. Puedes continuar con tu caché local."
            }
            throw SupabaseException(0, msg, category = category)
        }
    }

    private fun parseAuthSession(json: JSONObject): SupabaseAuthSession {
        val access = json.optString("access_token", "")
        val refresh = json.optString("refresh_token", "")
        val expiresIn = json.optLong("expires_in", 3600L)
        val userObj = json.optJSONObject("user") ?: json
        val userId = userObj.optString("id", "")
        val email = userObj.optString("email", "")
        if (access.isBlank() && userId.isNotBlank()) {
            throw SupabaseException(
                httpStatus = 403,
                message = "La cuenta requiere confirmación previa del administrador para iniciar sesión.",
                category = SupabaseErrorCategory.SUSPENDED_ACCOUNT,
            )
        }
        if (access.isBlank() || userId.isBlank()) {
            throw SupabaseException(
                httpStatus = 500,
                message = "Respuesta de inicio de sesión incompleta. Intenta nuevamente.",
                category = SupabaseErrorCategory.UNKNOWN,
            )
        }
        return SupabaseAuthSession(
            userId = userId,
            email = email,
            accessToken = access,
            refreshToken = refresh,
            expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + expiresIn,
        )
    }

    private fun ensureConfigured() {
        if (baseUrlOverride == null && !SupabaseConfig.isConfigured) {
            throw SupabaseException(
                httpStatus = 0,
                message = "La conexión con la nube aún no está lista en este equipo.",
                category = SupabaseErrorCategory.NO_NETWORK,
            )
        }
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEYSTORE_ALIAS = "matherram_auth_token_key_v1"
        private const val ENC_PREFIX = "enc_v1:"

        @Volatile
        private var instance: SupabaseHttpClient? = null

        fun getInstance(context: Context): SupabaseHttpClient =
            instance ?: synchronized(this) {
                instance ?: SupabaseHttpClient(context.applicationContext).also { instance = it }
            }

        @VisibleForTesting
        internal fun createForTesting(
            context: Context,
            customOkHttpClient: OkHttpClient,
            session: SupabaseAuthSession,
            baseUrl: String = "https://mock.supabase.local",
            anonKey: String = "mock-anon-key",
        ): SupabaseHttpClient = SupabaseHttpClient(
            context = context.applicationContext,
            customOkHttpClient = customOkHttpClient,
            baseUrlOverride = baseUrl,
            anonKeyOverride = anonKey,
        ).also { client ->
            client._session.value = session
        }

        fun mapHttpError(
            statusCode: Int,
            rawBody: String,
            suppressMissingSchemaErrorLog: Boolean = false,
        ): SupabaseException {
            val isSchemaMissing = (statusCode == 404 && (
                rawBody.contains("PGRST202", ignoreCase = true) ||
                    rawBody.contains("schema cache", ignoreCase = true) ||
                    rawBody.contains("Could not find the function", ignoreCase = true) ||
                    rawBody.contains("42883", ignoreCase = true)
                )) || (statusCode == 400 && (
                rawBody.contains("42703", ignoreCase = true) ||
                    rawBody.contains("42883", ignoreCase = true) ||
                    rawBody.contains("does not exist", ignoreCase = true)
                ))

            if (isSchemaMissing && suppressMissingSchemaErrorLog) {
                Log.w(TAG, "Supabase schema/RPC pendiente de migración ($statusCode): ${rawBody.take(300)}")
            } else {
                Log.e(TAG, "Supabase HTTP $statusCode error: ${rawBody.take(500)}")
            }
            var isEmailRateLimit = false
            val extractedMsg = runCatching {
                val obj = JSONObject(rawBody)
                val errCode = obj.optString("error_code")
                val rawErr = obj.optString("error_description")
                    .ifBlank { obj.optString("msg") }
                    .ifBlank { obj.optString("message") }
                    .ifBlank { obj.optString("error") }
                    .ifBlank { obj.optString("details") }
                    .ifBlank { obj.optString("hint") }
                isEmailRateLimit = errCode == "over_email_send_rate_limit" ||
                    rawErr.contains("email rate limit", ignoreCase = true)
                when {
                    isEmailRateLimit ->
                        "Se alcanzó el límite temporal de envíos de acceso. Pide al administrador crear o activar la cuenta desde Equipo."
                    rawErr.contains("already registered", ignoreCase = true) ||
                        errCode == "user_already_exists" ->
                        "Este usuario ya está registrado en el sistema."
                    errCode == "email_provider_disabled" ||
                        rawErr.contains("Email logins are disabled", ignoreCase = true) ||
                        rawErr.contains("Email signups are disabled", ignoreCase = true) ||
                        errCode == "signup_disabled" ->
                        "El acceso por usuario está deshabilitado temporalmente. Consulta al administrador."
                    else -> rawErr
                }
            }.getOrDefault("").ifBlank {
                val plain = rawBody.trim()
                if (plain.isNotBlank() && !plain.startsWith("<")) plain.take(160) else ""
            }

            val structuredErrorCode = listOf(
                "SESSION_LOCK_CONFLICT",
                "IDEMPOTENCY_CONFLICT",
                "INCOMPATIBLE_ASSOCIATION_BLOCKED",
                "EVIDENCE_DRIVE_FILE_REQUIRED",
                "MULTI_DEVICE_SYNC_PENDING",
                "DEVICE_SESSION_OWNERSHIP_CONFLICT",
                "BACKEND_CAPABILITY_MISSING",
                "DUPLICATE_INVOICE",
                "IMPORT_SESSION_CONFLICT",
                "DEFINITIVE_SHORTAGE_ALREADY_RECORDED",
                "ZERO_CONFIRMATION_REQUIRED",
                "TOMBSTONE_DELETED",
                "EVIDENCE_PHOTO_REQUIRED",
                "EVIDENCE_ROW_CONFLICT",
            ).firstOrNull { code ->
                extractedMsg.contains(code, ignoreCase = true) || rawBody.contains(code, ignoreCase = true)
            }

            fun safeUiMsg(fallback: String): String {
                val candidate = extractedMsg.trim()
                if (candidate.isBlank()) return fallback
                return com.example.security.sanitizeTechnicalErrorText(candidate, fallback)
            }

            return when (statusCode) {
                540, 503 -> SupabaseException(
                    httpStatus = statusCode,
                    message = "El servicio estuvo en reposo temporal. Intenta de nuevo en unos segundos.",
                    isServerPaused = true,
                    category = SupabaseErrorCategory.SERVER_BUSY,
                    errorCode = structuredErrorCode,
                )
                429 -> SupabaseException(
                    httpStatus = statusCode,
                    message = if (isEmailRateLimit) {
                        safeUiMsg("Se alcanzó el límite temporal de envíos de acceso.")
                    } else {
                        "Se alcanzó temporalmente el límite de solicitudes. Tus capturas se guardan localmente para reintentar."
                    },
                    isRateLimited = true,
                    category = SupabaseErrorCategory.SERVER_BUSY,
                    errorCode = structuredErrorCode,
                )
                401 -> SupabaseException(
                    httpStatus = statusCode,
                    message = safeUiMsg("Tu sesión expiró o las credenciales son incorrectas."),
                    isAuthExpired = true,
                    category = SupabaseErrorCategory.EXPIRED_SESSION,
                    errorCode = structuredErrorCode,
                )
                403 -> {
                    val suspended = extractedMsg.contains("suspend", ignoreCase = true) ||
                        extractedMsg.contains("no operativa", ignoreCase = true) ||
                        extractedMsg.contains("inactiva", ignoreCase = true)
                    SupabaseException(
                        httpStatus = statusCode,
                        message = safeUiMsg("Acceso denegado: verifica que tu cuenta siga activa y autorizada."),
                        category = if (suspended) SupabaseErrorCategory.SUSPENDED_ACCOUNT else SupabaseErrorCategory.PERMISSION_DENIED,
                        errorCode = structuredErrorCode,
                    )
                }
                409 -> SupabaseException(
                    httpStatus = statusCode,
                    message = safeUiMsg("Otro usuario actualizó este registro al mismo tiempo. Refresca e intenta de nuevo."),
                    category = SupabaseErrorCategory.VERSION_CONFLICT,
                    errorCode = structuredErrorCode,
                )
                400, 422 -> SupabaseException(
                    httpStatus = statusCode,
                    message = safeUiMsg("No se pudo completar la operación con los datos actuales."),
                    isSchemaMissing = isSchemaMissing,
                    category = if (isSchemaMissing) SupabaseErrorCategory.SCHEMA_MISSING else SupabaseErrorCategory.VALIDATION_ERROR,
                    errorCode = structuredErrorCode,
                )
                404 -> SupabaseException(
                    httpStatus = statusCode,
                    message = if (isSchemaMissing) {
                        "La función solicitada requiere una actualización del servidor para completarse."
                    } else {
                        safeUiMsg("El servicio no está disponible temporalmente. Intenta de nuevo en unos momentos.")
                    },
                    isSchemaMissing = isSchemaMissing,
                    category = if (isSchemaMissing) SupabaseErrorCategory.SCHEMA_MISSING else SupabaseErrorCategory.SERVER_UNREACHABLE,
                    errorCode = structuredErrorCode ?: if (isSchemaMissing) "BACKEND_CAPABILITY_MISSING" else null,
                )
                else -> SupabaseException(
                    httpStatus = statusCode,
                    message = safeUiMsg("No se pudo completar la operación en el servidor."),
                    isSchemaMissing = isSchemaMissing,
                    category = if (statusCode >= 500) SupabaseErrorCategory.SERVER_UNREACHABLE else SupabaseErrorCategory.UNKNOWN,
                    errorCode = structuredErrorCode,
                )
            }
        }
    }
}
