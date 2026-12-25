package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.CatalogLocalCache
import com.example.data.local.LocalPreferencesStore
import com.example.data.remote.SupabaseHttpClient
import com.example.data.sync.PendingSyncOp
import com.example.data.sync.SyncOpStatus
import com.example.data.sync.SyncOpType
import com.example.domain.catalog.ProductMatcher
import com.example.domain.model.BackendCapabilities
import com.example.domain.model.CompatibilityStatus
import com.example.domain.model.InvoiceItem
import com.example.domain.model.ItemCountStatus
import com.example.domain.model.LocalCountDraft
import com.example.domain.model.MATHERRAM_ORG_ID
import com.example.domain.model.MasterProduct
import com.example.domain.model.ProductAssociationStatus
import com.example.domain.model.ReceptionCalculator
import com.example.domain.model.ReceptionMovement
import com.example.domain.model.ReceptionParticipant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SecondAuditHardeningTest {

    @Test
    fun productAssociationStatus_mapsStrictlyToSixCanonicalStates() {
        assertEquals(ProductAssociationStatus.PENDING, ProductAssociationStatus.fromRaw(""))
        assertEquals(ProductAssociationStatus.AUTO_MATCHED, ProductAssociationStatus.fromRaw("AUTO_MATCHED"))
        assertEquals(ProductAssociationStatus.MANUAL_MATCHED, ProductAssociationStatus.fromRaw("MANUAL_MATCHED"))
        assertEquals(ProductAssociationStatus.MANUAL_MATCHED, ProductAssociationStatus.fromRaw("MANUALLY_ASSOCIATED"))
        assertEquals(ProductAssociationStatus.MANUAL_MATCHED, ProductAssociationStatus.fromRaw("MANUAL_OVERRIDE"))
        assertEquals(ProductAssociationStatus.DOUBTFUL_MATCH, ProductAssociationStatus.fromRaw("DOUBTFUL_MATCH"))
        assertEquals(ProductAssociationStatus.INCOMPATIBLE, ProductAssociationStatus.fromRaw("INCOMPATIBLE"))
        assertEquals(ProductAssociationStatus.INCOMPATIBLE, ProductAssociationStatus.fromRaw("INCOMPATIBLE_BLOCKED"))
        assertEquals(ProductAssociationStatus.INCOMPATIBLE, ProductAssociationStatus.fromRaw("INCOMPATIBLE_OVERRIDDEN"))
        assertEquals(ProductAssociationStatus.NON_INVENTORY, ProductAssociationStatus.fromRaw("NON_INVENTORY"))
        assertEquals(6, ProductAssociationStatus.entries.size)
    }

    @Test
    fun receptionCalculator_distinguishesPartialVsDefinitiveShortageExactOverageAndZero() {
        val baseItem = InvoiceItem(
            id = "item_1",
            invoiceId = "inv_1",
            lineNumber = 1,
            productCode = "00123",
            description = "DESARMADOR PLANO 1/4",
            expectedQuantity = 100L,
            status = ItemCountStatus.PARTIAL.name,
            organizationId = MATHERRAM_ORG_ID,
        )

        // 1. Open partial reception (95/100): must stay PARTIAL, NOT definitive shortage
        val partialMove = ReceptionMovement(
            id = "mov_1",
            operationId = "op_1",
            invoiceId = "inv_1",
            itemId = "item_1",
            receivedQuantity = 95L,
            shelfQuantity = 95L,
            warehouseQuantity = 0L,
            recordType = "PARTIAL_RECEPTION",
            status = "CONFIRMED",
        )
        val openPartialAgg = ReceptionCalculator.aggregateItemMovements(
            item = baseItem,
            movements = listOf(partialMove),
            invoiceIsClosed = false,
        )
        assertEquals(ItemCountStatus.PARTIAL, openPartialAgg.status)
        assertEquals(95L, openPartialAgg.totalReceived)
        assertEquals(-5L, openPartialAgg.difference)
        assertTrue(openPartialAgg.isPartialWhileOpen)
        assertFalse(openPartialAgg.isDefinitiveShortage)

        // 2. Explicit definitive shortage confirmation without inventing received quantity
        val shortageConfirmMove = ReceptionMovement(
            id = "mov_2",
            operationId = "op_2",
            invoiceId = "inv_1",
            itemId = "item_1",
            receivedQuantity = 0L,
            shelfQuantity = 0L,
            warehouseQuantity = 0L,
            recordType = "DEFINITIVE_SHORTAGE_CONFIRMATION",
            status = "CONFIRMED",
        )
        val definitiveAgg = ReceptionCalculator.aggregateItemMovements(
            item = baseItem.copy(status = ItemCountStatus.DISCREPANCY.name, difference = -5L),
            movements = listOf(partialMove, shortageConfirmMove),
            invoiceIsClosed = false,
        )
        assertEquals(ItemCountStatus.DISCREPANCY, definitiveAgg.status)
        assertEquals(95L, definitiveAgg.totalReceived)
        assertEquals(-5L, definitiveAgg.difference)
        assertTrue(definitiveAgg.isDefinitiveShortage)
        assertFalse(definitiveAgg.isPartialWhileOpen)

        // 3. Invoice totals track partial vs definitive shortage separately
        val openTotals = ReceptionCalculator.computeInvoiceTotals(
            items = listOf(baseItem),
            movements = listOf(partialMove),
            invoiceIsClosed = false,
        )
        assertEquals(1L, openTotals.partialCodes)
        assertEquals(0L, openTotals.definitiveShortageCodes)

        val finalizedTotals = ReceptionCalculator.computeInvoiceTotals(
            items = listOf(baseItem.copy(status = ItemCountStatus.DISCREPANCY.name, difference = -5L)),
            movements = listOf(partialMove, shortageConfirmMove),
            invoiceIsClosed = false,
        )
        assertEquals(0L, finalizedTotals.partialCodes)
        assertEquals(1L, finalizedTotals.definitiveShortageCodes)

        // 4. Exact completion (95 + 5 = 100)
        val exactMove = partialMove.copy(id = "mov_3", operationId = "op_3", receivedQuantity = 5L, shelfQuantity = 5L)
        val exactAgg = ReceptionCalculator.aggregateItemMovements(
            item = baseItem.copy(status = ItemCountStatus.EXACT.name, difference = 0L),
            movements = listOf(partialMove, exactMove),
            invoiceIsClosed = false,
        )
        assertEquals(ItemCountStatus.EXACT, exactAgg.status)
        assertEquals(0L, exactAgg.difference)
        assertFalse(exactAgg.isDefinitiveShortage)
        assertFalse(exactAgg.isPartialWhileOpen)

        // 5. Overage (105 / 100)
        val overageMove = partialMove.copy(id = "mov_4", operationId = "op_4", receivedQuantity = 105L, shelfQuantity = 105L)
        val overageAgg = ReceptionCalculator.aggregateItemMovements(
            item = baseItem.copy(status = ItemCountStatus.DISCREPANCY.name, difference = 5L),
            movements = listOf(overageMove),
            invoiceIsClosed = false,
        )
        assertEquals(ItemCountStatus.DISCREPANCY, overageAgg.status)
        assertEquals(5L, overageAgg.difference)
        assertFalse(overageAgg.isDefinitiveShortage)

        // 6. Zero pieces explicitly confirmed -> definitive shortage discrepancy
        val zeroMove = partialMove.copy(
            id = "mov_5",
            operationId = "op_5",
            receivedQuantity = 0L,
            shelfQuantity = 0L,
            recordType = "NO_ARRIVAL_CONFIRMATION",
        )
        val zeroAgg = ReceptionCalculator.aggregateItemMovements(
            item = baseItem.copy(status = ItemCountStatus.DISCREPANCY.name, zeroConfirmed = true, difference = -100L),
            movements = listOf(zeroMove),
            invoiceIsClosed = false,
        )
        assertEquals(ItemCountStatus.DISCREPANCY, zeroAgg.status)
        assertTrue(zeroAgg.isDefinitiveShortage)
    }

    @Test
    fun catalogLocalCache_conflictQueueTransitionsAndDraftMarkCompletePersistCleanly() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cache = CatalogLocalCache(context, "test_second_audit_${System.nanoTime()}.db")
        try {
            val op = PendingSyncOp(
                operationId = "op_conflict_1",
                invoiceId = "inv_c_1",
                itemId = "item_c_1",
                opType = SyncOpType.RECORD_MOVEMENT,
                payloadJson = """{"p_invoice_id":"inv_c_1","p_item_id":"item_c_1"}""",
                status = SyncOpStatus.PENDING,
            )
            cache.enqueuePendingSyncOp(op)
            cache.markPendingSyncConflict("op_conflict_1", "SESSION_LOCK_CONFLICT", "Bloqueado por otra sesión")

            val conflicts = cache.getConflictSyncOps()
            assertEquals(1, conflicts.size)
            assertEquals(SyncOpStatus.CONFLICT, conflicts.first().status)
            assertEquals("SESSION_LOCK_CONFLICT", conflicts.first().failureReasonCode)

            // Requeue restores PENDING status and removes from conflict list
            cache.requeueConflictSyncOp("op_conflict_1")
            assertEquals(0, cache.getConflictSyncOps().size)
            val requeued = cache.getPendingSyncOps().first { it.operationId == "op_conflict_1" }
            assertEquals(SyncOpStatus.PENDING, requeued.status)
            assertEquals(0, requeued.retryCount)

            // Discard removes completely
            cache.markPendingSyncConflict("op_conflict_1", "IDEMPOTENCY_CONFLICT", "Duplicado")
            cache.discardConflictSyncOp("op_conflict_1")
            assertEquals(0, cache.getPendingSyncOps().size)
        } finally {
            cache.close()
        }

        val prefs = LocalPreferencesStore(context)
        val draft = LocalCountDraft(
            invoiceId = "inv_draft_1",
            itemId = "item_draft_1",
            operationId = "op_draft_1",
            productCode = "00123",
            receivedQuantity = 95,
            shelfQuantity = 95,
            observations = "Faltan 5 piezas",
            pendingUpload = true,
            markComplete = true,
            savedAtEpochMs = System.currentTimeMillis(),
        )
        prefs.saveCountDraft(draft)
        val restored = prefs.observeCountDraft("inv_draft_1", "item_draft_1").first()
        assertTrue(restored != null)
        assertTrue(restored!!.markComplete)
        assertEquals("op_draft_1", restored.operationId)
        prefs.clearCountDraft("inv_draft_1", "item_draft_1")
    }

    @Test
    fun productMatcher_flagsIncompatibleMismatchesAndBackendCapabilitiesDefaultsSafe() {
        val product = MasterProduct(
            internalProductId = "prod_1",
            productName = "DISCO CORTE METAL 4 1/2 PULGADAS TRUPER",
            originalCode1 = "11520",
            originalCode2 = "7501206600001",
            normalizedCode1 = "11520",
            normalizedCode2 = "7501206600001",
            unitOfMeasure = "PZA",
            supplierName = "TRUPER",
            organizationId = MATHERRAM_ORG_ID,
        )
        val incompatible = ProductMatcher.evaluateCompatibility(
            invoiceDescription = "ROTOMARTILLO SDS PLUS 800W BOSCH",
            invoiceProviderCode = "99881",
            masterProduct = product,
        )
        assertEquals(CompatibilityStatus.INCOMPATIBLE, incompatible.status)
        assertTrue(incompatible.justification.isNotBlank())

        val defaultCaps = BackendCapabilities()
        assertFalse(defaultCaps.isAudit20261225Ready)
        assertTrue(
            BackendCapabilities(
                schemaVersion = "202612250001",
                supportsDefinitiveShortage = true,
                supportsBackendCapabilities = true,
                supportsDualShaDuplicateCheck = true,
                supportsDeviceSyncHeartbeats = true,
                supportsFullIdempotency = true,
                supportsCanonicalAssociations = true,
            ).isAudit20261225Ready,
        )

        val ex = SupabaseHttpClient.mapHttpError(
            statusCode = 400,
            rawBody = """{"code":"P0001","message":"SESSION_LOCK_CONFLICT: La partida está reservada por otro usuario."}""",
        )
        assertEquals("SESSION_LOCK_CONFLICT", ex.errorCode)
        val userMsg = com.example.security.toUserFacingErrorMessage(ex, "Error")
        assertFalse(userMsg.contains("P0001"))
        assertTrue(userMsg.contains("reservada"))

        // Closure readiness blocks if pending offline sync ops or active participants remain
        val report = ReceptionCalculator.evaluateClosureReadiness(
            items = emptyList(),
            movements = emptyList(),
            participants = listOf(ReceptionParticipant(id = "p1", userId = "u1", displayName = "Ana", status = "ACTIVE")),
            pendingUploadCount = 0,
            localDraftCountForInvoice = 0,
            activeLocksCount = 0,
            activeLotsCount = 0,
            pendingOfflineSyncCountForInvoice = 1,
        )
        assertFalse(report.canClose)
        assertTrue(report.blockingReasons.size >= 2)
    }
}
