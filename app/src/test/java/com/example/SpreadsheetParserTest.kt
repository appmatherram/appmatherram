package com.example

import com.example.data.import.SpreadsheetParser
import com.example.domain.model.MasterProduct
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpreadsheetParserTest {

    @Test
    fun `csv import preserves leading zeros and flags scientific notation, duplicates, and conflicts`() {
        val csv = """
            Nombre,Codigo 1,Codigo 2,Unidad
            Martillo uña 16 oz,00451,7501206620168,PZA
            Desarmador plano 1/4,7.50121E+12,DES-01,PZA
            Repetido mismo archivo,00451,OTRO-1,PZA
            Conflicto catalogo,CONF-A,CONF-B,PZA
            Sin codigo fila,,
        """.trimIndent()

        val workbook = SpreadsheetParser.parseBytes("catalogo.csv", csv.toByteArray()).getOrThrow()
        assertEquals(1, workbook.sheets.size)
        val sheet = workbook.sheets.first()
        val mapping = SpreadsheetParser.suggestColumnMapping(sheet, 0)

        val prodA = MasterProduct(internalProductId = "pA", productName = "Prod A")
        val prodB = MasterProduct(internalProductId = "pB", productName = "Prod B")

        val summary = SpreadsheetParser.evaluateImportPreview(
            workbook = workbook,
            mapping = mapping,
            existingByNormalizedCode = mapOf(
                "CONF-A" to listOf(prodA),
                "CONF-B" to listOf(prodB),
            ),
        )

        assertEquals(5, summary.rowsProcessed)
        assertEquals(1, summary.newProducts)
        assertEquals(1, summary.needsReviewRows)
        assertEquals(1, summary.duplicateRows)
        assertEquals(1, summary.conflictRows)
        assertEquals(1, summary.incompleteRows)

        val validRow = summary.items.first { it.action == SpreadsheetParser.RowAction.NEW_PRODUCT }
        assertEquals("00451", validRow.originalCode1)
        assertTrue(summary.items.any { it.action == SpreadsheetParser.RowAction.NEEDS_REVIEW })
    }
}
