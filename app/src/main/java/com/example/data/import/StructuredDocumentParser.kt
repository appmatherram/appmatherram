package com.example.data.import

import com.example.domain.catalog.CodeInterpreter
import com.example.domain.model.ExtractedLineItemDraft
import com.example.domain.model.SupplierParsingRule
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

/**
 * Motor determinista de reconstrucción tabular basado en coordenadas X/Y de página.
 * Procesa de forma unificada tokens de PDFBox (PDF digital) y cajas de ML Kit (PDF escaneado / cámara),
 * separando cantidades de precios/importes/IVA/descuentos, reconstruyendo descripciones multilínea,
 * aplicando plantillas versionadas por RFC y preservando ceros iniciales en códigos.
 */
object StructuredDocumentParser {

    private val SAT_8_DIGIT_REGEX = Regex("^\\d{8}$")
    private val RFC_REGEX = Regex("\\b([A-ZÑ&]{3,4}\\d{6}[A-Z0-9]{3})\\b")
    private val UUID_REGEX = Regex("\\b([0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12})\\b")
    private val CURRENCY_OR_MONEY_REGEX = Regex("^(?:\\$|MXN|USD)?\\s*-?\\d{1,3}(?:,\\d{3})*(?:\\.\\d{2,4})?$|^-?\\d+\\.\\d{2,4}$", RegexOption.IGNORE_CASE)
    private val STRICT_MONEY_DECIMALS_REGEX = Regex("^(?:\\$\\s*)?-?\\d{1,3}(?:,\\d{3})*\\.\\d{2,4}$|^\\$\\s*-?\\d+(?:\\.\\d{1,4})?$")
    private val INTEGER_QTY_REGEX = Regex("^\\d{1,6}(?:\\.0{1,4})?$")

    private val KNOWN_UNITS = setOf(
        "PZA", "PZAS", "PZ", "PIEZA", "PIEZAS", "CAJA", "CAJAS", "CJA", "JGO", "JUEGO",
        "PAQ", "PAQUETE", "BOL", "BOLSA", "BLIST", "BLISTER", "ROLLO", "KG", "KGM",
        "GR", "G", "LT", "L", "LITRO", "MT", "M", "MTR", "PAR", "KIT", "SET", "TUBO",
        "CUB", "CUBETA", "GAL", "BOT", "BOTE", "H87", "XBX", "XPK", "EA",
    )

    private val DEFAULT_IGNORED_PREFIXES = listOf(
        "SUBTOTAL", "SUB-TOTAL", "SUB TOTAL", "IVA", "I.V.A", "IEPS", "RETENCION",
        "ISR", "DESCUENTO", "TOTAL", "IMPORTE CON LETRA", "CANTIDAD CON LETRA",
        "SELLO DIGITAL", "SELLO DEL SAT", "CADENA ORIGINAL", "NO. DE SERIE",
        "CERTIFICADO", "METODO DE PAGO", "FORMA DE PAGO", "USO CFDI", "REGIMEN FISCAL",
        "MONEDA", "TIPO DE CAMBIO", "LUGAR DE EXPEDICION", "EXPEDIDO EN",
        "ESTE DOCUMENTO ES UNA REPRESENTACION", "PAGINA ", "HOJA ", "OBSERVACIONES GENERALES",
    )

    data class PositionedToken(
        val text: String,
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float,
        val page: Int,
    )

    data class CellToken(
        val text: String,
        val xStart: Float,
        val xEnd: Float,
        val y: Float,
        val height: Float,
    ) {
        val xCenter: Float get() = (xStart + xEnd) / 2f
    }

    data class DocumentRow(
        val page: Int,
        val y: Float,
        val cells: List<CellToken>,
        val rawLine: String,
    )

    data class ExtractedHeader(
        val folio: String = "",
        val serie: String? = null,
        val supplierName: String = "",
        val supplierRfc: String? = null,
        val invoiceDate: String = "",
        val fiscalUuid: String? = null,
    )

    data class VisualColumnPreviewRow(
        val page: Int,
        val y: Float,
        val cells: List<String>,
        val rawLine: String,
    )

    data class DocumentParseOutput(
        val header: ExtractedHeader,
        val items: List<ExtractedLineItemDraft>,
        val previewRows: List<VisualColumnPreviewRow>,
        val layoutSignature: String,
        val appliedRule: SupplierParsingRule?,
        val ruleRejectedReason: String?,
        val warnings: List<String>,
    )

    private enum class ColRole {
        QTY, UNIT, CODE, SAT_CODE, DESCRIPTION, PRICE, DISCOUNT, AMOUNT, UNKNOWN
    }

