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
 * Traduce excepciones técnicas de Firestore a mensajes operativos claros en español de México.
 */
fun toUserFacingErrorMessage(error: Throwable, fallback: String): String {
    val supabaseError = generateSequence(error) { it.cause }
        .filterIsInstance<SupabaseException>()
        .firstOrNull()
    if (supabaseError != null) {
        return supabaseError.message.ifBlank { fallback }
    }
    if (FirestoreQuotaGuard.isQuotaExhaustedError(error)) {
        return "Se alcanzó la cuota diaria de lecturas/escrituras de Firestore. Opera con borradores locales y sincroniza cuando se restablezca."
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
            "Se alcanzó la cuota diaria de lecturas/escrituras de Firestore. Usa borradores locales por hoy."
        else -> {
            val msg = error.message
            if (!msg.isNullOrBlank() && !msg.contains("PERMISSION_DENIED") && msg.length < 180) {
                msg
            } else {
                fallback
            }
        }
    }
}
