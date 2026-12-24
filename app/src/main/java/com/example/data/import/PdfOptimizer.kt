package com.example.data.import

import android.content.Context
import android.util.Log
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

enum class PdfDocumentKind {
    DIGITAL,
    SCANNED,
    MIXED,
    UNKNOWN,
}

enum class PdfOptimizationStatus {
    OPTIMIZED,
    SIGNED_PRESERVED,
    ORIGINAL_KEPT_NO_GAIN,
    ORIGINAL_KEPT_INTEGRITY,
    INVALID_INPUT,
}

data class PdfOptimizationResult(
    val bytes: ByteArray,
    val originalBytes: Int,
    val finalBytes: Int,
    val kind: PdfDocumentKind,
    val status: PdfOptimizationStatus,
    val isDigitallySigned: Boolean,
    val pageCount: Int,
    val extractedTextChars: Int,
    val reason: String,
) {
    val savedBytes: Int get() = (originalBytes - finalBytes).coerceAtLeast(0)
    val savedPercent: Double
        get() = if (originalBytes > 0) (savedBytes.toDouble() / originalBytes.toDouble()) * 100.0 else 0.0
}

/**
 * Optimizador local seguro y gratuito de documentos PDF para MATHERRAM:
 * - Detecta firmas digitales (AcroForm /Sig o signatureDictionaries) y conserva el binario intacto.
 * - Clasifica PDF digital, escaneado o mixto sin convertir documentos digitales en imágenes.
 * - Aplica compresión Flate lossless sobre streams sin comprimir preservando texto seleccionable.
 * - Verifica integridad (cabecera %PDF-, conteo de páginas y texto extraíble preservado) y solo reemplaza
 *   si el tamaño mejora de forma real (<= 97% y ahorro mínimo de 1 KB); de lo contrario conserva el original.
 */
object PdfOptimizer {

    private const val TAG = "PdfOptimizer"
    private const val MIN_DIGITAL_CHARS_PER_PAGE = 40
    private const val MIN_SAVINGS_RATIO = 0.97
    private const val MIN_SAVINGS_BYTES = 1024

