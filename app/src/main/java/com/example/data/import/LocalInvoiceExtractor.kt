package com.example.data.import

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Log
import com.example.data.import.StructuredDocumentParser.PositionedToken
import com.example.data.import.StructuredDocumentParser.VisualColumnPreviewRow
import com.example.domain.model.ExtractedInvoiceDraft
import com.example.domain.model.InvoiceSourceType
import com.example.domain.model.SupplierParsingRule
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.StringWriter
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

private const val TAG = "LocalInvoiceExtractor"
private const val OCR_RENDER_WIDTH_PX = 1400
private const val PREVIEW_RENDER_WIDTH_PX = 1080
private const val MIN_DIGITAL_CHARS_PER_PAGE = 40
private const val MIN_DIGITAL_TOKENS_PER_PAGE = 8

data class LocalPdfExtractionResult(
    val draft: ExtractedInvoiceDraft,
    val tokensByPage: Map<Int, List<PositionedToken>>,
    val previewRows: List<VisualColumnPreviewRow>,
    val layoutSignature: String,
    val appliedRule: SupplierParsingRule?,
    val warnings: List<String>,
    val digitalPagesCount: Int,
    val ocrPagesCount: Int,
    val failedOcrPages: List<Int> = emptyList(),
)

/**
 * Extractor 100% local y gratuito de facturas PDF (digitales y escaneadas) para MATHERRAM:
 * - PDF digital con texto seleccionable: lectura nativa de flujo de texto y coordenadas X/Y
 *   mediante PDFBox-Android (Apache 2.0), sin renderizar a imagen ni usar APIs en la nube.
 * - PDF escaneado o páginas sin texto seleccionable: renderizado temporal por página con PdfRenderer
 *   y reconocimiento de texto offline en dispositivo mediante ML Kit Text Recognition (Latin),
 *   reciclando inmediatamente los bitmaps sin almacenar imágenes OCR en Storage.
 */
class LocalInvoiceExtractor(private val context: Context) {

    private val pdfBoxInitialized = AtomicBoolean(false)

    private val localTextRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private fun ensurePdfBoxInitialized() {
        if (pdfBoxInitialized.compareAndSet(false, true)) {
            runCatching {
                PDFBoxResourceLoader.init(context.applicationContext)
            }.onFailure {
                pdfBoxInitialized.set(false)
                Log.w(TAG, "No se pudo inicializar PDFBoxResourceLoader; se usará OCR local si aplica", it)
            }
        }
    }

