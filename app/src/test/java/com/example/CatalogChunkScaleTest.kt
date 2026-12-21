package com.example

import com.example.data.import.SpreadsheetParser
import com.example.domain.catalog.CatalogChunkEngine
import com.example.domain.catalog.CodeInterpreter
import com.example.domain.model.ImportSourceFormat
import com.example.domain.model.MasterProduct
import com.example.security.FIRESTORE_FREE_DAILY_READ_LIMIT
import com.example.security.FIRESTORE_FREE_DAILY_WRITE_LIMIT
import com.example.security.FIRESTORE_SAFE_DAILY_READ_BUDGET
import com.example.security.FIRESTORE_SAFE_DAILY_WRITE_BUDGET
import com.example.security.FirestoreDiagnostics
import com.google.firebase.Timestamp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Date

class CatalogChunkScaleTest {

    private fun buildSyntheticCatalog(count: Int): List<MasterProduct> {
        val uoms = listOf("PZA", "CAJA", "BOLSA", "TRAMO", "KG")
        val brands = listOf("TRUPER", "URREA", "PRETUL", "AUSTROMEX", "FIERO")
        return List(count) { idx ->
            val num = idx + 1
            val code1 = "%05d".format(num) // conserva ceros iniciales ej. 00001, 00451
            val eanBody = (750100000000L + num).toString() // 12 dígitos
            val eanCheck = computeEan13CheckDigit(eanBody)
            val code2 = "$eanBody$eanCheck" // EAN-13 válido de 13 dígitos
            val brand = brands[idx % brands.size]
            val uom = uoms[idx % uoms.size]
            val name = "Taquete expansivo de acero $brand medida ${num % 32 + 1}/8 bolsa $num"
            val id = "prod_%06d".format(num)
            val interp = CodeInterpreter.interpretRowCodes(code1, code2)
            MasterProduct(
                id = id,
                internalProductId = id,
                productName = name,
                originalCode1 = code1,
                originalCode2 = code2,
                normalizedCode1 = CodeInterpreter.normalizeForSearch(code1),
                normalizedCode2 = CodeInterpreter.normalizeForSearch(code2),
                identifiedProviderCode = interp.identifiedProviderCode ?: code1,
                identifiedBarcode = interp.identifiedBarcode ?: code2,
                identifiedBarcodeFormat = interp.identifiedBarcodeFormat ?: "EAN-13",
                additionalEquivalences = if (idx % 10 == 0) listOf("ALT-$num") else emptyList(),
                normalizedAllCodes = CodeInterpreter.buildSearchVariants(code1) + CodeInterpreter.buildSearchVariants(code2),
                searchTokens = CodeInterpreter.buildSearchTokens(name, code1, code2),
                unitOfMeasure = uom,
                supplierName = "PROVEEDOR $brand SA DE CV",
                active = true,
                modificationCount = 1L,
                updatedAt = Timestamp(Date(1_765_000_000_000L + idx)),
            )
        }
    }

    private fun computeEan13CheckDigit(body12: String): Int {
        var sum = 0
        var weight = 3
        for (i in body12.length - 1 downTo 0) {
            sum += body12[i].digitToInt() * weight
            weight = if (weight == 3) 1 else 3
        }
        return (10 - (sum % 10)) % 10
    }

    @Test
    fun `scale test builds valid bounded chunks across 16k 30k 50k and 100k products`() {
        val scales = listOf(16_000, 30_000, 50_000, 100_000)
        for (size in scales) {
            val catalog = buildSyntheticCatalog(size)
            val startNs = System.nanoTime()
            val chunks = CatalogChunkEngine.buildChunksForCatalog(
                products = catalog,
                targetVersion = 1L,
            )
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

            assertTrue("Chunks no debe estar vacío para $size productos", chunks.isNotEmpty())
            assertEquals("Suma de items en chunks debe igualar $size", size, chunks.sumOf { it.itemCount })

            val maxChunkBytes = chunks.maxOf { it.byteSize }
            val maxItemsInChunk = chunks.maxOf { it.itemCount }
            assertTrue(
                "Chunk excedió límite seguro (${maxChunkBytes}B > ${CatalogChunkEngine.HARD_MAX_PAYLOAD_BYTES}B) en $size",
                maxChunkBytes <= CatalogChunkEngine.HARD_MAX_PAYLOAD_BYTES,
            )
            assertTrue(
                "Chunk excedió máximo de productos ($maxItemsInChunk > ${CatalogChunkEngine.MAX_ITEMS_PER_CHUNK}) en $size",
                maxItemsInChunk <= CatalogChunkEngine.MAX_ITEMS_PER_CHUNK,
            )
            if (size >= 50_000) {
                assertTrue(
                    "Se esperaba subdivisión automática (_p0/_p1) en cubetas densas con $size productos",
                    chunks.any { it.bucketKey.contains("_p") },
                )
            }

            // Verifica decode round-trip en muestra representativa (primero, medio y último chunk)
            listOf(chunks.first(), chunks[chunks.size / 2], chunks.last()).forEach { chunk ->
                val decoded = CatalogChunkEngine.decodeChunkProducts(
                    payloadJson = chunk.payloadJson,
                    expectedContentHash = chunk.contentHash,
                    expectedItemCount = chunk.itemCount,
                )
                assertEquals(chunk.itemCount, decoded.size)
            }

            println("[SCALE] products=$size chunks=${chunks.size} maxBytes=$maxChunkBytes maxItems=$maxItemsInChunk buildMs=$elapsedMs")
        }
    }