    fun parseDocument(
        tokensByPage: Map<Int, List<PositionedToken>>,
        fileName: String,
        knownSupplierRules: List<SupplierParsingRule> = emptyList(),
        overrideRule: SupplierParsingRule? = null,
    ): DocumentParseOutput {
        val rowsByPage = tokensByPage.entries
            .sortedBy { it.key }
            .associate { (pageNum, rawTokens) ->
                pageNum to buildRowsForPage(pageNum, rawTokens)
            }

        val allRows = rowsByPage.entries.sortedBy { it.key }.flatMap { it.value }
        val page1Rows = rowsByPage[1].orEmpty()
        val page1Text = page1Rows.joinToString("\n") { it.rawLine }
        val fullText = allRows.joinToString("\n") { it.rawLine }

        val header = extractHeader(page1Rows, page1Text, fullText, overrideRule)
        val previewRows = buildPreviewRows(allRows)

        // Seleccionar plantilla compatible por RFC (prioridad) o proveedor
        var ruleRejectedReason: String? = null
        val selectedRule: SupplierParsingRule? = if (overrideRule != null) {
            overrideRule
        } else {
            val candidates = findRuleCandidates(header.supplierRfc, header.supplierName, knownSupplierRules)
            var matched: SupplierParsingRule? = null
            for (rule in candidates) {
                val rejection = validateRuleCompatibility(rule, page1Text, previewRows)
                if (rejection == null) {
                    matched = rule
                    break
                } else if (ruleRejectedReason == null) {
                    ruleRejectedReason = rejection
                }
            }
            matched
        }

        // Si la plantilla seleccionada tiene folioMarker o dateFormatHint, re-extraer folio/fecha si faltaban
        val finalHeader = enrichHeaderWithRule(header, page1Text, selectedRule, fileName)

        // Parsear tabla por páginas usando columnas detectadas o plantilla válida
        val items = mutableListOf<ExtractedLineItemDraft>()
        val warnings = mutableListOf<String>()
        if (ruleRejectedReason != null) warnings.add(ruleRejectedReason)

        var runningLine = 1
        var persistentHeaderMap: Map<Int, Pair<ColRole, CellToken>>? = null

        rowsByPage.entries.sortedBy { it.key }.forEach { (pageNum, rows) ->
            val pageResult = parsePageRows(
                pageNum = pageNum,
                rows = rows,
                rule = selectedRule,
                inheritedHeader = persistentHeaderMap,
                startLineNumber = runningLine,
            )
            if (pageResult.headerMap != null) {
                persistentHeaderMap = pageResult.headerMap
            }
            items.addAll(pageResult.items)
            runningLine += pageResult.items.size
        }

        val maxCols = previewRows.maxOfOrNull { it.cells.size } ?: 0
        val sig = "cols=$maxCols|hdr=${persistentHeaderMap?.values?.joinToString(",") { it.first.name } ?: "AUTO"}"

        if (items.isEmpty()) {
            warnings.add("No se identificaron filas de productos automáticamente; utiliza el mapeo visual de columnas o agrega partidas manualmente.")
        }

        return DocumentParseOutput(
            header = finalHeader,
            items = items,
            previewRows = previewRows,
            layoutSignature = sig,
            appliedRule = selectedRule,
            ruleRejectedReason = ruleRejectedReason,
            warnings = warnings,
        )
    }

    internal fun buildRowsForPage(pageNum: Int, tokens: List<PositionedToken>): List<DocumentRow> {
        if (tokens.isEmpty()) return emptyList()
        val sortedHeights = tokens.map { it.height }.filter { it > 1f }.sorted()
        val medianH = sortedHeights.getOrNull(sortedHeights.size / 2) ?: 12f
        val yTolerance = maxOf(4f, medianH * 0.58f)

        // Paso 1: agrupación preliminar para estimar inclinación (skew) menor en páginas escaneadas
        val provisionalRows = clusterByY(tokens, yTolerance)
        val skewSlope = estimatePageSkewSlope(provisionalRows)
        val deskewedTokens = if (abs(skewSlope) in 0.004f..0.065f) {
            val midX = (tokens.minOf { it.x } + tokens.maxOf { it.x }) / 2f
            tokens.map { t -> t.copy(y = t.y - skewSlope * (t.x - midX)) }
        } else tokens

        // Paso 2: agrupación final en filas ordenadas de arriba a abajo
        val finalClusters = clusterByY(deskewedTokens, yTolerance)
        val colGapThreshold = maxOf(7.5f, medianH * 0.85f)

        return finalClusters.map { rowTokens ->
            val sortedX = rowTokens.sortedBy { it.x }
            val mergedCells = mutableListOf<CellToken>()
            sortedX.forEach { tok ->
                val cleanText = tok.text.trim()
                if (cleanText.isEmpty()) return@forEach
                val prev = mergedCells.lastOrNull()
                if (prev != null && (tok.x - prev.xEnd) <= colGapThreshold) {
                    val joiner = if ((tok.x - prev.xEnd) <= maxOf(1.2f, medianH * 0.14f) &&
                        !prev.text.endsWith(" ") && !cleanText.startsWith(" ")
                    ) "" else " "
                    mergedCells[mergedCells.lastIndex] = prev.copy(
                        text = (prev.text + joiner + cleanText).replace(Regex("\\s+"), " ").trim(),
                        xEnd = maxOf(prev.xEnd, tok.x + tok.width),
                    )
                } else {
                    mergedCells.add(
                        CellToken(
                            text = cleanText.replace(Regex("\\s+"), " "),
                            xStart = tok.x,
                            xEnd = tok.x + tok.width.coerceAtLeast(4f),
                            y = tok.y,
                            height = tok.height,
                        ),
                    )
                }
            }
            val rowY = mergedCells.map { it.y }.average().toFloat()
            val rawLine = mergedCells.joinToString("   ") { it.text }.trim()
            DocumentRow(page = pageNum, y = rowY, cells = mergedCells, rawLine = rawLine)
        }.filter { it.rawLine.isNotBlank() }
    }

    private fun clusterByY(tokens: List<PositionedToken>, toleranceY: Float): List<List<PositionedToken>> {
        val sorted = tokens.sortedBy { it.y }
        val clusters = mutableListOf<MutableList<PositionedToken>>()
        var currentAnchorY = Float.NaN
        for (tok in sorted) {
            if (currentAnchorY.isNaN() || abs(tok.y - currentAnchorY) > toleranceY) {
                clusters.add(mutableListOf(tok))
                currentAnchorY = tok.y
            } else {
                val cur = clusters.last()
                cur.add(tok)
                currentAnchorY = cur.map { it.y }.average().toFloat()
            }
        }
        return clusters
    }

    private fun estimatePageSkewSlope(rows: List<List<PositionedToken>>): Float {
        val slopes = mutableListOf<Float>()
        for (row in rows) {
            if (row.size < 3) continue
            val sorted = row.sortedBy { it.x }
            val left = sorted.first()
            val right = sorted.last()
            val dx = right.x - left.x
            if (dx >= 260f) {
                slopes.add((right.y - left.y) / dx)
            }
        }
        if (slopes.size < 3) return 0f
        val sorted = slopes.sorted()
        return sorted[sorted.size / 2]
    }

