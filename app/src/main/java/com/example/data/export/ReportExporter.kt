package com.example.data.export

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import androidx.core.content.FileProvider
import com.example.R
import com.example.domain.model.EvidencePhotoRecord
import com.example.domain.model.Incident
import com.example.domain.model.IncidentType
import com.example.domain.model.Invoice
import com.example.domain.model.InvoiceItem
import com.example.domain.model.ReceptionCalculator
import com.example.domain.model.ReceptionMovement
import com.example.ui.theme.MatherramBrandConfig
import com.google.firebase.Timestamp
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Generador nativo de reportes empresariales MATHERRAM en formato PDF multipágina
 * y CSV compatible con Microsoft Excel (UTF-8 con BOM).
 * Soporta exportación ligera (resumen/detalle sin imágenes) o exportación con miniaturas de evidencia (§28).
 */
class ReportExporter(private val context: Context) {

    private val dateTimeFormat = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale("es", "MX"))
    private val timeFormat = SimpleDateFormat("HH:mm", Locale("es", "MX"))

    fun generateReceptionPdf(
        invoice: Invoice,
        items: List<InvoiceItem>,
        incidents: List<Incident>,
        movements: List<ReceptionMovement> = emptyList(),
        includeThumbnails: Boolean = false,
        evidencePhotos: List<EvidencePhotoRecord> = emptyList(),
        evidenceThumbnails: Map<String, ByteArray> = emptyMap(),
    ): File {
        val reportsDir = File(context.cacheDir, "reports").apply { mkdirs() }
        val safeFolio = invoice.folio.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(32)
        val suffix = if (includeThumbnails) "_con_evidencia" else ""
        val outFile = File(reportsDir, "MATHERRAM_Recepcion_${safeFolio}${suffix}.pdf")

        val isClosed = invoice.statusEnum.isTerminal()
        val totals = ReceptionCalculator.computeInvoiceTotals(items, movements, invoiceIsClosed = isClosed)
        val employeeSummary = ReceptionCalculator.computeEmployeeContributions(items, movements)

        val pdf = PdfDocument()
        val pageWidth = 595 // A4 @ 72dpi
        val pageHeight = 842
        val margin = 36f

        val softBlackPaint = Paint().apply {
            color = Color.parseColor("#171717")
            isAntiAlias = true
        }
        val brandRedPaint = Paint().apply {
            color = Color.parseColor("#C90E11")
            isAntiAlias = true
        }
        val dividerPaint = Paint().apply {
            color = Color.parseColor("#E2E2E2")
            strokeWidth = 0.8f
        }
        val headerBgPaint = Paint().apply {
            color = Color.parseColor("#F7F8F9")
        }
        val brandTitlePaint = Paint().apply {
            color = Color.parseColor("#171717")
            textSize = 16f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            isAntiAlias = true
        }
        val subtitlePaint = Paint().apply {
            color = Color.parseColor("#646464")
            textSize = 9.5f
            isAntiAlias = true
        }
        val sectionPaint = Paint().apply {
            color = Color.parseColor("#171717")
            textSize = 10.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            isAntiAlias = true
        }
        val bodyPaint = Paint().apply {
            color = Color.parseColor("#202020")
            textSize = 8.5f
            isAntiAlias = true
        }
        val monoPaint = Paint().apply {
            color = Color.parseColor("#171717")
            textSize = 8f
            typeface = Typeface.MONOSPACE
            isAntiAlias = true
        }
        val greenPaint = Paint(monoPaint).apply { color = Color.parseColor("#18794E") }
        val redPaint = Paint(monoPaint).apply { color = Color.parseColor("#B42318") }

        var pageNumber = 1
        var page = pdf.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
        var canvas = page.canvas
        var y = margin

        fun drawFooter() {
            canvas.drawLine(margin, pageHeight - 36f, pageWidth - margin, pageHeight - 36f, dividerPaint)
            canvas.drawText(
                "${MatherramBrandConfig.REPORT_FOOTER} · Folio ${invoice.folio}",
                margin,
                pageHeight - 22f,
                subtitlePaint,
            )
            canvas.drawText(
                "Página $pageNumber",
                pageWidth - margin - 45f,
                pageHeight - 22f,
                subtitlePaint,
            )
        }

        fun ensureSpace(requiredHeight: Float) {
            if (y + requiredHeight > pageHeight - 54f) {
                drawFooter()
                pdf.finishPage(page)
                pageNumber++
                page = pdf.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
                canvas = page.canvas
                y = margin
            }
        }

        // Top MATHERRAM header con logotipo oficial
        val headerBitmap = runCatching {
            BitmapFactory.decodeResource(context.resources, R.drawable.matherram_header_logo)
        }.getOrNull()
        if (headerBitmap != null) {
            val logoH = 34f
            val logoW = logoH * (headerBitmap.width.toFloat() / headerBitmap.height.coerceAtLeast(1).toFloat())
            canvas.drawBitmap(headerBitmap, null, RectF(margin, y, margin + logoW, y + logoH), null)
            headerBitmap.recycle()
            canvas.drawText("REPORTE FINAL DE RECEPCIÓN", margin + logoW + 10f, y + 22f, subtitlePaint)
        } else {
            canvas.drawRect(margin, y, margin + 5f, y + 32f, brandRedPaint)
            canvas.drawText(MatherramBrandConfig.COMPANY_NAME, margin + 12f, y + 14f, brandTitlePaint)
            canvas.drawText("REPORTE FINAL DE RECEPCIÓN DE MERCANCÍA", margin + 12f, y + 28f, subtitlePaint)
        }
        canvas.drawText("FOLIO: ${invoice.folio}", pageWidth - margin - 145f, y + 14f, sectionPaint)
        canvas.drawText(invoice.statusEnum.labelEs.uppercase(), pageWidth - margin - 145f, y + 28f, subtitlePaint)
        y += 44f
        canvas.drawLine(margin, y, pageWidth - margin, y, softBlackPaint)
        y += 14f

        // Metadata block
        val startStr = formatTimestamp(invoice.startedAt)
        val closeStr = formatTimestamp(invoice.closedAt)
        val elapsedStr = formatElapsed(invoice.startedAt, invoice.closedAt)
        val rfcPart = invoice.supplierRfc?.let { " ($it)" }.orEmpty()
        canvas.drawText("Proveedor: ${(invoice.supplierName + rfcPart).take(54)}", margin, y, bodyPaint)
        canvas.drawText("Origen: ${invoice.sourceTypeEnum.labelEs} · Fecha: ${invoice.invoiceDate}", pageWidth / 2f + 10f, y, bodyPaint)
        y += 13f
        canvas.drawText("Inicio recepción: $startStr", margin, y, bodyPaint)
        canvas.drawText("Cierre recepción: $closeStr", pageWidth / 2f + 10f, y, bodyPaint)
        y += 13f
        canvas.drawText("Tiempo transcurrido: $elapsedStr", margin, y, bodyPaint)
        canvas.drawText("Cerró: ${invoice.closedByName ?: "En proceso"}", pageWidth / 2f + 10f, y, bodyPaint)
        y += 18f

        // KPI Summary Strip
        canvas.drawRect(margin, y, pageWidth - margin, y + 66f, headerBgPaint)
        val colW = (pageWidth - 2 * margin) / 4f
        val kpis = listOf(
            "AVANCE REVISIÓN" to ReceptionCalculator.formatPercent(totals.reviewProgressPercent),
            "EXACTITUD" to ReceptionCalculator.formatPercent(totals.accuracyPercent),
            "CÓDIGOS (OK/DIF)" to "${totals.reviewedCodes}/${totals.totalCodes} (${totals.correctCodes}/${totals.discrepancyCodes})",
            "PIEZAS RECIBIDAS" to "${totals.totalReceivedPieces} / ${totals.totalExpectedPieces}",
        )
        kpis.forEachIndexed { idx, (label, value) ->
            val x = margin + 8f + idx * colW
            canvas.drawText(label, x, y + 16f, subtitlePaint)
            canvas.drawText(value, x, y + 32f, sectionPaint)
        }
        val kpisRow2 = listOf(
            "ANAQUEL / GANCHO" to "${totals.totalShelfPieces} pzas",
            "BODEGAS (M1–M1000)" to "${totals.totalWarehousePieces} pzas",
            "FALTANTES" to "${totals.totalShortagePieces} pzas (${totals.shortageCodes} cód.)",
            "MOVIMIENTOS" to "${totals.movementCount} reg. (${totals.overageCodes} sob.)",
        )
        kpisRow2.forEachIndexed { idx, (label, value) ->
            val x = margin + 8f + idx * colW
            canvas.drawText(label, x, y + 48f, subtitlePaint)
            canvas.drawText(value, x, y + 60f, bodyPaint)
        }
        y += 80f

        // Employee Participation Table
        if (employeeSummary.isNotEmpty()) {
            ensureSpace(40f + employeeSummary.size * 15f)
            canvas.drawText("PARTICIPACIÓN DE EMPLEADOS", margin, y, sectionPaint)
            y += 12f
            canvas.drawRect(margin, y, pageWidth - margin, y + 16f, headerBgPaint)
            canvas.drawText("Empleado", margin + 4f, y + 11f, bodyPaint)
            canvas.drawText("Movs", margin + 175f, y + 11f, bodyPaint)
            canvas.drawText("Partidas", margin + 220f, y + 11f, bodyPaint)
            canvas.drawText("Recibido", margin + 275f, y + 11f, bodyPaint)
            canvas.drawText("Anaquel", margin + 335f, y + 11f, bodyPaint)
            canvas.drawText("Bodega", margin + 390f, y + 11f, bodyPaint)
            canvas.drawText("Bodegas asignadas", margin + 445f, y + 11f, bodyPaint)
            y += 20f

            employeeSummary.forEach { emp ->
                ensureSpace(16f)
                val whSummary = emp.warehouseIds.joinToString(",").ifBlank { "—" }.take(15)
                canvas.drawText(emp.employeeName.take(27), margin + 4f, y + 8f, bodyPaint)
                canvas.drawText("${emp.movementCount}", margin + 175f, y + 8f, monoPaint)
                canvas.drawText("${emp.distinctItemsCount}", margin + 220f, y + 8f, monoPaint)
                canvas.drawText("${emp.totalReceivedPieces}", margin + 275f, y + 8f, monoPaint)
                canvas.drawText("${emp.totalShelfPieces}", margin + 335f, y + 8f, monoPaint)
                canvas.drawText("${emp.totalWarehousePieces}", margin + 390f, y + 8f, monoPaint)
                canvas.drawText(whSummary, margin + 445f, y + 8f, subtitlePaint)
                y += 14f
            }
            y += 10f
        }

        // Warehouse distribution summary across all M1..M1000 movements
        val activeMovements = movements.filter { it.status != "SUPERSEDED" }
        val warehouseAgg = linkedMapOf<String, Long>()
        activeMovements.forEach { mv ->
            mv.allocations.forEach { alloc ->
                if (alloc.warehouseId.isNotBlank() && alloc.quantity > 0L) {
                    warehouseAgg[alloc.warehouseId] = (warehouseAgg[alloc.warehouseId] ?: 0L) + alloc.quantity
                }
            }
        }
        if (warehouseAgg.isNotEmpty()) {
            val entries = warehouseAgg.entries.map { "${it.key}: ${it.value} pzas" }
            val wrappedLines = mutableListOf<String>()
            var currentLine = StringBuilder()
            entries.forEach { token ->
                if (currentLine.isEmpty()) {
                    currentLine.append(token)
                } else if (currentLine.length + 3 + token.length <= 100) {
                    currentLine.append(" · ").append(token)
                } else {
                    wrappedLines.add(currentLine.toString())
                    currentLine = StringBuilder(token)
                }
            }
            if (currentLine.isNotEmpty()) wrappedLines.add(currentLine.toString())

            ensureSpace(24f + wrappedLines.size * 12f)
            canvas.drawText("DISTRIBUCIÓN POR BODEGAS (M1–M1000)", margin, y, sectionPaint)
            y += 13f
            wrappedLines.forEach { line ->
                ensureSpace(14f)
                canvas.drawText(line, margin, y, bodyPaint)
                y += 12f
            }
            y += 4f
        }

        // Item-by-item Detail Table
        val activeItems = items.filter { !it.excludedNonInventory }
        ensureSpace(40f)
        canvas.drawText("DETALLE POR ARTÍCULO (${activeItems.size} inventariables)", margin, y, sectionPaint)
        y += 12f

        fun drawItemsTableHeader() {
            canvas.drawRect(margin, y, pageWidth - margin, y + 16f, headerBgPaint)
            canvas.drawText("Código", margin + 2f, y + 11f, bodyPaint)
            canvas.drawText("Descripción / Catálogo", margin + 76f, y + 11f, bodyPaint)
            canvas.drawText("Fact.", margin + 255f, y + 11f, bodyPaint)
            canvas.drawText("Rec.", margin + 288f, y + 11f, bodyPaint)
            canvas.drawText("Dif.", margin + 322f, y + 11f, bodyPaint)
            canvas.drawText("Anaq.", margin + 356f, y + 11f, bodyPaint)
            canvas.drawText("Bod.", margin + 392f, y + 11f, bodyPaint)
            canvas.drawText("Ubicación / Movs", margin + 428f, y + 11f, bodyPaint)
            y += 20f
        }

        drawItemsTableHeader()
        activeItems.forEach { item ->
            val agg = ReceptionCalculator.aggregateItemMovements(item, activeMovements, invoiceIsClosed = isClosed)
            val itemMoves = activeMovements.filter { it.itemId == item.id }
            val extraRows = (if (itemMoves.isNotEmpty()) itemMoves.size else 0) +
                (if (!item.observations.isNullOrBlank()) 1 else 0)
            if (y + 22f + extraRows * 10f > pageHeight - 54f) {
                drawFooter()
                pdf.finishPage(page)
                pageNumber++
                page = pdf.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
                canvas = page.canvas
                y = margin
                drawItemsTableHeader()
            }
            val hasData = agg.movementCount > 0 || item.statusEnum.isCounted()
            val diff = if (hasData) agg.difference else null
            val diffStr = when {
                diff == null -> "—"
                diff > 0L -> "+$diff"
                else -> "$diff"
            }
            val diffPaint = when {
                diff == null -> monoPaint
                diff == 0L -> greenPaint
                else -> redPaint
            }
            val whLoc = item.warehouseSummary?.takeIf { it.isNotBlank() }
                ?: agg.warehouseBreakdown.entries.joinToString(",") { "${it.key}:${it.value}" }.ifBlank { "Anaquel" }

            val displayDesc = item.matchedProductName?.takeIf { it.isNotBlank() } ?: item.description
            canvas.drawText(item.productCode.take(12), margin + 2f, y + 8f, monoPaint)
            canvas.drawText(displayDesc.take(31), margin + 76f, y + 8f, bodyPaint)
            canvas.drawText("${item.expectedQuantity}", margin + 255f, y + 8f, monoPaint)
            canvas.drawText(if (hasData) "${agg.totalReceived}" else "—", margin + 288f, y + 8f, monoPaint)
            canvas.drawText(diffStr, margin + 322f, y + 8f, diffPaint)
            canvas.drawText(if (hasData) "${agg.totalShelf}" else "—", margin + 356f, y + 8f, monoPaint)
            canvas.drawText(if (hasData) "${agg.totalWarehouse}" else "—", margin + 392f, y + 8f, monoPaint)
            canvas.drawText(whLoc.take(19), margin + 428f, y + 8f, subtitlePaint)
            y += 12f

            if (itemMoves.isNotEmpty()) {
                itemMoves.forEach { mv ->
                    if (y + 14f > pageHeight - 54f) {
                        drawFooter()
                        pdf.finishPage(page)
                        pageNumber++
                        page = pdf.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
                        canvas = page.canvas
                        y = margin
                        drawItemsTableHeader()
                    }
                    val mvTime = if (mv.receivedAtDeviceMs > 0L) timeFormat.format(Date(mv.receivedAtDeviceMs)) else "—"
                    val allocTxt = mv.allocations.joinToString(", ") { a ->
                        buildString {
                            append("${a.warehouseId}:${a.quantity}p")
                            if (!a.boxOrLotId.isNullOrBlank()) append(" [Lote ${a.boxOrLotId}]")
                        }
                    }.ifBlank { "Todo exhibido" }
                    canvas.drawText(
                        "↳ ${mv.employeeName.take(18)} ($mvTime): ${mv.receivedQuantity} pzas (Anaq ${mv.shelfQuantity} / $allocTxt)".take(96),
                        margin + 18f,
                        y + 6f,
                        subtitlePaint,
                    )
                    y += 10f
                }
            }
            if (!item.observations.isNullOrBlank()) {
                canvas.drawText("Obs: ${item.observations.take(88)}", margin + 76f, y + 6f, subtitlePaint)
                y += 10f
            }
            canvas.drawLine(margin, y + 2f, pageWidth - margin, y + 2f, dividerPaint)
            y += 6f
        }

        // Incidents, supplier variances vs capture corrections
        val captureIncidents = incidents.filter {
            it.category == "CAPTURE_ERROR" || it.typeEnum == IncidentType.CORRECTION_REQUEST
        }
        val supplierIncidents = incidents.filter { it !in captureIncidents }
        if (incidents.isNotEmpty() || !invoice.closureNotes.isNullOrBlank()) {
            ensureSpace(50f)
            y += 8f
            canvas.drawText("INCIDENCIAS, CORRECCIONES Y NOTAS DE CIERRE", margin, y, sectionPaint)
            y += 14f
            if (!invoice.closureNotes.isNullOrBlank()) {
                canvas.drawText("Notas de cierre: ${invoice.closureNotes.take(100)}", margin, y, bodyPaint)
                y += 13f
            }
            if (supplierIncidents.isNotEmpty()) {
                canvas.drawText("Diferencias con proveedor (${supplierIncidents.size}):", margin, y, bodyPaint)
                y += 12f
                supplierIncidents.forEach { inc ->
                    ensureSpace(14f)
                    canvas.drawText(
                        "• [${inc.typeEnum.labelEs} / ${inc.statusEnum.labelEs}] ${inc.productCode}: ${inc.reason.take(78)}",
                        margin + 8f,
                        y,
                        bodyPaint,
                    )
                    y += 12f
                }
            }
            if (captureIncidents.isNotEmpty()) {
                canvas.drawText("Correcciones de captura interna (${captureIncidents.size}):", margin, y, bodyPaint)
                y += 12f
                captureIncidents.forEach { inc ->
                    ensureSpace(14f)
                    canvas.drawText(
                        "• [${inc.statusEnum.labelEs}] ${inc.productCode} (${inc.reportedByName}): ${inc.reason.take(74)}",
                        margin + 8f,
                        y,
                        bodyPaint,
                    )
                    y += 12f
                }
            }
        }

        // Optional compressed evidence thumbnails section
        if (includeThumbnails && evidencePhotos.isNotEmpty()) {
            ensureSpace(140f)
            y += 10f
            canvas.drawText("EVIDENCIA FOTOGRÁFICA EN BODEGA (${evidencePhotos.size} capturas)", margin, y, sectionPaint)
            y += 14f

            val cardW = 122f
            val cardH = 124f
            var col = 0
            evidencePhotos.forEach { photo ->
                if (col == 0) {
                    ensureSpace(cardH + 10f)
                }
                val x = margin + col * (cardW + 10f)
                canvas.drawRect(x, y, x + cardW, y + cardH, headerBgPaint)
                val bytes = evidenceThumbnails[photo.photoId]
                val bmp = bytes?.let { runCatching { BitmapFactory.decodeByteArray(it, 0, it.size) }.getOrNull() }
                if (bmp != null) {
                    canvas.drawBitmap(bmp, null, RectF(x + 4f, y + 4f, x + cardW - 4f, y + 84f), null)
                    bmp.recycle()
                } else {
                    canvas.drawText("Sin vista previa", x + 12f, y + 44f, subtitlePaint)
                }
                canvas.drawText("${photo.warehouseId} · ${photo.storedQuantity} pzas", x + 4f, y + 96f, bodyPaint)
                canvas.drawText(photo.productCode.take(16), x + 4f, y + 107f, monoPaint)
                canvas.drawText(photo.employeeName.take(18), x + 4f, y + 118f, subtitlePaint)

                col++
                if (col >= 4) {
                    col = 0
                    y += cardH + 10f
                }
            }
            if (col > 0) {
                y += cardH + 10f
            }
        }

        drawFooter()
        pdf.finishPage(page)

        FileOutputStream(outFile).use { fos ->
            pdf.writeTo(fos)
        }
        pdf.close()
        return outFile
    }

    fun generateReceptionCsv(
        invoice: Invoice,
        items: List<InvoiceItem>,
        movements: List<ReceptionMovement> = emptyList(),
    ): File {
        val reportsDir = File(context.cacheDir, "reports").apply { mkdirs() }
        val safeFolio = invoice.folio.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(32)
        val outFile = File(reportsDir, "MATHERRAM_Recepcion_${safeFolio}.csv")

        val sb = StringBuilder()
        sb.append('\uFEFF')
        sb.appendLine("Folio,Proveedor,FechaFactura,EstadoFactura,CodigoFactura,IdCatalogoInterno,NombreCatalogo,Codigo1,Codigo2,DescripcionFactura,Unidad,Facturado,RecibidoTotal,Diferencia,Anaquel,BodegaTotal,UbicacionesBodega,Movimientos,EstadoPartida,ResponsablePrincipal,HoraUltimoRegistro,Observaciones")
        val isClosed = invoice.statusEnum.isTerminal()
        items.filter { !it.excludedNonInventory }.forEach { item ->
            val agg = ReceptionCalculator.aggregateItemMovements(item, movements, invoiceIsClosed = isClosed)
            val hora = item.countedAt?.toDate()?.let { dateTimeFormat.format(it) }.orEmpty()
            val whText = item.warehouseSummary?.takeIf { it.isNotBlank() }
                ?: agg.warehouseBreakdown.entries.joinToString(" | ") { "${it.key}: ${it.value}" }
            val hasData = agg.movementCount > 0 || item.statusEnum.isCounted()
            sb.appendLine(
                listOf(
                    invoice.folio,
                    invoice.supplierName,
                    invoice.invoiceDate,
                    invoice.statusEnum.labelEs,
                    asExcelText(item.productCode),
                    item.internalProductId.orEmpty(),
                    item.matchedProductName.orEmpty(),
                    asExcelText(item.catalogCode1.orEmpty()),
                    asExcelText(item.catalogCode2.orEmpty()),
                    item.description,
                    item.unitOfMeasure ?: "PZA",
                    item.expectedQuantity.toString(),
                    if (hasData) agg.totalReceived.toString() else "",
                    if (hasData) agg.difference.toString() else "",
                    if (hasData) agg.totalShelf.toString() else "",
                    if (hasData) agg.totalWarehouse.toString() else "",
                    whText,
                    agg.movementCount.toString(),
                    agg.status.labelEs,
                    item.countedByName.orEmpty(),
                    hora,
                    item.observations.orEmpty(),
                ).joinToString(",") { escapeCsv(it) },
            )
        }

        if (movements.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("DETALLE DE MOVIMIENTOS INDIVIDUALES")
            sb.appendLine("OperationId,CodigoFactura,IdCatalogo,Empleado,Tipo,Recibido,Anaquel,Bodega,BodegasDestino,LoteCaja,FechaHora,Estado,Observaciones")
            movements.forEach { mv ->
                val mvTime = if (mv.receivedAtDeviceMs > 0L) dateTimeFormat.format(Date(mv.receivedAtDeviceMs)) else formatTimestamp(mv.createdAt)
                val dest = mv.allocations.joinToString(" | ") { "${it.warehouseId}:${it.quantity}p" }
                sb.appendLine(
                    listOf(
                        mv.operationId,
                        asExcelText(mv.providerCode),
                        mv.internalProductId.orEmpty(),
                        mv.employeeName,
                        mv.recordType,
                        mv.receivedQuantity.toString(),
                        mv.shelfQuantity.toString(),
                        mv.warehouseQuantity.toString(),
                        dest,
                        mv.boxOrLotId.orEmpty(),
                        mvTime,
                        mv.status,
                        mv.observations.orEmpty(),
                    ).joinToString(",") { escapeCsv(it) },
                )
            }
        }

        outFile.writeText(sb.toString(), Charsets.UTF_8)
        return outFile
    }

    fun generateConsolidatedCsv(invoices: List<Invoice>): File {
        val reportsDir = File(context.cacheDir, "reports").apply { mkdirs() }
        val outFile = File(reportsDir, "MATHERRAM_Consolidado_Recepciones.csv")

        val sb = StringBuilder()
        sb.append('\uFEFF')
        sb.appendLine("Folio,Origen,Proveedor,FechaFactura,Estado,TotalCodigos,CodigosRevisados,CodigosCorrectos,CodigosFaltantes,CodigosSobrantes,AvancePct,ExactitudPct,PiezasFacturadas,PiezasRecibidas,PiezasFaltantes,PiezasSobrantes,Anaquel,Bodega,Movimientos,Participantes,Cerro")
        invoices.forEach { inv ->
            sb.appendLine(
                listOf(
                    inv.folio,
                    inv.sourceTypeEnum.labelEs,
                    inv.supplierName,
                    inv.invoiceDate,
                    inv.statusEnum.labelEs,
                    inv.totalCodes.toString(),
                    inv.reviewedCodes.toString(),
                    inv.correctCodes.toString(),
                    inv.shortageCodes.toString(),
                    inv.overageCodes.toString(),
                    ReceptionCalculator.formatPercent(inv.reviewProgressPercent),
                    ReceptionCalculator.formatPercent(inv.accuracyPercent),
                    inv.totalExpectedPieces.toString(),
                    inv.totalReceivedPieces.toString(),
                    inv.totalShortagePieces.toString(),
                    inv.totalOveragePieces.toString(),
                    inv.totalShelfPieces.toString(),
                    inv.totalWarehousePieces.toString(),
                    inv.movementCount.toString(),
                    inv.participantNames.joinToString(" | "),
                    inv.closedByName.orEmpty(),
                ).joinToString(",") { escapeCsv(it) },
            )
        }
        outFile.writeText(sb.toString(), Charsets.UTF_8)
        return outFile
    }

    fun shareFile(file: File, mimeType: String, chooserTitle: String) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, chooserTitle).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }

    private fun asExcelText(code: String): String =
        if (code.isBlank()) "" else "=\"${code.replace("\"", "\"\"")}\""

    private fun escapeCsv(value: String): String {
        if (value.startsWith("=\"") && value.endsWith("\"")) return value
        val normalized = value.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ')
        val isPlainNegativeNumber = NEGATIVE_NUMBER_REGEX.matches(normalized)
        val firstChar = normalized.firstOrNull()
        val needsFormulaGuard = !isPlainNegativeNumber &&
            firstChar != null &&
            (firstChar == '=' || firstChar == '+' || firstChar == '-' || firstChar == '@' || firstChar == '\t')
        val safeValue = if (needsFormulaGuard) "'$normalized" else normalized
        val needsQuotes = safeValue.contains(",") || safeValue.contains("\"") || safeValue.contains("\n") || safeValue.contains("\r") || needsFormulaGuard
        return if (needsQuotes) "\"${safeValue.replace("\"", "\"\"")}\"" else safeValue
    }

    companion object {
        private val NEGATIVE_NUMBER_REGEX = Regex("^-\\d+(\\.\\d+)?$")
    }

    private fun formatTimestamp(ts: Timestamp?): String =
        ts?.toDate()?.let { dateTimeFormat.format(it) } ?: "—"

    private fun formatElapsed(start: Timestamp?, end: Timestamp?): String {
        if (start == null) return "—"
        val endMs = (end?.toDate() ?: Date()).time
        val diffMs = (endMs - start.toDate().time).coerceAtLeast(0L)
        val hours = TimeUnit.MILLISECONDS.toHours(diffMs)
        val minutes = TimeUnit.MILLISECONDS.toMinutes(diffMs) % 60
        return if (hours > 0) "${hours}h ${minutes}m" else "${minutes} min"
    }
}