    @Test
    fun `chunk integrity verification rejects tampered json or mismatched item count`() {
        val products = buildSyntheticCatalog(15)
        val chunk = CatalogChunkEngine.buildChunksForCatalog(products, targetVersion = 1L).first()

        // Round-trip válido conserva ceros iniciales
        val decoded = CatalogChunkEngine.decodeChunkProducts(
            payloadJson = chunk.payloadJson,
            expectedContentHash = chunk.contentHash,
            expectedItemCount = chunk.itemCount,
        )
        assertTrue(decoded.any { it.first.originalCode1 == "00001" })

        var hashFailed = false
        try {
            CatalogChunkEngine.decodeChunkProducts(
                payloadJson = chunk.payloadJson.replace("00001", "99999"),
                expectedContentHash = chunk.contentHash,
                expectedItemCount = chunk.itemCount,
            )
        } catch (_: IllegalStateException) {
            hashFailed = true
        }
        assertTrue("Debe fallar cuando cambia el hash SHA-256", hashFailed)

        var countFailed = false
        try {
            CatalogChunkEngine.decodeChunkProducts(
                payloadJson = chunk.payloadJson,
                expectedContentHash = chunk.contentHash,
                expectedItemCount = chunk.itemCount + 1,
            )
        } catch (_: IllegalStateException) {
            countFailed = true
        }
        assertTrue("Debe fallar cuando no coincide itemCount", countFailed)
    }

