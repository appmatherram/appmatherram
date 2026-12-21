package com.example

import com.example.domain.model.ExtractedLineItemDraft
import com.example.domain.model.InvoiceItem
import com.example.domain.model.ItemCountStatus
import com.example.domain.model.ReceptionCalculator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceptionCalculatorTest {

    @Test
    fun validatePhysicalCount_exactMatch_calculatesWarehouseAndExactStatus() {
        val result = ReceptionCalculator.validatePhysicalCount(
            expectedQuantity = 24,
            receivedQuantity = 24,
            shelfQuantity = 6,
            zeroExplicitlyConfirmed = false,
        )
        assertTrue(result.isValid)
        assertEquals(18, result.warehouseQuantity)
        assertEquals(0, result.difference)
        assertEquals(ItemCountStatus.EXACT, result.targetStatus)
        assertFalse(result.requiresZeroConfirmation)
    }

    @Test
    fun validatePhysicalCount_overage_marksDiscrepancyAndAllowsGreaterThanExpected() {
        val result = ReceptionCalculator.validatePhysicalCount(
            expectedQuantity = 10,
            receivedQuantity = 12,
            shelfQuantity = 4,
            zeroExplicitlyConfirmed = false,
        )
        assertTrue(result.isValid)
        assertEquals(8, result.warehouseQuantity)
        assertEquals(2, result.difference)
        assertEquals(ItemCountStatus.DISCREPANCY, result.targetStatus)
    }

    @Test
    fun validatePhysicalCount_shelfGreaterThanReceived_isRejected() {
        val result = ReceptionCalculator.validatePhysicalCount(
            expectedQuantity = 10,
            receivedQuantity = 5,
            shelfQuantity = 6,
            zeroExplicitlyConfirmed = false,
        )
        assertFalse(result.isValid)
        assertTrue(result.errorMessage?.contains("anaquel", ignoreCase = true) == true)
    }

    @Test
    fun validatePhysicalCount_zeroReceived_requiresExplicitConfirmation() {
        val unconfirmed = ReceptionCalculator.validatePhysicalCount(
            expectedQuantity = 8,
            receivedQuantity = 0,
            shelfQuantity = 0,
            zeroExplicitlyConfirmed = false,
        )
        assertFalse(unconfirmed.isValid)
        assertTrue(unconfirmed.requiresZeroConfirmation)

        val confirmed = ReceptionCalculator.validatePhysicalCount(
            expectedQuantity = 8,
            receivedQuantity = 0,
            shelfQuantity = 0,
            zeroExplicitlyConfirmed = true,
        )
        assertTrue(confirmed.isValid)
        assertEquals(0, confirmed.warehouseQuantity)
        assertEquals(-8, confirmed.difference)
        assertEquals(ItemCountStatus.DISCREPANCY, confirmed.targetStatus)
    }

    @Test
    fun computeInvoiceTotals_neverNetsShortagesAndOveragesAndSeparatesProgressFromAccuracy() {
        val items = listOf(
            InvoiceItem(
                id = "1",
                productCode = "00123",
                expectedQuantity = 10,
                status = ItemCountStatus.EXACT.name,
                receivedQuantity = 10,
                shelfQuantity = 4,
                warehouseQuantity = 6,
                countedByUid = "u1",
                countedByName = "Ana",
            ),
            InvoiceItem(
                id = "2",
                productCode = "00456",
                expectedQuantity = 10,
                status = ItemCountStatus.DISCREPANCY.name,
                receivedQuantity = 7, // -3 shortage
                shelfQuantity = 2,
                warehouseQuantity = 5,
                countedByUid = "u1",
                countedByName = "Ana",
            ),
            InvoiceItem(
                id = "3",
                productCode = "00789",
                expectedQuantity = 10,
                status = ItemCountStatus.DISCREPANCY.name,
                receivedQuantity = 13, // +3 overage (must NOT cancel the -3 shortage!)
                shelfQuantity = 3,
                warehouseQuantity = 10,
                countedByUid = "u2",
                countedByName = "Luis",
            ),
            InvoiceItem(
                id = "4",
                productCode = "00999",
                expectedQuantity = 20,
                status = ItemCountStatus.PENDING.name,
            ),
        )

        val openTotals = ReceptionCalculator.computeInvoiceTotals(items, invoiceIsClosed = false)
        assertEquals(1L, openTotals.partialCodes)
        assertEquals(0L, openTotals.definitiveShortageCodes)
        assertEquals(50.0, openTotals.accuracyPercent!!, 0.1)

        val totals = ReceptionCalculator.computeInvoiceTotals(items, invoiceIsClosed = true)
        assertEquals(4L, totals.totalCodes)
        assertEquals(50L, totals.totalExpectedPieces)
        assertEquals(3L, totals.reviewedCodes)
        assertEquals(1L, totals.correctCodes)
        assertEquals(1L, totals.shortageCodes)
        assertEquals(1L, totals.overageCodes)
        assertEquals(2L, totals.discrepancyCodes)
        assertEquals(1L, totals.pendingCodes)
        assertEquals(30L, totals.totalReceivedPieces)
        assertEquals(3L, totals.totalShortagePieces)
        assertEquals(3L, totals.totalOveragePieces)
        assertEquals(9L, totals.totalShelfPieces)
        assertEquals(21L, totals.totalWarehousePieces)
        assertEquals(75.0, totals.reviewProgressPercent, 0.01)
        assertEquals(33.33, totals.accuracyPercent!!, 0.1)
        assertEquals(listOf("u1", "u2"), totals.participantUids)
    }

    @Test
    fun computeInvoiceTotals_zeroReviewed_returnsNullAccuracy() {
        val items = listOf(
            InvoiceItem(id = "1", productCode = "A1", expectedQuantity = 5, status = ItemCountStatus.PENDING.name),
        )
        val totals = ReceptionCalculator.computeInvoiceTotals(items)
        assertEquals(0.0, totals.reviewProgressPercent, 0.01)
        assertNull(totals.accuracyPercent)
        assertEquals("No disponible", ReceptionCalculator.formatPercent(totals.accuracyPercent))
    }

    @Test
    fun duplicateLineAnalysisAndConsolidation_distinguishesSameUnitFromUnitConflicts() {
        val lines = listOf(
            ExtractedLineItemDraft(tempId = "t1", lineNumber = 1, sourcePage = 1, productCode = "00501", description = "Martillo 16oz", expectedQuantity = 6, unitOfMeasure = "PZA", doubtfulData = false, doubtfulReason = null),
            ExtractedLineItemDraft(tempId = "t2", lineNumber = 2, sourcePage = 1, productCode = "00501", description = "Martillo 16oz", expectedQuantity = 4, unitOfMeasure = "pza", doubtfulData = false, doubtfulReason = null),
            ExtractedLineItemDraft(tempId = "t3", lineNumber = 3, sourcePage = 2, productCode = "00802", description = "Tornillo 1/4", expectedQuantity = 100, unitOfMeasure = "PZA", doubtfulData = false, doubtfulReason = null),
            ExtractedLineItemDraft(tempId = "t4", lineNumber = 4, sourcePage = 2, productCode = "00802", description = "Tornillo 1/4", expectedQuantity = 2, unitOfMeasure = "CAJA", doubtfulData = false, doubtfulReason = null),
        )

        val analysis = ReceptionCalculator.analyzeDuplicateLines(lines)
        assertEquals(listOf("00501"), analysis.consolidatableCodeGroups)
        assertEquals(listOf("00802"), analysis.unitConflictCodes)

        val consolidated = ReceptionCalculator.consolidateSameUnitLines(lines)
        assertEquals(3, consolidated.size)
        val mergedHammer = consolidated.first { it.productCode == "00501" }
        assertEquals(10, mergedHammer.expectedQuantity)
        assertEquals(2, mergedHammer.consolidatedCount)
        // Unit conflict lines must remain separate
        assertEquals(2, consolidated.count { it.productCode == "00802" })
    }

    @Test
    fun validatePhysicalCount_rejectsNullOrNegativeQuantities() {
        val missingReceived = ReceptionCalculator.validatePhysicalCount(
            expectedQuantity = 5,
            receivedQuantity = null,
            shelfQuantity = 0,
            zeroExplicitlyConfirmed = false,
        )
        assertFalse(missingReceived.isValid)

        val negativeReceived = ReceptionCalculator.validatePhysicalCount(
            expectedQuantity = 5,
            receivedQuantity = -1,
            shelfQuantity = 0,
            zeroExplicitlyConfirmed = false,
        )
        assertFalse(negativeReceived.isValid)

        val negativeShelf = ReceptionCalculator.validatePhysicalCount(
            expectedQuantity = 5,
            receivedQuantity = 5,
            shelfQuantity = -2,
            zeroExplicitlyConfirmed = false,
        )
        assertFalse(negativeShelf.isValid)
    }

    @Test
    fun computeEmployeeContributions_groupsReviewedItemsByCounter() {
        val items = listOf(
            InvoiceItem(
                id = "1",
                productCode = "001",
                expectedQuantity = 10,
                status = ItemCountStatus.EXACT.name,
                receivedQuantity = 10,
                shelfQuantity = 4,
                warehouseQuantity = 6,
                countedByUid = "u1",
                countedByName = "Ana",
            ),
            InvoiceItem(
                id = "2",
                productCode = "002",
                expectedQuantity = 8,
                status = ItemCountStatus.DISCREPANCY.name,
                receivedQuantity = 6,
                shelfQuantity = 2,
                warehouseQuantity = 4,
                countedByUid = "u1",
                countedByName = "Ana",
            ),
            InvoiceItem(
                id = "3",
                productCode = "003",
                expectedQuantity = 5,
                status = ItemCountStatus.PENDING.name,
            ),
        )
        val contribs = ReceptionCalculator.computeEmployeeContributions(items)
        assertEquals(1, contribs.size)
        val ana = contribs.first()
        assertEquals("u1", ana.employeeUid)
        assertEquals("Ana", ana.employeeName)
        assertEquals(2, ana.codesCounted)
        assertEquals(1, ana.exactCodes)
        assertEquals(1, ana.discrepancyCodes)
        assertEquals(16L, ana.totalReceivedPieces)
        assertEquals(6L, ana.totalShelfPieces)
        assertEquals(10L, ana.totalWarehousePieces)
    }
}