    private fun buildPreviewRows(allRows: List<DocumentRow>): List<VisualColumnPreviewRow> {
        val result = mutableListOf<VisualColumnPreviewRow>()
        for (row in allRows) {
            if (isIgnoredSummaryOrFooterLine(row.rawLine, emptyList())) continue
            if (row.cells.size >= 2 || row.rawLine.any { it.isDigit() }) {
                result.add(
                    VisualColumnPreviewRow(
                        page = row.page,
                        y = row.y,
                        cells = row.cells.map { it.text },
                        rawLine = row.rawLine,
                    ),
                )
            }
            if (result.size >= 40) break
        }
        return result
    }

    private fun extractHeader(
        page1Rows: List<DocumentRow>,
        page1Text: String,
        fullText: String,
        rule: SupplierParsingRule?,
    ): ExtractedHeader {
        val uuid = UUID_REGEX.find(fullText)?.groupValues?.get(1)?.uppercase(Locale.ROOT)

        // RFC del emisor (evita tomar el RFC del receptor / MATHERRAM si está etiquetado como Receptor)
        var supplierRfc: String? = null
        for (row in page1Rows) {
            val upper = row.rawLine.uppercase(Locale.ROOT)
            if (upper.contains("RECEPTOR") || upper.contains("MATHERRAM")) continue
            val rfcMatch = RFC_REGEX.find(upper)
            if (rfcMatch != null) {
                supplierRfc = rfcMatch.groupValues[1]
                break
            }
        }
        if (supplierRfc == null) {
            supplierRfc = RFC_REGEX.find(fullText.uppercase(Locale.ROOT))?.groupValues?.get(1)
        }

        val serie = Regex("(?:SERIE|SER\\.)\\s*[:#\\-]?\\s*([A-Z]{1,6})\\b", RegexOption.IGNORE_CASE)
            .find(page1Text)?.groupValues?.get(1)?.uppercase(Locale.ROOT)

        var folio = extractCommercialFolio(page1Text, rule?.folioMarker, uuid)
        if (folio.isBlank() && !serie.isNullOrBlank()) {
            val folioNum = Regex("(?:FOLIO|NO\\.?)\\s*[:#\\-]?\\s*(\\d{1,12})\\b", RegexOption.IGNORE_CASE)
                .find(page1Text)?.groupValues?.get(1)
            if (!folioNum.isNullOrBlank()) folio = "$serie-$folioNum"
        }

        val date = extractInvoiceDate(page1Text)
        val supplierName = extractSupplierName(page1Rows)

        return ExtractedHeader(
            folio = folio,
            serie = serie,
            supplierName = supplierName,
            supplierRfc = supplierRfc,
            invoiceDate = date,
            fiscalUuid = uuid,
        )
    }

    private fun enrichHeaderWithRule(
        base: ExtractedHeader,
        page1Text: String,
        rule: SupplierParsingRule?,
        fileName: String,
    ): ExtractedHeader {
        var folio = base.folio
        if (folio.isBlank() && rule?.folioMarker?.isNotBlank() == true) {
            val escaped = Regex.escape(rule.folioMarker.trim())
            folio = Regex("$escaped\\s*[:#\\-]?\\s*([A-Z0-9\\-]{2,28})", RegexOption.IGNORE_CASE)
                .find(page1Text)?.groupValues?.get(1)?.trim().orEmpty()
        }
        if (folio.isBlank()) {
            folio = fileName.substringBeforeLast('.').take(32)
        }
        val date = base.invoiceDate
        val supplierName = base.supplierName.ifBlank { rule?.supplierName.orEmpty() }
        return base.copy(
            folio = folio,
            supplierName = supplierName,
            invoiceDate = date,
        )
    }

    private fun extractCommercialFolio(text: String, customMarker: String?, fiscalUuid: String?): String {
        val candidates = mutableListOf<String>()
        if (!customMarker.isNullOrBlank()) {
            val esc = Regex.escape(customMarker.trim())
            Regex("$esc\\s*[:#\\-]?\\s*([A-Z0-9\\-]{2,28})", RegexOption.IGNORE_CASE)
                .findAll(text).forEach { candidates.add(it.groupValues[1]) }
        }
        val patterns = listOf(
            Regex("(?:SERIE\\s*[:#]?\\s*[A-Z]{1,6}\\s+)?(?:FOLIO\\s*(?:INTERNO|COMERCIAL)?|FACTURA\\s*(?:NO\\.?|NUM\\.?|#)?|REMISION\\s*(?:NO\\.?)?)\\s*[:#\\-]?\\s*([A-Z0-9][A-Z0-9\\-]{1,24})", RegexOption.IGNORE_CASE),
            Regex("\\bFOLIO\\s*[:#\\-]?\\s*([A-Z0-9\\-]{2,24})\\b", RegexOption.IGNORE_CASE),
        )
        patterns.forEach { pat ->
            pat.findAll(text).forEach { m ->
                val rawLine = text.substring(maxOf(0, m.range.first - 20), minOf(text.length, m.range.last + 25))
                if (!rawLine.uppercase(Locale.ROOT).contains("FOLIO FISCAL")) {
                    candidates.add(m.groupValues[1])
                }
            }
        }
        return candidates
            .map { it.trim('-', ':', ' ') }
            .firstOrNull { cand ->
                cand.length >= 2 &&
                    !UUID_REGEX.matches(cand) &&
                    (fiscalUuid == null || !fiscalUuid.startsWith(cand, ignoreCase = true)) &&
                    !cand.equals("FISCAL", ignoreCase = true) &&
                    !cand.equals("SAT", ignoreCase = true)
            }
            .orEmpty()
    }

