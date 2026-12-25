package com.example.data.remote

import com.example.BuildConfig

enum class SupabaseErrorCategory {
    EXPIRED_SESSION,
    SUSPENDED_ACCOUNT,
    NO_NETWORK,
    SERVER_UNREACHABLE,
    PERMISSION_DENIED,
    VERSION_CONFLICT,
    SERVER_BUSY,
    VALIDATION_ERROR,
    SCHEMA_MISSING,
    BACKEND_CAPABILITY_MISSING,
    UNKNOWN,
}

class SupabaseException(
    val httpStatus: Int,
    override val message: String,
    val isServerPaused: Boolean = false,
    val isRateLimited: Boolean = false,
    val isAuthExpired: Boolean = false,
    val isSchemaMissing: Boolean = false,
    val category: SupabaseErrorCategory = SupabaseErrorCategory.UNKNOWN,
    val errorCode: String? = null,
) : IllegalStateException(message)

object SupabaseConfig {
    val baseUrl: String
        get() = runCatching { BuildConfig.SUPABASE_URL.trim().trimEnd('/') }.getOrDefault("")

    val anonKey: String
        get() = runCatching { BuildConfig.SUPABASE_ANON_KEY.trim() }.getOrDefault("")

    val isConfigured: Boolean
        get() = baseUrl.startsWith("https://") && anonKey.isNotBlank()

    fun hostDisplay(): String {
        if (!isConfigured) return "Sin configurar"
        return baseUrl.removePrefix("https://").substringBefore("/")
    }

    fun realtimeWebSocketUrl(): String {
        val wsBase = when {
            baseUrl.startsWith("https://") -> "wss://${baseUrl.removePrefix("https://")}"
            baseUrl.startsWith("http://") -> "ws://${baseUrl.removePrefix("http://")}"
            else -> baseUrl
        }
        return "$wsBase/realtime/v1/websocket?apikey=$anonKey&vsn=1.0.0"
    }
}
