package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import com.example.data.import.PdfDocumentKind
import com.example.data.import.PdfOptimizationStatus
import com.example.data.import.PdfOptimizer
import com.example.data.media.EvidencePhotoManager
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.interactive.digitalsignature.PDSignature
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaAndPdfOptimizationRobolectricTest {

    private fun buildRealisticHighResPhotoBytes(width: Int = 2400, height: Int = 1800): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val rnd = Random(42L)
        // Simula estantería y etiquetas con detalles reales para que el JPEG tenga entropía realista
        for (i in 0 until 260) {
            paint.color = Color.rgb(rnd.nextInt(220), rnd.nextInt(220), rnd.nextInt(220))
            val x = rnd.nextInt(width - 120).toFloat()
            val y = rnd.nextInt(height - 90).toFloat()
            canvas.drawRect(x, y, x + 90f, y + 60f, paint)
        }
        paint.color = Color.BLACK
        paint.textSize = 48f
        canvas.drawText("MATHERRAM TRUPER-10421 LOTE M12", 120f, 300f, paint)

        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 98, baos)
        bmp.recycle()
        val raw = baos.toByteArray()

        // Inyecta EXIF GPS + Orientación para validar limpieza de metadatos
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tmp = File(context.cacheDir, "exif_test_input.jpg").apply { writeBytes(raw) }
        ExifInterface(tmp.absolutePath).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            setLatLong(20.6767, -103.3475)
            setAttribute(ExifInterface.TAG_MAKE, "TestCamera")
            saveAttributes()
        }
        val withExif = tmp.readBytes()
        tmp.delete()
        return withExif
    }

    @Test
    fun compressEvidencePhotoBytesReducesHeavyPhotoStripsExifGpsAndRotates() {
        val rawBytes = buildRealisticHighResPhotoBytes()
        val result = EvidencePhotoManager.compressEvidencePhotoBytes(rawBytes, allowLegibilityException = false)
        assertTrue(result.isSuccess)
        val payload = result.getOrThrow()

        println(
            "PHOTO_BENCHMARK beforeBytes=${rawBytes.size} afterBytes=${payload.bytes.size} " +
                "dims=${payload.widthPx}x${payload.heightPx}",
        )

        assertTrue("La foto debe comprimirse significativamente respecto a ${rawBytes.size} B", payload.bytes.size < rawBytes.size)
        assertTrue("Debe cumplir límite ordinario <= 300 KB (actual=${payload.bytes.size})", payload.bytes.size <= 300 * 1024)
        assertTrue("El lado mayor debe quedar <= 1024 px", maxOf(payload.widthPx, payload.heightPx) <= 1024)
        // Tras ROTATE_90 sobre 2400x1800, ancho/alto quedan intercambiados (alto > ancho)
        assertTrue("Debe corregir orientación EXIF 90°", payload.heightPx > payload.widthPx)
        assertEquals(64, payload.sha256Hex.length)

        // Verifica que no conserva coordenadas GPS ni metadatos de fabricante EXIF
        val cleanExif = payload.bytes.inputStream().use { ExifInterface(it) }
        assertNull("Coordenadas GPS deben eliminarse", cleanExif.latLong)
        assertNull("Metadato EXIF Make debe eliminarse", cleanExif.getAttribute(ExifInterface.TAG_MAKE))
    }

    @Test
    fun localThumbnailGeneratorCachesUnderBoundedDirectory() = kotlinx.coroutines.runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val rawBytes = buildRealisticHighResPhotoBytes(1200, 900)
        val compressed = EvidencePhotoManager.compressEvidencePhotoBytes(rawBytes).getOrThrow()
        val thumb = EvidencePhotoManager.getOrCreateLocalThumbnail(
            context = context,
            key = compressed.sha256Hex,
            rawBytes = compressed.bytes,
        )
        assertNotNull(thumb)
        assertTrue(thumb!!.exists())
        assertTrue(thumb.length() in 1 until compressed.bytes.size.toLong())
        assertEquals("evidence_thumbs", thumb.parentFile?.name)
    }

    @Test
    fun pdfOptimizerOptimizesDigitalPdfLosslesslyAndPreservesSignedPdfIntact() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PDFBoxResourceLoader.init(context)

        // 1. PDF digital con streams de página sin comprimir (compress = false, ~30-50 KB -> ~4 KB Flate)
        val uncompressedPdf = PDDocument().use { doc ->
            repeat(8) { pIdx ->
                val page = PDPage(PDRectangle.LETTER)
                doc.addPage(page)
                PDPageContentStream(doc, page, PDPageContentStream.AppendMode.OVERWRITE, false).use { cs ->
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA, 10f)
                    cs.newLineAtOffset(40f, 740f)
                    repeat(70) { lineIdx ->
                        cs.showText("MATHERRAM FACTURA TRUPER-10421 P$pIdx L$lineIdx TORNO CEMENTO VARILLA PZA")
                        cs.newLineAtOffset(0f, -10f)
                    }
                    cs.endText()
                }
            }
            ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
        }

        val optRes = PdfOptimizer.optimizePdfBytes(uncompressedPdf, context)
        println(
            "PDF_BENCHMARK status=${optRes.status} kind=${optRes.kind} " +
                "beforeBytes=${optRes.originalBytes} afterBytes=${optRes.finalBytes} chars=${optRes.extractedTextChars}",
        )
        assertEquals(PdfDocumentKind.DIGITAL, optRes.kind)
        assertEquals(PdfOptimizationStatus.OPTIMIZED, optRes.status)
        assertTrue("El PDF optimizado debe ser menor que el original", optRes.finalBytes < optRes.originalBytes)
        assertEquals(8, optRes.pageCount)

        // Comprueba texto seleccionable idéntico después de optimizar
        val extractedAfter = PDDocument.load(optRes.bytes).use { PDFTextStripper().getText(it) }
        assertTrue(extractedAfter.contains("MATHERRAM FACTURA TRUPER-10421 P2 L64"))

        // 2. PDF firmado digitalmente: debe quedar INTACTO byte por byte
        val signedPdf = PDDocument().use { doc ->
            doc.addPage(PDPage(PDRectangle.LETTER))
            val sig = PDSignature().apply {
                setFilter(PDSignature.FILTER_ADOBE_PPKLITE)
                setSubFilter(PDSignature.SUBFILTER_ADBE_PKCS7_DETACHED)
                name = "SAT CFDI"
            }
            doc.addSignature(sig)
            ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
        }
        val signedRes = PdfOptimizer.optimizePdfBytes(signedPdf, context)
        assertTrue(signedRes.isDigitallySigned)
        assertEquals(PdfOptimizationStatus.SIGNED_PRESERVED, signedRes.status)
        assertArrayEquals(signedPdf, signedRes.bytes)

        // 3. PDF escaneado clasificado como SCANNED sin romper bytes si no hay ganancia
        val scannedPdf = PDDocument().use { doc ->
            val page = PDPage(PDRectangle.LETTER)
            doc.addPage(page)
            val bmp = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
            val xImg = JPEGFactory.createFromImage(doc, bmp, 0.8f)
            bmp.recycle()
            PDPageContentStream(doc, page).use { cs ->
                cs.drawImage(xImg, 50f, 400f, 150f, 150f)
            }
            ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
        }
        val scannedRes = PdfOptimizer.optimizePdfBytes(scannedPdf, context)
        assertEquals(PdfDocumentKind.SCANNED, scannedRes.kind)
        assertEquals(PdfOptimizationStatus.ORIGINAL_KEPT_NO_GAIN, scannedRes.status)

        // 4. Entrada corrupta no-PDF -> INVALID_INPUT
        val invalidRes = PdfOptimizer.optimizePdfBytes("not-a-pdf".toByteArray(), context)
        assertEquals(PdfOptimizationStatus.INVALID_INPUT, invalidRes.status)
    }
}
