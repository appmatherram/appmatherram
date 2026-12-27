package com.example.data.remote

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "SupabaseRealtime"

data class RealtimeTableChange(
    val table: String,
    val eventType: String,
    val invoiceId: String,
)

/**
 * Cliente Phoenix WebSocket para Supabase Realtime estrictamente acotado:
 * - Se conecta ÚNICAMENTE mientras el empleado está en INVOICE_DETAIL, COUNT_CAPTURE, RECEPTION_CLOSURE o SCANNER
 *   y la aplicación está en primer plano.
 * - Verifica phx_reply, reconecta con espera progresiva renovando token y emite resyncSignals al recuperar conexión.
 * - Nunca suscribe la tabla products completa ni mantiene conexiones en segundo plano.
 */
class SupabaseRealtimeClient(
    private val httpClient: SupabaseHttpClient,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wsMutex = Mutex()
    private val refCounter = AtomicInteger(1)
    private val backoffScheduleMs = longArrayOf(2_000L, 5_000L, 12_000L, 30_000L)

    private var webSocket: WebSocket? = null
    private var heartbeatJob: Job? = null
    private var joinTimeoutJob: Job? = null
    private var reconnectJob: Job? = null
    private var reconnectAttempt = 0
    private var lastSocketAccessToken: String? = null

    @Volatile
    private var desiredInvoiceId: String? = null
    @Volatile
    private var appInForeground: Boolean = true
    private var activeInvoiceId: String? = null
    private var joinRef: String? = null
    private var subscriptionConfirmed = false
    private var hadDisconnectSinceJoin = false

    private val _activeConnectionCount = MutableStateFlow(0)
    val activeConnectionCount: StateFlow<Int> = _activeConnectionCount.asStateFlow()

    private val _events = MutableSharedFlow<RealtimeTableChange>(extraBufferCapacity = 32)
    val events: SharedFlow<RealtimeTableChange> = _events.asSharedFlow()

    private val _resyncSignals = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val resyncSignals: SharedFlow<String> = _resyncSignals.asSharedFlow()

    fun setAppInForeground(inForeground: Boolean) {
        if (appInForeground == inForeground) return
        appInForeground = inForeground
        val target = desiredInvoiceId
        if (!inForeground) {
            hadDisconnectSinceJoin = true
            reconnectJob?.cancel()
            scope.launch {
                wsMutex.withLock {
                    closeSocketLocked(reason = "app_backgrounded")
                }
            }
        } else {
            _resyncSignals.tryEmit(target ?: "*")
            if (!target.isNullOrBlank()) {
                reconnectAttempt = 0
                connectInternal(target)
            }
        }
    }

    fun connectForInvoice(invoiceId: String) {
        if (!SupabaseConfig.isConfigured || invoiceId.isBlank()) return
        val changedTarget = desiredInvoiceId != invoiceId
        desiredInvoiceId = invoiceId
        if (changedTarget) {
            reconnectAttempt = 0
            hadDisconnectSinceJoin = false
        }
        if (!appInForeground) return
        connectInternal(invoiceId)
    }

    private fun connectInternal(invoiceId: String) {
        reconnectJob?.cancel()
        scope.launch {
            wsMutex.withLock {
                if (desiredInvoiceId != invoiceId || !appInForeground) return@withLock
                if (activeInvoiceId == invoiceId && webSocket != null) return@withLock
                closeSocketLocked(reason = "retarget")

                val token = runCatching { httpClient.requireValidAccessToken() }.getOrNull()
                if (token.isNullOrBlank()) {
                    scheduleReconnectLocked(invoiceId)
                    return@withLock
                }
                if (desiredInvoiceId != invoiceId || !appInForeground) return@withLock

                activeInvoiceId = invoiceId
                subscriptionConfirmed = false
                val req = Request.Builder()
                    .url(SupabaseConfig.realtimeWebSocketUrl())
                    .build()

                val topic = "realtime:matherram_inv_$invoiceId"
                webSocket = httpClient.okHttpClient.newWebSocket(
                    req,
                    object : WebSocketListener() {
                        override fun onOpen(ws: WebSocket, response: Response) {
                            _activeConnectionCount.value = 1
                            lastSocketAccessToken = token
                            val postgresChanges = JSONArray().apply {
                                listOf(
                                    "invoices" to "id=eq.$invoiceId",
                                    "invoice_items" to "invoice_id=eq.$invoiceId",
                                    "reception_movements" to "invoice_id=eq.$invoiceId",
                                    "count_locks" to "invoice_id=eq.$invoiceId",
                                    "reception_participants" to "invoice_id=eq.$invoiceId",
                                    "incidents" to "invoice_id=eq.$invoiceId",
                                    "evidence_photos" to "invoice_id=eq.$invoiceId",
                                ).forEach { (table, filter) ->
                                    put(
                                        JSONObject().apply {
                                            put("event", "*")
                                            put("schema", "public")
                                            put("table", table)
                                            put("filter", filter)
                                        },
                                    )
                                }
                            }
                            val joinPayload = JSONObject().apply {
                                put("config", JSONObject().apply {
                                    put("broadcast", JSONObject().put("self", false))
                                    put("postgres_changes", postgresChanges)
                                })
                                put("access_token", token)
                            }
                            val ref = refCounter.getAndIncrement().toString()
                            joinRef = ref
                            val joinFrame = JSONObject().apply {
                                put("topic", topic)
                                put("event", "phx_join")
                                put("payload", joinPayload)
                                put("ref", ref)
                            }
                            ws.send(joinFrame.toString())
                            joinTimeoutJob?.cancel()
                            joinTimeoutJob = scope.launch {
                                delay(10_000L)
                                if (!subscriptionConfirmed && webSocket === ws && desiredInvoiceId == invoiceId && appInForeground) {
                                    Log.w(TAG, "Realtime join reply timed out for $invoiceId, reconnecting")
                                    handleUnexpectedDisconnect(ws, invoiceId)
                                }
                            }
                            startHeartbeat(ws, invoiceId, topic)
                        }

                        override fun onMessage(ws: WebSocket, text: String) {
                            runCatching {
                                val frame = JSONObject(text)
                                val event = frame.optString("event", "")
                                val ref = frame.optString("ref", "")
                                when (event) {
                                    "phx_reply" -> {
                                        val status = frame.optJSONObject("payload")?.optString("status", "")
                                        if (ref.isNotBlank() && ref == joinRef) {
                                            joinTimeoutJob?.cancel()
                                            joinTimeoutJob = null
                                            if (status == "ok") {
                                                subscriptionConfirmed = true
                                                reconnectAttempt = 0
                                                if (hadDisconnectSinceJoin) {
                                                    hadDisconnectSinceJoin = false
                                                    _resyncSignals.tryEmit(invoiceId)
                                                }
                                            } else {
                                                Log.w(TAG, "Realtime join rejected ($status), scheduling reconnect")
                                                handleUnexpectedDisconnect(ws, invoiceId)
                                            }
                                        }
                                    }
                                    "phx_error", "phx_close" -> {
                                        handleUnexpectedDisconnect(ws, invoiceId)
                                    }
                                    "postgres_changes" -> {
                                        val data = frame.optJSONObject("payload")?.optJSONObject("data") ?: return@runCatching
                                        val table = data.optString("table", "")
                                        val type = data.optString("type", "")
                                        if (table.isNotBlank()) {
                                            _events.tryEmit(RealtimeTableChange(table, type, invoiceId))
                                        }
                                    }
                                }
                            }
                        }

                        override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                            Log.w(TAG, "Realtime socket failure: ${t.message}")
                            handleUnexpectedDisconnect(ws, invoiceId)
                        }

                        override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                            if (code != 1000) {
                                handleUnexpectedDisconnect(ws, invoiceId)
                            } else {
                                _activeConnectionCount.value = 0
                                heartbeatJob?.cancel()
                            }
                        }
                    },
                )
            }
        }
    }

    private fun handleUnexpectedDisconnect(ws: WebSocket, invoiceId: String) {
        scope.launch {
            wsMutex.withLock {
                if (webSocket === ws) {
                    webSocket = null
                    activeInvoiceId = null
                    lastSocketAccessToken = null
                    subscriptionConfirmed = false
                    _activeConnectionCount.value = 0
                    joinTimeoutJob?.cancel()
                    joinTimeoutJob = null
                    heartbeatJob?.cancel()
                    heartbeatJob = null
                    if (desiredInvoiceId == invoiceId && appInForeground) {
                        hadDisconnectSinceJoin = true
                        scheduleReconnectLocked(invoiceId)
                    }
                }
            }
        }
    }

    private fun scheduleReconnectLocked(invoiceId: String) {
        if (desiredInvoiceId != invoiceId || !appInForeground) return
        val delayMs = backoffScheduleMs[reconnectAttempt.coerceAtMost(backoffScheduleMs.lastIndex)]
        reconnectAttempt++
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(delayMs)
            if (desiredInvoiceId == invoiceId && appInForeground) {
                connectInternal(invoiceId)
            }
        }
    }

    private fun startHeartbeat(ws: WebSocket, invoiceId: String, topic: String) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(25_000L)
                val freshToken = runCatching { httpClient.requireValidAccessToken() }.getOrNull()
                if (!freshToken.isNullOrBlank() && freshToken != lastSocketAccessToken) {
                    val authFrame = JSONObject().apply {
                        put("topic", topic)
                        put("event", "access_token")
                        put("payload", JSONObject().put("access_token", freshToken))
                        put("ref", refCounter.getAndIncrement().toString())
                    }
                    if (runCatching { ws.send(authFrame.toString()) }.getOrDefault(false)) {
                        lastSocketAccessToken = freshToken
                    } else {
                        handleUnexpectedDisconnect(ws, invoiceId)
                        break
                    }
                }
                val hb = JSONObject().apply {
                    put("topic", "phoenix")
                    put("event", "heartbeat")
                    put("payload", JSONObject())
                    put("ref", refCounter.getAndIncrement().toString())
                }
                val sent = runCatching { ws.send(hb.toString()) }.getOrDefault(false)
                if (!sent) {
                    handleUnexpectedDisconnect(ws, invoiceId)
                    break
                }
            }
        }
    }

    private fun closeSocketLocked(reason: String = "screen_left") {
        activeInvoiceId = null
        joinRef = null
        lastSocketAccessToken = null
        subscriptionConfirmed = false
        joinTimeoutJob?.cancel()
        joinTimeoutJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        webSocket?.close(1000, reason)
        webSocket = null
        _activeConnectionCount.value = 0
    }

    fun disconnect() {
        desiredInvoiceId = null
        hadDisconnectSinceJoin = false
        reconnectAttempt = 0
        reconnectJob?.cancel()
        reconnectJob = null
        scope.launch {
            wsMutex.withLock {
                if (desiredInvoiceId == null) {
                    closeSocketLocked(reason = "screen_left")
                }
            }
        }
    }
}
