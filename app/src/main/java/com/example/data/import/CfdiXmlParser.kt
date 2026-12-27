package com.example.data.import

import com.example.domain.model.ExtractedInvoiceDraft
import com.example.domain.model.ExtractedLineItemDraft
import com.example.domain.model.InvoiceSourceType
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.w3c.dom.NodeList
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.UUID
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.roundToInt

/**
 * Lector determinista de comprobantes fiscales CFDI XML (3.3 y 4.0).
 * Protegido contra ataques XXE (External Entities / DTDs deshabilitados).
 * Nunca utiliza ClaveProdServ del SAT como código de proveedor o SKU.
 */
object CfdiXmlParser {

    fun parseBytes(fileName: String, rawBytes: ByteArray): Result<ExtractedInvoiceDraft> {
        return try {
            if (rawBytes.isEmpty()) {
                return Result.failure(IllegalArgumentException("El archivo XML está vacío."))
            }
            if (rawBytes.size > 15 * 1024 * 1024) {
                return Result.failure(IllegalArgumentException("El archivo XML supera el límite de 15 MB."))
            }

            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
                isXIncludeAware = false
                isExpandEntityReferences = false
            }

            val document = factory.newDocumentBuilder().parse(ByteArrayInputStream(rawBytes))
            val root = document.documentElement
                ?: return Result.failure(IllegalArgumentException("El XML no contiene un nodo raíz válido."))

            if (!root.localName.equals("Comprobante", ignoreCase = true) &&
                !root.tagName.endsWith("Comprobante", ignoreCase = true)
            ) {
                return Result.failure(IllegalArgumentException("El documento XML no corresponde a un CFDI Comprobante válido."))
            }

            val serie = attrIgnoreCase(root, "Serie").ifBlank { null }
            val folioRaw = attrIgnoreCase(root, "Folio")
            val combinedFolio = listOfNotNull(serie, folioRaw.ifBlank { null }).joinToString("-").ifBlank {
                fileName.substringBeforeLast('.')
            }
            val fechaRaw = attrIgnoreCase(root, "Fecha").take(10)

            val emisor = findFirstElementByLocalName(root, "Emisor")
            val supplierRfc = emisor?.let { attrIgnoreCase(it, "Rfc") }?.uppercase()?.ifBlank { null }
            val supplierName = emisor?.let { attrIgnoreCase(it, "Nombre") }?.ifBlank {
                supplierRfc ?: "Proveedor CFDI"
            } ?: "Proveedor CFDI"

            val timbre = findFirstElementByLocalName(root, "TimbreFiscalDigital")
            val fiscalUuid = timbre?.let { attrIgnoreCase(it, "UUID") }?.uppercase()?.ifBlank { null }

            val conceptoNodes = findAllElementsByLocalName(root, "Concepto")
            if (conceptoNodes.isEmpty()) {
                return Result.failure(IllegalArgumentException("El CFDI XML no contiene conceptos de mercancía."))
            }

            val items = conceptoNodes.mapIndexed { idx, el ->
                val cantidadRaw = attrIgnoreCase(el, "Cantidad").trim()
                val qtyDouble = cantidadRaw.replace(",", "").toDoubleOrNull() ?: 0.0
                val roundedQty = qtyDouble.roundToInt().coerceAtLeast(1)
                val isFractional = kotlin.math.abs(qtyDouble - kotlin.math.floor(qtyDouble)) > 0.0001 || qtyDouble <= 0.0
                val expectedQty = if (isFractional) roundedQty else qtyDouble.toInt().coerceAtLeast(1)

                val unitPrice = attrIgnoreCase(el, "ValorUnitario").replace(",", "").toDoubleOrNull()
                val lineSubtotal = attrIgnoreCase(el, "Importe").replace(",", "").toDoubleOrNull()
                val lineDiscount = attrIgnoreCase(el, "Descuento").replace(",", "").toDoubleOrNull()
                val lineTax = findAllElementsByLocalName(el, "Traslado")
                    .mapNotNull { t -> attrIgnoreCase(t, "Importe").replace(",", "").toDoubleOrNull() }
                    .takeIf { it.isNotEmpty() }
                    ?.sum()

                val description = attrIgnoreCase(el, "Descripcion").trim().ifBlank { "Concepto sin descripción" }
                val noIdentificacion = attrIgnoreCase(el, "NoIdentificacion").trim()
                val claveProdServ = attrIgnoreCase(el, "ClaveProdServ").trim().ifBlank { null }
                val claveUnidad = attrIgnoreCase(el, "ClaveUnidad").trim().ifBlank { null }
                val unidad = attrIgnoreCase(el, "Unidad").trim().ifBlank { claveUnidad ?: "PZA" }

                val missingCode = noIdentificacion.isBlank()
                val descCandidates = extractCandidateCodesFromDescription(description, excludeCode = claveProdServ)
                val reason = buildList {
                    if (missingCode && descCandidates.isNotEmpty()) {
                        add("Sin NoIdentificacion XML; posibles códigos en descripción: ${descCandidates.joinToString(", ")}.")
                    } else if (missingCode) {
                        add("CFDI sin NoIdentificacion; relacionar con el catálogo maestro o descripción.")
                    }
                    if (isFractional) {
                        add("Cantidad fraccionaria en CFDI ($cantidadRaw $unidad): convierte a piezas o valida manualmente antes de confirmar.")
                    }
                }.joinToString(" ").ifBlank { null }

                ExtractedLineItemDraft(
                    tempId = UUID.randomUUID().toString(),
                    lineNumber = idx + 1,
                    sourcePage = 1,
                    productCode = noIdentificacion, // Nunca sustituir con ClaveProdServ
                    alternativeCodes = descCandidates,
                    satClaveProdServ = claveProdServ,
                    satClaveUnidad = claveUnidad,
                    description = description,
                    expectedQuantity = expectedQty,
                    originalQuantity = expectedQty,
                    decimalQuantity = if (qtyDouble > 0.0) qtyDouble else null,
                    originalQuantityText = cantidadRaw.ifBlank { null },
                    unitPrice = unitPrice,
                    lineSubtotal = lineSubtotal,
                    lineDiscount = lineDiscount,
                    lineTax = lineTax,
                    unitOfMeasure = unidad,
                    originalUnitOfMeasure = unidad,
                    doubtfulData = missingCode || isFractional,
                    doubtfulReason = reason,
                )
            }

            val sha256 = MessageDigest.getInstance("SHA-256").digest(rawBytes)
                .joinToString("") { "%02x".format(it) }

            Result.success(
                ExtractedInvoiceDraft(
                    folio = combinedFolio,
                    serie = serie,
                    supplierName = supplierName,
                    supplierRfc = supplierRfc,
                    invoiceDate = fechaRaw,
                    fiscalUuid = fiscalUuid,
                    sourceType = InvoiceSourceType.XML_CFDI,
                    fileSha256 = sha256,
                    pdfFileName = "",
                    xmlFileName = fileName,
                    localPdfPath = "",
                    pageCount = 1,
                    items = items,
                ),
            )
        } catch (e: Exception) {
            Result.failure(IllegalArgumentException("No se pudo interpretar el CFDI XML: ${e.message ?: "formato inválido"}"))
        }
    }

    private fun attrIgnoreCase(element: Element, name: String): String {
        val exact = element.getAttribute(name)
        if (!exact.isNullOrEmpty()) return exact
        val attrs = element.attributes
        for (i in 0 until attrs.length) {
            val item = attrs.item(i)
            val local = item.localName ?: item.nodeName
            if (local.equals(name, ignoreCase = true)) {
                return item.nodeValue.orEmpty()
            }
        }
        return ""
    }

    private fun findFirstElementByLocalName(root: Element, targetLocalName: String): Element? =
        findAllElementsByLocalName(root, targetLocalName).firstOrNull()

    private fun findAllElementsByLocalName(root: Element, targetLocalName: String): List<Element> {
        val results = mutableListOf<Element>()
        fun traverse(nodeList: NodeList) {
            for (i in 0 until nodeList.length) {
                val n = nodeList.item(i)
                if (n.nodeType == Node.ELEMENT_NODE && n is Element) {
                    val local = n.localName ?: n.tagName.substringAfter(':')
                    if (local.equals(targetLocalName, ignoreCase = true)) {
                        results.add(n)
                    }
                    if (n.hasChildNodes()) traverse(n.childNodes)
                }
            }
        }
        if (root.hasChildNodes()) traverse(root.childNodes)
        return results
    }

    internal fun extractCandidateCodesFromDescription(description: String, excludeCode: String? = null): List<String> {
        val satRegex = Regex("^\\d{8}$")
        return description.split(Regex("[\\s,;()\\[\\]]+"))
            .map { it.trim('-', '.', '/', ':') }
            .filter { token ->
                token.length in 3..32 &&
                    token != excludeCode &&
                    !satRegex.matches(token) &&
                    token.any { it.isDigit() } &&
                    (token.any { it.isLetter() } || token.length >= 5) &&
                    !Regex("^\\d+(?:MM|CM|ML|KG|OZ|HP|W|V|PZA|PZAS)$", RegexOption.IGNORE_CASE).matches(token)
            }
            .distinct()
            .take(6)
    }
}
