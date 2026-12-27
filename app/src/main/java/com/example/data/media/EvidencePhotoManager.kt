package com.example.data.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.util.LruCache
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import com.example.data.local.CatalogLocalCache
import com.example.data.remote.GoogleDriveEdgeClient
import com.example.data.remote.SupabaseConfig
import com.example.data.remote.SupabaseHttpClient
import com.google.firebase.Firebase
import com.google.firebase.storage.StorageMetadata
import com.google.firebase.storage.storage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * Gestor local de fotografías de evidencia documental MATHERRAM (§26–§28):
 * - Captura directa vía cámara FileProvider o selector Photo Picker.
 * - Corrige rotación EXIF y elimina todos los metadatos EXIF/GPS al recomprimir a JPEG puro.
 * - Compresión adaptativa: lado más largo 1024 px, calidad inicial 70%, objetivo 100–200 KB,
 *   límite ordinario 300 KB con excepción controlada de legibilidad.
 * - Sube únicamente un archivo optimizado por evidencia (sin miniaturas duplicadas) y respalda facturas originales en Storage.
 */
object EvidencePhotoManager {

    private const val MAX_LONG_EDGE_PX = 1024
    private const val TARGET_IDEAL_MAX_BYTES = 200 * 1024
    private const val ORDINARY_LIMIT_BYTES = 300 * 1024
    private const val CONTROLLED_EXCEPTION_LIMIT_BYTES = 600 * 1024
    private const val MAX_INVOICE_PDF_BYTES = 25L * 1024L * 1024L
    private const val MAX_INVOICE_XML_BYTES = 15L * 1024L * 1024L
    private const val MAX_THUMB_EDGE_PX = 220
    private const val MAX_THUMB_CACHE_BYTES = 20L * 1024L * 1024L

    private val memoryThumbCache: LruCache<String, Bitmap> by lazy {
        val maxMemKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt().coerceAtLeast(16 * 1024)
        val cacheSizeKb = minOf(12 * 1024, (maxMemKb / 16).coerceAtLeast(2048))
        object : LruCache<String, Bitmap>(cacheSizeKb) {
            override fun sizeOf(key: String, value: Bitmap): Int =
                (value.byteCount / 1024).coerceAtLeast(1)
        }
    }

    fun clearMemoryThumbCache() {
        memoryThumbCache.evictAll()
    }

    data class CompressedBytePayload(
        val bytes: ByteArray,
        val widthPx: Int,
        val heightPx: Int,
        val legibilityExceptionUsed: Boolean,
        val sha256Hex: String,
        val mimeType: String = "image/jpeg",
    )

    data class CompressedEvidenceResult(
        val photoId: String,
        val compressedFile: File,
        val thumbnailFile: File? = null,
        val originalBytes: Long = 0L,
        val compressedBytes: Long,
        val widthPx: Int,
        val heightPx: Int,
        val legibilityExceptionUsed: Boolean,
        val sha256Hex: String = "",
        val mimeType: String = "image/jpeg",
    )

    data class UploadedEvidencePaths(
        val storagePath: String,
        val thumbnailStoragePath: String? = null,
        val driveFileId: String? = null,
        val googleDriveFileId: String? = null,
        val sha256Hex: String? = null,
        val deduplicated: Boolean = false,
    )

    data class UploadedInvoiceDocument(
        val storagePath: String,
        val driveRowId: String? = null,
        val googleDriveFileId: String? = null,
        val sha256Hex: String = "",
        val fileName: String = "",
        val byteSize: Long = 0L,
        val deduplicated: Boolean = false,
    )

    fun computeSha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    fun createTempCameraCaptureUri(context: Context): Pair<Uri, File> {
        val dir = File(context.cacheDir, "camera_captures").apply { mkdirs() }
        val file = File(dir, "cap_${UUID.randomUUID().toString().take(12)}.jpg")
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return uri to file
    }