    private fun extractInvoiceDate(text: String): String {
        val monthMap = mapOf(
            "ENE" to "01", "FEB" to "02", "MAR" to "03", "ABR" to "04",
            "MAY" to "05", "JUN" to "06", "JUL" to "07", "AGO" to "08",
            "SEP" to "09", "OCT" to "10", "NOV" to "11", "DIC" to "12",
        )
        Regex("(\\d{4}-\\d{2}-\\d{2})").find(text)?.let { return it.groupValues[1] }
        Regex("(\\d{2}[/-]\\d{2}[/-]\\d{4})").find(text)?.let { return it.groupValues[1].replace('-', '/') }
        Regex("(\\d{2})[/-]([A-Z]{3})[/-](\\d{4})", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            val mon = monthMap[m.groupValues[2].uppercase(Locale.ROOT)]
            if (mon != null) return "${m.groupValues[1]}/$mon/${m.groupValues[3]}"
        }
        return ""
    }

    private fun extractSupplierName(page1Rows: List<DocumentRow>): String {
        val corporateMarkers = listOf(
            "S.A.", "SA DE CV", "S.A. DE C.V.", "S DE RL", "S. DE R.L.", "FERRETER",
            "HERRAMIENT", "DISTRIBUIDOR", "COMERCIALIZADORA", "TRUPER", "URREA", "GRUPO ",
        )
        val skipTokens = setOf(
            "FACTURA", "CFDI", "COMPROBANTE", "FOLIO", "FECHA", "EMISION", "RECEPTOR",
            "MATHERRAM", "USO CFDI", "REGIMEN", "CANTIDAD", "DESCRIPCION", "IMPORTE",
        )
        val topRows = page1Rows.take(18)
        topRows.firstOrNull { row ->
            val upper = row.rawLine.uppercase(Locale.ROOT)
            !upper.contains("MATHERRAM") &&
                !upper.contains("RECEPTOR") &&
                corporateMarkers.any { upper.contains(it) }
        }?.let { return cleanSupplierCell(it) }

        return topRows
            .map { cleanSupplierCell(it) }
            .firstOrNull { cand ->
                val upper = cand.uppercase(Locale.ROOT)
                cand.length in 5..120 &&
                    skipTokens.none { upper.startsWith(it) || upper == it } &&
                    !RFC_REGEX.containsMatchIn(upper) &&
                    !UUID_REGEX.containsMatchIn(upper) &&
                    cand.count { it.isLetter() } >= 4
            }
            .orEmpty()
    }

    private fun cleanSupplierCell(row: DocumentRow): String {
        val candidate = row.cells.firstOrNull { cell ->
            val u = cell.text.uppercase(Locale.ROOT)
            cell.text.length >= 4 && !u.startsWith("RFC") && !u.startsWith("FOLIO") && !u.startsWith("FECHA")
        }?.text ?: row.rawLine
        return candidate
            .replace(Regex("\\bRFC\\s*[:\\-]?\\s*[A-ZÑ&]{3,4}\\d{6}[A-Z0-9]{3}\\b", RegexOption.IGNORE_CASE), "")
            .trim(' ', '-', ':', '|')
            .take(160)
    }

    private fun findRuleCandidates(
        rfc: String?,
        supplierName: String,
        rules: List<SupplierParsingRule>,
    ): List<SupplierParsingRule> {
        val activeRules = rules.filter { it.active }
        if (activeRules.isEmpty()) return emptyList()
        val byRfc = if (!rfc.isNullOrBlank()) {
            activeRules.filter { it.supplierRfc.equals(rfc, ignoreCase = true) }
        } else emptyList()
        if (byRfc.isNotEmpty()) {
            return byRfc.sortedByDescending { it.formatVersion }
        }
        val normName = CodeInterpreter.stripAccents(supplierName).uppercase(Locale.ROOT)
        if (normName.length >= 4) {
            return activeRules.filter {
                val rName = CodeInterpreter.stripAccents(it.supplierName).uppercase(Locale.ROOT)
                rName.length >= 4 && (normName.contains(rName) || rName.contains(normName))
            }.sortedByDescending { it.formatVersion }
        }
        return emptyList()
    }

    internal fun validateRuleCompatibility(
        rule: SupplierParsingRule,
        page1Text: String,
        previewRows: List<VisualColumnPreviewRow>,
    ): String? {
        if (rule.headerMarkers.isNotEmpty()) {
            val upper = CodeInterpreter.stripAccents(page1Text).uppercase(Locale.ROOT)
            val hits = rule.headerMarkers.count { marker ->
                val clean = CodeInterpreter.stripAccents(marker).uppercase(Locale.ROOT).trim()
                clean.isNotEmpty() && upper.contains(clean)
            }
            val needed = ((rule.headerMarkers.size + 1) / 2).coerceAtLeast(1)
            if (hits < needed) {
                return "La plantilla ${rule.templateId} (v${rule.formatVersion}) de ${rule.supplierRfc} no coincide con los encabezados del documento."
            }
        }
        val maxColNeeded = listOfNotNull(
            rule.codeColumnIndex?.toInt(),
            rule.quantityColumnIndex?.toInt(),
            rule.descriptionColumnIndex?.toInt(),
        ).maxOrNull()
        if (maxColNeeded != null && previewRows.isNotEmpty()) {
            val maxObservedCols = previewRows.maxOfOrNull { it.cells.size } ?: 0
            if (maxObservedCols <= maxColNeeded && maxColNeeded >= 2) {
                return "La plantilla ${rule.templateId} requiere columna #${maxColNeeded + 1}, pero el documento actual solo muestra $maxObservedCols columnas."
            }
        }
        return null
    }

    private data class PageParseResult(
        val items: List<ExtractedLineItemDraft>,
        val headerMap: Map<Int, Pair<ColRole, CellToken>>?,
    )

