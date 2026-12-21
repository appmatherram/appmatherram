package com.example.domain.catalog

import com.example.domain.model.CompatibilityEvaluation
import com.example.domain.model.CompatibilityStatus
import com.example.domain.model.MasterProduct
import com.example.domain.model.ProductAssociationStatus
import com.example.domain.model.SupplierProductMapping
import java.util.Locale

/**
 * Motor determinista de asociación y ranking entre partidas de factura y catálogo maestro MATHERRAM.
 * Delega la validación técnica de compatibilidad a [LocalProductComparator] (cero modelos generativos).
 */
object ProductMatcher {

    private val NON_INVENTORY_KEYWORDS = listOf(
        "FLETE", "ENVIO", "PAQUETERIA", "MANIOBRA", "SEGURO DE CARGA",
        "SERVICIO DE", "CARGO POR", "COMISION", "DESCUENTO FINANCIERO", "ANTICIPO",
    )

    private val STOP_WORDS = setOf(
        "de", "la", "el", "en", "con", "para", "por", "y", "a", "del", "las", "los",
        "un", "una", "unos", "tipo", "marca", "modelo", "mod", "uso", "std", "estandar",
    )

    fun looksNonInventoryConcept(description: String): Boolean {
        val norm = CodeInterpreter.stripAccents(description).uppercase(Locale.ROOT)
        return NON_INVENTORY_KEYWORDS.any { norm.contains(it) }
    }

    fun normalizeAndExpandWords(
        raw: String,
        customSynonyms: Map<String, String> = emptyMap(),
    ): List<String> = LocalProductComparator.normalizeAndExpandWords(raw, customSynonyms)

    fun extractSpecs(
        description: String,
        customSynonyms: Map<String, String> = emptyMap(),
    ): LocalProductComparator.ExtractedSpecs = LocalProductComparator.extractSpecs(description, customSynonyms)

    /**
     * Evalúa determinísticamente si un producto maestro del catálogo corresponde a la descripción facturada.
     */
    fun evaluateCompatibility(
        invoiceDescription: String,
        invoiceProviderCode: String?,
        masterProduct: MasterProduct,
        customSynonyms: Map<String, String> = emptyMap(),
    ): CompatibilityEvaluation = LocalProductComparator.evaluateCompatibility(
        invoiceDescription = invoiceDescription,
        invoiceProviderCode = invoiceProviderCode,
        masterProduct = masterProduct,
        customSynonyms = customSynonyms,
    )

    /**
     * Busca candidatos del catálogo maestro ordenados por relevancia sin requerir coincidencias literales exactas.
     */
    fun rankCandidates(
        query: String,
        candidates: List<MasterProduct>,
        limit: Int = 25,
        customSynonyms: Map<String, String> = emptyMap(),
    ): List<MasterProduct> {
        val normCodeQuery = CodeInterpreter.normalizeForSearch(query)
        val queryWords = normalizeAndExpandWords(query, customSynonyms)
            .filter { it.length >= 2 && it !in STOP_WORDS }
            .toSet()
        val queryCanonical = queryWords.joinToString(" ")

        return candidates
            .filter { it.active }
            .map { product ->
                var score = 0.0
                if (normCodeQuery.isNotEmpty() && normCodeQuery in product.normalizedAllCodes) score += 120.0
                if (normCodeQuery.isNotEmpty() && product.normalizedAllCodes.any { it.contains(normCodeQuery) }) score += 50.0
                val prodWords = normalizeAndExpandWords(product.productName, customSynonyms)
                    .filter { it.length >= 2 && it !in STOP_WORDS }
                    .toSet()
                val hits = queryWords.count { qw -> prodWords.any { pw -> pw == qw || pw.contains(qw) } }
                score += hits * 18.0
                if (queryCanonical.isNotEmpty() && prodWords.isNotEmpty()) {
                    val prodCanonical = prodWords.joinToString(" ")
                    val jw = LocalProductComparator.jaroWinklerSimilarity(queryCanonical, prodCanonical)
                    if (jw >= 0.72) score += jw * 12.0
                }
                product to score
            }
            .filter { it.second > 0.0 }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
    }

    data class AutoMatchDecision(
        val status: ProductAssociationStatus,
        val matchedProduct: MasterProduct? = null,
        val evaluation: CompatibilityEvaluation? = null,
        val matchedCodeUsed: String? = null,
        val note: String,
    )

