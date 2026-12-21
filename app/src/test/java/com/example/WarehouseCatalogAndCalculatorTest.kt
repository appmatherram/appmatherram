package com.example

import com.example.domain.catalog.WarehouseCatalog
import com.example.domain.model.InvoiceItem
import com.example.domain.model.ItemCountStatus
import com.example.domain.model.ParticipantStatus
import com.example.domain.model.PhysicalLotReservation
import com.example.domain.model.ReceptionCalculator
import com.example.domain.model.ReceptionMovement
import com.example.domain.model.ReceptionParticipant
import com.example.domain.model.WarehouseStorageAllocation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WarehouseCatalogAndCalculatorTest {

    @Test
    fun `warehouse catalog orders M1 to M1000 numerically and normalizes inputs`() {
        assertEquals(1000, WarehouseCatalog.allLocations.size)
        assertEquals("M1", WarehouseCatalog.allLocations.first().id)
        assertEquals("M2", WarehouseCatalog.allLocations[1].id)
        assertEquals("M10", WarehouseCatalog.allLocations[9].id)
        assertEquals("M100", WarehouseCatalog.allLocations[99].id)
        assertEquals("M1000", WarehouseCatalog.allLocations.last().id)

        assertEquals("M14", WarehouseCatalog.normalizeId("Bodega M14"))
        assertEquals("M14", WarehouseCatalog.normalizeId("14"))
        assertNull(WarehouseCatalog.normalizeId("M1001"))
        assertNull(WarehouseCatalog.normalizeId("M0"))

        val search = WarehouseCatalog.search("14", recentIds = listOf("M3"))
        assertEquals("M14", search.first().id)
    }

    @Test
    fun `movement validation skips photo when 100 percent is shelf and requires photo per warehouse when stored`() {
        val shelfOnly = ReceptionCalculator.validateMovementCapture(
            receivedQuantity = 10,
            shelfQuantity = 10,
            allocations = emptyList(),
            zeroExplicitlyConfirmed = false,
        )
        assertTrue(shelfOnly.isValid)
        assertEquals(0, shelfOnly.totalAllocatedToWarehouses)

        val missingPhoto = ReceptionCalculator.validateMovementCapture(
            receivedQuantity = 10,
            shelfQuantity = 2,
            allocations = listOf(
                ReceptionCalculator.MovementAllocationInput("M14", 8, hasEvidencePhoto = false),
            ),
            zeroExplicitlyConfirmed = false,
        )
        assertFalse(missingPhoto.isValid)

        val multiWarehouseValid = ReceptionCalculator.validateMovementCapture(
            receivedQuantity = 10,
            shelfQuantity = 2,
            allocations = listOf(
                ReceptionCalculator.MovementAllocationInput("M14", 5, "CAJA-1", hasEvidencePhoto = true),
                ReceptionCalculator.MovementAllocationInput("M220", 3, "CAJA-2", hasEvidencePhoto = true),
            ),
            zeroExplicitlyConfirmed = false,
        )
        assertTrue(multiWarehouseValid.isValid)
        assertEquals(8, multiWarehouseValid.totalAllocatedToWarehouses)
        assertEquals(2, multiWarehouseValid.normalizedAllocations.size)
    }

    @Test
    fun `partial movements from multiple employees aggregate without overwriting and keep partial state while open`() {
        val item = InvoiceItem(
            id = "itm_1",
            invoiceId = "inv_1",
            productCode = "MART-16",
            description = "Martillo",
            expectedQuantity = 20L,
            status = ItemCountStatus.PENDING.name,
        )
        val mv1 = ReceptionMovement(
            id = "mv1",
            itemId = "itm_1",
            receivedQuantity = 8L,
            shelfQuantity = 4L,
            warehouseQuantity = 4L,
            allocations = listOf(WarehouseStorageAllocation("M5", "Bodega M5", 4L)),
            employeeUid = "u1",
            employeeName = "Ana",
        )
        val openAgg = ReceptionCalculator.aggregateItemMovements(item, listOf(mv1), invoiceIsClosed = false)
        assertEquals(ItemCountStatus.PARTIAL, openAgg.status)
        assertTrue(openAgg.isPartialWhileOpen)
        assertFalse(openAgg.isDefinitiveShortage)

        val mv2 = ReceptionMovement(
            id = "mv2",
            itemId = "itm_1",
            receivedQuantity = 12L,
            shelfQuantity = 2L,
            warehouseQuantity = 10L,
            allocations = listOf(WarehouseStorageAllocation("M12", "Bodega M12", 10L)),
            employeeUid = "u2",
            employeeName = "Luis",
        )
        val completeAgg = ReceptionCalculator.aggregateItemMovements(item, listOf(mv1, mv2), invoiceIsClosed = false)
        assertEquals(ItemCountStatus.EXACT, completeAgg.status)
        assertEquals(20L, completeAgg.totalReceived)
        assertEquals(6L, completeAgg.totalShelf)
        assertEquals(14L, completeAgg.totalWarehouse)
        assertEquals(4L, completeAgg.warehouseBreakdown["M5"])
        assertEquals(10L, completeAgg.warehouseBreakdown["M12"])
    }

    @Test
    fun `closure readiness blocks active participants, pending uploads, locks, lots, and unreviewed items`() {
        val item = InvoiceItem(id = "itm_1", expectedQuantity = 5L)
        val activeParticipant = ReceptionParticipant(
            id = "p1",
            userId = "u1",
            displayName = "Carlos",
            status = ParticipantStatus.ACTIVE.name,
        )
        val blocked = ReceptionCalculator.evaluateClosureReadiness(
            items = listOf(item),
            movements = emptyList(),
            participants = listOf(activeParticipant),
            pendingUploadCount = 1,
            localDraftCountForInvoice = 1,
            activeLocksCount = 1,
            activeLotsCount = 1,
        )
        assertFalse(blocked.canClose)
        assertTrue(blocked.blockingReasons.size >= 5)

        val finishedParticipant = activeParticipant.copy(status = ParticipantStatus.FINISHED.name)
        val exactMove = ReceptionMovement(
            id = "mv_ok",
            itemId = "itm_1",
            receivedQuantity = 5L,
            shelfQuantity = 5L,
            warehouseQuantity = 0L,
            employeeUid = "u1",
            employeeName = "Carlos",
        )
        val ready = ReceptionCalculator.evaluateClosureReadiness(
            items = listOf(item),
            movements = listOf(exactMove),
            participants = listOf(finishedParticipant),
            pendingUploadCount = 0,
            localDraftCountForInvoice = 0,
            activeLocksCount = 0,
            activeLotsCount = 0,
        )
        assertTrue(ready.canClose)
        assertTrue(ready.blockingReasons.isEmpty())

        val blockedCorrectionAndMissingPhoto = ReceptionCalculator.evaluateClosureReadiness(
            items = listOf(item),
            movements = listOf(exactMove),
            participants = listOf(finishedParticipant),
            pendingUploadCount = 0,
            localDraftCountForInvoice = 0,
            activeLocksCount = 0,
            activeLotsCount = 0,
            openCorrectionRequestsCount = 1,
            movementsMissingEvidenceCount = 1,
        )
        assertFalse(blockedCorrectionAndMissingPhoto.canClose)
        assertEquals(2, blockedCorrectionAndMissingPhoto.blockingReasons.size)
    }
}