    fun compressEvidencePhotoBytes(
        rawBytes: ByteArray,
        allowLegibilityException: Boolean = false,
    ): Result<CompressedBytePayload> = runCatching {
        val exifOrientation = runCatching {
            rawBytes.inputStream().use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
        val maxRaw = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
        var sampleSize = 1
        while (maxRaw / sampleSize > MAX_LONG_EDGE_PX * 2) {
            sampleSize *= 2
        }

        val decoded = BitmapFactory.decodeByteArray(
            rawBytes,
            0,
            rawBytes.size,
            BitmapFactory.Options().apply { inSampleSize = sampleSize },
        ) ?: throw IllegalArgumentException("Imagen inválida o dañada.")

        val oriented = rotateAccordingToExif(decoded, exifOrientation)
        var working = scaleDownToLongestEdge(oriented, MAX_LONG_EDGE_PX)
        if (oriented != decoded && !decoded.isRecycled) decoded.recycle()
        if (working != oriented && !oriented.isRecycled) oriented.recycle()

        try {
            // Compresión adaptativa: inicia en 70%, ajusta hasta entrar en rango objetivo 100-200 KB o <= 300 KB
            var quality = 70
            var jpegBytes = compressBitmapToJpegBytes(working, quality)

            while (jpegBytes.size > TARGET_IDEAL_MAX_BYTES && quality > 48) {
                quality -= 8
                jpegBytes = compressBitmapToJpegBytes(working, quality)
            }

            // Si aún supera el límite ordinario de 300 KB, reduce resolución moderadamente (860 px)
            if (jpegBytes.size > ORDINARY_LIMIT_BYTES && !allowLegibilityException) {
                val smaller = scaleDownToLongestEdge(working, 860)
                if (smaller != working) {
                    if (!working.isRecycled) working.recycle()
                    working = smaller
                }
                jpegBytes = compressBitmapToJpegBytes(working, 55)
                if (jpegBytes.size > ORDINARY_LIMIT_BYTES) {
                    jpegBytes = compressBitmapToJpegBytes(working, 46)
                }
            }

            val usedException = allowLegibilityException && jpegBytes.size > ORDINARY_LIMIT_BYTES
            if (jpegBytes.size > CONTROLLED_EXCEPTION_LIMIT_BYTES) {
                val tighter = scaleDownToLongestEdge(working, 800)
                if (tighter != working) {
                    if (!working.isRecycled) working.recycle()
                    working = tighter
                }
                jpegBytes = compressBitmapToJpegBytes(working, 55)
            }

            // Al escribir jpegBytes directos de Bitmap.compress, se eliminan EXIF y ubicación GPS
            CompressedBytePayload(
                bytes = jpegBytes,
                widthPx = working.width,
                heightPx = working.height,
                legibilityExceptionUsed = usedException,
                sha256Hex = computeSha256Hex(jpegBytes),
                mimeType = "image/jpeg",
            )
        } finally {
            if (!working.isRecycled) working.recycle()
        }
    }

    suspend fun compressEvidencePhoto(
        context: Context,
        sourceUri: Uri,
        allowLegibilityException: Boolean = false,
    ): Result<CompressedEvidenceResult> = withContext(Dispatchers.IO) {
        try {
            val rawBytes = context.contentResolver.openInputStream(sourceUri)?.use { it.readBytes() }
                ?: return@withContext Result.failure(IllegalArgumentException("No se pudo leer la fotografía capturada."))

            val compressed = compressEvidencePhotoBytes(rawBytes, allowLegibilityException).getOrThrow()
            val photoId = "ev_${UUID.randomUUID().toString().replace("-", "").take(16)}"
            val outDir = File(context.filesDir, "pending_evidence").apply { mkdirs() }
            val mainFile = File(outDir, "$photoId.jpg")
            FileOutputStream(mainFile).use { it.write(compressed.bytes) }
            val thumbFile = createLocalThumbnailFromBytes(
                context = context,
                key = compressed.sha256Hex.ifBlank { photoId },
                rawBytes = compressed.bytes,
            )

            Result.success(
                CompressedEvidenceResult(
                    photoId = photoId,
                    compressedFile = mainFile,
                    thumbnailFile = thumbFile,
                    originalBytes = rawBytes.size.toLong(),
                    compressedBytes = compressed.bytes.size.toLong(),
                    widthPx = compressed.widthPx,
                    heightPx = compressed.heightPx,
                    legibilityExceptionUsed = compressed.legibilityExceptionUsed,
                    sha256Hex = compressed.sha256Hex,
                    mimeType = compressed.mimeType,
                ),
            )
        } catch (e: Exception) {
            Result.failure(IllegalStateException("No se pudo optimizar la fotografía de evidencia: ${e.message}"))
        }
    }

    suspend fun getOrCreateLocalThumbnail(
        context: Context,
        key: String,
        sourceFile: File? = null,
        rawBytes: ByteArray? = null,
        maxEdgePx: Int = MAX_THUMB_EDGE_PX,
    ): File? = withContext(Dispatchers.IO) {
        val safeKey = key.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(64).ifBlank { return@withContext null }
        val thumbDir = File(context.cacheDir, "evidence_thumbs").apply { mkdirs() }
        val existing = File(thumbDir, "$safeKey.jpg")
        if (existing.exists() && existing.length() > 0L) {
            existing.setLastModified(System.currentTimeMillis())
            return@withContext existing
        }
        val bytes = rawBytes ?: sourceFile?.takeIf { it.exists() }?.readBytes() ?: return@withContext null
        createLocalThumbnailFromBytes(context, safeKey, bytes, maxEdgePx)
    }

    suspend fun loadThumbnailBitmap(
        context: Context,
        key: String,
        sourceFile: File? = null,
        storagePath: String? = null,
        maxEdgePx: Int = MAX_THUMB_EDGE_PX,
    ): Bitmap? = withContext(Dispatchers.IO) {
        val safeKey = key.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(64).ifBlank { return@withContext null }
        val memKey = "${safeKey}_$maxEdgePx"
        memoryThumbCache.get(memKey)?.takeIf { !it.isRecycled }?.let { return@withContext it }

        var thumbFile = getOrCreateLocalThumbnail(
            context = context,
            key = safeKey,
            sourceFile = sourceFile,
            maxEdgePx = maxEdgePx,
        )
        if (thumbFile == null && !storagePath.isNullOrBlank()) {
            val bytes = fetchEvidenceBytes(storagePath = storagePath, context = context).getOrNull()
            if (bytes != null) {
                thumbFile = createLocalThumbnailFromBytes(context, safeKey, bytes, maxEdgePx)
            }
        }
        val decoded = thumbFile?.takeIf { it.exists() }?.let { file ->
            runCatching {
                val opts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                BitmapFactory.decodeFile(file.absolutePath, opts)
            }.getOrNull()
        }
        if (decoded != null && !decoded.isRecycled) {
            memoryThumbCache.put(memKey, decoded)
        }
        decoded
    }

    private fun createLocalThumbnailFromBytes(
        context: Context,
        key: String,
        rawBytes: ByteArray,
        maxEdgePx: Int = MAX_THUMB_EDGE_PX,
    ): File? = runCatching {
        val safeKey = key.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(64).ifBlank { "thumb" }
        val thumbDir = File(context.cacheDir, "evidence_thumbs").apply { mkdirs() }
        val target = File(thumbDir, "$safeKey.jpg")
        if (target.exists() && target.length() > 0L) {
            target.setLastModified(System.currentTimeMillis())
            return@runCatching target
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
        val rawMax = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
        var sample = 1
        while (rawMax / sample > maxEdgePx * 2) {
            sample *= 2
        }
        val decoded = BitmapFactory.decodeByteArray(
            rawBytes,
            0,
            rawBytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return@runCatching null

        val scaled = scaleDownToLongestEdge(decoded, maxEdgePx)
        try {
            val bytes = compressBitmapToJpegBytes(scaled, 62)
            FileOutputStream(target).use { it.write(bytes) }
            evictThumbnailCacheIfNeeded(thumbDir)
            target
        } finally {
            if (scaled != decoded && !scaled.isRecycled) scaled.recycle()
            if (!decoded.isRecycled) decoded.recycle()
        }
    }.getOrNull()

    private fun evictThumbnailCacheIfNeeded(thumbDir: File) {
        val files = thumbDir.listFiles()?.toList() ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_THUMB_CACHE_BYTES) return
        files.sortedBy { it.lastModified() }.forEach { f ->
            if (total <= MAX_THUMB_CACHE_BYTES) return
            val len = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) {
                total -= len
            }
        }
    }

    suspend fun uploadTaskEvidence(
        context: Context,
        taskId: String,
        taskAssignmentId: String,
        taskLabel: String,
        result: CompressedEvidenceResult,
        httpClientOverride: SupabaseHttpClient? = null,
    ): Result<UploadedEvidencePaths> = withContext(Dispatchers.IO) {
        try {
            val rawBytes = result.compressedFile.readBytes()
            val sha = result.sha256Hex.ifBlank { computeSha256Hex(rawBytes) }
            val httpClient = httpClientOverride ?: SupabaseHttpClient.getInstance(context)
            val driveClient = GoogleDriveEdgeClient(httpClient)
            val uploadRes = driveClient.uploadPrivateFile(
                bytes = rawBytes,
                fileName = "${result.photoId}.jpg",
                mimeType = result.mimeType,
                category = "TAREA_EVIDENCIA",
                taskId = taskId,
                taskAssignmentId = taskAssignmentId,
                taskLabel = taskLabel,
            ).getOrThrow()

            cacheFileLocally(
                context = context,
                fileKey = uploadRes.storagePath,
                driveFileId = uploadRes.fileId,
                sha256 = uploadRes.sha256.ifBlank { sha },
                bytes = rawBytes,
                mimeType = result.mimeType,
            )

            Result.success(
                UploadedEvidencePaths(
                    storagePath = uploadRes.storagePath,
                    thumbnailStoragePath = null,
                    driveFileId = uploadRes.fileId,
                    googleDriveFileId = uploadRes.driveFileId,
                    sha256Hex = uploadRes.sha256.ifBlank { sha },
                    deduplicated = uploadRes.deduplicated,
                ),
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun uploadCompressedEvidence(
        invoiceId: String,
        result: CompressedEvidenceResult,
        employeeUid: String,
        context: Context? = null,
        receptionLabel: String = "",
    ): Result<UploadedEvidencePaths> = withContext(Dispatchers.IO) {
        try {
            val rawBytes = result.compressedFile.readBytes()
            val sha = result.sha256Hex.ifBlank { computeSha256Hex(rawBytes) }

            if (SupabaseConfig.isConfigured && context != null) {
                val httpClient = SupabaseHttpClient.getInstance(context)
                val driveClient = GoogleDriveEdgeClient(httpClient)
                val uploadRes = driveClient.uploadPrivateFile(
                    bytes = rawBytes,
                    fileName = "${result.photoId}.jpg",
                    mimeType = result.mimeType,
                    category = "EVIDENCIA_FOTO",
                    invoiceId = invoiceId,
                    receptionLabel = receptionLabel.ifBlank { invoiceId },
                ).getOrThrow()

                cacheFileLocally(
                    context = context,
                    fileKey = uploadRes.storagePath,
                    driveFileId = uploadRes.fileId,
                    sha256 = uploadRes.sha256.ifBlank { sha },
                    bytes = rawBytes,
                    mimeType = result.mimeType,
                )

                return@withContext Result.success(
                    UploadedEvidencePaths(
                        storagePath = uploadRes.storagePath,
                        thumbnailStoragePath = null,
                        driveFileId = uploadRes.fileId,
                        googleDriveFileId = uploadRes.driveFileId,
                        sha256Hex = uploadRes.sha256.ifBlank { sha },
                        deduplicated = uploadRes.deduplicated,
                    ),
                )
            }

            val storage = Firebase.storage
            val mainPath = "matherram/evidence/$invoiceId/${result.photoId}.jpg"

            val metadata = StorageMetadata.Builder()
                .setContentType("image/jpeg")
                .setCustomMetadata("employeeUid", employeeUid)
                .setCustomMetadata("invoiceId", invoiceId)
                .setCustomMetadata("photoId", result.photoId)
                .build()

            storage.reference.child(mainPath).putBytes(rawBytes, metadata).await()

            Result.success(
                UploadedEvidencePaths(
                    storagePath = mainPath,
                    thumbnailStoragePath = null,
                    sha256Hex = sha,
                ),
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun uploadInvoiceDocumentToStorage(
        invoiceId: String,
        fileName: String,
        rawBytes: ByteArray,
        contentType: String,
        uploaderUid: String,
        context: Context? = null,
        supplierName: String = "",
        invoiceLabel: String = "",
    ): Result<String> = uploadInvoiceDocumentDetailed(
        invoiceId = invoiceId,
        fileName = fileName,
        rawBytes = rawBytes,
        contentType = contentType,
        uploaderUid = uploaderUid,
        context = context,
        supplierName = supplierName,
        invoiceLabel = invoiceLabel,
    ).map { it.storagePath }

    suspend fun uploadInvoiceDocumentDetailed(
        invoiceId: String,
        fileName: String,
        rawBytes: ByteArray,
        contentType: String,
        uploaderUid: String,
        context: Context? = null,
        supplierName: String = "",
        invoiceLabel: String = "",
    ): Result<UploadedInvoiceDocument> = withContext(Dispatchers.IO) {
        try {
            require(rawBytes.isNotEmpty()) { "El archivo de factura está vacío." }
            val isXml = contentType.contains("xml", ignoreCase = true)
            val limit = if (isXml) MAX_INVOICE_XML_BYTES else MAX_INVOICE_PDF_BYTES
            require(rawBytes.size.toLong() <= limit) {
                "El archivo excede el tamaño máximo permitido para respaldo en almacenamiento."
            }
            val safeFileName = fileName
                .replace(Regex("[^a-zA-Z0-9._\\-]"), "_")
                .take(120)
                .ifBlank { if (isXml) "factura.xml" else "factura.pdf" }
            val shaHex = computeSha256Hex(rawBytes)

            if (SupabaseConfig.isConfigured && context != null) {
                val httpClient = SupabaseHttpClient.getInstance(context)
                val driveClient = GoogleDriveEdgeClient(httpClient)
                val uploadRes = driveClient.uploadPrivateFile(
                    bytes = rawBytes,
                    fileName = safeFileName,
                    mimeType = contentType,
                    category = if (isXml) "FACTURA_XML" else "FACTURA_PDF",
                    supplierName = supplierName,
                    invoiceLabel = invoiceLabel.ifBlank { invoiceId },
                    invoiceId = invoiceId,
                ).getOrThrow()

                check(uploadRes.fileId.isNotBlank() && uploadRes.driveFileId.isNotBlank()) {
                    "Google Drive no devolvió el identificador real del archivo $safeFileName."
                }

                val resolvedSha = uploadRes.sha256.ifBlank { shaHex }
                cacheFileLocally(
                    context = context,
                    fileKey = uploadRes.storagePath,
                    driveFileId = uploadRes.fileId,
                    sha256 = resolvedSha,
                    bytes = rawBytes,
                    mimeType = contentType,
                )
                return@withContext Result.success(
                    UploadedInvoiceDocument(
                        storagePath = uploadRes.storagePath,
                        driveRowId = uploadRes.fileId,
                        googleDriveFileId = uploadRes.driveFileId,
                        sha256Hex = resolvedSha,
                        fileName = safeFileName,
                        byteSize = uploadRes.byteSize.coerceAtLeast(rawBytes.size.toLong()),
                        deduplicated = uploadRes.deduplicated,
                    ),
                )
            }

            val storagePath = "matherram/invoices/$invoiceId/$safeFileName"
            val metadata = StorageMetadata.Builder()
                .setContentType(contentType)
                .setCustomMetadata("uploaderUid", uploaderUid)
                .setCustomMetadata("invoiceId", invoiceId)
                .build()
            Firebase.storage.reference.child(storagePath).putBytes(rawBytes, metadata).await()
            Result.success(
                UploadedInvoiceDocument(
                    storagePath = storagePath,
                    driveRowId = null,
                    googleDriveFileId = null,
                    sha256Hex = shaHex,
                    fileName = safeFileName,
                    byteSize = rawBytes.size.toLong(),
                ),
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun fetchEvidenceBytes(
        storagePath: String,
        maxBytes: Long = 1024L * 1024L,
        context: Context? = null,
    ): Result<ByteArray> =
        withContext(Dispatchers.IO) {
            try {
                if (context != null) {
                    val cached = CatalogLocalCache.getInstance(context).getDriveFileCache(storagePath)
                    if (cached != null) {
                        val file = File(cached.localPath)
                        if (file.exists()) {
                            return@withContext Result.success(file.readBytes())
                        }
                    }
                }
                if (SupabaseConfig.isConfigured && context != null && storagePath.startsWith("drive://")) {
                    val httpClient = SupabaseHttpClient.getInstance(context)
                    val driveClient = GoogleDriveEdgeClient(httpClient)
                    val bytes = driveClient.downloadPrivateFile(storagePath).getOrThrow()
                    cacheFileLocally(
                        context = context,
                        fileKey = storagePath,
                        driveFileId = storagePath.removePrefix("drive://").substringBefore("/"),
                        sha256 = computeSha256Hex(bytes),
                        bytes = bytes,
                        mimeType = "image/jpeg",
                    )
                    return@withContext Result.success(bytes)
                }
                val bytes = Firebase.storage.reference.child(storagePath).getBytes(maxBytes).await()
                Result.success(bytes)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun fetchInvoiceDocumentBytes(
        storagePath: String,
        maxBytes: Long = MAX_INVOICE_PDF_BYTES,
        context: Context? = null,
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        try {
            if (context != null) {
                val cached = CatalogLocalCache.getInstance(context).getDriveFileCache(storagePath)
                if (cached != null) {
                    val file = File(cached.localPath)
                    if (file.exists()) {
                        return@withContext Result.success(file.readBytes())
                    }
                }
            }
            if (SupabaseConfig.isConfigured && context != null && storagePath.startsWith("drive://")) {
                val httpClient = SupabaseHttpClient.getInstance(context)
                val driveClient = GoogleDriveEdgeClient(httpClient)
                val bytes = driveClient.downloadPrivateFile(storagePath).getOrThrow()
                cacheFileLocally(
                    context = context,
                    fileKey = storagePath,
                    driveFileId = storagePath.removePrefix("drive://").substringBefore("/"),
                    sha256 = computeSha256Hex(bytes),
                    bytes = bytes,
                    mimeType = if (storagePath.endsWith(".xml", true)) "application/xml" else "application/pdf",
                )
                return@withContext Result.success(bytes)
            }
            val bytes = Firebase.storage.reference.child(storagePath).getBytes(maxBytes).await()
            Result.success(bytes)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun cacheFileLocally(
        context: Context,
        fileKey: String,
        driveFileId: String,
        sha256: String,
        bytes: ByteArray,
        mimeType: String,
    ) {
        runCatching {
            val cacheDir = File(context.filesDir, "drive_cache").apply { mkdirs() }
            val safeName = (sha256.ifBlank { UUID.randomUUID().toString().replace("-", "") })
                .take(32)
            val ext = when {
                mimeType.contains("pdf", true) -> "pdf"
                mimeType.contains("xml", true) -> "xml"
                mimeType.contains("webp", true) -> "webp"
                else -> "jpg"
            }
            val outFile = File(cacheDir, "$safeName.$ext")
            if (!outFile.exists()) {
                FileOutputStream(outFile).use { it.write(bytes) }
            }
            CatalogLocalCache.getInstance(context).putDriveFileCache(
                fileKey = fileKey,
                driveFileId = driveFileId,
                sha256 = sha256,
                localPath = outFile.absolutePath,
                mimeType = mimeType,
                byteSize = bytes.size.toLong(),
            )
        }
    }

    @Suppress("DEPRECATION")
    fun compressBitmapToWebpBytes(bitmap: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            Bitmap.CompressFormat.WEBP
        }
        bitmap.compress(format, quality.coerceIn(45, 92), out)
        return out.toByteArray()
    }

    fun cleanupLocalFiles(vararg files: File?) {
        files.forEach { file ->
            runCatching { if (file != null && file.exists()) file.delete() }
        }
    }

    fun cleanupLocalPath(path: String?) {
        if (!path.isNullOrBlank()) {
            runCatching {
                val f = File(path)
                if (f.exists()) f.delete()
            }
        }
    }

    private fun rotateAccordingToExif(bitmap: Bitmap, orientation: Int): Bitmap {
        val degrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (degrees == 0f) return bitmap
        val matrix = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun scaleDownToLongestEdge(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val maxCurrent = maxOf(bitmap.width, bitmap.height)
        if (maxCurrent <= maxEdge) return bitmap
        val scale = maxEdge.toFloat() / maxCurrent.toFloat()
        val w = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val h = (bitmap.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, w, h, true)
    }

    private fun compressBitmapToJpegBytes(bitmap: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(35, 95), out)
        return out.toByteArray()
    }
}