    suspend fun extractFromPdfUri(
        uri: Uri,
        sourceType: InvoiceSourceType = InvoiceSourceType.PDF,
        knownSupplierRules: List<SupplierParsingRule> = emptyList(),
        onProgress: (String) -> Unit,
    ): Result<LocalPdfExtractionResult> = withContext(Dispatchers.IO) {
        try {
            onProgress("Verificando documento PDF…")
            val maxPdfBytes = 25L * 1024L * 1024L
            val preSize = resolveUriByteSize(uri)
            if (preSize != null && preSize > maxPdfBytes) {
                return@withContext Result.failure(
                    IllegalArgumentException("El archivo PDF supera el límite operativo de 25 MB."),
                )
            }
            val rawBytes = readUriWithLimit(uri, maxPdfBytes)
                ?: return@withContext Result.failure(IllegalArgumentException("No se pudo leer el archivo seleccionado."))

            if (rawBytes.size < 8 || !isPdfHeader(rawBytes)) {
                return@withContext Result.failure(
                    IllegalArgumentException("El archivo seleccionado no es un documento PDF válido."),
                )
            }

            onProgress("Optimizando estructura PDF localmente…")
            ensurePdfBoxInitialized()
            val originalSha256 = computeSha256Hex(rawBytes)
            val optResult = PdfOptimizer.optimizePdfBytes(rawBytes, context)
            val effectiveBytes = optResult.bytes
            val sha256 = computeSha256Hex(effectiveBytes)
            val displayName = resolveFileName(uri) ?: "factura_${sha256.take(8)}.pdf"
            val invoicesDir = File(context.filesDir, "invoices").apply { mkdirs() }
            val localFile = File(invoicesDir, "$sha256.pdf")
            FileOutputStream(localFile).use { it.write(effectiveBytes) }
            val localOriginalFile = if (sha256 != originalSha256) {
                File(invoicesDir, "${originalSha256}_orig.pdf").also { orig ->
                    if (!orig.exists()) FileOutputStream(orig).use { it.write(rawBytes) }
                }
            } else {
                localFile
            }
            if (optResult.status == PdfOptimizationStatus.OPTIMIZED && optResult.originalBytes > optResult.finalBytes) {
                Log.i(
                    TAG,
                    "PDF optimizado sin pérdida: ${optResult.originalBytes} B -> ${optResult.finalBytes} B (${optResult.kind})",
                )
            }

            val tokensByPage = linkedMapOf<Int, List<PositionedToken>>()
            var digitalPages = 0
            var ocrPages = 0
            val failedOcrPages = mutableListOf<Int>()
            var pageCount = 0

            // Paso 1: Intentar extracción digital nativa con coordenadas X/Y vía PDFBox-Android
            val digitalPagesNeedOcr = mutableListOf<Int>()
            val pdfBoxSuccess = runCatching {
                PDDocument.load(localFile).use { doc ->
                    pageCount = doc.numberOfPages
                    for (pageIdx in 0 until pageCount) {
                        currentCoroutineContext().ensureActive()
                        val pageNum = pageIdx + 1
                        onProgress("Leyendo texto estructurado página $pageNum de $pageCount…")
                        val tokens = extractDigitalTokensFromPage(doc, pageNum)
                        val charCount = tokens.sumOf { it.text.replace(" ", "").length }
                        if (tokens.size >= MIN_DIGITAL_TOKENS_PER_PAGE && charCount >= MIN_DIGITAL_CHARS_PER_PAGE) {
                            tokensByPage[pageNum] = tokens
                            digitalPages++
                        } else {
                            digitalPagesNeedOcr.add(pageIdx)
                        }
                    }
                }
            }.isSuccess

            // Paso 2: Si algunas o todas las páginas son escaneadas / sin texto seleccionable, OCR offline por página
            if (!pdfBoxSuccess || digitalPagesNeedOcr.isNotEmpty() || pageCount <= 0) {
                ParcelFileDescriptor.open(localFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    PdfRenderer(pfd).use { renderer ->
                        if (pageCount <= 0) pageCount = renderer.pageCount
                        if (pageCount <= 0) {
                            return@withContext Result.failure(
                                IllegalArgumentException("El documento PDF no contiene páginas legibles."),
                            )
                        }
                        val targetIndices = if (!pdfBoxSuccess) {
                            (0 until pageCount).toList()
                        } else {
                            digitalPagesNeedOcr
                        }

                        for (pageIdx in targetIndices) {
                            currentCoroutineContext().ensureActive()
                            val pageNum = pageIdx + 1
                            onProgress("Ejecutando OCR local en página escaneada $pageNum de $pageCount…")
                            val bmp = renderPageToBitmap(renderer, pageIdx, targetWidth = OCR_RENDER_WIDTH_PX)
                            try {
                                val visionResult = runCatching {
                                    localTextRecognizer.process(InputImage.fromBitmap(bmp, 0)).await()
                                }
                                if (visionResult.isFailure) {
                                    Log.w(TAG, "Fallo OCR en página $pageNum", visionResult.exceptionOrNull())
                                    failedOcrPages.add(pageNum)
                                    tokensByPage[pageNum] = emptyList()
                                    continue
                                }
                                val visionText = visionResult.getOrNull()
                                val ocrTokens = mutableListOf<PositionedToken>()
                                visionText?.textBlocks?.forEach { block ->
                                    block.lines.forEach { line ->
                                        val elements = line.elements
                                        if (elements.isNotEmpty()) {
                                            elements.forEach { elem ->
                                                val box = elem.boundingBox
                                                val txt = elem.text.trim()
                                                if (box != null && txt.isNotEmpty()) {
                                                    ocrTokens.add(
                                                        PositionedToken(
                                                            text = txt,
                                                            x = box.left.toFloat(),
                                                            y = box.top.toFloat(),
                                                            width = box.width().toFloat().coerceAtLeast(4f),
                                                            height = box.height().toFloat().coerceAtLeast(8f),
                                                            page = pageNum,
                                                        ),
                                                    )
                                                }
                                            }
                                        } else {
                                            val box = line.boundingBox
                                            val txt = line.text.trim()
                                            if (box != null && txt.isNotEmpty()) {
                                                ocrTokens.add(
                                                    PositionedToken(
                                                        text = txt,
                                                        x = box.left.toFloat(),
                                                        y = box.top.toFloat(),
                                                        width = box.width().toFloat().coerceAtLeast(4f),
                                                        height = box.height().toFloat().coerceAtLeast(8f),
                                                        page = pageNum,
                                                    ),
                                                )
                                            }
                                        }
                                    }
                                }
                                tokensByPage[pageNum] = ocrTokens
                                ocrPages++
                            } finally {
                                // Libera inmediatamente la imagen temporal de OCR (nunca se sube a Storage)
                                if (!bmp.isRecycled) bmp.recycle()
                            }
                        }
                    }
                }
            }

            onProgress("Reconstruyendo tabla y partidas localmente…")
            val parsed = StructuredDocumentParser.parseDocument(
                tokensByPage = tokensByPage,
                fileName = displayName,
                knownSupplierRules = knownSupplierRules,
            )

            val combinedWarnings = parsed.warnings.toMutableList()
            if (failedOcrPages.isNotEmpty()) {
                combinedWarnings.add(
                    0,
                    "El reconocimiento OCR falló en la(s) página(s) ${failedOcrPages.joinToString(", ")}; revisa y completa esas partidas manualmente.",
                )
            }

            val modeSummary = buildString {
                when {
                    digitalPages > 0 && ocrPages == 0 && failedOcrPages.isEmpty() ->
                        append("PDF digital ($digitalPages pág.)")
                    ocrPages > 0 && digitalPages == 0 && failedOcrPages.isEmpty() ->
                        append("OCR local ML Kit ($ocrPages pág.)")
                    else ->
                        append("Híbrido local: $digitalPages pág. digitales + $ocrPages pág. OCR")
                }
                if (failedOcrPages.isNotEmpty()) {
                    append(" · ${failedOcrPages.size} pág. sin OCR")
                }
                parsed.appliedRule?.let { r ->
                    append(" · Plantilla ${r.templateId} (v${r.formatVersion})")
                }
            }

            val draft = ExtractedInvoiceDraft(
                folio = parsed.header.folio,
                serie = parsed.header.serie,
                supplierName = parsed.header.supplierName,
                supplierRfc = parsed.header.supplierRfc,
                invoiceDate = parsed.header.invoiceDate,
                fiscalUuid = parsed.header.fiscalUuid,
                sourceType = sourceType,
                fileSha256 = sha256,
                pdfFileName = displayName,
                localPdfPath = localFile.absolutePath,
                pageCount = pageCount.coerceAtLeast(1),
                items = parsed.items,
                extractionNote = modeSummary,
                appliedTemplateId = parsed.appliedRule?.templateId,
                localOriginalPdfPath = localOriginalFile.absolutePath,
                originalFileSha256 = originalSha256,
            )

            Result.success(
                LocalPdfExtractionResult(
                    draft = draft,
                    tokensByPage = tokensByPage,
                    previewRows = parsed.previewRows,
                    layoutSignature = parsed.layoutSignature,
                    appliedRule = parsed.appliedRule,
                    warnings = combinedWarnings,
                    digitalPagesCount = digitalPages,
                    ocrPagesCount = ocrPages,
                    failedOcrPages = failedOcrPages,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error en extracción local de PDF", e)
            Result.failure(
                IllegalStateException(
                    e.localizedMessage ?: "No se pudo leer el documento PDF localmente.",
                ),
            )
        }
    }

    private fun extractDigitalTokensFromPage(
        document: PDDocument,
        pageNum: Int,
    ): List<PositionedToken> {
        val captured = mutableListOf<PositionedToken>()
        val stripper = object : PDFTextStripper() {
            init {
                startPage = pageNum
                endPage = pageNum
                sortByPosition = true
            }

            override fun writeString(text: String?, textPositions: MutableList<TextPosition>?) {
                if (textPositions.isNullOrEmpty()) return
                val currentWord = StringBuilder()
                var startX = 0f
                var endX = 0f
                var anchorY = 0f
                var maxHeight = 8f

                fun flushWord() {
                    val word = currentWord.toString().trim()
                    if (word.isNotEmpty()) {
                        captured.add(
                            PositionedToken(
                                text = word,
                                x = startX,
                                y = anchorY,
                                width = (endX - startX).coerceAtLeast(3f),
                                height = maxHeight.coerceAtLeast(6f),
                                page = pageNum,
                            ),
                        )
                    }
                    currentWord.setLength(0)
                }

                for (pos in textPositions) {
                    val ch = pos.unicode ?: continue
                    val x = pos.xDirAdj
                    val y = pos.yDirAdj
                    val w = pos.widthDirAdj.coerceAtLeast(1f)
                    val h = pos.heightDir.coerceAtLeast(6f)

                    if (ch.isBlank()) {
                        flushWord()
                        continue
                    }

                    if (currentWord.isEmpty()) {
                        startX = x
                        endX = x + w
                        anchorY = y
                        maxHeight = h
                        currentWord.append(ch)
                    } else {
                        val gap = x - endX
                        val sameLine = abs(y - anchorY) <= maxOf(3.5f, maxHeight * 0.5f)
                        if (!sameLine || gap > maxOf(2.5f, maxHeight * 0.42f)) {
                            flushWord()
                            startX = x
                            endX = x + w
                            anchorY = y
                            maxHeight = h
                        } else {
                            endX = maxOf(endX, x + w)
                            maxHeight = maxOf(maxHeight, h)
                        }
                        currentWord.append(ch)
                    }
                }
                flushWord()
            }
        }
        stripper.writeText(document, StringWriter())
        return captured
    }

    suspend fun renderPreviewPage(localPdfPath: String, pageIndex: Int): Bitmap? = withContext(Dispatchers.IO) {
        val file = File(localPdfPath)
        if (!file.exists()) return@withContext null
        runCatching {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    if (pageIndex !in 0 until renderer.pageCount) return@runCatching null
                    renderPageToBitmap(renderer, pageIndex, targetWidth = PREVIEW_RENDER_WIDTH_PX)
                }
            }
        }.getOrNull()
    }