    private fun parsePageRows(
        pageNum: Int,
        rows: List<DocumentRow>,
        rule: SupplierParsingRule?,
        inheritedHeader: Map<Int, Pair<ColRole, CellToken>>?,
        startLineNumber: Int,
    ): PageParseResult {
        val headerDetection = detectTableHeader(rows)
        val effectiveHeader = headerDetection?.second ?: inheritedHeader
        val startIdx = if (headerDetection != null) headerDetection.first + 1 else 0

        val ignoredKeywords = (DEFAULT_IGNORED_PREFIXES + rule?.ignoredLineKeywords.orEmpty())
            .map { CodeInterpreter.stripAccents(it).uppercase(Locale.ROOT).trim() }
            .filter { it.isNotEmpty() }

        val items = mutableListOf<ExtractedLineItemDraft>()
        var lineNum = startLineNumber
        var reachedFooter = false

        val descMinX = effectiveHeader?.values?.firstOrNull { it.first == ColRole.DESCRIPTION }?.second?.xStart
        val descMaxX = effectiveHeader?.values?.firstOrNull { it.first == ColRole.DESCRIPTION }?.second?.xEnd

        for (i in startIdx until rows.size) {
            val row = rows[i]
            val raw = row.rawLine.trim()
            if (raw.isEmpty()) continue
            val upper = CodeInterpreter.stripAccents(raw).uppercase(Locale.ROOT)

            if (isTerminalFooterStart(upper)) {
                reachedFooter = true
                continue
            }
            if (reachedFooter && effectiveHeader == null) continue
            if (isIgnoredSummaryOrFooterLine(upper, ignoredKeywords)) continue
            if (detectTableHeader(listOf(row)) != null) continue

            // Reconstrucción de descripción multilínea cuando la fila actual es continuación pura de descripción
            val prevItem = items.lastOrNull()
            if (prevItem != null && isContinuationDescriptionRow(row, descMinX, descMaxX)) {
                val mergedDesc = "${prevItem.description} ${row.cells.joinToString(" ") { it.text }}".replace(Regex("\\s+"), " ").trim()
                val extraAlts = if (prevItem.productCode.isBlank()) {
                    extractCandidateCodesFromDescription(mergedDesc, excludeCode = prevItem.satClaveProdServ)
                } else prevItem.alternativeCodes
                items[items.lastIndex] = prevItem.copy(
                    description = mergedDesc.take(300),
                    alternativeCodes = (prevItem.alternativeCodes + extraAlts).distinct(),
                )
                continue
            }

            val parsedItem = when {
                rule != null && hasExplicitColumnMapping(rule) ->
                    parseRowWithExplicitColumns(pageNum, lineNum, row, rule)
                effectiveHeader != null ->
                    parseRowWithDetectedHeader(pageNum, lineNum, row, effectiveHeader, rule)
                else ->
                    parseRowHeuristic(pageNum, lineNum, row, rule)
            }

            if (parsedItem != null) {
                items.add(parsedItem)
                lineNum++
            }
        }

        return PageParseResult(items = items, headerMap = effectiveHeader)
    }

    private fun hasExplicitColumnMapping(rule: SupplierParsingRule): Boolean =
        rule.quantityColumnIndex != null || rule.descriptionColumnIndex != null || rule.codeColumnIndex != null

    private fun detectTableHeader(rows: List<DocumentRow>): Pair<Int, Map<Int, Pair<ColRole, CellToken>>>? {
        for (idx in rows.indices) {
            val row = rows[idx]
            val roleMap = linkedMapOf<Int, Pair<ColRole, CellToken>>()
            row.cells.forEachIndexed { colIdx, cell ->
                val role = classifyHeaderCell(cell.text)
                if (role != ColRole.UNKNOWN) {
                    roleMap[colIdx] = role to cell
                }
            }
            val roles = roleMap.values.map { it.first }.toSet()
            val hasDescOrCode = ColRole.DESCRIPTION in roles || ColRole.CODE in roles
            val hasQtyOrMoney = ColRole.QTY in roles || ColRole.AMOUNT in roles || ColRole.PRICE in roles
            if (roleMap.size >= 2 && hasDescOrCode && hasQtyOrMoney) {
                return idx to roleMap
            }
        }
        return null
    }

    private fun classifyHeaderCell(raw: String): ColRole {
        val u = CodeInterpreter.stripAccents(raw).uppercase(Locale.ROOT).trim()
        return when {
            u in listOf("CANT", "CANT.", "CANTIDAD", "QTY", "UNIDADES", "PIEZAS") ||
                u.startsWith("CANT") -> ColRole.QTY
            u in listOf("UNIDAD", "UNID", "U.M.", "UM", "CLAVE UNIDAD", "MEDIDA") -> ColRole.UNIT
            u.contains("CLAVE PROD") || u.contains("PROD SERV") || u == "SAT" || u == "CLAVE SAT" -> ColRole.SAT_CODE
            u in listOf("CODIGO", "COD.", "COD", "CLAVE", "SKU", "NO. IDENT", "NO IDENT", "ARTICULO", "PARTE") ||
                u.contains("IDENTIFICACION") -> ColRole.CODE
            u in listOf("DESCRIPCION", "CONCEPTO", "PRODUCTO", "ARTICULO / DESCRIPCION", "DETALLE") ||
                u.contains("DESCRIP") || u.contains("CONCEPTO") -> ColRole.DESCRIPTION
            u.contains("DESCUENTO") || u == "DESC." -> ColRole.DISCOUNT
            u.contains("PRECIO") || u == "P.U." || u == "P/U" || u == "VALOR UNIT" || u == "V. UNIT" -> ColRole.PRICE
            u.contains("IMPORTE") || u == "TOTAL" || u == "SUBTOTAL" || u == "MONTO" -> ColRole.AMOUNT
            else -> ColRole.UNKNOWN
        }
    }

