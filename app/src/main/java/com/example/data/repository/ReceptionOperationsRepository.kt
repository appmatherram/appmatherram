package com.example.data.repository

import com.example.data.local.CatalogLocalCache
import com.example.data.local.LocalPreferencesStore
import com.example.data.remote.DeleteReceptionResult
import com.example.data.remote.EmptyFolderCleanupResult
import com.example.data.remote.GoogleDriveEdgeClient
import com.example.data.remote.OrphanRecoveryResult
import com.example.data.remote.RetryDriveDeletionsResult
import com.example.data.remote.ServerDriveDeletionItem
import com.example.data.remote.SupabaseException
import com.example.data.remote.SupabaseMappers.toCountLock
import com.example.data.remote.SupabaseMappers.toIncident
import com.example.data.remote.SupabaseMappers.toInvoice
import com.example.data.remote.SupabaseMappers.toInvoiceItem
import com.example.data.remote.SupabaseMappers.toPhysicalLotReservation
import com.example.data.remote.SupabaseMappers.toReceptionMovement
import com.example.data.remote.SupabaseMappers.toReceptionParticipant
import com.example.data.sync.OfflineSyncWorker
import com.example.data.sync.PendingSyncOp
import com.example.data.sync.SyncOpStatus
import com.example.data.sync.SyncOpType
import com.example.domain.catalog.CodeInterpreter
import com.example.domain.model.BarcodeMapping
import com.example.domain.model.CountLock
import com.example.domain.model.EvidencePhotoRecord
import com.example.domain.model.Incident
import com.example.domain.model.IncidentStatus
import com.example.domain.model.IncidentType
import com.example.domain.model.Invoice
import com.example.domain.model.InvoiceItem
import com.example.domain.model.InvoiceStatus
import com.example.domain.model.ItemCountStatus
import com.example.domain.model.MATHERRAM_ORG_ID
import com.example.domain.model.MasterProduct
import com.example.domain.model.NotificationType
import com.example.domain.model.ParticipantStatus
import com.example.domain.model.PhysicalLotReservation
import com.example.domain.model.ReceptionCalculator
import com.example.domain.model.ReceptionMovement
import com.example.domain.model.ReceptionParticipant
import com.example.domain.model.UserAccount
import com.example.domain.model.UserRole
import com.example.domain.model.WarehouseStorageAllocation
import com.example.security.FirestoreDiagnostics
import com.example.security.OperationType
import com.example.security.handleFirestoreError
import com.google.firebase.Firebase
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.snapshots
import com.google.firebase.storage.storage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlin.math.abs

/**
 * Resultados estructurados de localización de mercancía acomodada en bodegas M1..M1000 (§37).
 * Aclara explícitamente que las cantidades reflejan el histórico de recepción, NO existencia actual en vivo.
 */
data class MerchandiseLocationResult(
    val internalProductId: String?,
    val productName: String,
    val codes: List<String>,
    val movements: List<ReceptionMovement>,
    val totalStoredInWarehousesDuringReception: Long,
    val warehouseSummary: Map<String, Long>,
)

/**
 * Extensión modular de operaciones de recepción:
 * - Finalización, reincorporación y resolución de participación por empleado (§33)
 * - Búsqueda local indexada en SQLite + movimientos para localización de mercancía en M1..M1000 (§37)
 * - Incidencias, mercancía no facturada y correcciones autorizadas sin borrar movimientos originales (§36)
 * - Cierre validado, reapertura auditada, cancelación y catálogo de equivalencias de códigos de barras (§34)
 */
