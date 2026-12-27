package com.example.data.repository

import android.content.Context
import com.example.R
import com.example.data.import.SpreadsheetParser
import com.example.data.local.CatalogLocalCache
import com.example.data.remote.SupabaseConfig
import com.example.data.remote.SupabaseErrorCategory
import com.example.data.remote.SupabaseException
import com.example.data.remote.SupabaseHttpClient
import com.example.data.remote.SupabaseMappers.toBarcodeMapping
import com.example.data.remote.SupabaseMappers.toInventoryImportBatch
import com.example.data.remote.SupabaseMappers.toMasterProduct
import com.example.data.remote.SupabaseMappers.toProductModificationLog
import com.example.data.remote.SupabaseMappers.toSupabaseJson
import com.example.data.remote.SupabaseMappers.toSupplierParsingRule
import com.example.data.remote.SupabaseMappers.toSupplierProductMapping
import com.example.domain.catalog.CatalogChunkEngine
import com.example.domain.catalog.CodeInterpreter
import com.example.domain.catalog.ProductMatcher
import com.example.domain.model.BarcodeMapping
import com.example.domain.model.BulkImportResumeCheckpoint
import com.example.domain.model.CATALOG_CHUNKS_COLLECTION
import com.example.domain.model.CATALOG_MANIFEST_DOC_ID
import com.example.domain.model.CATALOG_MIGRATION_DOC_ID
import com.example.domain.model.CATALOG_SYNC_COLLECTION
import com.example.domain.model.CatalogChunkDoc
import com.example.domain.model.CatalogManifestChunkEntryDoc
import com.example.domain.model.CatalogManifestDoc
import com.example.domain.model.CatalogMigrationStateDoc
import com.example.domain.model.CatalogSyncPhase
import com.example.domain.model.CatalogSyncStatus
import com.example.domain.model.IncidentStatus
import com.example.domain.model.IncidentType
import com.example.domain.model.InventoryImportBatch
import com.example.domain.model.MATHERRAM_ORG_ID
import com.example.domain.model.MasterProduct
import com.example.domain.model.NotificationType
import com.example.domain.model.ProductModificationLog
import com.example.domain.model.SupplierParsingRule
import com.example.domain.model.SupplierProductMapping
import com.example.domain.model.UserAccount
import com.example.domain.model.UserRole
import com.example.security.FIRESTORE_SAFE_DAILY_READ_BUDGET
import com.example.security.FIRESTORE_SAFE_DAILY_WRITE_BUDGET
import com.example.security.FirestoreDiagnostics
import com.example.security.FirestoreQuotaGuard
import com.example.security.OperationType
import com.example.security.QuotaCooldownException
import com.example.security.handleFirestoreError
import com.example.security.toUserFacingErrorMessage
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import java.util.Date
import java.util.Locale
import java.util.UUID

data class CatalogDeltaSyncSummary(
    val productsUpdated: Int = 0,
    val chunksDownloaded: Int = 0,
    val supplierMappingsUpdated: Int = 0,
    val supplierRulesUpdated: Int = 0,
    val barcodeMappingsUpdated: Int = 0,
    val manifestVersion: Long = 0L,
    val isPendingMigration: Boolean = false,
)

data class MigrationInspectionResult(
    val manifestExists: Boolean,
    val publishedVersion: Long,
    val remoteManifestProducts: Int,
    val remoteManifestChunks: Int,
    val localCachedProducts: Int,
    val migrationStatus: String,
    val lastProcessedProductId: String?,
    val processedProducts: Int,
    val estimatedReads: Long,
    val estimatedWrites: Long,
    val exceedsSafeDailyBudget: Boolean,
)

data class MigrationProgress(
    val phaseLabel: String,
    val processedProducts: Int,
    val estimatedTotalProducts: Int,
    val chunksWritten: Int,
    val totalChunks: Int,
    val pausedForQuota: Boolean = false,
)

data class ClassificationReviewPage(
    val items: List<MasterProduct>,
    val total: Int,
    val offset: Int,
    val hasMore: Boolean,
)

/**
 * Repositorio del catálogo maestro MATHERRAM optimizado para operar dentro de la cuota gratuita:
 * - Sincronización diferencial por manifiesto (`catalogSync/manifest` -> 1 lectura cuando no hay cambios).
 * - Descarga en bloques (`catalogChunks`) con verificación SHA-256 y persistencia atómica en SQLite FTS4.
 * - Búsquedas y escaneo de códigos 100% locales sobre SQLite (`0` lecturas en Firestore).
 * - Importación masiva diferencial: omite filas sin cambios reales y republica únicamente cubetas afectadas.
 * - Herramienta única Admin para migrar el catálogo legado de `products` a `catalogChunks` con checkpoints.
 */
class ProductCatalogRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth,
    private val localCache: CatalogLocalCache? = null,
    private val appContext: Context? = null,
    private val httpClientOverride: SupabaseHttpClient? = null,
) {
    constructor(context: Context) : this(
        db = FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id),
        ),
        localCache = CatalogLocalCache.getInstance(context.applicationContext),
        appContext = context.applicationContext,
    )

    private val useSupabase: Boolean
        get() = httpClientOverride != null || (SupabaseConfig.isConfigured && appContext != null)

    private fun supabaseHttp(): SupabaseHttpClient =
        httpClientOverride ?: SupabaseHttpClient.getInstance(requireNotNull(appContext))

    private fun requireUserId(): String =
        if (useSupabase) {
            supabaseHttp().currentUserId
                ?: throw IllegalStateException("Debes iniciar sesión antes de acceder al catálogo.")
        } else {
            auth.currentUser?.uid
                ?: throw IllegalStateException("Debes iniciar sesión antes de acceder al catálogo.")
        }

    private val syncMutex = Mutex()
    private val _syncStatus = MutableStateFlow(CatalogSyncStatus(phase = CatalogSyncPhase.IDLE))
    val syncStatus: StateFlow<CatalogSyncStatus> = _syncStatus.asStateFlow()

    private val _pendingImportCheckpoint = MutableStateFlow<BulkImportResumeCheckpoint?>(null)
    val pendingImportCheckpoint: StateFlow<BulkImportResumeCheckpoint?> = _pendingImportCheckpoint.asStateFlow()

    suspend fun refreshLocalSyncStatusFromCache() {
        val cache = localCache ?: return
        val snapshot = withContext(Dispatchers.IO) {
            val manifest = cache.getManifestSyncState()
            _syncStatus.value.copy(
                localProductCount = cache.getProductCount(),
                manifestVersion = manifest.manifestVersion,
                lastSyncEpochMs = manifest.lastSyncMs,
                totalChunksCount = cache.getInstalledChunksCount(),
            )
        }
        _syncStatus.value = snapshot
        loadPendingImportCheckpoint()
    }

    suspend fun loadPendingImportCheckpoint(): BulkImportResumeCheckpoint? {
        val loaded = withContext(Dispatchers.IO) {
            localCache?.loadSyncCheckpoint(BULK_IMPORT_CHECKPOINT_KEY)?.let { raw ->
                parseBulkImportCheckpoint(raw)
            }
        }
        _pendingImportCheckpoint.value = loaded
        return loaded
    }

    suspend fun dismissPendingImportCheckpoint() {
        withContext(Dispatchers.IO) {
            localCache?.clearSyncCheckpoint(BULK_IMPORT_CHECKPOINT_KEY)
        }
        _pendingImportCheckpoint.value = null
    }

    companion object {
        private const val MANIFEST_CHECK_THROTTLE_MS = 5L * 60L * 1000L
        private const val PUBLISH_LOCK_TTL_MS = 180_000L
        private const val CHUNKS_PER_WRITE_BATCH = 8
        private const val BULK_IMPORT_CHECKPOINT_KEY = "bulk_import_progress"
        private const val BULK_IMPORT_CHUNK_SIZE = 400

        fun computeImportFileSha256(
            workbook: SpreadsheetParser.ParsedWorkbook,
            sheetName: String?,
            summary: SpreadsheetParser.ImportPreviewSummary,
            actionRows: List<SpreadsheetParser.InterpretedImportRow>,
        ): String {
            val canonicalContent = buildString {
                append(workbook.fileName).append('|')
                append(workbook.format.name).append('|')
                if (workbook.rawFileSha256.isNotBlank()) {
                    append(workbook.rawFileSha256).append('|')
                }
                append(sheetName.orEmpty()).append('|')
                append(summary.rowsProcessed).append('|')
                append(summary.validProducts)
                actionRows.forEach { row ->
                    append('\n').append(row.matchedProductId.orEmpty()).append('|')
                        .append(row.originalCode1).append('|')
                        .append(row.originalCode2).append('|')
                        .append(row.productName).append('|')
                        .append(row.unitOfMeasure)
                }
            }
            return CatalogChunkEngine.sha256Hex(canonicalContent)
        }

        private fun parseBulkImportCheckpoint(rawJson: String): BulkImportResumeCheckpoint? =
            runCatching {
                val obj = JSONObject(rawJson)
                val sessionId = obj.optString("importSessionId", "").trim()
                val fileSha = obj.optString("fileSha256", "").trim()
                val fileName = obj.optString("fileName", "").trim()
                if (sessionId.isBlank() || fileSha.isBlank() || fileName.isBlank()) return@runCatching null
                val indicesArr = obj.optJSONArray("committedChunkIndices") ?: JSONArray()
                val indices = List(indicesArr.length()) { idx -> indicesArr.optInt(idx, -1) }.filter { it >= 0 }
                BulkImportResumeCheckpoint(
                    importSessionId = sessionId,
                    fileName = fileName,
                    sheetName = obj.optString("sheetName", "").ifBlank { null },
                    fileFormat = obj.optString("fileFormat", "XLSX"),
                    fileSha256 = fileSha,
                    totalRows = obj.optLong("totalRows", 0L),
                    validRows = obj.optLong("validRows", 0L),
                    totalChunks = obj.optInt("totalChunks", 1).coerceAtLeast(1),
                    committedChunks = obj.optInt("committedChunks", indices.size),
                    committedChunkIndices = indices,
                    insertedCount = obj.optLong("insertedCount", 0L),
                    updatedCount = obj.optLong("updatedCount", 0L),
                    duplicateCount = obj.optLong("duplicateCount", 0L),
                    conflictCount = obj.optLong("conflictCount", 0L),
                    incompleteCount = obj.optLong("incompleteCount", 0L),
                    needsReviewCount = obj.optLong("needsReviewCount", 0L),
                    updatedAtMs = obj.optLong("updatedAtMs", System.currentTimeMillis()),
                )
            }.getOrNull()

        private fun BulkImportResumeCheckpoint.toCheckpointJson(): String =
            JSONObject().apply {
                put("importSessionId", importSessionId)
                put("fileName", fileName)
                put("sheetName", sheetName ?: JSONObject.NULL)
                put("fileFormat", fileFormat)
                put("fileSha256", fileSha256)
                put("totalRows", totalRows)
                put("validRows", validRows)
                put("totalChunks", totalChunks)
                put("committedChunks", committedChunks)
                put("committedChunkIndices", JSONArray(committedChunkIndices))
                put("insertedCount", insertedCount)
                put("updatedCount", updatedCount)
                put("duplicateCount", duplicateCount)
                put("conflictCount", conflictCount)
                put("incompleteCount", incompleteCount)
                put("needsReviewCount", needsReviewCount)
                put("updatedAtMs", updatedAtMs)
            }.toString()
    }

    /**
     * Sincronización inteligente por manifiesto:
     * 1) Si no se fuerza y la última revisión fue hace < 5 min con caché válida -> 0 lecturas.
     * 2) Consulta 1 solo documento: `catalogSync/manifest`.
     * 3) Si `publishedVersion` y hashes coinciden -> 0 chunks descargados.
     * 4) Si hay diferencias -> descarga únicamente chunks nuevos/modificados y actualiza SQLite en transacción.
     * 5) Nunca dispara descargas completas de `products` si aún no existe el manifiesto.
     */
    suspend fun syncCatalogIncremental(
        forceFull: Boolean = false,
        @Suppress("UNUSED_PARAMETER") maxProductPages: Int = 8,
    ): Result<CatalogDeltaSyncSummary> = syncMutex.withLock {
        val cache = localCache ?: return@withLock Result.success(CatalogDeltaSyncSummary())
        if (useSupabase) {
            return@withLock syncCatalogIncrementalSupabase(cache = cache, forceFull = forceFull)
        }
        return@withLock try {
            requireUserId()
            val nowMs = System.currentTimeMillis()
            val localState = withContext(Dispatchers.IO) { cache.getManifestSyncState() }
            val localCount = withContext(Dispatchers.IO) { cache.getProductCount() }
            val installedChunks = withContext(Dispatchers.IO) { cache.getInstalledChunkHashes() }

            if (FirestoreQuotaGuard.isQuotaCooldownActive(nowMs)) {
                _syncStatus.value = CatalogSyncStatus(
                    phase = if (localCount > 0) CatalogSyncPhase.OFFLINE_LOCAL else CatalogSyncPhase.ERROR,
                    localProductCount = localCount,
                    manifestVersion = localState.manifestVersion,
                    lastSyncEpochMs = localState.lastSyncMs,
                    totalChunksCount = installedChunks.size,
                    userMessage = "Cuota temporal en espera; usando catálogo local.",
                )
                return@withLock Result.success(
                    CatalogDeltaSyncSummary(manifestVersion = localState.manifestVersion),
                )
            }

            if (!forceFull &&
                localCount > 0 &&
                localState.manifestVersion > 0L &&
                nowMs - localState.lastCheckMs < MANIFEST_CHECK_THROTTLE_MS
            ) {
                _syncStatus.value = CatalogSyncStatus(
                    phase = CatalogSyncPhase.UP_TO_DATE,
                    localProductCount = localCount,
                    manifestVersion = localState.manifestVersion,
                    lastSyncEpochMs = localState.lastSyncMs,
                    totalChunksCount = installedChunks.size,
                )
                return@withLock Result.success(
                    CatalogDeltaSyncSummary(manifestVersion = localState.manifestVersion),
                )
            }

            _syncStatus.value = _syncStatus.value.copy(
                phase = CatalogSyncPhase.UPDATING,
                localProductCount = localCount,
            )

            val manifestSnap = db.collection(CATALOG_SYNC_COLLECTION)
                .document(CATALOG_MANIFEST_DOC_ID)
                .get()
                .await()
            FirestoreDiagnostics.recordManifestCheck()
            FirestoreDiagnostics.recordSingleGet("catalog_manifest_check", manifestSnap.exists())
            withContext(Dispatchers.IO) { cache.setLastManifestCheckMs(nowMs) }

            if (!manifestSnap.exists()) {
                // Manifiesto aún no migrado por Admin: no se barre la colección `products` en clientes.
                val aux = syncSmallAuxiliaryTables(cache, force = localCount == 0 && !forceFull)
                val updatedCount = withContext(Dispatchers.IO) { cache.getProductCount() }
                _syncStatus.value = CatalogSyncStatus(
                    phase = if (updatedCount > 0) CatalogSyncPhase.UP_TO_DATE else CatalogSyncPhase.IDLE,
                    localProductCount = updatedCount,
                    manifestVersion = 0L,
                    lastSyncEpochMs = localState.lastSyncMs,
                    totalChunksCount = 0,
                    isPendingMigration = true,
                    userMessage = if (updatedCount == 0) {
                        "El administrador debe preparar la sincronización del catálogo en bloques."
                    } else "",
                )
                return@withLock Result.success(
                    CatalogDeltaSyncSummary(
                        supplierMappingsUpdated = aux.first,
                        supplierRulesUpdated = aux.second,
                        barcodeMappingsUpdated = aux.third,
                        isPendingMigration = true,
                    ),
                )
            }

            val manifestDoc = manifestSnap.toObject(CatalogManifestDoc::class.java)
                ?: throw IllegalStateException("El manifiesto del catálogo tiene formato inválido.")
            val manifest = manifestDoc.toDomainManifest()

            val diff = CatalogChunkEngine.computeManifestDiff(
                remoteManifest = manifest,
                localChunksByChunkId = installedChunks,
            )

            val needsChunkWork = diff.chunksToDownload.isNotEmpty() ||
                diff.chunkIdsToRemove.isNotEmpty() ||
                localState.manifestVersion != manifest.publishedVersion ||
                localState.manifestHash != manifest.manifestHash

            var productsUpdated = 0
            var downloadedChunks = 0

            if (needsChunkWork) {
                val totalToDownload = diff.chunksToDownload.size
                val projectedReads = FirestoreDiagnostics.currentSnapshot().readsRequested + totalToDownload
                if (totalToDownload > 2 && projectedReads > FIRESTORE_SAFE_DAILY_READ_BUDGET) {
                    throw QuotaCooldownException(
                        "Presupuesto diario preventivo de lecturas alcanzado antes de descargar $totalToDownload bloques.",
                    )
                }

                diff.chunksToDownload.forEachIndexed { idx, entry ->
                    _syncStatus.value = _syncStatus.value.copy(
                        phase = CatalogSyncPhase.UPDATING,
                        downloadedChunksThisSync = idx,
                        chunksTotalInSync = totalToDownload,
                    )
                    val chunkSnap = db.collection(CATALOG_CHUNKS_COLLECTION)
                        .document(entry.chunkId)
                        .get()
                        .await()
                    FirestoreDiagnostics.recordSingleGet("catalog_chunk_download", chunkSnap.exists())
                    val chunkDoc = chunkSnap.toObject(CatalogChunkDoc::class.java)
                        ?: throw IllegalStateException("No se encontró el bloque de catálogo ${entry.chunkId}.")

                    val decoded = withContext(Dispatchers.Default) {
                        CatalogChunkEngine.decodeChunkProducts(
                            payloadJson = chunkDoc.payloadJson,
                            expectedContentHash = entry.contentHash,
                            expectedItemCount = entry.itemCount,
                        )
                    }
                    withContext(Dispatchers.IO) {
                        cache.upsertVerifiedChunk(entry, decoded)
                    }
                    downloadedChunks++
                    productsUpdated += decoded.size
                    FirestoreDiagnostics.recordChunksDownloaded(1)
                    yield()
                }

                val activeChunkIds = manifest.chunks.mapTo(HashSet()) { it.chunkId }
                withContext(Dispatchers.IO) {
                    cache.finalizeChunkedManifestSync(
                        manifestVersion = manifest.publishedVersion,
                        manifestHash = manifest.manifestHash,
                        totalProducts = manifest.totalProducts,
                        supplierDataVersion = manifest.supplierDataVersion,
                        barcodeMappingsVersion = manifest.barcodeMappingsVersion,
                        obsoleteChunkIds = diff.chunkIdsToRemove,
                        activeChunkIds = activeChunkIds,
                        syncedAtMs = System.currentTimeMillis(),
                    )
                }
            }

            val needAux = forceFull ||
                manifest.supplierDataVersion > localState.supplierDataVersion ||
                manifest.barcodeMappingsVersion > localState.barcodeMappingsVersion ||
                withContext(Dispatchers.IO) { cache.getLastSyncMs("supplierParsingRules") == 0L }
            val aux = if (needAux) syncSmallAuxiliaryTables(cache, force = false) else Triple(0, 0, 0)

            val finalCount = withContext(Dispatchers.IO) { cache.getProductCount() }
            val finalChunks = withContext(Dispatchers.IO) { cache.getInstalledChunksCount() }
            _syncStatus.value = CatalogSyncStatus(
                phase = CatalogSyncPhase.UP_TO_DATE,
                localProductCount = finalCount,
                manifestVersion = manifest.publishedVersion,
                lastSyncEpochMs = System.currentTimeMillis(),
                totalChunksCount = finalChunks,
                downloadedChunksThisSync = downloadedChunks,
                chunksTotalInSync = diff.chunksToDownload.size,
                isPendingMigration = false,
            )

            Result.success(
                CatalogDeltaSyncSummary(
                    productsUpdated = productsUpdated,
                    chunksDownloaded = downloadedChunks,
                    supplierMappingsUpdated = aux.first,
                    supplierRulesUpdated = aux.second,
                    barcodeMappingsUpdated = aux.third,
                    manifestVersion = manifest.publishedVersion,
                    isPendingMigration = false,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.GET, "$CATALOG_SYNC_COLLECTION/$CATALOG_MANIFEST_DOC_ID")
            if (FirestoreQuotaGuard.isQuotaExhaustedError(e)) {
                FirestoreDiagnostics.recordQuotaError()
            }
            val cachedCount = withContext(Dispatchers.IO) { localCache?.getProductCount() ?: 0 }
            _syncStatus.value = _syncStatus.value.copy(
                phase = CatalogSyncPhase.ERROR,
                localProductCount = cachedCount,
                userMessage = "No se pudo actualizar el catálogo.",
            )
            Result.failure(e)
        }
    }

    private suspend fun syncSmallAuxiliaryTables(
        cache: CatalogLocalCache,
        force: Boolean,
    ): Triple<Int, Int, Int> {
        val pageSize = 250L
        val smapCount = syncCollectionPaginated(
            collectionName = "supplierMappings",
            forceFull = force,
            pageSize = pageSize,
            maxPages = 6,
            cache = cache,
            mapper = { snap -> snap.toObjects(SupplierProductMapping::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE) },
            timestampExtractor = { it.updatedAt?.toDate()?.time },
            upsertBatch = { items -> cache.upsertSupplierMappings(items) },
        )
        val rulesCount = syncCollectionPaginated(
            collectionName = "supplierParsingRules",
            forceFull = force,
            pageSize = pageSize,
            maxPages = 4,
            cache = cache,
            mapper = { snap -> snap.toObjects(SupplierParsingRule::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE) },
            timestampExtractor = { it.updatedAt?.toDate()?.time },
            upsertBatch = { items -> cache.upsertSupplierRules(items) },
        )
        val bmapCount = syncCollectionPaginated(
            collectionName = "barcodeMappings",
            forceFull = force,
            pageSize = pageSize,
            maxPages = 4,
            cache = cache,
            mapper = { snap -> snap.toObjects(BarcodeMapping::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE) },
            timestampExtractor = { it.updatedAt?.toDate()?.time },
            upsertBatch = { items -> cache.upsertBarcodeMappings(items) },
        )
        return Triple(smapCount, rulesCount, bmapCount)
    }

    private suspend fun <T> syncCollectionPaginated(
        collectionName: String,
        forceFull: Boolean,
        pageSize: Long,
        maxPages: Int,
        cache: CatalogLocalCache,
        mapper: (com.google.firebase.firestore.QuerySnapshot) -> List<T>,
        timestampExtractor: (T) -> Long?,
        upsertBatch: (List<T>) -> Unit,
    ): Int {
        var totalUpdated = 0
        val lastMs = if (forceFull) 0L else withContext(Dispatchers.IO) { cache.getLastSyncMs(collectionName) }
        var maxCheckpoint = lastMs
        var lastDoc: DocumentSnapshot? = null
        var pagesFetched = 0

        while (pagesFetched < maxPages) {
            var q: Query = db.collection(collectionName)
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
            if (lastMs > 0L) {
                q = q.whereGreaterThan("updatedAt", Timestamp(Date(lastMs)))
            }
            q = q.orderBy("updatedAt", Query.Direction.ASCENDING).limit(pageSize)
            if (lastDoc != null) {
                q = q.startAfter(lastDoc)
            }

            val snap = q.get().await()
            val docs = snap.documents
            FirestoreDiagnostics.recordQueryRead("sync:$collectionName", docs.size)
            pagesFetched++
            if (docs.isEmpty()) {
                if (lastMs == 0L && totalUpdated == 0) {
                    withContext(Dispatchers.IO) { cache.setLastSyncMs(collectionName, System.currentTimeMillis()) }
                }
                break
            }

            lastDoc = docs.last()
            val parsed = mapper(snap)
            if (parsed.isNotEmpty()) {
                val pageMaxTs = parsed.mapNotNull(timestampExtractor).maxOrNull() ?: System.currentTimeMillis()
                maxCheckpoint = maxOf(maxCheckpoint, pageMaxTs)
                withContext(Dispatchers.IO) {
                    upsertBatch(parsed)
                    cache.setLastSyncMs(collectionName, maxCheckpoint)
                }
                totalUpdated += parsed.size
            }

            if (docs.size < pageSize) break
            yield()
        }
        return totalUpdated
    }

    private suspend fun syncCatalogIncrementalSupabase(
        cache: CatalogLocalCache,
        forceFull: Boolean,
    ): Result<CatalogDeltaSyncSummary> {
        return try {
            requireUserId()
            val nowMs = System.currentTimeMillis()
            val localState = withContext(Dispatchers.IO) { cache.getManifestSyncState() }
            val localCount = withContext(Dispatchers.IO) { cache.getProductCount() }

            if (!forceFull &&
                localCount > 0 &&
                localState.manifestVersion > 0L &&
                nowMs - localState.lastCheckMs < MANIFEST_CHECK_THROTTLE_MS
            ) {
                _syncStatus.value = CatalogSyncStatus(
                    phase = CatalogSyncPhase.UP_TO_DATE,
                    localProductCount = localCount,
                    manifestVersion = localState.manifestVersion,
                    lastSyncEpochMs = localState.lastSyncMs,
                    totalChunksCount = 0,
                )
                return Result.success(CatalogDeltaSyncSummary(manifestVersion = localState.manifestVersion))
            }

            _syncStatus.value = _syncStatus.value.copy(
                phase = CatalogSyncPhase.UPDATING,
                localProductCount = localCount,
            )

            val http = supabaseHttp()
            val sinceVersion = if (forceFull || localCount == 0) 0L else localState.manifestVersion
            val pageLimit = 1000
            var afterSyncVersion = 0L
            var afterProductId = ""
            var productsUpdated = 0
            var currentVersion = localState.manifestVersion
            var totalProducts = localCount
            var supplierDataVer = localState.supplierDataVersion
            var barcodeMappingsVer = localState.barcodeMappingsVersion
            var pagesFetched = 0

            var useLegacyOffsetFallback = false
            var legacyOffset = 0

            while (true) {
                val raw = if (!useLegacyOffsetFallback) {
                    try {
                        http.rpc(
                            "fn_get_catalog_delta_keyset",
                            JSONObject().apply {
                                put("p_since_version", sinceVersion)
                                put("p_after_sync_version", afterSyncVersion)
                                put("p_after_product_id", afterProductId)
                                put("p_limit", pageLimit)
                            },
                            suppressMissingSchemaErrorLog = true,
                        )
                    } catch (e: SupabaseException) {
                        if (e.isSchemaMissing) {
                            useLegacyOffsetFallback = true
                            http.rpc(
                                "fn_get_catalog_delta",
                                JSONObject().apply {
                                    put("p_since_version", sinceVersion)
                                    put("p_limit", pageLimit)
                                    put("p_offset", legacyOffset)
                                },
                            )
                        } else {
                            throw e
                        }
                    }
                } else {
                    http.rpc(
                        "fn_get_catalog_delta",
                        JSONObject().apply {
                            put("p_since_version", sinceVersion)
                            put("p_limit", pageLimit)
                            put("p_offset", legacyOffset)
                        },
                    )
                }
                val obj = JSONObject(raw)
                currentVersion = obj.optLong("current_version", currentVersion)
                totalProducts = obj.optInt("total_products", totalProducts)
                supplierDataVer = obj.optLong("supplier_data_version", supplierDataVer)
                barcodeMappingsVer = obj.optLong("barcode_mappings_version", barcodeMappingsVer)
                val arr = obj.optJSONArray("items") ?: JSONArray()
                val batch = List(arr.length()) { idx -> arr.optJSONObject(idx).toMasterProduct() }
                if (batch.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        cache.upsertProducts(batch, chunkId = "supabase_v$currentVersion")
                    }
                    productsUpdated += batch.size
                }
                pagesFetched++
                if (useLegacyOffsetFallback) {
                    legacyOffset += batch.size
                    if (batch.size < pageLimit || pagesFetched > 200) {
                        break
                    }
                } else {
                    val hasMore = obj.optBoolean("has_more", false)
                    val nextSyncVer = obj.optLong("last_sync_version", 0L)
                    val nextProdId = obj.optString("last_product_id", "")
                    if (!hasMore || batch.isEmpty() || (nextSyncVer == afterSyncVersion && nextProdId == afterProductId)) {
                        break
                    }
                    afterSyncVersion = nextSyncVer
                    afterProductId = nextProdId
                    if (pagesFetched > 200) break
                }
                yield()
            }

            val needAux = forceFull ||
                supplierDataVer > localState.supplierDataVersion ||
                barcodeMappingsVer > localState.barcodeMappingsVersion ||
                withContext(Dispatchers.IO) { cache.getLastSyncMs("supplierParsingRules") == 0L }
            val aux = if (needAux) syncSmallAuxiliaryTablesSupabase(cache) else Triple(0, 0, 0)

            val fetchedVersion = currentVersion.coerceAtLeast(if (totalProducts > 0) 1L else 0L)
            val effectiveVersion = if (!forceFull && localCount > 0 && fetchedVersion < localState.manifestVersion) {
                localState.manifestVersion
            } else {
                fetchedVersion
            }
            withContext(Dispatchers.IO) {
                cache.finalizeChunkedManifestSync(
                    manifestVersion = effectiveVersion,
                    manifestHash = "supabase_v$effectiveVersion",
                    totalProducts = if (!forceFull && localCount > 0 && fetchedVersion < localState.manifestVersion) {
                        maxOf(totalProducts, localCount)
                    } else {
                        totalProducts
                    },
                    supplierDataVersion = maxOf(supplierDataVer, if (!forceFull) localState.supplierDataVersion else 0L),
                    barcodeMappingsVersion = maxOf(barcodeMappingsVer, if (!forceFull) localState.barcodeMappingsVersion else 0L),
                    obsoleteChunkIds = emptyList(),
                    activeChunkIds = emptySet(),
                    syncedAtMs = System.currentTimeMillis(),
                )
            }
            val finalCount = withContext(Dispatchers.IO) { cache.getProductCount() }
            _syncStatus.value = CatalogSyncStatus(
                phase = CatalogSyncPhase.UP_TO_DATE,
                localProductCount = finalCount,
                manifestVersion = effectiveVersion,
                lastSyncEpochMs = System.currentTimeMillis(),
                totalChunksCount = 0,
                downloadedChunksThisSync = if (productsUpdated > 0) 1 else 0,
                chunksTotalInSync = if (productsUpdated > 0) 1 else 0,
                isPendingMigration = false,
            )
            Result.success(
                CatalogDeltaSyncSummary(
                    productsUpdated = productsUpdated,
                    chunksDownloaded = if (productsUpdated > 0) 1 else 0,
                    supplierMappingsUpdated = aux.first,
                    supplierRulesUpdated = aux.second,
                    barcodeMappingsUpdated = aux.third,
                    manifestVersion = effectiveVersion,
                    isPendingMigration = false,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val cachedCount = withContext(Dispatchers.IO) { localCache?.getProductCount() ?: 0 }
            val supErr = e as? SupabaseException
            val isOffline = supErr != null && (supErr.httpStatus == 0 || supErr.isServerPaused)
            _syncStatus.value = _syncStatus.value.copy(
                phase = if (isOffline && cachedCount > 0) CatalogSyncPhase.OFFLINE_LOCAL else CatalogSyncPhase.ERROR,
                localProductCount = cachedCount,
                userMessage = if (isOffline && cachedCount > 0) {
                    "Modo sin conexión: usando catálogo local ($cachedCount productos)."
                } else {
                    toUserFacingErrorMessage(e, "No se pudo actualizar el catálogo.")
                },
            )
            Result.failure(e)
        }
    }

    private suspend fun syncSmallAuxiliaryTablesSupabase(cache: CatalogLocalCache): Triple<Int, Int, Int> {
        val http = supabaseHttp()
        val smapArr = http.restGet(
            "supplier_mappings",
            mapOf("organization_id" to "eq.$MATHERRAM_ORG_ID", "limit" to "500"),
        )
        val smap = List(smapArr.length()) { smapArr.optJSONObject(it).toSupplierProductMapping() }
        if (smap.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                cache.upsertSupplierMappings(smap)
                cache.setLastSyncMs("supplierMappings", System.currentTimeMillis())
            }
        }

        val rulesArr = http.restGet(
            "supplier_parsing_rules",
            mapOf("organization_id" to "eq.$MATHERRAM_ORG_ID", "order" to "format_version.desc", "limit" to "150"),
        )
        val rules = List(rulesArr.length()) { rulesArr.optJSONObject(it).toSupplierParsingRule() }
        if (rules.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                cache.upsertSupplierRules(rules)
                cache.setLastSyncMs("supplierParsingRules", System.currentTimeMillis())
            }
        }

        val bmapArr = http.restGet(
            "barcode_mappings",
            mapOf("organization_id" to "eq.$MATHERRAM_ORG_ID", "limit" to "500"),
        )
        val bmap = List(bmapArr.length()) { bmapArr.optJSONObject(it).toBarcodeMapping() }
        if (bmap.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                cache.upsertBarcodeMappings(bmap)
                cache.setLastSyncMs("barcodeMappings", System.currentTimeMillis())
            }
        }
        return Triple(smap.size, rules.size, bmap.size)
    }

    /**
     * Consulta de estado de migración para la pantalla de Administrador.
     */
    suspend fun inspectMigrationReadiness(): Result<MigrationInspectionResult> {
        if (useSupabase) {
            return try {
                requireUserId()
                val arr = supabaseHttp().restGet(
                    "catalog_versions",
                    mapOf("id" to "eq.matherram_main"),
                )
                val row = arr.optJSONObject(0)
                val ver = row?.optLong("current_version", 0L) ?: 0L
                val totalProd = row?.optInt("total_products", 0) ?: 0
                val localCount = withContext(Dispatchers.IO) { localCache?.getProductCount() ?: 0 }
                Result.success(
                    MigrationInspectionResult(
                        manifestExists = true,
                        publishedVersion = ver,
                        remoteManifestProducts = totalProd,
                        remoteManifestChunks = 0,
                        localCachedProducts = localCount,
                        migrationStatus = "COMPLETED",
                        lastProcessedProductId = null,
                        processedProducts = totalProd,
                        estimatedReads = 1L,
                        estimatedWrites = 0L,
                        exceedsSafeDailyBudget = false,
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
            val manifestSnap = db.collection(CATALOG_SYNC_COLLECTION)
                .document(CATALOG_MANIFEST_DOC_ID)
                .get()
                .await()
            FirestoreDiagnostics.recordSingleGet("inspect_manifest", manifestSnap.exists())

            val migSnap = db.collection(CATALOG_SYNC_COLLECTION)
                .document(CATALOG_MIGRATION_DOC_ID)
                .get()
                .await()
            FirestoreDiagnostics.recordSingleGet("inspect_migration_state", migSnap.exists())

            val manifest = manifestSnap.toObject(CatalogManifestDoc::class.java)
            val mig = migSnap.toObject(CatalogMigrationStateDoc::class.java)
            val localCount = withContext(Dispatchers.IO) { localCache?.getProductCount() ?: 0 }

            val estProducts = when {
                (manifest?.totalProducts ?: 0) > 0 -> manifest!!.totalProducts
                (mig?.totalEstimatedProducts ?: 0) > 0 -> mig!!.totalEstimatedProducts
                localCount > 0 -> localCount
                else -> 16_500
            }
            val alreadyRead = mig?.processedProducts ?: 0
            val estReads = if (manifestSnap.exists() && (manifest?.totalChunks ?: 0) > 0) {
                (manifest?.totalChunks ?: 0).toLong() + 2L
            } else {
                (estProducts - alreadyRead).coerceAtLeast(100).toLong()
            }
            val estChunks = ((estProducts + CatalogChunkEngine.MAX_ITEMS_PER_CHUNK - 1) / CatalogChunkEngine.MAX_ITEMS_PER_CHUNK).coerceAtLeast(1)
            val estWrites = estChunks.toLong() + 4L
            val exceeds = estReads > FIRESTORE_SAFE_DAILY_READ_BUDGET || estWrites > FIRESTORE_SAFE_DAILY_WRITE_BUDGET

            Result.success(
                MigrationInspectionResult(
                    manifestExists = manifestSnap.exists() && (manifest?.chunks?.isNotEmpty() == true),
                    publishedVersion = manifest?.publishedVersion ?: 0L,
                    remoteManifestProducts = manifest?.totalProducts ?: 0,
                    remoteManifestChunks = manifest?.totalChunks ?: 0,
                    localCachedProducts = localCount,
                    migrationStatus = mig?.status ?: if (manifestSnap.exists()) "COMPLETED" else "PENDING",
                    lastProcessedProductId = mig?.lastProcessedProductId,
                    processedProducts = alreadyRead,
                    estimatedReads = estReads,
                    estimatedWrites = estWrites,
                    exceedsSafeDailyBudget = exceeds,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.GET, "$CATALOG_SYNC_COLLECTION/$CATALOG_MIGRATION_DOC_ID")
            Result.failure(e)
        }
    }

    /**
     * Herramienta única para Administrador: convierte los 16,000+ documentos ya existentes en `products`
     * a bloques compactos `catalogChunks` + manifiesto `catalogSync/manifest` sin borrar ni modificar `products`.
     * Soporta checkpoint/reanudación ante cortes de red o límites preventivos de cuota.
     */
    suspend fun migrateLegacyCatalogToChunks(
        actor: UserAccount,
        onProgress: (MigrationProgress) -> Unit = {},
    ): Result<CatalogDeltaSyncSummary> = syncMutex.withLock {
        val cache = localCache ?: return@withLock Result.failure(IllegalStateException("Caché local no disponible."))
        return@withLock try {
            val uid = requireUserId()
            require(actor.isOperational && actor.roleEnum == UserRole.ADMIN) {
                "Solo un Administrador activo puede ejecutar la migración a bloques."
            }
            if (FirestoreQuotaGuard.isQuotaCooldownActive()) {
                throw QuotaCooldownException()
            }

            val migRef = db.collection(CATALOG_SYNC_COLLECTION).document(CATALOG_MIGRATION_DOC_ID)
            val manifestRef = db.collection(CATALOG_SYNC_COLLECTION).document(CATALOG_MANIFEST_DOC_ID)

            val migSnap = migRef.get().await()
            FirestoreDiagnostics.recordSingleGet("migration_state_read", migSnap.exists())
            val prevState = migSnap.toObject(CatalogMigrationStateDoc::class.java)

            val manifestSnap = manifestRef.get().await()
            FirestoreDiagnostics.recordSingleGet("manifest_pre_migration", manifestSnap.exists())
            val prevManifest = manifestSnap.toObject(CatalogManifestDoc::class.java)

            var lastProductId = if (prevState?.status == "IN_PROGRESS" || prevState?.status == "PAUSED_QUOTA") {
                prevState.lastProcessedProductId
            } else {
                null
            }
            var processedSoFar = if (lastProductId != null) (prevState?.processedProducts ?: 0) else 0
            val targetVersion = ((prevManifest?.publishedVersion ?: 0L) + 1L).coerceAtLeast(1L)

            // Fase 1: leer colección `products` paginada por __name__ en lotes de 250 hacia SQLite
            val pageSize = 250L
            while (true) {
                val projected = FirestoreDiagnostics.currentSnapshot().readsRequested + pageSize
                if (projected > FIRESTORE_SAFE_DAILY_READ_BUDGET) {
                    val paused = mapOf(
                        "organizationId" to MATHERRAM_ORG_ID,
                        "status" to "PAUSED_QUOTA",
                        "lastProcessedProductId" to lastProductId,
                        "processedProducts" to processedSoFar,
                        "totalEstimatedProducts" to maxOf(processedSoFar, cache.getProductCount()),
                        "targetVersion" to targetVersion,
                        "chunksWritten" to 0,
                        "updatedByUid" to uid,
                        "updatedByName" to actor.displayName.take(120),
                        "lastError" to "Pausado preventivamente cerca del límite seguro diario (35,000 lecturas).",
                        "updatedAtMs" to System.currentTimeMillis(),
                    ).filterValues { it != null }
                    migRef.set(paused).await()
                    FirestoreDiagnostics.recordWrite("migration_pause_checkpoint", 1)
                    onProgress(
                        MigrationProgress(
                            phaseLabel = "Pausado por presupuesto preventivo diario. Reanuda mañana.",
                            processedProducts = processedSoFar,
                            estimatedTotalProducts = maxOf(processedSoFar, 16_000),
                            chunksWritten = 0,
                            totalChunks = 0,
                            pausedForQuota = true,
                        ),
                    )
                    return@withLock Result.failure(
                        QuotaCooldownException("Migración pausada preventivamente en $processedSoFar productos; progreso guardado para reanudar."),
                    )
                }

                var q: Query = db.collection("products")
                    .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                    .orderBy(com.google.firebase.firestore.FieldPath.documentId())
                    .limit(pageSize)
                if (!lastProductId.isNullOrBlank()) {
                    q = q.startAfter(lastProductId)
                }
                val snap = q.get().await()
                val docs = snap.documents
                FirestoreDiagnostics.recordQueryRead("migration_products_page", docs.size)

                if (docs.isEmpty()) break
                val parsed = snap.toObjects(MasterProduct::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                withContext(Dispatchers.IO) {
                    cache.upsertProducts(parsed, chunkId = "migration_stage")
                }
                lastProductId = docs.last().id
                processedSoFar += parsed.size

                if (processedSoFar % 1000 == 0 || docs.size < pageSize) {
                    migRef.set(
                        mapOf(
                            "organizationId" to MATHERRAM_ORG_ID,
                            "status" to "IN_PROGRESS",
                            "lastProcessedProductId" to lastProductId,
                            "processedProducts" to processedSoFar,
                            "totalEstimatedProducts" to maxOf(processedSoFar, cache.getProductCount()),
                            "targetVersion" to targetVersion,
                            "chunksWritten" to 0,
                            "updatedByUid" to uid,
                            "updatedByName" to actor.displayName.take(120),
                            "updatedAtMs" to System.currentTimeMillis(),
                        ),
                    ).await()
                    FirestoreDiagnostics.recordWrite("migration_checkpoint", 1)
                }

                onProgress(
                    MigrationProgress(
                        phaseLabel = "Leyendo productos existentes ($processedSoFar)...",
                        processedProducts = processedSoFar,
                        estimatedTotalProducts = maxOf(processedSoFar, 16_000),
                        chunksWritten = 0,
                        totalChunks = 0,
                    ),
                )

                if (docs.size < pageSize) break
                yield()
            }

            // Fase 2: construir chunks compactos < 500 KB desde SQLite y escribir en batches seguros (<= 8 chunks/batch)
            val allProducts = withContext(Dispatchers.IO) { cache.getAllProductsForCatalogRebuild() }
            val chunkPayloads = withContext(Dispatchers.Default) {
                CatalogChunkEngine.buildChunksForCatalog(
                    products = allProducts,
                    targetVersion = targetVersion,
                )
            }
            var chunksWritten = 0
            chunkPayloads.chunked(CHUNKS_PER_WRITE_BATCH).forEach { batchList ->
                val batch = db.batch()
                batchList.forEach { chunk ->
                    val ref = db.collection(CATALOG_CHUNKS_COLLECTION).document(chunk.chunkId)
                    batch.set(
                        ref,
                        mapOf(
                            "organizationId" to MATHERRAM_ORG_ID,
                            "chunkId" to chunk.chunkId,
                            "bucketKey" to chunk.bucketKey,
                            "version" to chunk.version,
                            "schemaVersion" to chunk.schemaVersion,
                            "contentHash" to chunk.contentHash,
                            "itemCount" to chunk.itemCount,
                            "byteSize" to chunk.byteSize,
                            "payloadJson" to chunk.payloadJson,
                            "createdAt" to FieldValue.serverTimestamp(),
                        ),
                    )
                }
                batch.commit().await()
                FirestoreDiagnostics.recordBatchCommit("migration_write_chunks", writeOps = batchList.size)
                chunksWritten += batchList.size
                onProgress(
                    MigrationProgress(
                        phaseLabel = "Publicando bloques ($chunksWritten/${chunkPayloads.size})...",
                        processedProducts = allProducts.size,
                        estimatedTotalProducts = allProducts.size,
                        chunksWritten = chunksWritten,
                        totalChunks = chunkPayloads.size,
                    ),
                )
                yield()
            }

            // Fase 3: publicar manifiesto en transacción atómica y actualizar metadatos SQLite locales
            val entries = chunkPayloads.map {
                CatalogManifestChunkEntryDoc(
                    chunkId = it.chunkId,
                    bucketKey = it.bucketKey,
                    version = it.version,
                    contentHash = it.contentHash,
                    itemCount = it.itemCount,
                    byteSize = it.byteSize,
                )
            }
            val domainEntries = chunkPayloads.map {
                CatalogChunkEngine.ManifestChunkEntry(
                    chunkId = it.chunkId,
                    bucketKey = it.bucketKey,
                    version = it.version,
                    contentHash = it.contentHash,
                    itemCount = it.itemCount,
                    byteSize = it.byteSize,
                )
            }
            val manifestHash = CatalogChunkEngine.computeManifestHash(domainEntries)
            val expectedPrevVersion = prevManifest?.publishedVersion ?: 0L

            publishManifestTransaction(
                actor = actor,
                expectedPreviousVersion = expectedPrevVersion,
                nextVersion = targetVersion,
                totalProducts = allProducts.size,
                activeProducts = allProducts.count { it.active },
                manifestHash = manifestHash,
                entries = entries,
                bumpSupplierDataVersion = true,
                bumpBarcodeVersion = true,
            )

            // Asignar chunkId real en SQLite local sin re-descargar chunks
            withContext(Dispatchers.IO) {
                chunkPayloads.forEach { cp ->
                    val decoded = CatalogChunkEngine.decodeChunkProducts(cp.payloadJson, cp.contentHash, cp.itemCount)
                    cache.upsertVerifiedChunk(
                        CatalogChunkEngine.ManifestChunkEntry(
                            chunkId = cp.chunkId,
                            bucketKey = cp.bucketKey,
                            version = cp.version,
                            contentHash = cp.contentHash,
                            itemCount = cp.itemCount,
                            byteSize = cp.byteSize,
                        ),
                        decoded,
                    )
                }
                cache.finalizeChunkedManifestSync(
                    manifestVersion = targetVersion,
                    manifestHash = manifestHash,
                    totalProducts = allProducts.size,
                    supplierDataVersion = (prevManifest?.supplierDataVersion ?: 0L) + 1L,
                    barcodeMappingsVersion = (prevManifest?.barcodeMappingsVersion ?: 0L) + 1L,
                    obsoleteChunkIds = prevManifest?.chunks?.map { it.chunkId }.orEmpty(),
                    activeChunkIds = chunkPayloads.mapTo(HashSet()) { it.chunkId },
                )
            }

            migRef.set(
                mapOf(
                    "organizationId" to MATHERRAM_ORG_ID,
                    "status" to "COMPLETED",
                    "lastProcessedProductId" to lastProductId,
                    "processedProducts" to allProducts.size,
                    "totalEstimatedProducts" to allProducts.size,
                    "targetVersion" to targetVersion,
                    "chunksWritten" to chunkPayloads.size,
                    "updatedByUid" to uid,
                    "updatedByName" to actor.displayName.take(120),
                    "updatedAtMs" to System.currentTimeMillis(),
                ),
            ).await()
            FirestoreDiagnostics.recordWrite("migration_complete", 1)

            _syncStatus.value = CatalogSyncStatus(
                phase = CatalogSyncPhase.UP_TO_DATE,
                localProductCount = allProducts.size,
                manifestVersion = targetVersion,
                lastSyncEpochMs = System.currentTimeMillis(),
                totalChunksCount = chunkPayloads.size,
                isPendingMigration = false,
            )

            Result.success(
                CatalogDeltaSyncSummary(
                    productsUpdated = allProducts.size,
                    chunksDownloaded = chunkPayloads.size,
                    manifestVersion = targetVersion,
                    isPendingMigration = false,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, "$CATALOG_SYNC_COLLECTION/$CATALOG_MANIFEST_DOC_ID")
            Result.failure(e)
        }
    }

    suspend fun getCachedProductCount(): Int =
        withContext(Dispatchers.IO) { localCache?.getProductCount() ?: 0 }

    suspend fun getAllCachedProductIds(): Set<String> =
        withContext(Dispatchers.IO) { localCache?.getStoredProductHashes()?.keys.orEmpty() }

    suspend fun getCachedProductsByIds(ids: List<String>): Map<String, MasterProduct> =
        withContext(Dispatchers.IO) { localCache?.getProductsByIds(ids).orEmpty() }

    fun getCachedProducts(limit: Int = 500): List<MasterProduct> =
        localCache?.getAllProducts(limit = limit).orEmpty()

    fun findCachedSupplierMapping(
        supplierRfc: String?,
        supplierName: String,
        candidateCodes: List<String>,
    ): SupplierProductMapping? =
        localCache?.findSupplierMapping(supplierRfc, supplierName, candidateCodes)

    fun getCachedSupplierRules(): List<SupplierParsingRule> =
        localCache?.getAllSupplierRules().orEmpty()

    fun findCachedBarcodeMapping(rawBarcode: String): BarcodeMapping? =
        localCache?.lookupBarcodeMapping(rawBarcode)

    /**
     * Lecturas bajo demanda acotadas (en lugar de listeners permanentes en Firestore).
     */
    suspend fun fetchRecentImportBatches(limit: Long = 30L): Result<List<InventoryImportBatch>> {
        if (useSupabase) {
            return try {
                requireUserId()
                val arr = supabaseHttp().restGet(
                    "inventory_import_batches",
                    mapOf(
                        "organization_id" to "eq.$MATHERRAM_ORG_ID",
                        "order" to "created_at.desc",
                        "limit" to limit.toString(),
                    ),
                )
                Result.success(List(arr.length()) { arr.optJSONObject(it).toInventoryImportBatch() })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
        return try {
            requireUserId()
            val snap = db.collection("inventoryImports")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .limit(limit)
                .get()
                .await()
            FirestoreDiagnostics.recordQueryRead("fetch_import_batches", snap.documents.size)
            val list = snap.toObjects(InventoryImportBatch::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            Result.success(list)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, "inventoryImports")
            Result.failure(e)
        }
    }

    suspend fun fetchSupplierMappingsCachedOrRemote(forceRefresh: Boolean = false): List<SupplierProductMapping> {
        val local = withContext(Dispatchers.IO) { localCache?.getAllSupplierMappings().orEmpty() }
        if (!forceRefresh && local.isNotEmpty()) return local
        if (useSupabase) {
            return runCatching {
                requireUserId()
                val arr = supabaseHttp().restGet(
                    "supplier_mappings",
                    mapOf("organization_id" to "eq.$MATHERRAM_ORG_ID", "limit" to "500"),
                )
                val list = List(arr.length()) { arr.optJSONObject(it).toSupplierProductMapping() }
                withContext(Dispatchers.IO) { localCache?.upsertSupplierMappings(list) }
                list
            }.getOrDefault(local)
        }
        return runCatching {
            requireUserId()
            val snap = db.collection("supplierMappings")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .limit(300)
                .get()
                .await()
            FirestoreDiagnostics.recordQueryRead("fetch_supplier_mappings", snap.documents.size)
            val list = snap.toObjects(SupplierProductMapping::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            withContext(Dispatchers.IO) { localCache?.upsertSupplierMappings(list) }
            list
        }.getOrDefault(local)
    }

    suspend fun fetchSupplierParsingRulesCachedOrRemote(forceRefresh: Boolean = false): List<SupplierParsingRule> {
        val local = withContext(Dispatchers.IO) { localCache?.getAllSupplierRules().orEmpty() }
        if (!forceRefresh && local.isNotEmpty()) return local
        if (useSupabase) {
            return runCatching {
                requireUserId()
                val arr = supabaseHttp().restGet(
                    "supplier_parsing_rules",
                    mapOf(
                        "organization_id" to "eq.$MATHERRAM_ORG_ID",
                        "order" to "format_version.desc",
                        "limit" to "150",
                    ),
                )
                val list = List(arr.length()) { arr.optJSONObject(it).toSupplierParsingRule() }
                withContext(Dispatchers.IO) { localCache?.upsertSupplierRules(list) }
                list
            }.getOrDefault(local)
        }
        return runCatching {
            requireUserId()
            val snap = db.collection("supplierParsingRules")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .limit(100)
                .get()
                .await()
            FirestoreDiagnostics.recordQueryRead("fetch_supplier_rules", snap.documents.size)
            val list = snap.toObjects(SupplierParsingRule::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            withContext(Dispatchers.IO) { localCache?.upsertSupplierRules(list) }
            list
        }.getOrDefault(local)
    }

    fun observeProductModifications(internalProductId: String): Flow<List<ProductModificationLog>> = flow {
        val uid = requireUserId()
        if (useSupabase) {
            modificationsRefreshTrigger.collectLatest {
                val list = runCatching {
                    val arr = supabaseHttp().restGet(
                        "product_modification_logs",
                        mapOf(
                            "internal_product_id" to "eq.$internalProductId",
                            "order" to "created_at.desc",
                            "limit" to "30",
                        ),
                    )
                    List(arr.length()) { arr.optJSONObject(it).toProductModificationLog() }
                }.getOrDefault(emptyList())
                emit(list)
            }
            return@flow
        }
        val token = FirestoreDiagnostics.registerListener("product_modifications")
        try {
            emitAll(
                db.collection("products").document(internalProductId).collection("modifications")
                    .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                    .limit(30)
                    .snapshots()
                    .map { snap ->
                        FirestoreDiagnostics.recordListenerEmission("product_modifications", snap.documents.size)
                        snap.toObjects(ProductModificationLog::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                            .sortedByDescending { it.createdAt ?: Timestamp(0, 0) }
                    }
                    .catch { error ->
                        val fsErr = unwrapFirestoreError(error)
                        if (fsErr == null && error is CancellationException) throw error
                        if (auth.currentUser?.uid == uid) {
                            handleFirestoreError(fsErr ?: error, OperationType.LIST, "products/$internalProductId/modifications")
                        }
                        emit(emptyList())
                    },
            )
        } finally {
            FirestoreDiagnostics.unregisterListener(token)
        }
    }

    /**
     * Búsqueda 100% local en SQLite FTS4 + índice de códigos (`0` lecturas en Firestore).
     * Prohibido consultar `products` en Firestore ante resultados vacíos o búsquedas sin coincidencias.
     */
    suspend fun searchProductsIndexed(
        query: String,
        limit: Int = 100,
        offset: Int = 0,
        customSynonyms: Map<String, String> = emptyMap(),
    ): Result<List<MasterProduct>> {
        return try {
            requireUserId()
            val cache = localCache ?: return Result.success(emptyList())
            val localHits = withContext(Dispatchers.IO) {
                cache.searchProductsLocal(
                    query = query.trim(),
                    limit = limit,
                    offset = offset,
                    customSynonyms = customSynonyms,
                )
            }
            FirestoreDiagnostics.recordLocalSqliteSearch()
            Result.success(localHits)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Búsqueda por lote de códigos normalizados en índice SQLite (`product_code_index`).
     * `allowRemoteFallback` queda en `false` por defecto para proteger la cuota gratuita.
     */
    suspend fun lookupProductsByCodes(
        rawCodes: List<String>,
        allowRemoteFallback: Boolean = false,
    ): Result<Map<String, List<MasterProduct>>> {
        return try {
            requireUserId()
            val resultMap = linkedMapOf<String, MutableList<MasterProduct>>()
            val cache = localCache
            if (cache != null) {
                val localMap = withContext(Dispatchers.IO) { cache.lookupByNormalizedCodes(rawCodes) }
                localMap.forEach { (k, v) -> resultMap.getOrPut(k) { mutableListOf() }.addAll(v) }
                FirestoreDiagnostics.recordLocalSqliteSearch()
            }

            if (allowRemoteFallback && rawCodes.size <= 30 && !FirestoreQuotaGuard.isQuotaCooldownActive()) {
                val allVariants = rawCodes.flatMap { CodeInterpreter.buildSearchVariants(it) }.distinct()
                val remaining = allVariants.filter { it !in resultMap.keys }
                remaining.chunked(10).take(2).forEach { chunk ->
                    val snap = db.collection("products")
                        .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                        .whereArrayContainsAny("normalizedAllCodes", chunk)
                        .limit(20)
                        .get()
                        .await()
                    FirestoreDiagnostics.recordQueryRead("lookup_codes_fallback", snap.documents.size)
                    val prods = snap.toObjects(MasterProduct::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                    if (prods.isNotEmpty()) {
                        withContext(Dispatchers.IO) { localCache?.upsertProducts(prods) }
                        prods.forEach { prod ->
                            prod.normalizedAllCodes.forEach { code ->
                                if (code in chunk) {
                                    resultMap.getOrPut(code) { mutableListOf() }.add(prod)
                                }
                            }
                        }
                    }
                }
            }
            Result.success(resultMap.mapValues { it.value.distinctBy { p -> p.internalProductId } })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun createOrUpdateMasterProduct(
        actor: UserAccount,
        existingProduct: MasterProduct? = null,
        productName: String,
        code1: String,
        code2: String,
        additionalEquivalences: List<String> = existingProduct?.additionalEquivalences.orEmpty(),
        unitOfMeasure: String = "PZA",
        presentation: String? = null,
        supplierName: String? = null,
        knownBarcodes: Set<String> = emptySet(),
    ): Result<MasterProduct> {
        return try {
            val uid = requireUserId()
            require(actor.isOperational && actor.roleEnum.canManageCatalog()) {
                "Solo supervisores o administradores pueden modificar el catálogo maestro."
            }
            val cleanName = productName.trim().take(300)
            val cleanC1 = code1.trim().take(80)
            val cleanC2 = code2.trim().take(80)
            require(cleanName.isNotEmpty()) { "El nombre del producto es obligatorio." }
            require(cleanC1.isNotEmpty() || cleanC2.isNotEmpty()) { "Ingresa al menos un código del producto." }

            val interp = CodeInterpreter.interpretRowCodes(cleanC1, cleanC2, knownBarcodes)
            require(!interp.hasCorruptedCode) {
                interp.corruptionNote ?: "Código dañado por notación científica; corrígelo antes de guardar."
            }

            val cleanEquiv = additionalEquivalences.map { it.trim() }.filter { it.isNotBlank() }.distinct()
            val norm1 = CodeInterpreter.normalizeForSearch(cleanC1)
            val norm2 = CodeInterpreter.normalizeForSearch(cleanC2)
            val allNormCodes = listOf(cleanC1, cleanC2)
                .plus(cleanEquiv)
                .flatMap { CodeInterpreter.buildSearchVariants(it) }
                .distinct()
            val searchTokens = CodeInterpreter.buildSearchTokens(cleanName, cleanC1, cleanC2, cleanEquiv)

            val productId = existingProduct?.internalProductId
                ?: "prod_${UUID.randomUUID().toString().replace("-", "").take(14)}"
            val nextModCount = (existingProduct?.modificationCount ?: 0L) + if (existingProduct != null) 1L else 0L
            val saved = MasterProduct(
                id = productId,
                internalProductId = productId,
                productName = cleanName,
                originalCode1 = cleanC1,
                originalCode2 = cleanC2,
                normalizedCode1 = norm1,
                normalizedCode2 = norm2,
                identifiedProviderCode = interp.identifiedProviderCode,
                identifiedBarcode = interp.identifiedBarcode,
                identifiedBarcodeFormat = interp.identifiedBarcodeFormat,
                codeClassificationNote = interp.classificationNote,
                additionalEquivalences = cleanEquiv,
                normalizedAllCodes = allNormCodes,
                searchTokens = searchTokens,
                unitOfMeasure = unitOfMeasure.trim().ifBlank { "PZA" }.take(32),
                presentation = presentation?.trim()?.take(80)?.ifBlank { null },
                supplierName = supplierName?.trim()?.take(160)?.ifBlank { null },
                active = existingProduct?.active ?: true,
                modificationCount = nextModCount,
                organizationId = MATHERRAM_ORG_ID,
                updatedAt = Timestamp.now(),
            )

            if (useSupabase) {
                val http = supabaseHttp()
                val actionName = if (existingProduct == null) "CREATED" else "UPDATED"
                val summaryText = if (existingProduct == null) {
                    "Producto creado: $cleanName ($cleanC1 / $cleanC2)"
                } else {
                    "Actualizado a $cleanName ($cleanC1 / $cleanC2)"
                }
                val resRaw = http.rpc(
                    "fn_admin_upsert_single_product",
                    JSONObject().apply {
                        put("p_product", saved.toSupabaseJson())
                        put("p_action", actionName)
                        put("p_summary", summaryText)
                    },
                )
                val persisted = JSONObject(resRaw).optJSONObject("product")?.toMasterProduct() ?: saved
                withContext(Dispatchers.IO) {
                    localCache?.upsertProducts(listOf(persisted))
                }
                modificationsRefreshTrigger.value += 1L
                return Result.success(persisted)
            }

            val prodRef = db.collection("products").document(productId)

            val payload = mutableMapOf<String, Any?>(
                "internalProductId" to productId,
                "productName" to cleanName,
                "originalCode1" to cleanC1,
                "originalCode2" to cleanC2,
                "normalizedCode1" to norm1,
                "normalizedCode2" to norm2,
                "identifiedProviderCode" to interp.identifiedProviderCode,
                "identifiedBarcode" to interp.identifiedBarcode,
                "identifiedBarcodeFormat" to interp.identifiedBarcodeFormat,
                "codeClassificationNote" to interp.classificationNote,
                "additionalEquivalences" to cleanEquiv,
                "normalizedAllCodes" to allNormCodes,
                "searchTokens" to searchTokens,
                "unitOfMeasure" to unitOfMeasure.trim().ifBlank { "PZA" }.take(32),
                "presentation" to presentation?.trim()?.take(80)?.ifBlank { null },
                "supplierName" to supplierName?.trim()?.take(160)?.ifBlank { null },
                "active" to (existingProduct?.active ?: true),
                "hasCorruptedCode" to false,
                "corruptionNote" to null,
                "importBatchId" to existingProduct?.importBatchId,
                "modificationCount" to ((existingProduct?.modificationCount ?: 0L) + if (existingProduct != null) 1L else 0L),
                "organizationId" to MATHERRAM_ORG_ID,
                "createdAt" to (existingProduct?.createdAt ?: FieldValue.serverTimestamp()),
                "updatedAt" to FieldValue.serverTimestamp(),
            ).filterValues { it != null }

            val batch = db.batch()
            batch.set(prodRef, payload)
            var writeCount = 1

            val modRef = prodRef.collection("modifications").document(
                "mod_${UUID.randomUUID().toString().replace("-", "").take(12)}",
            )
            batch.set(
                modRef,
                mapOf(
                    "internalProductId" to productId,
                    "action" to if (existingProduct == null) "CREATED" else "UPDATED",
                    "summary" to if (existingProduct == null) {
                        "Producto creado: $cleanName ($cleanC1 / $cleanC2)"
                    } else {
                        "Actualizado a $cleanName ($cleanC1 / $cleanC2)"
                    },
                    "actorUid" to uid,
                    "actorName" to actor.displayName.take(120),
                    "organizationId" to MATHERRAM_ORG_ID,
                    "createdAt" to FieldValue.serverTimestamp(),
                ),
            )
            writeCount++

            listOfNotNull(
                interp.code1.takeIf { it.normalizedValue.isNotEmpty() },
                interp.code2.takeIf { it.normalizedValue.isNotEmpty() && it.normalizedValue != interp.code1.normalizedValue },
            ).forEach { entry ->
                val codeDocId = safeCodeDocId("${productId}_${entry.normalizedValue}")
                batch.set(
                    db.collection("productCodes").document(codeDocId),
                    mapOf(
                        "normalizedCode" to entry.normalizedValue,
                        "rawCode" to entry.rawValue,
                        "internalProductId" to productId,
                        "codeKind" to entry.kind.name,
                        "barcodeFormat" to entry.barcodeFormat,
                        "active" to (existingProduct?.active ?: true),
                        "organizationId" to MATHERRAM_ORG_ID,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ).filterValues { it != null },
                )
                writeCount++
            }
            batch.commit().await()
            FirestoreDiagnostics.recordBatchCommit("upsert_master_product", writeOps = writeCount)

            publishIncrementalManifestChanges(
                actor = actor,
                changedProducts = listOf(saved),
            )
            Result.success(saved)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, "products")
            Result.failure(e)
        }
    }

    suspend fun setProductActiveStatus(
        actor: UserAccount,
        product: MasterProduct,
        active: Boolean,
        reason: String = "",
    ): Result<Unit> {
        return try {
            val uid = requireUserId()
            require(actor.isOperational && actor.roleEnum.canManageCatalog()) {
                "Solo supervisores o administradores pueden desactivar o reactivar productos."
            }
            if (useSupabase) {
                val updated = product.copy(
                    active = active,
                    modificationCount = product.modificationCount + 1L,
                    updatedAt = Timestamp.now(),
                )
                val http = supabaseHttp()
                val actionName = if (active) "REACTIVATED" else "DEACTIVATED"
                val summaryText = reason.trim().ifBlank {
                    if (active) "Producto reactivado" else "Producto desactivado sin borrar historial"
                }
                val resRaw = http.rpc(
                    "fn_admin_upsert_single_product",
                    JSONObject().apply {
                        put("p_product", updated.toSupabaseJson())
                        put("p_action", actionName)
                        put("p_summary", summaryText)
                    },
                )
                val persisted = JSONObject(resRaw).optJSONObject("product")?.toMasterProduct() ?: updated
                withContext(Dispatchers.IO) {
                    localCache?.upsertProducts(listOf(persisted))
                }
                modificationsRefreshTrigger.value += 1L
                return Result.success(Unit)
            }
            val prodRef = db.collection("products").document(product.internalProductId)
            val batch = db.batch()
            batch.update(
                prodRef,
                mapOf(
                    "active" to active,
                    "modificationCount" to (product.modificationCount + 1L),
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            )
            batch.set(
                prodRef.collection("modifications").document("mod_${UUID.randomUUID().toString().replace("-", "").take(12)}"),
                mapOf(
                    "internalProductId" to product.internalProductId,
                    "action" to if (active) "REACTIVATED" else "DEACTIVATED",
                    "summary" to (reason.trim().ifBlank { if (active) "Producto reactivado" else "Producto desactivado sin borrar historial" }),
                    "actorUid" to uid,
                    "actorName" to actor.displayName.take(120),
                    "organizationId" to MATHERRAM_ORG_ID,
                    "createdAt" to FieldValue.serverTimestamp(),
                ),
            )
            batch.commit().await()
            FirestoreDiagnostics.recordBatchCommit("toggle_product_active", writeOps = 2)

            val updated = product.copy(
                active = active,
                modificationCount = product.modificationCount + 1L,
                updatedAt = Timestamp.now(),
            )
            publishIncrementalManifestChanges(
                actor = actor,
                changedProducts = listOf(updated),
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, "products/${product.internalProductId}")
            Result.failure(e)
        }
    }

    suspend fun saveSupplierMapping(
        actor: UserAccount,
        supplierRfc: String?,
        supplierName: String,
        providerCode: String,
        product: MasterProduct,
    ): Result<Unit> {
        return try {
            val uid = requireUserId()
            val cleanCode = providerCode.trim()
            val normCode = CodeInterpreter.normalizeForSearch(cleanCode)
            if (cleanCode.isBlank() || normCode.isBlank()) return Result.success(Unit)

            val cleanRfc = supplierRfc?.trim()?.uppercase(Locale.ROOT)?.ifBlank { null }
            val cleanSupplierName = supplierName.trim().take(160)
            val supplierKey = cleanRfc
                ?: cleanSupplierName.uppercase(Locale.ROOT).replace(Regex("[^A-Z0-9]+"), "_").take(40)
            val docId = safeCodeDocId("smap_${supplierKey}_$normCode")

            if (useSupabase) {
                val obj = JSONObject().apply {
                    put("id", docId)
                    put("supplier_key", supplierKey)
                    put("supplier_rfc", cleanRfc ?: JSONObject.NULL)
                    put("supplier_name", cleanSupplierName)
                    put("provider_code", cleanCode)
                    put("normalized_provider_code", normCode)
                    put("internal_product_id", product.internalProductId)
                    put("master_product_name", product.productName.take(240))
                    put("confirmed_by_uid", uid)
                    put("confirmed_by_name", actor.displayName.take(120))
                    put("active", true)
                    put("organization_id", MATHERRAM_ORG_ID)
                }
                supabaseHttp().rpc(
                    "fn_save_supplier_mapping",
                    JSONObject().put("p_mapping", obj),
                )
            } else {
                db.collection("supplierMappings").document(docId).set(
                    mapOf(
                        "supplierKey" to supplierKey,
                        "supplierRfc" to cleanRfc,
                        "supplierName" to cleanSupplierName,
                        "providerCode" to cleanCode,
                        "normalizedProviderCode" to normCode,
                        "internalProductId" to product.internalProductId,
                        "masterProductName" to product.productName.take(240),
                        "confirmedByUid" to uid,
                        "confirmedByName" to actor.displayName.take(120),
                        "active" to true,
                        "organizationId" to MATHERRAM_ORG_ID,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ).filterValues { it != null },
                ).await()
                FirestoreDiagnostics.recordWrite("save_supplier_mapping", 1)
            }

            withContext(Dispatchers.IO) {
                localCache?.upsertSupplierMappings(
                    listOf(
                        SupplierProductMapping(
                            id = docId,
                            supplierKey = supplierKey,
                            supplierRfc = cleanRfc,
                            supplierName = cleanSupplierName,
                            providerCode = cleanCode,
                            normalizedProviderCode = normCode,
                            internalProductId = product.internalProductId,
                            masterProductName = product.productName.take(240),
                            confirmedByUid = uid,
                            confirmedByName = actor.displayName.take(120),
                            active = true,
                            organizationId = MATHERRAM_ORG_ID,
                            updatedAt = Timestamp.now(),
                        ),
                    ),
                )
            }
            bumpAuxiliaryVersionOnManifest(bumpSupplierData = true)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, "supplierMappings")
            Result.failure(e)
        }
    }

    suspend fun saveSupplierParsingRule(
        actor: UserAccount,
        supplierRfc: String,
        supplierName: String,
        codePlacement: String,
        separator: String?,
        codeRegex: String?,
        templateId: String = "v1",
        formatVersion: Long = 1L,
        codeColumnIndex: Long? = null,
        quantityColumnIndex: Long? = null,
        unitColumnIndex: Long? = null,
        descriptionColumnIndex: Long? = null,
        headerMarkers: List<String> = emptyList(),
        dateFormatHint: String? = null,
        folioMarker: String? = null,
        ignoredLineKeywords: List<String> = emptyList(),
        layoutSignature: String? = null,
        active: Boolean = true,
    ): Result<Unit> {
        return try {
            val uid = requireUserId()
            require(actor.isOperational && actor.roleEnum.canManageCatalog()) {
                "Solo supervisores o administradores pueden configurar reglas por proveedor."
            }
            val cleanRfc = supplierRfc.trim().uppercase(Locale.ROOT)
            require(cleanRfc.length in 10..15) { "El RFC del proveedor es inválido." }
            val cleanTemplateId = templateId.trim().ifBlank { "v1" }.take(32)
            val docId = safeCodeDocId("rule_${cleanRfc}_$cleanTemplateId")
            val cleanSupplierName = supplierName.trim().take(160)
            val cleanHeaderMarkers = headerMarkers.map { it.trim() }.filter { it.isNotBlank() }.take(15)
            val cleanIgnored = ignoredLineKeywords.map { it.trim() }.filter { it.isNotBlank() }.take(20)

            if (useSupabase) {
                val obj = JSONObject().apply {
                    put("id", docId)
                    put("supplier_rfc", cleanRfc)
                    put("supplier_name", cleanSupplierName)
                    put("template_id", cleanTemplateId)
                    put("format_version", formatVersion.coerceAtLeast(1L))
                    put("code_placement", codePlacement)
                    put("separator", separator?.trim()?.ifBlank { null } ?: JSONObject.NULL)
                    put("code_regex", codeRegex?.trim()?.ifBlank { null } ?: JSONObject.NULL)
                    put("code_column_index", codeColumnIndex ?: JSONObject.NULL)
                    put("quantity_column_index", quantityColumnIndex ?: JSONObject.NULL)
                    put("unit_column_index", unitColumnIndex ?: JSONObject.NULL)
                    put("description_column_index", descriptionColumnIndex ?: JSONObject.NULL)
                    put("header_markers", JSONArray(cleanHeaderMarkers))
                    put("date_format_hint", dateFormatHint?.trim()?.ifBlank { null } ?: JSONObject.NULL)
                    put("folio_marker", folioMarker?.trim()?.ifBlank { null } ?: JSONObject.NULL)
                    put("ignored_line_keywords", JSONArray(cleanIgnored))
                    put("layout_signature", layoutSignature?.trim()?.ifBlank { null } ?: JSONObject.NULL)
                    put("active", active)
                    put("prefers_xml_no_identificacion", true)
                    put("updated_by_uid", uid)
                    put("updated_by_name", actor.displayName.take(120))
                    put("organization_id", MATHERRAM_ORG_ID)
                }
                supabaseHttp().rpc(
                    "fn_save_supplier_parsing_rule",
                    JSONObject().put("p_rule", obj),
                )
            } else {
                db.collection("supplierParsingRules").document(docId).set(
                    mapOf(
                        "supplierRfc" to cleanRfc,
                        "supplierName" to cleanSupplierName,
                        "templateId" to cleanTemplateId,
                        "formatVersion" to formatVersion.coerceAtLeast(1L),
                        "codePlacement" to codePlacement,
                        "separator" to separator?.trim()?.ifBlank { null },
                        "codeRegex" to codeRegex?.trim()?.ifBlank { null },
                        "codeColumnIndex" to codeColumnIndex,
                        "quantityColumnIndex" to quantityColumnIndex,
                        "unitColumnIndex" to unitColumnIndex,
                        "descriptionColumnIndex" to descriptionColumnIndex,
                        "headerMarkers" to cleanHeaderMarkers,
                        "dateFormatHint" to dateFormatHint?.trim()?.ifBlank { null },
                        "folioMarker" to folioMarker?.trim()?.ifBlank { null },
                        "ignoredLineKeywords" to cleanIgnored,
                        "layoutSignature" to layoutSignature?.trim()?.ifBlank { null },
                        "active" to active,
                        "prefersXmlNoIdentificacion" to true,
                        "updatedByUid" to uid,
                        "updatedByName" to actor.displayName.take(120),
                        "organizationId" to MATHERRAM_ORG_ID,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ).filterValues { it != null },
                ).await()
                FirestoreDiagnostics.recordWrite("save_supplier_rule", 1)
            }

            withContext(Dispatchers.IO) {
                localCache?.upsertSupplierRules(
                    listOf(
                        SupplierParsingRule(
                            id = docId,
                            supplierRfc = cleanRfc,
                            supplierName = cleanSupplierName,
                            templateId = cleanTemplateId,
                            formatVersion = formatVersion.coerceAtLeast(1L),
                            codePlacement = codePlacement,
                            separator = separator?.trim()?.ifBlank { null },
                            codeRegex = codeRegex?.trim()?.ifBlank { null },
                            codeColumnIndex = codeColumnIndex,
                            quantityColumnIndex = quantityColumnIndex,
                            unitColumnIndex = unitColumnIndex,
                            descriptionColumnIndex = descriptionColumnIndex,
                            headerMarkers = cleanHeaderMarkers,
                            dateFormatHint = dateFormatHint?.trim()?.ifBlank { null },
                            folioMarker = folioMarker?.trim()?.ifBlank { null },
                            ignoredLineKeywords = cleanIgnored,
                            layoutSignature = layoutSignature?.trim()?.ifBlank { null },
                            active = active,
                            prefersXmlNoIdentificacion = true,
                            updatedByUid = uid,
                            updatedByName = actor.displayName.take(120),
                            organizationId = MATHERRAM_ORG_ID,
                            updatedAt = Timestamp.now(),
                        ),
                    ),
                )
            }
            bumpAuxiliaryVersionOnManifest(bumpSupplierData = true)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, "supplierParsingRules")
            Result.failure(e)
        }
    }

    /**
     * Importación masiva diferencial:
     * - Omite 100% los productos `UNCHANGED` (0 escrituras en Firestore).
     * - Escribe únicamente altas (`NEW_PRODUCT`) y cambios reales (`UPDATE_EXISTING`) en lotes de 400.
     * - Mantiene checkpoint en SQLite para reanudación sin reescribir lotes ya confirmados.
     * - Republicará únicamente las cubetas `catalogChunks` afectadas y actualizará el manifiesto atómicamente.
     */
    suspend fun executeBulkImport(
        actor: UserAccount,
        workbook: SpreadsheetParser.ParsedWorkbook,
        mapping: SpreadsheetParser.ColumnMapping,
        summary: SpreadsheetParser.ImportPreviewSummary,
        existingProductsById: Map<String, MasterProduct>,
        onProgress: (processed: Int, total: Int) -> Unit,
    ): Result<InventoryImportBatch> {
        if (useSupabase) {
            return executeBulkImportSupabase(
                actor = actor,
                workbook = workbook,
                mapping = mapping,
                summary = summary,
                existingProductsById = existingProductsById,
                onProgress = onProgress,
            )
        }
        return try {
            val uid = requireUserId()
            require(actor.isOperational && actor.roleEnum.canManageCatalog()) {
                "Solo supervisores o administradores pueden importar el inventario maestro."
            }
            if (FirestoreQuotaGuard.isQuotaCooldownActive()) {
                throw QuotaCooldownException()
            }

            val importFingerprint = CatalogChunkEngine.sha256Hex(
                "${workbook.fileName}:${summary.rowsProcessed}:${summary.newProducts}:${summary.existingProducts}",
            ).take(16)
            val savedCheckpoint = withContext(Dispatchers.IO) { localCache?.loadSyncCheckpoint(BULK_IMPORT_CHECKPOINT_KEY) }
            val checkpointObj = savedCheckpoint?.let { runCatching { JSONObject(it) }.getOrNull() }
                ?.takeIf { it.optString("fingerprint") == importFingerprint }
            val batchId = checkpointObj?.optString("batchId")?.ifBlank { null }
                ?: "imp_${UUID.randomUUID().toString().replace("-", "").take(14)}"
            val alreadyCommittedCount = checkpointObj?.optInt("committedCount", 0) ?: 0

            val actionRows = summary.items.filter {
                it.action == SpreadsheetParser.RowAction.NEW_PRODUCT ||
                    it.action == SpreadsheetParser.RowAction.UPDATE_EXISTING
            }
            val totalToWrite = actionRows.size
            var processedCount = alreadyCommittedCount.coerceIn(0, totalToWrite)
            val modifiedProducts = ArrayList<MasterProduct>(actionRows.size)

            val remainingRows = actionRows.drop(processedCount)
            remainingRows.chunked(400).forEach { chunk ->
                val batch = db.batch()
                val chunkUpserts = ArrayList<MasterProduct>(chunk.size)
                chunk.forEach { row ->
                    val existing = row.matchedProductId?.let { existingProductsById[it] }
                    val prodId = existing?.internalProductId
                        ?: "prod_${UUID.randomUUID().toString().replace("-", "").take(14)}"
                    val prodRef = db.collection("products").document(prodId)
                    val interp = row.interpretation
                    val mergedEquiv = existing?.additionalEquivalences.orEmpty()
                    val allNormCodes = (
                        CodeInterpreter.buildSearchVariants(row.originalCode1) +
                            CodeInterpreter.buildSearchVariants(row.originalCode2) +
                            existing?.normalizedAllCodes.orEmpty() +
                            mergedEquiv.flatMap { CodeInterpreter.buildSearchVariants(it) }
                        ).distinct()
                    val tokens = CodeInterpreter.buildSearchTokens(
                        row.productName,
                        row.originalCode1,
                        row.originalCode2,
                        mergedEquiv,
                    )

                    val prodPayload = mutableMapOf<String, Any?>(
                        "internalProductId" to prodId,
                        "productName" to row.productName.take(300),
                        "originalCode1" to row.originalCode1.take(80),
                        "originalCode2" to row.originalCode2.take(80),
                        "normalizedCode1" to interp.code1.normalizedValue,
                        "normalizedCode2" to interp.code2.normalizedValue,
                        "identifiedProviderCode" to (interp.identifiedProviderCode ?: existing?.identifiedProviderCode),
                        "identifiedBarcode" to (interp.identifiedBarcode ?: existing?.identifiedBarcode),
                        "identifiedBarcodeFormat" to (interp.identifiedBarcodeFormat ?: existing?.identifiedBarcodeFormat),
                        "codeClassificationNote" to interp.classificationNote,
                        "additionalEquivalences" to mergedEquiv,
                        "normalizedAllCodes" to allNormCodes,
                        "searchTokens" to tokens,
                        "unitOfMeasure" to row.unitOfMeasure.take(32),
                        "active" to (existing?.active ?: true),
                        "hasCorruptedCode" to false,
                        "importBatchId" to batchId,
                        "modificationCount" to ((existing?.modificationCount ?: 0L) + if (existing != null) 1L else 0L),
                        "organizationId" to MATHERRAM_ORG_ID,
                        "createdAt" to (existing?.createdAt ?: FieldValue.serverTimestamp()),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ).filterValues { it != null }
                    batch.set(prodRef, prodPayload)
                    val prodObj = MasterProduct(
                        id = prodId,
                        internalProductId = prodId,
                        productName = row.productName.take(300),
                        originalCode1 = row.originalCode1.take(80),
                        originalCode2 = row.originalCode2.take(80),
                        normalizedCode1 = interp.code1.normalizedValue,
                        normalizedCode2 = interp.code2.normalizedValue,
                        identifiedProviderCode = interp.identifiedProviderCode ?: existing?.identifiedProviderCode,
                        identifiedBarcode = interp.identifiedBarcode ?: existing?.identifiedBarcode,
                        identifiedBarcodeFormat = interp.identifiedBarcodeFormat ?: existing?.identifiedBarcodeFormat,
                        codeClassificationNote = interp.classificationNote,
                        additionalEquivalences = mergedEquiv,
                        normalizedAllCodes = allNormCodes,
                        searchTokens = tokens,
                        unitOfMeasure = row.unitOfMeasure.take(32),
                        presentation = existing?.presentation,
                        supplierName = existing?.supplierName,
                        active = existing?.active ?: true,
                        hasCorruptedCode = false,
                        importBatchId = batchId,
                        modificationCount = (existing?.modificationCount ?: 0L) + if (existing != null) 1L else 0L,
                        organizationId = MATHERRAM_ORG_ID,
                        updatedAt = Timestamp.now(),
                    )
                    chunkUpserts.add(prodObj)
                    modifiedProducts.add(prodObj)
                    processedCount++
                }
                batch.commit().await()
                FirestoreDiagnostics.recordBatchCommit("bulk_import_products", writeOps = chunk.size)
                if (chunkUpserts.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        localCache?.upsertProducts(chunkUpserts)
                        localCache?.saveSyncCheckpoint(
                            BULK_IMPORT_CHECKPOINT_KEY,
                            JSONObject().apply {
                                put("fingerprint", importFingerprint)
                                put("batchId", batchId)
                                put("committedCount", processedCount)
                            }.toString(),
                        )
                    }
                }
                onProgress(processedCount, totalToWrite.coerceAtLeast(1))
                yield()
            }

            // Reconstruir únicamente cubetas afectadas en catalogChunks + publicar nuevo manifiesto
            if (modifiedProducts.isNotEmpty()) {
                publishIncrementalManifestChanges(
                    actor = actor,
                    changedProducts = modifiedProducts,
                )
            } else {
                onProgress(1, 1)
            }

            val problemRows = summary.items.filter {
                it.action == SpreadsheetParser.RowAction.CONFLICT_EXISTING_PRODUCTS ||
                    it.action == SpreadsheetParser.RowAction.NEEDS_REVIEW
            }.take(40)
            if (problemRows.isNotEmpty()) {
                val probBatch = db.batch()
                problemRows.forEach { row ->
                    val isCorruption = row.action == SpreadsheetParser.RowAction.NEEDS_REVIEW
                    val incId = "cat_${UUID.randomUUID().toString().replace("-", "").take(14)}"
                    probBatch.set(
                        db.collection("incidents").document(incId),
                        mapOf(
                            "invoiceId" to batchId,
                            "invoiceFolio" to workbook.fileName.take(80),
                            "productCode" to (row.originalCode1.ifBlank { row.originalCode2 }.ifBlank { "SIN_COD" }).take(64),
                            "productDescription" to row.productName.take(300),
                            "incidentType" to (if (isCorruption) IncidentType.CATALOG_CORRUPTION else IncidentType.CATALOG_CONFLICT).name,
                            "category" to "CATALOG_REVIEW",
                            "status" to IncidentStatus.OPEN.name,
                            "reason" to (row.reason ?: "Conflicto detectado durante importación fila ${row.sourceRowNumber}").take(1000),
                            "reportedByUid" to uid,
                            "reportedByName" to actor.displayName.take(120),
                            "organizationId" to MATHERRAM_ORG_ID,
                            "createdAt" to FieldValue.serverTimestamp(),
                            "updatedAt" to FieldValue.serverTimestamp(),
                        ),
                    )
                }
                probBatch.set(
                    db.collection("notifications").document("not_imp_${batchId}"),
                    mapOf(
                        "targetRole" to UserRole.SUPERVISOR.name,
                        "type" to NotificationType.PRODUCT_CONFLICT.name,
                        "title" to "Conflictos detectados en importación",
                        "body" to "${workbook.fileName}: ${summary.conflictRows} conflictos y ${summary.needsReviewRows} códigos a revisar.",
                        "referenceCollection" to "inventoryImports",
                        "referenceId" to batchId,
                        "readByUids" to emptyList<String>(),
                        "createdByUid" to uid,
                        "organizationId" to MATHERRAM_ORG_ID,
                        "createdAt" to FieldValue.serverTimestamp(),
                    ),
                )
                probBatch.commit().await()
                FirestoreDiagnostics.recordBatchCommit("bulk_import_incidents", writeOps = problemRows.size + 1)
            }

            val sheetName = workbook.sheets.getOrNull(mapping.sheetIndex)?.name
            val batchRecord = mapOf(
                "fileName" to workbook.fileName.take(180),
                "sheetName" to sheetName?.take(80),
                "fileFormat" to workbook.format.name,
                "totalRowsRead" to summary.rowsProcessed.toLong(),
                "validRows" to summary.validProducts.toLong(),
                "insertedCount" to summary.newProducts.toLong(),
                "updatedCount" to summary.existingProducts.toLong(),
                "duplicateCount" to summary.duplicateRows.toLong(),
                "conflictCount" to summary.conflictRows.toLong(),
                "incompleteCount" to summary.incompleteRows.toLong(),
                "needsReviewCount" to summary.needsReviewRows.toLong(),
                "importedByUid" to uid,
                "importedByName" to actor.displayName.take(120),
                "organizationId" to MATHERRAM_ORG_ID,
                "createdAt" to FieldValue.serverTimestamp(),
            ).filterValues { it != null }
            db.collection("inventoryImports").document(batchId).set(batchRecord).await()
            FirestoreDiagnostics.recordWrite("bulk_import_record", 1)
            withContext(Dispatchers.IO) { localCache?.clearSyncCheckpoint(BULK_IMPORT_CHECKPOINT_KEY) }

            Result.success(
                InventoryImportBatch(
                    id = batchId,
                    fileName = workbook.fileName,
                    sheetName = sheetName,
                    fileFormat = workbook.format.name,
                    totalRowsRead = summary.rowsProcessed.toLong(),
                    validRows = summary.validProducts.toLong(),
                    insertedCount = summary.newProducts.toLong(),
                    updatedCount = summary.existingProducts.toLong(),
                    duplicateCount = summary.duplicateRows.toLong(),
                    conflictCount = summary.conflictRows.toLong(),
                    incompleteCount = summary.incompleteRows.toLong(),
                    needsReviewCount = summary.needsReviewRows.toLong(),
                    importedByUid = uid,
                    importedByName = actor.displayName,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, "products")
            Result.failure(e)
        }
    }

    private suspend fun executeBulkImportSupabase(
        actor: UserAccount,
        workbook: SpreadsheetParser.ParsedWorkbook,
        mapping: SpreadsheetParser.ColumnMapping,
        summary: SpreadsheetParser.ImportPreviewSummary,
        existingProductsById: Map<String, MasterProduct>,
        onProgress: (processed: Int, total: Int) -> Unit,
    ): Result<InventoryImportBatch> {
        return try {
            val uid = requireUserId()
            require(actor.isOperational && actor.roleEnum.canManageCatalog()) {
                "Solo supervisores o administradores pueden importar el inventario maestro."
            }

            val actionRows = summary.items.filter {
                it.action == SpreadsheetParser.RowAction.NEW_PRODUCT ||
                    it.action == SpreadsheetParser.RowAction.UPDATE_EXISTING
            }
            val cleanFileName = workbook.fileName.take(180)
            val cleanFileFormat = workbook.format.name
            val sheetName = workbook.sheets.getOrNull(mapping.sheetIndex)?.name?.take(80)?.ifBlank { null }
            val fileSha256 = computeImportFileSha256(workbook, sheetName, summary, actionRows)
            val importFingerprint = fileSha256.take(16)
            val deterministicSessionId = "imp_$importFingerprint"

            val chunks = if (actionRows.isEmpty()) {
                listOf(emptyList())
            } else {
                actionRows.chunked(BULK_IMPORT_CHUNK_SIZE)
            }
            val totalChunks = chunks.size
            val totalToWrite = actionRows.size

            val http = supabaseHttp()
            http.requireBackendCapability(
                check = {
                    it.supportsCatalogDeltaKeyset &&
                        it.supportsFullIdempotency &&
                        it.supportsChunkManifestImport &&
                        it.supportsCompactBatchResponse
                },
                featureName = "Importación transaccional por bloques de catálogo",
            )

            // Revisa sesión previa en servidor y checkpoint local para reanudar exactamente desde los bloques faltantes,
            // o abrir nueva sesión si la anterior ya estaba COMPLETED y el usuario re-importa intencionalmente.
            val localCheckpoint = withContext(Dispatchers.IO) {
                localCache?.loadSyncCheckpoint(BULK_IMPORT_CHECKPOINT_KEY)?.let { parseBulkImportCheckpoint(it) }
            }
            val matchingCheckpoint = localCheckpoint?.takeIf {
                it.fileSha256 == fileSha256 && it.totalChunks == totalChunks
            }
            var importSessionId = matchingCheckpoint?.importSessionId ?: deterministicSessionId

            val remoteSessionRaw = runCatching {
                http.rpc(
                    "fn_get_import_session_status",
                    JSONObject().apply { put("p_import_session_id", importSessionId) },
                    suppressMissingSchemaErrorLog = true,
                )
            }.getOrNull()
            var remoteSessionObj = remoteSessionRaw?.let { runCatching { JSONObject(it) }.getOrNull() }

            if (remoteSessionObj != null &&
                remoteSessionObj.optBoolean("found", false) &&
                remoteSessionObj.optString("import_status", "") == "COMPLETED" &&
                matchingCheckpoint == null
            ) {
                importSessionId = "imp_${importFingerprint.take(10)}_${UUID.randomUUID().toString().replace("-", "").take(6)}"
                remoteSessionObj = null
            }

            val committedChunkSet = linkedSetOf<Int>()
            var accumInserted = 0L
            var accumUpdated = 0L
            var serverAlreadyCompleted = false

            if (remoteSessionObj != null && remoteSessionObj.optBoolean("found", false)) {
                val remoteFileName = remoteSessionObj.optString("file_name", "")
                val remoteTotalRows = remoteSessionObj.optLong("total_rows_read", 0L)
                val remoteSha = remoteSessionObj.optString("session_manifest_sha256", "")
                val remoteChunksExp = remoteSessionObj.optInt("total_chunks_expected", totalChunks)
                if ((remoteFileName.isNotBlank() && remoteFileName != cleanFileName) ||
                    (remoteTotalRows > 0L && remoteTotalRows != summary.rowsProcessed.toLong()) ||
                    (remoteSha.isNotBlank() && remoteSha != fileSha256) ||
                    remoteChunksExp != totalChunks
                ) {
                    throw SupabaseException(
                        httpStatus = 409,
                        message = "IMPORT_SESSION_CONFLICT: La sesión de importación pertenece a otro archivo o configuración.",
                        category = SupabaseErrorCategory.VERSION_CONFLICT,
                        errorCode = "IMPORT_SESSION_CONFLICT",
                    )
                }
                val remoteIndices = remoteSessionObj.optJSONArray("committed_chunk_indices")
                if (remoteIndices != null) {
                    for (i in 0 until remoteIndices.length()) {
                        val idx = remoteIndices.optInt(i, -1)
                        if (idx in 0 until totalChunks) committedChunkSet.add(idx)
                    }
                }
                accumInserted = remoteSessionObj.optLong("inserted_count", 0L)
                accumUpdated = remoteSessionObj.optLong("updated_count", 0L)
                serverAlreadyCompleted = remoteSessionObj.optString("import_status", "") == "COMPLETED"
            } else if (matchingCheckpoint != null) {
                committedChunkSet.addAll(matchingCheckpoint.committedChunkIndices.filter { it in 0 until totalChunks })
                accumInserted = matchingCheckpoint.insertedCount
                accumUpdated = matchingCheckpoint.updatedCount
            }

            var processedCount = committedChunkSet.sumOf { idx -> chunks.getOrNull(idx)?.size ?: 0 }
            if (committedChunkSet.isNotEmpty()) {
                onProgress(processedCount.coerceAtMost(totalToWrite.coerceAtLeast(1)), totalToWrite.coerceAtLeast(1))
            }

            var finalSyncVersion = 0L
            var finalTotalProducts = 0
            var lastImportStatus = if (serverAlreadyCompleted) "COMPLETED" else "IN_PROGRESS"

            if (!serverAlreadyCompleted) {
                for (chunkIdx in 0 until totalChunks) {
                    if (chunkIdx in committedChunkSet) continue
                    val chunk = chunks[chunkIdx]
                    val isFinalChunk = (chunkIdx == totalChunks - 1)
                    val chunkUpserts = ArrayList<MasterProduct>(chunk.size)
                    val batchJson = JSONArray()

                    chunk.forEach { row ->
                        val existing = row.matchedProductId?.let { existingProductsById[it] }
                        val prodId = existing?.internalProductId ?: run {
                            val detKey = "${row.sourceRowNumber}|${row.originalCode1}|${row.originalCode2}|${row.productName}"
                            "prod_${CatalogChunkEngine.sha256Hex(detKey).take(14)}"
                        }
                        val interp = row.interpretation
                        val mergedEquiv = existing?.additionalEquivalences.orEmpty()
                        val allNormCodes = (
                            CodeInterpreter.buildSearchVariants(row.originalCode1) +
                                CodeInterpreter.buildSearchVariants(row.originalCode2) +
                                existing?.normalizedAllCodes.orEmpty() +
                                mergedEquiv.flatMap { CodeInterpreter.buildSearchVariants(it) }
                            ).distinct()
                        val tokens = CodeInterpreter.buildSearchTokens(
                            row.productName,
                            row.originalCode1,
                            row.originalCode2,
                            mergedEquiv,
                        )
                        val prodObj = MasterProduct(
                            id = prodId,
                            internalProductId = prodId,
                            productName = row.productName.take(300),
                            // Preserva estrictamente los ceros iniciales como texto (e.g. "00123")
                            originalCode1 = row.originalCode1.take(80),
                            originalCode2 = row.originalCode2.take(80),
                            normalizedCode1 = interp.code1.normalizedValue,
                            normalizedCode2 = interp.code2.normalizedValue,
                            identifiedProviderCode = interp.identifiedProviderCode ?: existing?.identifiedProviderCode,
                            identifiedBarcode = interp.identifiedBarcode ?: existing?.identifiedBarcode,
                            identifiedBarcodeFormat = interp.identifiedBarcodeFormat ?: existing?.identifiedBarcodeFormat,
                            codeClassificationNote = interp.classificationNote,
                            additionalEquivalences = mergedEquiv,
                            normalizedAllCodes = allNormCodes,
                            searchTokens = tokens,
                            unitOfMeasure = row.unitOfMeasure.take(32),
                            presentation = existing?.presentation,
                            supplierName = existing?.supplierName,
                            active = existing?.active ?: true,
                            hasCorruptedCode = false,
                            importBatchId = importSessionId,
                            modificationCount = (existing?.modificationCount ?: 0L) + if (existing != null) 1L else 0L,
                            organizationId = MATHERRAM_ORG_ID,
                            updatedAt = Timestamp.now(),
                        )
                        chunkUpserts.add(prodObj)
                        batchJson.put(prodObj.toSupabaseJson())
                    }

                    val chunkContentSha256 = CatalogChunkEngine.sha256Hex(batchJson.toString())
                    val rpcParams = JSONObject().apply {
                        put("p_batch", batchJson)
                        // Encabezados consistentes e inmutables en todos los bloques de la sesión
                        put("p_file_name", cleanFileName)
                        put("p_file_format", cleanFileFormat)
                        put("p_sheet_name", sheetName ?: JSONObject.NULL)
                        put("p_total_rows", summary.rowsProcessed.toLong())
                        put("p_valid_rows", summary.validProducts.toLong())
                        put("p_duplicate_count", summary.duplicateRows.toLong())
                        put("p_conflict_count", summary.conflictRows.toLong())
                        put("p_incomplete_count", summary.incompleteRows.toLong())
                        put("p_needs_review_count", summary.needsReviewRows.toLong())
                        put("p_content_sha256", chunkContentSha256)
                        put("p_client_batch_id", "${importSessionId}_c$chunkIdx")
                        put("p_import_session_id", importSessionId)
                        put("p_chunk_index", chunkIdx)
                        put("p_total_chunks", totalChunks)
                        put("p_is_final_chunk", isFinalChunk)
                        put("p_file_sha256", fileSha256)
                    }

                    val rpcRaw = http.rpc("fn_upsert_products_batch_v2", rpcParams)
                    val obj = JSONObject(rpcRaw)
                    val newVer = obj.optLong("sync_version", obj.optLong("catalog_version", 0L))
                    if (newVer > finalSyncVersion) finalSyncVersion = newVer
                    val totalProd = obj.optInt("total_products", 0)
                    if (totalProd > 0) finalTotalProducts = totalProd
                    lastImportStatus = obj.optString("import_status", if (isFinalChunk) "COMPLETED" else "IN_PROGRESS")

                    val isReplay = obj.optBoolean("idempotent_replay", false)
                    if (!isReplay) {
                        accumInserted += obj.optLong("inserted_count", 0L)
                        accumUpdated += obj.optLong("updated_count", 0L)
                    }
                    committedChunkSet.add(chunkIdx)
                    processedCount += chunk.size

                    val versionedProducts = if (newVer > 0L) {
                        chunkUpserts.map { it.copy(syncVersion = newVer) }
                    } else {
                        chunkUpserts
                    }
                    val nextCheckpoint = BulkImportResumeCheckpoint(
                        importSessionId = importSessionId,
                        fileName = cleanFileName,
                        sheetName = sheetName,
                        fileFormat = cleanFileFormat,
                        fileSha256 = fileSha256,
                        totalRows = summary.rowsProcessed.toLong(),
                        validRows = summary.validProducts.toLong(),
                        totalChunks = totalChunks,
                        committedChunks = committedChunkSet.size,
                        committedChunkIndices = committedChunkSet.sorted(),
                        insertedCount = accumInserted,
                        updatedCount = accumUpdated,
                        duplicateCount = summary.duplicateRows.toLong(),
                        conflictCount = summary.conflictRows.toLong(),
                        incompleteCount = summary.incompleteRows.toLong(),
                        needsReviewCount = summary.needsReviewRows.toLong(),
                    )
                    withContext(Dispatchers.IO) {
                        if (versionedProducts.isNotEmpty()) {
                            localCache?.upsertProducts(versionedProducts)
                        }
                        localCache?.saveSyncCheckpoint(BULK_IMPORT_CHECKPOINT_KEY, nextCheckpoint.toCheckpointJson())
                    }
                    _pendingImportCheckpoint.value = nextCheckpoint
                    onProgress(
                        if (totalToWrite == 0) 1 else processedCount.coerceAtMost(totalToWrite),
                        totalToWrite.coerceAtLeast(1),
                    )
                    yield()
                }
            }

            if (lastImportStatus != "COMPLETED" && committedChunkSet.size < totalChunks) {
                throw IllegalStateException(
                    "La importación quedó pausada en el bloque ${committedChunkSet.size} de $totalChunks. Selecciona \"Continuar importación\" para terminarla.",
                )
            }

            val problemRows = summary.items.filter {
                it.action == SpreadsheetParser.RowAction.CONFLICT_EXISTING_PRODUCTS ||
                    it.action == SpreadsheetParser.RowAction.NEEDS_REVIEW
            }.take(40)
            if (problemRows.isNotEmpty() || summary.conflictRows > 0 || summary.needsReviewRows > 0) {
                val incArray = JSONArray()
                problemRows.forEachIndexed { idx, row ->
                    val isCorruption = row.action == SpreadsheetParser.RowAction.NEEDS_REVIEW
                    incArray.put(
                        JSONObject().apply {
                            put("id", "cat_${importFingerprint}_$idx")
                            put("product_code", (row.originalCode1.ifBlank { row.originalCode2 }.ifBlank { "SIN_COD" }).take(64))
                            put("product_description", row.productName.take(300))
                            put("incident_type", (if (isCorruption) IncidentType.CATALOG_CORRUPTION else IncidentType.CATALOG_CONFLICT).name)
                            put("reason", (row.reason ?: "Conflicto detectado durante importación fila ${row.sourceRowNumber}").take(1000))
                        },
                    )
                }
                http.rpc(
                    "fn_record_catalog_import_review_findings",
                    JSONObject().apply {
                        put("p_batch_id", importSessionId)
                        put("p_file_name", cleanFileName)
                        put("p_findings", incArray)
                        put("p_conflict_count", summary.conflictRows.toLong())
                        put("p_needs_review_count", summary.needsReviewRows.toLong())
                    },
                )
            }

            withContext(Dispatchers.IO) {
                if (finalSyncVersion > 0L) {
                    val stExisting = localCache?.getManifestSyncState()
                    val resolvedTotal = if (finalTotalProducts > 0) finalTotalProducts else (localCache?.getProductCount() ?: 0)
                    localCache?.finalizeChunkedManifestSync(
                        manifestVersion = finalSyncVersion,
                        manifestHash = "supabase_v$finalSyncVersion",
                        totalProducts = resolvedTotal,
                        supplierDataVersion = stExisting?.supplierDataVersion ?: 0L,
                        barcodeMappingsVersion = stExisting?.barcodeMappingsVersion ?: 0L,
                        obsoleteChunkIds = emptyList(),
                        activeChunkIds = emptySet(),
                    )
                }
                localCache?.clearSyncCheckpoint(BULK_IMPORT_CHECKPOINT_KEY)
            }
            _pendingImportCheckpoint.value = null
            val updatedCount = withContext(Dispatchers.IO) { localCache?.getProductCount() ?: 0 }
            val st = withContext(Dispatchers.IO) { localCache?.getManifestSyncState() }
            _syncStatus.value = _syncStatus.value.copy(
                phase = CatalogSyncPhase.UP_TO_DATE,
                localProductCount = updatedCount,
                manifestVersion = st?.manifestVersion ?: _syncStatus.value.manifestVersion,
                lastSyncEpochMs = System.currentTimeMillis(),
            )

            Result.success(
                InventoryImportBatch(
                    id = importSessionId,
                    fileName = workbook.fileName,
                    sheetName = sheetName,
                    fileFormat = cleanFileFormat,
                    totalRowsRead = summary.rowsProcessed.toLong(),
                    validRows = summary.validProducts.toLong(),
                    insertedCount = accumInserted.coerceAtLeast(0L),
                    updatedCount = accumUpdated.coerceAtLeast(0L),
                    duplicateCount = summary.duplicateRows.toLong(),
                    conflictCount = summary.conflictRows.toLong(),
                    incompleteCount = summary.incompleteRows.toLong(),
                    needsReviewCount = summary.needsReviewRows.toLong(),
                    importedByUid = uid,
                    importedByName = actor.displayName,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            loadPendingImportCheckpoint()
            Result.failure(e)
        }
    }

    /**
     * Publicación incremental y atómica:
     * - Si el manifiesto `catalogSync/manifest` ya existe, reconstruye únicamente las cubetas
     *   afectadas, sube chunks versionados e inmutables y realiza flip transaccional de versión.
     * - Siempre actualiza SQLite local para que el dispositivo actual opere de inmediato sin re-descargar.
     */
    private suspend fun publishIncrementalManifestChanges(
        actor: UserAccount,
        changedProducts: List<MasterProduct>,
    ) {
        val cache = localCache ?: return
        if (changedProducts.isEmpty()) return

        val manifestRef = db.collection(CATALOG_SYNC_COLLECTION).document(CATALOG_MANIFEST_DOC_ID)
        val manifestSnap = runCatching { manifestRef.get().await() }.getOrNull()
        if (manifestSnap != null) {
            FirestoreDiagnostics.recordSingleGet("manifest_pre_publish", manifestSnap.exists())
        }
        val prevManifestDoc = manifestSnap?.toObject(CatalogManifestDoc::class.java)
        val prevDomain = prevManifestDoc?.takeIf { it.chunks.isNotEmpty() }?.toDomainManifest()

        if (prevDomain == null) {
            // El manifiesto aún no ha sido inicializado (migración pendiente): conservar cambios solo en SQLite + `products`.
            withContext(Dispatchers.IO) { cache.upsertProducts(changedProducts) }
            return
        }

        val nextVersion = prevDomain.publishedVersion + 1L
        val (newPayloads, finalEntries) = withContext(Dispatchers.IO) {
            cache.upsertProducts(changedProducts)
            CatalogChunkEngine.buildIncrementalChunks(
                previousManifest = prevDomain,
                changedOrNewProducts = changedProducts,
                allProductsByBucketLookup = { buckets -> cache.getProductsInBuckets(buckets) },
                targetVersion = nextVersion,
            )
        }

        // Subir los nuevos bloques versionados antes de mover el puntero del manifiesto
        newPayloads.chunked(CHUNKS_PER_WRITE_BATCH).forEach { batchList ->
            val batch = db.batch()
            batchList.forEach { chunk ->
                val ref = db.collection(CATALOG_CHUNKS_COLLECTION).document(chunk.chunkId)
                batch.set(
                    ref,
                    mapOf(
                        "organizationId" to MATHERRAM_ORG_ID,
                        "chunkId" to chunk.chunkId,
                        "bucketKey" to chunk.bucketKey,
                        "version" to chunk.version,
                        "schemaVersion" to chunk.schemaVersion,
                        "contentHash" to chunk.contentHash,
                        "itemCount" to chunk.itemCount,
                        "byteSize" to chunk.byteSize,
                        "payloadJson" to chunk.payloadJson,
                        "createdAt" to FieldValue.serverTimestamp(),
                    ),
                )
            }
            batch.commit().await()
            FirestoreDiagnostics.recordBatchCommit("publish_updated_chunks", writeOps = batchList.size)
        }

        val finalDocEntries = finalEntries.map {
            CatalogManifestChunkEntryDoc(
                chunkId = it.chunkId,
                bucketKey = it.bucketKey,
                version = it.version,
                contentHash = it.contentHash,
                itemCount = it.itemCount,
                byteSize = it.byteSize,
            )
        }
        val manifestHash = CatalogChunkEngine.computeManifestHash(finalEntries)
        val totalProducts = finalEntries.sumOf { it.itemCount }
        val activeCount = withContext(Dispatchers.IO) { cache.getProductCount(onlyActive = true) }

        publishManifestTransaction(
            actor = actor,
            expectedPreviousVersion = prevDomain.publishedVersion,
            nextVersion = nextVersion,
            totalProducts = totalProducts,
            activeProducts = activeCount,
            manifestHash = manifestHash,
            entries = finalDocEntries,
            bumpSupplierDataVersion = false,
            bumpBarcodeVersion = false,
        )

        // Actualizar metadatos locales de los chunks publicados sin descargarlos
        val activeIds = finalEntries.mapTo(HashSet()) { it.chunkId }
        val replacedIds = prevDomain.chunks.map { it.chunkId }.filter { it !in activeIds }
        withContext(Dispatchers.IO) {
            newPayloads.forEach { cp ->
                val decoded = CatalogChunkEngine.decodeChunkProducts(cp.payloadJson, cp.contentHash, cp.itemCount)
                cache.upsertVerifiedChunk(
                    CatalogChunkEngine.ManifestChunkEntry(
                        chunkId = cp.chunkId,
                        bucketKey = cp.bucketKey,
                        version = cp.version,
                        contentHash = cp.contentHash,
                        itemCount = cp.itemCount,
                        byteSize = cp.byteSize,
                    ),
                    decoded,
                )
            }
            cache.finalizeChunkedManifestSync(
                manifestVersion = nextVersion,
                manifestHash = manifestHash,
                totalProducts = totalProducts,
                supplierDataVersion = prevDomain.supplierDataVersion,
                barcodeMappingsVersion = prevDomain.barcodeMappingsVersion,
                obsoleteChunkIds = replacedIds,
                activeChunkIds = activeIds,
            )
        }

        // Limpieza no bloqueante de chunks antiguos que ya no están referenciados
        if (replacedIds.isNotEmpty()) {
            runCatching {
                replacedIds.chunked(200).forEach { idsChunk ->
                    val delBatch = db.batch()
                    idsChunk.forEach { id ->
                        delBatch.delete(db.collection(CATALOG_CHUNKS_COLLECTION).document(id))
                    }
                    delBatch.commit().await()
                    FirestoreDiagnostics.recordBatchCommit("cleanup_superseded_chunks", writeOps = 0, deleteOps = idsChunk.size)
                }
            }
        }
    }

    private suspend fun publishManifestTransaction(
        actor: UserAccount,
        expectedPreviousVersion: Long,
        nextVersion: Long,
        totalProducts: Int,
        activeProducts: Int,
        manifestHash: String,
        entries: List<CatalogManifestChunkEntryDoc>,
        bumpSupplierDataVersion: Boolean,
        bumpBarcodeVersion: Boolean,
    ) {
        val uid = requireUserId()
        val manifestRef = db.collection(CATALOG_SYNC_COLLECTION).document(CATALOG_MANIFEST_DOC_ID)
        db.runTransaction { tx ->
            val snap = tx.get(manifestRef)
            val currentDoc = if (snap.exists()) snap.toObject(CatalogManifestDoc::class.java) else null
            val currentVer = currentDoc?.publishedVersion ?: 0L
            if (currentVer != expectedPreviousVersion) {
                throw IllegalStateException(
                    "Otro administrador publicó la versión $currentVer mientras preparabas la v$nextVersion. Reintenta para combinar cambios.",
                )
            }
            val nowMs = System.currentTimeMillis()
            if (currentDoc?.status == "PUBLISHING" &&
                currentDoc.publishingOwnerUid != null &&
                currentDoc.publishingOwnerUid != uid &&
                currentDoc.publishingExpiresAtMs > nowMs
            ) {
                throw IllegalStateException("Otro administrador está publicando cambios en este momento.")
            }

            val nextSupplierVer = (currentDoc?.supplierDataVersion ?: 0L) + if (bumpSupplierDataVersion) 1L else 0L
            val nextBarcodeVer = (currentDoc?.barcodeMappingsVersion ?: 0L) + if (bumpBarcodeVersion) 1L else 0L

            tx.set(
                manifestRef,
                mapOf(
                    "organizationId" to MATHERRAM_ORG_ID,
                    "schemaVersion" to CatalogChunkEngine.SCHEMA_VERSION,
                    "publishedVersion" to nextVersion,
                    "totalProducts" to totalProducts,
                    "activeProducts" to activeProducts,
                    "totalChunks" to entries.size,
                    "manifestHash" to manifestHash,
                    "status" to "READY",
                    "publishingOwnerUid" to null,
                    "publishingStartedAtMs" to 0L,
                    "publishingExpiresAtMs" to 0L,
                    "supplierDataVersion" to nextSupplierVer,
                    "barcodeMappingsVersion" to nextBarcodeVer,
                    "updatedAtMs" to nowMs,
                    "updatedByUid" to uid,
                    "updatedByName" to actor.displayName.take(120),
                    "chunks" to entries.map { e ->
                        mapOf(
                            "chunkId" to e.chunkId,
                            "bucketKey" to e.bucketKey,
                            "version" to e.version,
                            "contentHash" to e.contentHash,
                            "itemCount" to e.itemCount,
                            "byteSize" to e.byteSize,
                        )
                    },
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            )
            null
        }.await()
        FirestoreDiagnostics.recordSingleGet("manifest_tx_read", true)
        FirestoreDiagnostics.recordWrite("manifest_tx_publish", 1)
    }

    suspend fun bumpAuxiliaryVersionOnManifest(
        bumpSupplierData: Boolean = false,
        bumpBarcodeMappings: Boolean = false,
    ) {
        if (!bumpSupplierData && !bumpBarcodeMappings) return
        if (useSupabase) {
            // Las RPCs transaccionales incrementan supplier_data_version / barcode_mappings_version en servidor.
            return
        }
        runCatching {
            val manifestRef = db.collection(CATALOG_SYNC_COLLECTION).document(CATALOG_MANIFEST_DOC_ID)
            val snap = manifestRef.get().await()
            FirestoreDiagnostics.recordSingleGet("manifest_aux_check", snap.exists())
            if (!snap.exists()) return
            val updates = mutableMapOf<String, Any>("updatedAt" to FieldValue.serverTimestamp())
            if (bumpSupplierData) updates["supplierDataVersion"] = FieldValue.increment(1L)
            if (bumpBarcodeMappings) updates["barcodeMappingsVersion"] = FieldValue.increment(1L)
            manifestRef.update(updates).await()
            FirestoreDiagnostics.recordWrite("manifest_aux_bump", 1)
        }
    }

    private fun CatalogManifestDoc.toDomainManifest(): CatalogChunkEngine.CatalogManifest =
        CatalogChunkEngine.CatalogManifest(
            organizationId = organizationId,
            schemaVersion = schemaVersion,
            publishedVersion = publishedVersion,
            totalProducts = totalProducts,
            activeProducts = activeProducts,
            totalChunks = totalChunks,
            manifestHash = manifestHash,
            status = status,
            publishingOwnerUid = publishingOwnerUid,
            publishingStartedAtMs = publishingStartedAtMs,
            publishingExpiresAtMs = publishingExpiresAtMs,
            supplierDataVersion = supplierDataVersion,
            barcodeMappingsVersion = barcodeMappingsVersion,
            updatedAtMs = updatedAtMs,
            updatedByUid = updatedByUid,
            updatedByName = updatedByName,
            chunks = chunks.map {
                CatalogChunkEngine.ManifestChunkEntry(
                    chunkId = it.chunkId,
                    bucketKey = it.bucketKey,
                    version = it.version,
                    contentHash = it.contentHash,
                    itemCount = it.itemCount,
                    byteSize = it.byteSize,
                )
            },
        )

    private fun safeCodeDocId(raw: String): String =
        raw.replace(Regex("[^a-zA-Z0-9_.:\\-]"), "_").take(110).ifBlank { "id" }

    private fun unwrapFirestoreError(error: Throwable): FirebaseFirestoreException? =
        generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()

    suspend fun listClassificationCandidates(
        query: String = "",
        onlyPending: Boolean = true,
        limit: Int = 40,
        offset: Int = 0,
    ): Result<ClassificationReviewPage> = runCatching {
        requireUserId()
        if (useSupabase) {
            try {
                val raw = supabaseHttp().rpc(
                    "fn_list_catalog_classification_candidates",
                    JSONObject().apply {
                        put("p_query", query.trim())
                        put("p_only_pending", onlyPending)
                        put("p_limit", limit)
                        put("p_offset", offset)
                    },
                    suppressMissingSchemaErrorLog = true,
                )
                val root = JSONObject(raw)
                val arr = root.optJSONArray("items") ?: JSONArray()
                val list = List(arr.length()) { arr.optJSONObject(it).toMasterProduct() }
                return@runCatching ClassificationReviewPage(
                    items = list,
                    total = root.optInt("total", list.size),
                    offset = root.optInt("offset", offset),
                    hasMore = root.optBoolean("has_more", false),
                )
            } catch (e: SupabaseException) {
                if (!e.isSchemaMissing) throw e
            }
        }
        val local = withContext(Dispatchers.IO) {
            localCache?.searchCatalogFiltered(
                query = query,
                limit = limit,
                offset = offset,
            ).orEmpty()
        }
        val filtered = if (onlyPending) {
            local.filter {
                it.hasCorruptedCode ||
                    it.identifiedProviderCode.isNullOrBlank() ||
                    it.identifiedBarcode.isNullOrBlank() ||
                    it.codeClassificationNote.isNullOrBlank()
            }
        } else local
        ClassificationReviewPage(
            items = filtered,
            total = filtered.size,
            offset = offset,
            hasMore = local.size >= limit,
        )
    }

    suspend fun confirmProductClassification(
        actor: UserAccount,
        product: MasterProduct,
        providerCode: String?,
        barcode: String?,
        barcodeFormat: String?,
        note: String,
    ): Result<MasterProduct> = runCatching {
        requireUserId()
        require(actor.isOperational && actor.roleEnum.canManageCatalog()) {
            "Solo Supervisor o Administrador pueden confirmar clasificación de códigos."
        }
        val cleanProv = providerCode?.trim()?.ifBlank { null }
        val cleanBar = barcode?.trim()?.ifBlank { null }
        val cleanFmt = barcodeFormat?.trim()?.ifBlank { null }
        val cleanNote = note.trim().ifBlank { "Confirmación administrativa de clasificación" }.take(300)
        val fallbackUpdated = product.copy(
            identifiedProviderCode = cleanProv,
            identifiedBarcode = cleanBar,
            identifiedBarcodeFormat = cleanFmt,
            codeClassificationNote = cleanNote,
            hasCorruptedCode = false,
            modificationCount = product.modificationCount + 1L,
            updatedAt = Timestamp.now(),
        )
        if (useSupabase) {
            val raw = supabaseHttp().rpc(
                "fn_admin_confirm_product_classification",
                JSONObject().apply {
                    put("p_internal_product_id", product.internalProductId)
                    put("p_provider_code", cleanProv ?: JSONObject.NULL)
                    put("p_barcode", cleanBar ?: JSONObject.NULL)
                    put("p_barcode_format", cleanFmt ?: JSONObject.NULL)
                    put("p_note", cleanNote)
                },
            )
            val persisted = JSONObject(raw).optJSONObject("product")?.toMasterProduct() ?: fallbackUpdated
            withContext(Dispatchers.IO) {
                localCache?.upsertProducts(listOf(persisted))
            }
            modificationsRefreshTrigger.value += 1L
            persisted
        } else {
            withContext(Dispatchers.IO) {
                localCache?.upsertProducts(listOf(fallbackUpdated))
            }
            fallbackUpdated
        }
    }

    private val modificationsRefreshTrigger = MutableStateFlow(0L)
}
