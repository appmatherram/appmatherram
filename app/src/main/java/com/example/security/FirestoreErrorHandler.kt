package com.example.security

import android.util.Log
import com.example.data.remote.SupabaseException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

class QuotaCooldownException(
    message: String = "Cuota diaria de Firestore alcanzada temporalmente. Opera en modo borrador local.",
) : IllegalStateException(message)

object FirestoreQuotaGuard {
    private const val DEFAULT_COOLDOWN_MS = 5L * 60L * 1000L

    @Volatile
    private var cooldownUntilEpochMs: Long = 0L

    private val _isQuotaExhausted = MutableStateFlow(false)
    val isQuotaExhausted: StateFlow<Boolean> = _isQuotaExhausted.asStateFlow()

    fun isQuotaExhaustedError(error: Throwable?): Boolean {
        if (error == null) return false
        return generateSequence(error) { it.cause }.any { cause ->
            cause is QuotaCooldownException ||
                (cause is FirebaseFirestoreException && cause.code == FirebaseFirestoreException.Code.RESOURCE_EXHAUSTED) ||
                cause.message?.contains("RESOURCE_EXHAUSTED", ignoreCase = true) == true ||
                cause.message?.contains("Quota limit exceeded", ignoreCase = true) == true
        }
    }

    fun isTransientFirestoreError(error: Throwable?): Boolean {
        if (error == null) return false
        if (isQuotaExhaustedError(error)) return true
        return generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .any {
                it.code == FirebaseFirestoreException.Code.UNAVAILABLE ||
                    it.code == FirebaseFirestoreException.Code.DEADLINE_EXCEEDED
            }
    }

    fun isQuotaCooldownActive(nowMs: Long = System.currentTimeMillis()): Boolean {
        val active = nowMs < cooldownUntilEpochMs
        if (_isQuotaExhausted.value != active) {
            _isQuotaExhausted.value = active
        }
        return active
    }

    fun markQuotaExhausted(cooldownMs: Long = DEFAULT_COOLDOWN_MS) {
        val nextUntil = System.currentTimeMillis() + cooldownMs
        if (nextUntil > cooldownUntilEpochMs) {
            cooldownUntilEpochMs = nextUntil
        }
        _isQuotaExhausted.value = true
    }

    fun clearQuotaExhausted() {
        cooldownUntilEpochMs = 0L
        _isQuotaExhausted.value = false
    }
}

enum class OperationType(val value: String) {
    CREATE("create"),
    UPDATE("update"),
    DELETE("delete"),
    LIST("list"),
    GET("get"),
    WRITE("write"),
}

fun handleFirestoreError(
    exception: Throwable,
    operationType: OperationType,
    path: String?,
): String {
    val causes = generateSequence(exception) { it.cause }
    val rootError = causes.firstOrNull { it is FirebaseFirestoreException }
        ?: causes.firstOrNull { it !is CancellationException }
        ?: exception

    val auth = FirebaseAuth.getInstance()
    val currentUser = auth.currentUser

    val providerInfoList = currentUser?.providerData?.map { provider ->
        JSONObject().apply {
            put("providerId", provider.providerId)
            put("email", provider.email)
        }
    } ?: emptyList()

    val authInfoJson = JSONObject().apply {
        put("userId", currentUser?.uid)
        put("email", currentUser?.email)
        put("emailVerified", currentUser?.isEmailVerified)
        put("tenantId", currentUser?.tenantId)
        put("providerInfo", JSONArray(providerInfoList))
    }

    val errorInfoJson = JSONObject().apply {
        put("error", rootError.message ?: rootError.toString())
        put("operationType", operationType.value)
        put("path", path)
        put("authInfo", authInfoJson)
    }

    val jsonString = errorInfoJson.toString()
    if (FirestoreQuotaGuard.isQuotaExhaustedError(exception)) {
        val alreadyActive = FirestoreQuotaGuard.isQuotaCooldownActive()
        FirestoreQuotaGuard.markQuotaExhausted()
        if (!alreadyActive) {
            Log.w("FirestoreQuota", "Firestore daily quota exhausted ($operationType $path); switching to local draft fallback.")
        }
    } else {
        Log.e("FirestoreError", "Firestore Error: $jsonString")
    }
    return jsonString
}

