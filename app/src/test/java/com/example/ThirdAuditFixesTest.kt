package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.example.data.import.SpreadsheetParser
import com.example.data.local.CATALOG_CACHE_DB_VERSION
import com.example.data.local.CatalogLocalCache
import com.example.data.remote.SupabaseErrorCategory
import com.example.data.remote.SupabaseException
import com.example.data.remote.SupabaseHttpClient
import com.example.data.repository.ProductCatalogRepository
import com.example.domain.catalog.CodeInterpreter
import com.example.domain.model.BackendCapabilities
import com.example.domain.model.ImportSourceFormat
import com.example.domain.model.MATHERRAM_ORG_ID
import com.example.domain.model.MasterProduct
import com.example.domain.model.ReceptionCalculator
import com.example.security.toUserFacingErrorMessage
import com.google.firebase.Timestamp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ThirdAuditFixesTest {

    private fun generateSyntheticImportCatalog(count: Int): Pair<List<MasterProduct>, SpreadsheetParser.ImportPreviewSummary> {
        val products = ArrayList<MasterProduct>(count)
        val previewRows = ArrayList<SpreadsheetParser.InterpretedImportRow>(count)
        for (i in 1..count) {
            val code1 = "%05d".format(i) // conserva ceros iniciales: 00001..16074
            val code2 = "750100%07d".format(i)
            val name = "PRODUCTO FERRETERO $i TRUPER"
            val prodId = "prod_imp_${code1}_$i"
            val interp = CodeInterpreter.interpretRowCodes(code1, code2)
            products.add(
                MasterProduct(
                    id = prodId,
                    internalProductId = prodId,
                    productName = name,
                    originalCode1 = code1,
                    originalCode2 = code2,
                    normalizedCode1 = interp.code1.normalizedValue,
                    normalizedCode2 = interp.code2.normalizedValue,
                    identifiedProviderCode = code1,
                    identifiedBarcode = code2,
                    identifiedBarcodeFormat = "EAN-13",
                    normalizedAllCodes = CodeInterpreter.buildSearchVariants(code1) + CodeInterpreter.buildSearchVariants(code2),
                    searchTokens = CodeInterpreter.buildSearchTokens(name, code1, code2),
                    unitOfMeasure = "PZA",
                    active = true,
                    syncVersion = 0L,
                    organizationId = MATHERRAM_ORG_ID,
                    updatedAt = Timestamp.now(),
                ),
            )
            previewRows.add(
                SpreadsheetParser.InterpretedImportRow(
                    sourceRowNumber = i + 1,
                    productName = name,
                    originalCode1 = code1,
                    originalCode2 = code2,
                    unitOfMeasure = "PZA",
                    interpretation = interp,
                    action = SpreadsheetParser.RowAction.NEW_PRODUCT,
                    matchedProductId = prodId,
                ),
            )
        }
        val summary = SpreadsheetParser.ImportPreviewSummary(
            rowsProcessed = count,
            validProducts = count,
            newProducts = count,
            existingProducts = 0,
            unchangedProducts = 0,
            duplicateRows = 0,
            conflictRows = 0,
            incompleteRows = 0,
            needsReviewRows = 0,
            items = previewRows,
        )
        return products to summary
    }

    @Test
    fun bulkCatalog16074_preservesLeadingZeros_computesImmutableSha256_andResumesFromInterruption() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_third_audit_16k_${System.nanoTime()}.db"
        val (products, summary) = generateSyntheticImportCatalog(16_074)
        val workbook = SpreadsheetParser.ParsedWorkbook(
            fileName = "catalogo_maestro_16074.xlsx",
            format = ImportSourceFormat.XLSX,
            sheets = emptyList(),
        )

        val shaA = ProductCatalogRepository.computeImportFileSha256(workbook, "Hoja1", summary, summary.items)
        val shaB = ProductCatalogRepository.computeImportFileSha256(workbook, "Hoja1", summary, summary.items)
        assertEquals("SHA-256 del archivo debe ser determinista", shaA, shaB)

        val alteredWorkbook = workbook.copy(fileName = "otro_catalogo.xlsx")
        val shaC = ProductCatalogRepository.computeImportFileSha256(alteredWorkbook, "Hoja1", summary, summary.items)
        assertNotEquals("Cambiar nombre del archivo debe cambiar SHA-256 de sesión", shaA, shaC)

        // Chunking a 400 filas produce 41 bloques (40x400 + 74)
        val chunks = products.chunked(400)
        assertEquals(41, chunks.size)
        assertEquals(16_074, chunks.sumOf { it.size })
        assertEquals("00001", chunks.first().first().originalCode1)
        assertEquals("00123", chunks.first()[122].originalCode1)

        val cache = CatalogLocalCache(context, dbName)
        try {
            // Fase 1: Simular avance hasta el bloque 17 (18 bloques confirmados) e interrupción
            val committedBeforeInterrupt = (0 until 18).toMutableList()
            for (idx in committedBeforeInterrupt) {
                cache.upsertProducts(chunks[idx].map { it.copy(syncVersion = (idx + 1).toLong()) })
            }
            assertEquals(18 * 400, cache.getProductCount())

            val pausedCheckpointJson = """
                {
                  "importSessionId": "sess_16074_test",
                  "fileName": "catalogo_maestro_16074.xlsx",
                  "sheetName": "Hoja1",
                  "fileFormat": "XLSX",
                  "fileSha256": "$shaA",
                  "totalRows": 16074,
                  "validRows": 16074,
                  "totalChunks": 41,
                  "committedChunks": 18,
                  "committedChunkIndices": [${committedBeforeInterrupt.joinToString(",")}],
                  "insertedCount": ${18 * 400},
                  "updatedCount": 0
                }
            """.trimIndent()
            cache.saveSyncCheckpoint("bulk_import_progress", pausedCheckpointJson)
            val loadedRaw = cache.loadSyncCheckpoint("bulk_import_progress")
            assertNotNull(loadedRaw)
            assertTrue(loadedRaw!!.contains("\"totalChunks\":41") || loadedRaw.contains("\"totalChunks\": 41"))

            // Fase 2: Reanudar saltando bloques ya confirmados + reintentar bloque 17 idempotente + completar 18..40
            val alreadyCommitted = committedBeforeInterrupt.toSet()
            val retryChunk17 = chunks[17].map { it.copy(syncVersion = 18L) }
            cache.upsertProducts(retryChunk17)
            for (idx in 0 until chunks.size) {
                if (idx !in alreadyCommitted) {
                    cache.upsertProducts(chunks[idx].map { it.copy(syncVersion = (idx + 1).toLong()) })
                }
            }
            cache.clearSyncCheckpoint("bulk_import_progress")
            assertNull(cache.loadSyncCheckpoint("bulk_import_progress"))

            // Verificar exactamente 16,074 productos sin duplicados y con ceros iniciales intactos
            assertEquals(16_074, cache.getProductCount())
            val foundMap = cache.lookupByNormalizedCodes(listOf("00123", "00001"))
            val found00123 = foundMap["00123"].orEmpty()
            val found00001 = foundMap["00001"].orEmpty()
            assertEquals(1, found00123.size)
            assertEquals("00123", found00123.first().originalCode1)
            assertEquals(1, found00001.size)
            assertEquals("00001", found00001.first().originalCode1)
        } finally {
            cache.close()
        }
    }

    @Test
    fun catalogLocalCache_monotonicSyncVersionPreventsStaleOverwrite_andV7UpgradePreservesData() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_monotonic_v7_${System.nanoTime()}.db"

        // Inicializar estructura completa y luego degradar la tabla products a esquema v6 (sin sync_version)
        // para validar una migración real no destructiva v6 -> v7 conservando todos los índices y FTS.
        val bootstrap = CatalogLocalCache(context, dbName)
        bootstrap.writableDatabase
        bootstrap.close()

        val dbFile = context.getDatabasePath(dbName)
        val legacyDb = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE)
        legacyDb.execSQL("DROP TABLE products")
        legacyDb.execSQL(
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
                updated_at_ms INTEGER NOT NULL,
                chunk_id TEXT NOT NULL DEFAULT '',
                bucket_key TEXT NOT NULL DEFAULT '',
                content_hash TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent(),
        )
        legacyDb.execSQL(
            """
            INSERT INTO products (
                internal_product_id, product_name, original_code1, original_code2,
                normalized_code1, normalized_code2, additional_equivalences_json,
                normalized_all_codes_json, search_tokens_json, unit_of_measure,
                active, has_corrupted_code, modification_count, organization_id, updated_at_ms
            ) VALUES (
                'prod_v6_legacy', 'PINZA DE CHOFER 8', '00890', '75000890',
                '00890', '75000890', '[]', '["00890","75000890"]', '["pinza","chofer"]', 'PZA',
                1, 0, 1, 'matherram', 1765000000000
            )
            """.trimIndent(),
        )
        legacyDb.version = 6
        legacyDb.close()

        assertEquals(7, CATALOG_CACHE_DB_VERSION)
        val cache = CatalogLocalCache(context, dbName)
        try {
            // Dato legado de v6 debe conservarse tras upgrade a v7
            assertEquals(1, cache.getProductCount())
            val upgraded = cache.getProductsByIds(listOf("prod_v6_legacy"))["prod_v6_legacy"]
            assertNotNull(upgraded)
            assertEquals("00890", upgraded!!.originalCode1)

            // Actualizar producto a syncVersion = 12
            val v12 = upgraded.copy(productName = "PINZA DE CHOFER 8 PRO V12", syncVersion = 12L)
            cache.upsertProducts(listOf(v12))
            assertEquals("PINZA DE CHOFER 8 PRO V12", cache.getProductsByIds(listOf("prod_v6_legacy"))["prod_v6_legacy"]?.productName)
            assertEquals(12L, cache.getProductsByIds(listOf("prod_v6_legacy"))["prod_v6_legacy"]?.syncVersion)

            // Respuesta tardía/obsoleta con syncVersion = 7 NO debe sobrescribir la v12
            val staleV7 = upgraded.copy(productName = "NOMBRE OBSOLETO V7", syncVersion = 7L)
            cache.upsertProducts(listOf(staleV7))
            val afterStale = cache.getProductsByIds(listOf("prod_v6_legacy"))["prod_v6_legacy"]!!
            assertEquals("PINZA DE CHOFER 8 PRO V12", afterStale.productName)
            assertEquals(12L, afterStale.syncVersion)

            // Respuesta más reciente con syncVersion = 15 SÍ debe aplicarse
            val newerV15 = upgraded.copy(productName = "PINZA DE CHOFER 8 ACTUALIZADA V15", syncVersion = 15L)
            cache.upsertProducts(listOf(newerV15))
            val afterNewer = cache.getProductsByIds(listOf("prod_v6_legacy"))["prod_v6_legacy"]!!
            assertEquals("PINZA DE CHOFER 8 ACTUALIZADA V15", afterNewer.productName)
            assertEquals(15L, afterNewer.syncVersion)
        } finally {
            cache.close()
        }
    }

    @Test
    fun capabilitiesAndErrorSanitizer_hideAllTechnicalJargon_andMapThirdAuditCodesCleanly() {
        val fullCaps = BackendCapabilities(
            schemaVersion = "202612250002",
            supportsDefinitiveShortage = true,
            supportsBackendCapabilities = true,
            supportsDualShaDuplicateCheck = true,
            supportsDeviceSyncHeartbeats = true,
            supportsFullIdempotency = true,
            supportsCanonicalAssociations = true,
            supportsCatalogDeltaKeyset = true,
            supportsChunkManifestImport = true,
            supportsCompactBatchResponse = true,
            supportsServerCompatibilityCheck = true,
            supportsAdminUnrecoverableDevice = true,
            supportsStrictEvidenceCategory = true,
        )
        assertTrue(fullCaps.isAudit20261225Ready)

        val ownershipErr = SupabaseHttpClient.mapHttpError(
            statusCode = 400,
            rawBody = """{"code":"P0001","message":"DEVICE_SESSION_OWNERSHIP_CONFLICT: La sesión pertenece a otro usuario."}""",
        )
        assertEquals("DEVICE_SESSION_OWNERSHIP_CONFLICT", ownershipErr.errorCode)
        val ownershipMsg = toUserFacingErrorMessage(ownershipErr, "Error de sesión")
        assertTrue(ownershipMsg.contains("otro empleado"))
        assertFalse(ownershipMsg.contains("P0001"))

        val importConflictErr = SupabaseException(
            httpStatus = 400,
            category = SupabaseErrorCategory.VERSION_CONFLICT,
            errorCode = "IMPORT_SESSION_CONFLICT",
            message = "IMPORT_SESSION_CONFLICT: archivo inconsistente",
        )
        val importMsg = toUserFacingErrorMessage(importConflictErr, "Error al importar")
        assertTrue(importMsg.contains("archivo original"))

        val evidenceConflictErr = SupabaseHttpClient.mapHttpError(
            statusCode = 400,
            rawBody = """{"code":"P0001","message":"EVIDENCE_ROW_CONFLICT: histórico"}""",
        )
        assertEquals("EVIDENCE_ROW_CONFLICT", evidenceConflictErr.errorCode)
        assertTrue(toUserFacingErrorMessage(evidenceConflictErr, "Error").contains("fotografía"))

        val leakedTechnicalErr = SupabaseException(
            httpStatus = 500,
            category = SupabaseErrorCategory.SERVER_BUSY,
            message = "Falta aplicar migración 202612250002 en PostgreSQL Supabase SQLite relation products PGRST202",
        )
        val safeFallback = toUserFacingErrorMessage(leakedTechnicalErr, "No se pudo completar la operación.")
        assertEquals("No se pudo completar la operación.", safeFallback)
        assertFalse(safeFallback.contains("PostgreSQL", ignoreCase = true))
        assertFalse(safeFallback.contains("Supabase", ignoreCase = true))
        assertFalse(safeFallback.contains("SQLite", ignoreCase = true))
        assertFalse(safeFallback.contains("20261225000", ignoreCase = true))

        val readiness = ReceptionCalculator.evaluateClosureReadiness(
            items = emptyList(),
            movements = emptyList(),
            participants = emptyList(),
            pendingUploadCount = 1,
            localDraftCountForInvoice = 0,
            activeLocksCount = 0,
            activeLotsCount = 0,
            pendingOfflineSyncCountForInvoice = 1,
        )
        assertFalse(readiness.canClose)
        assertTrue(readiness.blockingReasons.any { it.contains("Hay mercancía pendiente de sincronizar") })
    }
}
