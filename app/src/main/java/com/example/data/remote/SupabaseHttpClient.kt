package com.example.data.remote

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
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
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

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

    private fun loadPersistedSession(): SupabaseAuthSession? {
        val uid = prefs.getString("user_id", null)?.takeIf { it.isNotBlank() } ?: return null
        val access = prefs.getString("access_token", null)?.takeIf { it.isNotBlank() } ?: return null
        val refresh = prefs.getString("refresh_token", null)?.takeIf { it.isNotBlank() } ?: return null
        val email = prefs.getString("email", "") ?: ""
        val exp = prefs.getLong("expires_at_sec", 0L)
        return SupabaseAuthSession(uid, email, access, refresh, exp)
    }

    private fun saveSession(session: SupabaseAuthSession?) {
        _session.value = session
        prefs.edit().apply {
            if (session == null) {
                clear()
            } else {
                putString("user_id", session.userId)
                putString("email", session.email)
                putString("access_token", session.accessToken)
                putString("refresh_token", session.refreshToken)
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
                    .url("${SupabaseConfig.baseUrl}/auth/v1/user")
                    .put(body.toRequestBody(JSON_MEDIA))
                    .header("apikey", SupabaseConfig.anonKey)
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
            val token = _session.value?.accessToken
            if (!token.isNullOrBlank() && SupabaseConfig.isConfigured) {
                runCatching {
                    val req = Request.Builder()
                        .url("${SupabaseConfig.baseUrl}/auth/v1/logout")
                        .post("{}".toRequestBody(JSON_MEDIA))
                        .header("apikey", SupabaseConfig.anonKey)
                        .header("Authorization", "Bearer $token")
                        .build()
                    okHttpClient.newCall(req).execute().close()
                }
            }
            saveSession(null)
        }
    }

    suspend fun requireValidAccessToken(): String {
        ensureConfigured()
        val current = _session.value
            ?: throw SupabaseException(401, "No hay sesión activa en MATHERRAM.", isAuthExpired = true)
        if (!current.isNearExpiry()) {
            return current.accessToken
        }
        return refreshMutex.withLock {
            val latest = _session.value ?: current
            if (!latest.isNearExpiry()) return@withLock latest.accessToken
            val refreshedJson = executeAuthRequest(
                "/auth/v1/token?grant_type=refresh_token",
                JSONObject().apply { put("refresh_token", latest.refreshToken) }.toString(),
            )
            val updated = parseAuthSession(refreshedJson)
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
            throw SupabaseException(0, "Sin conexión con el servidor MATHERRAM. Puedes continuar con tu caché local.")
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
                message = "Supabase Auth requiere confirmación de correo. Desactiva 'Confirm email' en Authentication -> Providers -> Email.",
            )
        }
        if (access.isBlank() || userId.isBlank()) {
            throw SupabaseException(500, "Respuesta de autenticación incompleta del servidor.")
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
            throw SupabaseException(0, "Supabase no está configurado todavía en este compilado.")
        }
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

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
                    rawBody.contains("Could not find the function", ignoreCase = true)
                )) || (statusCode == 400 && rawBody.contains("42703", ignoreCase = true))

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
                        "Supabase alcanzó el límite de correos de confirmación (2/hora). Desactiva 'Confirm email' en Authentication -> Providers -> Email o registra el usuario desde Cuenta y equipo (Admin)."
                    rawErr.contains("already registered", ignoreCase = true) ||
                        errCode == "user_already_exists" ->
                        "Este usuario ya está registrado en el sistema."
                    errCode == "email_provider_disabled" ||
                        rawErr.contains("Email logins are disabled", ignoreCase = true) ||
                        rawErr.contains("Email signups are disabled", ignoreCase = true) ||
                        errCode == "signup_disabled" ->
                        "El proveedor Email está desactivado en Supabase Auth. Activa 'Enable Email provider' (y mantén apagado 'Confirm email') en Authentication -> Sign In / Providers -> Email."
                    else -> rawErr
                }
            }.getOrDefault("").ifBlank {
                val plain = rawBody.trim()
                if (plain.isNotBlank() && !plain.startsWith("<")) plain.take(160) else ""
            }

            return when (statusCode) {
                540, 503 -> SupabaseException(
                    httpStatus = statusCode,
                    message = "El servidor estuvo inactivo y se encuentra en pausa temporal (Supabase Free). Reactívalo o intenta en unos segundos.",
                    isServerPaused = true,
                )
                429 -> SupabaseException(
                    httpStatus = statusCode,
                    message = if (isEmailRateLimit) {
                        extractedMsg
                    } else {
                        "Se alcanzó temporalmente el límite de solicitudes. Tus capturas se guardan localmente para reintentar."
                    },
                    isRateLimited = true,
                )
                401 -> SupabaseException(
                    httpStatus = statusCode,
                    message = extractedMsg.ifBlank { "Tu sesión expiró o las credenciales son incorrectas." },
                    isAuthExpired = true,
                )
                403 -> SupabaseException(
                    httpStatus = statusCode,
                    message = extractedMsg.ifBlank { "Acceso denegado: verifica que tu cuenta siga activa y autorizada." },
                )
                404 -> SupabaseException(
                    httpStatus = statusCode,
                    message = if (isSchemaMissing) {
                        "Falta desplegar en Supabase la migración '202612220001_tasks_announcements_and_drive_protection.sql' para sincronizar en la nube."
                    } else {
                        extractedMsg.ifBlank { "Servicio o función no encontrada en Supabase (404). Verifica el despliegue de Edge Functions." }
                    },
                    isSchemaMissing = isSchemaMissing,
                )
                else -> SupabaseException(
                    httpStatus = statusCode,
                    message = extractedMsg.ifBlank { "Error del servidor ($statusCode)." },
                    isSchemaMissing = isSchemaMissing,
                )
            }
        }
    }
}
