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
 * - Se conecta ÚNICAMENTE mientras el empleado está en INVOICE_DETAIL, COUNT_CAPTURE, RECEPTION_CLOSURE o SCANNER.
 * - Se desconecta inmediatamente al salir para conservar conexiones simultáneas (máx. 200 en plan Free) y batería.
 */
class SupabaseRealtimeClient(
    private val httpClient: SupabaseHttpClient,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wsMutex = Mutex()
    private val refCounter = AtomicInteger(1)
    private var webSocket: WebSocket? = null
    private var heartbeatJob: Job? = null
    @Volatile
    private var desiredInvoiceId: String? = null
    private var activeInvoiceId: String? = null

    private val _activeConnectionCount = MutableStateFlow(0)
    val activeConnectionCount: StateFlow<Int> = _activeConnectionCount.asStateFlow()

    private val _events = MutableSharedFlow<RealtimeTableChange>(extraBufferCapacity = 32)
    val events: SharedFlow<RealtimeTableChange> = _events.asSharedFlow()

    fun connectForInvoice(invoiceId: String) {
        if (!SupabaseConfig.isConfigured || invoiceId.isBlank()) return
        desiredInvoiceId = invoiceId
        scope.launch {
            wsMutex.withLock {
                if (desiredInvoiceId != invoiceId) return@withLock
                if (activeInvoiceId == invoiceId && webSocket != null) return@withLock
                closeSocketLocked()
                activeInvoiceId = invoiceId

                val token = runCatching { httpClient.requireValidAccessToken() }.getOrNull() ?: return@withLock
                if (desiredInvoiceId != invoiceId || activeInvoiceId != invoiceId) return@withLock

            val req = Request.Builder()
                .url(SupabaseConfig.realtimeWebSocketUrl())
                .build()

            val topic = "realtime:matherram_inv_$invoiceId"
            webSocket = httpClient.okHttpClient.newWebSocket(
                req,
                object : WebSocketListener() {
                    override fun onOpen(ws: WebSocket, response: Response) {
                        _activeConnectionCount.value = 1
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
                        val joinFrame = JSONObject().apply {
                            put("topic", topic)
                            put("event", "phx_join")
                            put("payload", joinPayload)
                            put("ref", refCounter.getAndIncrement().toString())
                        }
                        ws.send(joinFrame.toString())
                        startHeartbeat(ws)
                    }

                    override fun onMessage(ws: WebSocket, text: String) {
                        runCatching {
                            val frame = JSONObject(text)
                            val event = frame.optString("event", "")
                            if (event == "postgres_changes") {
                                val data = frame.optJSONObject("payload")?.optJSONObject("data") ?: return@runCatching
                                val table = data.optString("table", "")
                                val type = data.optString("type", "")
                                if (table.isNotBlank()) {
                                    _events.tryEmit(RealtimeTableChange(table, type, invoiceId))
                                }
                            }
                        }
                    }

                    override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                        Log.w(TAG, "Realtime socket failure: ${t.message}")
                        _activeConnectionCount.value = 0
                        heartbeatJob?.cancel()
                    }

                    override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                        _activeConnectionCount.value = 0
                        heartbeatJob?.cancel()
                    }
                },
            )
            }
        }
    }

    private fun startHeartbeat(ws: WebSocket) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(25_000L)
                val hb = JSONObject().apply {
                    put("topic", "phoenix")
                    put("event", "heartbeat")
                    put("payload", JSONObject())
                    put("ref", refCounter.getAndIncrement().toString())
                }
                val sent = runCatching { ws.send(hb.toString()) }.getOrDefault(false)
                if (!sent) break
            }
        }
    }

    private fun closeSocketLocked() {
        activeInvoiceId = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        webSocket?.close(1000, "screen_left")
        webSocket = null
        _activeConnectionCount.value = 0
    }

    fun disconnect() {
        desiredInvoiceId = null
        scope.launch {
            wsMutex.withLock {
                if (desiredInvoiceId == null) {
                    closeSocketLocked()
                }
            }
        }
    }
}