    private fun parseRowWithExplicitColumns(
        pageNum: Int,
        lineNumber: Int,
        row: DocumentRow,
        rule: SupplierParsingRule,
    ): ExtractedLineItemDraft? {
        val cells = row.cells.map { it.text.trim() }
        if (cells.isEmpty()) return null

        val qtyStr = rule.quantityColumnIndex?.toInt()?.let { cells.getOrNull(it) }.orEmpty()
        val unitStr = rule.unitColumnIndex?.toInt()?.let { cells.getOrNull(it) }.orEmpty()
        var codeStr = rule.codeColumnIndex?.toInt()?.let { cells.getOrNull(it) }.orEmpty()
        val descStr = rule.descriptionColumnIndex?.toInt()?.let { cells.getOrNull(it) }
            ?: cells.filterIndexed { idx, _ ->
                idx != rule.quantityColumnIndex?.toInt() &&
                    idx != rule.unitColumnIndex?.toInt() &&
                    idx != rule.codeColumnIndex?.toInt()
            }.joinToString(" ")

        // Verificar que la celda elegida para cantidad no sea precio/importe monetario
        if (STRICT_MONEY_DECIMALS_REGEX.matches(qtyStr.trim()) || qtyStr.contains("$")) {
            return null
        }
        val parsedQty = parseSafeQuantity(qtyStr) ?: return null

        var satClave: String? = null
        if (SAT_8_DIGIT_REGEX.matches(codeStr)) {
            satClave = codeStr
            codeStr = ""
        }
        if (codeStr.isBlank()) {
            codeStr = extractRuleCodeFromDescription(descStr, rule).orEmpty()
        }
        val alts = extractCandidateCodesFromDescription(descStr, excludeCode = satClave)
            .filter { it != codeStr }

        val unit = normalizeUnit(unitStr)
        val doubtful = codeStr.isBlank() || parsedQty <= 0
        val doubtfulReason = when {
            codeStr.isBlank() && satClave != null ->
                "Solo se detectó clave SAT ($satClave); captura o relaciona el código comercial."
            codeStr.isBlank() -> "No se pudo identificar código comercial en esta fila."
            else -> null
        }

        return ExtractedLineItemDraft(
            tempId = UUID.randomUUID().toString(),
            lineNumber = lineNumber,
            sourcePage = pageNum,
            productCode = codeStr,
            alternativeCodes = alts,
            satClaveProdServ = satClave,
            description = descStr.trim().ifBlank { "Descripción pendiente" }.take(300),
            expectedQuantity = parsedQty.coerceAtLeast(1),
            originalQuantity = parsedQty.coerceAtLeast(1),
            unitOfMeasure = unit,
            originalUnitOfMeasure = unit,
            doubtfulData = doubtful,
            doubtfulReason = doubtfulReason,
        )
    }

    private fun parseRowWithDetectedHeader(
        pageNum: Int,
        lineNumber: Int,
        row: DocumentRow,
        headerMap: Map<Int, Pair<ColRole, CellToken>>,
        rule: SupplierParsingRule?,
    ): ExtractedLineItemDraft? {
        val headerCols = headerMap.values.toList()
        val bucketed = mutableMapOf<ColRole, MutableList<String>>()

        row.cells.forEach { cell ->
            val nearest = headerCols.minByOrNull { (_, hCell) -> abs(cell.xCenter - hCell.xCenter) }
            val role = nearest?.first ?: ColRole.UNKNOWN
            bucketed.getOrPut(role) { mutableListOf() }.add(cell.text.trim())
        }

        val qtyTokens = bucketed[ColRole.QTY].orEmpty()
        val rawQtyText = qtyTokens.firstOrNull { !isLikelyMoneyToken(it) }.orEmpty()
        var qty = parseSafeQuantity(rawQtyText)

        // Si en la columna cantidad no vino número limpio, no tomar precios/importes como cantidad
        val priceVal = bucketed[ColRole.PRICE]?.firstNotNullOfOrNull { parseMoneyDouble(it) }
        val amountVal = bucketed[ColRole.AMOUNT]?.firstNotNullOfOrNull { parseMoneyDouble(it) }

        if (qty == null && priceVal != null && amountVal != null && priceVal > 0.0) {
            // Verificar si alguna celda en bucket UNKNOWN tiene número entero compatible con qty * price ≈ amount
            val candidateNum = row.cells.firstNotNullOfOrNull { c ->
                if (isLikelyMoneyToken(c.text)) null else parseSafeQuantity(c.text)
            }
            if (candidateNum != null && abs(candidateNum * priceVal - amountVal) <= maxOf(1.0, amountVal * 0.03)) {
                qty = candidateNum
            }
        }

        if (qty == null || qty <= 0) return null

        var satCode = bucketed[ColRole.SAT_CODE]?.firstOrNull()?.trim()?.takeIf { SAT_8_DIGIT_REGEX.matches(it) }
        var prodCode = bucketed[ColRole.CODE]?.joinToString(" ")?.trim().orEmpty()
            .split(Regex("\\s+"))
            .firstOrNull { it.isNotBlank() }
            .orEmpty()

        if (SAT_8_DIGIT_REGEX.matches(prodCode)) {
            if (satCode == null) satCode = prodCode
            prodCode = ""
        }

        val descText = bucketed[ColRole.DESCRIPTION]?.joinToString(" ")?.trim()
            ?: row.cells.filter { c ->
                val text = c.text.trim()
                text != rawQtyText && text != prodCode && text != satCode && !isLikelyMoneyToken(text)
            }.joinToString(" ").trim()

        if (descText.isBlank()) return null

        if (prodCode.isBlank()) {
            prodCode = extractRuleCodeFromDescription(descText, rule).orEmpty()
        }

        val unitText = bucketed[ColRole.UNIT]?.firstOrNull().orEmpty()
        val unit = normalizeUnit(unitText)
        val altCodes = extractCandidateCodesFromDescription(descText, excludeCode = satCode)
            .filter { it != prodCode }

        var doubtful = false
        val doubtfulNotes = mutableListOf<String>()
        if (prodCode.isBlank()) {
            doubtful = true
            doubtfulNotes.add(
                if (satCode != null) "Solo se detectó clave fiscal SAT ($satCode); asigna el código comercial."
                else "Partida sin código comercial claro; verificar contra catálogo.",
            )
        }
        // Validación de consistencia qty * precio ≈ importe
        if (priceVal != null && amountVal != null && priceVal > 0.0 && amountVal > 0.0) {
            val expectedTotal = qty * priceVal
            if (abs(expectedTotal - amountVal) > maxOf(2.0, amountVal * 0.15)) {
                // Posible descuento o ambigüedad; marcar duda solo si no hay columna descuento explícita
                if (bucketed[ColRole.DISCOUNT].isNullOrEmpty()) {
                    doubtful = true
                    doubtfulNotes.add("Revisar cantidad ($qty) vs precio/importe en factura.")
                }
            }
        }

        return ExtractedLineItemDraft(
            tempId = UUID.randomUUID().toString(),
            lineNumber = lineNumber,
            sourcePage = pageNum,
            productCode = prodCode,
            alternativeCodes = altCodes,
            satClaveProdServ = satCode,
            description = descText.take(300),
            expectedQuantity = qty,
            originalQuantity = qty,
            unitOfMeasure = unit,
            originalUnitOfMeasure = unit,
            doubtfulData = doubtful,
            doubtfulReason = doubtfulNotes.joinToString(" ").ifBlank { null },
        )
    }