    private fun renderPageToBitmap(
        renderer: PdfRenderer,
        pageIndex: Int,
        targetWidth: Int,
    ): Bitmap {
        renderer.openPage(pageIndex).use { page ->
            val scale = targetWidth.toFloat() / page.width.coerceAtLeast(1).toFloat()
            val width = (page.width * scale).toInt().coerceIn(600, 1800)
            val height = (page.height * scale).toInt().coerceIn(600, 2600)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            return bitmap
        }
    }

    private fun isPdfHeader(bytes: ByteArray): Boolean {
        val header = String(bytes, 0, minOf(bytes.size, 16), Charsets.US_ASCII)
        return header.contains("%PDF-")
    }

    private fun computeSha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun resolveUriByteSize(uri: Uri): Long? {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) {
                    val sz = cursor.getLong(0)
                    if (sz > 0L) return sz
                }
            }
        }
        return runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                afd.length.takeIf { it > 0L }
            }
        }.getOrNull()
    }

    private fun readUriWithLimit(uri: Uri, maxBytes: Long): ByteArray? {
        val stream = context.contentResolver.openInputStream(uri) ?: return null
        return stream.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                total += read
                if (total > maxBytes) {
                    throw IllegalArgumentException("El archivo PDF supera el límite operativo de 25 MB.")
                }
                out.write(buf, 0, read)
            }
            out.toByteArray()
        }
    }

    private fun resolveFileName(uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
    }
}
