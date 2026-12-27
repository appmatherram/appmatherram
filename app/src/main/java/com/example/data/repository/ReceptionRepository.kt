package com.example.data.repository

import android.content.Context
import com.example.R
import com.example.data.local.CatalogLocalCache
import com.example.data.local.LocalPreferencesStore
import com.example.data.media.EvidencePhotoManager
import com.example.data.remote.GoogleDriveEdgeClient
import com.example.data.remote.SupabaseConfig
import com.example.data.remote.SupabaseException
import com.example.data.remote.SupabaseHttpClient
import com.example.data.remote.SupabaseMappers.toAuditLog
import com.example.data.remote.SupabaseMappers.toBarcodeMapping
import com.example.data.remote.SupabaseMappers.toCountLock
import com.example.data.remote.SupabaseMappers.toCountRecordFromMovement
import com.example.data.remote.SupabaseMappers.toEvidencePhotoRecord
import com.example.data.remote.SupabaseMappers.toIncident
import com.example.data.remote.SupabaseMappers.toInvoice
import com.example.data.remote.SupabaseMappers.toInvoiceItem
import com.example.data.remote.SupabaseMappers.toPhysicalLotReservation
import com.example.data.remote.SupabaseMappers.toReceptionMovement
import com.example.data.remote.SupabaseMappers.toReceptionParticipant
import com.example.data.remote.SupabaseMappers.toUserAccount
import com.example.data.remote.SupabaseRealtimeClient
import com.example.data.sync.OfflineSyncWorker
import com.example.data.sync.PendingSyncOp
import com.example.data.sync.SyncOpType
import com.example.domain.catalog.CodeInterpreter
import com.example.domain.catalog.WarehouseCatalog
import com.example.domain.model.AuditLog
import com.example.domain.model.BarcodeMapping
import com.example.domain.model.CountLock
import com.example.domain.model.CountRecord
import com.example.domain.model.DEFAULT_LOCK_DURATION_SECONDS
import com.example.domain.model.EvidencePhotoRecord
import com.example.domain.model.ExtractedInvoiceDraft
import com.example.domain.model.Incident
import com.example.domain.model.Invoice
import com.example.domain.model.InvoiceItem
import com.example.domain.model.InvoiceSourceType
import com.example.domain.model.InvoiceStatus
import com.example.domain.model.ItemCountStatus
import com.example.domain.model.LocalStorageAllocationDraft
import com.example.domain.model.MATHERRAM_ORG_ID
import com.example.domain.model.NotificationType
import com.example.domain.model.ParticipantStatus
import com.example.domain.model.PhysicalLotReservation
import com.example.domain.model.ProductAssociationStatus
import com.example.domain.model.ReceptionCalculator
import com.example.domain.model.ReceptionMovement
import com.example.domain.model.ReceptionParticipant
import com.example.domain.model.ShortageFinalizationResult
import com.example.domain.model.UserAccount
import com.example.domain.model.UserRole
import com.example.domain.model.UserStatus
import com.example.domain.model.WarehouseStorageAllocation
import com.example.security.FirestoreDiagnostics
import com.example.security.FirestoreQuotaGuard
import com.example.security.OperationType
import com.example.security.QuotaCooldownException
import com.example.security.handleFirestoreError
import com.google.firebase.Firebase
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.math.abs

class PendingSyncQueuedException(message: String) : IllegalStateException(message)

class ItemLockedByOtherException(val lockedByName: String) :
    IllegalStateException("Este producto o caja está siendo revisado por $lockedByName")

class ItemLockedByOtherSessionException(
    val lockedByName: String,
    val otherSessionId: String,
) : IllegalStateException("Esta partida está abierta en otro dispositivo de tu misma cuenta.")

class ItemAlreadyCountedException(val countedByName: String) :
    IllegalStateException("Este producto ya fue marcado como completo por $countedByName.")

class DuplicateLotException(val lotLabel: String, val ownerName: String) :
    IllegalStateException("La caja o lote \"$lotLabel\" ya fue registrada por $ownerName en esta factura.")

data class DuplicateInvoiceMatch(
    val existingInvoice: Invoice,
    val matchReason: String,
    val status: String = "CONFIRMED_DUPLICATE",
    val isCancelledHistory: Boolean = false,
)

data class PagedResult<T>(
    val items: List<T>,
    val lastSnapshot: DocumentSnapshot?,
    val hasMore: Boolean,
    val nextOffset: Int? = null,
)