    private fun parseRowHeuristic(
        pageNum: Int,
        lineNumber: Int,
        row: DocumentRow,
        rule: SupplierParsingRule?,
    ): ExtractedLineItemDraft? {
        val cells = row.cells.map { it.text.trim() }.filter { it.isNotEmpty() }
        if (cells.size < 2) return null

        // Identificar tokens monetarios al extremo derecho (precio unitario, descuento, importe)
        val rightMoneyValues = mutableListOf<Pair<Int, Double>>()
        for (idx in cells.indices.reversed()) {
            val cell = cells[idx]
            val money = parseMoneyDouble(cell)
            if (money != null && (isLikelyMoneyToken(cell) || idx >= cells.size - 2)) {
                rightMoneyValues.add(idx to money)
            } else if (rightMoneyValues.isNotEmpty()) {
                break
            }
        }
        val moneyIndices = rightMoneyValues.map { it.first }.toSet()

        // Buscar cantidad (debe ser entero positivo o .00, NO dinero, preferentemente columna inicial o validada por qty*precio≈importe)
        var qtyIndex = -1
        var qtyValue: Int? = null
        val unitPrice = rightMoneyValues.getOrNull(1)?.second
        val lineTotal = rightMoneyValues.getOrNull(0)?.second

        for (idx in cells.indices) {
            if (idx in moneyIndices) continue
            val tok = cells[idx]
            if (isLikelyMoneyToken(tok)) continue
            val candidate = parseSafeQuantity(tok) ?: continue
            if (SAT_8_DIGIT_REGEX.matches(tok) || (tok.startsWith("0") && tok.length >= 4)) {
                // Código con ceros iniciales o clave SAT 8 dígitos: nunca confundir con cantidad
                continue
            }
            if (unitPrice != null && lineTotal != null && unitPrice > 0.0 &&
                abs(candidate * unitPrice - lineTotal) <= maxOf(1.5, lineTotal * 0.03)
            ) {
                qtyIndex = idx
                qtyValue = candidate
                break
            }
            if (qtyIndex == -1 && idx <= 2) {
                qtyIndex = idx
                qtyValue = candidate
            }
        }

        if (qtyValue == null || qtyValue <= 0) return null

        var satClave: String? = null
        var unit = "PZA"
        var unitIndex = -1
        var codeIndex = -1
        var code = ""

        cells.forEachIndexed { idx, tok ->
            if (idx == qtyIndex || idx in moneyIndices) return@forEachIndexed
            val upper = tok.uppercase(Locale.ROOT)
            if (satClave == null && SAT_8_DIGIT_REGEX.matches(tok)) {
                satClave = tok
            } else if (unitIndex == -1 && upper in KNOWN_UNITS) {
                unit = normalizeUnit(tok)
                unitIndex = idx
            } else if (codeIndex == -1 && looksLikeCommercialCode(tok)) {
                code = tok
                codeIndex = idx
            }
        }

        val descParts = cells.filterIndexed { idx, tok ->
            idx != qtyIndex && idx !in moneyIndices && idx != unitIndex && idx != codeIndex && tok != satClave
        }
        val description = descParts.joinToString(" ").trim()
        if (description.length < 3) return null

        if (code.isBlank()) {
            code = extractRuleCodeFromDescription(description, rule).orEmpty()
        }
        val altCodes = extractCandidateCodesFromDescription(description, excludeCode = satClave)
            .filter { it != code }
        if (code.isBlank() && altCodes.size == 1 && rule?.codePlacement != "COLUMN") {
            code = altCodes.first()
        }

        val doubtful = code.isBlank()
        val reason = if (doubtful) {
            if (satClave != null) "Solo se detectó clave fiscal SAT ($satClave); verifica el código comercial."
            else "No se identificó código comercial claro en esta partida."
        } else null

        return ExtractedLineItemDraft(
            tempId = UUID.randomUUID().toString(),
            lineNumber = lineNumber,
            sourcePage = pageNum,
            productCode = code,
            alternativeCodes = altCodes,
            satClaveProdServ = satClave,
            description = description.take(300),
            expectedQuantity = qtyValue,
            originalQuantity = qtyValue,
            unitOfMeasure = unit,
            originalUnitOfMeasure = unit,
            doubtfulData = doubtful,
            doubtfulReason = reason,
        )
    }