class ReceptionOperationsRepository(
    private val core: ReceptionRepository,
    private val localCache: CatalogLocalCache? = null,
) {
    private val db get() = core.db
    private fun effectiveLocalCache(): CatalogLocalCache? = localCache ?: core.localCache()
    private fun isoNow(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date())

    // --- MOVEMENTS BY EMPLOYEE & MERCHANDISE LOCATION ---

    suspend fun fetchMovementsByEmployeePage(
        employeeUid: String,
        lastDoc: DocumentSnapshot? = null,
        pageSize: Long = 30L,
        offset: Int = 0,
    ): Result<PagedResult<ReceptionMovement>> {
        return try {
            core.requireUserId()
            if (core.useSupabase) {
                val arr = core.supabaseHttp().restGet(
                    "reception_movements",
                    mapOf(
                        "organization_id" to "eq.$MATHERRAM_ORG_ID",
                        "employee_uid" to "eq.$employeeUid",
                        "order" to "created_at.desc",
                        "limit" to pageSize.toString(),
                        "offset" to offset.toString(),
                    ),
                )
                val items = List(arr.length()) { arr.optJSONObject(it).toReceptionMovement() }
                return Result.success(
                    PagedResult(
                        items = items,
                        lastSnapshot = null,
                        hasMore = items.size >= pageSize.toInt(),
                        nextOffset = offset + items.size,
                    ),
                )
            }
            var q = db.collection("receptionMovements")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .whereEqualTo("employeeUid", employeeUid)
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .limit(pageSize)
            if (lastDoc != null) q = q.startAfter(lastDoc)
            val snap = q.get().await()
            FirestoreDiagnostics.recordQueryRead("employee_movements_page_get", snap.size())
            val items = snap.toObjects(ReceptionMovement::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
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
            handleFirestoreError(e, OperationType.LIST, "receptionMovements")
            Result.failure(e)
        }
    }

    fun observeMovementsByEmployee(employeeUid: String): Flow<List<ReceptionMovement>> {
        if (core.useSupabase) {
            return core.observeViaRealtimeAndPoll(tables = setOf("reception_movements"), pollIntervalMs = 25_000L) {
                val arr = core.supabaseHttp().restGet(
                    "reception_movements",
                    mapOf(
                        "organization_id" to "eq.$MATHERRAM_ORG_ID",
                        "employee_uid" to "eq.$employeeUid",
                        "order" to "created_at.desc",
                        "limit" to "30",
                    ),
                )
                List(arr.length()) { arr.optJSONObject(it).toReceptionMovement() }
            }
        }
        return flow {
            val uid = core.requireUserId()
            val token = FirestoreDiagnostics.registerListener("employeeMovements")
            emitAll(
                db.collection("receptionMovements")
                    .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                    .whereEqualTo("employeeUid", employeeUid)
                    .orderBy("createdAt", Query.Direction.DESCENDING)
                    .limit(30)
                    .snapshots()
                    .map { snap ->
                        if (!snap.metadata.isFromCache) {
                            FirestoreDiagnostics.recordListenerEmission("employeeMovements", snap.size())
                        }
                        snap.toObjects(ReceptionMovement::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                    }
                    .onCompletion { FirestoreDiagnostics.unregisterListener(token) }
                    .catch { error ->
                        val firestoreError = core.unwrapFirestoreError(error)
                        if (firestoreError == null && error is CancellationException) throw error
                        if (core.auth.currentUser?.uid == uid) {
                            handleFirestoreError(firestoreError ?: error, OperationType.LIST, "receptionMovements")
                        }
                        throw error
                    },
            )
        }
    }

    suspend fun locateMerchandiseByQuery(rawQuery: String): Result<List<MerchandiseLocationResult>> {
        val query = rawQuery.trim()
        if (query.isBlank()) return Result.success(emptyList())
        return try {
            core.requireUserId()
            val normCode = CodeInterpreter.normalize(query)

            // 1. Resuelve productos maestros 100% en caché SQLite local (0 lecturas remotas al catálogo)
            val matchedProducts = linkedMapOf<String, MasterProduct>()
            effectiveLocalCache()?.let { cache ->
                if (normCode.isNotBlank()) {
                    cache.lookupByNormalizedCodes(listOf(normCode))[normCode]?.forEach { prod ->
                        matchedProducts[prod.internalProductId] = prod
                    }
                }
                cache.searchProductsLocal(query = query, limit = 10, offset = 0).forEach { prod ->
                    matchedProducts.putIfAbsent(prod.internalProductId, prod)
                }
                FirestoreDiagnostics.recordLocalSqliteSearch()
            }

            // 2. Consulta movimientos indexados por proveedor y por cada internalProductId encontrado
            val movements = linkedMapOf<String, ReceptionMovement>()
            if (core.useSupabase) {
                val byProvArr = core.supabaseHttp().restGet(
                    "reception_movements",
                    mapOf(
                        "organization_id" to "eq.$MATHERRAM_ORG_ID",
                        "provider_code" to "eq.$query",
                        "status" to "neq.SUPERSEDED",
                        "warehouse_quantity" to "gt.0",
                        "order" to "created_at.desc",
                        "limit" to "30",
                    ),
                )
                for (i in 0 until byProvArr.length()) {
                    val mv = byProvArr.optJSONObject(i).toReceptionMovement()
                    movements[mv.operationId.ifBlank { mv.id }] = mv
                }
                matchedProducts.keys.take(3).forEach { prodId ->
                    val byIdArr = core.supabaseHttp().restGet(
                        "reception_movements",
                        mapOf(
                            "organization_id" to "eq.$MATHERRAM_ORG_ID",
                            "internal_product_id" to "eq.$prodId",
                            "status" to "neq.SUPERSEDED",
                            "warehouse_quantity" to "gt.0",
                            "order" to "created_at.desc",
                            "limit" to "30",
                        ),
                    )
                    for (i in 0 until byIdArr.length()) {
                        val mv = byIdArr.optJSONObject(i).toReceptionMovement()
                        movements[mv.operationId.ifBlank { mv.id }] = mv
                    }
                }
            } else {
                val byProvSnap = db.collection("receptionMovements")
                    .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                    .whereEqualTo("providerCode", query)
                    .orderBy("createdAt", Query.Direction.DESCENDING)
                    .limit(30)
                    .get()
                    .await()
                FirestoreDiagnostics.recordQueryRead("locate_by_provider_code", byProvSnap.size())
                byProvSnap.toObjects(ReceptionMovement::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                    .filter { it.status != "SUPERSEDED" && it.warehouseQuantity > 0L }
                    .forEach { movements[it.operationId] = it }

                matchedProducts.keys.take(3).forEach { prodId ->
                    val byIdSnap = db.collection("receptionMovements")
                        .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                        .whereEqualTo("internalProductId", prodId)
                        .orderBy("createdAt", Query.Direction.DESCENDING)
                        .limit(30)
                        .get()
                        .await()
                    FirestoreDiagnostics.recordQueryRead("locate_by_product_id", byIdSnap.size())
                    byIdSnap.toObjects(ReceptionMovement::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .filter { it.status != "SUPERSEDED" && it.warehouseQuantity > 0L }
                        .forEach { movements[it.operationId] = it }
                }
            }

            val grouped = movements.values.groupBy { mv ->
                mv.internalProductId ?: mv.providerCode.ifBlank { mv.invoiceDescription }
            }

            val results = grouped.map { (key, mvs) ->
                val prod = matchedProducts[key]
                val breakdown = linkedMapOf<String, Long>()
                mvs.forEach { mv ->
                    mv.allocations.forEach { alloc ->
                        if (alloc.warehouseId.isNotBlank() && alloc.quantity > 0L) {
                            breakdown[alloc.warehouseId] = (breakdown[alloc.warehouseId] ?: 0L) + alloc.quantity
                        }
                    }
                }
                val first = mvs.first()
                MerchandiseLocationResult(
                    internalProductId = first.internalProductId,
                    productName = prod?.productName ?: first.masterProductName ?: first.invoiceDescription,
                    codes = listOfNotNull(
                        prod?.originalCode1,
                        prod?.originalCode2,
                        first.providerCode,
                        first.catalogCode1,
                        first.catalogCode2,
                    ).filter { it.isNotBlank() }.distinct(),
                    movements = mvs.sortedByDescending { it.createdAt ?: Timestamp(0, 0) },
                    totalStoredInWarehousesDuringReception = mvs.sumOf { it.warehouseQuantity },
                    warehouseSummary = breakdown,
                )
            }
            Result.success(results)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, "receptionMovements")
            Result.failure(e)
        }
    }

    // --- PARTICIPANT LIFECYCLE (§33) ---

    suspend fun finishMyParticipation(
        actor: UserAccount,
        invoiceId: String,
        pendingLocalDraftCountForInvoice: Int,
        pendingUploadCountForInvoice: Int,
        pendingOfflineSyncCountForInvoice: Int = 0,
    ): Result<Unit> {
        val uid = core.requireUserId()
        val path = "invoices/$invoiceId/participants/$uid"
        return try {
            require(pendingLocalDraftCountForInvoice == 0) {
                "Tienes $pendingLocalDraftCountForInvoice borradores locales sin confirmar en esta factura."
            }
            require(pendingUploadCountForInvoice == 0) {
                "Aún tienes $pendingUploadCountForInvoice evidencias fotográficas pendientes de subir."
            }
            val effectivePendingOffline = maxOf(
                pendingOfflineSyncCountForInvoice,
                effectiveLocalCache()?.getPendingSyncCountForInvoice(invoiceId) ?: 0,
            )
            require(effectivePendingOffline == 0) {
                "Tienes $effectivePendingOffline operaciones en cola offline sin sincronizar para esta factura."
            }

            if (core.useSupabase) {
                val nowMs = System.currentTimeMillis()
                val locksArr = core.supabaseHttp().restGet(
                    "count_locks",
                    mapOf("invoice_id" to "eq.$invoiceId", "active" to "eq.true"),
                )
                val locks = List(locksArr.length()) { locksArr.optJSONObject(it).toCountLock() }
                val myActiveLock = locks.firstOrNull { it.lockedByUid == uid && it.isEffectivelyActive(nowMs) }
                if (myActiveLock != null) {
                    throw IllegalStateException("Cierra tu pantalla de conteo activa antes de finalizar tu participación.")
                }

                val invArr = core.supabaseHttp().restGet("invoices", mapOf("id" to "eq.$invoiceId", "limit" to "1"))
                val folio = invArr.optJSONObject(0)?.optString("folio", "").orEmpty()
                val nowIso = isoNow()

                val existingPartArr = core.supabaseHttp().restGet(
                    "reception_participants",
                    mapOf("invoice_id" to "eq.$invoiceId", "user_id" to "eq.$uid", "limit" to "1"),
                )
                if (existingPartArr.length() > 0) {
                    core.supabaseHttp().restPatch(
                        "reception_participants",
                        mapOf("invoice_id" to "eq.$invoiceId", "user_id" to "eq.$uid"),
                        JSONObject().apply {
                            put("status", ParticipantStatus.FINISHED.name)
                            put("finished_at", nowIso)
                            put("updated_at", nowIso)
                        }.toString(),
                    )
                } else {
                    core.supabaseHttp().restUpsert(
                        "reception_participants",
                        JSONArray().put(
                            JSONObject().apply {
                                put("id", "${invoiceId}__$uid")
                                put("invoice_id", invoiceId)
                                put("user_id", uid)
                                put("display_name", actor.displayName.take(120))
                                put("role", actor.role)
                                put("status", ParticipantStatus.FINISHED.name)
                                put("movement_count", 0L)
                                put("distinct_items_count", 0L)
                                put("total_received_pieces", 0L)
                                put("total_shelf_pieces", 0L)
                                put("total_warehouse_pieces", 0L)
                                put("organization_id", MATHERRAM_ORG_ID)
                                put("started_at", nowIso)
                                put("finished_at", nowIso)
                                put("updated_at", nowIso)
                            },
                        ).toString(),
                        onConflict = "invoice_id,user_id",
                    )
                }
                core.notifyLocalMutation("reception_participants")
                core.writeAuditLog(
                    actor,
                    "PARTICIPATION_FINISHED",
                    "reception_participants",
                    uid,
                    "${actor.displayName} finalizó su participación en la factura $folio.",
                )
                val allPartsArr = core.supabaseHttp().restGet(
                    "reception_participants",
                    mapOf("invoice_id" to "eq.$invoiceId"),
                )
                val allParticipants = List(allPartsArr.length()) { allPartsArr.optJSONObject(it).toReceptionParticipant() }
                if (allParticipants.isNotEmpty() && allParticipants.none { it.statusEnum.isOpen() }) {
                    core.emitOperationalNotification(
                        targetRole = UserRole.SUPERVISOR,
                        type = NotificationType.READY_FOR_CLOSURE,
                        title = "Recepción lista para revisión y cierre · $folio",
                        body = "Todos los participantes finalizaron en la factura $folio.",
                        referenceCollection = "invoices",
                        referenceId = invoiceId,
                        createdByUid = uid,
                    )
                }
                return Result.success(Unit)
            }

            val invRef = db.collection("invoices").document(invoiceId)
            val locksSnap = invRef.collection("locks")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .get()
                .await()
            val nowMs = System.currentTimeMillis()
            val myActiveLock = locksSnap.toObjects(CountLock::class.java)
                .firstOrNull { it.lockedByUid == uid && it.isEffectivelyActive(nowMs) }
            if (myActiveLock != null) {
                throw IllegalStateException("Cierra tu pantalla de conteo activa antes de finalizar tu participación.")
            }

            val partRef = invRef.collection("participants").document(uid)
            val snap = partRef.get().await()
            val invSnap = invRef.get().await()
            val folio = invSnap.getString("folio").orEmpty()

            if (snap.exists()) {
                partRef.update(
                    mapOf(
                        "status" to ParticipantStatus.FINISHED.name,
                        "finishedAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                ).await()
            } else {
                partRef.set(
                    mapOf(
                        "invoiceId" to invoiceId,
                        "userId" to uid,
                        "displayName" to actor.displayName.take(120),
                        "role" to actor.role,
                        "status" to ParticipantStatus.FINISHED.name,
                        "movementCount" to 0L,
                        "distinctItemsCount" to 0L,
                        "totalReceivedPieces" to 0L,
                        "totalShelfPieces" to 0L,
                        "totalWarehousePieces" to 0L,
                        "organizationId" to MATHERRAM_ORG_ID,
                        "startedAt" to FieldValue.serverTimestamp(),
                        "finishedAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                ).await()
            }

            core.writeAuditLog(
                actor,
                "PARTICIPATION_FINISHED",
                "invoices/$invoiceId/participants",
                uid,
                "${actor.displayName} finalizó su participación en la factura $folio.",
            )

            // Verifica si ya todos finalizaron para avisar a supervisores/administradores (§46)
            val allParticipants = invRef.collection("participants").get().await()
                .toObjects(ReceptionParticipant::class.java)
            if (allParticipants.isNotEmpty() && allParticipants.none { it.statusEnum.isOpen() }) {
                core.emitOperationalNotification(
                    targetRole = UserRole.SUPERVISOR,
                    type = NotificationType.READY_FOR_CLOSURE,
                    title = "Recepción lista para revisión y cierre · $folio",
                    body = "Todos los participantes finalizaron en la factura $folio.",
                    referenceCollection = "invoices",
                    referenceId = invoiceId,
                    createdByUid = uid,
                )
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun reactivateMyParticipation(
        actor: UserAccount,
        invoiceId: String,
    ): Result<Unit> {
        val uid = core.requireUserId()
        val path = "invoices/$invoiceId/participants/$uid"
        return try {
            if (core.useSupabase) {
                val invArr = core.supabaseHttp().restGet("invoices", mapOf("id" to "eq.$invoiceId", "limit" to "1"))
                val status = InvoiceStatus.fromRaw(invArr.optJSONObject(0)?.optString("status", ""))
                require(status.isOpenForCounting()) { "La factura ya no está abierta para reincorporación." }
                val nowIso = isoNow()
                core.supabaseHttp().restPatch(
                    "reception_participants",
                    mapOf("invoice_id" to "eq.$invoiceId", "user_id" to "eq.$uid"),
                    JSONObject().apply {
                        put("status", ParticipantStatus.REACTIVATED.name)
                        put("reactivated_at", nowIso)
                        put("updated_at", nowIso)
                    }.toString(),
                )
                core.notifyLocalMutation("reception_participants")
                core.writeAuditLog(
                    actor,
                    "PARTICIPATION_REACTIVATED",
                    "reception_participants",
                    uid,
                    "${actor.displayName} se reincorporó a la recepción.",
                )
                return Result.success(Unit)
            }
            val invSnap = db.collection("invoices").document(invoiceId).get().await()
            val status = InvoiceStatus.fromRaw(invSnap.getString("status"))
            require(status.isOpenForCounting()) { "La factura ya no está abierta para reincorporación." }
            db.collection("invoices").document(invoiceId)
                .collection("participants").document(uid)
                .update(
                    mapOf(
                        "status" to ParticipantStatus.REACTIVATED.name,
                        "reactivatedAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                ).await()
            core.writeAuditLog(
                actor,
                "PARTICIPATION_REACTIVATED",
                "invoices/$invoiceId/participants",
                uid,
                "${actor.displayName} se reincorporó a la recepción.",
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun resolveParticipantBySupervisor(
        actor: UserAccount,
        invoiceId: String,
        targetUid: String,
        note: String,
    ): Result<Unit> {
        val uid = core.requireUserId()
        val path = "invoices/$invoiceId/participants/$targetUid"
        return try {
            require(actor.roleEnum.canCloseReceptions()) {
                "Solo supervisores o administradores pueden resolver la participación de otro empleado."
            }
            require(note.trim().length >= 5) { "Indica el motivo del cierre administrativo del participante." }
            if (core.useSupabase) {
                val nowIso = isoNow()
                core.supabaseHttp().restPatch(
                    "reception_participants",
                    mapOf("invoice_id" to "eq.$invoiceId", "user_id" to "eq.$targetUid"),
                    JSONObject().apply {
                        put("status", ParticipantStatus.RESOLVED_BY_SUPERVISOR.name)
                        put("resolved_by_uid", uid)
                        put("resolved_by_name", actor.displayName.take(120))
                        put("resolution_note", note.trim().take(300))
                        put("finished_at", nowIso)
                        put("updated_at", nowIso)
                    }.toString(),
                )
                core.notifyLocalMutation("reception_participants")
                core.writeAuditLog(
                    actor,
                    "PARTICIPANT_RESOLVED_SUPERVISOR",
                    "reception_participants",
                    targetUid,
                    "Participación de $targetUid cerrada por supervisión: ${note.trim()}",
                )
                return Result.success(Unit)
            }
            db.collection("invoices").document(invoiceId)
                .collection("participants").document(targetUid)
                .update(
                    mapOf(
                        "status" to ParticipantStatus.RESOLVED_BY_SUPERVISOR.name,
                        "resolvedByUid" to uid,
                        "resolvedByName" to actor.displayName.take(120),
                        "resolutionNote" to note.trim().take(300),
                        "finishedAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                ).await()
            core.writeAuditLog(
                actor,
                "PARTICIPANT_RESOLVED_SUPERVISOR",
                "invoices/$invoiceId/participants",
                targetUid,
                "Participación de $targetUid cerrada por supervisión: ${note.trim()}",
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    // --- INCIDENTS, UNBILLED MERCHANDISE & AUTHORIZED CORRECTIONS (§36) ---

    suspend fun reportUnbilledMerchandise(
        actor: UserAccount,
        invoiceId: String,
        invoiceFolio: String,
        barcodeOrCode: String,
        description: String,
        foundQuantity: Int,
        observations: String,
    ): Result<Unit> {
        val incidentId = "inc_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val path = "incidents/$incidentId"
        return try {
            val uid = core.requireUserId()
            require(barcodeOrCode.isNotBlank()) { "Indica el código del producto." }
            require(foundQuantity >= 1) { "La cantidad encontrada debe ser mayor a cero." }
            val reasonText = observations.trim().ifBlank {
                "Mercancía física no incluida en la factura $invoiceFolio."
            }.take(1000)
            val descText = description.trim().take(300).ifBlank { "Producto no facturado" }

            if (core.useSupabase) {
                core.supabaseHttp().restUpsert(
                    "incidents",
                    JSONArray().put(
                        JSONObject().apply {
                            put("id", incidentId)
                            put("invoice_id", invoiceId)
                            put("invoice_folio", invoiceFolio.take(80))
                            put("product_code", barcodeOrCode.trim().take(64))
                            put("product_description", descText)
                            put("incident_type", IncidentType.UNBILLED_MERCHANDISE.name)
                            put("category", "SUPPLIER_VARIANCE")
                            put("status", IncidentStatus.OPEN.name)
                            put("expected_quantity", 0L)
                            put("reported_quantity", foundQuantity.toLong())
                            put("reason", reasonText)
                            put("reported_by_uid", uid)
                            put("reported_by_name", actor.displayName.take(120))
                            put("organization_id", MATHERRAM_ORG_ID)
                        },
                    ).toString(),
                    onConflict = "id",
                )
                core.notifyLocalMutation("incidents")
                core.writeAuditLog(
                    actor = actor,
                    action = "UNBILLED_REPORTED",
                    targetCollection = "incidents",
                    targetId = incidentId,
                    summary = "Mercancía no facturada reportada en $invoiceFolio: $barcodeOrCode ($foundQuantity pzas).",
                )
                core.emitOperationalNotification(
                    targetRole = UserRole.SUPERVISOR,
                    type = NotificationType.PENDING_INCIDENT,
                    title = "Mercancía no facturada · $invoiceFolio",
                    body = "${actor.displayName} reportó $foundQuantity pzas de $barcodeOrCode.",
                    referenceCollection = "invoices",
                    referenceId = invoiceId,
                    createdByUid = uid,
                )
                return Result.success(Unit)
            }

            val payload = mapOf(
                "invoiceId" to invoiceId,
                "invoiceFolio" to invoiceFolio.take(80),
                "productCode" to barcodeOrCode.trim().take(64),
                "productDescription" to descText,
                "incidentType" to IncidentType.UNBILLED_MERCHANDISE.name,
                "category" to "SUPPLIER_VARIANCE",
                "status" to IncidentStatus.OPEN.name,
                "expectedQuantity" to 0L,
                "reportedQuantity" to foundQuantity.toLong(),
                "reason" to reasonText,
                "reportedByUid" to uid,
                "reportedByName" to actor.displayName.take(120),
                "organizationId" to MATHERRAM_ORG_ID,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp(),
            )
            db.collection("incidents").document(incidentId).set(payload).await()
            core.writeAuditLog(
                actor = actor,
                action = "UNBILLED_REPORTED",
                targetCollection = "incidents",
                targetId = incidentId,
                summary = "Mercancía no facturada reportada en $invoiceFolio: $barcodeOrCode ($foundQuantity pzas).",
            )
            core.emitOperationalNotification(
                targetRole = UserRole.SUPERVISOR,
                type = NotificationType.PENDING_INCIDENT,
                title = "Mercancía no facturada · $invoiceFolio",
                body = "${actor.displayName} reportó $foundQuantity pzas de $barcodeOrCode.",
                referenceCollection = "invoices",
                referenceId = invoiceId,
                createdByUid = uid,
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    suspend fun requestCountCorrection(
        actor: UserAccount,
        invoice: Invoice,
        item: InvoiceItem,
        proposedReceived: Int,
        proposedShelf: Int,
        reason: String,
        movementId: String? = null,
    ): Result<Unit> {
        val incidentId = "cor_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val path = "incidents/$incidentId"
        return try {
            val uid = core.requireUserId()
            require(!invoice.statusEnum.isTerminal()) { "La recepción ya fue cerrada." }
            require(item.statusEnum.hasAnyProgress()) { "Solo se pueden solicitar correcciones sobre productos con movimientos registrados." }
            require(proposedReceived >= 0 && proposedShelf in 0..proposedReceived) {
                "Las cantidades propuestas no son válidas."
            }
            require(reason.trim().length >= 5) { "Describe brevemente el motivo de la corrección." }

            val proposedWarehouse = proposedReceived - proposedShelf
            if (core.useSupabase) {
                core.supabaseHttp().restUpsert(
                    "incidents",
                    JSONArray().put(
                        JSONObject().apply {
                            put("id", incidentId)
                            put("invoice_id", invoice.id)
                            put("invoice_folio", invoice.folio)
                            put("item_id", item.id)
                            put("movement_id", movementId ?: JSONObject.NULL)
                            put("product_code", item.productCode)
                            put("product_description", item.description)
                            put("incident_type", IncidentType.CORRECTION_REQUEST.name)
                            put("category", "CAPTURE_ERROR")
                            put("status", IncidentStatus.OPEN.name)
                            put("expected_quantity", item.expectedQuantity)
                            put("reported_quantity", item.receivedQuantity ?: 0L)
                            put("proposed_received_quantity", proposedReceived.toLong())
                            put("proposed_shelf_quantity", proposedShelf.toLong())
                            put("proposed_warehouse_quantity", proposedWarehouse.toLong())
                            put("reason", reason.trim().take(1000))
                            put("reported_by_uid", uid)
                            put("reported_by_name", actor.displayName.take(120))
                            put("organization_id", MATHERRAM_ORG_ID)
                        },
                    ).toString(),
                    onConflict = "id",
                )
                core.notifyLocalMutation("incidents")
                core.writeAuditLog(
                    actor = actor,
                    action = "CORRECTION_REQUESTED",
                    targetCollection = "incidents",
                    targetId = incidentId,
                    summary = "Solicitud de corrección en ${invoice.folio} código ${item.productCode}: ${item.receivedQuantity} -> $proposedReceived.",
                )
                return Result.success(Unit)
            }

            val payload = mutableMapOf<String, Any?>(
                "invoiceId" to invoice.id,
                "invoiceFolio" to invoice.folio,
                "itemId" to item.id,
                "movementId" to movementId,
                "productCode" to item.productCode,
                "productDescription" to item.description,
                "incidentType" to IncidentType.CORRECTION_REQUEST.name,
                "category" to "CAPTURE_ERROR",
                "status" to IncidentStatus.OPEN.name,
                "expectedQuantity" to item.expectedQuantity,
                "reportedQuantity" to (item.receivedQuantity ?: 0L),
                "proposedReceivedQuantity" to proposedReceived.toLong(),
                "proposedShelfQuantity" to proposedShelf.toLong(),
                "proposedWarehouseQuantity" to proposedWarehouse.toLong(),
                "reason" to reason.trim().take(1000),
                "reportedByUid" to uid,
                "reportedByName" to actor.displayName.take(120),
                "organizationId" to MATHERRAM_ORG_ID,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp(),
            ).filterValues { it != null }
            db.collection("incidents").document(incidentId).set(payload).await()
            core.writeAuditLog(
                actor = actor,
                action = "CORRECTION_REQUESTED",
                targetCollection = "incidents",
                targetId = incidentId,
                summary = "Solicitud de corrección en ${invoice.folio} código ${item.productCode}: ${item.receivedQuantity} -> $proposedReceived.",
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    suspend fun approveCorrectionRequest(
        actor: UserAccount,
        incident: Incident,
        resolutionNote: String,
    ): Result<Unit> {
        val path = "incidents/${incident.id}"
        return try {
            val uid = core.requireUserId()
            require(actor.roleEnum.canApproveCorrections()) {
                "Solo supervisores o administradores pueden autorizar correcciones."
            }
            val itemId = incident.itemId ?: throw IllegalStateException("La solicitud no referencia una partida.")
            val newReceived = (incident.proposedReceivedQuantity ?: throw IllegalStateException("Cantidad propuesta faltante.")).toInt()
            val newShelf = (incident.proposedShelfQuantity ?: 0L).toInt()
            val newWarehouse = newReceived - newShelf
            require(newShelf in 0..newReceived) { "Distribución anaquel/bodega inválida." }

            if (core.useSupabase) {
                core.supabaseHttp().rpc(
                    "fn_approve_correction",
                    JSONObject().apply {
                        put("p_incident_id", incident.id)
                        put("p_approve", true)
                        put("p_note", resolutionNote.trim().ifBlank { "Corrección aplicada." }.take(1000))
                    },
                )
                core.notifyLocalMutation("incidents")
                core.notifyLocalMutation("reception_movements")
                core.notifyLocalMutation("invoice_items")
                core.notifyLocalMutation("invoices")
                core.writeAuditLog(
                    actor = actor,
                    action = "CORRECTION_APPROVED",
                    targetCollection = "incidents",
                    targetId = incident.id,
                    summary = "Corrección autorizada en ${incident.invoiceFolio} (${incident.productCode}): ${incident.reportedQuantity} -> $newReceived pzas.",
                )
                return Result.success(Unit)
            }

            val invoiceRef = db.collection("invoices").document(incident.invoiceId)
            val itemRef = invoiceRef.collection("items").document(itemId)
            val incidentRef = db.collection("incidents").document(incident.id)
            val opId = "cor_${UUID.randomUUID().toString().replace("-", "").take(16)}"
            val countRecordRef = db.collection("countRecords").document(opId)
            val correctionMovementRef = invoiceRef.collection("movements").document(opId)
            val topCorrectionMovementRef = db.collection("receptionMovements").document(opId)

            val allItems = invoiceRef.collection("items")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID).get().await()
                .toObjects(InvoiceItem::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            val allMoves = invoiceRef.collection("movements")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID).get().await()
                .toObjects(ReceptionMovement::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)

            db.runTransaction { tx ->
                val invSnap = tx.get(invoiceRef)
                val itemSnap = tx.get(itemRef)
                val incSnap = tx.get(incidentRef)

                if (!invSnap.exists() || !itemSnap.exists() || !incSnap.exists()) {
                    throw IllegalStateException("Los registros relacionados ya no existen.")
                }
                if (InvoiceStatus.fromRaw(invSnap.getString("status")).isTerminal()) {
                    throw IllegalStateException("La factura ya fue cerrada; reábrela primero con auditoría.")
                }
                if (IncidentStatus.fromRaw(incSnap.getString("status")) != IncidentStatus.OPEN) {
                    throw IllegalStateException("Esta solicitud ya fue atendida.")
                }

                val expected = (itemSnap.getLong("expectedQuantity") ?: 0L).toInt()
                val newDiff = newReceived - expected
                val newStatus = if (newDiff == 0) ItemCountStatus.EXACT else ItemCountStatus.DISCREPANCY
                val currentVersion = itemSnap.getLong("version") ?: 1L
                val obsText = "Corrección autorizada por ${actor.displayName}: ${incident.reason}".take(1000)

                val itemMoves = allMoves.filter { it.itemId == itemId && it.status != "SUPERSEDED" }
                val firstAllocWh = itemMoves.flatMap { it.allocations }.firstOrNull()?.warehouseId ?: "M1"
                val allocs = if (newWarehouse > 0) {
                    listOf(
                        WarehouseStorageAllocation(
                            warehouseId = firstAllocWh,
                            warehouseName = "Bodega $firstAllocWh",
                            quantity = newWarehouse.toLong(),
                        ),
                    )
                } else emptyList()

                // Marca movimientos previos de la partida como SUPERSEDED manteniendo registro completo
                itemMoves.forEach { oldMv ->
                    val oldId = oldMv.operationId.ifBlank { oldMv.id }
                    tx.update(
                        invoiceRef.collection("movements").document(oldId),
                        mapOf("status" to "SUPERSEDED", "updatedAt" to FieldValue.serverTimestamp()),
                    )
                    tx.update(
                        db.collection("receptionMovements").document(oldId),
                        mapOf("status" to "SUPERSEDED", "updatedAt" to FieldValue.serverTimestamp()),
                    )
                }

                val corrMoveObj = ReceptionMovement(
                    id = opId,
                    operationId = opId,
                    invoiceId = incident.invoiceId,
                    invoiceFolio = incident.invoiceFolio,
                    itemId = itemId,
                    providerCode = incident.productCode,
                    invoiceDescription = incident.productDescription ?: itemSnap.getString("description").orEmpty(),
                    expectedInvoiceQuantity = expected.toLong(),
                    receivedQuantity = newReceived.toLong(),
                    shelfQuantity = newShelf.toLong(),
                    warehouseQuantity = newWarehouse.toLong(),
                    allocations = allocs,
                    warehouseIds = allocs.map { it.warehouseId }.distinct(),
                    employeeUid = incident.reportedByUid,
                    employeeName = incident.reportedByName,
                    recordType = "AUTHORIZED_CORRECTION",
                    observations = obsText,
                    authorizedByUid = uid,
                    authorizedByName = actor.displayName.take(120),
                    status = "CONFIRMED",
                )

                val updatedMoves = allMoves.map {
                    if (it.itemId == itemId && it.status != "SUPERSEDED") it.copy(status = "SUPERSEDED") else it
                } + corrMoveObj

                val updatedItems = allItems.map {
                    if (it.id == itemId) {
                        it.copy(
                            status = newStatus.name,
                            receivedQuantity = newReceived.toLong(),
                            shelfQuantity = newShelf.toLong(),
                            warehouseQuantity = newWarehouse.toLong(),
                            difference = newDiff.toLong(),
                            movementCount = 1L,
                            zeroConfirmed = (newReceived == 0),
                        )
                    } else it
                }
                val invoiceTotals = ReceptionCalculator.computeInvoiceTotals(updatedItems, updatedMoves)

                val corrPayload = mutableMapOf<String, Any?>(
                    "operationId" to opId,
                    "invoiceId" to incident.invoiceId,
                    "invoiceFolio" to incident.invoiceFolio,
                    "itemId" to itemId,
                    "providerCode" to incident.productCode,
                    "invoiceDescription" to (incident.productDescription ?: itemSnap.getString("description").orEmpty()),
                    "expectedInvoiceQuantity" to expected.toLong(),
                    "receivedQuantity" to newReceived.toLong(),
                    "shelfQuantity" to newShelf.toLong(),
                    "warehouseQuantity" to newWarehouse.toLong(),
                    "allocations" to allocs.map {
                        mapOf(
                            "warehouseId" to it.warehouseId,
                            "warehouseName" to it.warehouseName,
                            "quantity" to it.quantity,
                        )
                    },
                    "warehouseIds" to corrMoveObj.warehouseIds,
                    "evidencePhotoIds" to emptyList<String>(),
                    "employeeUid" to incident.reportedByUid,
                    "employeeName" to incident.reportedByName,
                    "receivedAtDeviceMs" to System.currentTimeMillis(),
                    "accommodatedAtDeviceMs" to System.currentTimeMillis(),
                    "recordType" to "AUTHORIZED_CORRECTION",
                    "observations" to obsText,
                    "authorizedByUid" to uid,
                    "authorizedByName" to actor.displayName.take(120),
                    "status" to "CONFIRMED",
                    "organizationId" to MATHERRAM_ORG_ID,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
                tx.set(correctionMovementRef, corrPayload)
                tx.set(topCorrectionMovementRef, corrPayload)

                tx.set(
                    countRecordRef,
                    mapOf(
                        "operationId" to opId,
                        "invoiceId" to incident.invoiceId,
                        "invoiceFolio" to incident.invoiceFolio,
                        "itemId" to itemId,
                        "productCode" to incident.productCode,
                        "productDescription" to (incident.productDescription ?: itemSnap.getString("description").orEmpty()),
                        "employeeUid" to incident.reportedByUid,
                        "employeeName" to incident.reportedByName,
                        "expectedQuantity" to expected.toLong(),
                        "receivedQuantity" to newReceived.toLong(),
                        "shelfQuantity" to newShelf.toLong(),
                        "warehouseQuantity" to newWarehouse.toLong(),
                        "difference" to newDiff.toLong(),
                        "recordType" to "AUTHORIZED_CORRECTION",
                        "observations" to obsText,
                        "authorizedByUid" to uid,
                        "authorizedByName" to actor.displayName.take(120),
                        "organizationId" to MATHERRAM_ORG_ID,
                        "createdAt" to FieldValue.serverTimestamp(),
                    ),
                )

                tx.update(
                    itemRef,
                    mapOf(
                        "status" to newStatus.name,
                        "receivedQuantity" to newReceived.toLong(),
                        "shelfQuantity" to newShelf.toLong(),
                        "warehouseQuantity" to newWarehouse.toLong(),
                        "difference" to newDiff.toLong(),
                        "zeroConfirmed" to (newReceived == 0),
                        "observations" to obsText,
                        "lastOperationId" to opId,
                        "version" to (currentVersion + 1L),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                )

                tx.update(
                    invoiceRef,
                    mapOf(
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
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                )

                tx.update(
                    incidentRef,
                    mapOf(
                        "status" to IncidentStatus.APPROVED.name,
                        "resolvedByUid" to uid,
                        "resolvedByName" to actor.displayName.take(120),
                        "resolutionNote" to resolutionNote.trim().ifBlank { "Corrección aplicada." }.take(1000),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                )
            }.await()

            core.writeAuditLog(
                actor = actor,
                action = "CORRECTION_APPROVED",
                targetCollection = "incidents",
                targetId = incident.id,
                summary = "Corrección autorizada en ${incident.invoiceFolio} (${incident.productCode}): ${incident.reportedQuantity} -> $newReceived pzas.",
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun resolveOrRejectIncident(
        actor: UserAccount,
        incidentId: String,
        targetStatus: IncidentStatus,
        resolutionNote: String,
    ): Result<Unit> {
        val path = "incidents/$incidentId"
        return try {
            val uid = core.requireUserId()
            require(actor.roleEnum.canApproveCorrections()) {
                "Solo supervisores o administradores pueden resolver incidencias."
            }
            val cleanNote = resolutionNote.trim().ifBlank { targetStatus.labelEs }.take(1000)
            if (core.useSupabase) {
                val arr = core.supabaseHttp().restGet("incidents", mapOf("id" to "eq.$incidentId", "limit" to "1"))
                val inc = arr.optJSONObject(0)?.toIncident()
                if (inc?.typeEnum == IncidentType.CORRECTION_REQUEST && targetStatus == IncidentStatus.REJECTED) {
                    core.supabaseHttp().rpc(
                        "fn_approve_correction",
                        JSONObject().apply {
                            put("p_incident_id", incidentId)
                            put("p_approve", false)
                            put("p_note", cleanNote)
                        },
                    )
                } else {
                    core.supabaseHttp().restPatch(
                        "incidents",
                        mapOf("id" to "eq.$incidentId"),
                        JSONObject().apply {
                            put("status", targetStatus.name)
                            put("resolved_by_uid", uid)
                            put("resolved_by_name", actor.displayName.take(120))
                            put("resolution_note", cleanNote)
                            put("updated_at", isoNow())
                        }.toString(),
                    )
                }
                core.notifyLocalMutation("incidents")
                core.writeAuditLog(
                    actor = actor,
                    action = "INCIDENT_${targetStatus.name}",
                    targetCollection = "incidents",
                    targetId = incidentId,
                    summary = "Incidencia marcada como ${targetStatus.labelEs}: ${resolutionNote.trim()}",
                )
                return Result.success(Unit)
            }
            db.collection("incidents").document(incidentId).update(
                mapOf(
                    "status" to targetStatus.name,
                    "resolvedByUid" to uid,
                    "resolvedByName" to actor.displayName.take(120),
                    "resolutionNote" to cleanNote,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
            core.writeAuditLog(
                actor = actor,
                action = "INCIDENT_${targetStatus.name}",
                targetCollection = "incidents",
                targetId = incidentId,
                summary = "Incidencia marcada como ${targetStatus.labelEs}: ${resolutionNote.trim()}",
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    // --- CLOSURE WITH READINESS CHECKS (§34), REOPEN & BARCODE CATALOG ---

    suspend fun closeReception(
        actor: UserAccount,
        invoiceId: String,
        closureNotes: String,
        pendingUploadCountForInvoice: Int = 0,
        localDraftCountForInvoice: Int = 0,
        pendingOfflineSyncCountForInvoice: Int = 0,
    ): Result<InvoiceStatus> {
        val path = "invoices/$invoiceId"
        return try {
            val uid = core.requireUserId()
            require(actor.roleEnum.canCloseReceptions()) {
                "Solo un supervisor o administrador puede cerrar recepciones."
            }
            val effectivePendingOffline = maxOf(
                pendingOfflineSyncCountForInvoice,
                effectiveLocalCache()?.getPendingSyncCountForInvoice(invoiceId) ?: 0,
            )

            if (core.useSupabase) {
                val invArr = core.supabaseHttp().restGet("invoices", mapOf("id" to "eq.$invoiceId", "limit" to "1"))
                val invoice = invArr.optJSONObject(0)?.toInvoice()
                    ?: throw IllegalStateException("La factura no existe.")
                if (invoice.statusEnum.isTerminal()) {
                    throw IllegalStateException("Esta recepción ya fue cerrada.")
                }

                val itemsArr = core.supabaseHttp().restGet("invoice_items", mapOf("invoice_id" to "eq.$invoiceId"))
                val allItems = List(itemsArr.length()) { itemsArr.optJSONObject(it).toInvoiceItem() }
                val movesArr = core.supabaseHttp().restGet("reception_movements", mapOf("invoice_id" to "eq.$invoiceId"))
                val allMoves = List(movesArr.length()) { movesArr.optJSONObject(it).toReceptionMovement() }
                val partsArr = core.supabaseHttp().restGet("reception_participants", mapOf("invoice_id" to "eq.$invoiceId"))
                val participants = List(partsArr.length()) { partsArr.optJSONObject(it).toReceptionParticipant() }
                val locksArr = core.supabaseHttp().restGet("count_locks", mapOf("invoice_id" to "eq.$invoiceId", "active" to "eq.true"))
                val locks = List(locksArr.length()) { locksArr.optJSONObject(it).toCountLock() }
                val lotsArr = core.supabaseHttp().restGet("physical_lot_reservations", mapOf("invoice_id" to "eq.$invoiceId", "status" to "eq.IN_PROCESS"))
                val lots = List(lotsArr.length()) { lotsArr.optJSONObject(it).toPhysicalLotReservation() }
                val incArr = core.supabaseHttp().restGet("incidents", mapOf("invoice_id" to "eq.$invoiceId"))
                val invoiceIncidents = List(incArr.length()) { incArr.optJSONObject(it).toIncident() }

                val openCorrectionRequests = invoiceIncidents.count {
                    it.typeEnum == IncidentType.CORRECTION_REQUEST && it.statusEnum == IncidentStatus.OPEN
                }
                val movementsMissingEvidence = allMoves.count { mv ->
                    mv.status != "SUPERSEDED" &&
                        mv.recordType != "AUTHORIZED_CORRECTION" &&
                        mv.warehouseQuantity > 0L &&
                        (
                            mv.allocations.isEmpty() ||
                                mv.allocations.any { alloc -> alloc.quantity > 0L && alloc.evidenceStoragePath.isNullOrBlank() }
                            )
                }

                val nowMs = System.currentTimeMillis()
                val readiness = ReceptionCalculator.evaluateClosureReadiness(
                    items = allItems,
                    movements = allMoves,
                    participants = participants,
                    pendingUploadCount = pendingUploadCountForInvoice,
                    localDraftCountForInvoice = localDraftCountForInvoice,
                    activeLocksCount = locks.count { it.isEffectivelyActive(nowMs) },
                    activeLotsCount = lots.count { it.status == "IN_PROCESS" },
                    openCorrectionRequestsCount = openCorrectionRequests,
                    movementsMissingEvidenceCount = movementsMissingEvidence,
                    pendingOfflineSyncCountForInvoice = effectivePendingOffline,
                )
                if (!readiness.canClose) {
                    return Result.failure(IllegalStateException(readiness.blockingReasons.joinToString("\n• ", prefix = "No se puede cerrar todavía:\n• ")))
                }

                val nowIso = isoNow()
                allItems.filter { !it.excludedNonInventory }.forEach { item ->
                    val agg = ReceptionCalculator.aggregateItemMovements(item, allMoves, invoiceIsClosed = true)
                    if (agg.status != item.statusEnum || item.statusEnum == ItemCountStatus.PARTIAL) {
                        core.supabaseHttp().restPatch(
                            "invoice_items",
                            mapOf("id" to "eq.${item.id}"),
                            JSONObject().apply {
                                put("status", agg.status.name)
                                put("difference", agg.difference)
                                put("version", item.version + 1L)
                                put("updated_at", nowIso)
                            }.toString(),
                        )
                    }
                    if (agg.difference != 0L) {
                        val incId = "inc_close_${invoiceId}_${item.id}".take(120)
                        val incType = if (agg.difference < 0L) IncidentType.SHORTAGE else IncidentType.OVERAGE
                        core.supabaseHttp().restUpsert(
                            "incidents",
                            JSONArray().put(
                                JSONObject().apply {
                                    put("id", incId)
                                    put("invoice_id", invoiceId)
                                    put("invoice_folio", invoice.folio)
                                    put("item_id", item.id)
                                    put("product_code", item.productCode)
                                    put("product_description", item.description)
                                    put("incident_type", incType.name)
                                    put("category", "SUPPLIER_VARIANCE")
                                    put("status", IncidentStatus.OPEN.name)
                                    put("expected_quantity", item.expectedQuantity)
                                    put("reported_quantity", agg.totalReceived)
                                    put("reason", "${incType.labelEs} definitivo al cierre (${abs(agg.difference)} pzas: facturado ${item.expectedQuantity}, recibido ${agg.totalReceived}).")
                                    put("reported_by_uid", uid)
                                    put("reported_by_name", actor.displayName.take(120))
                                    put("organization_id", MATHERRAM_ORG_ID)
                                },
                            ).toString(),
                            onConflict = "id",
                        )
                    }
                }

                val rawClosed = core.supabaseHttp().rpc(
                    "fn_close_reception",
                    JSONObject().apply {
                        put("p_invoice_id", invoiceId)
                        put(
                            "p_closure_notes",
                            closureNotes.trim().take(1000).ifBlank { "Cierre autorizado sin observaciones adicionales." },
                        )
                    },
                )
                val finalStatus = JSONObject(rawClosed).toInvoice().statusEnum
                core.notifyLocalMutation("*")
                core.writeAuditLog(
                    actor = actor,
                    action = "INVOICE_CLOSED",
                    targetCollection = "invoices",
                    targetId = invoiceId,
                    summary = "Recepción cerrada con estado ${finalStatus.labelEs}. Notas: ${closureNotes.trim()}",
                )
                return Result.success(finalStatus)
            }

            val invoiceRef = db.collection("invoices").document(invoiceId)
            val allItemsSnap = invoiceRef.collection("items").whereEqualTo("organizationId", MATHERRAM_ORG_ID).get().await()
            val allItems = allItemsSnap.toObjects(InvoiceItem::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            val allMovesSnap = invoiceRef.collection("movements").whereEqualTo("organizationId", MATHERRAM_ORG_ID).get().await()
            val allMoves = allMovesSnap.toObjects(ReceptionMovement::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            val participantsSnap = invoiceRef.collection("participants").whereEqualTo("organizationId", MATHERRAM_ORG_ID).get().await()
            val participants = participantsSnap.toObjects(ReceptionParticipant::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            val locksSnap = invoiceRef.collection("locks").whereEqualTo("organizationId", MATHERRAM_ORG_ID).get().await()
            val locks = locksSnap.toObjects(CountLock::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            val lotsSnap = invoiceRef.collection("physicalLots").whereEqualTo("organizationId", MATHERRAM_ORG_ID).get().await()
            val lots = lotsSnap.toObjects(PhysicalLotReservation::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            val incidentsSnap = db.collection("incidents")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .whereEqualTo("invoiceId", invoiceId)
                .get()
                .await()
            val invoiceIncidents = incidentsSnap.toObjects(Incident::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            FirestoreDiagnostics.recordQueryRead(
                "close_reception_reads",
                allItemsSnap.size() + allMovesSnap.size() + participantsSnap.size() + locksSnap.size() + lotsSnap.size() + incidentsSnap.size(),
            )

            val openCorrectionRequests = invoiceIncidents.count {
                it.typeEnum == IncidentType.CORRECTION_REQUEST && it.statusEnum == IncidentStatus.OPEN
            }
            val movementsMissingEvidence = allMoves.count { mv ->
                mv.status != "SUPERSEDED" &&
                    mv.recordType != "AUTHORIZED_CORRECTION" &&
                    mv.warehouseQuantity > 0L &&
                    (
                        mv.allocations.isEmpty() ||
                            mv.allocations.any { alloc -> alloc.quantity > 0L && alloc.evidenceStoragePath.isNullOrBlank() }
                        )
            }

            val nowMs = System.currentTimeMillis()
            val readiness = ReceptionCalculator.evaluateClosureReadiness(
                items = allItems,
                movements = allMoves,
                participants = participants,
                pendingUploadCount = pendingUploadCountForInvoice,
                localDraftCountForInvoice = localDraftCountForInvoice,
                activeLocksCount = locks.count { it.isEffectivelyActive(nowMs) },
                activeLotsCount = lots.count { it.status == "IN_PROCESS" },
                openCorrectionRequestsCount = openCorrectionRequests,
                movementsMissingEvidenceCount = movementsMissingEvidence,
                pendingOfflineSyncCountForInvoice = effectivePendingOffline,
            )
            if (!readiness.canClose) {
                return Result.failure(IllegalStateException(readiness.blockingReasons.joinToString("\n• ", prefix = "No se puede cerrar todavía:\n• ")))
            }

            val closedTotals = ReceptionCalculator.computeInvoiceTotals(allItems, allMoves, invoiceIsClosed = true)

            val finalStatus = db.runTransaction { tx ->
                val invSnap = tx.get(invoiceRef)
                if (!invSnap.exists()) throw IllegalStateException("La factura no existe.")
                val status = InvoiceStatus.fromRaw(invSnap.getString("status"))
                if (status.isTerminal()) throw IllegalStateException("Esta recepción ya fue cerrada.")

                val target = if (closedTotals.discrepancyCodes == 0L && !readiness.hasShortagesOrOverages) {
                    InvoiceStatus.CLOSED_CLEAN
                } else {
                    InvoiceStatus.CLOSED_WITH_INCIDENTS
                }

                // Finaliza partidas PARTIAL o pendientes a su estado definitivo cerrado y genera incidencia de faltante si aplica
                allItems.filter { !it.excludedNonInventory }.forEach { item ->
                    val agg = ReceptionCalculator.aggregateItemMovements(item, allMoves, invoiceIsClosed = true)
                    if (agg.status != item.statusEnum) {
                        tx.update(
                            invoiceRef.collection("items").document(item.id),
                            mapOf(
                                "status" to agg.status.name,
                                "difference" to agg.difference,
                                "version" to (item.version + 1L),
                                "updatedAt" to FieldValue.serverTimestamp(),
                            ),
                        )
                    }
                    if (agg.difference != 0L) {
                        val incId = "inc_close_${invoiceId}_${item.id}".take(120)
                        val incType = if (agg.difference < 0L) IncidentType.SHORTAGE else IncidentType.OVERAGE
                        tx.set(
                            db.collection("incidents").document(incId),
                            mapOf(
                                "invoiceId" to invoiceId,
                                "invoiceFolio" to invSnap.getString("folio").orEmpty(),
                                "itemId" to item.id,
                                "productCode" to item.productCode,
                                "productDescription" to item.description,
                                "incidentType" to incType.name,
                                "category" to "SUPPLIER_VARIANCE",
                                "status" to IncidentStatus.OPEN.name,
                                "expectedQuantity" to item.expectedQuantity,
                                "reportedQuantity" to agg.totalReceived,
                                "reason" to "${incType.labelEs} definitivo al cierre (${abs(agg.difference)} pzas: facturado ${item.expectedQuantity}, recibido ${agg.totalReceived}).",
                                "reportedByUid" to uid,
                                "reportedByName" to actor.displayName.take(120),
                                "organizationId" to MATHERRAM_ORG_ID,
                                "createdAt" to FieldValue.serverTimestamp(),
                                "updatedAt" to FieldValue.serverTimestamp(),
                            ),
                        )
                    }
                }

                tx.update(
                    invoiceRef,
                    mapOf(
                        "status" to target.name,
                        "reviewedCodes" to closedTotals.reviewedCodes,
                        "partialCodes" to 0L,
                        "correctCodes" to closedTotals.correctCodes,
                        "shortageCodes" to closedTotals.shortageCodes,
                        "overageCodes" to closedTotals.overageCodes,
                        "discrepancyCodes" to closedTotals.discrepancyCodes,
                        "pendingCodes" to 0L,
                        "totalReceivedPieces" to closedTotals.totalReceivedPieces,
                        "totalShortagePieces" to closedTotals.totalShortagePieces,
                        "totalOveragePieces" to closedTotals.totalOveragePieces,
                        "totalShelfPieces" to closedTotals.totalShelfPieces,
                        "totalWarehousePieces" to closedTotals.totalWarehousePieces,
                        "closedAt" to FieldValue.serverTimestamp(),
                        "closedByUid" to uid,
                        "closedByName" to actor.displayName.take(120),
                        "closureNotes" to closureNotes.trim().take(1000).ifBlank { "Cierre autorizado sin observaciones adicionales." },
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                )
                target
            }.await()

            core.writeAuditLog(
                actor = actor,
                action = "INVOICE_CLOSED",
                targetCollection = "invoices",
                targetId = invoiceId,
                summary = "Recepción cerrada con estado ${finalStatus.labelEs}. Notas: ${closureNotes.trim()}",
            )
            Result.success(finalStatus)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun reopenClosedReception(
        actor: UserAccount,
        invoice: Invoice,
        reason: String,
    ): Result<Unit> {
        val path = "invoices/${invoice.id}"
        return try {
            core.requireUserId()
            require(actor.roleEnum.canCloseReceptions()) {
                "Solo un supervisor o administrador puede reabrir recepciones cerradas."
            }
            require(reason.trim().length >= 8) {
                "Ingresa una justificación detallada (mínimo 8 caracteres) para la reapertura."
            }
            if (core.useSupabase) {
                core.supabaseHttp().rpc(
                    "fn_reopen_reception",
                    JSONObject().apply {
                        put("p_invoice_id", invoice.id)
                        put("p_reason", reason.trim().take(1000))
                    },
                )
                core.notifyLocalMutation("invoices")
                core.writeAuditLog(
                    actor = actor,
                    action = "INVOICE_REOPENED",
                    targetCollection = "invoices",
                    targetId = invoice.id,
                    summary = "Reapertura excepcional de factura ${invoice.folio}. Motivo: ${reason.trim()}",
                )
                return Result.success(Unit)
            }
            db.collection("invoices").document(invoice.id).update(
                mapOf(
                    "status" to InvoiceStatus.IN_PROGRESS.name,
                    "reopenCount" to (invoice.reopenCount + 1L),
                    "closureNotes" to "Reabierta por ${actor.displayName}: ${reason.trim()}".take(1000),
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
            core.writeAuditLog(
                actor = actor,
                action = "INVOICE_REOPENED",
                targetCollection = "invoices",
                targetId = invoice.id,
                summary = "Reapertura excepcional de factura ${invoice.folio}. Motivo: ${reason.trim()}",
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun cancelInvoice(
        actor: UserAccount,
        invoiceId: String,
        reason: String,
    ): Result<Unit> {
        val path = "invoices/$invoiceId"
        return try {
            val uid = core.requireUserId()
            require(actor.roleEnum.canCloseReceptions()) {
                "Solo supervisores o administradores pueden cancelar facturas."
            }
            val note = reason.trim().ifBlank { "Cancelada por administración." }.take(1000)
            if (core.useSupabase) {
                val nowIso = isoNow()
                core.supabaseHttp().restPatch(
                    "invoices",
                    mapOf("id" to "eq.$invoiceId"),
                    JSONObject().apply {
                        put("status", InvoiceStatus.CANCELLED.name)
                        put("closed_at", nowIso)
                        put("closed_by_uid", uid)
                        put("closed_by_name", actor.displayName.take(120))
                        put("closure_notes", note)
                        put("updated_at", nowIso)
                    }.toString(),
                )
                core.notifyLocalMutation("invoices")
                core.writeAuditLog(
                    actor = actor,
                    action = "INVOICE_CANCELLED",
                    targetCollection = "invoices",
                    targetId = invoiceId,
                    summary = "Factura cancelada. Motivo: ${reason.trim()}",
                )
                return Result.success(Unit)
            }
            db.collection("invoices").document(invoiceId).update(
                mapOf(
                    "status" to InvoiceStatus.CANCELLED.name,
                    "closedAt" to FieldValue.serverTimestamp(),
                    "closedByUid" to uid,
                    "closedByName" to actor.displayName.take(120),
                    "closureNotes" to note,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
            core.writeAuditLog(
                actor = actor,
                action = "INVOICE_CANCELLED",
                targetCollection = "invoices",
                targetId = invoiceId,
                summary = "Factura cancelada. Motivo: ${reason.trim()}",
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    private fun isRetryableDeletionFailure(err: Throwable): Boolean = when {
        err is java.io.IOException -> true
        err is SupabaseException -> err.httpStatus == 0 || err.isServerPaused || err.isRateLimited || err.httpStatus >= 500
        else -> false
    }

    suspend fun deleteUnstartedInvoice(
        actor: UserAccount,
        invoiceId: String,
        reason: String,
        folioHint: String = "",
        operationId: String? = null,
    ): Result<DeleteReceptionResult> {
        val path = "invoices/$invoiceId"
        return try {
            val uid = core.requireUserId()
            require(actor.isOperational && actor.roleEnum.canDeleteUnstartedInvoices()) {
                "Solo Supervisor o Administrador pueden eliminar facturas sin recepción iniciada."
            }
            val cleanReason = reason.trim()
            require(cleanReason.length >= 4) {
                "Ingresa un motivo obligatorio (mínimo 4 caracteres) para registrar la eliminación en auditoría."
            }
            if (core.useSupabase) {
                val cache = effectiveLocalCache()
                if (cache?.isDeletionQueuedForInvoice(invoiceId) == true) {
                    return Result.success(
                        DeleteReceptionResult(
                            invoiceId = invoiceId,
                            folio = folioHint,
                            driveRowsDeleted = 0,
                            driveFilesDeleted = 0,
                            driveErrors = emptyList(),
                            storagePathsDeleted = emptyList(),
                            queuedOffline = true,
                        ),
                    )
                }

                val opId = operationId?.takeIf { it.isNotBlank() }
                    ?: "del_inv_${invoiceId}_${UUID.randomUUID().toString().take(8)}"

                try {
                    val res = GoogleDriveEdgeClient(core.supabaseHttp())
                        .deleteUnstartedInvoice(invoiceId, cleanReason, opId)
                        .getOrThrow()
                    withContext(Dispatchers.IO) {
                        cache?.clearInvoiceLocalArtifacts(invoiceId, res.storagePathsDeleted)
                    }
                    core.appContext?.let { ctx ->
                        runCatching { LocalPreferencesStore(ctx).clearCountDraftsForInvoice(invoiceId) }
                    }
                    if (res.pendingDriveDeletions > 0 || res.pendingQueueCount > 0 || res.driveErrors.isNotEmpty() ||
                        res.pendingFolderDeletions > 0 || res.pendingFolderQueueCount > 0 || res.folderErrors.isNotEmpty()
                    ) {
                        val firstErr = (res.driveErrors + res.folderErrors).firstOrNull()
                        val totalPending = res.pendingQueueCount + res.pendingFolderQueueCount
                        cache?.enqueueDeletionSyncOp(
                            PendingSyncOp(
                                operationId = "retry_drive_deletions",
                                invoiceId = "",
                                itemId = "",
                                opType = SyncOpType.RETRY_DRIVE_DELETIONS,
                                payloadJson = JSONObject().put("sourceFolio", res.folio.ifBlank { folioHint }).toString(),
                                status = SyncOpStatus.FAILED,
                                lastError = firstErr
                                    ?: "$totalPending elemento(s) pendientes por limpiar en Drive",
                                nextRetryAtMs = System.currentTimeMillis() + 15_000L,
                            ),
                        )
                        core.appContext?.let { OfflineSyncWorker.schedule(it, immediate = false) }
                    }
                    core.notifyLocalMutation("invoices")
                    core.notifyLocalMutation("notifications")
                    return Result.success(res)
                } catch (err: CancellationException) {
                    throw err
                } catch (err: Throwable) {
                    if (!isRetryableDeletionFailure(err)) {
                        throw err
                    }
                    val errMsg = err.message ?: "Sin conexión con el servidor"
                    val queuedOpId = cache?.enqueueDeletionSyncOp(
                        PendingSyncOp(
                            operationId = opId,
                            invoiceId = invoiceId,
                            itemId = "",
                            opType = SyncOpType.DELETE_UNSTARTED_INVOICE,
                            payloadJson = JSONObject().apply {
                                put("invoiceId", invoiceId)
                                put("folio", folioHint)
                                put("reason", cleanReason)
                            }.toString(),
                            status = SyncOpStatus.FAILED,
                            retryCount = 1,
                            lastError = errMsg,
                            nextRetryAtMs = System.currentTimeMillis() + 15_000L,
                        ),
                    ) ?: opId
                    core.appContext?.let { OfflineSyncWorker.schedule(it, immediate = false) }
                    return Result.success(
                        DeleteReceptionResult(
                            invoiceId = invoiceId,
                            folio = folioHint,
                            driveRowsDeleted = 0,
                            driveFilesDeleted = 0,
                            driveErrors = listOf(errMsg),
                            storagePathsDeleted = emptyList(),
                            queuedOffline = true,
                            operationId = queuedOpId,
                        ),
                    )
                }
            }
            val invRef = db.collection("invoices").document(invoiceId)
            val invSnap = invRef.get().await()
            require(invSnap.exists()) { "La factura no existe." }

            val invoice = invSnap.toObject(Invoice::class.java)
                ?: throw IllegalStateException("No se pudo leer la factura.")

            require(invoice.isUnstarted) {
                "No se puede eliminar la factura porque su recepción ya ha iniciado formalmente."
            }

            val canDelete = actor.roleEnum.canDeleteUnstartedInvoices() || invoice.createdByUid == uid
            require(canDelete) { "No tienes autorización para eliminar esta factura." }

            val movesSnap = invRef.collection("movements")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .get()
                .await()
            require(movesSnap.isEmpty) { "No se puede eliminar una factura con movimientos de recepción." }

            val partsSnap = invRef.collection("participants")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .get()
                .await()
            val activeParticipants = partsSnap.toObjects(ReceptionParticipant::class.java)
                .count { it.movementCount > 0L || it.totalReceivedPieces > 0L }
            require(activeParticipants == 0) { "Existen participantes con conteos activos en esta factura." }

            invRef.delete().await()

            core.writeAuditLog(
                actor = actor,
                action = "INVOICE_DELETED",
                targetCollection = "invoices",
                targetId = invoiceId,
                summary = "Factura eliminada antes de iniciar recepción: ${invoice.folio} (${invoice.supplierName}). Motivo: $cleanReason",
            )
            Result.success(
                DeleteReceptionResult(
                    invoiceId = invoiceId,
                    folio = invoice.folio,
                    driveRowsDeleted = 0,
                    driveFilesDeleted = 0,
                    driveErrors = emptyList(),
                    storagePathsDeleted = emptyList(),
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    /**
     * Eliminación completa exclusiva del Administrador:
     * - Elimina la recepción y todas sus tablas hijas en PostgreSQL (ítems, movimientos, asignaciones, lotes, incidencias, fotos).
     * - Encola y elimina físicamente los archivos asociados (PDF, XML, fotografías de evidencia) en Google Drive privado
     *   únicamente cuando ningún otro registro los referencia.
     * - Si falla la red, encola la eliminación en SQLite `pending_sync_ops` para reintento idempotente automático.
     */
    suspend fun deleteReceptionWithFiles(
        actor: UserAccount,
        invoiceId: String,
        reason: String,
        folioHint: String = "",
        operationId: String? = null,
    ): Result<DeleteReceptionResult> {
        val path = "invoices/$invoiceId"
        return try {
            core.requireUserId()
            require(actor.isOperational && actor.roleEnum.canDeleteStartedOrClosedReceptions()) {
                "Solo el Administrador puede eliminar recepciones y sus archivos."
            }
            val cleanReason = reason.trim()
            require(cleanReason.length >= 4) {
                "Ingresa un motivo breve (mínimo 4 caracteres) para registrar la eliminación en auditoría."
            }

            if (core.useSupabase) {
                val cache = effectiveLocalCache()
                if (cache?.isDeletionQueuedForInvoice(invoiceId) == true) {
                    return Result.success(
                        DeleteReceptionResult(
                            invoiceId = invoiceId,
                            folio = folioHint,
                            driveRowsDeleted = 0,
                            driveFilesDeleted = 0,
                            driveErrors = emptyList(),
                            storagePathsDeleted = emptyList(),
                            queuedOffline = true,
                        ),
                    )
                }

                val opId = operationId?.takeIf { it.isNotBlank() }
                    ?: "del_rec_${invoiceId}_${UUID.randomUUID().toString().take(8)}"

                try {
                    val res = GoogleDriveEdgeClient(core.supabaseHttp())
                        .deleteReceptionAndDriveFiles(invoiceId, cleanReason, opId)
                        .getOrThrow()
                    withContext(Dispatchers.IO) {
                        cache?.clearInvoiceLocalArtifacts(invoiceId, res.storagePathsDeleted)
                    }
                    core.appContext?.let { ctx ->
                        runCatching { LocalPreferencesStore(ctx).clearCountDraftsForInvoice(invoiceId) }
                    }
                    if (res.pendingDriveDeletions > 0 || res.pendingQueueCount > 0 || res.driveErrors.isNotEmpty() ||
                        res.pendingFolderDeletions > 0 || res.pendingFolderQueueCount > 0 || res.folderErrors.isNotEmpty()
                    ) {
                        val firstErr = (res.driveErrors + res.folderErrors).firstOrNull()
                        val totalPending = res.pendingQueueCount + res.pendingFolderQueueCount
                        cache?.enqueueDeletionSyncOp(
                            PendingSyncOp(
                                operationId = "retry_drive_deletions",
                                invoiceId = "",
                                itemId = "",
                                opType = SyncOpType.RETRY_DRIVE_DELETIONS,
                                payloadJson = JSONObject().put("sourceFolio", res.folio.ifBlank { folioHint }).toString(),
                                status = SyncOpStatus.FAILED,
                                lastError = firstErr
                                    ?: "$totalPending elemento(s) pendientes por limpiar en Drive",
                                nextRetryAtMs = System.currentTimeMillis() + 15_000L,
                            ),
                        )
                        core.appContext?.let { OfflineSyncWorker.schedule(it, immediate = false) }
                    }
                    core.notifyLocalMutation("invoices")
                    core.notifyLocalMutation("incidents")
                    core.notifyLocalMutation("notifications")
                    return Result.success(res)
                } catch (err: CancellationException) {
                    throw err
                } catch (err: Throwable) {
                    if (!isRetryableDeletionFailure(err)) {
                        throw err
                    }
                    val errMsg = err.message ?: "Sin conexión con el servidor"
                    val queuedOpId = cache?.enqueueDeletionSyncOp(
                        PendingSyncOp(
                            operationId = opId,
                            invoiceId = invoiceId,
                            itemId = "",
                            opType = SyncOpType.DELETE_RECEPTION,
                            payloadJson = JSONObject().apply {
                                put("invoiceId", invoiceId)
                                put("folio", folioHint)
                                put("reason", cleanReason)
                            }.toString(),
                            status = SyncOpStatus.FAILED,
                            retryCount = 1,
                            lastError = errMsg,
                            nextRetryAtMs = System.currentTimeMillis() + 15_000L,
                        ),
                    ) ?: opId
                    core.appContext?.let { OfflineSyncWorker.schedule(it, immediate = false) }
                    return Result.success(
                        DeleteReceptionResult(
                            invoiceId = invoiceId,
                            folio = folioHint,
                            driveRowsDeleted = 0,
                            driveFilesDeleted = 0,
                            driveErrors = listOf(errMsg),
                            storagePathsDeleted = emptyList(),
                            queuedOffline = true,
                            operationId = queuedOpId,
                        ),
                    )
                }
            }

            val invRef = db.collection("invoices").document(invoiceId)
            val invSnap = invRef.get().await()
            require(invSnap.exists()) { "La recepción/factura no existe." }
            val invoice = invSnap.toObject(Invoice::class.java)
                ?: throw IllegalStateException("No se pudo leer la recepción.")

            val storagePaths = linkedSetOf<String>()
            invoice.storagePdfPath?.takeIf { it.isNotBlank() }?.let { storagePaths.add(it) }
            invoice.storageXmlPath?.takeIf { it.isNotBlank() }?.let { storagePaths.add(it) }

            val evSnap = invRef.collection("evidencePhotos").get().await()
            evSnap.toObjects(EvidencePhotoRecord::class.java).forEach { ev ->
                if (ev.storagePath.isNotBlank()) storagePaths.add(ev.storagePath)
                ev.thumbnailStoragePath?.takeIf { it.isNotBlank() }?.let { storagePaths.add(it) }
            }

            var deletedStorageCount = 0
            val storage = Firebase.storage
            storagePaths.forEach { sp ->
                if (!sp.startsWith("drive://")) {
                    runCatching { storage.reference.child(sp).delete().await() }.onSuccess {
                        deletedStorageCount++
                    }
                }
            }

            for (subName in listOf("items", "movements", "participants", "locks", "evidencePhotos", "physicalLotReservations")) {
                val subSnap = invRef.collection(subName).get().await()
                subSnap.documents.chunked(400).forEach { chunk ->
                    val b = db.batch()
                    chunk.forEach { b.delete(it.reference) }
                    b.commit().await()
                }
            }

            val incSnap = db.collection("incidents").whereEqualTo("invoiceId", invoiceId).get().await()
            incSnap.documents.chunked(400).forEach { chunk ->
                val b = db.batch()
                chunk.forEach { b.delete(it.reference) }
                b.commit().await()
            }

            invRef.delete().await()

            withContext(Dispatchers.IO) {
                effectiveLocalCache()?.clearInvoiceLocalArtifacts(invoiceId, storagePaths.toList())
            }
            core.appContext?.let { ctx ->
                runCatching { LocalPreferencesStore(ctx).clearCountDraftsForInvoice(invoiceId) }
            }
            core.writeAuditLog(
                actor = actor,
                action = "RECEPTION_DELETED",
                targetCollection = "invoices",
                targetId = invoiceId,
                summary = "Eliminó recepción folio ${invoice.folio} (${invoice.supplierName}, archivos=$deletedStorageCount). Motivo: $cleanReason",
            )
            Result.success(
                DeleteReceptionResult(
                    invoiceId = invoiceId,
                    folio = invoice.folio,
                    driveRowsDeleted = deletedStorageCount,
                    driveFilesDeleted = deletedStorageCount,
                    driveErrors = emptyList(),
                    storagePathsDeleted = storagePaths.toList(),
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    suspend fun retryPendingDriveDeletions(
        actor: UserAccount,
        force: Boolean = true,
    ): Result<RetryDriveDeletionsResult> {
        return try {
            core.requireUserId()
            require(actor.isOperational && actor.roleEnum.canDeleteUnstartedInvoices()) {
                "Solo Supervisor o Administrador pueden reintentar eliminaciones pendientes."
            }
            if (!core.useSupabase) {
                return Result.success(
                    RetryDriveDeletionsResult(
                        processed = 0,
                        driveFilesDeleted = 0,
                        pendingCount = 0,
                        driveErrors = emptyList(),
                        items = emptyList(),
                    ),
                )
            }
            val res = GoogleDriveEdgeClient(core.supabaseHttp())
                .retryDriveDeletions(force = force)
                .getOrThrow()
            if (res.pendingCount == 0 && res.driveErrors.isEmpty() &&
                res.pendingFolderCount == 0 && res.folderErrors.isEmpty()
            ) {
                effectiveLocalCache()?.markPendingSyncSuccess("retry_drive_deletions")
            }
            Result.success(res)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun fetchPendingServerDriveDeletions(
        actor: UserAccount,
    ): Result<List<ServerDriveDeletionItem>> {
        return try {
            core.requireUserId()
            if (!core.useSupabase || !actor.isOperational || !actor.roleEnum.canDeleteUnstartedInvoices()) {
                return Result.success(emptyList())
            }
            GoogleDriveEdgeClient(core.supabaseHttp()).fetchDriveDeletionQueueStatus()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun recoverOrphanDriveFiles(
        actor: UserAccount,
        dryRun: Boolean = true,
        confirmDelete: Boolean = false,
        reason: String = "Recuperación segura de archivos huérfanos en Google Drive",
    ): Result<OrphanRecoveryResult> {
        return try {
            core.requireUserId()
            require(actor.isOperational && actor.roleEnum.canDeleteStartedOrClosedReceptions()) {
                "Solo el Administrador puede analizar o recuperar archivos huérfanos en Google Drive."
            }
            require(dryRun || confirmDelete) {
                "La vista previa es el modo predeterminado. Se requiere confirmación explícita para eliminar huérfanos."
            }
            if (!core.useSupabase) {
                return Result.failure(IllegalStateException("Disponible únicamente en modo Supabase + Google Drive."))
            }
            GoogleDriveEdgeClient(core.supabaseHttp()).recoverOrphanDriveFiles(
                dryRun = dryRun,
                confirmDelete = confirmDelete,
                reason = reason,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun recoverEmptyDriveFolders(
        actor: UserAccount,
        dryRun: Boolean = true,
        confirmDelete: Boolean = false,
        reason: String = "Limpieza administrativa de carpetas vacías antiguas de MATHERRAM",
    ): Result<EmptyFolderCleanupResult> {
        return try {
            core.requireUserId()
            require(actor.isOperational && actor.roleEnum.canDeleteStartedOrClosedReceptions()) {
                "Solo el Administrador puede analizar o limpiar carpetas vacías en Google Drive."
            }
            require(dryRun || confirmDelete) {
                "La vista previa es el modo predeterminado. Se requiere confirmación explícita para eliminar carpetas vacías."
            }
            if (!core.useSupabase) {
                return Result.failure(IllegalStateException("Disponible únicamente en modo Supabase + Google Drive."))
            }
            GoogleDriveEdgeClient(core.supabaseHttp()).recoverEmptyDriveFolders(
                dryRun = dryRun,
                confirmDelete = confirmDelete,
                reason = reason,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun saveBarcodeMapping(
        actor: UserAccount,
        barcode: String,
        barcodeFormat: String?,
        internalCode: String,
        productDescription: String,
        supplierName: String?,
        unitOfMeasure: String?,
        presentation: String?,
        internalProductId: String? = null,
        supplierRfc: String? = null,
    ): Result<Unit> {
        val cleanBarcode = barcode.trim()
        val mappingId = "bc_${cleanBarcode.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(100)}"
        val path = "barcodeMappings/$mappingId"
        return try {
            val uid = core.requireUserId()
            require(actor.roleEnum.canManageBarcodes()) {
                "Solo supervisores o administradores pueden registrar equivalencias de códigos."
            }
            require(cleanBarcode.length in 3..80) { "El código de barras debe tener entre 3 y 80 caracteres." }
            require(internalCode.trim().length in 1..64) { "El código interno es obligatorio." }
            require(productDescription.trim().length in 1..240) { "La descripción es obligatoria." }

            val cleanFormat = barcodeFormat?.trim()?.take(32)?.ifBlank { null }
            val cleanInternalCode = internalCode.trim().take(64)
            val cleanDesc = productDescription.trim().take(240)
            val cleanSupplierName = supplierName?.trim()?.take(160)?.ifBlank { null }
            val cleanSupplierRfc = supplierRfc?.trim()?.uppercase()?.take(20)?.ifBlank { null }
            val cleanUnit = unitOfMeasure?.trim()?.take(32)?.ifBlank { null }
            val cleanPres = presentation?.trim()?.take(80)?.ifBlank { null }

            if (core.useSupabase) {
                core.supabaseHttp().restUpsert(
                    "barcode_mappings",
                    JSONArray().put(
                        JSONObject().apply {
                            put("id", mappingId)
                            put("barcode", cleanBarcode)
                            put("barcode_format", cleanFormat ?: JSONObject.NULL)
                            put("internal_code", cleanInternalCode)
                            put("internal_product_id", internalProductId ?: JSONObject.NULL)
                            put("product_description", cleanDesc)
                            put("supplier_name", cleanSupplierName ?: JSONObject.NULL)
                            put("supplier_rfc", cleanSupplierRfc ?: JSONObject.NULL)
                            put("unit_of_measure", cleanUnit ?: JSONObject.NULL)
                            put("presentation", cleanPres ?: JSONObject.NULL)
                            put("verified_by_uid", uid)
                            put("verified_by_name", actor.displayName.take(120))
                            put("organization_id", MATHERRAM_ORG_ID)
                            put("updated_at", isoNow())
                        },
                    ).toString(),
                    onConflict = "id",
                )
            } else {
                val docRef = db.collection("barcodeMappings").document(mappingId)
                val existing = docRef.get().await()
                FirestoreDiagnostics.recordSingleGet("barcode_mapping_get", existing.exists())
                if (existing.exists()) {
                    val updateMap = mutableMapOf<String, Any?>(
                        "barcodeFormat" to cleanFormat,
                        "internalCode" to cleanInternalCode,
                        "internalProductId" to internalProductId,
                        "productDescription" to cleanDesc,
                        "supplierName" to cleanSupplierName,
                        "supplierRfc" to cleanSupplierRfc,
                        "unitOfMeasure" to cleanUnit,
                        "presentation" to cleanPres,
                        "verifiedByUid" to uid,
                        "verifiedByName" to actor.displayName.take(120),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ).filterValues { it != null }
                    docRef.update(updateMap).await()
                } else {
                    val createMap = mutableMapOf<String, Any?>(
                        "barcode" to cleanBarcode,
                        "barcodeFormat" to cleanFormat,
                        "internalCode" to cleanInternalCode,
                        "internalProductId" to internalProductId,
                        "productDescription" to cleanDesc,
                        "supplierName" to cleanSupplierName,
                        "supplierRfc" to cleanSupplierRfc,
                        "unitOfMeasure" to cleanUnit,
                        "presentation" to cleanPres,
                        "verifiedByUid" to uid,
                        "verifiedByName" to actor.displayName.take(120),
                        "organizationId" to MATHERRAM_ORG_ID,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ).filterValues { it != null }
                    docRef.set(createMap).await()
                }
                FirestoreDiagnostics.recordWrite("barcode_mapping_save", 1)
            }

            effectiveLocalCache()?.upsertBarcodeMappings(
                listOf(
                    BarcodeMapping(
                        id = mappingId,
                        barcode = cleanBarcode,
                        barcodeFormat = cleanFormat,
                        internalCode = cleanInternalCode,
                        internalProductId = internalProductId,
                        productDescription = cleanDesc,
                        supplierName = cleanSupplierName,
                        supplierRfc = cleanSupplierRfc,
                        unitOfMeasure = cleanUnit,
                        presentation = cleanPres,
                        verifiedByUid = uid,
                        verifiedByName = actor.displayName.take(120),
                    ),
                ),
            )

            core.writeAuditLog(
                actor = actor,
                action = "BARCODE_MAPPED",
                targetCollection = "barcodeMappings",
                targetId = mappingId,
                summary = "Equivalencia verificada: código de barras $cleanBarcode -> código interno $cleanInternalCode.",
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }
}
