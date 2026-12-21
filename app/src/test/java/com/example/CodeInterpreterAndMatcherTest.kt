package com.example

import com.example.domain.catalog.CodeInterpreter
import com.example.domain.catalog.ProductMatcher
import com.example.domain.model.CodeKind
import com.example.domain.model.CompatibilityStatus
import com.example.domain.model.MasterProduct
import com.example.domain.model.ProductAssociationStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeInterpreterAndMatcherTest {

    @Test
    fun `mod10 check digit distinguishes valid EAN13 from provider SKU and preserves leading zeros`() {
        // 7501206620164 -> Let's verify check digit: 7*1+5*3+0*1+1*3+2*1+0*3+6*1+6*3+2*1+0*3+1*1+6*3 = 7+15+0+3+2+0+6+18+2+0+1+18 = 72 -> check 8
        assertTrue(CodeInterpreter.verifyMod10CheckDigit("7501206620168"))
        assertFalse(CodeInterpreter.verifyMod10CheckDigit("7501206620164"))

        val preserved = CodeInterpreter.normalizeForSearch(" 00123-AB ")
        assertEquals("00123-AB", preserved)
        assertTrue(CodeInterpreter.buildSearchVariants("0012345").containsAll(listOf("0012345", "12345")))

        val rowInterp = CodeInterpreter.interpretRowCodes("7501206620168", "MOR-16")
        assertEquals("7501206620168", rowInterp.identifiedBarcode)
        assertEquals("MOR-16", rowInterp.identifiedProviderCode)
        assertFalse(rowInterp.ambiguous)
    }

    @Test
    fun `scientific notation corruption is detected deterministically`() {
        assertTrue(CodeInterpreter.isScientificNotationCorruption("7.50121E+12"))
        val interp = CodeInterpreter.interpretSingleCode("7.50121E+12")
        assertEquals(CodeKind.CORRUPTED_SCIENTIFIC, interp.kind)
        assertTrue(interp.isCorruptedScientific)
    }

    @Test
    fun `product matcher approves equivalent abbreviations and rejects different tools or sizes`() {
        val wrench19 = MasterProduct(
            internalProductId = "mp_1",
            productName = "Llave combinada acero cromo vanadio 19 mm Truper",
            originalCode1 = "LL-19M",
            originalCode2 = "7501206620168",
            normalizedAllCodes = listOf("LL-19M", "7501206620168"),
        )
        val okEval = ProductMatcher.evaluateCompatibility(
            invoiceDescription = "LLAV COMB 19MM TRUPER",
            invoiceProviderCode = "LL-19M",
            masterProduct = wrench19,
        )
        assertEquals(CompatibilityStatus.COMPATIBLE, okEval.status)

        val wrongSizeEval = ProductMatcher.evaluateCompatibility(
            invoiceDescription = "Llave combinada 18 mm Truper",
            invoiceProviderCode = "LL-19M",
            masterProduct = wrench19,
        )
        assertEquals(CompatibilityStatus.INCOMPATIBLE, wrongSizeEval.status)

        val wrongTypeEval = ProductMatcher.evaluateCompatibility(
            invoiceDescription = "Llave ajustable perico 19 mm Truper",
            invoiceProviderCode = "LL-19M",
            masterProduct = wrench19,
        )
        assertEquals(CompatibilityStatus.INCOMPATIBLE, wrongTypeEval.status)

        val freightDecision = ProductMatcher.evaluateAutomaticAssociation(
            invoiceDescription = "FLETE TERRESTRE ENVIO PAQUETERIA",
            candidateCodes = listOf("FLT-01"),
            supplierMapping = null,
            catalogMatchesByCode = emptyList(),
        )
        assertEquals(ProductAssociationStatus.NON_INVENTORY, freightDecision.status)
    }

    @Test
    fun `custom synonyms boost match and conflicting technical specs trigger incompatibility`() {
        val adjustableWrench = MasterProduct(
            internalProductId = "mp_perico_10",
            productName = "Llave ajustable cromo vanadio 10 pulg",
            originalCode1 = "PER-10",
            originalCode2 = "7501206600108",
            normalizedAllCodes = listOf("PER-10", "7501206600108"),
        )
        val synonymEval = ProductMatcher.evaluateCompatibility(
            invoiceDescription = "PERICO CROMO VANADIO 10 IN",
            invoiceProviderCode = "PER-10",
            masterProduct = adjustableWrench,
            customSynonyms = mapOf("PERICO" to "LLAVE AJUSTABLE", "IN" to "PULG"),
        )
        assertEquals(CompatibilityStatus.COMPATIBLE, synonymEval.status)
        assertTrue(synonymEval.lexicalSimilarity > 0.5)

        val drill110 = MasterProduct(
            internalProductId = "mp_rot_110",
            productName = "Rotomartillo 1/2 pulg 650W 110V",
            originalCode1 = "ROT-650",
        )
        val voltConflict = ProductMatcher.evaluateCompatibility(
            invoiceDescription = "Rotomartillo 1/2 pulg 650W 220V",
            invoiceProviderCode = "ROT-650",
            masterProduct = drill110,
        )
        assertEquals(CompatibilityStatus.INCOMPATIBLE, voltConflict.status)

        val ambiguousEval = ProductMatcher.evaluateCompatibility(
            invoiceDescription = "Llave combinada",
            invoiceProviderCode = "LL-19M",
            masterProduct = MasterProduct(
                internalProductId = "mp_1",
                productName = "Llave combinada 19 mm Truper",
                originalCode1 = "LL-19M",
            ),
        )
        assertEquals(CompatibilityStatus.AMBIGUOUS, ambiguousEval.status)
        assertTrue(ambiguousEval.recommendReview)
    }
}