    /**
     * Relación automática estricta:
     * 1. Jamás usa ClaveProdServ SAT como candidato.
     * 2. Verifica equivalencias confirmadas del proveedor primero.
     * 3. Si encuentra exactamente 1 producto compatible por código 1, código 2 o equivalencia -> AUTO_MATCHED.
     * 4. Si hay múltiples coincidencias -> DOUBTFUL_MATCH (jamás elige arbitrariamente).
     * 5. Si hay incompatibilidad clara -> INCOMPATIBLE.
     */
    fun evaluateAutomaticAssociation(
        invoiceDescription: String,
        candidateCodes: List<String>,
        supplierMapping: SupplierProductMapping?,
        catalogMatchesByCode: List<MasterProduct>,
        customSynonyms: Map<String, String> = emptyMap(),
    ): AutoMatchDecision {
        if (looksNonInventoryConcept(invoiceDescription)) {
            return AutoMatchDecision(
                status = ProductAssociationStatus.NON_INVENTORY,
                note = "Concepto administrativo/flete identificado; disponible para exclusión.",
            )
        }

        val activeProducts = catalogMatchesByCode.filter { it.active }.distinctBy { it.internalProductId }

        if (supplierMapping != null && supplierMapping.active) {
            val mappedProd = activeProducts.firstOrNull { it.internalProductId == supplierMapping.internalProductId }
            if (mappedProd != null) {
                val eval = evaluateCompatibility(
                    invoiceDescription = invoiceDescription,
                    invoiceProviderCode = candidateCodes.firstOrNull(),
                    masterProduct = mappedProd,
                    customSynonyms = customSynonyms,
                )
                return when (eval.status) {
                    CompatibilityStatus.COMPATIBLE -> AutoMatchDecision(
                        status = ProductAssociationStatus.AUTO_MATCHED,
                        matchedProduct = mappedProd,
                        evaluation = eval,
                        matchedCodeUsed = supplierMapping.providerCode,
                        note = "Relacionado por equivalencia verificada del proveedor.",
                    )
                    CompatibilityStatus.INCOMPATIBLE -> AutoMatchDecision(
                        status = ProductAssociationStatus.INCOMPATIBLE,
                        matchedProduct = mappedProd,
                        evaluation = eval,
                        note = "La equivalencia del proveedor difiere de la descripción: ${eval.justification}",
                    )
                    CompatibilityStatus.AMBIGUOUS -> AutoMatchDecision(
                        status = ProductAssociationStatus.DOUBTFUL_MATCH,
                        matchedProduct = mappedProd,
                        evaluation = eval,
                        note = eval.justification,
                    )
                }
            }
        }

        if (activeProducts.isEmpty()) {
            return AutoMatchDecision(
                status = ProductAssociationStatus.PENDING,
                note = "Sin coincidencia automática por código en el inventario maestro.",
            )
        }

        if (activeProducts.size > 1) {
            return AutoMatchDecision(
                status = ProductAssociationStatus.DOUBTFUL_MATCH,
                note = "Existen ${activeProducts.size} productos con este código; selecciona el correcto manualmente.",
            )
        }

        val single = activeProducts.first()
        val eval = evaluateCompatibility(
            invoiceDescription = invoiceDescription,
            invoiceProviderCode = candidateCodes.firstOrNull(),
            masterProduct = single,
            customSynonyms = customSynonyms,
        )
        return when (eval.status) {
            CompatibilityStatus.COMPATIBLE -> AutoMatchDecision(
                status = ProductAssociationStatus.AUTO_MATCHED,
                matchedProduct = single,
                evaluation = eval,
                matchedCodeUsed = candidateCodes.firstOrNull(),
                note = "Relacionado automáticamente (${eval.justification}).",
            )
            CompatibilityStatus.INCOMPATIBLE -> AutoMatchDecision(
                status = ProductAssociationStatus.INCOMPATIBLE,
                matchedProduct = single,
                evaluation = eval,
                note = "Incompatibilidad detectada: ${eval.justification}",
            )
            CompatibilityStatus.AMBIGUOUS -> AutoMatchDecision(
                status = ProductAssociationStatus.DOUBTFUL_MATCH,
                matchedProduct = single,
                evaluation = eval,
                note = eval.justification,
            )
        }
    }
}