/**
 * Traduce excepciones técnicas a mensajes operativos claros y amigables en español de México,
 * evitando mostrar errores internos (SQL, JS, RPC, nombres de migraciones o códigos internos).
 */
fun toUserFacingErrorMessage(error: Throwable, fallback: String): String {
    val supabaseError = generateSequence(error) { it.cause }
        .filterIsInstance<SupabaseException>()
        .firstOrNull()
    if (supabaseError != null) {
        if (supabaseError.isServerPaused) {
            return "El servicio estuvo en reposo unos segundos. Intenta nuevamente en un momento."
        }
        if (supabaseError.isRateLimited) {
            return "Se realizaron demasiadas solicitudes seguidas. Tus cambios locales siguen seguros; intenta en unos segundos."
        }
        if (supabaseError.isAuthExpired) {
            return "Tu sesión venció. Inicia sesión de nuevo para continuar."
        }
        if (supabaseError.isSchemaMissing) {
            return "El servicio está actualizando su información. Por ahora puedes seguir trabajando con lo guardado en este equipo."
        }
        return sanitizeTechnicalErrorText(supabaseError.message, fallback)
    }
    if (FirestoreQuotaGuard.isQuotaExhaustedError(error)) {
        return "Se alcanzó temporalmente el límite diario del servicio. Opera en borrador local y sincroniza después."
    }
    val firestoreError = generateSequence(error) { it.cause }
        .filterIsInstance<FirebaseFirestoreException>()
        .firstOrNull()
    return when (firestoreError?.code) {
        FirebaseFirestoreException.Code.PERMISSION_DENIED ->
            "Permiso denegado. Verifica que tu cuenta siga activa y cuente con el rol necesario."
        FirebaseFirestoreException.Code.UNAVAILABLE,
        FirebaseFirestoreException.Code.DEADLINE_EXCEEDED ->
            "Sin respuesta del servidor. Verifica tu conexión a internet e intenta de nuevo."
        FirebaseFirestoreException.Code.ABORTED ->
            "Otro empleado actualizó este registro al mismo tiempo. Revisa el estado actual e intenta nuevamente."
        FirebaseFirestoreException.Code.RESOURCE_EXHAUSTED ->
            "Se alcanzó temporalmente el límite del servicio. Tus datos locales se conservarán."
        else -> {
            val rawMsg = error.message.orEmpty()
            if (rawMsg.contains("PERMISSION_DENIED", ignoreCase = true)) {
                "Permiso denegado. Verifica que tu cuenta siga activa."
            } else {
                sanitizeTechnicalErrorText(rawMsg, fallback)
            }
        }
    }
}

fun sanitizeTechnicalErrorText(rawMessage: String?, fallback: String): String {
    val msg = rawMessage?.trim().orEmpty()
    if (msg.isBlank()) return fallback
    val lower = msg.lowercase()

    if (lower.contains("sin conexión") ||
        lower.contains("unable to resolve host") ||
        lower.contains("failed to connect") ||
        lower.contains("timeout") ||
        lower.contains("timed out") ||
        lower.contains("network error")
    ) {
        return "Sin conexión con el servidor. Los cambios se guardaron en este equipo."
    }

    val containsTechnicalLeaks = listOf(
        ".catch",
        "is not a function",
        "adminclient",
        "pgrst",
        "schema cache",
        "202612",
        "2026122",
        "evidence_storage_path",
        "column ",
        "relation ",
        "sqlstate",
        "postgres",
        "supabase",
        "edge function",
        "drive-proxy",
        "stack",
        "typeerror",
        "syntaxerror",
        "cannot read prop",
        "undefined is not",
        "jwt",
        "42p13",
        "42703",
        "22p02",
        "firestore",
        "sqlite",
        "exception:",
        "error del servidor (5",
    ).any { lower.contains(it) }

    if (containsTechnicalLeaks) {
        Log.w("ErrorSanitizer", "Ocultando detalle técnico al usuario: ${msg.take(240)}")
        return fallback
    }

    if (msg.length >= 180) {
        return fallback
    }

    return msg
}

