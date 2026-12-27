package com.example.data.import

import com.example.domain.catalog.CatalogChunkEngine
import com.example.domain.catalog.CodeInterpreter
import com.example.domain.model.ImportSourceFormat
import com.example.domain.model.MasterProduct
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.math.abs
import kotlin.math.floor

/**
 * Analizador nativo sin dependencias pesadas para catálogos de inventario en XLSX, XLS (BIFF8/OLE2) y CSV.
 * Conserva ceros iniciales, detecta notación científica corrupta de Excel y jamás
 * asume globalmente qué columna contiene código de proveedor vs código de barras.
 */
object SpreadsheetParser {

    data class ParsedSheet(
        val name: String,
        val headers: List<String>,
        val rows: List<List<String>>,
        val detectedHasHeaderRow: Boolean,
    )

    data class ParsedWorkbook(
        val fileName: String,
        val format: ImportSourceFormat,
        val sheets: List<ParsedSheet>,
        val rawFileSha256: String = "",
    )

    data class ColumnMapping(
        val sheetIndex: Int = 0,
        val nameCol: Int,
        val code1Col: Int,
        val code2Col: Int,
        val unitCol: Int? = null,
        val hasHeaderRow: Boolean = true,
    )

    enum class RowAction {
        NEW_PRODUCT,
        UPDATE_EXISTING,
        UNCHANGED,
        DUPLICATE_IN_FILE,
        CONFLICT_EXISTING_PRODUCTS,
        INCOMPLETE,
        NEEDS_REVIEW,
    }

    data class InterpretedImportRow(
        val sourceRowNumber: Int,
        val productName: String,
        val originalCode1: String,
        val originalCode2: String,
        val unitOfMeasure: String,
        val interpretation: CodeInterpreter.RowCodeInterpretation,
        val action: RowAction,
        val matchedProductId: String? = null,
        val reason: String? = null,
    )

    data class ImportPreviewSummary(
        val rowsProcessed: Int,
        val validProducts: Int,
        val newProducts: Int,
        val existingProducts: Int,
        val unchangedProducts: Int = 0,
        val missingFromFileCount: Int = 0,
        val duplicateRows: Int,
        val conflictRows: Int,
        val incompleteRows: Int,
        val needsReviewRows: Int,
        val items: List<InterpretedImportRow>,
    )