class ReceptionRepository(
    internal val db: FirebaseFirestore,
    internal val auth: FirebaseAuth = Firebase.auth,
    internal val appContext: Context? = null,
    internal val realtimeClient: SupabaseRealtimeClient? = null,
    internal val httpClientOverride: SupabaseHttpClient? = null,
) {
    constructor(context: Context, realtimeClient: SupabaseRealtimeClient? = null) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id),
        ),
        appContext = context.applicationContext,
        realtimeClient = realtimeClient,
    )

    internal val useSupabase: Boolean
        get() = httpClientOverride != null || (SupabaseConfig.isConfigured && appContext != null)

    internal fun supabaseHttp(): SupabaseHttpClient =
        httpClientOverride ?: SupabaseHttpClient.getInstance(requireNotNull(appContext))

    internal fun localCache(): CatalogLocalCache? =
        appContext?.let { CatalogLocalCache.getInstance(it) }

    private val localMutationSignal = MutableSharedFlow<String>(extraBufferCapacity = 32)

    internal fun notifyLocalMutation(table: String) {
        localMutationSignal.tryEmit(table)
    }

    internal fun requireUserId(): String =
        if (useSupabase) {
            supabaseHttp().currentUserId
                ?: throw IllegalStateException("Debes iniciar sesión antes de operar.")
        } else {
            auth.currentUser?.uid
                ?: throw IllegalStateException("Debes iniciar sesión antes de operar.")
        }

    internal fun <T> observeViaRealtimeAndPoll(
        tables: Set<String>,
        invoiceId: String? = null,
        pollIntervalMs: Long = 20_000L,
        fetcher: suspend () -> T,
    ): Flow<T> = flow {
        requireUserId()
        emit(withContext(Dispatchers.IO) { fetcher() })
        coroutineScope {
            val triggerChannel = Channel<Unit>(Channel.CONFLATED)
            realtimeClient?.events?.let { events ->
                launch {
                    events.collect { ev ->
                        if ((invoiceId == null || ev.invoiceId == invoiceId) && ev.table in tables) {
                            triggerChannel.trySend(Unit)
                        }
                    }
                }
            }
            realtimeClient?.resyncSignals?.let { resyncs ->
                launch {
                    resyncs.collect { targetId ->
                        if (targetId == "*" || invoiceId == null || targetId == invoiceId) {
                            triggerChannel.trySend(Unit)
                        }
                    }
                }
            }
            launch {
                localMutationSignal.collect { tbl ->
                    if (tbl == "*" || tbl in tables) {
                        triggerChannel.trySend(Unit)
                    }
                }
            }
            if (pollIntervalMs > 0L) {
                launch {
                    while (isActive) {
                        val activeWsCount = realtimeClient?.activeConnectionCount?.value ?: 0
                        val waitMs = if (invoiceId != null && activeWsCount > 0) {
                            maxOf(pollIntervalMs, 45_000L)
                        } else {
                            pollIntervalMs.coerceAtLeast(5_000L)
                        }
                        delay(waitMs)
                        triggerChannel.trySend(Unit)
                    }
                }
            }
            for (signal in triggerChannel) {
                val next = runCatching { withContext(Dispatchers.IO) { fetcher() } }.getOrNull()
                if (next != null) {
                    emit(next)
                }
            }
        }
    }

    // --- REALTIME OBSERVERS ---

    fun observeInvoices(): Flow<List<Invoice>> {
        if (useSupabase) {
            return observeViaRealtimeAndPoll(tables = setOf("invoices"), pollIntervalMs = 25_000L) {
                val arr = supabaseHttp().restGet(
                    "invoices",
                    mapOf(
                        "organization_id" to "eq.$MATHERRAM_ORG_ID",
                        "order" to "created_at.desc",
                        "limit" to "60",
                    ),
                )
                List(arr.length()) { arr.optJSONObject(it).toInvoice() }
            }
        }
        return flow {
            val uid = requireUserId()
            val token = FirestoreDiagnostics.registerListener("invoices")
            emitAll(
            db.collection("invoices")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .limit(60)
                .snapshots()
                .map { snap ->
                    if (!snap.metadata.isFromCache) {
                        FirestoreDiagnostics.recordListenerEmission("invoices", snap.size())
                    }
                    snap.toObjects(Invoice::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .sortedByDescending { it.createdAt ?: Timestamp(0, 0) }
                }
                .onCompletion { FirestoreDiagnostics.unregisterListener(token) }
                .catch { error ->
                    val firestoreError = unwrapFirestoreError(error)
                    if (firestoreError == null && error is CancellationException) throw error
                    if (auth.currentUser?.uid == uid) {
                        handleFirestoreError(firestoreError ?: error, OperationType.LIST, "invoices")
                    }
                    throw error
                },
            )
        }
    }

    suspend fun fetchInvoicesPage(
        statusFilter: String = "ALL",
        searchQuery: String = "",
        dateFromIso: String? = null,
        dateToIso: String? = null,
        limit: Int = 60,
        offset: Int = 0,
    ): Result<Pair<List<Invoice>, Boolean>> {
        val safeLimit = limit.coerceIn(1, 200)
        val safeOffset = offset.coerceAtLeast(0)
        if (!useSupabase) {
            return Result.success(emptyList<Invoice>() to false)
        }
        return try {
            requireUserId()
            val http = supabaseHttp()
            val raw = try {
                http.rpc(
                    "fn_list_invoices_page",
                    JSONObject().apply {
                        put("p_status", statusFilter.ifBlank { "ALL" })
                        put("p_search", searchQuery.trim())
                        if (!dateFromIso.isNullOrBlank()) put("p_date_from", dateFromIso)
                        if (!dateToIso.isNullOrBlank()) put("p_date_to", dateToIso)
                        put("p_limit", safeLimit)
                        put("p_offset", safeOffset)
                    },
                )
            } catch (err: SupabaseException) {
                if (!err.isSchemaMissing) throw err
                val arr = http.restGet(
                    "invoices",
                    mapOf(
                        "organization_id" to "eq.$MATHERRAM_ORG_ID",
                        "order" to "created_at.desc",
                        "limit" to safeLimit.toString(),
                        "offset" to safeOffset.toString(),
                    ),
                )
                val fallbackList = List(arr.length()) { arr.optJSONObject(it).toInvoice() }
                return Result.success(fallbackList to (fallbackList.size >= safeLimit))
            }
            val obj = JSONObject(raw)
            val arr = obj.optJSONArray("items") ?: JSONArray()
            val list = List(arr.length()) { arr.optJSONObject(it).toInvoice() }
            val hasMore = if (obj.has("has_more")) obj.optBoolean("has_more", false) else list.size >= safeLimit
            Result.success(list to hasMore)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun observeInvoice(invoiceId: String): Flow<Invoice?> {
        if (useSupabase) {
            return observeViaRealtimeAndPoll(
                tables = setOf("invoices"),
                invoiceId = invoiceId,
                pollIntervalMs = 20_000L,
            ) {
                val arr = supabaseHttp().restGet("invoices", mapOf("id" to "eq.$invoiceId", "limit" to "1"))
                if (arr.length() > 0) arr.optJSONObject(0).toInvoice() else null
            }
        }
        return flow {
            val uid = requireUserId()
            val path = "invoices/$invoiceId"
            val token = FirestoreDiagnostics.registerListener("invoiceDetail")
            emitAll(
            db.collection("invoices").document(invoiceId)
                .snapshots()
                .map { snap ->
                    if (!snap.metadata.isFromCache) {
                        FirestoreDiagnostics.recordListenerEmission("invoiceDetail", if (snap.exists()) 1 else 0)
                    }
                    if (snap.exists()) {
                        snap.toObject(Invoice::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                    } else null
                }
                .onCompletion { FirestoreDiagnostics.unregisterListener(token) }
                .catch { error ->
                    val firestoreError = unwrapFirestoreError(error)
                    if (firestoreError == null && error is CancellationException) throw error
                    if (auth.currentUser?.uid == uid) {
                        handleFirestoreError(firestoreError ?: error, OperationType.GET, path)
                    }
                    throw error
                },
            )
        }
    }

    fun observeInvoiceItems(invoiceId: String): Flow<List<InvoiceItem>> {
        if (useSupabase) {
            return observeViaRealtimeAndPoll(
                tables = setOf("invoice_items"),
                invoiceId = invoiceId,
                pollIntervalMs = 20_000L,
            ) {
                val arr = supabaseHttp().restGet(
                    "invoice_items",
                    mapOf(
                        "invoice_id" to "eq.$invoiceId",
                        "order" to "line_number.asc",
                    ),
                )
                List(arr.length()) { arr.optJSONObject(it).toInvoiceItem() }
            }
        }
        return flow {
            val uid = requireUserId()
            val path = "invoices/$invoiceId/items"
            val token = FirestoreDiagnostics.registerListener("invoiceItems")
            emitAll(
            db.collection("invoices").document(invoiceId).collection("items")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .snapshots()
                .map { snap ->
                    if (!snap.metadata.isFromCache) {
                        FirestoreDiagnostics.recordListenerEmission("invoiceItems", snap.size())
                    }
                    snap.toObjects(InvoiceItem::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .sortedBy { it.lineNumber }
                }
                .onCompletion { FirestoreDiagnostics.unregisterListener(token) }
                .catch { error ->
                    val firestoreError = unwrapFirestoreError(error)
                    if (firestoreError == null && error is CancellationException) throw error
                    if (auth.currentUser?.uid == uid) {
                        handleFirestoreError(firestoreError ?: error, OperationType.LIST, path)
                    }
                    throw error
                },
            )
        }
    }

    fun observeInvoiceMovements(invoiceId: String): Flow<List<ReceptionMovement>> {
        if (useSupabase) {
            return observeViaRealtimeAndPoll(
                tables = setOf("reception_movements"),
                invoiceId = invoiceId,
                pollIntervalMs = 20_000L,
            ) {
                val arr = supabaseHttp().restGet(
                    "reception_movements",
                    mapOf(
                        "invoice_id" to "eq.$invoiceId",
                        "order" to "created_at.desc",
                    ),
                )
                List(arr.length()) { arr.optJSONObject(it).toReceptionMovement() }
            }
        }
        return flow {
            val uid = requireUserId()
            val path = "invoices/$invoiceId/movements"
            val token = FirestoreDiagnostics.registerListener("invoiceMovements")
            emitAll(
            db.collection("invoices").document(invoiceId).collection("movements")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .snapshots()
                .map { snap ->
                    if (!snap.metadata.isFromCache) {
                        FirestoreDiagnostics.recordListenerEmission("invoiceMovements", snap.size())
                    }
                    snap.toObjects(ReceptionMovement::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .sortedByDescending { it.createdAt ?: Timestamp(0, 0) }
                }
                .onCompletion { FirestoreDiagnostics.unregisterListener(token) }
                .catch { error ->
                    val firestoreError = unwrapFirestoreError(error)
                    if (firestoreError == null && error is CancellationException) throw error
                    if (auth.currentUser?.uid == uid) {
                        handleFirestoreError(firestoreError ?: error, OperationType.LIST, path)
                    }
                    throw error
                },
            )
        }
    }

    fun observeInvoiceParticipants(invoiceId: String): Flow<List<ReceptionParticipant>> {
        if (useSupabase) {
            return observeViaRealtimeAndPoll(
                tables = setOf("reception_participants"),
                invoiceId = invoiceId,
                pollIntervalMs = 20_000L,
            ) {
                val arr = supabaseHttp().restGet(
                    "reception_participants",
                    mapOf(
                        "invoice_id" to "eq.$invoiceId",
                        "order" to "display_name.asc",
                    ),
                )
                List(arr.length()) { arr.optJSONObject(it).toReceptionParticipant() }
            }
        }
        return flow {
            val uid = requireUserId()
            val path = "invoices/$invoiceId/participants"
            val token = FirestoreDiagnostics.registerListener("invoiceParticipants")
            emitAll(
            db.collection("invoices").document(invoiceId).collection("participants")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .snapshots()
                .map { snap ->
                    if (!snap.metadata.isFromCache) {
                        FirestoreDiagnostics.recordListenerEmission("invoiceParticipants", snap.size())
                    }
                    snap.toObjects(ReceptionParticipant::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .sortedBy { it.displayName }
                }
                .onCompletion { FirestoreDiagnostics.unregisterListener(token) }
                .catch { error ->
                    val firestoreError = unwrapFirestoreError(error)
                    if (firestoreError == null && error is CancellationException) throw error
                    if (auth.currentUser?.uid == uid) {
                        handleFirestoreError(firestoreError ?: error, OperationType.LIST, path)
                    }
                    throw error
                },
            )
        }
    }

    fun observePhysicalLots(invoiceId: String): Flow<List<PhysicalLotReservation>> {
        if (useSupabase) {
            return observeViaRealtimeAndPoll(
                tables = setOf("physical_lot_reservations", "reception_movements"),
                invoiceId = invoiceId,
                pollIntervalMs = 20_000L,
            ) {
                val arr = supabaseHttp().restGet(
                    "physical_lot_reservations",
                    mapOf("invoice_id" to "eq.$invoiceId"),
                )
                List(arr.length()) { arr.optJSONObject(it).toPhysicalLotReservation() }
            }
        }
        return flow {
            val uid = requireUserId()
            val path = "invoices/$invoiceId/physicalLots"
            val token = FirestoreDiagnostics.registerListener("physicalLots")
            emitAll(
            db.collection("invoices").document(invoiceId).collection("physicalLots")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .snapshots()
                .map { snap ->
                    if (!snap.metadata.isFromCache) {
                        FirestoreDiagnostics.recordListenerEmission("physicalLots", snap.size())
                    }
                    snap.toObjects(PhysicalLotReservation::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                }
                .onCompletion { FirestoreDiagnostics.unregisterListener(token) }
                .catch { error ->
                    val firestoreError = unwrapFirestoreError(error)
                    if (firestoreError == null && error is CancellationException) throw error
                    if (auth.currentUser?.uid == uid) {
                        handleFirestoreError(firestoreError ?: error, OperationType.LIST, path)
                    }
                    throw error
                },
            )
        }
    }

    fun observeEvidencePhotosForInvoice(invoiceId: String): Flow<List<EvidencePhotoRecord>> {
        if (useSupabase) {
            return observeViaRealtimeAndPoll(
                tables = setOf("evidence_photos"),
                invoiceId = invoiceId,
                pollIntervalMs = 20_000L,
            ) {
                val arr = supabaseHttp().restGet(
                    "evidence_photos",
                    mapOf(
                        "invoice_id" to "eq.$invoiceId",
                        "order" to "created_at.desc",
                    ),
                )
                List(arr.length()) { arr.optJSONObject(it).toEvidencePhotoRecord() }
            }
        }
        return flow {
            val uid = requireUserId()
            val token = FirestoreDiagnostics.registerListener("evidencePhotos")
            emitAll(
            db.collection("evidencePhotos")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .whereEqualTo("invoiceId", invoiceId)
                .snapshots()
                .map { snap ->
                    if (!snap.metadata.isFromCache) {
                        FirestoreDiagnostics.recordListenerEmission("evidencePhotos", snap.size())
                    }
                    snap.toObjects(EvidencePhotoRecord::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .sortedByDescending { it.createdAt ?: Timestamp(0, 0) }
                }
                .onCompletion { FirestoreDiagnostics.unregisterListener(token) }
                .catch { error ->
                    val firestoreError = unwrapFirestoreError(error)
                    if (firestoreError == null && error is CancellationException) throw error
                    if (auth.currentUser?.uid == uid) {
                        handleFirestoreError(firestoreError ?: error, OperationType.LIST, "evidencePhotos")
                    }
                    throw error
                },
            )
        }
    }

    fun observeCountLocks(invoiceId: String): Flow<List<CountLock>> {
        if (useSupabase) {
            return observeViaRealtimeAndPoll(
                tables = setOf("count_locks"),
                invoiceId = invoiceId,
                pollIntervalMs = 20_000L,
            ) {
                val arr = supabaseHttp().restGet(
                    "count_locks",
                    mapOf("invoice_id" to "eq.$invoiceId"),
                )
                List(arr.length()) { arr.optJSONObject(it).toCountLock() }
            }
        }
        return flow {
            val uid = requireUserId()
            val path = "invoices/$invoiceId/locks"
            val token = FirestoreDiagnostics.registerListener("countLocks")
            emitAll(
            db.collection("invoices").document(invoiceId).collection("locks")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .snapshots()
                .map { snap ->
                    if (!snap.metadata.isFromCache) {
                        FirestoreDiagnostics.recordListenerEmission("countLocks", snap.size())
                    }
                    snap.toObjects(CountLock::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                }
                .onCompletion { FirestoreDiagnostics.unregisterListener(token) }
                .catch { error ->
                    val firestoreError = unwrapFirestoreError(error)
                    if (firestoreError == null && error is CancellationException) throw error
                    if (auth.currentUser?.uid == uid) {
                        handleFirestoreError(firestoreError ?: error, OperationType.LIST, path)
                    }
                    throw error
                },
            )
        }
    }

    // --- PAGINATED ONE-TIME FETCHERS (REPORTS, INCIDENTS, AUDIT, BARCODES) ---

    suspend fun fetchOpenIncidentsSummary(limitCount: Long = 25L): Result<List<Incident>> {
        if (useSupabase) {
            return try {
                requireUserId()
                val arr = supabaseHttp().restGet(
                    "incidents",
                    mapOf(
                        "organization_id" to "eq.$MATHERRAM_ORG_ID",
                        "order" to "created_at.desc",
                        "limit" to limitCount.toString(),
                    ),
                )
                Result.success(List(arr.length()) { arr.optJSONObject(it).toIncident() })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
        return try {
            requireUserId()
            val snap = db.collection("incidents")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .limit(limitCount)
                .get()
                .await()
            FirestoreDiagnostics.recordQueryRead("incidents_summary_get", snap.size())
            Result.success(
                snap.toObjects(Incident::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, "incidents")
            Result.failure(e)
        }
    }

    suspend fun fetchIncidentsPage(
        lastDoc: DocumentSnapshot? = null,
        pageSize: Long = 30L,
        offset: Int = 0,
    ): Result<PagedResult<Incident>> {
        if (useSupabase) {
            return try {
                requireUserId()
                val arr = supabaseHttp().restGet(
                    "incidents",
                    mapOf(
                        "organization_id" to "eq.$MATHERRAM_ORG_ID",
                        "order" to "created_at.desc",
                        "limit" to pageSize.toString(),
                        "offset" to offset.coerceAtLeast(0).toString(),
                    ),
                )
                val items = List(arr.length()) { arr.optJSONObject(it).toIncident() }
                Result.success(
                    PagedResult(
                        items = items,
                        lastSnapshot = null,
                        hasMore = items.size >= pageSize.toInt(),
                        nextOffset = offset.coerceAtLeast(0) + items.size,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
        return try {
            requireUserId()
            var q = db.collection("incidents")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .limit(pageSize)
            if (lastDoc != null) q = q.startAfter(lastDoc)
            val snap = q.get().await()
            FirestoreDiagnostics.recordQueryRead("incidents_page_get", snap.size())
            val items = snap.toObjects(Incident::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            Result.success(
                PagedResult(
                    items = items,
                    lastSnapshot = snap.documents.lastOrNull(),
                    hasMore = snap.size() >= pageSize.toInt(),
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, "incidents")
            Result.failure(e)
        }
    }

    suspend fun fetchCountRecordsPage(
        lastDoc: DocumentSnapshot? = null,
        pageSize: Long = 30L,
        employeeUidFilter: String? = null,
        offset: Int = 0,
    ): Result<PagedResult<CountRecord>> {
        if (useSupabase) {
            return try {
                requireUserId()
                val params = linkedMapOf(
                    "organization_id" to "eq.$MATHERRAM_ORG_ID",
                    "order" to "created_at.desc",
                    "limit" to pageSize.toString(),
                    "offset" to offset.coerceAtLeast(0).toString(),
                )
                if (!employeeUidFilter.isNullOrBlank()) {
                    params["employee_uid"] = "eq.$employeeUidFilter"
                }
                val arr = supabaseHttp().restGet("reception_movements", params)
                val items = List(arr.length()) { arr.optJSONObject(it).toCountRecordFromMovement() }
                Result.success(
                    PagedResult(
                        items = items,
                        lastSnapshot = null,
                        hasMore = items.size >= pageSize.toInt(),
                        nextOffset = offset.coerceAtLeast(0) + items.size,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
        return try {
            requireUserId()
            var q = db.collection("countRecords")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
            if (!employeeUidFilter.isNullOrBlank()) {
                q = q.whereEqualTo("employeeUid", employeeUidFilter)
            }
            q = q.orderBy("createdAt", Query.Direction.DESCENDING).limit(pageSize)
            if (lastDoc != null) q = q.startAfter(lastDoc)
            val snap = q.get().await()
            FirestoreDiagnostics.recordQueryRead("count_records_page_get", snap.size())
            val items = snap.toObjects(CountRecord::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            Result.success(
                PagedResult(
                    items = items,
                    lastSnapshot = snap.documents.lastOrNull(),
                    hasMore = snap.size() >= pageSize.toInt(),
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, "countRecords")
            Result.failure(e)
        }
    }

    suspend fun fetchAuditLogsPage(
        lastDoc: DocumentSnapshot? = null,
        pageSize: Long = 30L,
        offset: Int = 0,
    ): Result<PagedResult<AuditLog>> {
        if (useSupabase) {
            return try {
                requireUserId()
                val arr = supabaseHttp().restGet(
                    "audit_logs",
                    mapOf(
                        "organization_id" to "eq.$MATHERRAM_ORG_ID",
                        "order" to "created_at.desc",
                        "limit" to pageSize.toString(),
                        "offset" to offset.coerceAtLeast(0).toString(),
                    ),
                )
                val items = List(arr.length()) { arr.optJSONObject(it).toAuditLog() }
                Result.success(
                    PagedResult(
                        items = items,
                        lastSnapshot = null,
                        hasMore = items.size >= pageSize.toInt(),
                        nextOffset = offset.coerceAtLeast(0) + items.size,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
        return try {
            requireUserId()
            var q = db.collection("auditLogs")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .limit(pageSize)
            if (lastDoc != null) q = q.startAfter(lastDoc)
            val snap = q.get().await()
            FirestoreDiagnostics.recordQueryRead("audit_logs_page_get", snap.size())
            val items = snap.toObjects(AuditLog::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            Result.success(
                PagedResult(
                    items = items,
                    lastSnapshot = snap.documents.lastOrNull(),
                    hasMore = snap.size() >= pageSize.toInt(),
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, "auditLogs")
            Result.failure(e)
        }
    }

    suspend fun fetchBarcodeMappingsPage(
        lastDoc: DocumentSnapshot? = null,
        pageSize: Long = 50L,
        offset: Int = 0,
    ): Result<PagedResult<BarcodeMapping>> {
        if (useSupabase) {
            return try {
                requireUserId()
                val arr = supabaseHttp().restGet(
                    "barcode_mappings",
                    mapOf(
                        "organization_id" to "eq.$MATHERRAM_ORG_ID",
                        "order" to "updated_at.desc",
                        "limit" to pageSize.toString(),
                        "offset" to offset.coerceAtLeast(0).toString(),
                    ),
                )
                val items = List(arr.length()) { arr.optJSONObject(it).toBarcodeMapping() }
                Result.success(
                    PagedResult(
                        items = items,
                        lastSnapshot = null,
                        hasMore = items.size >= pageSize.toInt(),
                        nextOffset = offset.coerceAtLeast(0) + items.size,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
        return try {
            requireUserId()
            var q = db.collection("barcodeMappings")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .orderBy("updatedAt", Query.Direction.DESCENDING)
                .limit(pageSize)
            if (lastDoc != null) q = q.startAfter(lastDoc)
            val snap = q.get().await()
            FirestoreDiagnostics.recordQueryRead("barcode_mappings_page_get", snap.size())
            val items = snap.toObjects(BarcodeMapping::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            Result.success(
                PagedResult(
                    items = items,
                    lastSnapshot = snap.documents.lastOrNull(),
                    hasMore = snap.size() >= pageSize.toInt(),
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, "barcodeMappings")
            Result.failure(e)
        }
    }

    // --- DUPLICATE DETECTION, IMPORT & COMPLEMENTARY PDF ATTACHMENT ---

    suspend fun findDuplicateInvoice(
        fileSha256: String,
        folio: String,
        supplierName: String,
        invoiceDate: String,
        fiscalUuid: String?,
        supplierRfc: String? = null,
        serie: String? = null,
        xmlSha256: String? = null,
    ): Result<DuplicateInvoiceMatch?> {
        if (useSupabase) {
            return try {
                requireUserId()
                val http = supabaseHttp()
                http.requireBackendCapability(
                    check = { it.supportsDualShaDuplicateCheck },
                    featureName = "Detección de duplicados por PDF y XML SHA-256",
                )
                val raw = http.rpc(
                    "fn_check_invoice_duplicate",
                    JSONObject().apply {
                        put("p_file_sha256", fileSha256.trim().ifBlank { null } ?: JSONObject.NULL)
                        put("p_fiscal_uuid", fiscalUuid?.trim()?.ifBlank { null } ?: JSONObject.NULL)
                        put("p_supplier_rfc", supplierRfc?.trim()?.ifBlank { null } ?: JSONObject.NULL)
                        put("p_serie", serie?.trim()?.ifBlank { null } ?: JSONObject.NULL)
                        put("p_folio", folio.trim().ifBlank { null } ?: JSONObject.NULL)
                        put("p_invoice_date", invoiceDate.trim().ifBlank { null } ?: JSONObject.NULL)
                        put("p_xml_sha256", xmlSha256?.trim()?.ifBlank { null } ?: JSONObject.NULL)
                    },
                )
                val obj = JSONObject(raw)
                val status = obj.optString("status", "NONE")
                if (status == "NONE") return Result.success(null)

                val matchedId = obj.optString("matched_invoice_id", "")
                val matchedInv = if (matchedId.isNotBlank()) {
                    val arr = http.restGet("invoices", mapOf("id" to "eq.$matchedId", "limit" to "1"))
                    if (arr.length() > 0) arr.optJSONObject(0).toInvoice() else null
                } else null
                val fallbackInv = matchedInv ?: Invoice(
                    id = matchedId,
                    folio = obj.optString("matched_folio", folio),
                    supplierName = obj.optString("matched_supplier", supplierName),
                    status = obj.optString("matched_status", InvoiceStatus.PENDING_RECEPTION.name),
                )
                val reasonLabel = when (obj.optString("match_reason")) {
                    "FISCAL_UUID" -> "Mismo UUID fiscal (${fiscalUuid?.trim().orEmpty()})."
                    "FILE_SHA256" -> "Coincidencia exacta de archivo PDF/principal (SHA-256)."
                    "XML_SHA256" -> "Coincidencia exacta de archivo XML (SHA-256)."
                    "RFC_SERIE_FOLIO" -> "Coincidencia probable por RFC, serie y folio (${fallbackInv.folio})."
                    "PREVIOUSLY_CANCELLED" -> "Existe una factura cancelada previa con la misma clave (${fallbackInv.folio})."
                    else -> "Factura con coincidencia registrada (${fallbackInv.folio})."
                }
                Result.success(
                    DuplicateInvoiceMatch(
                        existingInvoice = fallbackInv,
                        matchReason = reasonLabel,
                        status = status,
                        isCancelledHistory = (status == "CANCELLED_MATCH"),
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
        return try {
            requireUserId()
            val cleanSha = fileSha256.trim()
            if (cleanSha.isNotBlank()) {
                val shaSnap = db.collection("invoices")
                    .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                    .whereEqualTo("fileSha256", cleanSha)
                    .limit(3)
                    .get()
                    .await()
                FirestoreDiagnostics.recordQueryRead("invoice_dup_check_sha", shaSnap.size())
                shaSnap.toObjects(Invoice::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                    .firstOrNull { it.statusEnum != InvoiceStatus.CANCELLED }
                    ?.let {
                        return Result.success(DuplicateInvoiceMatch(it, "Coincidencia exacta de archivo (SHA-256)."))
                    }
            }

            val cleanUuid = fiscalUuid?.trim().orEmpty()
            if (cleanUuid.isNotBlank()) {
                val uuidSnap = db.collection("invoices")
                    .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                    .whereEqualTo("fiscalUuid", cleanUuid)
                    .limit(3)
                    .get()
                    .await()
                FirestoreDiagnostics.recordQueryRead("invoice_dup_check_uuid", uuidSnap.size())
                uuidSnap.toObjects(Invoice::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                    .firstOrNull { it.statusEnum != InvoiceStatus.CANCELLED }
                    ?.let {
                        return Result.success(DuplicateInvoiceMatch(it, "Coincidencia de UUID fiscal ($cleanUuid)."))
                    }
            }

            val rawFolio = folio.trim()
            if (rawFolio.isNotBlank()) {
                val folioSnap = db.collection("invoices")
                    .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                    .whereEqualTo("folio", rawFolio)
                    .limit(5)
                    .get()
                    .await()
                FirestoreDiagnostics.recordQueryRead("invoice_dup_check_folio", folioSnap.size())
                val normFolio = rawFolio.lowercase()
                val normSupplier = supplierName.trim().lowercase()
                val normDate = invoiceDate.trim().lowercase()
                folioSnap.toObjects(Invoice::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                    .filter { it.statusEnum != InvoiceStatus.CANCELLED }
                    .firstOrNull {
                        it.folio.trim().lowercase() == normFolio &&
                            it.supplierName.trim().lowercase() == normSupplier &&
                            it.invoiceDate.trim().lowercase() == normDate
                    }?.let {
                        return Result.success(
                            DuplicateInvoiceMatch(it, "Mismo folio ($folio), proveedor y fecha ya registrados."),
                        )
                    }
            }

            Result.success(null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, "invoices")
            Result.failure(e)
        }
    }

    suspend fun registerValidatedInvoice(
        actor: UserAccount,
        draft: ExtractedInvoiceDraft,
        initialStatus: InvoiceStatus = InvoiceStatus.PENDING_RECEPTION,
        duplicateOverrideReason: String? = null,
    ): Result<String> {
        val invoiceId = "inv_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val invoicePath = "invoices/$invoiceId"
        return try {
            val uid = requireUserId()
            require(actor.roleEnum.canImportInvoices()) {
                "Solo supervisores o administradores pueden registrar facturas."
            }
            require(draft.folio.isNotBlank()) { "El folio de la factura es obligatorio." }
            require(draft.supplierName.isNotBlank()) { "El proveedor es obligatorio." }
            require(draft.invoiceDate.isNotBlank()) { "La fecha de factura es obligatoria." }
            require(draft.items.isNotEmpty()) { "La factura debe contener al menos una partida válida." }

            val activeItems = draft.items.filter { !it.excludedNonInventory }
            require(activeItems.isNotEmpty()) { "La factura debe tener al menos una partida inventariable activa." }
            if (initialStatus == InvoiceStatus.PENDING_RECEPTION) {
                val incompatibleItems = activeItems.filter { it.associationStatus == ProductAssociationStatus.INCOMPATIBLE }
                require(incompatibleItems.isEmpty()) {
                    "INCOMPATIBLE_ASSOCIATION_BLOCKED: Hay ${incompatibleItems.size} partida(s) marcadas como incompatibles; resuélvelas antes de pasar a recepción."
                }
                val unresolvedItems = activeItems.filter {
                    it.associationStatus == ProductAssociationStatus.PENDING ||
                        it.associationStatus == ProductAssociationStatus.DOUBTFUL_MATCH
                }
                require(unresolvedItems.isEmpty()) {
                    "Aún hay ${unresolvedItems.size} partida(s) sin asociación confirmada en catálogo antes de pasar a recepción."
                }
            }
            val totalCodes = activeItems.size.toLong()
            val totalExpectedPieces = activeItems.sumOf { it.expectedQuantity.toLong() }

            var uploadedPdf: EvidencePhotoManager.UploadedInvoiceDocument? = null
            var uploadedXml: EvidencePhotoManager.UploadedInvoiceDocument? = null
            val invoiceLabel = "${draft.folio.trim()}_$invoiceId"
            val effectiveLocalPdfPath = draft.localOriginalPdfPath
                ?.takeIf { it.isNotBlank() && File(it).exists() && File(it).length() > 0L }
                ?: draft.localPdfPath
            val effectivePdfSha256 = draft.originalFileSha256
                ?.takeIf { it.isNotBlank() }
                ?: draft.fileSha256
            if (effectiveLocalPdfPath.isNotBlank()) {
                val pdfFile = File(effectiveLocalPdfPath)
                if (pdfFile.exists() && pdfFile.length() > 0L) {
                    val rawPdf = withContext(Dispatchers.IO) { pdfFile.readBytes() }
                    val upRes = EvidencePhotoManager.uploadInvoiceDocumentDetailed(
                        invoiceId = invoiceId,
                        fileName = draft.pdfFileName.ifBlank { "factura_$invoiceId.pdf" },
                        rawBytes = rawPdf,
                        contentType = "application/pdf",
                        uploaderUid = uid,
                        context = appContext,
                        supplierName = draft.supplierName.trim(),
                        invoiceLabel = invoiceLabel,
                    )
                    if (useSupabase) {
                        val doc = upRes.getOrThrow()
                        check(!doc.googleDriveFileId.isNullOrBlank() && !doc.driveRowId.isNullOrBlank()) {
                            "El PDF no quedó vinculado con su ID real de Google Drive."
                        }
                        uploadedPdf = doc
                    } else {
                        upRes.onSuccess { uploadedPdf = it }
                    }
                } else if (useSupabase && (draft.sourceType == InvoiceSourceType.PDF || draft.sourceType == InvoiceSourceType.PDF_AND_XML)) {
                    error("No se encontró el archivo PDF local para subirlo y vincularlo en Google Drive.")
                }
            } else if (useSupabase && (draft.sourceType == InvoiceSourceType.PDF || draft.sourceType == InvoiceSourceType.PDF_AND_XML)) {
                error("Falta el archivo PDF para vincular la factura en Google Drive.")
            }

            try {
                if (!draft.localXmlPath.isNullOrBlank()) {
                    val xmlFile = File(draft.localXmlPath)
                    if (xmlFile.exists() && xmlFile.length() > 0L) {
                        val rawXml = withContext(Dispatchers.IO) { xmlFile.readBytes() }
                        val upRes = EvidencePhotoManager.uploadInvoiceDocumentDetailed(
                            invoiceId = invoiceId,
                            fileName = draft.xmlFileName?.ifBlank { "factura_$invoiceId.xml" } ?: "factura_$invoiceId.xml",
                            rawBytes = rawXml,
                            contentType = "application/xml",
                            uploaderUid = uid,
                            context = appContext,
                            supplierName = draft.supplierName.trim(),
                            invoiceLabel = invoiceLabel,
                        )
                        if (useSupabase) {
                            val doc = upRes.getOrThrow()
                            check(!doc.googleDriveFileId.isNullOrBlank() && !doc.driveRowId.isNullOrBlank()) {
                                "El XML no quedó vinculado con su ID real de Google Drive."
                            }
                            uploadedXml = doc
                        } else {
                            upRes.onSuccess { uploadedXml = it }
                        }
                    } else if (useSupabase && draft.sourceType == InvoiceSourceType.XML_CFDI) {
                        error("No se encontró el archivo XML local para subirlo y vincularlo en Google Drive.")
                    }
                }
            } catch (xmlErr: Exception) {
                if (useSupabase) {
                    val newlyUploadedPdfId = uploadedPdf?.takeIf { !it.deduplicated }?.googleDriveFileId
                    if (!newlyUploadedPdfId.isNullOrBlank()) {
                        runCatching { GoogleDriveEdgeClient(supabaseHttp()).deleteDriveFiles(listOf(newlyUploadedPdfId)) }
                    }
                }
                throw xmlErr
            }

            val storagePdfPath = uploadedPdf?.storagePath
            val storageXmlPath = uploadedXml?.storagePath

            val importAuditSummary = buildList {
                if (!draft.appliedTemplateId.isNullOrBlank()) add("Plantilla: ${draft.appliedTemplateId}")
                if (!draft.extractionNote.isNullOrBlank()) add(draft.extractionNote)
                if (draft.deletedLinesAudit.isNotEmpty()) {
                    add("Partidas eliminadas (${draft.deletedLinesAudit.size}): ${draft.deletedLinesAudit.take(5).joinToString("; ")}")
                }
            }.joinToString(" | ").take(600).ifBlank { null }

            if (useSupabase) {
                val http = supabaseHttp()
                val invObj = JSONObject().apply {
                    put("id", invoiceId)
                    put("organization_id", MATHERRAM_ORG_ID)
                    put("folio", draft.folio.trim().take(80))
                    put("serie", draft.serie?.trim()?.take(32)?.ifBlank { null } ?: JSONObject.NULL)
                    put("supplier_name", draft.supplierName.trim().take(160))
                    put("supplier_rfc", draft.supplierRfc?.trim()?.uppercase()?.take(20)?.ifBlank { null } ?: JSONObject.NULL)
                    put("invoice_date", draft.invoiceDate.trim().take(40))
                    put("fiscal_uuid", draft.fiscalUuid?.trim()?.take(80)?.ifBlank { null } ?: JSONObject.NULL)
                    put("source_type", draft.sourceType.name)
                    put("file_sha256", effectivePdfSha256.take(128))
                    put("xml_sha256", if (draft.sourceType == InvoiceSourceType.XML_CFDI) draft.fileSha256.take(128) else (uploadedXml?.sha256Hex?.take(128) ?: JSONObject.NULL))
                    put("pdf_file_name", draft.pdfFileName.take(200))
                    put("xml_file_name", draft.xmlFileName?.take(200) ?: JSONObject.NULL)
                    put("local_pdf_path", draft.localPdfPath.take(400))
                    put("storage_pdf_path", storagePdfPath ?: JSONObject.NULL)
                    put("storage_xml_path", storageXmlPath ?: JSONObject.NULL)
                    put("drive_pdf_file_id", uploadedPdf?.googleDriveFileId ?: JSONObject.NULL)
                    put("drive_xml_file_id", uploadedXml?.googleDriveFileId ?: JSONObject.NULL)
                    put("import_audit_summary", importAuditSummary ?: JSONObject.NULL)
                    put("page_count", draft.pageCount.coerceIn(1, 200).toLong())
                    put("status", initialStatus.name)
                    put("total_codes", totalCodes)
                    put("total_expected_pieces", totalExpectedPieces)
                    put("pending_codes", totalCodes)
                    put("created_by_uid", uid)
                    put("created_by_name", actor.displayName.take(120))
                }
                val docsArr = JSONArray()
                uploadedPdf?.let { pdfDoc ->
                    docsArr.put(
                        JSONObject().apply {
                            put("id", "doc_${invoiceId}_pdf")
                            put("invoice_id", invoiceId)
                            put("doc_kind", "PDF")
                            put("drive_file_id", pdfDoc.driveRowId ?: JSONObject.NULL)
                            put("storage_path", pdfDoc.storagePath)
                            put("sha256_hash", pdfDoc.sha256Hex.ifBlank { effectivePdfSha256.take(128) })
                            put("file_name", pdfDoc.fileName.ifBlank { draft.pdfFileName.take(200) })
                            put("byte_size", pdfDoc.byteSize)
                            put("organization_id", MATHERRAM_ORG_ID)
                        },
                    )
                }
                uploadedXml?.let { xmlDoc ->
                    docsArr.put(
                        JSONObject().apply {
                            put("id", "doc_${invoiceId}_xml")
                            put("invoice_id", invoiceId)
                            put("doc_kind", "XML")
                            put("drive_file_id", xmlDoc.driveRowId ?: JSONObject.NULL)
                            put("storage_path", xmlDoc.storagePath)
                            put("sha256_hash", xmlDoc.sha256Hex.ifBlank { draft.fileSha256.take(128) })
                            put("file_name", xmlDoc.fileName.ifBlank { draft.xmlFileName?.take(200) ?: "factura.xml" })
                            put("byte_size", xmlDoc.byteSize)
                            put("organization_id", MATHERRAM_ORG_ID)
                        },
                    )
                }
                val itemsArr = JSONArray()
                draft.items.forEach { item ->
                    val itemId = "itm_${item.lineNumber}_${UUID.randomUUID().toString().replace("-", "").take(10)}"
                    itemsArr.put(
                        JSONObject().apply {
                            put("id", itemId)
                            put("invoice_id", invoiceId)
                            put("organization_id", MATHERRAM_ORG_ID)
                            put("line_number", item.lineNumber.toLong())
                            put("source_page", item.sourcePage.coerceAtLeast(1).toLong())
                            put("product_code", item.productCode.trim().take(64))
                            put("alternative_codes", JSONArray(item.alternativeCodes.take(10)))
                            put("scanned_barcode", item.scannedBarcode?.take(64) ?: JSONObject.NULL)
                            put("sat_clave_prod_serv", item.satClaveProdServ?.take(32) ?: JSONObject.NULL)
                            put("sat_clave_unidad", item.satClaveUnidad?.take(32) ?: JSONObject.NULL)
                            put("description", item.description.trim().take(300))
                            put("unit_of_measure", item.unitOfMeasure.trim().take(32).ifBlank { null } ?: JSONObject.NULL)
                            put("original_invoice_quantity", item.originalQuantity.coerceAtLeast(1).toLong())
                            put("original_invoice_unit", item.originalUnitOfMeasure.trim().take(32).ifBlank { null } ?: JSONObject.NULL)
                            put("conversion_factor", item.conversionFactor.coerceAtLeast(1).toLong())
                            put("expected_quantity", item.expectedQuantity.coerceAtLeast(1).toLong())
                            put("doubtful_data", item.doubtfulData)
                            put("doubtful_reason", item.doubtfulReason?.trim()?.take(300)?.ifBlank { null } ?: JSONObject.NULL)
                            put("consolidated_count", item.consolidatedCount.coerceAtLeast(1).toLong())
                            put("internal_product_id", item.internalProductId ?: JSONObject.NULL)
                            put("matched_product_name", item.matchedProductName?.take(240) ?: JSONObject.NULL)
                            put("catalog_code1", item.matchedCode1?.take(64) ?: JSONObject.NULL)
                            put("catalog_code2", item.matchedCode2?.take(64) ?: JSONObject.NULL)
                            put("association_status", item.associationStatus.name)
                            put("association_justification", item.compatibility?.justification?.take(400) ?: JSONObject.NULL)
                            put("association_override_by_uid", item.overrideByUid ?: JSONObject.NULL)
                            put("association_override_by_name", item.overrideByName ?: JSONObject.NULL)
                            put("association_override_reason", item.overrideReason?.take(300) ?: JSONObject.NULL)
                            put("excluded_non_inventory", item.excludedNonInventory)
                            put("exclusion_reason", item.exclusionReason?.take(200) ?: JSONObject.NULL)
                            put("status", ItemCountStatus.PENDING.name)
                            put("movement_count", 0L)
                            put("zero_confirmed", false)
                            put("version", 1L)
                        },
                    )
                }

                try {
                    http.requireBackendCapability(
                        check = { it.supportsFullIdempotency && it.supportsCanonicalAssociations },
                        featureName = "Registro idempotente de factura y asociaciones canónicas",
                    )
                    http.rpc(
                        "fn_create_invoice_with_items",
                        JSONObject().apply {
                            put("p_invoice", invObj)
                            put("p_items", itemsArr)
                            put("p_documents", docsArr)
                            put(
                                "p_override_duplicate_reason",
                                duplicateOverrideReason?.trim()?.take(400)?.ifBlank { null } ?: JSONObject.NULL,
                            )
                            put("p_operation_id", "create_${invoiceId}")
                        },
                    )
                } catch (rpcErr: Exception) {
                    val newlyUploadedDriveIds = listOfNotNull(
                        uploadedPdf?.takeIf { !it.deduplicated }?.googleDriveFileId,
                        uploadedXml?.takeIf { !it.deduplicated }?.googleDriveFileId,
                    ).distinct()
                    if (newlyUploadedDriveIds.isNotEmpty()) {
                        runCatching { GoogleDriveEdgeClient(http).deleteDriveFiles(newlyUploadedDriveIds) }
                    }
                    throw rpcErr
                }

                notifyLocalMutation("invoices")
                notifyLocalMutation("invoice_items")
                return Result.success(invoiceId)
            }

            val invoiceData = mutableMapOf<String, Any?>(
                "organizationId" to MATHERRAM_ORG_ID,
                "folio" to draft.folio.trim().take(80),
                "serie" to draft.serie?.trim()?.take(32)?.ifBlank { null },
                "supplierName" to draft.supplierName.trim().take(160),
                "supplierRfc" to draft.supplierRfc?.trim()?.uppercase()?.take(20)?.ifBlank { null },
                "invoiceDate" to draft.invoiceDate.trim().take(40),
                "fiscalUuid" to draft.fiscalUuid?.trim()?.take(80)?.ifBlank { null },
                "sourceType" to draft.sourceType.name,
                "fileSha256" to draft.fileSha256.take(128),
                "xmlSha256" to if (draft.sourceType == InvoiceSourceType.XML_CFDI) draft.fileSha256.take(128) else null,
                "pdfFileName" to draft.pdfFileName.take(200),
                "xmlFileName" to draft.xmlFileName?.take(200),
                "localPdfPath" to draft.localPdfPath.take(400),
                "storagePdfPath" to storagePdfPath,
                "storageXmlPath" to storageXmlPath,
                "importAuditSummary" to importAuditSummary,
                "pageCount" to draft.pageCount.coerceIn(1, 200).toLong(),
                "status" to initialStatus.name,
                "totalCodes" to totalCodes,
                "totalExpectedPieces" to totalExpectedPieces,
                "reviewedCodes" to 0L,
                "partialCodes" to 0L,
                "correctCodes" to 0L,
                "shortageCodes" to 0L,
                "overageCodes" to 0L,
                "discrepancyCodes" to 0L,
                "pendingCodes" to totalCodes,
                "totalReceivedPieces" to 0L,
                "totalShortagePieces" to 0L,
                "totalOveragePieces" to 0L,
                "totalShelfPieces" to 0L,
                "totalWarehousePieces" to 0L,
                "movementCount" to 0L,
                "participantUids" to emptyList<String>(),
                "participantNames" to emptyList<String>(),
                "reopenCount" to 0L,
                "createdByUid" to uid,
                "createdByName" to actor.displayName.take(120),
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp(),
            ).filterValues { it != null }

            val invoiceRef = db.collection("invoices").document(invoiceId)
            invoiceRef.set(invoiceData).await()

            draft.items.chunked(400).forEach { chunk ->
                val batch = db.batch()
                chunk.forEach { item ->
                    val itemId = "itm_${item.lineNumber}_${UUID.randomUUID().toString().replace("-", "").take(10)}"
                    val itemRef = invoiceRef.collection("items").document(itemId)
                    val itemData = mutableMapOf<String, Any?>(
                        "invoiceId" to invoiceId,
                        "organizationId" to MATHERRAM_ORG_ID,
                        "lineNumber" to item.lineNumber.toLong(),
                        "sourcePage" to item.sourcePage.coerceAtLeast(1).toLong(),
                        "productCode" to item.productCode.trim().take(64),
                        "alternativeCodes" to item.alternativeCodes.take(10),
                        "scannedBarcode" to item.scannedBarcode?.take(64),
                        "satClaveProdServ" to item.satClaveProdServ?.take(32),
                        "satClaveUnidad" to item.satClaveUnidad?.take(32),
                        "description" to item.description.trim().take(300),
                        "unitOfMeasure" to item.unitOfMeasure.trim().take(32).ifBlank { null },
                        "originalInvoiceQuantity" to item.originalQuantity.coerceAtLeast(1).toLong(),
                        "originalInvoiceUnit" to item.originalUnitOfMeasure.trim().take(32).ifBlank { null },
                        "conversionFactor" to item.conversionFactor.coerceAtLeast(1).toLong(),
                        "expectedQuantity" to item.expectedQuantity.coerceAtLeast(1).toLong(),
                        "doubtfulData" to item.doubtfulData,
                        "doubtfulReason" to item.doubtfulReason?.trim()?.take(300)?.ifBlank { null },
                        "consolidatedCount" to item.consolidatedCount.coerceAtLeast(1).toLong(),
                        "internalProductId" to item.internalProductId,
                        "matchedProductName" to item.matchedProductName?.take(240),
                        "catalogCode1" to item.matchedCode1?.take(64),
                        "catalogCode2" to item.matchedCode2?.take(64),
                        "associationStatus" to item.associationStatus.name,
                        "associationJustification" to item.compatibility?.justification?.take(400),
                        "associationOverrideByUid" to item.overrideByUid,
                        "associationOverrideByName" to item.overrideByName,
                        "associationOverrideReason" to item.overrideReason?.take(300),
                        "excludedNonInventory" to item.excludedNonInventory,
                        "exclusionReason" to item.exclusionReason?.take(200),
                        "status" to ItemCountStatus.PENDING.name,
                        "movementCount" to 0L,
                        "zeroConfirmed" to false,
                        "version" to 1L,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ).filterValues { it != null }
                    batch.set(itemRef, itemData)
                }
                batch.commit().await()
            }

            val auditAction = if (duplicateOverrideReason.isNullOrBlank()) "INVOICE_IMPORTED" else "DUPLICATE_OVERRIDE_IMPORT"
            val summary = buildString {
                append("Factura ${draft.folio} (${draft.sourceType.labelEs} · ${draft.supplierName}) registrada con $totalCodes códigos y $totalExpectedPieces piezas.")
                if (draft.deletedLinesAudit.isNotEmpty()) {
                    append(" Partidas eliminadas en revisión: ${draft.deletedLinesAudit.size}.")
                }
                if (!duplicateOverrideReason.isNullOrBlank()) {
                    append(" Excepción de duplicado: $duplicateOverrideReason")
                }
            }.take(600)
            writeAuditLog(actor, auditAction, "invoices", invoiceId, summary)

            Result.success(invoiceId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, invoicePath)
            Result.failure(e)
        }
    }

    suspend fun attachPdfToExistingXmlInvoice(
        actor: UserAccount,
        invoiceId: String,
        pdfFileName: String,
        localPdfPath: String,
        pageCount: Int,
        extractedSupplierRfc: String? = null,
        extractedFolio: String? = null,
        extractedFiscalUuid: String? = null,
    ): Result<Unit> {
        val path = "invoices/$invoiceId"
        return try {
            val uid = requireUserId()
            require(actor.roleEnum.canImportInvoices()) {
                "Solo supervisores o administradores pueden adjuntar el PDF complementario."
            }
            if (useSupabase) {
                val arr = supabaseHttp().restGet("invoices", mapOf("id" to "eq.$invoiceId", "limit" to "1"))
                val inv = arr.optJSONObject(0)?.toInvoice()
                    ?: return Result.failure(IllegalStateException("Factura no encontrada."))
                require(!inv.statusEnum.isTerminal()) { "La factura ya está cerrada." }

                val invRfc = inv.supplierRfc.orEmpty().trim().uppercase()
                val pdfRfc = extractedSupplierRfc.orEmpty().trim().uppercase()
                if (invRfc.isNotBlank() && pdfRfc.isNotBlank() && invRfc != pdfRfc) {
                    return Result.failure(
                        IllegalArgumentException(
                            "El PDF seleccionado pertenece a otro RFC ($pdfRfc) distinto al de la factura XML ($invRfc).",
                        ),
                    )
                }

                val invUuid = inv.fiscalUuid.orEmpty().trim().uppercase()
                val pdfUuid = extractedFiscalUuid.orEmpty().trim().uppercase()
                if (invUuid.isNotBlank() && pdfUuid.isNotBlank() && invUuid != pdfUuid) {
                    return Result.failure(
                        IllegalArgumentException(
                            "El folio fiscal del PDF no coincide con el XML de esta factura.",
                        ),
                    )
                }

                val invFolioNorm = inv.folio.uppercase().replace(Regex("[^A-Z0-9]"), "")
                val pdfFolioNorm = extractedFolio.orEmpty().uppercase().replace(Regex("[^A-Z0-9]"), "")
                if (invFolioNorm.isNotBlank() && pdfFolioNorm.isNotBlank() &&
                    !invFolioNorm.contains(pdfFolioNorm) && !pdfFolioNorm.contains(invFolioNorm)
                ) {
                    return Result.failure(
                        IllegalArgumentException(
                            "El folio del PDF (${extractedFolio.orEmpty()}) no coincide con el de la factura (${inv.folio}).",
                        ),
                    )
                }

                var uploadedPdf: EvidencePhotoManager.UploadedInvoiceDocument? = null
                if (localPdfPath.isNotBlank()) {
                    val pdfFile = File(localPdfPath)
                    if (pdfFile.exists() && pdfFile.length() > 0L) {
                        val rawPdf = withContext(Dispatchers.IO) { pdfFile.readBytes() }
                        val doc = EvidencePhotoManager.uploadInvoiceDocumentDetailed(
                            invoiceId = invoiceId,
                            fileName = pdfFileName.ifBlank { "complemento_$invoiceId.pdf" },
                            rawBytes = rawPdf,
                            contentType = "application/pdf",
                            uploaderUid = uid,
                            context = appContext,
                            supplierName = inv.supplierName,
                            invoiceLabel = "${inv.folio}_$invoiceId",
                        ).getOrThrow()
                        check(!doc.googleDriveFileId.isNullOrBlank() && !doc.driveRowId.isNullOrBlank()) {
                            "El PDF complementario no devolvió su ID real de Google Drive."
                        }
                        uploadedPdf = doc
                    } else {
                        error("No se encontró el archivo PDF complementario en el dispositivo.")
                    }
                }
                val http = supabaseHttp()
                try {
                    val pdfDoc = requireNotNull(uploadedPdf) {
                        "Adjunta un archivo PDF válido para vincularlo."
                    }
                    http.requireBackendCapability(
                        check = { it.supportsFullIdempotency },
                        featureName = "Vinculación idempotente de documento PDF",
                    )
                    http.rpc(
                        "fn_attach_invoice_document",
                        JSONObject().apply {
                            put("p_invoice_id", invoiceId)
                            put("p_doc_kind", "PDF")
                            put("p_drive_row_id", pdfDoc.driveRowId ?: "")
                            put("p_storage_path", pdfDoc.storagePath)
                            put("p_sha256_hash", pdfDoc.sha256Hex)
                            put("p_file_name", pdfDoc.fileName.ifBlank { pdfFileName.take(200) })
                            put("p_byte_size", pdfDoc.byteSize)
                            put("p_operation_id", "attach_${invoiceId}_pdf_${pdfDoc.sha256Hex.take(16)}")
                        },
                    )
                } catch (attachErr: Exception) {
                    val newlyUploadedId = uploadedPdf?.takeIf { !it.deduplicated }?.googleDriveFileId
                    if (!newlyUploadedId.isNullOrBlank()) {
                        runCatching { GoogleDriveEdgeClient(http).deleteDriveFiles(listOf(newlyUploadedId)) }
                    }
                    throw attachErr
                }
                notifyLocalMutation("invoices")
                return Result.success(Unit)
            }
            val invoiceRef = db.collection("invoices").document(invoiceId)
            val snap = invoiceRef.get().await()
            val inv = snap.toObject(Invoice::class.java)
                ?: return Result.failure(IllegalStateException("Factura no encontrada."))
            require(!inv.statusEnum.isTerminal()) { "La factura ya está cerrada." }

            var storagePdfPath: String? = null
            if (localPdfPath.isNotBlank()) {
                val pdfFile = File(localPdfPath)
                if (pdfFile.exists() && pdfFile.length() > 0L) {
                    val rawPdf = withContext(Dispatchers.IO) { pdfFile.readBytes() }
                    EvidencePhotoManager.uploadInvoiceDocumentToStorage(
                        invoiceId = invoiceId,
                        fileName = pdfFileName.ifBlank { "complemento_$invoiceId.pdf" },
                        rawBytes = rawPdf,
                        contentType = "application/pdf",
                        uploaderUid = uid,
                    ).onSuccess { storagePdfPath = it }
                }
            }

            invoiceRef.update(
                mapOf(
                    "sourceType" to InvoiceSourceType.PDF_AND_XML.name,
                    "pdfFileName" to pdfFileName.take(200),
                    "localPdfPath" to localPdfPath.take(400),
                    "storagePdfPath" to storagePdfPath,
                    "pageCount" to pageCount.coerceIn(1, 200).toLong(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                ).filterValues { it != null },
            ).await()
            writeAuditLog(
                actor,
                "PDF_ATTACHED_TO_XML",
                "invoices",
                invoiceId,
                "PDF visual ($pdfFileName) adjuntado a factura XML ${inv.folio} sin duplicar partidas.",
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun approvePendingInvoice(
        actor: UserAccount,
        invoiceId: String,
    ): Result<Unit> {
        val path = "invoices/$invoiceId"
        return try {
            requireUserId()
            require(actor.roleEnum.canValidateInvoices()) { "Solo supervisores o administradores pueden validar facturas." }
            if (useSupabase) {
                supabaseHttp().rpc(
                    "fn_approve_pending_invoice",
                    JSONObject().put("p_invoice_id", invoiceId),
                )
                notifyLocalMutation("invoices")
                return Result.success(Unit)
            }
            db.collection("invoices").document(invoiceId).update(
                mapOf(
                    "status" to InvoiceStatus.PENDING_RECEPTION.name,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
            writeAuditLog(actor, "INVOICE_VALIDATED", "invoices", invoiceId, "Factura liberada para recepción física.")
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun updateInvoiceItemCatalogAssociation(
        actor: UserAccount,
        invoiceId: String,
        item: InvoiceItem,
        internalProductId: String?,
        matchedProductName: String?,
        catalogCode1: String?,
        catalogCode2: String?,
        associationStatus: ProductAssociationStatus,
        justification: String?,
        overrideReason: String? = null,
    ): Result<Unit> {
        val path = "invoices/$invoiceId/items/${item.id}"
        return try {
            val uid = requireUserId()
            require(actor.roleEnum.canValidateInvoices()) {
                "Solo supervisores o administradores pueden editar la relación con el catálogo."
            }
            require(associationStatus != ProductAssociationStatus.INCOMPATIBLE) {
                "INCOMPATIBLE_ASSOCIATION_BLOCKED: No se puede asociar ni forzar una relación incompatible; selecciona un producto compatible o excluye la partida como no inventariable."
            }
            if (!overrideReason.isNullOrBlank() &&
                ProductAssociationStatus.fromRaw(item.associationStatus) == ProductAssociationStatus.INCOMPATIBLE &&
                internalProductId == item.internalProductId
            ) {
                error("INCOMPATIBLE_ASSOCIATION_BLOCKED: No se puede aprobar por excepción el mismo producto incompatible.")
            }
            if (useSupabase) {
                supabaseHttp().rpc(
                    "fn_update_invoice_item_association",
                    JSONObject().apply {
                        put("p_invoice_id", invoiceId)
                        put("p_item_id", item.id)
                        put("p_internal_product_id", internalProductId ?: JSONObject.NULL)
                        put("p_matched_product_name", matchedProductName?.take(240) ?: JSONObject.NULL)
                        put("p_catalog_code1", catalogCode1?.take(64) ?: JSONObject.NULL)
                        put("p_catalog_code2", catalogCode2?.take(64) ?: JSONObject.NULL)
                        put("p_association_status", associationStatus.name)
                        put(
                            "p_reason",
                            (overrideReason?.take(300) ?: justification?.take(300)) ?: JSONObject.NULL,
                        )
                    },
                )
                notifyLocalMutation("invoice_items")
                return Result.success(Unit)
            }
            val itemRef = db.collection("invoices").document(invoiceId).collection("items").document(item.id)
            db.runTransaction { tx ->
                val snap = tx.get(itemRef)
                val ver = snap.getLong("version") ?: 1L
                tx.update(
                    itemRef,
                    mapOf(
                        "internalProductId" to internalProductId,
                        "matchedProductName" to matchedProductName?.take(240),
                        "catalogCode1" to catalogCode1?.take(64),
                        "catalogCode2" to catalogCode2?.take(64),
                        "associationStatus" to associationStatus.name,
                        "associationJustification" to justification?.take(400),
                        "associationOverrideByUid" to (if (!overrideReason.isNullOrBlank()) uid else item.associationOverrideByUid),
                        "associationOverrideByName" to (if (!overrideReason.isNullOrBlank()) actor.displayName else item.associationOverrideByName),
                        "associationOverrideReason" to (overrideReason?.take(300) ?: item.associationOverrideReason),
                        "version" to (ver + 1L),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                )
            }.await()
            writeAuditLog(
                actor,
                "ITEM_CATALOG_ASSOCIATED",
                "invoices/$invoiceId/items",
                item.id,
                "Partida ${item.productCode} asociada a ${matchedProductName ?: internalProductId ?: "sin asignar"} (${associationStatus.labelEs}).",
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun toggleNonInventoryItem(
        actor: UserAccount,
        invoiceId: String,
        itemId: String,
        excluded: Boolean,
        reason: String,
    ): Result<Unit> {
        val path = "invoices/$invoiceId/items/$itemId"
        return try {
            requireUserId()
            require(actor.roleEnum.canValidateInvoices()) {
                "Solo supervisores o administradores pueden excluir conceptos no inventariables."
            }
            if (useSupabase) {
                supabaseHttp().rpc(
                    "fn_toggle_item_non_inventory",
                    JSONObject().apply {
                        put("p_invoice_id", invoiceId)
                        put("p_item_id", itemId)
                        put("p_excluded", excluded)
                        put("p_reason", reason.ifBlank { "Concepto no inventariable" }.take(200))
                    },
                )
                notifyLocalMutation("invoice_items")
                notifyLocalMutation("invoices")
                return Result.success(Unit)
            }
            val invRef = db.collection("invoices").document(invoiceId)
            val itemRef = invRef.collection("items").document(itemId)
            val allItems = invRef.collection("items").whereEqualTo("organizationId", MATHERRAM_ORG_ID).get().await()
                .toObjects(InvoiceItem::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            val allMoves = invRef.collection("movements").whereEqualTo("organizationId", MATHERRAM_ORG_ID).get().await()
                .toObjects(ReceptionMovement::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)

            db.runTransaction { tx ->
                val invSnap = tx.get(invRef)
                val itemSnap = tx.get(itemRef)
                if (!invSnap.exists() || !itemSnap.exists()) throw IllegalStateException("Registro no encontrado.")
                val ver = itemSnap.getLong("version") ?: 1L
                val nextItems = allItems.map {
                    if (it.id == itemId) {
                        it.copy(
                            excludedNonInventory = excluded,
                            exclusionReason = if (excluded) reason.ifBlank { "Concepto no inventariable (flete/servicio)" } else null,
                            associationStatus = if (excluded) ProductAssociationStatus.NON_INVENTORY.name else ProductAssociationStatus.PENDING.name,
                        )
                    } else it
                }
                val totals = ReceptionCalculator.computeInvoiceTotals(nextItems, allMoves)
                tx.update(
                    itemRef,
                    mapOf(
                        "excludedNonInventory" to excluded,
                        "exclusionReason" to (if (excluded) reason.ifBlank { "Concepto no inventariable" }.take(200) else null),
                        "associationStatus" to (if (excluded) ProductAssociationStatus.NON_INVENTORY.name else ProductAssociationStatus.PENDING.name),
                        "version" to (ver + 1L),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                )
                tx.update(
                    invRef,
                    mapOf(
                        "totalCodes" to totals.totalCodes.coerceAtLeast(1L),
                        "totalExpectedPieces" to totals.totalExpectedPieces,
                        "pendingCodes" to totals.pendingCodes,
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                )
            }.await()
            writeAuditLog(
                actor,
                if (excluded) "ITEM_EXCLUDED_NON_INVENTORY" else "ITEM_INCLUDED_INVENTORY",
                "invoices/$invoiceId/items",
                itemId,
                if (excluded) "Concepto excluido del conteo físico ($reason)." else "Concepto reactivado para conteo físico.",
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    // --- CONCURRENT WORK SESSION LOCKS & PHYSICAL LOTS ---

    suspend fun acquireOrRenewCountLock(
        @Suppress("UNUSED_PARAMETER") actor: UserAccount,
        invoiceId: String,
        itemId: String,
        sessionId: String,
        lockDurationSeconds: Long = DEFAULT_LOCK_DURATION_SECONDS,
        boxOrLotId: String = "",
    ): Result<Long> {
        val uid = requireUserId()
        if (useSupabase) {
            return try {
                val http = supabaseHttp()
                val raw = http.rpc(
                    "fn_acquire_count_lock",
                    JSONObject().apply {
                        put("p_invoice_id", invoiceId)
                        put("p_item_id", itemId)
                        put("p_session_id", sessionId.take(128))
                        put("p_duration_seconds", lockDurationSeconds.coerceIn(60L, 1800L))
                        put("p_box_or_lot_id", boxOrLotId.trim().ifBlank { null } ?: JSONObject.NULL)
                    },
                )
                val obj = JSONObject(raw)
                val acquired = obj.optBoolean("acquired", false)
                val serverNow = obj.optLong("server_now_epoch_ms", System.currentTimeMillis())
                val serverExp = obj.optLong("expires_at_epoch_ms", serverNow + (lockDurationSeconds.coerceIn(60L, 1800L) * 1000L))
                if (!acquired) {
                    val lockedUid = obj.optString("locked_by_uid", "")
                    val lockedName = obj.optString("locked_by_name", "otro compañero").ifBlank { "otro compañero" }
                    val otherSession = obj.optString("session_id", "")
                    if (lockedUid == uid) {
                        throw ItemLockedByOtherSessionException(lockedName, otherSession)
                    } else {
                        throw ItemLockedByOtherException(lockedName)
                    }
                }
                val alignedExpiresAt = System.currentTimeMillis() + (serverExp - serverNow).coerceAtLeast(1000L)
                notifyLocalMutation("count_locks")
                notifyLocalMutation("physical_lot_reservations")
                Result.success(alignedExpiresAt)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
        if (FirestoreQuotaGuard.isQuotaCooldownActive()) {
            return Result.failure(QuotaCooldownException())
        }
        val lotKey = CodeInterpreter.normalize(boxOrLotId)
        val lockDocId = "${itemId}__${uid}".take(120)
        val lockPath = "invoices/$invoiceId/locks/$lockDocId"
        return try {
            val invoiceRef = db.collection("invoices").document(invoiceId)
            val itemRef = invoiceRef.collection("items").document(itemId)
            val lockRef = invoiceRef.collection("locks").document(lockDocId)
            val lotRef = if (lotKey.isNotBlank()) {
                invoiceRef.collection("physicalLots").document("${itemId}_$lotKey".take(120))
            } else null

            val expiresAtEpochMs = db.runTransaction { tx ->
                val invoiceSnap = tx.get(invoiceRef)
                val itemSnap = tx.get(itemRef)
                val lockSnap = tx.get(lockRef)
                val lotSnap = lotRef?.let { tx.get(it) }

                if (!invoiceSnap.exists()) throw IllegalStateException("La factura seleccionada no existe.")
                val invoiceStatus = InvoiceStatus.fromRaw(invoiceSnap.getString("status"))
                if (!invoiceStatus.isOpenForCounting()) {
                    throw IllegalStateException("La recepción está ${invoiceStatus.labelEs.lowercase()} y no admite nuevos conteos.")
                }
                if (!itemSnap.exists()) throw IllegalStateException("La partida solicitada no existe.")
                if (itemSnap.getBoolean("excludedNonInventory") == true) {
                    throw IllegalStateException("Este concepto fue excluido como no inventariable.")
                }

                if (lotSnap != null && lotSnap.exists()) {
                    val lotStatus = lotSnap.getString("status")
                    val ownerUid = lotSnap.getString("reservedByUid").orEmpty()
                    val ownerName = lotSnap.getString("reservedByName") ?: "otro empleado"
                    if (lotStatus == "CONFIRMED") {
                        throw DuplicateLotException(boxOrLotId.trim(), ownerName)
                    }
                    if (lotStatus == "IN_PROCESS" && ownerUid != uid) {
                        throw ItemLockedByOtherException(ownerName)
                    }
                }

                val nowMs = System.currentTimeMillis()
                val newExpiresAt = nowMs + (lockDurationSeconds.coerceIn(60L, 1800L) * 1000L)
                val lockPayload = mapOf(
                    "invoiceId" to invoiceId,
                    "itemId" to lockDocId,
                    "organizationId" to MATHERRAM_ORG_ID,
                    "lockedByUid" to uid,
                    "lockedByName" to actor.displayName.take(120),
                    "sessionId" to sessionId.take(128),
                    "active" to true,
                    "expiresAtEpochMs" to newExpiresAt,
                    "acquiredAt" to (if (lockSnap.exists()) lockSnap.getTimestamp("acquiredAt") ?: FieldValue.serverTimestamp() else FieldValue.serverTimestamp()),
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
                tx.set(lockRef, lockPayload)
                if (lotRef != null) {
                    tx.set(
                        lotRef,
                        mapOf(
                            "invoiceId" to invoiceId,
                            "itemId" to itemId,
                            "lotKey" to lotKey,
                            "rawLotLabel" to boxOrLotId.trim().take(64),
                            "status" to "IN_PROCESS",
                            "reservedByUid" to uid,
                            "reservedByName" to actor.displayName.take(120),
                            "quantity" to 0L,
                            "organizationId" to MATHERRAM_ORG_ID,
                            "createdAt" to (if (lotSnap?.exists() == true) lotSnap.getTimestamp("createdAt") ?: FieldValue.serverTimestamp() else FieldValue.serverTimestamp()),
                            "updatedAt" to FieldValue.serverTimestamp(),
                        ),
                    )
                }
                newExpiresAt
            }.await()

            FirestoreQuotaGuard.clearQuotaExhausted()
            Result.success(expiresAtEpochMs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, lockPath)
            Result.failure(e)
        }
    }

    /**
     * Renovación ligera (0 lecturas en cliente): actualiza únicamente la expiración del lock ya adquirido.
     */
    suspend fun renewCountLock(
        invoiceId: String,
        itemId: String,
        lockDurationSeconds: Long = DEFAULT_LOCK_DURATION_SECONDS,
        sessionId: String = "",
    ): Result<Long> {
        val uid = requireUserId()
        if (useSupabase) {
            return try {
                val effectiveSession = sessionId.trim()
                if (effectiveSession.isBlank()) {
                    return Result.failure(IllegalStateException("Sesión de dispositivo faltante para renovar reserva."))
                }
                val http = supabaseHttp()
                val raw = http.rpc(
                    "fn_renew_count_lock",
                    JSONObject().apply {
                        put("p_invoice_id", invoiceId)
                        put("p_item_id", itemId)
                        put("p_session_id", effectiveSession)
                        put("p_duration_seconds", lockDurationSeconds.coerceIn(60L, 1800L))
                    },
                )
                val obj = JSONObject(raw)
                val renewed = obj.optBoolean("renewed", false)
                val state = obj.optString("state", "CONFLICT")
                if (!renewed) {
                    val msg = when (state) {
                        "TAKEN_BY_OTHER" -> "La partida fue tomada por ${obj.optString("locked_by_name", "otro usuario")}."
                        "RELEASED" -> "La reserva de esta partida fue liberada."
                        "EXPIRED" -> "La reserva de esta partida expiró."
                        else -> "No fue posible renovar la reserva ($state)."
                    }
                    return Result.failure(IllegalStateException(msg))
                }
                val serverNow = obj.optLong("server_now_epoch_ms", System.currentTimeMillis())
                val serverExp = obj.optLong("expires_at_epoch_ms", serverNow + (lockDurationSeconds.coerceIn(60L, 1800L) * 1000L))
                Result.success(System.currentTimeMillis() + (serverExp - serverNow).coerceAtLeast(1000L))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
        if (FirestoreQuotaGuard.isQuotaCooldownActive()) {
            return Result.failure(QuotaCooldownException())
        }
        val lockDocId = "${itemId}__${uid}".take(120)
        val lockPath = "invoices/$invoiceId/locks/$lockDocId"
        return try {
            val newExpiresAt = System.currentTimeMillis() + (lockDurationSeconds.coerceIn(60L, 1800L) * 1000L)
            db.collection("invoices").document(invoiceId)
                .collection("locks").document(lockDocId)
                .update(
                    mapOf(
                        "active" to true,
                        "expiresAtEpochMs" to newExpiresAt,
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                )
                .await()
            FirestoreQuotaGuard.clearQuotaExhausted()
            Result.success(newExpiresAt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, lockPath)
            Result.failure(e)
        }
    }

    suspend fun releaseCountLock(
        actor: UserAccount,
        invoiceId: String,
        lockOrItemId: String,
        forceBySupervisor: Boolean = false,
        sessionId: String = "",
        reason: String = "Liberación administrativa de partida",
    ): Result<Unit> {
        val uid = requireUserId()
        if (useSupabase) {
            return try {
                val http = supabaseHttp()
                if (forceBySupervisor) {
                    require(actor.roleEnum.canApproveCorrections()) {
                        "Solo un supervisor o administrador puede liberar reservas de otro empleado."
                    }
                    val targetItemId = if (lockOrItemId.startsWith("${invoiceId}__")) {
                        lockOrItemId.removePrefix("${invoiceId}__")
                    } else {
                        lockOrItemId
                    }
                    http.rpc(
                        "fn_admin_force_release_count_lock",
                        JSONObject().apply {
                            put("p_invoice_id", invoiceId)
                            put("p_item_id", targetItemId)
                            put("p_reason", reason.trim().ifBlank { "Liberación administrativa de partida" }.take(300))
                        },
                    )
                } else {
                    http.rpc(
                        "fn_release_count_lock",
                        JSONObject().apply {
                            put("p_invoice_id", invoiceId)
                            put("p_item_id", lockOrItemId)
                            put("p_session_id", sessionId.trim())
                        },
                    )
                }
                notifyLocalMutation("count_locks")
                notifyLocalMutation("physical_lot_reservations")
                notifyLocalMutation("invoice_items")
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
        val lockDocId = if (lockOrItemId.contains("__")) lockOrItemId else "${lockOrItemId}__${uid}".take(120)
        val lockPath = "invoices/$invoiceId/locks/$lockDocId"
        if (!forceBySupervisor && FirestoreQuotaGuard.isQuotaCooldownActive()) {
            return Result.success(Unit)
        }
        return try {
            val lockRef = db.collection("invoices").document(invoiceId).collection("locks").document(lockDocId)
            if (forceBySupervisor) {
                require(actor.roleEnum.canApproveCorrections()) {
                    "Solo un supervisor o administrador puede liberar reservas de otro empleado."
                }
                var releasedOwnerName: String? = null
                db.runTransaction { tx ->
                    val lockSnap = tx.get(lockRef)
                    if (!lockSnap.exists()) return@runTransaction
                    releasedOwnerName = lockSnap.getString("lockedByName")
                    tx.update(
                        lockRef,
                        mapOf(
                            "active" to false,
                            "expiresAtEpochMs" to 0L,
                            "updatedAt" to FieldValue.serverTimestamp(),
                        ),
                    )
                }.await()
                if (releasedOwnerName != null) {
                    writeAuditLog(
                        actor = actor,
                        action = "LOCK_FORCE_RELEASED",
                        targetCollection = "invoices/$invoiceId/locks",
                        targetId = lockDocId,
                        summary = "Sesión de revisión liberada por supervisor (empleado: $releasedOwnerName).",
                    )
                }
            } else {
                // Liberación propia directa sin lectura previa en transacción
                try {
                    lockRef.update(
                        mapOf(
                            "active" to false,
                            "expiresAtEpochMs" to 0L,
                            "updatedAt" to FieldValue.serverTimestamp(),
                        ),
                    ).await()
                } catch (e: FirebaseFirestoreException) {
                    if (e.code != FirebaseFirestoreException.Code.NOT_FOUND) throw e
                }
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, lockPath)
            Result.failure(e)
        }
    }

    // --- CONCURRENT PARTIAL / TOTAL RECEPTION MOVEMENTS ---

    suspend fun submitReceptionMovement(
        actor: UserAccount,
        invoiceId: String,
        itemId: String,
        operationId: String,
        receivedQuantity: Int,
        shelfQuantity: Int,
        allocations: List<WarehouseStorageAllocation>,
        zeroConfirmed: Boolean,
        observations: String,
        boxOrLotId: String,
        evidencePhotos: List<EvidencePhotoRecord>,
        receivedAtDeviceMs: Long = System.currentTimeMillis(),
        accommodatedAtDeviceMs: Long = System.currentTimeMillis(),
        sessionId: String = "",
        markComplete: Boolean = false,
    ): Result<Unit> {
        if (useSupabase) {
            return submitReceptionMovementSupabase(
                actor = actor,
                invoiceId = invoiceId,
                itemId = itemId,
                operationId = operationId,
                receivedQuantity = receivedQuantity,
                shelfQuantity = shelfQuantity,
                allocations = allocations,
                zeroConfirmed = zeroConfirmed,
                observations = observations,
                boxOrLotId = boxOrLotId,
                evidencePhotos = evidencePhotos,
                receivedAtDeviceMs = receivedAtDeviceMs,
                accommodatedAtDeviceMs = accommodatedAtDeviceMs,
                sessionId = sessionId,
                markComplete = markComplete,
            )
        }
        val itemPath = "invoices/$invoiceId/items/$itemId"
        if (FirestoreQuotaGuard.isQuotaCooldownActive()) {
            return Result.failure(QuotaCooldownException())
        }
        return try {
            val uid = requireUserId()
            // Revalidación de estado operativo en vivo antes de registrar cualquier movimiento (§9)
            val liveUserSnap = db.collection("users").document(uid).get().await()
            FirestoreDiagnostics.recordSingleGet("movement_verify_user", liveUserSnap.exists())
            val liveUser = liveUserSnap.toObject(UserAccount::class.java)
            if (liveUser == null || !liveUser.isOperational) {
                throw IllegalStateException("Tu cuenta ya no está activa o fue suspendida por administración.")
            }

            val cleanOpId = operationId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(120)
            require(cleanOpId.length >= 6) { "Identificador de operación inválido." }

            val warehouseQty = allocations.sumOf { it.quantity.toInt() }
            require(shelfQuantity + warehouseQty == receivedQuantity) {
                "La suma de anaquel ($shelfQuantity) y bodegas ($warehouseQty) debe coincidir con $receivedQuantity piezas."
            }

            val invoiceRef = db.collection("invoices").document(invoiceId)
            val itemRef = invoiceRef.collection("items").document(itemId)
            val lockRef = invoiceRef.collection("locks").document("${itemId}__${uid}".take(120))
            val opRef = db.collection("operationIds").document(cleanOpId)
            val movementRef = invoiceRef.collection("movements").document(cleanOpId)
            val topMovementRef = db.collection("receptionMovements").document(cleanOpId)
            val participantRef = invoiceRef.collection("participants").document(uid)
            val countRecordRef = db.collection("countRecords").document(cleanOpId)
            val cleanLot = CodeInterpreter.normalize(boxOrLotId)
            val lotRef = if (cleanLot.isNotBlank()) {
                invoiceRef.collection("physicalLots").document("${itemId}_$cleanLot".take(120))
            } else null

            // Lee partidas y movimientos previos para calcular agregación sin perder los de otros empleados
            val allItemsSnap = invoiceRef.collection("items")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .get()
                .await()
            FirestoreDiagnostics.recordQueryRead("movement_load_items", allItemsSnap.size())
            val allItems = allItemsSnap.toObjects(InvoiceItem::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            val priorMovementsSnap = invoiceRef.collection("movements")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .get()
                .await()
            FirestoreDiagnostics.recordQueryRead("movement_load_prior", priorMovementsSnap.size())
            val priorMovements = priorMovementsSnap.toObjects(ReceptionMovement::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)

            var capturedCode = ""
            var itemNowExactOrOver = false

            db.runTransaction { tx ->
                val opSnap = tx.get(opRef)
                if (opSnap.exists()) return@runTransaction

                val invoiceSnap = tx.get(invoiceRef)
                val itemSnap = tx.get(itemRef)
                val lockSnap = tx.get(lockRef)
                val partSnap = tx.get(participantRef)
                val lotSnap = lotRef?.let { tx.get(it) }

                if (!invoiceSnap.exists()) throw IllegalStateException("La factura no existe.")
                val invStatus = InvoiceStatus.fromRaw(invoiceSnap.getString("status"))
                if (!invStatus.isOpenForCounting()) {
                    throw IllegalStateException("La recepción está ${invStatus.labelEs.lowercase()} y ya no acepta movimientos.")
                }
                if (!itemSnap.exists()) throw IllegalStateException("La partida no existe en esta factura.")
                if (itemSnap.getBoolean("excludedNonInventory") == true) {
                    throw IllegalStateException("Esta partida fue marcada como concepto no inventariable.")
                }

                if (lotSnap != null && lotSnap.exists()) {
                    val lotStatus = lotSnap.getString("status")
                    val ownerUid = lotSnap.getString("reservedByUid").orEmpty()
                    val ownerName = lotSnap.getString("reservedByName") ?: "otro compañero"
                    if (lotStatus == "CONFIRMED") {
                        throw DuplicateLotException(boxOrLotId.trim(), ownerName)
                    }
                    if (lotStatus == "IN_PROCESS" && ownerUid != uid) {
                        throw ItemLockedByOtherException(ownerName)
                    }
                }

                val capturedFolio = invoiceSnap.getString("folio").orEmpty()
                capturedCode = itemSnap.getString("productCode").orEmpty()
                val capturedDesc = itemSnap.getString("description").orEmpty()
                val expectedQty = itemSnap.getLong("expectedQuantity") ?: 0L
                val currentVersion = itemSnap.getLong("version") ?: 1L
                val currentItemObj = itemSnap.toObject(InvoiceItem::class.java) ?: InvoiceItem(id = itemId, expectedQuantity = expectedQty)

                val recordType = when {
                    receivedQuantity == 0 && zeroConfirmed -> "NO_ARRIVAL_CONFIRMATION"
                    else -> "PARTIAL_RECEPTION"
                }

                val allocMaps = allocations.map { alloc ->
                    mutableMapOf<String, Any?>(
                        "warehouseId" to alloc.warehouseId,
                        "warehouseName" to alloc.warehouseName,
                        "quantity" to alloc.quantity,
                        "boxOrLotId" to alloc.boxOrLotId,
                        "evidencePhotoId" to alloc.evidencePhotoId,
                        "evidenceStoragePath" to alloc.evidenceStoragePath,
                        "evidenceThumbnailUri" to alloc.evidenceThumbnailUri,
                    ).filterValues { it != null }
                }

                val newMovementObj = ReceptionMovement(
                    id = cleanOpId,
                    operationId = cleanOpId,
                    invoiceId = invoiceId,
                    invoiceFolio = capturedFolio,
                    itemId = itemId,
                    internalProductId = currentItemObj.internalProductId,
                    providerCode = capturedCode,
                    catalogCode1 = currentItemObj.catalogCode1,
                    catalogCode2 = currentItemObj.catalogCode2,
                    invoiceDescription = capturedDesc,
                    masterProductName = currentItemObj.matchedProductName,
                    expectedInvoiceQuantity = expectedQty,
                    receivedQuantity = receivedQuantity.toLong(),
                    shelfQuantity = shelfQuantity.toLong(),
                    warehouseQuantity = warehouseQty.toLong(),
                    allocations = allocations,
                    warehouseIds = allocations.map { it.warehouseId }.distinct(),
                    evidencePhotoIds = evidencePhotos.map { it.photoId }.distinct(),
                    boxOrLotId = boxOrLotId.trim().ifBlank { null },
                    employeeUid = uid,
                    employeeName = liveUser.displayName.take(120),
                    receivedAtDeviceMs = receivedAtDeviceMs,
                    accommodatedAtDeviceMs = accommodatedAtDeviceMs,
                    recordType = recordType,
                    observations = observations.trim().take(1000).ifBlank { null },
                    status = "CONFIRMED",
                )

                val combinedMovements = priorMovements.filter { it.operationId != cleanOpId } + newMovementObj
                val itemAgg = ReceptionCalculator.aggregateItemMovements(currentItemObj, combinedMovements, invoiceIsClosed = false)
                itemNowExactOrOver = itemAgg.totalReceived >= expectedQty

                val nextItem = currentItemObj.copy(
                    status = itemAgg.status.name,
                    receivedQuantity = itemAgg.totalReceived,
                    shelfQuantity = itemAgg.totalShelf,
                    warehouseQuantity = itemAgg.totalWarehouse,
                    difference = itemAgg.difference,
                    movementCount = itemAgg.movementCount.toLong(),
                    zeroConfirmed = zeroConfirmed || currentItemObj.zeroConfirmed,
                    countedByUid = uid,
                    warehouseSummary = itemAgg.warehouseBreakdown.entries.joinToString(", ") { "${it.key}: ${it.value}" }.ifBlank { null },
                )
                val updatedItemsList = allItems.map { if (it.id == itemId) nextItem else it }
                val invoiceTotals = ReceptionCalculator.computeInvoiceTotals(updatedItemsList, combinedMovements, invoiceIsClosed = false)

                val nextInvoiceStatus = when {
                    invoiceTotals.pendingCodes == 0L && invoiceTotals.partialCodes == 0L -> InvoiceStatus.PENDING_CLOSURE.name
                    else -> InvoiceStatus.IN_PROGRESS.name
                }

                // ALL WRITES AFTER READS
                tx.set(
                    opRef,
                    mapOf(
                        "operationId" to cleanOpId,
                        "invoiceId" to invoiceId,
                        "itemId" to itemId,
                        "actorUid" to uid,
                        "organizationId" to MATHERRAM_ORG_ID,
                        "createdAt" to FieldValue.serverTimestamp(),
                    ),
                )

                val movementPayload = mutableMapOf<String, Any?>(
                    "operationId" to cleanOpId,
                    "invoiceId" to invoiceId,
                    "invoiceFolio" to capturedFolio,
                    "itemId" to itemId,
                    "internalProductId" to currentItemObj.internalProductId,
                    "providerCode" to capturedCode,
                    "catalogCode1" to currentItemObj.catalogCode1,
                    "catalogCode2" to currentItemObj.catalogCode2,
                    "invoiceDescription" to capturedDesc,
                    "masterProductName" to currentItemObj.matchedProductName,
                    "expectedInvoiceQuantity" to expectedQty,
                    "receivedQuantity" to receivedQuantity.toLong(),
                    "shelfQuantity" to shelfQuantity.toLong(),
                    "warehouseQuantity" to warehouseQty.toLong(),
                    "allocations" to allocMaps,
                    "warehouseIds" to newMovementObj.warehouseIds,
                    "evidencePhotoIds" to newMovementObj.evidencePhotoIds,
                    "boxOrLotId" to newMovementObj.boxOrLotId,
                    "employeeUid" to uid,
                    "employeeName" to liveUser.displayName.take(120),
                    "receivedAtDeviceMs" to receivedAtDeviceMs,
                    "accommodatedAtDeviceMs" to accommodatedAtDeviceMs,
                    "recordType" to recordType,
                    "observations" to newMovementObj.observations,
                    "status" to "CONFIRMED",
                    "organizationId" to MATHERRAM_ORG_ID,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                ).filterValues { it != null }
                tx.set(movementRef, movementPayload)
                tx.set(topMovementRef, movementPayload)

                // Registro de compatibilidad en ledger histórico
                val countRecordType = if (recordType == "NO_ARRIVAL_CONFIRMATION") "INITIAL_COUNT" else "PARTIAL_RECEPTION"
                val countPayload = mutableMapOf<String, Any?>(
                    "operationId" to cleanOpId,
                    "invoiceId" to invoiceId,
                    "invoiceFolio" to capturedFolio,
                    "itemId" to itemId,
                    "productCode" to capturedCode,
                    "productDescription" to capturedDesc,
                    "employeeUid" to uid,
                    "employeeName" to liveUser.displayName.take(120),
                    "expectedQuantity" to expectedQty,
                    "receivedQuantity" to receivedQuantity.toLong(),
                    "shelfQuantity" to shelfQuantity.toLong(),
                    "warehouseQuantity" to warehouseQty.toLong(),
                    "difference" to (receivedQuantity.toLong() - expectedQty),
                    "recordType" to countRecordType,
                    "observations" to newMovementObj.observations,
                    "evidencePhotoUri" to evidencePhotos.firstOrNull()?.storagePath,
                    "organizationId" to MATHERRAM_ORG_ID,
                    "createdAt" to FieldValue.serverTimestamp(),
                ).filterValues { it != null }
                tx.set(countRecordRef, countPayload)

                // Metadatos de fotografías de evidencia (inmutables para empleados)
                evidencePhotos.forEach { photo ->
                    val photoRef = db.collection("evidencePhotos").document(photo.photoId)
                    val pPayload = mutableMapOf<String, Any?>(
                        "photoId" to photo.photoId,
                        "invoiceId" to invoiceId,
                        "itemId" to itemId,
                        "movementId" to cleanOpId,
                        "productCode" to capturedCode,
                        "internalProductId" to currentItemObj.internalProductId,
                        "warehouseId" to photo.warehouseId,
                        "boxOrLotId" to photo.boxOrLotId,
                        "storedQuantity" to photo.storedQuantity,
                        "employeeUid" to uid,
                        "employeeName" to liveUser.displayName.take(120),
                        "storagePath" to photo.storagePath,
                        "thumbnailStoragePath" to photo.thumbnailStoragePath,
                        "compressedBytes" to photo.compressedBytes,
                        "widthPx" to photo.widthPx,
                        "heightPx" to photo.heightPx,
                        "legibilityExceptionUsed" to photo.legibilityExceptionUsed,
                        "reusedFromPhotoId" to photo.reusedFromPhotoId,
                        "status" to "CONFIRMED",
                        "organizationId" to MATHERRAM_ORG_ID,
                        "createdAt" to FieldValue.serverTimestamp(),
                    ).filterValues { it != null }
                    tx.set(photoRef, pPayload)
                }

                // Actualiza lote físico como CONFIRMED para evitar duplicar misma caja
                if (lotRef != null) {
                    tx.set(
                        lotRef,
                        mapOf(
                            "invoiceId" to invoiceId,
                            "itemId" to itemId,
                            "lotKey" to cleanLot,
                            "rawLotLabel" to boxOrLotId.trim().take(64),
                            "status" to "CONFIRMED",
                            "reservedByUid" to uid,
                            "reservedByName" to liveUser.displayName.take(120),
                            "operationId" to cleanOpId,
                            "quantity" to receivedQuantity.toLong(),
                            "organizationId" to MATHERRAM_ORG_ID,
                            "createdAt" to (if (lotSnap?.exists() == true) lotSnap.getTimestamp("createdAt") ?: FieldValue.serverTimestamp() else FieldValue.serverTimestamp()),
                            "updatedAt" to FieldValue.serverTimestamp(),
                        ),
                    )
                }

                // Participante de recepción (si ya estaba finalizado, reactiva automáticamente al capturar un nuevo movimiento)
                val myMoves = combinedMovements.filter { it.employeeUid == uid && it.status != "SUPERSEDED" }
                val partMap = mutableMapOf<String, Any?>(
                    "invoiceId" to invoiceId,
                    "userId" to uid,
                    "displayName" to liveUser.displayName.take(120),
                    "role" to liveUser.role,
                    "status" to ParticipantStatus.ACTIVE.name,
                    "movementCount" to myMoves.size.toLong(),
                    "distinctItemsCount" to myMoves.map { it.itemId }.toSet().size.toLong(),
                    "totalReceivedPieces" to myMoves.sumOf { it.receivedQuantity },
                    "totalShelfPieces" to myMoves.sumOf { it.shelfQuantity },
                    "totalWarehousePieces" to myMoves.sumOf { it.warehouseQuantity },
                    "organizationId" to MATHERRAM_ORG_ID,
                    "startedAt" to (if (partSnap.exists()) partSnap.getTimestamp("startedAt") ?: FieldValue.serverTimestamp() else FieldValue.serverTimestamp()),
                    "updatedAt" to FieldValue.serverTimestamp(),
                ).filterValues { it != null }
                tx.set(participantRef, partMap)

                // Actualización agregada atómica de la partida
                tx.update(
                    itemRef,
                    mapOf(
                        "status" to itemAgg.status.name,
                        "receivedQuantity" to itemAgg.totalReceived,
                        "shelfQuantity" to itemAgg.totalShelf,
                        "warehouseQuantity" to itemAgg.totalWarehouse,
                        "difference" to itemAgg.difference,
                        "movementCount" to itemAgg.movementCount.toLong(),
                        "zeroConfirmed" to nextItem.zeroConfirmed,
                        "countedByUid" to uid,
                        "countedByName" to liveUser.displayName.take(120),
                        "countedAt" to FieldValue.serverTimestamp(),
                        "observations" to newMovementObj.observations,
                        "evidencePhotoUri" to evidencePhotos.firstOrNull()?.storagePath,
                        "warehouseSummary" to nextItem.warehouseSummary,
                        "lockedByUid" to null,
                        "lockedByName" to null,
                        "lockSessionId" to null,
                        "lockExpiresAtEpochMs" to null,
                        "lastOperationId" to cleanOpId,
                        "version" to (currentVersion + 1L),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                )

                if (lockSnap.exists()) {
                    tx.update(
                        lockRef,
                        mapOf(
                            "active" to false,
                            "expiresAtEpochMs" to 0L,
                            "updatedAt" to FieldValue.serverTimestamp(),
                        ),
                    )
                }

                val invoiceUpdate = mutableMapOf<String, Any>(
                    "status" to nextInvoiceStatus,
                    "reviewedCodes" to invoiceTotals.reviewedCodes,
                    "partialCodes" to invoiceTotals.partialCodes,
                    "correctCodes" to invoiceTotals.correctCodes,
                    "shortageCodes" to invoiceTotals.shortageCodes,
                    "overageCodes" to invoiceTotals.overageCodes,
                    "discrepancyCodes" to invoiceTotals.discrepancyCodes,
                    "pendingCodes" to invoiceTotals.pendingCodes,
                    "totalReceivedPieces" to invoiceTotals.totalReceivedPieces,
                    "totalShortagePieces" to invoiceTotals.totalShortagePieces,
                    "totalOveragePieces" to invoiceTotals.totalOveragePieces,
                    "totalShelfPieces" to invoiceTotals.totalShelfPieces,
                    "totalWarehousePieces" to invoiceTotals.totalWarehousePieces,
                    "movementCount" to invoiceTotals.movementCount,
                    "participantUids" to invoiceTotals.participantUids,
                    "participantNames" to invoiceTotals.participantNames,
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
                if (invoiceSnap.getTimestamp("startedAt") == null) {
                    invoiceUpdate["startedAt"] = FieldValue.serverTimestamp()
                }
                tx.update(invoiceRef, invoiceUpdate)
            }.await()
            FirestoreDiagnostics.recordSingleGet("movement_tx_op_check", true)
            FirestoreDiagnostics.recordWrite(
                "movement_tx_commit",
                6 + evidencePhotos.size + (if (lotRef != null) 1 else 0),
            )

            val whDesc = allocations.joinToString(", ") { "${it.warehouseId}:${it.quantity}" }.ifBlank { "Solo anaquel" }
            writeAuditLog(
                actor = actor,
                action = "MOVEMENT_CONFIRMED",
                targetCollection = "invoices/$invoiceId/movements",
                targetId = cleanOpId,
                summary = "Movimiento en código $capturedCode: +$receivedQuantity pzas (anaquel $shelfQuantity / $whDesc).",
            )
            FirestoreQuotaGuard.clearQuotaExhausted()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, itemPath)
            Result.failure(e)
        }
    }

    private suspend fun submitReceptionMovementSupabase(
        actor: UserAccount,
        invoiceId: String,
        itemId: String,
        operationId: String,
        receivedQuantity: Int,
        shelfQuantity: Int,
        allocations: List<WarehouseStorageAllocation>,
        zeroConfirmed: Boolean,
        observations: String,
        boxOrLotId: String,
        evidencePhotos: List<EvidencePhotoRecord>,
        receivedAtDeviceMs: Long,
        accommodatedAtDeviceMs: Long,
        sessionId: String = "",
        markComplete: Boolean = false,
    ): Result<Unit> {
        val uid = requireUserId()
        val cleanOpId = operationId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(120)
        require(cleanOpId.length >= 6) { "Identificador de operación inválido." }

        val warehouseQty = allocations.sumOf { it.quantity.toInt() }
        require(shelfQuantity + warehouseQty == receivedQuantity) {
            "La suma de anaquel ($shelfQuantity) y bodegas ($warehouseQty) debe coincidir con $receivedQuantity piezas."
        }

        val allocsJson = JSONArray().apply {
            allocations.forEach { alloc ->
                put(
                    JSONObject().apply {
                        put("warehouseId", alloc.warehouseId)
                        put("warehouseName", alloc.warehouseName)
                        put("quantity", alloc.quantity)
                        if (!alloc.boxOrLotId.isNullOrBlank()) put("boxOrLotId", alloc.boxOrLotId)
                        if (!alloc.evidencePhotoId.isNullOrBlank()) put("evidencePhotoId", alloc.evidencePhotoId)
                        if (!alloc.evidenceStoragePath.isNullOrBlank()) put("evidenceStoragePath", alloc.evidenceStoragePath)
                        if (!alloc.evidenceThumbnailUri.isNullOrBlank()) put("evidenceThumbnailUri", alloc.evidenceThumbnailUri)
                    },
                )
            }
        }
        val evidenceIdsJson = JSONArray().apply {
            evidencePhotos.map { it.photoId }.distinct().forEach { put(it) }
        }
        val evidencePhotosJson = JSONArray().apply {
            evidencePhotos.forEach { photo ->
                put(
                    JSONObject().apply {
                        put("id", photo.photoId)
                        put("photo_id", photo.photoId)
                        put("invoice_id", invoiceId)
                        put("item_id", itemId)
                        put("movement_id", cleanOpId)
                        put("product_code", photo.productCode)
                        if (!photo.internalProductId.isNullOrBlank()) put("internal_product_id", photo.internalProductId)
                        put("warehouse_id", photo.warehouseId)
                        if (!photo.boxOrLotId.isNullOrBlank()) put("box_or_lot_id", photo.boxOrLotId)
                        put("stored_quantity", photo.storedQuantity)
                        put("employee_uid", uid)
                        put("employee_name", actor.displayName.take(120))
                        put("storage_path", photo.storagePath)
                        if (!photo.thumbnailStoragePath.isNullOrBlank()) put("thumbnail_storage_path", photo.thumbnailStoragePath)
                        if (!photo.driveFileId.isNullOrBlank()) put("drive_file_id", photo.driveFileId)
                        if (!photo.sha256Hash.isNullOrBlank()) put("sha256_hash", photo.sha256Hash)
                        put("compressed_bytes", photo.compressedBytes)
                        put("width_px", photo.widthPx)
                        put("height_px", photo.heightPx)
                        put("legibility_exception_used", photo.legibilityExceptionUsed)
                        if (!photo.reusedFromPhotoId.isNullOrBlank()) put("reused_from_photo_id", photo.reusedFromPhotoId)
                        put("status", "CONFIRMED")
                        put("organization_id", MATHERRAM_ORG_ID)
                    },
                )
            }
        }

        val effectiveSessionId = sessionId.trim().ifBlank {
            appContext?.let { ctx ->
                runCatching { LocalPreferencesStore(ctx).getOrCreateDeviceSessionId(uid) }.getOrNull()
            }.orEmpty().ifBlank { "dev_${cleanOpId.take(16)}" }
        }

        val rpcPayload = JSONObject().apply {
            put("p_operation_id", cleanOpId)
            put("p_invoice_id", invoiceId)
            put("p_item_id", itemId)
            put("p_received_delta", receivedQuantity.toLong())
            put("p_shelf_delta", shelfQuantity.toLong())
            put("p_warehouse_delta", warehouseQty.toLong())
            put("p_allocations", allocsJson)
            put("p_evidence_photo_ids", evidenceIdsJson)
            put("p_box_or_lot_id", boxOrLotId.trim().ifBlank { null } ?: JSONObject.NULL)
            put("p_observations", observations.trim().take(1000).ifBlank { null } ?: JSONObject.NULL)
            put("p_mark_complete", markComplete)
            put("p_zero_confirmed", zeroConfirmed)
            put("p_received_at_device_ms", receivedAtDeviceMs)
            put("p_accommodated_at_device_ms", accommodatedAtDeviceMs)
            put("p_session_id", effectiveSessionId)
            put("p_evidence_photos_payload", evidencePhotosJson)
        }

        return try {
            val http = supabaseHttp()
            if (markComplete) {
                http.requireBackendCapability(
                    check = { it.supportsDefinitiveShortage && it.supportsFullIdempotency },
                    featureName = "Cierre explícito de partida con faltante definitivo",
                )
            }
            http.rpc("fn_record_reception_movement_v2", rpcPayload)
            notifyLocalMutation("*")
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SupabaseException) {
            val transient = !e.isSchemaMissing &&
                (e.httpStatus == 0 || e.isServerPaused || e.isRateLimited || e.httpStatus >= 500)
            if (transient && appContext != null) {
                withContext(Dispatchers.IO) {
                    localCache()?.enqueuePendingSyncOp(
                        PendingSyncOp(
                            operationId = cleanOpId,
                            invoiceId = invoiceId,
                            itemId = itemId,
                            opType = SyncOpType.RECORD_MOVEMENT,
                            payloadJson = rpcPayload.toString(),
                            ownerUid = uid,
                            organizationId = actor.organizationId.ifBlank { MATHERRAM_ORG_ID },
                        ),
                    )
                    OfflineSyncWorker.schedule(appContext, immediate = false)
                }
                return Result.failure(
                    PendingSyncQueuedException(
                        "Sin conexión o servidor en pausa: el movimiento quedó en cola automática para sincronizarse al reconectar.",
                    ),
                )
            }
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun enqueueDurableMovementWithPhotos(
        actor: UserAccount,
        invoiceId: String,
        itemId: String,
        operationId: String,
        receivedQuantity: Int,
        shelfQuantity: Int,
        allocations: List<LocalStorageAllocationDraft>,
        existingInvoicePhotos: List<EvidencePhotoRecord>,
        receptionLabel: String,
        zeroConfirmed: Boolean,
        observations: String,
        boxOrLotId: String,
        sessionId: String = "",
        markComplete: Boolean = false,
        scheduleWorker: Boolean = true,
    ): Result<Unit> {
        val cache = localCache()
            ?: return Result.failure(IllegalStateException("Caché local no disponible."))
        return try {
            val uid = actor.userId.trim().ifBlank { requireUserId() }
            val orgId = actor.organizationId.trim().ifBlank { MATHERRAM_ORG_ID }
            val cleanOpId = operationId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(120)
            require(cleanOpId.length >= 6) { "Identificador de operación inválido." }

            val activeAllocs = allocations.filter { it.quantity > 0 && it.warehouseId.isNotBlank() }
            val warehouseQty = activeAllocs.sumOf { it.quantity }
            require(shelfQuantity + warehouseQty == receivedQuantity) {
                "La suma de anaquel ($shelfQuantity) y bodegas ($warehouseQty) debe coincidir con $receivedQuantity piezas."
            }

            val effectiveSessionId = sessionId.trim().ifBlank {
                appContext?.let { ctx ->
                    runCatching { LocalPreferencesStore(ctx).getOrCreateDeviceSessionId(uid) }.getOrNull()
                }.orEmpty().ifBlank { "dev_${cleanOpId.take(16)}" }
            }

            val nowMs = System.currentTimeMillis()
            val photoOpsToQueue = mutableListOf<PendingSyncOp>()
            val allocsJson = JSONArray()
            val evidenceIdsJson = JSONArray()
            val evidencePhotosJson = JSONArray()
            var previousPhotoOpId: String? = null

            for ((idx, alloc) in activeAllocs.withIndex()) {
                val loc = WarehouseCatalog.findById(alloc.warehouseId) ?: continue
                val effectiveBox = alloc.boxOrLotId.ifBlank { boxOrLotId }.trim().ifBlank { null }

                if (!alloc.uploadedStoragePath.isNullOrBlank()) {
                    val photoId = alloc.uploadedPhotoId?.takeIf { it.isNotBlank() }
                        ?: "ev_${cleanOpId.take(12)}_$idx"
                    evidenceIdsJson.put(photoId)
                    allocsJson.put(
                        JSONObject().apply {
                            put("warehouseId", loc.id)
                            put("warehouseName", loc.displayName)
                            put("quantity", alloc.quantity.toLong())
                            if (effectiveBox != null) put("boxOrLotId", effectiveBox)
                            put("evidencePhotoId", photoId)
                            put("evidenceStoragePath", alloc.uploadedStoragePath)
                        },
                    )
                    evidencePhotosJson.put(
                        JSONObject().apply {
                            put("id", photoId)
                            put("photo_id", photoId)
                            put("invoice_id", invoiceId)
                            put("item_id", itemId)
                            put("movement_id", cleanOpId)
                            put("warehouse_id", loc.id)
                            if (effectiveBox != null) put("box_or_lot_id", effectiveBox)
                            put("stored_quantity", alloc.quantity.toLong())
                            put("employee_uid", uid)
                            put("employee_name", actor.displayName.take(120))
                            put("storage_path", alloc.uploadedStoragePath)
                            put("compressed_bytes", alloc.compressedBytes)
                            put("legibility_exception_used", alloc.legibilityExceptionUsed)
                            if (!alloc.reusedFromPhotoId.isNullOrBlank()) put("reused_from_photo_id", alloc.reusedFromPhotoId)
                            put("status", "CONFIRMED")
                            put("organization_id", orgId)
                        },
                    )
                } else if (!alloc.compressedPhotoPath.isNullOrBlank()) {
                    val compFile = File(alloc.compressedPhotoPath)
                    require(compFile.exists() && compFile.length() > 0L) {
                        "Falta el archivo comprimido de la foto para ${loc.displayName}."
                    }
                    val derivedPhotoId = compFile.nameWithoutExtension
                    val photoOpId = "evop_${cleanOpId.take(24)}_${idx}_$derivedPhotoId"
                        .replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
                        .take(120)

                    photoOpsToQueue.add(
                        PendingSyncOp(
                            operationId = photoOpId,
                            invoiceId = invoiceId,
                            itemId = itemId,
                            opType = SyncOpType.UPLOAD_EVIDENCE_PHOTO,
                            payloadJson = JSONObject().apply {
                                put("photoId", derivedPhotoId)
                                put("localFilePath", compFile.absolutePath)
                                put("fileName", "${derivedPhotoId}.jpg")
                                put("mimeType", "image/jpeg")
                                put("warehouseId", loc.id)
                                put("storedQuantity", alloc.quantity.toLong())
                                put("movementOperationId", cleanOpId)
                                put("receptionLabel", receptionLabel)
                            }.toString(),
                            ownerUid = uid,
                            organizationId = orgId,
                            dependsOnOpId = previousPhotoOpId,
                        ),
                    )
                    previousPhotoOpId = photoOpId
                    evidenceIdsJson.put(derivedPhotoId)
                    allocsJson.put(
                        JSONObject().apply {
                            put("warehouseId", loc.id)
                            put("warehouseName", loc.displayName)
                            put("quantity", alloc.quantity.toLong())
                            if (effectiveBox != null) put("boxOrLotId", effectiveBox)
                            put("evidencePhotoId", derivedPhotoId)
                        },
                    )
                    evidencePhotosJson.put(
                        JSONObject().apply {
                            put("id", derivedPhotoId)
                            put("photo_id", derivedPhotoId)
                            put("invoice_id", invoiceId)
                            put("item_id", itemId)
                            put("movement_id", cleanOpId)
                            put("warehouse_id", loc.id)
                            if (effectiveBox != null) put("box_or_lot_id", effectiveBox)
                            put("stored_quantity", alloc.quantity.toLong())
                            put("employee_uid", uid)
                            put("employee_name", actor.displayName.take(120))
                            put("compressed_bytes", compFile.length())
                            put("legibility_exception_used", alloc.legibilityExceptionUsed)
                            put("status", "CONFIRMED")
                            put("organization_id", orgId)
                        },
                    )
                } else if (!alloc.reusedFromPhotoId.isNullOrBlank()) {
                    val reusedSource = existingInvoicePhotos.firstOrNull {
                        it.photoId == alloc.reusedFromPhotoId && it.invoiceId == invoiceId
                    } ?: return Result.failure(
                        IllegalStateException("No se encontró la fotografía reutilizada para ${loc.displayName}."),
                    )
                    val newPhotoId = "ev_${cleanOpId.take(10)}_${idx}_${UUID.randomUUID().toString().replace("-", "").take(6)}"
                    evidenceIdsJson.put(newPhotoId)
                    allocsJson.put(
                        JSONObject().apply {
                            put("warehouseId", loc.id)
                            put("warehouseName", loc.displayName)
                            put("quantity", alloc.quantity.toLong())
                            if (effectiveBox != null) put("boxOrLotId", effectiveBox)
                            put("evidencePhotoId", newPhotoId)
                            put("evidenceStoragePath", reusedSource.storagePath)
                        },
                    )
                    evidencePhotosJson.put(
                        JSONObject().apply {
                            put("id", newPhotoId)
                            put("photo_id", newPhotoId)
                            put("invoice_id", invoiceId)
                            put("item_id", itemId)
                            put("movement_id", cleanOpId)
                            put("warehouse_id", loc.id)
                            if (effectiveBox != null) put("box_or_lot_id", effectiveBox)
                            put("stored_quantity", alloc.quantity.toLong())
                            put("employee_uid", uid)
                            put("employee_name", actor.displayName.take(120))
                            put("storage_path", reusedSource.storagePath)
                            if (!reusedSource.thumbnailStoragePath.isNullOrBlank()) {
                                put("thumbnail_storage_path", reusedSource.thumbnailStoragePath)
                            }
                            if (!reusedSource.driveFileId.isNullOrBlank()) put("drive_file_id", reusedSource.driveFileId)
                            if (!reusedSource.sha256Hash.isNullOrBlank()) put("sha256_hash", reusedSource.sha256Hash)
                            put("compressed_bytes", reusedSource.compressedBytes)
                            put("legibility_exception_used", alloc.legibilityExceptionUsed)
                            put("reused_from_photo_id", alloc.reusedFromPhotoId)
                            put("status", "CONFIRMED")
                            put("organization_id", orgId)
                        },
                    )
                } else {
                    return Result.failure(
                        IllegalStateException("Falta evidencia fotográfica válida para ${loc.displayName}."),
                    )
                }
            }

            val rpcPayload = JSONObject().apply {
                put("p_operation_id", cleanOpId)
                put("p_invoice_id", invoiceId)
                put("p_item_id", itemId)
                put("p_received_delta", receivedQuantity.toLong())
                put("p_shelf_delta", shelfQuantity.toLong())
                put("p_warehouse_delta", warehouseQty.toLong())
                put("p_allocations", allocsJson)
                put("p_evidence_photo_ids", evidenceIdsJson)
                put("p_box_or_lot_id", boxOrLotId.trim().ifBlank { null } ?: JSONObject.NULL)
                put("p_observations", observations.trim().take(1000).ifBlank { null } ?: JSONObject.NULL)
                put("p_mark_complete", markComplete)
                put("p_zero_confirmed", zeroConfirmed)
                put("p_received_at_device_ms", nowMs)
                put("p_accommodated_at_device_ms", nowMs)
                put("p_session_id", effectiveSessionId)
                put("p_evidence_photos_payload", evidencePhotosJson)
            }

            withContext(Dispatchers.IO) {
                photoOpsToQueue.forEach { cache.enqueuePendingSyncOp(it) }
                cache.enqueuePendingSyncOp(
                    PendingSyncOp(
                        operationId = cleanOpId,
                        invoiceId = invoiceId,
                        itemId = itemId,
                        opType = SyncOpType.RECORD_MOVEMENT,
                        payloadJson = rpcPayload.toString(),
                        ownerUid = uid,
                        organizationId = orgId,
                        dependsOnOpId = previousPhotoOpId,
                    ),
                )
            }
            if (scheduleWorker && appContext != null) {
                OfflineSyncWorker.schedule(appContext, immediate = false)
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun finalizeItemShortage(
        actor: UserAccount,
        invoiceId: String,
        itemId: String,
        reason: String,
        operationId: String = "short_${itemId}_${UUID.randomUUID().toString().replace("-", "").take(12)}",
        sessionId: String = "",
    ): Result<ShortageFinalizationResult> {
        val uid = requireUserId()
        require(actor.isOperational) { "Tu cuenta no está activa para operar recepciones." }
        val cleanReason = reason.trim().take(1000)
        require(cleanReason.length >= 4) {
            "Indica un motivo de faltante definitivo (mínimo 4 caracteres)."
        }
        val cleanOpId = operationId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(120)
        val effectiveSessionId = sessionId.trim().ifBlank {
            appContext?.let { ctx ->
                runCatching { LocalPreferencesStore(ctx).getOrCreateDeviceSessionId(uid) }.getOrNull()
            }.orEmpty().ifBlank { "dev_${cleanOpId.take(16)}" }
        }
        if (!useSupabase) {
            return Result.failure(
                IllegalStateException("La confirmación transaccional de faltante definitivo requiere conexión con el servicio."),
            )
        }
        val rpcPayload = JSONObject().apply {
            put("p_operation_id", cleanOpId)
            put("p_invoice_id", invoiceId)
            put("p_item_id", itemId)
            put("p_reason", cleanReason)
            put("p_session_id", effectiveSessionId)
        }
        return try {
            val http = supabaseHttp()
            http.requireBackendCapability(
                check = { it.supportsDefinitiveShortage && it.supportsFullIdempotency },
                featureName = "Finalización explícita de faltante definitivo",
            )
            val raw = http.rpc("fn_finalize_item_shortage", rpcPayload)
            val obj = JSONObject(raw)
            val res = ShortageFinalizationResult(
                movementId = obj.optString("movement_id", cleanOpId),
                operationId = obj.optString("operation_id", cleanOpId),
                invoiceId = obj.optString("invoice_id", invoiceId),
                itemId = obj.optString("item_id", itemId),
                receivedQuantity = obj.optLong("received_quantity", 0L),
                expectedQuantity = obj.optLong("expected_quantity", 0L),
                difference = obj.optLong("difference", 0L),
                idempotentReplay = obj.optBoolean("idempotent_replay", false),
            )
            notifyLocalMutation("*")
            Result.success(res)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SupabaseException) {
            val transient = !e.isSchemaMissing &&
                (e.httpStatus == 0 || e.isServerPaused || e.isRateLimited || e.httpStatus >= 500)
            if (transient && appContext != null) {
                withContext(Dispatchers.IO) {
                    localCache()?.enqueuePendingSyncOp(
                        PendingSyncOp(
                            operationId = cleanOpId,
                            invoiceId = invoiceId,
                            itemId = itemId,
                            opType = SyncOpType.FINALIZE_SHORTAGE,
                            payloadJson = rpcPayload.toString(),
                            ownerUid = uid,
                        ),
                    )
                    OfflineSyncWorker.schedule(appContext, immediate = false)
                }
                return Result.failure(
                    PendingSyncQueuedException(
                        "Sin conexión: la confirmación de faltante definitivo quedó en cola automática para sincronizar al reconectar.",
                    ),
                )
            }
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Compatibilidad con llamadas heredadas de conteo simple (delega en movimientos concurrentes).
     */
    suspend fun confirmPhysicalCount(
        actor: UserAccount,
        invoiceId: String,
        itemId: String,
        operationId: String,
        receivedQuantity: Int,
        shelfQuantity: Int,
        zeroConfirmed: Boolean,
        observations: String,
        evidencePhotoUri: String?,
    ): Result<Unit> {
        val whQty = (receivedQuantity - shelfQuantity).coerceAtLeast(0)
        val allocations = if (whQty > 0) {
            listOf(
                WarehouseStorageAllocation(
                    warehouseId = "M1",
                    warehouseName = "Bodega M1",
                    quantity = whQty.toLong(),
                    evidenceStoragePath = evidencePhotoUri,
                ),
            )
        } else emptyList()
        return submitReceptionMovement(
            actor = actor,
            invoiceId = invoiceId,
            itemId = itemId,
            operationId = operationId,
            receivedQuantity = receivedQuantity,
            shelfQuantity = shelfQuantity,
            allocations = allocations,
            zeroConfirmed = zeroConfirmed,
            observations = observations,
            boxOrLotId = "",
            evidencePhotos = emptyList(),
        )
    }

    internal suspend fun writeAuditLog(
        actor: UserAccount,
        action: String,
        targetCollection: String,
        targetId: String,
        summary: String,
    ) {
        if (useSupabase) {
            // En Supabase las funciones RPC registran audit_logs transaccionalmente en el servidor.
            return
        }
        val logId = "aud_${UUID.randomUUID().toString().replace("-", "").take(20)}"
        val safeTarget = targetId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(120).ifBlank { "ref" }
        runCatching {
            db.collection("auditLogs").document(logId).set(
                mapOf(
                    "action" to action.take(64),
                    "actorUid" to actor.userId,
                    "actorName" to actor.displayName.take(120),
                    "actorRole" to actor.role,
                    "targetCollection" to targetCollection.take(64),
                    "targetId" to safeTarget,
                    "summary" to summary.take(600),
                    "organizationId" to MATHERRAM_ORG_ID,
                    "createdAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
            FirestoreDiagnostics.recordWrite("audit_log_write", 1)
        }
    }

    internal suspend fun emitOperationalNotification(
        targetRole: UserRole?,
        targetUid: String? = null,
        type: NotificationType,
        title: String,
        body: String,
        referenceCollection: String,
        referenceId: String,
        createdByUid: String,
    ) {
        if (useSupabase) {
            // En Supabase las notificaciones operativas se emiten de forma atómica desde los RPCs.
            return
        }
        val notifId = "ntf_${UUID.randomUUID().toString().replace("-", "").take(18)}"
        val roleStr = targetRole?.name ?: "USER"
        runCatching {
            db.collection("notifications").document(notifId).set(
                mutableMapOf<String, Any?>(
                    "targetRole" to roleStr,
                    "targetUid" to targetUid,
                    "type" to type.name,
                    "title" to title.take(160),
                    "body" to body.take(500),
                    "referenceCollection" to referenceCollection.take(64),
                    "referenceId" to referenceId.take(128),
                    "readByUids" to emptyList<String>(),
                    "createdByUid" to createdByUid,
                    "organizationId" to MATHERRAM_ORG_ID,
                    "createdAt" to FieldValue.serverTimestamp(),
                ).filterValues { it != null },
            ).await()
            FirestoreDiagnostics.recordWrite("notification_emit", 1)
        }
    }

    internal fun unwrapFirestoreError(error: Throwable): FirebaseFirestoreException? =
        generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
}