    @Test
    fun `incremental update for 1 product or 50 products out of 16k and 50k rebuilds only affected buckets`() {
        val catalog16k = buildSyntheticCatalog(16_000)
        val v1Chunks = CatalogChunkEngine.buildChunksForCatalog(catalog16k, targetVersion = 1L)
        val v1Manifest = CatalogChunkEngine.CatalogManifest(
            publishedVersion = 1L,
            totalProducts = catalog16k.size,
            activeProducts = catalog16k.size,
            totalChunks = v1Chunks.size,
            manifestHash = CatalogChunkEngine.computeManifestHash(v1Chunks.map { CatalogChunkEngine.ManifestChunkEntry(it.chunkId, it.bucketKey, it.version, it.contentHash, it.itemCount, it.byteSize) }),
            chunks = v1Chunks.map { CatalogChunkEngine.ManifestChunkEntry(it.chunkId, it.bucketKey, it.version, it.contentHash, it.itemCount, it.byteSize) },
        )

        val editedOne = catalog16k[450].copy(
            productName = "Taquete acero inoxidable actualizado",
            modificationCount = 2L,
        )
        val targetBucket = CatalogChunkEngine.bucketForProductId(editedOne.internalProductId)
        val (deltaPayloadsOne, v2Entries) = CatalogChunkEngine.buildIncrementalChunks(
            previousManifest = v1Manifest,
            changedOrNewProducts = listOf(editedOne),
            allProductsByBucketLookup = { buckets ->
                catalog16k.filter { CatalogChunkEngine.bucketForProductId(it.internalProductId) in buckets }
            },
            targetVersion = 2L,
        )

        assertTrue("Editar 1 producto solo debe reconstruir 1..2 sub-chunks de su cubeta", deltaPayloadsOne.size <= 2)
        assertTrue(deltaPayloadsOne.all { CatalogChunkEngine.baseBucketKey(it.bucketKey) == targetBucket })
        assertEquals(16_000, v2Entries.sumOf { it.itemCount })

        val v2Manifest = v1Manifest.copy(publishedVersion = 2L, totalChunks = v2Entries.size, chunks = v2Entries)
        val localHashesV1 = v1Manifest.chunks.associate { it.chunkId to it.contentHash }
        val diff = CatalogChunkEngine.computeManifestDiff(v2Manifest, localHashesV1)
        assertEquals(deltaPayloadsOne.size, diff.chunksToDownload.size)
        assertEquals(v1Chunks.size - deltaPayloadsOne.size, diff.chunksUnchanged.size)

        // Lote de 50 cambios en catálogo de 50,000 productos
        val catalog50k = buildSyntheticCatalog(50_000)
        val v50Chunks = CatalogChunkEngine.buildChunksForCatalog(catalog50k, targetVersion = 1L)
        val v50Entries = v50Chunks.map {
            CatalogChunkEngine.ManifestChunkEntry(it.chunkId, it.bucketKey, it.version, it.contentHash, it.itemCount, it.byteSize)
        }
        val v50Manifest = CatalogChunkEngine.CatalogManifest(
            publishedVersion = 1L,
            totalProducts = 50_000,
            activeProducts = 50_000,
            totalChunks = v50Entries.size,
            chunks = v50Entries,
        )
        val batch50 = (0 until 50).map { i ->
            val p = catalog50k[i * 1000]
            p.copy(productName = "${p.productName} EDITADO", modificationCount = 2L)
        }
        val (deltaPayloads50, v51Entries) = CatalogChunkEngine.buildIncrementalChunks(
            previousManifest = v50Manifest,
            changedOrNewProducts = batch50,
            allProductsByBucketLookup = { buckets ->
                catalog50k.filter { CatalogChunkEngine.bucketForProductId(it.internalProductId) in buckets }
            },
            targetVersion = 2L,
        )
        assertEquals(50_000, v51Entries.sumOf { it.itemCount })
        val affectedBaseBuckets = batch50.map { CatalogChunkEngine.bucketForProductId(it.internalProductId) }.toSet()
        assertTrue(deltaPayloads50.all { CatalogChunkEngine.baseBucketKey(it.bucketKey) in affectedBaseBuckets })
        assertTrue("Reconstrucción incremental debe ser muy menor al total (${deltaPayloads50.size} vs ${v50Chunks.size})", deltaPayloads50.size < v50Chunks.size)
    }

    @Test
    fun `differential reimport of identical 16k catalog detects 100 percent UNCHANGED and zero writes`() {
        val catalog16k = buildSyntheticCatalog(16_000)
        val existingByCode = mutableMapOf<String, MutableList<MasterProduct>>()
        catalog16k.forEach { p ->
            CodeInterpreter.buildSearchVariants(p.originalCode1).forEach { v ->
                existingByCode.getOrPut(v) { mutableListOf() }.add(p)
            }
            CodeInterpreter.buildSearchVariants(p.originalCode2).forEach { v ->
                existingByCode.getOrPut(v) { mutableListOf() }.add(p)
            }
        }
        val allIds = catalog16k.map { it.internalProductId }.toSet()

        // Reimportación idéntica
        val identicalRows = catalog16k.map { listOf(it.productName, it.originalCode1, it.originalCode2, it.unitOfMeasure) }
        val workbookIdentical = SpreadsheetParser.ParsedWorkbook(
            fileName = "catalogo_16k.csv",
            format = ImportSourceFormat.CSV,
            sheets = listOf(
                SpreadsheetParser.ParsedSheet(
                    name = "Catalogo",
                    headers = listOf("Descripción", "Clave1", "CodigoBarras", "Unidad"),
                    rows = identicalRows,
                    detectedHasHeaderRow = true,
                ),
            ),
        )
        val mapping = SpreadsheetParser.ColumnMapping(0, nameCol = 0, code1Col = 1, code2Col = 2, unitCol = 3, hasHeaderRow = true)
        val previewIdentical = SpreadsheetParser.evaluateImportPreview(
            workbook = workbookIdentical,
            mapping = mapping,
            existingByNormalizedCode = existingByCode,
            totalCatalogProductIds = allIds,
        )
        assertEquals(16_000, previewIdentical.rowsProcessed)
        assertEquals(16_000, previewIdentical.unchangedProducts)
        assertEquals(0, previewIdentical.existingProducts)
        assertEquals(0, previewIdentical.newProducts)

        // Modifica 2 filas existentes y agrega 3 productos nuevos
        val modifiedRows = identicalRows.toMutableList()
        modifiedRows[100] = listOf("Taquete modificado precio/desc", catalog16k[100].originalCode1, catalog16k[100].originalCode2, catalog16k[100].unitOfMeasure)
        modifiedRows[250] = listOf(catalog16k[250].productName, catalog16k[250].originalCode1, catalog16k[250].originalCode2, "CAJA")
        modifiedRows.add(listOf("Broca SDS Plus 1/4 Nueva", "BRC001", "7509990000011", "PZA"))
        modifiedRows.add(listOf("Broca SDS Plus 3/8 Nueva", "BRC002", "7509990000028", "PZA"))
        modifiedRows.add(listOf("Broca SDS Plus 1/2 Nueva", "BRC003", "7509990000035", "PZA"))

        val previewDelta = SpreadsheetParser.evaluateImportPreview(
            workbook = workbookIdentical.copy(
                sheets = listOf(workbookIdentical.sheets.first().copy(rows = modifiedRows)),
            ),
            mapping = mapping,
            existingByNormalizedCode = existingByCode,
            totalCatalogProductIds = allIds,
        )
        assertEquals(16_003, previewDelta.rowsProcessed)
        assertEquals(15_998, previewDelta.unchangedProducts)
        assertEquals(2, previewDelta.existingProducts)
        assertEquals(3, previewDelta.newProducts)
    }

