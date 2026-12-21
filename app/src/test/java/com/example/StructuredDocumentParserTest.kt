package com.example

import com.example.data.import.StructuredDocumentParser
import com.example.data.import.StructuredDocumentParser.PositionedToken
import com.example.domain.model.SupplierParsingRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StructuredDocumentParserTest {

    private fun rowTokens(
        page: Int,
        y: Float,
        cols: List<Pair<Float, String>>,
    ): List<PositionedToken> = cols.map { (x, text) ->
        PositionedToken(
            text = text,
            x = x,
            y = y,
            width = text.length * 5f,
            height = 10f,
            page = page,
        )
    }

    @Test
    fun `parses tabular coordinates separating qty from price discount and VAT while merging multiline descriptions and preserving leading zeros`() {
        val tokens = mutableListOf<PositionedToken>()
        tokens += rowTokens(1, 50f, listOf(40f to "FERRETERA TRUPER NORTE SA DE CV"))
        tokens += rowTokens(1, 65f, listOf(40f to "RFC: FTN900101AB1", 320f to "FOLIO: F-2026-881", 460f to "FECHA: 11/12/2026"))
        tokens += rowTokens(1, 80f, listOf(40f to "UUID: 123E4567-E89B-12D3-A456-426614174000"))

        // Encabezados de tabla
        tokens += rowTokens(
            1,
            120f,
            listOf(
                30f to "CANT",
                80f to "UNIDAD",
                140f to "CLAVE",
                220f to "DESCRIPCION",
                390f to "PRECIO",
                450f to "DESC",
                510f to "IMPORTE",
            ),
        )

        // Partida 1 (con ligero desfase Y de 2.5pt entre columnas + descripción en 2 líneas + ceros iniciales)
        tokens += rowTokens(
            1,
            140f,
            listOf(
                30f to "10",
                80f to "PZA",
                140f to "00145",
                220f to "MARTILLO UÑA RECTA",
                390f to "$125.50",
                450f to "0.00",
                510f to "$1,255.00",
            ),
        )
        tokens += PositionedToken("MANGO NOGAL 16 OZ", x = 220f, y = 152f, width = 90f, height = 9f, page = 1)

        // Partida 2 con ligera inclinación Y de 2pt
        tokens += PositionedToken("4", x = 30f, y = 172f, width = 10f, height = 10f, page = 1)
        tokens += PositionedToken("CAJA", x = 80f, y = 173.5f, width = 25f, height = 10f, page = 1)
        tokens += PositionedToken("LL-19M", x = 140f, y = 172.8f, width = 40f, height = 10f, page = 1)
        tokens += PositionedToken("LLAVE COMBINADA 19MM", x = 220f, y = 173f, width = 110f, height = 10f, page = 1)
        tokens += PositionedToken("450.00", x = 390f, y = 173.2f, width = 35f, height = 10f, page = 1)
        tokens += PositionedToken("1800.00", x = 510f, y = 173f, width = 40f, height = 10f, page = 1)

        // Totales que deben ignorarse
        tokens += rowTokens(1, 230f, listOf(380f to "SUBTOTAL", 510f to "$3,055.00"))
        tokens += rowTokens(1, 245f, listOf(380f to "IVA 16%", 510f to "$488.80"))
        tokens += rowTokens(1, 260f, listOf(380f to "TOTAL", 510f to "$3,543.80"))

        val out = StructuredDocumentParser.parseDocument(
            tokensByPage = mapOf(1 to tokens),
            fileName = "F-2026-881.pdf",
        )

        assertEquals("F-2026-881", out.header.folio)
        assertEquals("FTN900101AB1", out.header.supplierRfc)
        assertEquals("123E4567-E89B-12D3-A456-426614174000", out.header.fiscalUuid)
        assertEquals(2, out.items.size)

        val item1 = out.items[0]
        assertEquals("00145", item1.productCode)
        assertEquals(10, item1.expectedQuantity)
        assertEquals("PZA", item1.unitOfMeasure)
        assertTrue(item1.description.contains("MARTILLO UÑA RECTA"))
        assertTrue(item1.description.contains("MANGO NOGAL 16 OZ"))

        val item2 = out.items[1]
        assertEquals("LL-19M", item2.productCode)
        assertEquals(4, item2.expectedQuantity)
        assertEquals("CAJA", item2.unitOfMeasure)
    }

    @Test
    fun `rejects incompatible supplier template when header marker is absent and falls back to compatible version`() {
        val tokens = listOf(
            PositionedToken("PROVEEDOR INDUSTRIAL", 30f, 40f, 120f, 10f, 1),
            PositionedToken("RFC: PIN950505ZZ9", 30f, 55f, 100f, 10f, 1),
            PositionedToken("FOLIO: 7710", 250f, 55f, 60f, 10f, 1),
            PositionedToken("FECHA: 2026-12-11", 380f, 55f, 80f, 10f, 1),
            PositionedToken("CODIGO", 30f, 100f, 40f, 10f, 1),
            PositionedToken("CANTIDAD", 120f, 100f, 50f, 10f, 1),
            PositionedToken("DESCRIPCION", 200f, 100f, 80f, 10f, 1),
            PositionedToken("BROCA-14", 30f, 120f, 50f, 10f, 1),
            PositionedToken("6", 120f, 120f, 10f, 10f, 1),
            PositionedToken("BROCA ACERO ALTA VELOCIDAD 1/4", 200f, 120f, 140f, 10f, 1),
        )

        val mismatchedV1 = SupplierParsingRule(
            id = "rule_PIN950505ZZ9_v1",
            supplierRfc = "PIN950505ZZ9",
            supplierName = "PROVEEDOR INDUSTRIAL",
            templateId = "v1",
            formatVersion = 1L,
            headerMarkers = listOf("NO_PARTIDA_LEGACY"),
            codeColumnIndex = 3L,
        )
        val validV2 = SupplierParsingRule(
            id = "rule_PIN950505ZZ9_v2",
            supplierRfc = "PIN950505ZZ9",
            supplierName = "PROVEEDOR INDUSTRIAL",
            templateId = "v2",
            formatVersion = 2L,
            headerMarkers = listOf("CODIGO", "CANTIDAD"),
            codeColumnIndex = 0L,
            quantityColumnIndex = 1L,
            descriptionColumnIndex = 2L,
        )

        val out = StructuredDocumentParser.parseDocument(
            tokensByPage = mapOf(1 to tokens),
            fileName = "7710.pdf",
            knownSupplierRules = listOf(mismatchedV1, validV2),
        )

        assertNotNull(out.appliedRule)
        assertEquals("v2", out.appliedRule?.templateId)
        assertEquals(1, out.items.size)
        assertEquals("BROCA-14", out.items.first().productCode)
        assertEquals(6, out.items.first().expectedQuantity)

        // If only mismatched template exists, it should not apply blindly and should emit rejection reason
        val outOnlyMismatch = StructuredDocumentParser.parseDocument(
            tokensByPage = mapOf(1 to tokens),
            fileName = "7710.pdf",
            knownSupplierRules = listOf(mismatchedV1),
        )
        assertNull(outOnlyMismatch.appliedRule)
        assertNotNull(outOnlyMismatch.ruleRejectedReason)
    }
}
