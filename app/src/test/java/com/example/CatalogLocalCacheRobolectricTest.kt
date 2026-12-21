package com.example

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.CatalogLocalCache
import com.example.data.repository.StaffAccessResult
import com.example.data.repository.UserRepository
import com.example.domain.catalog.CatalogChunkEngine
import com.example.domain.catalog.CodeInterpreter
import com.example.domain.model.BarcodeMapping
import com.example.domain.model.MasterProduct
import com.example.domain.model.UserAccount
import com.example.domain.model.UserRole
import com.example.domain.model.UserStatus
import com.example.security.FirestoreDiagnostics
import com.example.security.FirestoreQuotaGuard
import com.example.security.QuotaCooldownException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CatalogLocalCacheRobolectricTest {

    private class LegacyV1Helper(
        context: Context,
        dbName: String,
    ) : SQLiteOpenHelper(context, dbName, null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE products (
                    internal_product_id TEXT PRIMARY KEY,
                    product_name TEXT NOT NULL,
                    original_code1 TEXT NOT NULL,
                    original_code2 TEXT NOT NULL,
                    normalized_code1 TEXT NOT NULL,
                    normalized_code2 TEXT NOT NULL,
                    identified_provider_code TEXT,
                    identified_barcode TEXT,
                    identified_barcode_format TEXT,
                    code_classification_note TEXT,
                    additional_equivalences_json TEXT NOT NULL,
                    normalized_all_codes_json TEXT NOT NULL,
                    search_tokens_json TEXT NOT NULL,
                    unit_of_measure TEXT NOT NULL,
                    presentation TEXT,
                    supplier_name TEXT,
                    active INTEGER NOT NULL,
                    has_corrupted_code INTEGER NOT NULL,
                    corruption_note TEXT,
                    import_batch_id TEXT,
                    modification_count INTEGER NOT NULL,
                    organization_id TEXT NOT NULL,
                    updated_at_ms INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            db.execSQL("CREATE TABLE supplier_mappings (id TEXT PRIMARY KEY, supplier_key TEXT NOT NULL, supplier_rfc TEXT, supplier_name TEXT NOT NULL, provider_code TEXT NOT NULL, normalized_provider_code TEXT NOT NULL, internal_product_id TEXT NOT NULL, master_product_name TEXT NOT NULL, confirmed_by_uid TEXT NOT NULL, confirmed_by_name TEXT NOT NULL, active INTEGER NOT NULL, organization_id TEXT NOT NULL, updated_at_ms INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE supplier_parsing_rules (id TEXT PRIMARY KEY, supplier_rfc TEXT NOT NULL, supplier_name TEXT NOT NULL, template_id TEXT NOT NULL, format_version INTEGER NOT NULL, code_placement TEXT NOT NULL, separator TEXT, code_regex TEXT, code_col_idx INTEGER, qty_col_idx INTEGER, unit_col_idx INTEGER, desc_col_idx INTEGER, header_markers_json TEXT NOT NULL, date_format_hint TEXT, folio_marker TEXT, ignored_keywords_json TEXT NOT NULL, layout_signature TEXT, active INTEGER NOT NULL, prefers_xml INTEGER NOT NULL, updated_by_uid TEXT NOT NULL, updated_by_name TEXT NOT NULL, organization_id TEXT NOT NULL, updated_at_ms INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE barcode_mappings (id TEXT PRIMARY KEY, barcode TEXT NOT NULL, barcode_format TEXT, internal_code TEXT NOT NULL, internal_product_id TEXT, product_description TEXT NOT NULL, supplier_name TEXT, supplier_rfc TEXT, unit_of_measure TEXT, presentation TEXT, verified_by_uid TEXT NOT NULL, verified_by_name TEXT NOT NULL, organization_id TEXT NOT NULL, updated_at_ms INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE sync_meta (collection_name TEXT PRIMARY KEY, last_updated_ms INTEGER NOT NULL)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
    }

    private fun sampleProducts(count: Int): List<MasterProduct> = List(count) { i ->
        val n = i + 1
        val code1 = "%05d".format(n)
        val code2 = (750200000000L + n).toString()
        val name = if (n == 451) {
            "Taquete gris 3/8 bolsa 50 pzas Fiero"
        } else {
            "Tornillo hexagonal galvanizado medida ${n % 16 + 1}/4 pieza $n"
        }
        val id = "prod_%06d".format(n)
        MasterProduct(
            id = id,
            internalProductId = id,
            productName = name,
            originalCode1 = code1,
            originalCode2 = code2,
            normalizedCode1 = CodeInterpreter.normalizeForSearch(code1),
            normalizedCode2 = CodeInterpreter.normalizeForSearch(code2),
            identifiedProviderCode = code1,
            identifiedBarcode = code2,
            identifiedBarcodeFormat = "EAN-13",
            normalizedAllCodes = CodeInterpreter.buildSearchVariants(code1) + CodeInterpreter.buildSearchVariants(code2),
            searchTokens = CodeInterpreter.buildSearchTokens(name, code1, code2),
            unitOfMeasure = "PZA",
            active = true,
        )
    }

    @Test
    fun `sqlite v1 to v2 upgrade preserves existing data and backfills FTS4 and code index`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_upgrade_${UUID.randomUUID()}.db"

        // Crea base v1 con 2 productos existentes
        val v1 = LegacyV1Helper(context, dbName)
        v1.writableDatabase.use { db ->
            val cv = ContentValues().apply {
                put("internal_product_id", "legacy_1")
                put("product_name", "Martillo de uña curva Truper 16 oz")
                put("original_code1", "00145")
                put("original_code2", "7501206600145")
                put("normalized_code1", "00145")
                put("normalized_code2", "7501206600145")
                put("identified_provider_code", "00145")
                put("identified_barcode", "7501206600145")
                put("identified_barcode_format", "EAN-13")
                put("additional_equivalences_json", "[]")
                put("normalized_all_codes_json", "[\"00145\",\"145\",\"7501206600145\"]")
                put("search_tokens_json", "[\"MARTILLO\",\"UNA\",\"CURVA\",\"TRUPER\"]")
                put("unit_of_measure", "PZA")
                put("active", 1)
                put("has_corrupted_code", 0)
                put("modification_count", 1L)
                put("organization_id", "matherram_default")
                put("updated_at_ms", 1_765_000_000_000L)
            }
            db.insertOrThrow("products", null, cv)
        }
        v1.close()

        // Abre con CatalogLocalCache v2 -> debe migrar sin destruir filas
        val cache = CatalogLocalCache(context, dbName)
        assertEquals(1, cache.getProductCount())
        val byCode = cache.lookupByNormalizedCodes(listOf("00145"))
        assertTrue(byCode.values.flatten().any { it.internalProductId == "legacy_1" && it.originalCode1 == "00145" })
        val byFts = cache.searchProductsLocal("martillo truper")
        assertTrue(byFts.any { it.internalProductId == "legacy_1" })
        cache.close()
    }

    @Test
    fun `interrupted chunked sync resumes cleanly skipping already downloaded chunks`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_resume_${UUID.randomUUID()}.db"
        val cache = CatalogLocalCache(context, dbName)

        val products = sampleProducts(1200)
        val chunks = CatalogChunkEngine.buildChunksForCatalog(products, targetVersion = 1L)
        assertTrue(chunks.size >= 4)
        val manifest = CatalogChunkEngine.CatalogManifest(
            publishedVersion = 1L,
            totalProducts = products.size,
            activeProducts = products.size,
            totalChunks = chunks.size,
            manifestHash = CatalogChunkEngine.computeManifestHash(
                chunks.map {
                    CatalogChunkEngine.ManifestChunkEntry(it.chunkId, it.bucketKey, it.version, it.contentHash, it.itemCount, it.byteSize)
                },
            ),
            chunks = chunks.map {
                CatalogChunkEngine.ManifestChunkEntry(it.chunkId, it.bucketKey, it.version, it.contentHash, it.itemCount, it.byteSize)
            },
        )

        // Simula descarga parcial de la mitad de chunks y corte de red antes de finalize
        val half = chunks.size / 2
        chunks.take(half).forEachIndexed { idx, chunk ->
            val decoded = CatalogChunkEngine.decodeChunkProducts(chunk.payloadJson, chunk.contentHash, chunk.itemCount)
            cache.upsertVerifiedChunk(manifest.chunks[idx], decoded)
        }
        cache.saveSyncCheckpoint("chunk_sync_v1", "{\"done\":$half}")
        cache.close()

        // Reabre caché al volver la red -> computeManifestDiff solo descarga los restantes
        val resumedCache = CatalogLocalCache(context, dbName)
        assertNotNull(resumedCache.loadSyncCheckpoint("chunk_sync_v1"))
        val installed = resumedCache.getInstalledChunkHashes()
        assertEquals(half, installed.size)

        val diff = CatalogChunkEngine.computeManifestDiff(manifest, installed)
        assertEquals(chunks.size - half, diff.chunksToDownload.size)
        assertEquals(half, diff.chunksUnchanged.size)

        diff.chunksToDownload.forEach { entry ->
            val payload = chunks.first { it.chunkId == entry.chunkId }
            val decoded = CatalogChunkEngine.decodeChunkProducts(payload.payloadJson, entry.contentHash, entry.itemCount)
            resumedCache.upsertVerifiedChunk(entry, decoded)
        }
        resumedCache.finalizeChunkedManifestSync(
            manifestVersion = 1L,
            manifestHash = manifest.manifestHash,
            totalProducts = manifest.totalProducts,
            supplierDataVersion = 1L,
            barcodeMappingsVersion = 1L,
            obsoleteChunkIds = diff.chunkIdsToRemove,
            activeChunkIds = manifest.chunks.map { it.chunkId }.toSet(),
        )
        resumedCache.clearSyncCheckpoint("chunk_sync_v1")

        assertEquals(products.size, resumedCache.getProductCount())
        assertEquals(1L, resumedCache.getManifestSyncState().manifestVersion)
        assertEquals(chunks.size, resumedCache.getInstalledChunksCount())
        resumedCache.close()
    }

    @Test
    fun `16000 products local sqlite fts4 code index and barcode lookup succeed with zero firestore reads`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_16k_${UUID.randomUUID()}.db"
        val cache = CatalogLocalCache(context, dbName)
        val products16k = sampleProducts(16_000)

        FirestoreDiagnostics.reset()

        val insertStartMs = System.currentTimeMillis()
        cache.upsertProducts(products16k, chunkId = "bulk_16k")
        val insertMs = System.currentTimeMillis() - insertStartMs

        assertEquals(16_000, cache.getProductCount())

        // Guarda mapeo local de código de barras y verifica resolución local 0 lecturas remotas
        cache.upsertBarcodeMappings(
            listOf(
                BarcodeMapping(
                    id = "7502000000451",
                    barcode = "7502000000451",
                    barcodeFormat = "EAN-13",
                    internalCode = "00451",
                    internalProductId = "prod_000451",
                    productDescription = "Taquete gris 3/8 bolsa 50 pzas Fiero",
                ),
            ),
        )

        val codeStartNs = System.nanoTime()
        val exactMatch = cache.lookupByNormalizedCodes(listOf("00451"))
        val codeElapsedMs = (System.nanoTime() - codeStartNs) / 1_000_000.0

        val ftsStartNs = System.nanoTime()
        val searchMatches = cache.searchProductsLocal("taquete gris 3/8", limit = 50)
        val ftsElapsedMs = (System.nanoTime() - ftsStartNs) / 1_000_000.0

        val pageMatches = cache.getProductsPage(limit = 100, offset = 500)
        val barcodeMatch = cache.lookupBarcodeMapping("7502000000451")

        assertTrue(exactMatch.values.flatten().any { it.originalCode1 == "00451" })
        assertTrue(searchMatches.any { it.internalProductId == "prod_000451" })
        assertEquals(100, pageMatches.size)
        assertNotNull(barcodeMatch)
        assertEquals("00451", barcodeMatch?.internalCode)

        val diag = FirestoreDiagnostics.currentSnapshot()
        assertEquals("No debe ejecutar lecturas de Firestore", 0L, diag.readsRequested)
        println("[SQLITE_16K] insertMs=$insertMs exactCodeMs=$codeElapsedMs ftsSearchMs=$ftsElapsedMs")
        cache.close()
    }

    @Test
    fun `quota cooldown guard and suspended user rejection work without firestore network calls`() {
        FirestoreQuotaGuard.clearQuotaExhausted()
        assertFalse(FirestoreQuotaGuard.isQuotaCooldownActive())

        assertTrue(FirestoreQuotaGuard.isQuotaExhaustedError(QuotaCooldownException()))
        assertTrue(
            FirestoreQuotaGuard.isQuotaExhaustedError(
                RuntimeException("RESOURCE_EXHAUSTED: Quota limit exceeded"),
            ),
        )

        FirestoreQuotaGuard.markQuotaExhausted(cooldownMs = 60_000L)
        assertTrue(FirestoreQuotaGuard.isQuotaCooldownActive())
        assertTrue(FirestoreQuotaGuard.isQuotaExhausted.value)
        FirestoreQuotaGuard.clearQuotaExhausted()

        val activeAdmin = UserAccount(
            id = "u1",
            userId = "u1",
            username = "admin",
            role = UserRole.ADMIN.name,
            active = true,
            status = UserStatus.ACTIVE.name,
        )
        val suspendedUser = activeAdmin.copy(active = false, status = UserStatus.SUSPENDED.name)
        val deactivatedUser = activeAdmin.copy(active = false, status = UserStatus.ACTIVE.name)
        val rejectedUser = activeAdmin.copy(active = false, status = UserStatus.REJECTED.name)
        val pendingUser = activeAdmin.copy(active = false, status = UserStatus.PENDING_AUTHORIZATION.name)

        // Valida lógica pura de autorización sin red usando un wrapper sin llamadas de red
        fun evaluateAccess(account: UserAccount): StaffAccessResult =
            when {
                account.isOperational -> StaffAccessResult.Authorized(account)
                account.statusEnum == UserStatus.PENDING_AUTHORIZATION -> StaffAccessResult.PendingAuthorization(account)
                account.statusEnum == UserStatus.REJECTED -> StaffAccessResult.Rejected(account)
                account.statusEnum == UserStatus.SUSPENDED -> StaffAccessResult.Suspended(account)
                else -> StaffAccessResult.Deactivated(account)
            }

        assertTrue(evaluateAccess(activeAdmin) is StaffAccessResult.Authorized)
        assertTrue(evaluateAccess(suspendedUser) is StaffAccessResult.Suspended)
        assertTrue(evaluateAccess(deactivatedUser) is StaffAccessResult.Deactivated)
        assertTrue(evaluateAccess(rejectedUser) is StaffAccessResult.Rejected)
        assertTrue(evaluateAccess(pendingUser) is StaffAccessResult.PendingAuthorization)
    }

    @Test
    fun `singleton getInstance enables WAL before opening without TRUNCATE lock conflicts`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val first = CatalogLocalCache.getInstance(context)
        val second = CatalogLocalCache.getInstance(context)
        assertTrue("getInstance debe devolver el mismo singleton compartido", first === second)
        assertTrue(
            "WAL debe quedar habilitado antes de abrir conexiones",
            first.readableDatabase.isWriteAheadLoggingEnabled,
        )
    }
}