    @Test
    fun `deactivating product preserves history id and triggers differential manifest change`() {
        val activeProd = buildSyntheticCatalog(1).first()
        val deactivatedProd = activeProd.copy(active = false, modificationCount = 2L)

        val activeHash = CatalogChunkEngine.computeProductContentHash(activeProd)
        val inactiveHash = CatalogChunkEngine.computeProductContentHash(deactivatedProd)
        assertNotEquals("Desactivar un producto debe cambiar su contentHash", activeHash, inactiveHash)
        assertEquals(activeProd.internalProductId, deactivatedProd.internalProductId)
    }

    @Test
    fun `firestore diagnostics daily multi-employee budget stays well below 35k reads and 14k writes`() {
        FirestoreDiagnostics.reset()

        // Simula migración única 16,000 productos: 16,000 lecturas paginadas + 130 chunks escritos + 1 manifest
        FirestoreDiagnostics.recordQueryRead("migrate_legacy_products", 16_000)
        FirestoreDiagnostics.recordBatchCommit("migrate_write_chunks", writeOps = 130)
        FirestoreDiagnostics.recordWrite("migrate_publish_manifest", 1)

        val afterMigration = FirestoreDiagnostics.currentSnapshot()
        assertTrue(afterMigration.readsRequested < FIRESTORE_FREE_DAILY_READ_LIMIT)
        assertTrue(afterMigration.writesRequested < FIRESTORE_FREE_DAILY_WRITE_LIMIT)

        // Día operativo normal con 5 empleados concurrentes y catálogo ya cacheado
        FirestoreDiagnostics.reset()
        repeat(5) {
            FirestoreDiagnostics.recordSingleGet("manifest_check", exists = true)
            FirestoreDiagnostics.recordManifestCheck()
            FirestoreDiagnostics.recordQueryRead("invoices_list", 25)
            FirestoreDiagnostics.recordQueryRead("open_invoice_items", 40)
            FirestoreDiagnostics.recordWrite("count_capture_upsert", 30)
            repeat(50) { FirestoreDiagnostics.recordLocalBarcodeScan() }
            repeat(20) { FirestoreDiagnostics.recordLocalSqliteSearch() }
        }
        val dailyOps = FirestoreDiagnostics.currentSnapshot()
        assertEquals(250L, dailyOps.localBarcodeScans)
        assertEquals(100L, dailyOps.localSqliteSearches)
        assertTrue(
            "Consumo diario multiempleado debe quedar muy por debajo del presupuesto seguro (${dailyOps.readsRequested} <= $FIRESTORE_SAFE_DAILY_READ_BUDGET)",
            dailyOps.readsRequested <= FIRESTORE_SAFE_DAILY_READ_BUDGET,
        )
        assertTrue(
            "Escrituras diarias deben quedar muy por debajo del presupuesto seguro (${dailyOps.writesRequested} <= $FIRESTORE_SAFE_DAILY_WRITE_BUDGET)",
            dailyOps.writesRequested <= FIRESTORE_SAFE_DAILY_WRITE_BUDGET,
        )
    }
}