    private fun sha256Hex(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    fun parseBytes(fileName: String, bytes: ByteArray): Result<ParsedWorkbook> {
        return try {
            val lower = fileName.lowercase(Locale.ROOT)
            val textSample = decodeUtf8OrLatin1(bytes).take(4096).lowercase(Locale.ROOT)
            val isHtml = textSample.contains("<html") || textSample.contains("<table") || textSample.contains("<!doctype") || textSample.contains("<tr")
            val isZip = !isHtml && bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()
            val isOle2 = !isHtml && bytes.size >= 8 &&
                bytes[0] == 0xD0.toByte() && bytes[1] == 0xCF.toByte() &&
                bytes[2] == 0x11.toByte() && bytes[3] == 0xE0.toByte()

            val zipEntries = if (isZip) readBoundedZipEntries(bytes) else null
            val isOds = isZip && (lower.endsWith(".ods") || (zipEntries?.containsKey("content.xml") == true && zipEntries?.containsKey("xl/workbook.xml") != true))

            val format = when {
                isHtml -> ImportSourceFormat.CSV
                isOds -> ImportSourceFormat.ODS
                isZip || lower.endsWith(".xlsx") -> ImportSourceFormat.XLSX
                isOle2 || lower.endsWith(".xls") -> ImportSourceFormat.XLS
                else -> ImportSourceFormat.CSV
            }

            if (format == ImportSourceFormat.XLSX && !isZip) {
                throw IllegalArgumentException("El archivo no es un Excel XLSX válido o está dañado.")
            }
            if (format == ImportSourceFormat.ODS && !isZip) {
                throw IllegalArgumentException("El archivo no es un documento OpenDocument (.ods) válido.")
            }
            if (format == ImportSourceFormat.XLS && !isOle2) {
                throw IllegalArgumentException("El archivo no es un Excel 97-2003 (.xls) válido o está dañado.")
            }

            val sheets = when (format) {
                ImportSourceFormat.XLSX -> parseXlsxFromEntries(zipEntries.orEmpty())
                ImportSourceFormat.ODS -> parseOdsFromEntries(zipEntries.orEmpty())
                ImportSourceFormat.XLS -> parseXlsOle2(bytes)
                ImportSourceFormat.CSV -> {
                    if (isHtml) parseHtmlTable(bytes) else listOf(parseCsv(bytes))
                }
            }
            require(sheets.isNotEmpty()) { "El archivo no contiene hojas de datos legibles." }
            Result.success(
                ParsedWorkbook(
                    fileName = fileName,
                    format = format,
                    sheets = sheets,
                    rawFileSha256 = sha256Hex(bytes),
                ),
            )
        } catch (e: Exception) {
            Result.failure(IllegalArgumentException("No se pudo leer el archivo ($fileName): ${e.message ?: "formato inválido"}"))
        }
    }

    private fun parseHtmlTable(bytes: ByteArray): List<ParsedSheet> {
        val html = decodeUtf8OrLatin1(bytes)
        val rows = mutableListOf<List<String>>()
        val trRegex = Regex("(?i)<tr[^>]*>(.*?)</tr>", RegexOption.DOT_MATCHES_ALL)
        val cellRegex = Regex("(?i)<(?:td|th)[^>]*>(.*?)</(?:td|th)>", RegexOption.DOT_MATCHES_ALL)

        trRegex.findAll(html).forEach { trMatch ->
            val trContent = trMatch.groupValues[1]
            val cells = mutableListOf<String>()
            cellRegex.findAll(trContent).forEach { cellMatch ->
                val rawCell = cellMatch.groupValues[1]
                val cleanCell = rawCell.replace(Regex("<[^>]*>"), "")
                    .replace("&nbsp;", " ")
                    .replace("&amp;", "&")
                    .replace("&lt;", "<")
                    .replace("&gt;", ">")
                    .replace("&quot;", "\"")
                    .trim()
                cells.add(cleanCell)
            }
            if (cells.any { it.isNotBlank() }) {
                rows.add(cells)
            }
        }
        val sheet = buildSheetWithDetectedHeaders("Hoja 1", rows)
        return listOf(sheet)
    }

    /**
     * Sugiere índices iniciales de columnas por coincidencia de encabezados sin forzar
     * cuál de las dos columnas de códigos es proveedor o código de barras.
     */
    fun suggestColumnMapping(sheet: ParsedSheet, sheetIndex: Int): ColumnMapping {
        val headersLower = sheet.headers.map { CodeInterpreter.stripAccents(it).lowercase(Locale.ROOT).trim() }
        val maxCols = maxOf(headersLower.size, sheet.rows.maxOfOrNull { it.size } ?: 0)
        if (maxCols == 0) return ColumnMapping(sheetIndex, 0, 1, 2, null, sheet.detectedHasHeaderRow)

        val nameIdx = headersLower.indexOfFirst {
            it.contains("nombre") || it.contains("desc") || it.contains("producto") || it.contains("articulo")
        }.takeIf { it >= 0 } ?: 0

        val codeIndices = headersLower.mapIndexedNotNull { idx, h ->
            if (idx != nameIdx && (h.contains("cod") || h.contains("sku") || h.contains("ean") ||
                    h.contains("upc") || h.contains("gtin") || h.contains("barra") || h.contains("clave"))
            ) idx else null
        }

        val c1 = codeIndices.getOrNull(0) ?: ((nameIdx + 1) % maxCols)
        val c2 = codeIndices.getOrNull(1) ?: ((0 until maxCols).firstOrNull { it != nameIdx && it != c1 } ?: c1)
        val unitIdx = headersLower.indexOfFirst {
            it != nameIdx.toString() && (it == "unidad" || it == "uom" || it.contains("medida"))
        }.takeIf { it >= 0 }

        return ColumnMapping(
            sheetIndex = sheetIndex,
            nameCol = nameIdx,
            code1Col = c1,
            code2Col = c2,
            unitCol = unitIdx,
            hasHeaderRow = sheet.detectedHasHeaderRow,
        )
    }

    /**
     * Evalúa cada fila contra el catálogo existente sin modificar todavía Firestore.
     * Detecta filas incompletas, duplicados dentro del archivo, conflictos entre códigos
     * pertenecientes a distintos productos existentes y códigos dañados por notación científica.
     */
    fun evaluateImportPreview(
        workbook: ParsedWorkbook,
        mapping: ColumnMapping,
        existingByNormalizedCode: Map<String, List<MasterProduct>>,
        knownBarcodes: Set<String> = emptySet(),
        totalCatalogProductIds: Set<String> = emptySet(),
    ): ImportPreviewSummary {
        val sheet = workbook.sheets.getOrElse(mapping.sheetIndex) { workbook.sheets.first() }
        val dataRows = sheet.rows
        val seenNormCodesInFile = mutableMapOf<String, Int>()
        val seenCatalogIdsInFile = HashSet<String>()
        val results = mutableListOf<InterpretedImportRow>()

        var processed = 0
        var valid = 0
        var inserted = 0
        var existing = 0
        var unchanged = 0
        var duplicates = 0
        var conflicts = 0
        var incomplete = 0
        var needsReview = 0

        dataRows.forEachIndexed { idx, row ->
            // Ignora filas completamente vacías
            if (row.all { it.isBlank() }) return@forEachIndexed
            processed++

            val sourceRowNum = idx + if (mapping.hasHeaderRow) 2 else 1
            val name = row.getOrNull(mapping.nameCol)?.trim().orEmpty()
            val c1Raw = row.getOrNull(mapping.code1Col)?.trim().orEmpty()
            val c2Raw = if (mapping.code2Col != mapping.code1Col) {
                row.getOrNull(mapping.code2Col)?.trim().orEmpty()
            } else ""
            val unit = mapping.unitCol?.let { row.getOrNull(it)?.trim() }.orEmpty().ifBlank { "PZA" }

            val interp = CodeInterpreter.interpretRowCodes(c1Raw, c2Raw, knownBarcodes)
            val norm1 = interp.code1.normalizedValue
            val norm2 = interp.code2.normalizedValue
            val nonEmptyNorms = listOf(norm1, norm2).filter { it.isNotEmpty() }.distinct()

            if (name.isBlank() || nonEmptyNorms.isEmpty()) {
                incomplete++
                results.add(
                    InterpretedImportRow(
                        sourceRowNumber = sourceRowNum,
                        productName = name,
                        originalCode1 = c1Raw,
                        originalCode2 = c2Raw,
                        unitOfMeasure = unit,
                        interpretation = interp,
                        action = RowAction.INCOMPLETE,
                        reason = if (name.isBlank()) "Falta el nombre del producto." else "La fila no contiene ningún código.",
                    ),
                )
                return@forEachIndexed
            }

            if (interp.hasCorruptedCode) {
                needsReview++
                results.add(
                    InterpretedImportRow(
                        sourceRowNumber = sourceRowNum,
                        productName = name,
                        originalCode1 = c1Raw,
                        originalCode2 = c2Raw,
                        unitOfMeasure = unit,
                        interpretation = interp,
                        action = RowAction.NEEDS_REVIEW,
                        reason = interp.corruptionNote ?: "Código posiblemente truncado por Excel.",
                    ),
                )
                return@forEachIndexed
            }

            val duplicatePrevRow = nonEmptyNorms.firstNotNullOfOrNull { seenNormCodesInFile[it] }
            if (duplicatePrevRow != null) {
                duplicates++
                results.add(
                    InterpretedImportRow(
                        sourceRowNumber = sourceRowNum,
                        productName = name,
                        originalCode1 = c1Raw,
                        originalCode2 = c2Raw,
                        unitOfMeasure = unit,
                        interpretation = interp,
                        action = RowAction.DUPLICATE_IN_FILE,
                        reason = "Código repetido respecto a la fila $duplicatePrevRow del mismo archivo.",
                    ),
                )
                return@forEachIndexed
            }
            nonEmptyNorms.forEach { seenNormCodesInFile[it] = sourceRowNum }

            val matchedProducts = nonEmptyNorms
                .flatMap { existingByNormalizedCode[it].orEmpty() }
                .distinctBy { it.internalProductId }

            when {
                matchedProducts.size > 1 -> {
                    conflicts++
                    results.add(
                        InterpretedImportRow(
                            sourceRowNumber = sourceRowNum,
                            productName = name,
                            originalCode1 = c1Raw,
                            originalCode2 = c2Raw,
                            unitOfMeasure = unit,
                            interpretation = interp,
                            action = RowAction.CONFLICT_EXISTING_PRODUCTS,
                            reason = "Conflicto: los códigos pertenecen a ${matchedProducts.size} productos distintos existentes.",
                        ),
                    )
                }
                matchedProducts.size == 1 -> {
                    val matched = matchedProducts.first()
                    seenCatalogIdsInFile.add(matched.internalProductId)
                    val currentHash = CatalogChunkEngine.computeProductContentHash(matched)
                    val incomingHash = CatalogChunkEngine.computeProductContentHash(
                        internalProductId = matched.internalProductId,
                        productName = name.take(300),
                        originalCode1 = c1Raw.take(80),
                        originalCode2 = c2Raw.take(80),
                        additionalEquivalences = matched.additionalEquivalences,
                        identifiedBarcode = interp.identifiedBarcode ?: matched.identifiedBarcode,
                        identifiedBarcodeFormat = interp.identifiedBarcodeFormat ?: matched.identifiedBarcodeFormat,
                        unitOfMeasure = unit.take(32),
                        presentation = matched.presentation,
                        supplierName = matched.supplierName,
                        active = matched.active,
                        hasCorruptedCode = false,
                        corruptionNote = null,
                    )
                    valid++
                    if (currentHash == incomingHash) {
                        unchanged++
                        results.add(
                            InterpretedImportRow(
                                sourceRowNumber = sourceRowNum,
                                productName = name,
                                originalCode1 = c1Raw,
                                originalCode2 = c2Raw,
                                unitOfMeasure = unit,
                                interpretation = interp,
                                action = RowAction.UNCHANGED,
                                matchedProductId = matched.internalProductId,
                                reason = "Idéntico al catálogo vigente; se omite para ahorrar escrituras.",
                            ),
                        )
                    } else {
                        existing++
                        results.add(
                            InterpretedImportRow(
                                sourceRowNumber = sourceRowNum,
                                productName = name,
                                originalCode1 = c1Raw,
                                originalCode2 = c2Raw,
                                unitOfMeasure = unit,
                                interpretation = interp,
                                action = RowAction.UPDATE_EXISTING,
                                matchedProductId = matched.internalProductId,
                                reason = if (interp.ambiguous) "Se conservan ambos códigos activos." else null,
                            ),
                        )
                    }
                }
                else -> {
                    inserted++
                    valid++
                    results.add(
                        InterpretedImportRow(
                            sourceRowNumber = sourceRowNum,
                            productName = name,
                            originalCode1 = c1Raw,
                            originalCode2 = c2Raw,
                            unitOfMeasure = unit,
                            interpretation = interp,
                            action = RowAction.NEW_PRODUCT,
                            reason = if (interp.ambiguous) "Códigos ambiguos conservados ambos." else null,
                        ),
                    )
                }
            }
        }

        val missingCount = if (totalCatalogProductIds.isEmpty()) {
            0
        } else {
            totalCatalogProductIds.count { it !in seenCatalogIdsInFile }
        }

        return ImportPreviewSummary(
            rowsProcessed = processed,
            validProducts = valid,
            newProducts = inserted,
            existingProducts = existing,
            unchangedProducts = unchanged,
            missingFromFileCount = missingCount,
            duplicateRows = duplicates,
            conflictRows = conflicts,
            incompleteRows = incomplete,
            needsReviewRows = needsReview,
            items = results,
        )
    }

    // --- CSV PARSER (RFC-4180 + autodetección delimitador) ---

    private fun parseCsv(bytes: ByteArray): ParsedSheet {
        val text = decodeUtf8OrLatin1(bytes).removePrefix("\uFEFF")
        val sampleLines = text.lineSequence().filter { it.isNotBlank() }.take(20).toList()
        val linesToScan = if (sampleLines.isNotEmpty()) sampleLines else listOf(text)

        val tabCount = linesToScan.sumOf { l -> l.count { it == '\t' } }
        val semiCount = linesToScan.sumOf { l -> l.count { it == ';' } }
        val commaCount = linesToScan.sumOf { l -> l.count { it == ',' } }
        val pipeCount = linesToScan.sumOf { l -> l.count { it == '|' } }

        val delimiter = when {
            tabCount >= semiCount && tabCount >= commaCount && tabCount >= pipeCount && tabCount > 0 -> '\t'
            semiCount >= commaCount && semiCount >= pipeCount && semiCount > 0 -> ';'
            pipeCount >= commaCount && pipeCount > 0 -> '|'
            else -> ','
        }

        val rows = mutableListOf<List<String>>()
        val currentRow = mutableListOf<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') {
                        cell.append('"')
                        i++
                    } else {
                        inQuotes = false
                    }
                } else {
                    cell.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    delimiter -> {
                        currentRow.add(cell.toString().trim())
                        cell.setLength(0)
                    }
                    '\r' -> { /* ignora CR */ }
                    '\n' -> {
                        currentRow.add(cell.toString().trim())
                        cell.setLength(0)
                        if (currentRow.any { it.isNotEmpty() }) {
                            rows.add(currentRow.toList())
                        }
                        currentRow.clear()
                    }
                    else -> cell.append(ch)
                }
            }
            i++
        }
        if (cell.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow.add(cell.toString().trim())
            if (currentRow.any { it.isNotEmpty() }) {
                rows.add(currentRow.toList())
            }
        }

        return buildSheetWithDetectedHeaders("CSV", rows)
    }

    private fun decodeUtf8OrLatin1(bytes: ByteArray): String {
        val utf8 = bytes.toString(Charsets.UTF_8)
        return if (utf8.contains('\uFFFD')) {
            bytes.toString(Charset.forName("ISO-8859-1"))
        } else {
            utf8
        }
    }

    // --- ZIP BOUNDED READER + XLSX + ODS PARSERS ---

    private fun readBoundedZipEntries(bytes: ByteArray): Map<String, ByteArray> {
        val entries = mutableMapOf<String, ByteArray>()
        var cumulativeBytes = 0L
        var entryCount = 0
        val maxEntries = 500
        val maxPerEntry = 20L * 1024L * 1024L
        val maxCumulative = 64L * 1024L * 1024L

        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                entryCount++
                if (entryCount > maxEntries) {
                    throw IllegalStateException("El archivo comprimido excede el máximo de entradas permitidas.")
                }
                if (!entry.isDirectory) {
                    val safeName = entry.name.replace('\\', '/').trimStart('/')
                    if (!safeName.contains("..")) {
                        val remainingAllowed = (maxCumulative - cumulativeBytes).coerceAtLeast(0L)
                        val cap = minOf(maxPerEntry, remainingAllowed).toInt()
                        val data = readBoundedEntry(zis, cap)
                        cumulativeBytes += data.size.toLong()
                        entries[safeName] = data
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return entries
    }

    private fun parseXlsxFromEntries(entries: Map<String, ByteArray>): List<ParsedSheet> {
        val sharedStrings = entries["xl/sharedStrings.xml"]?.let(::parseXlsxSharedStrings).orEmpty()
        val zeroPadByStyleIdx = entries["xl/styles.xml"]?.let(::parseXlsxZeroPadStyleMap).orEmpty()
        val relsMap = entries["xl/_rels/workbook.xml.rels"]?.let(::parseWorkbookRels).orEmpty()
        val sheetInfos = entries["xl/workbook.xml"]?.let { parseWorkbookSheetInfos(it, relsMap) }
            ?: entries.keys.filter { it.startsWith("xl/worksheets/sheet") && it.endsWith(".xml") }
                .sorted()
                .mapIndexed { i, p -> "Hoja ${i + 1}" to p }

        return sheetInfos.mapNotNull { (sheetName, path) ->
            val xmlBytes = entries[path] ?: return@mapNotNull null
            val rawRows = parseXlsxSheetXml(xmlBytes, sharedStrings, zeroPadByStyleIdx)
            buildSheetWithDetectedHeaders(sheetName, rawRows)
        }
    }

    private fun parseOdsFromEntries(entries: Map<String, ByteArray>): List<ParsedSheet> {
        val contentXml = entries["content.xml"]
            ?: throw IllegalArgumentException("El archivo .ods no contiene content.xml.")
        val parser = newHardenedPullParser(contentXml)
        val parsedSheets = mutableListOf<ParsedSheet>()
        var currentSheetName: String? = null
        var currentSheetRows = mutableListOf<List<String>>()
        var currentRow = mutableListOf<String>()
        var insideCell = false
        var cellRepeat = 1
        var cellTextBuilder = StringBuilder()
        var currentValueType: String? = null
        var currentOfficeValue: String? = null

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "table" -> {
                        currentSheetName = parser.getAttributeValue(null, "name") ?: "Hoja ${parsedSheets.size + 1}"
                        currentSheetRows = mutableListOf()
                    }
                    "table-row" -> currentRow = mutableListOf()
                    "table-cell", "covered-table-cell" -> {
                        insideCell = true
                        cellTextBuilder = StringBuilder()
                        cellRepeat = parser.getAttributeValue(null, "number-columns-repeated")?.toIntOrNull()?.coerceIn(1, 256) ?: 1
                        currentValueType = parser.getAttributeValue(null, "value-type")
                        currentOfficeValue = parser.getAttributeValue(null, "value")
                    }
                }
                XmlPullParser.TEXT -> if (insideCell) {
                    cellTextBuilder.append(parser.text.orEmpty())
                }
                XmlPullParser.END_TAG -> when (parser.name) {
                    "table-cell", "covered-table-cell" -> {
                        val displayText = cellTextBuilder.toString().trim()
                        val effectiveVal = when {
                            displayText.isNotEmpty() -> displayText
                            currentValueType == "float" && !currentOfficeValue.isNullOrBlank() ->
                                normalizeRawNumericCellText(currentOfficeValue.orEmpty())
                            else -> ""
                        }
                        if (effectiveVal.isNotEmpty()) {
                            repeat(minOf(cellRepeat, 16)) { currentRow.add(effectiveVal) }
                        } else if (cellRepeat <= 32) {
                            repeat(cellRepeat) { currentRow.add("") }
                        }
                        insideCell = false
                        currentValueType = null
                        currentOfficeValue = null
                    }
                    "table-row" -> {
                        val trimmed = currentRow.dropLastWhile { it.isBlank() }
                        if (trimmed.any { it.isNotBlank() }) currentSheetRows.add(trimmed)
                    }
                    "table" -> {
                        val name = currentSheetName ?: "Hoja ${parsedSheets.size + 1}"
                        if (currentSheetRows.isNotEmpty()) {
                            parsedSheets.add(buildSheetWithDetectedHeaders(name, currentSheetRows))
                        }
                        currentSheetName = null
                    }
                }
            }
            event = parser.next()
        }
        return parsedSheets
    }

    private fun extractZeroPadWidthFromFormat(formatCode: String?): Int? {
        if (formatCode.isNullOrBlank()) return null
        val firstSection = formatCode.substringBefore(';').replace(Regex("\"[^\"]*\""), "").trim()
        // Acepta formatos tipo "00000" o "\\00000" sin decimales ni texto distinto
        if (firstSection.length >= 2 && firstSection.all { it == '0' }) {
            return firstSection.length.coerceAtMost(32)
        }
        return null
    }

    private fun parseXlsxZeroPadStyleMap(bytes: ByteArray): Map<Int, Int> {
        val customFmtWidthById = mutableMapOf<Int, Int>()
        val zeroPadByStyleIdx = mutableMapOf<Int, Int>()
        val parser = newHardenedPullParser(bytes)
        var insideCellXfs = false
        var xfIndex = 0
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "numFmt" -> {
                        val id = parser.getAttributeValue(null, "numFmtId")?.toIntOrNull()
                        val code = parser.getAttributeValue(null, "formatCode")
                        val width = extractZeroPadWidthFromFormat(code)
                        if (id != null && width != null) customFmtWidthById[id] = width
                    }
                    "cellXfs" -> {
                        insideCellXfs = true
                        xfIndex = 0
                    }
                    "xf" -> if (insideCellXfs) {
                        val fmtId = parser.getAttributeValue(null, "numFmtId")?.toIntOrNull()
                        val padWidth = fmtId?.let { customFmtWidthById[it] }
                        if (padWidth != null) zeroPadByStyleIdx[xfIndex] = padWidth
                        xfIndex++
                    }
                }
                XmlPullParser.END_TAG -> if (parser.name == "cellXfs") {
                    insideCellXfs = false
                }
            }
            event = parser.next()
        }
        return zeroPadByStyleIdx
    }

    private fun readBoundedEntry(input: InputStream, maxBytes: Int): ByteArray {
        val buffer = ByteArray(8192)
        val out = java.io.ByteArrayOutputStream()
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            total += read
            if (total > maxBytes) throw IllegalStateException("Archivo excede el límite seguro de descompresión.")
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun newHardenedPullParser(bytes: ByteArray): XmlPullParser {
        val factory = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = true
        }
        return factory.newPullParser().apply {
            setInput(ByteArrayInputStream(bytes), "UTF-8")
        }
    }

    private fun parseXlsxSharedStrings(bytes: ByteArray): List<String> {
        val result = mutableListOf<String>()
        val parser = newHardenedPullParser(bytes)
        val currentText = StringBuilder()
        var insideSi = false
        var insideT = false
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "si" -> {
                        insideSi = true
                        currentText.setLength(0)
                    }
                    "t" -> if (insideSi) insideT = true
                }
                XmlPullParser.TEXT -> if (insideSi && insideT) {
                    currentText.append(parser.text.orEmpty())
                }
                XmlPullParser.END_TAG -> when (parser.name) {
                    "t" -> insideT = false
                    "si" -> {
                        insideSi = false
                        result.add(currentText.toString())
                    }
                }
            }
            event = parser.next()
        }
        return result
    }

    private fun parseWorkbookRels(bytes: ByteArray): Map<String, String> {
        val map = mutableMapOf<String, String>()
        val parser = newHardenedPullParser(bytes)
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "Relationship") {
                val id = parser.getAttributeValue(null, "Id")
                val target = parser.getAttributeValue(null, "Target")
                if (!id.isNullOrBlank() && !target.isNullOrBlank()) {
                    val normalized = if (target.startsWith("/")) target.trimStart('/') else "xl/$target"
                    map[id] = normalized
                }
            }
            event = parser.next()
        }
        return map
    }

    private fun parseWorkbookSheetInfos(
        bytes: ByteArray,
        relsMap: Map<String, String>,
    ): List<Pair<String, String>> {
        val list = mutableListOf<Pair<String, String>>()
        val parser = newHardenedPullParser(bytes)
        var event = parser.eventType
        var fallbackIndex = 1
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "sheet") {
                val name = parser.getAttributeValue(null, "name") ?: "Hoja $fallbackIndex"
                var rId: String? = null
                for (i in 0 until parser.attributeCount) {
                    if (parser.getAttributeName(i) == "id") {
                        rId = parser.getAttributeValue(i)
                        break
                    }
                }
                val targetPath = rId?.let { relsMap[it] } ?: "xl/worksheets/sheet$fallbackIndex.xml"
                list.add(name to targetPath)
                fallbackIndex++
            }
            event = parser.next()
        }
        return list
    }

    private fun parseXlsxSheetXml(
        bytes: ByteArray,
        sharedStrings: List<String>,
        zeroPadByStyleIdx: Map<Int, Int> = emptyMap(),
    ): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        val parser = newHardenedPullParser(bytes)
        var currentRow = mutableMapOf<Int, String>()
        var currentColIdx = -1
        var currentType: String? = null
        var currentStyleIdx: Int? = null
        var insideV = false
        var insideT = false
        val valueBuilder = StringBuilder()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "row" -> currentRow = mutableMapOf()
                    "c" -> {
                        val ref = parser.getAttributeValue(null, "r")
                        currentColIdx = if (!ref.isNullOrBlank()) columnRefToIndex(ref) else (currentRow.keys.maxOrNull() ?: -1) + 1
                        currentType = parser.getAttributeValue(null, "t")
                        currentStyleIdx = parser.getAttributeValue(null, "s")?.toIntOrNull()
                        valueBuilder.setLength(0)
                    }
                    "v" -> insideV = true
                    "t" -> if (currentType == "inlineStr") insideT = true
                }
                XmlPullParser.TEXT -> if (insideV || insideT) {
                    valueBuilder.append(parser.text.orEmpty())
                }
                XmlPullParser.END_TAG -> when (parser.name) {
                    "v" -> insideV = false
                    "t" -> insideT = false
                    "c" -> {
                        val rawVal = valueBuilder.toString()
                        val zeroPad = currentStyleIdx?.let { zeroPadByStyleIdx[it] }
                        val resolved = when (currentType) {
                            "s" -> rawVal.toIntOrNull()?.let { sharedStrings.getOrNull(it) }.orEmpty()
                            "inlineStr", "str", "b", "e" -> rawVal
                            else -> normalizeRawNumericCellText(rawVal, zeroPad)
                        }
                        if (currentColIdx >= 0 && resolved.isNotBlank()) {
                            currentRow[currentColIdx] = resolved.trim()
                        }
                        currentType = null
                        currentStyleIdx = null
                    }
                    "row" -> if (currentRow.isNotEmpty()) {
                        val maxCol = currentRow.keys.maxOrNull() ?: 0
                        val rowList = (0..maxCol).map { currentRow[it].orEmpty() }
                        if (rowList.any { it.isNotBlank() }) rows.add(rowList)
                    }
                }
            }
            event = parser.next()
        }
        return rows
    }

    private fun columnRefToIndex(ref: String): Int {
        var col = 0
        for (ch in ref) {
            if (ch in 'A'..'Z') {
                col = col * 26 + (ch - 'A' + 1)
            } else if (ch in 'a'..'z') {
                col = col * 26 + (ch - 'a' + 1)
            } else {
                break
            }
        }
        return (col - 1).coerceAtLeast(0)
    }

    private fun normalizeRawNumericCellText(raw: String, zeroPadWidth: Int? = null): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        // Conserva notación científica intacta para que CodeInterpreter la detecte y marque en revisión
        if (trimmed.contains('E', ignoreCase = true)) return trimmed
        // Si Excel guardó entero con .0 exacto (ej. "1219.0"), quita solo ".0" pero conserva ceros si era string
        val clean = if (trimmed.endsWith(".0") && trimmed.indexOf('.') == trimmed.length - 2) {
            val prefix = trimmed.dropLast(2)
            if (prefix.all { it.isDigit() }) prefix else trimmed
        } else {
            trimmed
        }
        if (zeroPadWidth != null && zeroPadWidth > clean.length && clean.all { it.isDigit() }) {
            return clean.padStart(zeroPadWidth, '0')
        }
        return clean
    }

    // --- XLS BIFF8 / OLE2 PARSER ---

    private fun parseXlsOle2(bytes: ByteArray): List<ParsedSheet> {
        val workbookStream = extractOle2WorkbookStream(bytes)
            ?: throw IllegalArgumentException("No se encontró flujo Workbook dentro del archivo XLS.")

        val sheetsMeta = mutableListOf<Pair<String, Int>>() // (name, bofOffset)
        val sstStrings = mutableListOf<String>()
        val biffFormatsById = mutableMapOf<Int, Int>() // numFmtId -> zeroPadWidth
        val biffXfFormatIds = mutableListOf<Int>() // xfIndex -> numFmtId
        val buf = ByteBuffer.wrap(workbookStream).order(ByteOrder.LITTLE_ENDIAN)

        // Primera pasada: Workbook Globals (BOUNDSHEET + SST + FORMAT + XF)
        var pos = 0
        while (pos + 4 <= workbookStream.size) {
            val recType = buf.getShort(pos).toInt() and 0xFFFF
            val recLen = buf.getShort(pos + 2).toInt() and 0xFFFF
            val dataStart = pos + 4
            if (dataStart + recLen > workbookStream.size) break

            when (recType) {
                0x0085 -> { // BOUNDSHEET
                    if (recLen >= 8) {
                        val bofOffset = buf.getInt(dataStart)
                        val nameLen = workbookStream[dataStart + 6].toInt() and 0xFF
                        val flags = workbookStream[dataStart + 7].toInt() and 0xFF
                        val isUtf16 = (flags and 0x01) != 0
                        val name = readBiffStringData(workbookStream, dataStart + 8, nameLen, isUtf16)
                        sheetsMeta.add(name to bofOffset)
                    }
                }
                0x041E -> { // FORMAT (BIFF8)
                    if (recLen >= 5) {
                        val fmtId = buf.getShort(dataStart).toInt() and 0xFFFF
                        val cch = buf.getShort(dataStart + 2).toInt() and 0xFFFF
                        val isUtf16 = (workbookStream[dataStart + 4].toInt() and 0x01) != 0
                        val fmtStr = readBiffStringData(workbookStream, dataStart + 5, cch, isUtf16)
                        extractZeroPadWidthFromFormat(fmtStr)?.let { biffFormatsById[fmtId] = it }
                    }
                }
                0x00E0 -> { // XF (BIFF8)
                    if (recLen >= 4) {
                        val fmtId = buf.getShort(dataStart + 2).toInt() and 0xFFFF
                        biffXfFormatIds.add(fmtId)
                    }
                }
                0x00FC -> { // SST
                    sstStrings.addAll(parseBiffSst(workbookStream, pos))
                }
                0x000A -> { // EOF del Globals
                    if (sheetsMeta.isNotEmpty() || sstStrings.isNotEmpty()) break
                }
            }
            pos = dataStart + recLen
        }

        val zeroPadByXfIndex = buildMap<Int, Int> {
            biffXfFormatIds.forEachIndexed { xfIdx, fmtId ->
                biffFormatsById[fmtId]?.let { put(xfIdx, it) }
            }
        }

        if (sheetsMeta.isEmpty()) {
            // Intenta leer como hoja única si no hay BOUNDSHEET
            val rows = parseBiffSheetStream(workbookStream, 0, sstStrings, zeroPadByXfIndex)
            return listOf(buildSheetWithDetectedHeaders("Hoja 1", rows))
        }

        return sheetsMeta.map { (name, bofOffset) ->
            val rows = parseBiffSheetStream(workbookStream, bofOffset, sstStrings, zeroPadByXfIndex)
            buildSheetWithDetectedHeaders(name, rows)
        }
    }

    private fun extractOle2WorkbookStream(bytes: ByteArray): ByteArray? {
        if (bytes.size < 512) return null
        val hdr = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val sectorShift = hdr.getShort(30).toInt() and 0xFFFF
        val sectorSize = 1 shl sectorShift.coerceIn(9, 12)
        val fatSectorsCount = hdr.getInt(44)
        val firstDirSector = hdr.getInt(48)
        val miniCutoff = hdr.getInt(56)
        val firstMiniFatSector = hdr.getInt(60)
        val difatStartSector = hdr.getInt(68)

        fun sectorOffset(secId: Int): Int = 512 + secId * sectorSize

        val fatSectorIds = mutableListOf<Int>()
        for (i in 0 until minOf(109, fatSectorsCount)) {
            val sec = hdr.getInt(76 + i * 4)
            if (sec >= 0) fatSectorIds.add(sec)
        }
        var difatSec = difatStartSector
        var safety = 0
        while (difatSec >= 0 && fatSectorIds.size < fatSectorsCount && safety++ < 64) {
            val off = sectorOffset(difatSec)
            if (off + sectorSize > bytes.size) break
            val entriesPerSec = (sectorSize / 4) - 1
            for (i in 0 until entriesPerSec) {
                val sec = hdr.getInt(off + i * 4)
                if (sec >= 0 && fatSectorIds.size < fatSectorsCount) fatSectorIds.add(sec)
            }
            difatSec = hdr.getInt(off + entriesPerSec * 4)
        }

        val fat = mutableListOf<Int>()
        fatSectorIds.forEach { secId ->
            val off = sectorOffset(secId)
            if (off + sectorSize <= bytes.size) {
                for (i in 0 until sectorSize / 4) {
                    fat.add(hdr.getInt(off + i * 4))
                }
            }
        }

        fun readChain(startSec: Int, expectedSize: Int = Int.MAX_VALUE): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            var sec = startSec
            var steps = 0
            while (sec >= 0 && sec < fat.size && out.size() < expectedSize && steps++ < 100_000) {
                val off = sectorOffset(sec)
                if (off + sectorSize > bytes.size) break
                val takeLen = minOf(sectorSize, expectedSize - out.size())
                out.write(bytes, off, takeLen)
                sec = fat[sec]
            }
            return out.toByteArray()
        }

        val dirBytes = readChain(firstDirSector)
        var workbookStart = -1
        var workbookSize = 0
        var rootMiniStart = -1
        var rootMiniSize = 0

        var dirOff = 0
        while (dirOff + 128 <= dirBytes.size) {
            val dirBuf = ByteBuffer.wrap(dirBytes, dirOff, 128).order(ByteOrder.LITTLE_ENDIAN)
            val nameBytesLen = dirBuf.getShort(64).toInt() and 0xFFFF
            val entryType = dirBytes[dirOff + 66].toInt() and 0xFF
            if (nameBytesLen >= 2 && nameBytesLen <= 64) {
                val name = String(dirBytes, dirOff, nameBytesLen - 2, Charsets.UTF_16LE)
                val startSec = dirBuf.getInt(116)
                val size = dirBuf.getInt(120)
                if (entryType == 5) {
                    rootMiniStart = startSec
                    rootMiniSize = size
                } else if (entryType == 2 && (name.equals("Workbook", ignoreCase = true) || name.equals("Book", ignoreCase = true))) {
                    workbookStart = startSec
                    workbookSize = size
                }
            }
            dirOff += 128
        }

        if (workbookStart < 0 || workbookSize <= 0) return null
        if (workbookSize >= miniCutoff || rootMiniStart < 0) {
            return readChain(workbookStart, workbookSize)
        }

        val miniStream = readChain(rootMiniStart, rootMiniSize)
        val miniFatBytes = readChain(firstMiniFatSector)
        val miniFatBuf = ByteBuffer.wrap(miniFatBytes).order(ByteOrder.LITTLE_ENDIAN)
        val miniFatCount = miniFatBytes.size / 4
        val out = java.io.ByteArrayOutputStream()
        var mSec = workbookStart
        var mSteps = 0
        while (mSec >= 0 && mSec < miniFatCount && out.size() < workbookSize && mSteps++ < 50_000) {
            val mOff = mSec * 64
            if (mOff + 64 > miniStream.size) break
            out.write(miniStream, mOff, minOf(64, workbookSize - out.size()))
            mSec = miniFatBuf.getInt(mSec * 4)
        }
        return out.toByteArray()
    }

    private fun readBiffStringData(bytes: ByteArray, offset: Int, charCount: Int, isUtf16: Boolean): String {
        val byteLen = if (isUtf16) charCount * 2 else charCount
        if (offset < 0 || offset + byteLen > bytes.size) return ""
        return if (isUtf16) {
            String(bytes, offset, byteLen, Charsets.UTF_16LE)
        } else {
            String(bytes, offset, byteLen, Charset.forName("ISO-8859-1"))
        }
    }

    private fun parseBiffSst(stream: ByteArray, sstRecordPos: Int): List<String> {
        val buf = ByteBuffer.wrap(stream).order(ByteOrder.LITTLE_ENDIAN)
        val firstLen = buf.getShort(sstRecordPos + 2).toInt() and 0xFFFF
        if (firstLen < 8) return emptyList()
        val uniqueCount = buf.getInt(sstRecordPos + 8)

        // Concatena SST + registros CONTINUE (0x003C) adyacentes en chunks con fronteras preservadas
        val chunks = mutableListOf<Pair<Int, Int>>() // (offset, end)
        var recPos = sstRecordPos
        var first = true
        while (recPos + 4 <= stream.size) {
            val type = buf.getShort(recPos).toInt() and 0xFFFF
            val len = buf.getShort(recPos + 2).toInt() and 0xFFFF
            if (!first && type != 0x003C) break
            val start = if (first) recPos + 12 else recPos + 4
            val end = (recPos + 4 + len).coerceAtMost(stream.size)
            if (start < end) chunks.add(start to end)
            recPos += 4 + len
            first = false
        }

        val strings = mutableListOf<String>()
        var cIdx = 0
        var cPos = chunks.getOrNull(0)?.first ?: return emptyList()

        fun ensureChunk(): Boolean {
            while (cIdx < chunks.size && cPos >= chunks[cIdx].second) {
                cIdx++
                cPos = chunks.getOrNull(cIdx)?.first ?: return false
            }
            return cIdx < chunks.size
        }

        fun readByte(): Int? {
            if (!ensureChunk()) return null
            return stream[cPos++].toInt() and 0xFF
        }

        fun readShort(): Int? {
            val b0 = readByte() ?: return null
            val b1 = readByte() ?: return null
            return b0 or (b1 shl 8)
        }

        fun readInt(): Int? {
            val s0 = readShort() ?: return null
            val s1 = readShort() ?: return null
            return s0 or (s1 shl 16)
        }

        repeat(uniqueCount) {
            val charCount = readShort() ?: return strings
            var optionFlags = readByte() ?: return strings
            var isUtf16 = (optionFlags and 0x01) != 0
            val hasPhonetic = (optionFlags and 0x04) != 0
            val hasRichText = (optionFlags and 0x08) != 0
            val rtRuns = if (hasRichText) (readShort() ?: 0) else 0
            val phoneticBytes = if (hasPhonetic) (readInt() ?: 0) else 0

            val sb = StringBuilder(charCount)
            var remaining = charCount
            while (remaining > 0) {
                if (!ensureChunk()) break
                val chunkEnd = chunks[cIdx].second
                val availBytes = chunkEnd - cPos
                if (availBytes <= 0) continue
                if (isUtf16 && availBytes == 1) {
                    cPos = chunkEnd
                    if (!ensureChunk()) break
                    val contFlag = readByte() ?: break
                    isUtf16 = (contFlag and 0x01) != 0
                    continue
                }
                val bytesPerChar = if (isUtf16) 2 else 1
                val canReadChars = minOf(remaining, availBytes / bytesPerChar)
                if (canReadChars > 0) {
                    val text = readBiffStringData(stream, cPos, canReadChars, isUtf16)
                    sb.append(text)
                    cPos += canReadChars * bytesPerChar
                    remaining -= canReadChars
                }
                if (remaining > 0 && cPos >= chunkEnd) {
                    if (!ensureChunk()) break
                    val contFlag = readByte() ?: break
                    isUtf16 = (contFlag and 0x01) != 0
                }
            }
            repeat(rtRuns * 4 + phoneticBytes) { readByte() ?: return@repeat }
            strings.add(sb.toString())
        }
        return strings
    }

    private fun parseBiffSheetStream(
        stream: ByteArray,
        startOffset: Int,
        sst: List<String>,
        zeroPadByXfIndex: Map<Int, Int> = emptyMap(),
    ): List<List<String>> {
        val buf = ByteBuffer.wrap(stream).order(ByteOrder.LITTLE_ENDIAN)
        val rowsMap = sortedMapOf<Int, MutableMap<Int, String>>()
        var pos = startOffset.coerceAtLeast(0)
        var started = false

        while (pos + 4 <= stream.size) {
            val recType = buf.getShort(pos).toInt() and 0xFFFF
            val recLen = buf.getShort(pos + 2).toInt() and 0xFFFF
            val d = pos + 4
            if (d + recLen > stream.size) break

            when (recType) {
                0x0809 -> started = true // BOF
                0x000A -> if (started) break // EOF
                0x00FD -> if (recLen >= 10) { // LABELSST
                    val r = buf.getShort(d).toInt() and 0xFFFF
                    val c = buf.getShort(d + 2).toInt() and 0xFFFF
                    val sstIdx = buf.getInt(d + 6)
                    val value = sst.getOrNull(sstIdx).orEmpty().trim()
                    if (value.isNotEmpty()) rowsMap.getOrPut(r) { mutableMapOf() }[c] = value
                }
                0x0204 -> if (recLen >= 8) { // LABEL
                    val r = buf.getShort(d).toInt() and 0xFFFF
                    val c = buf.getShort(d + 2).toInt() and 0xFFFF
                    val cch = buf.getShort(d + 6).toInt() and 0xFFFF
                    val flags = stream[d + 8].toInt() and 0xFF
                    val value = readBiffStringData(stream, d + 9, cch, (flags and 0x01) != 0).trim()
                    if (value.isNotEmpty()) rowsMap.getOrPut(r) { mutableMapOf() }[c] = value
                }
                0x0203 -> if (recLen >= 14) { // NUMBER
                    val r = buf.getShort(d).toInt() and 0xFFFF
                    val c = buf.getShort(d + 2).toInt() and 0xFFFF
                    val xfIdx = buf.getShort(d + 4).toInt() and 0xFFFF
                    val dbl = buf.getDouble(d + 6)
                    val formatted = formatBiffDouble(dbl, zeroPadByXfIndex[xfIdx])
                    if (formatted.isNotEmpty()) rowsMap.getOrPut(r) { mutableMapOf() }[c] = formatted
                }
                0x027E -> if (recLen >= 10) { // RK
                    val r = buf.getShort(d).toInt() and 0xFFFF
                    val c = buf.getShort(d + 2).toInt() and 0xFFFF
                    val xfIdx = buf.getShort(d + 4).toInt() and 0xFFFF
                    val rk = buf.getInt(d + 6)
                    val formatted = formatBiffDouble(decodeRk(rk), zeroPadByXfIndex[xfIdx])
                    if (formatted.isNotEmpty()) rowsMap.getOrPut(r) { mutableMapOf() }[c] = formatted
                }
                0x00BD -> if (recLen >= 6) { // MULRK
                    val r = buf.getShort(d).toInt() and 0xFFFF
                    val firstCol = buf.getShort(d + 2).toInt() and 0xFFFF
                    val count = (recLen - 6) / 6
                    val rowCells = rowsMap.getOrPut(r) { mutableMapOf() }
                    for (i in 0 until count) {
                        val xfIdx = buf.getShort(d + 4 + i * 6).toInt() and 0xFFFF
                        val rk = buf.getInt(d + 4 + i * 6 + 2)
                        val formatted = formatBiffDouble(decodeRk(rk), zeroPadByXfIndex[xfIdx])
                        if (formatted.isNotEmpty()) rowCells[firstCol + i] = formatted
                    }
                }
            }
            pos = d + recLen
        }

        return rowsMap.values.mapNotNull { cells ->
            val maxC = cells.keys.maxOrNull() ?: return@mapNotNull null
            val list = (0..maxC).map { cells[it].orEmpty() }
            if (list.any { it.isNotBlank() }) list else null
        }
    }

    private fun decodeRk(rk: Int): Double {
        val isInt = (rk and 0x02) != 0
        val div100 = (rk and 0x01) != 0
        val raw = if (isInt) {
            (rk shr 2).toDouble()
        } else {
            val highBits = (rk and -4).toLong() shl 32
            java.lang.Double.longBitsToDouble(highBits)
        }
        return if (div100) raw / 100.0 else raw
    }

    private fun formatBiffDouble(value: Double, zeroPadWidth: Int? = null): String {
        if (value.isNaN() || value.isInfinite()) return ""
        val base = if (abs(value - floor(value)) < 1e-9 && abs(value) <= 999_999_999_999.0) {
            value.toLong().toString()
        } else {
            value.toString()
        }
        return if (zeroPadWidth != null && zeroPadWidth > base.length && base.all { it.isDigit() }) {
            base.padStart(zeroPadWidth, '0')
        } else {
            base
        }
    }

    private fun sanitizeCellText(raw: String): String {
        if (raw.isBlank()) return ""
        var cleaned = raw
        val idxSheet = cleaned.indexOf("Sheet0")
        if (idxSheet >= 0) {
            cleaned = cleaned.substring(idxSheet + 6)
        }
        val idxClave = cleaned.indexOf("CLAVE")
        if (idxClave > 0 && idxClave < 120) {
            cleaned = cleaned.substring(idxClave)
        }
        val filtered = cleaned.filter { ch ->
            ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || (ch.code in 32..126) || (ch.code >= 160 && ch.code != 65533)
        }.trim()
        if (filtered.contains("ÐÏ") || filtered.contains("þÿ") || (filtered.length < 2 && !filtered.all { it.isDigit() })) {
            return ""
        }
        return filtered
    }

    private fun buildSheetWithDetectedHeaders(
        name: String,
        rows: List<List<String>>,
    ): ParsedSheet {
        val sanitizedRows = rows.map { row ->
            row.map { sanitizeCellText(it) }
        }.filter { row -> row.any { it.isNotBlank() } }

        if (sanitizedRows.isEmpty()) return ParsedSheet(name, emptyList(), emptyList(), false)

        var headerRowIdx = 0
        for (i in 0 until minOf(6, sanitizedRows.size)) {
            val r = sanitizedRows[i]
            val hasKeywords = r.any { cell ->
                val lower = CodeInterpreter.stripAccents(cell).lowercase(Locale.ROOT)
                lower.contains("nombre") || lower.contains("desc") || lower.contains("cod") ||
                    lower.contains("sku") || lower.contains("ean") || lower.contains("upc") ||
                    lower.contains("articulo") || lower.contains("precio") || lower.contains("clave") ||
                    lower.contains("producto")
            }
            if (hasKeywords) {
                headerRowIdx = i
                break
            }
        }

        val firstRow = sanitizedRows.getOrNull(headerRowIdx) ?: sanitizedRows.first()
        val dataRows = sanitizedRows.drop(headerRowIdx + 1)

        val looksLikeHeader = firstRow.any { cell ->
            val lower = CodeInterpreter.stripAccents(cell).lowercase(Locale.ROOT)
            lower.contains("nombre") || lower.contains("desc") || lower.contains("cod") ||
                lower.contains("sku") || lower.contains("ean") || lower.contains("upc") ||
                lower.contains("articulo") || lower.contains("precio") || lower.contains("clave") ||
                lower.contains("producto")
        }

        return if (looksLikeHeader && dataRows.isNotEmpty()) {
            ParsedSheet(
                name = name,
                headers = firstRow,
                rows = dataRows,
                detectedHasHeaderRow = true,
            )
        } else {
            val syntheticHeaders = firstRow.indices.map { "Columna ${it + 1}" }
            ParsedSheet(
                name = name,
                headers = syntheticHeaders,
                rows = sanitizedRows,
                detectedHasHeaderRow = false,
            )
        }
    }
}