    private fun isContinuationDescriptionRow(
        row: DocumentRow,
        descMinX: Float?,
        descMaxX: Float?,
    ): Boolean {
        if (row.cells.isEmpty()) return false
        val text = row.rawLine.trim()
        if (text.length < 2) return false
        val firstCell = row.cells.first()
        val hasMoneyAtRight = row.cells.any { isLikelyMoneyToken(it.text) }
        if (hasMoneyAtRight) return false
        val startsWithQty = row.cells.firstOrNull()?.text?.let { parseSafeQuantity(it) != null && !it.startsWith("0") } == true
        if (startsWithQty && row.cells.size >= 2) return false
        if (looksLikeCommercialCode(firstCell.text) && row.cells.size >= 2) return false

        if (descMinX != null && descMaxX != null) {
            return firstCell.xStart >= (descMinX - 24f) && firstCell.xStart <= (descMaxX + 40f)
        }
        return row.cells.size == 1 && text.any { it.isLetter() }
    }

    private fun extractRuleCodeFromDescription(description: String, rule: SupplierParsingRule?): String? {
        if (rule == null) return null
        val sep = rule.separator?.trim().orEmpty()
        if (rule.codePlacement == "AFTER_SEPARATOR" && sep.isNotEmpty() && description.contains(sep)) {
            val after = description.substringAfter(sep).trim().substringBefore(" ").trim(',', ';', '.')
            if (after.length in 2..32 && !SAT_8_DIGIT_REGEX.matches(after)) return after
        }
        if (rule.codePlacement == "DESCRIPTION_PREFIX") {
            val first = description.substringBefore(" ").trim(',', ';', ':', '-')
            if (first.length in 2..32 && first.any { it.isDigit() } && !SAT_8_DIGIT_REGEX.matches(first)) return first
        }
        if (!rule.codeRegex.isNullOrBlank()) {
            val found = runCatching { Regex(rule.codeRegex).find(description)?.value?.trim() }.getOrNull()
            if (!found.isNullOrBlank() && !SAT_8_DIGIT_REGEX.matches(found)) return found
        }
        return null
    }

    internal fun extractCandidateCodesFromDescription(description: String, excludeCode: String? = null): List<String> {
        return description.split(Regex("[\\s,;()\\[\\]]+"))
            .map { it.trim('-', '.', '/', ':') }
            .filter { token ->
                token.length in 3..32 &&
                    token != excludeCode &&
                    !SAT_8_DIGIT_REGEX.matches(token) &&
                    token.any { it.isDigit() } &&
                    (token.any { it.isLetter() } || token.length >= 5) &&
                    !CodeInterpreter.isScientificNotationCorruption(token) &&
                    !Regex("^\\d+(?:MM|CM|ML|KG|OZ|HP|W|V|PZA|PZAS|PULG)$", RegexOption.IGNORE_CASE).matches(token)
            }
            .distinct()
            .take(6)
    }

    private fun looksLikeCommercialCode(token: String): Boolean {
        val t = token.trim()
        if (t.length !in 2..32) return false
        if (t.contains("$")) return false
        if (SAT_8_DIGIT_REGEX.matches(t)) return false
        if (STRICT_MONEY_DECIMALS_REGEX.matches(t)) return false
        if (t.uppercase(Locale.ROOT) in KNOWN_UNITS) return false
        if (t.startsWith("0") && t.length >= 3 && t.all { it.isDigit() }) return true
        if (t.any { it.isDigit() } && (t.any { it.isLetter() } || t.contains("-") || t.contains("/"))) return true
        return t.length in 5..14 && t.all { it.isDigit() }
    }

    private fun isLikelyMoneyToken(token: String): Boolean {
        val t = token.trim()
        if (t.contains("$")) return true
        return STRICT_MONEY_DECIMALS_REGEX.matches(t) ||
            (t.contains(",") && t.contains("."))
    }

    private fun parseMoneyDouble(token: String): Double? {
        val clean = token.trim()
            .replace("$", "")
            .replace("MXN", "", ignoreCase = true)
            .replace("USD", "", ignoreCase = true)
            .replace(",", "")
            .trim()
        if (clean.isEmpty()) return null
        if (!CURRENCY_OR_MONEY_REGEX.matches(token.trim()) && !clean.contains(".")) return null
        return clean.toDoubleOrNull()
    }

    private fun parseSafeQuantity(raw: String): Int? {
        val clean = raw.trim().replace(",", "")
        if (clean.isEmpty() || clean.contains("$")) return null
        if (STRICT_MONEY_DECIMALS_REGEX.matches(raw.trim())) return null
        if (!INTEGER_QTY_REGEX.matches(clean)) return null
        val d = clean.toDoubleOrNull() ?: return null
        val rounded = d.toInt()
        return if (rounded in 1..500_000) rounded else null
    }

    private fun normalizeUnit(raw: String): String {
        val u = CodeInterpreter.stripAccents(raw).uppercase(Locale.ROOT).trim()
        return when (u) {
            "H87", "PIEZA", "PIEZAS", "PZ", "PZAS", "EA" -> "PZA"
            "XBX", "CAJAS", "CJA" -> "CAJA"
            "XPK", "PAQUETE", "PAQ" -> "PAQ"
            "KGM" -> "KG"
            "MTR" -> "M"
            "JUEGO" -> "JGO"
            "" -> "PZA"
            else -> u.take(16)
        }
    }

    private fun isTerminalFooterStart(upper: String): Boolean =
        upper.startsWith("SUBTOTAL") ||
            upper.startsWith("SUB-TOTAL") ||
            upper.startsWith("IMPORTE CON LETRA") ||
            upper.startsWith("CANTIDAD CON LETRA") ||
            upper.startsWith("SELLO DIGITAL") ||
            upper.startsWith("CADENA ORIGINAL")

    private fun isIgnoredSummaryOrFooterLine(upper: String, ignoredKeywords: List<String>): Boolean =
        ignoredKeywords.any { kw -> upper.startsWith(kw) || (kw.length >= 6 && upper.contains(kw)) }
}
