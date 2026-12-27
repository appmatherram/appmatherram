package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.CatalogLocalCache
import com.example.data.remote.SupabaseHttpClient
import com.example.data.remote.SupabaseMappers.toMasterProduct
import com.example.data.remote.SupabaseMappers.toSupabaseJson
import com.example.data.sync.PendingSyncOp
import com.example.data.sync.SUPABASE_FREE_DB_LIMIT_BYTES
import com.example.data.sync.StorageAlertThreshold
import com.example.data.sync.SyncOpStatus
import com.example.data.sync.SyncOpType
import com.example.data.sync.evaluateStorageThreshold
import com.example.domain.model.InvoiceItem
import com.example.domain.model.ItemCountStatus
import com.example.domain.model.MasterProduct
import com.example.domain.model.ParticipantStatus
import com.example.domain.model.ReceptionCalculator
import com.example.domain.model.ReceptionMovement
import com.example.domain.model.ReceptionParticipant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SupabaseDriveIntegrationTest {

    private fun newTestCache(): CatalogLocalCache {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        return CatalogLocalCache(ctx, "test_supabase_${UUID.randomUUID()}.db")
    }

    @Test
    fun pendingSyncOpsQueue_enqueuesCountsRetriesAndClearsCorrectly() {
        val cache = newTestCache()
        assertEquals(0, cache.getTotalPendingSyncCount())

        val op1 = PendingSyncOp(
            operationId = "op_1",
            invoiceId = "inv_100",
            itemId = "itm_1",
            opType = SyncOpType.RECORD_MOVEMENT,
            payloadJson = """{"received_quantity":10}""",
        )
        val op2 = PendingSyncOp(
            operationId = "op_2",
            invoiceId = "inv_100",
            itemId = "itm_2",
            opType = SyncOpType.UPLOAD_EVIDENCE_PHOTO,
            payloadJson = """{"local_path":"/tmp/a.jpg"}""",
        )
        val op3 = PendingSyncOp(
            operationId = "op_3",
            invoiceId = "inv_200",
            itemId = "itm_1",
            opType = SyncOpType.RECORD_MOVEMENT,
            payloadJson = """{"received_quantity":5}""",
        )

        cache.enqueuePendingSyncOp(op1)
        cache.enqueuePendingSyncOp(op2)
        cache.enqueuePendingSyncOp(op3)

        assertEquals(3, cache.getTotalPendingSyncCount())
        assertEquals(2, cache.getPendingSyncCountForInvoice("inv_100"))
        assertEquals(1, cache.getPendingSyncCountForInvoice("inv_200"))

        val nextRetry = System.currentTimeMillis() + 60_000L
        cache.markPendingSyncRetry("op_1", "Timeout temporal", nextRetry)
        val listed = cache.getPendingSyncOps(limit = 10)
        val updatedOp1 = listed.first { it.operationId == "op_1" }
        assertEquals(SyncOpStatus.FAILED, updatedOp1.status)
        assertEquals(1, updatedOp1.retryCount)
        assertEquals("Timeout temporal", updatedOp1.lastError)

        cache.markPendingSyncSuccess("op_1")
        assertEquals(2, cache.getTotalPendingSyncCount())
        assertEquals(1, cache.getPendingSyncCountForInvoice("inv_100"))

        cache.markPendingSyncSuccess("op_2")
        cache.markPendingSyncSuccess("op_3")
        assertEquals(0, cache.getTotalPendingSyncCount())
        assertEquals(0, cache.getPendingSyncCountForInvoice("inv_100"))
    }

    @Test
    fun driveFileCache_evictsLeastRecentlyUsedWhenExceedingLimit() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cache = newTestCache()
        val dir = File(ctx.cacheDir, "drive_test_${UUID.randomUUID()}").apply { mkdirs() }
        val f1 = File(dir, "old.jpg").apply { writeBytes(ByteArray(600)) }
        val f2 = File(dir, "mid.jpg").apply { writeBytes(ByteArray(600)) }
        val f3 = File(dir, "new.jpg").apply { writeBytes(ByteArray(600)) }

        cache.putDriveFileCache("k1", "drv_1", "sha_1", f1.absolutePath, "image/jpeg", 600L, maxCacheBytes = 1200L)
        Thread.sleep(5)
        cache.putDriveFileCache("k2", "drv_2", "sha_2", f2.absolutePath, "image/jpeg", 600L, maxCacheBytes = 1200L)
        Thread.sleep(5)
        // Touch k1 so k2 becomes the oldest
        assertNotNull(cache.getDriveFileCache("k1"))
        Thread.sleep(5)
        // Inserting k3 (total 1800 > 1200) must evict k2
        cache.putDriveFileCache("k3", "drv_3", "sha_3", f3.absolutePath, "image/jpeg", 600L, maxCacheBytes = 1200L)

        assertNotNull(cache.getDriveFileCache("k1"))
        assertNull(cache.getDriveFileCache("sha_2"))
        assertNotNull(cache.getDriveFileCache("k3"))
        dir.deleteRecursively()
    }

    @Test
    fun closureReadiness_blocksWhenOfflineSyncQueueHasPendingOpsForInvoice() {
        val items = listOf(
            InvoiceItem(
                id = "itm_1",
                invoiceId = "inv_1",
                productCode = "00451",
                description = "Taquete 3/8",
                expectedQuantity = 10,
                receivedQuantity = 10,
                shelfQuantity = 10,
                warehouseQuantity = 0,
                difference = 0,
                status = ItemCountStatus.EXACT.name,
            ),
        )
        val moves = listOf(
            ReceptionMovement(
                id = "mov_1",
                invoiceId = "inv_1",
                itemId = "itm_1",
                operationId = "op_done",
                receivedQuantity = 10,
                shelfQuantity = 10,
                warehouseQuantity = 0,
                employeeUid = "u1",
                employeeName = "Operador",
                status = "CONFIRMED",
            ),
        )
        val participants = listOf(
            ReceptionParticipant(
                userId = "u1",
                displayName = "Operador",
                status = ParticipantStatus.FINISHED.name,
            ),
        )

        val blocked = ReceptionCalculator.evaluateClosureReadiness(
            items = items,
            movements = moves,
            participants = participants,
            pendingUploadCount = 0,
            localDraftCountForInvoice = 0,
            activeLocksCount = 0,
            activeLotsCount = 0,
            pendingOfflineSyncCountForInvoice = 2,
        )
        assertFalse(blocked.canClose)
        assertTrue(blocked.blockingReasons.any { it.contains("pendiente de sincronizar", ignoreCase = true) })

        val ready = ReceptionCalculator.evaluateClosureReadiness(
            items = items,
            movements = moves,
            participants = participants,
            pendingUploadCount = 0,
            localDraftCountForInvoice = 0,
            activeLocksCount = 0,
            activeLotsCount = 0,
            pendingOfflineSyncCountForInvoice = 0,
        )
        assertTrue(ready.canClose)
        assertTrue(ready.blockingReasons.isEmpty())
    }

    @Test
    fun supabaseHttpErrorMapping_detectsPausedRateLimitAuthAndRls() {
        val paused540 = SupabaseHttpClient.mapHttpError(540, """{"message":"Project paused"}""")
        assertTrue(paused540.isServerPaused)
        assertEquals(540, paused540.httpStatus)

        val paused503 = SupabaseHttpClient.mapHttpError(503, "")
        assertTrue(paused503.isServerPaused)

        val rateLimited = SupabaseHttpClient.mapHttpError(429, """{"message":"Too many requests"}""")
        assertTrue(rateLimited.isRateLimited)

        val expired = SupabaseHttpClient.mapHttpError(401, """{"error_description":"JWT expired"}""")
        assertTrue(expired.isAuthExpired)
        assertTrue(expired.message.contains("sesión expiró", ignoreCase = true))
        assertFalse(expired.message.contains("JWT", ignoreCase = true))

        val forbidden = SupabaseHttpClient.mapHttpError(403, "")
        assertFalse(forbidden.isServerPaused)
        assertTrue(forbidden.message.contains("Acceso denegado"))
    }

    @Test
    fun storageThresholds_evaluateAt70_85_95Percent() {
        val limit = SUPABASE_FREE_DB_LIMIT_BYTES
        assertEquals(StorageAlertThreshold.NORMAL, evaluateStorageThreshold(0L, limit))
        assertEquals(StorageAlertThreshold.NORMAL, evaluateStorageThreshold((limit * 0.69).toLong(), limit))
        assertEquals(StorageAlertThreshold.WARNING_70, evaluateStorageThreshold((limit * 0.70).toLong(), limit))
        assertEquals(StorageAlertThreshold.HIGH_85, evaluateStorageThreshold((limit * 0.85).toLong(), limit))
        assertEquals(StorageAlertThreshold.CRITICAL_95, evaluateStorageThreshold((limit * 0.95).toLong(), limit))
    }

    @Test
    fun leadingZeroCodes_arePreservedAsTextInSqliteCatalogCache() {
        val cache = newTestCache()
        cache.upsertProducts(
            listOf(
                MasterProduct(
                    id = "prod_lz_1",
                    internalProductId = "prod_lz_1",
                    productName = "Rondana plana galvanizada 1/4",
                    originalCode1 = "000845",
                    originalCode2 = "0750123450001",
                    normalizedCode1 = "845",
                    normalizedCode2 = "750123450001",
                    normalizedAllCodes = listOf("000845", "845", "0750123450001"),
                    searchTokens = listOf("rondana", "plana", "galvanizada"),
                    unitOfMeasure = "PZA",
                    active = true,
                ),
            ),
        )
        val matches = cache.searchProductsLocal("000845", limit = 10)
        assertEquals(1, matches.size)
        assertEquals("000845", matches.first().originalCode1)
        assertEquals("0750123450001", matches.first().originalCode2)
    }

    @Test
    fun mapHttpError_handlesEmailRateLimitAndGoTrueMsg() {
        val emailRateLimit = SupabaseHttpClient.mapHttpError(
            429,
            """{"code":429,"error_code":"over_email_send_rate_limit","msg":"email rate limit exceeded"}""",
        )
        assertTrue(emailRateLimit.isRateLimited)
        assertTrue(emailRateLimit.message.contains("límite temporal"))

        val duplicateUser = SupabaseHttpClient.mapHttpError(
            422,
            """{"code":422,"error_code":"user_already_exists","msg":"User already registered"}""",
        )
        assertTrue(duplicateUser.message.contains("ya está registrado"))

        val providerDisabled = SupabaseHttpClient.mapHttpError(
            400,
            """{"code":400,"error_code":"email_provider_disabled","msg":"Email signups are disabled"}""",
        )
        assertTrue(providerDisabled.message.contains("deshabilitado temporalmente"))
    }

    @Test
    fun authorizedCorrection_supersedesPriorMovementSoClosureDoesNotRevertCounts() {
        val item = InvoiceItem(
            id = "itm_cor_1",
            invoiceId = "inv_cor_1",
            productCode = "1001",
            description = "Martillo 16oz",
            expectedQuantity = 10,
            receivedQuantity = 10,
            shelfQuantity = 4,
            warehouseQuantity = 6,
            difference = 0,
            status = ItemCountStatus.EXACT.name,
        )
        val supersededOriginal = ReceptionMovement(
            id = "mov_old",
            invoiceId = "inv_cor_1",
            itemId = "itm_cor_1",
            operationId = "op_old",
            receivedQuantity = 8,
            shelfQuantity = 8,
            warehouseQuantity = 0,
            employeeUid = "u1",
            employeeName = "Operador",
            status = "SUPERSEDED",
        )
        val authorizedCorrection = ReceptionMovement(
            id = "cor_1",
            invoiceId = "inv_cor_1",
            itemId = "itm_cor_1",
            operationId = "cor_1",
            receivedQuantity = 10,
            shelfQuantity = 4,
            warehouseQuantity = 6,
            employeeUid = "u1",
            employeeName = "Operador",
            recordType = "AUTHORIZED_CORRECTION",
            status = "CONFIRMED",
        )

        val agg = ReceptionCalculator.aggregateItemMovements(
            item = item,
            movements = listOf(supersededOriginal, authorizedCorrection),
            invoiceIsClosed = true,
        )
        assertEquals(ItemCountStatus.EXACT, agg.status)
        assertEquals(10L, agg.totalReceived)
        assertEquals(4L, agg.totalShelf)
        assertEquals(6L, agg.totalWarehouse)
        assertEquals(0L, agg.difference)
    }

    @Test
    fun supabaseMappers_omitSearchArraysInUploadAndReconstructLocallyOnRead() {
        val product = MasterProduct(
            id = "prod_compact_1",
            internalProductId = "prod_compact_1",
            productName = "Pinza de presión 10\"",
            originalCode1 = "00451",
            originalCode2 = "7501000200300",
            normalizedCode1 = "451",
            normalizedCode2 = "7501000200300",
            additionalEquivalences = listOf("PP-10"),
            normalizedAllCodes = listOf("00451", "451", "7501000200300", "PP-10"),
            searchTokens = listOf("pinza", "presion", "00451"),
            unitOfMeasure = "PZA",
            active = true,
        )
        val payload = product.toSupabaseJson()
        assertFalse(payload.has("normalized_all_codes"))
        assertFalse(payload.has("search_tokens"))

        val leanServerRow = JSONObject(payload.toString()).apply {
            put("normalized_all_codes", org.json.JSONArray())
            put("search_tokens", org.json.JSONArray())
        }
        val reconstructed = leanServerRow.toMasterProduct()
        assertTrue(reconstructed.normalizedAllCodes.contains("451"))
        assertTrue(reconstructed.normalizedAllCodes.contains("00451"))
        assertTrue(reconstructed.searchTokens.any { it.equals("PINZA", ignoreCase = true) })
    }

    @Test
    fun clearInvoiceLocalArtifacts_removesPendingOpsAndCachedDriveFiles() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cache = newTestCache()
        val dir = File(ctx.cacheDir, "inv_cleanup_${UUID.randomUUID()}").apply { mkdirs() }
        val cachedPdf = File(dir, "inv_clean.pdf").apply { writeBytes(ByteArray(256)) }

        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = "op_del_1",
                invoiceId = "inv_del",
                itemId = "itm_1",
                opType = SyncOpType.RECORD_MOVEMENT,
                payloadJson = "{}",
            ),
        )
        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = "op_keep_1",
                invoiceId = "inv_keep",
                itemId = "itm_1",
                opType = SyncOpType.RECORD_MOVEMENT,
                payloadJson = "{}",
            ),
        )
        cache.putDriveFileCache(
            fileKey = "drive://drv_pdf_1/inv_clean.pdf",
            driveFileId = "drv_pdf_1",
            sha256 = "sha_clean_1",
            localPath = cachedPdf.absolutePath,
            mimeType = "application/pdf",
            byteSize = 256L,
        )

        cache.clearInvoiceLocalArtifacts(
            invoiceId = "inv_del",
            storagePaths = listOf("drive://drv_pdf_1/inv_clean.pdf"),
        )

        assertEquals(0, cache.getPendingSyncCountForInvoice("inv_del"))
        assertEquals(1, cache.getPendingSyncCountForInvoice("inv_keep"))
        assertNull(cache.getDriveFileCache("drv_pdf_1"))
        assertFalse(cachedPdf.exists())
        dir.deleteRecursively()
    }

    @Test
    fun mapHttpError_detectsMissingSchemaPgrst202AndPostgres42883() {
        val pgrst202Keyset = SupabaseHttpClient.mapHttpError(
            404,
            """{"code":"PGRST202","details":"Searched for the function public.fn_get_catalog_delta_keyset","hint":null,"message":"Could not find the function public.fn_get_catalog_delta_keyset in the schema cache"}""",
        )
        assertTrue(pgrst202Keyset.isSchemaMissing)
        assertEquals(com.example.data.remote.SupabaseErrorCategory.SCHEMA_MISSING, pgrst202Keyset.category)
        assertTrue(pgrst202Keyset.message.contains("actualización del servidor", ignoreCase = true))
        assertFalse(pgrst202Keyset.message.contains("fn_get_catalog_delta_keyset"))
        assertFalse(pgrst202Keyset.message.contains("PGRST202"))

        val pg42883 = SupabaseHttpClient.mapHttpError(
            400,
            """{"code":"42883","message":"function public.fn_list_movements_page does not exist"}""",
        )
        assertTrue(pg42883.isSchemaMissing)
        assertEquals(com.example.data.remote.SupabaseErrorCategory.SCHEMA_MISSING, pg42883.category)

        val pg42703 = SupabaseHttpClient.mapHttpError(
            400,
            """{"code":"42703","message":"column parent_announcement_id does not exist"}""",
        )
        assertTrue(pg42703.isSchemaMissing)
    }
}