    fun optimizePdfBytes(
        rawBytes: ByteArray,
        context: Context? = null,
    ): PdfOptimizationResult {
        if (rawBytes.size < 8 || !hasPdfHeader(rawBytes)) {
            return PdfOptimizationResult(
                bytes = rawBytes,
                originalBytes = rawBytes.size,
                finalBytes = rawBytes.size,
                kind = PdfDocumentKind.UNKNOWN,
                status = PdfOptimizationStatus.INVALID_INPUT,
                isDigitallySigned = false,
                pageCount = 0,
                extractedTextChars = 0,
                reason = "Archivo sin cabecera PDF válida.",
            )
        }

        if (context != null) {
            runCatching { PDFBoxResourceLoader.init(context.applicationContext) }
        }

        return runCatching {
            PDDocument.load(rawBytes).use { doc ->
                val pageCount = doc.numberOfPages.coerceAtLeast(0)
                val signed = detectDigitalSignature(doc)
                val analysis = classifyDocument(doc)

                if (signed) {
                    return@runCatching PdfOptimizationResult(
                        bytes = rawBytes,
                        originalBytes = rawBytes.size,
                        finalBytes = rawBytes.size,
                        kind = analysis.kind,
                        status = PdfOptimizationStatus.SIGNED_PRESERVED,
                        isDigitallySigned = true,
                        pageCount = pageCount,
                        extractedTextChars = analysis.totalTextChars,
                        reason = "PDF firmado digitalmente: original preservado sin modificaciones.",
                    )
                }

                if (doc.isEncrypted) {
                    return@runCatching PdfOptimizationResult(
                        bytes = rawBytes,
                        originalBytes = rawBytes.size,
                        finalBytes = rawBytes.size,
                        kind = analysis.kind,
                        status = PdfOptimizationStatus.ORIGINAL_KEPT_NO_GAIN,
                        isDigitallySigned = false,
                        pageCount = pageCount,
                        extractedTextChars = analysis.totalTextChars,
                        reason = "PDF protegido/cifrado: se conserva el original.",
                    )
                }

                // Recompresión Flate lossless sobre streams sin filtro de compresión y limpieza mínima segura
                val touchedStreams = compressUncompressedStreamsLossless(doc)
                if (touchedStreams == 0) {
                    // Incluso si los streams ya están comprimidos, guardamos una copia re-serializada limpia
                    // para probar si elimina bloques incrementales redundantes, manteniendo integridad total.
                }
                doc.documentInformation?.let { info ->
                    if (info.producer.isNullOrBlank()) {
                        info.producer = "MATHERRAM"
                    }
                }

                val out = ByteArrayOutputStream()
                doc.save(out)
                val candidate = out.toByteArray()

                if (!hasPdfHeader(candidate)) {
                    return@runCatching PdfOptimizationResult(
                        bytes = rawBytes,
                        originalBytes = rawBytes.size,
                        finalBytes = rawBytes.size,
                        kind = analysis.kind,
                        status = PdfOptimizationStatus.ORIGINAL_KEPT_INTEGRITY,
                        isDigitallySigned = false,
                        pageCount = pageCount,
                        extractedTextChars = analysis.totalTextChars,
                        reason = "Validación de cabecera fallida; se conserva el PDF original.",
                    )
                }

                val maxAllowed = (rawBytes.size * MIN_SAVINGS_RATIO).toInt()
                val actualSaved = rawBytes.size - candidate.size
                if (candidate.size >= maxAllowed || actualSaved < MIN_SAVINGS_BYTES) {
                    return@runCatching PdfOptimizationResult(
                        bytes = rawBytes,
                        originalBytes = rawBytes.size,
                        finalBytes = rawBytes.size,
                        kind = analysis.kind,
                        status = PdfOptimizationStatus.ORIGINAL_KEPT_NO_GAIN,
                        isDigitallySigned = false,
                        pageCount = pageCount,
                        extractedTextChars = analysis.totalTextChars,
                        reason = "Sin mejora significativa (${rawBytes.size} -> ${candidate.size} B); original conservado.",
                    )
                }

                // Verificación de integridad posterior: todas las páginas, texto y códigos preservados
                val integrityOk = verifyCandidateIntegrity(
                    candidate = candidate,
                    expectedPages = pageCount,
                    originalTextChars = analysis.totalTextChars,
                    originalCodeTokens = analysis.codeTokenCount,
                )
                if (!integrityOk) {
                    return@runCatching PdfOptimizationResult(
                        bytes = rawBytes,
                        originalBytes = rawBytes.size,
                        finalBytes = rawBytes.size,
                        kind = analysis.kind,
                        status = PdfOptimizationStatus.ORIGINAL_KEPT_INTEGRITY,
                        isDigitallySigned = false,
                        pageCount = pageCount,
                        extractedTextChars = analysis.totalTextChars,
                        reason = "Fallo en comprobación de fidelidad de texto o páginas; original conservado.",
                    )
                }

                PdfOptimizationResult(
                    bytes = candidate,
                    originalBytes = rawBytes.size,
                    finalBytes = candidate.size,
                    kind = analysis.kind,
                    status = PdfOptimizationStatus.OPTIMIZED,
                    isDigitallySigned = false,
                    pageCount = pageCount,
                    extractedTextChars = analysis.totalTextChars,
                    reason = "Optimizado sin pérdida ($touchedStreams streams Flate): ${rawBytes.size} B -> ${candidate.size} B.",
                )
            }
        }.getOrElse { err ->
            Log.w(TAG, "No se pudo optimizar PDF; conservando original", err)
            PdfOptimizationResult(
                bytes = rawBytes,
                originalBytes = rawBytes.size,
                finalBytes = rawBytes.size,
                kind = PdfDocumentKind.UNKNOWN,
                status = PdfOptimizationStatus.ORIGINAL_KEPT_INTEGRITY,
                isDigitallySigned = false,
                pageCount = 0,
                extractedTextChars = 0,
                reason = "Original conservado (${err.message ?: "error al inspeccionar PDF"}).",
            )
        }
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun detectDigitalSignature(doc: PDDocument): Boolean {
        if (runCatching { doc.signatureDictionaries.isNotEmpty() }.getOrDefault(false)) return true
        if (runCatching { doc.signatureFields.isNotEmpty() }.getOrDefault(false)) return true
        val acroForm = doc.documentCatalog?.acroForm ?: return false
        val sigFlags = acroForm.cosObject.getInt(COSName.getPDFName("SigFlags"), 0)
        return sigFlags > 0
    }

    private data class DocClassification(
        val kind: PdfDocumentKind,
        val totalTextChars: Int,
        val codeTokenCount: Int,
    )

    private val CODE_OR_QTY_TOKEN_REGEX = Regex("[A-Za-z0-9]{3,}")

    private fun classifyDocument(doc: PDDocument): DocClassification {
        val pages = doc.numberOfPages.coerceAtLeast(0)
        if (pages == 0) return DocClassification(PdfDocumentKind.UNKNOWN, 0, 0)
        var digitalPages = 0
        var imageOnlyPages = 0
        var totalChars = 0
        var totalCodeTokens = 0
        for (idx in 0 until pages) {
            val pageNum = idx + 1
            val rawText = runCatching {
                PDFTextStripper().apply {
                    startPage = pageNum
                    endPage = pageNum
                }.getText(doc)
            }.getOrDefault("")
            val textChars = rawText.replace(Regex("\\s+"), "").length
            totalChars += textChars
            totalCodeTokens += CODE_OR_QTY_TOKEN_REGEX.findAll(rawText).count()
            val hasImages = pageHasImages(doc.getPage(idx))
            when {
                textChars >= MIN_DIGITAL_CHARS_PER_PAGE -> digitalPages++
                hasImages -> imageOnlyPages++
            }
        }
        val kind = when {
            digitalPages > 0 && imageOnlyPages == 0 -> PdfDocumentKind.DIGITAL
            imageOnlyPages > 0 && digitalPages == 0 -> PdfDocumentKind.SCANNED
            digitalPages > 0 && imageOnlyPages > 0 -> PdfDocumentKind.MIXED
            totalChars > 0 -> PdfDocumentKind.DIGITAL
            else -> PdfDocumentKind.SCANNED
        }
        return DocClassification(kind, totalChars, totalCodeTokens)
    }

    private fun pageHasImages(page: PDPage): Boolean = runCatching {
        val resources = page.resources ?: return false
        resources.xObjectNames.any { name ->
            runCatching { resources.getXObject(name) is PDImageXObject }.getOrDefault(false)
        }
    }.getOrDefault(false)

    private fun compressUncompressedStreamsLossless(doc: PDDocument): Int {
        var compressedCount = 0
        val cosDoc = doc.document ?: return 0
        for (obj in cosDoc.objects) {
            val base: COSBase = runCatching { obj.getObject() }.getOrNull() ?: continue
            if (base !is COSStream) continue
            if (base.containsKey(COSName.FILTER)) continue
            // Evita recomprimir streams diminutos donde el encabezado Flate empeoraría el tamaño
            val rawLen = base.length
            if (rawLen in 0..128) continue
            runCatching {
                val raw = base.createInputStream().use { it.readBytes() }
                if (raw.size > 128) {
                    base.createOutputStream(COSName.FLATE_DECODE).use { out ->
                        out.write(raw)
                    }
                    compressedCount++
                }
            }
        }
        return compressedCount
    }

    private fun verifyCandidateIntegrity(
        candidate: ByteArray,
        expectedPages: Int,
        originalTextChars: Int,
        originalCodeTokens: Int = 0,
    ): Boolean = runCatching {
        PDDocument.load(candidate).use { checkDoc ->
            if (checkDoc.numberOfPages != expectedPages) return false
            if (originalTextChars > 0 || originalCodeTokens > 0) {
                var candidateChars = 0
                var candidateCodeTokens = 0
                for (idx in 0 until expectedPages) {
                    val pageNum = idx + 1
                    val rawText = runCatching {
                        PDFTextStripper().apply {
                            startPage = pageNum
                            endPage = pageNum
                        }.getText(checkDoc)
                    }.getOrDefault("")
                    candidateChars += rawText.replace(Regex("\\s+"), "").length
                    candidateCodeTokens += CODE_OR_QTY_TOKEN_REGEX.findAll(rawText).count()
                }
                if (originalTextChars > 0 && candidateChars < (originalTextChars * 0.95).toInt()) {
                    return false
                }
                if (originalCodeTokens > 0 && candidateCodeTokens < (originalCodeTokens * 0.98).toInt()) {
                    return false
                }
            }
            true
        }
    }.getOrDefault(false)

    private fun hasPdfHeader(bytes: ByteArray): Boolean {
        val header = String(bytes, 0, minOf(bytes.size, 32), Charsets.US_ASCII)
        return header.contains("%PDF-")
    }
}
