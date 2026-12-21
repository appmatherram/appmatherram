package com.example.data.import

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * Constructor local de documentos PDF multipágina a partir de capturas escaneadas
 * con Google ML Kit Document Scanner o cámara nativa de respaldo, permitiendo reordenar,
 * rotar, eliminar páginas y enviarlas exactamente al flujo de extracción PDF.
 */
object DocumentScanPdfBuilder {

    fun buildMlKitScannerOptions(pageLimit: Int = 20): GmsDocumentScannerOptions =
        GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setPageLimit(pageLimit)
            .setResultFormats(
                GmsDocumentScannerOptions.RESULT_FORMAT_PDF,
                GmsDocumentScannerOptions.RESULT_FORMAT_JPEG,
            )
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build()

    fun getScannerClient(pageLimit: Int = 20) =
        GmsDocumentScanning.getClient(buildMlKitScannerOptions(pageLimit))

    fun extractScannedPageUris(result: GmsDocumentScanningResult): List<Uri> =
        result.pages?.map { it.imageUri }.orEmpty()

    suspend fun buildMultiPagePdfFromImages(
        context: Context,
        imageUris: List<Uri>,
        rotationDegreesByUri: Map<Uri, Int> = emptyMap(),
    ): Result<Uri> = withContext(Dispatchers.IO) {
        try {
            if (imageUris.isEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("Agrega al menos una página escaneada."))
            }

            val pdfDocument = PdfDocument()
            try {
                imageUris.forEachIndexed { idx, uri ->
                    val bitmap = decodeOrientedBitmap(context, uri, extraRotation = rotationDegreesByUri[uri] ?: 0)
                        ?: throw IllegalStateException("No se pudo procesar la página ${idx + 1}.")
                    try {
                        val targetWidth = 1150
                        val scale = targetWidth.toFloat() / bitmap.width.coerceAtLeast(1).toFloat()
                        val targetHeight = (bitmap.height * scale).toInt().coerceIn(400, 2100)
                        val scaled = Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true)
                        val compressed = try {
                            val jpegOut = java.io.ByteArrayOutputStream()
                            var quality = 74
                            scaled.compress(Bitmap.CompressFormat.JPEG, quality, jpegOut)
                            var bytes = jpegOut.toByteArray()
                            while (bytes.size > 260 * 1024 && quality > 50) {
                                quality -= 8
                                jpegOut.reset()
                                scaled.compress(Bitmap.CompressFormat.JPEG, quality, jpegOut)
                                bytes = jpegOut.toByteArray()
                            }
                            BitmapFactory.decodeByteArray(
                                bytes,
                                0,
                                bytes.size,
                                BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 },
                            ) ?: scaled
                        } finally {
                            if (scaled != bitmap && !scaled.isRecycled) scaled.recycle()
                        }
                        try {
                            val pageInfo = PdfDocument.PageInfo.Builder(targetWidth, targetHeight, idx + 1).create()
                            val page = pdfDocument.startPage(pageInfo)
                            val canvas: Canvas = page.canvas
                            canvas.drawColor(Color.WHITE)
                            canvas.drawBitmap(compressed, 0f, 0f, null)
                            pdfDocument.finishPage(page)
                        } finally {
                            if (compressed != bitmap && !compressed.isRecycled) compressed.recycle()
                        }
                    } finally {
                        if (!bitmap.isRecycled) bitmap.recycle()
                    }
                }

                val outDir = File(context.cacheDir, "scanned_pdfs").apply { mkdirs() }
                val tmpFile = File(outDir, "scan_${UUID.randomUUID().toString().take(8)}.pdf")
                FileOutputStream(tmpFile).use { fos ->
                    pdfDocument.writeTo(fos)
                }
                val bytes = tmpFile.readBytes()
                val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it) }
                val finalFile = File(outDir, "factura_escaneada_${sha.take(10)}.pdf")
                tmpFile.renameTo(finalFile)
                Result.success(Uri.fromFile(finalFile))
            } finally {
                pdfDocument.close()
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException("No se pudo generar el PDF escaneado: ${e.message}"))
        }
    }

    private fun decodeOrientedBitmap(context: Context, uri: Uri, extraRotation: Int): Bitmap? {
        val rawBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
        val exifOrientation = runCatching {
            rawBytes.inputStream().use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val optsBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, optsBounds)
        val maxSide = maxOf(optsBounds.outWidth, optsBounds.outHeight)
        var sampleSize = 1
        while (maxSide / sampleSize > 2200) sampleSize *= 2

        val decoded = BitmapFactory.decodeByteArray(
            rawBytes,
            0,
            rawBytes.size,
            BitmapFactory.Options().apply { inSampleSize = sampleSize },
        ) ?: return null

        val totalRotation = when (exifOrientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        } + extraRotation

        if (totalRotation % 360 == 0) return decoded
        val matrix = Matrix().apply { postRotate((totalRotation % 360).toFloat()) }
        return Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true).also {
            if (it != decoded && !decoded.isRecycled) decoded.recycle()
        }
    }
}
