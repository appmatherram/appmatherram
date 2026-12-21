package com.example.domain.catalog

import com.example.domain.model.MATHERRAM_ORG_ID
import com.example.domain.model.MasterProduct
import com.google.firebase.Timestamp
import java.security.MessageDigest
import java.util.Date
import java.util.Locale
import java.util.zip.CRC32

/**
 * Motor determinista de empaquetado, hashing SHA-256, partición segura (< 520 KB / <= 220 productos),
 * verificación de integridad y cálculo diferencial de chunks del catálogo maestro MATHERRAM.
 *
 * 100% JVM puro (sin dependencias de Android Framework ni Firestore) para ejecutarse tanto en
 * producción como en pruebas unitarias de gran escala (16k, 30k, 50k, 100k productos).
 */
object CatalogChunkEngine {

    const val SCHEMA_VERSION: Int = 1
    const val DEFAULT_BUCKET_COUNT: Int = 128
    const val MAX_ITEMS_PER_CHUNK: Int = 220
    const val TARGET_MAX_PAYLOAD_BYTES: Int = 480_000
    const val HARD_MAX_PAYLOAD_BYTES: Int = 680_000

    data class ManifestChunkEntry(
        val chunkId: String = "",
        val bucketKey: String = "",
        val version: Long = 1L,
        val contentHash: String = "",
        val itemCount: Int = 0,
        val byteSize: Int = 0,
    )

    data class CatalogManifest(
        val organizationId: String = MATHERRAM_ORG_ID,
        val schemaVersion: Int = SCHEMA_VERSION,
        val publishedVersion: Long = 0L,
        val totalProducts: Int = 0,
        val activeProducts: Int = 0,
        val totalChunks: Int = 0,
        val manifestHash: String = "",
        val status: String = "READY", // READY | PUBLISHING
        val publishingOwnerUid: String? = null,
        val publishingStartedAtMs: Long = 0L,
        val publishingExpiresAtMs: Long = 0L,
        val supplierDataVersion: Long = 0L,
        val barcodeMappingsVersion: Long = 0L,
        val updatedAtMs: Long = 0L,
        val updatedByUid: String = "",
        val updatedByName: String = "",
        val chunks: List<ManifestChunkEntry> = emptyList(),
    )

    data class CatalogChunkPayload(
        val chunkId: String,
        val bucketKey: String,
        val version: Long,
        val schemaVersion: Int = SCHEMA_VERSION,
        val contentHash: String,
        val itemCount: Int,
        val byteSize: Int,
        val payloadJson: String,
        val organizationId: String = MATHERRAM_ORG_ID,
    )

    data class CompactProductItem(
        val id: String,
        val name: String,
        val c1: String,
        val c2: String,
        val eq: List<String>,
        val bc: String?,
        val bcf: String?,
        val uom: String,
        val pres: String?,
        val sup: String?,
        val act: Boolean,
        val mod: Long,
        val corr: Boolean,
        val cnote: String?,
        val hash: String,
        val updMs: Long,
    )

    data class ManifestDiff(
        val chunksToDownload: List<ManifestChunkEntry>,
        val chunksUnchanged: List<ManifestChunkEntry>,
        val chunkIdsToRemove: List<String>,
    )

    /**
     * Calcula hash SHA-256 canónico del contenido semántico del producto para detectar
     * cambios reales durante importación Excel/CSV y publicación de chunks.
     */
    fun computeProductContentHash(
        internalProductId: String,
        productName: String,
        originalCode1: String,
        originalCode2: String,
        additionalEquivalences: List<String> = emptyList(),
        identifiedBarcode: String? = null,
        identifiedBarcodeFormat: String? = null,
        unitOfMeasure: String = "PZA",
        presentation: String? = null,
        supplierName: String? = null,
        active: Boolean = true,
        hasCorruptedCode: Boolean = false,
        corruptionNote: String? = null,
    ): String {
        val canonicalEq = additionalEquivalences
            .map { CodeInterpreter.normalizeForSearch(it) }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
            .joinToString("|")
        val canonical = buildString {
            append(internalProductId.trim())
            append('\u001F')
            append(productName.trim().replace(Regex("\\s+"), " "))
            append('\u001F')
            append(originalCode1.trim())
            append('\u001F')
            append(originalCode2.trim())
            append('\u001F')
            append(canonicalEq)
            append('\u001F')
            append(identifiedBarcode?.trim().orEmpty())
            append('\u001F')
            append(identifiedBarcodeFormat?.trim().orEmpty())
            append('\u001F')
            append(unitOfMeasure.trim().uppercase(Locale.ROOT).ifBlank { "PZA" })
            append('\u001F')
            append(presentation?.trim().orEmpty())
            append('\u001F')
            append(supplierName?.trim().orEmpty())
            append('\u001F')
            append(if (active) '1' else '0')
            append('\u001F')
            append(if (hasCorruptedCode) '1' else '0')
            append('\u001F')
            append(corruptionNote?.trim().orEmpty())
        }
        return sha256Hex(canonical)
    }

    fun computeProductContentHash(product: MasterProduct): String = computeProductContentHash(
        internalProductId = product.internalProductId.ifBlank { product.id },
        productName = product.productName,
        originalCode1 = product.originalCode1,
        originalCode2 = product.originalCode2,
        additionalEquivalences = product.additionalEquivalences,
        identifiedBarcode = product.identifiedBarcode,
        identifiedBarcodeFormat = product.identifiedBarcodeFormat,
        unitOfMeasure = product.unitOfMeasure,
        presentation = product.presentation,
        supplierName = product.supplierName,
        active = product.active,
        hasCorruptedCode = product.hasCorruptedCode,
        corruptionNote = product.corruptionNote,
    )

    fun bucketForProductId(
        internalProductId: String,
        bucketCount: Int = DEFAULT_BUCKET_COUNT,
    ): String {
        val crc = CRC32()
        crc.update(internalProductId.trim().toByteArray(Charsets.UTF_8))
        val idx = (crc.value % bucketCount.coerceAtLeast(1)).toInt()
        return "b_%03d".format(Locale.ROOT, idx)
    }

    /**
     * Genera todos los chunks versionados e inmutables para un catálogo completo.
     * Si una cubeta excede [MAX_ITEMS_PER_CHUNK] o [TARGET_MAX_PAYLOAD_BYTES], se subdivide
     * automáticamente en `b_XXX_p0`, `b_XXX_p1`, ... asegurando que cada documento quede
     * muy por debajo del límite de 1 MiB de Firestore.
     */
    fun buildChunksForCatalog(
        products: List<MasterProduct>,
        targetVersion: Long,
        bucketCount: Int = DEFAULT_BUCKET_COUNT,
        maxItemsPerChunk: Int = MAX_ITEMS_PER_CHUNK,
        maxPayloadBytes: Int = TARGET_MAX_PAYLOAD_BYTES,
    ): List<CatalogChunkPayload> {
        if (products.isEmpty()) return emptyList()
        val deduped = products
            .asSequence()
            .filter { it.internalProductId.isNotBlank() || it.id.isNotBlank() }
            .associateBy { it.internalProductId.ifBlank { it.id } }
            .values
            .sortedBy { it.internalProductId.ifBlank { it.id } }

        val byBucket = deduped.groupBy { bucketForProductId(it.internalProductId.ifBlank { it.id }, bucketCount) }
        val built = mutableListOf<CatalogChunkPayload>()

        byBucket.keys.sorted().forEach { bucketKey ->
            val items = byBucket[bucketKey].orEmpty()
            built += buildBucketChunks(
                bucketKey = bucketKey,
                products = items,
                chunkVersion = targetVersion,
                maxItemsPerChunk = maxItemsPerChunk,
                maxPayloadBytes = maxPayloadBytes,
            )
        }
        return built
    }

    /**
     * Reconstruye únicamente las cubetas afectadas por cambios/altas y reutiliza las cubetas
     * intactas del manifiesto previo sin reescribir ni re-hashear todo el catálogo.
     */
    fun buildIncrementalChunks(
        previousManifest: CatalogManifest?,
        changedOrNewProducts: List<MasterProduct>,
        allProductsByBucketLookup: (Set<String>) -> List<MasterProduct>,
        targetVersion: Long,
        bucketCount: Int = DEFAULT_BUCKET_COUNT,
        maxItemsPerChunk: Int = MAX_ITEMS_PER_CHUNK,
        maxPayloadBytes: Int = TARGET_MAX_PAYLOAD_BYTES,
    ): Pair<List<CatalogChunkPayload>, List<ManifestChunkEntry>> {
        if (previousManifest == null || previousManifest.chunks.isEmpty()) {
            val allBuckets = changedOrNewProducts.map {
                bucketForProductId(it.internalProductId.ifBlank { it.id }, bucketCount)
            }.toSet()
            val fullBucketProducts = allProductsByBucketLookup(allBuckets)
            val combined = mergeProductsById(fullBucketProducts, changedOrNewProducts)
            val created = buildChunksForCatalog(combined, targetVersion, bucketCount, maxItemsPerChunk, maxPayloadBytes)
            val entries = created.map { it.toManifestEntry() }
            return created to entries
        }

        val affectedBuckets = changedOrNewProducts
            .map { bucketForProductId(it.internalProductId.ifBlank { it.id }, bucketCount) }
            .toSet()

        if (affectedBuckets.isEmpty()) {
            return emptyList<CatalogChunkPayload>() to previousManifest.chunks
        }

        val unaffectedEntries = previousManifest.chunks.filter { entry ->
            val baseBucket = baseBucketKey(entry.bucketKey)
            baseBucket !in affectedBuckets
        }

        val existingAffectedProducts = allProductsByBucketLookup(affectedBuckets)
        val mergedAffected = mergeProductsById(existingAffectedProducts, changedOrNewProducts)

        val newPayloads = mutableListOf<CatalogChunkPayload>()
        affectedBuckets.sorted().forEach { baseBucket ->
            val bucketProds = mergedAffected.filter {
                bucketForProductId(it.internalProductId.ifBlank { it.id }, bucketCount) == baseBucket
            }.sortedBy { it.internalProductId.ifBlank { it.id } }
            newPayloads += buildBucketChunks(
                bucketKey = baseBucket,
                products = bucketProds,
                chunkVersion = targetVersion,
                maxItemsPerChunk = maxItemsPerChunk,
                maxPayloadBytes = maxPayloadBytes,
            )
        }

        val finalEntries = (unaffectedEntries + newPayloads.map { it.toManifestEntry() })
            .sortedBy { it.bucketKey }
        return newPayloads to finalEntries
    }

    private fun mergeProductsById(
        base: List<MasterProduct>,
        overrides: List<MasterProduct>,
    ): List<MasterProduct> {
        val map = LinkedHashMap<String, MasterProduct>(base.size + overrides.size)
        base.forEach { p ->
            val id = p.internalProductId.ifBlank { p.id }
            if (id.isNotBlank()) map[id] = p
        }
        overrides.forEach { p ->
            val id = p.internalProductId.ifBlank { p.id }
            if (id.isNotBlank()) map[id] = p
        }
        return map.values.toList()
    }

    fun baseBucketKey(bucketKey: String): String {
        val idx = bucketKey.indexOf("_p")
        return if (idx > 0) bucketKey.substring(0, idx) else bucketKey
    }

    private fun buildBucketChunks(
        bucketKey: String,
        products: List<MasterProduct>,
        chunkVersion: Long,
        maxItemsPerChunk: Int,
        maxPayloadBytes: Int,
    ): List<CatalogChunkPayload> {
        if (products.isEmpty()) return emptyList()
        val compactItems = products.map { toCompactItem(it) }
        val partitions = mutableListOf<List<CompactProductItem>>()

        var current = mutableListOf<CompactProductItem>()
        var currentBytes = 2 // "[]"
        for (item in compactItems) {
            val serializedSingle = encodeCompactItem(item)
            val singleBytes = serializedSingle.toByteArray(Charsets.UTF_8).size + 1
            val exceedsCount = current.size >= maxItemsPerChunk
            val exceedsBytes = current.isNotEmpty() && (currentBytes + singleBytes > maxPayloadBytes)
            if (exceedsCount || exceedsBytes) {
                partitions.add(current)
                current = mutableListOf()
                currentBytes = 2
            }
            current.add(item)
            currentBytes += singleBytes
        }
        if (current.isNotEmpty()) {
            partitions.add(current)
        }

        return partitions.mapIndexed { partIdx, part ->
            val partBucketKey = if (partitions.size == 1) bucketKey else "${bucketKey}_p$partIdx"
            val chunkId = "v${chunkVersion}_$partBucketKey"
            val json = buildString(part.size * 180 + 16) {
                append('[')
                part.forEachIndexed { idx, item ->
                    if (idx > 0) append(',')
                    append(encodeCompactItem(item))
                }
                append(']')
            }
            val bytes = json.toByteArray(Charsets.UTF_8).size
            require(bytes <= HARD_MAX_PAYLOAD_BYTES) {
                "El chunk $chunkId excedió el límite seguro ($bytes bytes)."
            }
            val hash = sha256Hex(json)
            CatalogChunkPayload(
                chunkId = chunkId,
                bucketKey = partBucketKey,
                version = chunkVersion,
                schemaVersion = SCHEMA_VERSION,
                contentHash = hash,
                itemCount = part.size,
                byteSize = bytes,
                payloadJson = json,
            )
        }
    }

    fun toCompactItem(product: MasterProduct): CompactProductItem {
        val id = product.internalProductId.ifBlank { product.id }
        val updMs = product.updatedAt?.toDate()?.time ?: System.currentTimeMillis()
        val hash = computeProductContentHash(product)
        return CompactProductItem(
            id = id,
            name = product.productName,
            c1 = product.originalCode1,
            c2 = product.originalCode2,
            eq = product.additionalEquivalences.filter { it.isNotBlank() }.distinct(),
            bc = product.identifiedBarcode?.ifBlank { null },
            bcf = product.identifiedBarcodeFormat?.ifBlank { null },
            uom = product.unitOfMeasure.ifBlank { "PZA" },
            pres = product.presentation?.ifBlank { null },
            sup = product.supplierName?.ifBlank { null },
            act = product.active,
            mod = product.modificationCount,
            corr = product.hasCorruptedCode,
            cnote = product.corruptionNote?.ifBlank { null },
            hash = hash,
            updMs = updMs,
        )
    }

    fun decodeChunkProducts(
        payloadJson: String,
        expectedContentHash: String? = null,
        expectedItemCount: Int? = null,
    ): List<Pair<MasterProduct, String>> {
        if (!expectedContentHash.isNullOrBlank()) {
            val actualHash = sha256Hex(payloadJson)
            if (!actualHash.equals(expectedContentHash, ignoreCase = true)) {
                throw IllegalStateException(
                    "Integridad de chunk inválida (hash esperado $expectedContentHash vs $actualHash).",
                )
            }
        }
        val parsedArray = JsonLite.parseArray(payloadJson)
        if (expectedItemCount != null && parsedArray.size != expectedItemCount) {
            throw IllegalStateException(
                "Conteo de chunk inconsistente (esperados $expectedItemCount vs ${parsedArray.size}).",
            )
        }
        return parsedArray.mapNotNull { raw ->
            val obj = raw as? Map<*, *> ?: return@mapNotNull null
            val id = obj["id"]?.toString().orEmpty()
            if (id.isBlank()) return@mapNotNull null
            val name = obj["name"]?.toString().orEmpty()
            val c1 = obj["c1"]?.toString().orEmpty()
            val c2 = obj["c2"]?.toString().orEmpty()
            val eqList = (obj["eq"] as? List<*>)?.mapNotNull { it?.toString()?.takeIf(String::isNotBlank) }.orEmpty()
            val bc = obj["bc"]?.toString()?.takeIf { it.isNotBlank() }
            val bcf = obj["bcf"]?.toString()?.takeIf { it.isNotBlank() }
            val uom = obj["uom"]?.toString()?.takeIf { it.isNotBlank() } ?: "PZA"
            val pres = obj["pres"]?.toString()?.takeIf { it.isNotBlank() }
            val sup = obj["sup"]?.toString()?.takeIf { it.isNotBlank() }
            val act = (obj["act"] as? Boolean) ?: true
            val mod = (obj["mod"] as? Number)?.toLong() ?: 0L
            val corr = (obj["corr"] as? Boolean) ?: false
            val cnote = obj["cnote"]?.toString()?.takeIf { it.isNotBlank() }
            val updMs = (obj["updMs"] as? Number)?.toLong() ?: 0L

            val norm1 = CodeInterpreter.normalizeForSearch(c1)
            val norm2 = CodeInterpreter.normalizeForSearch(c2)
            val interp = CodeInterpreter.interpretRowCodes(c1, c2)
            val normAll = buildList {
                CodeInterpreter.buildSearchVariants(c1).forEach { add(it) }
                CodeInterpreter.buildSearchVariants(c2).forEach { add(it) }
                eqList.forEach { eq -> CodeInterpreter.buildSearchVariants(eq).forEach { add(it) } }
                bc?.let { b -> CodeInterpreter.buildSearchVariants(b).forEach { add(it) } }
            }.distinct()
            val tokens = CodeInterpreter.buildSearchTokens(
                productName = name,
                code1 = c1,
                code2 = c2,
                equivalences = eqList + listOfNotNull(bc),
            )
            val hash = obj["hash"]?.toString()?.takeIf { it.isNotBlank() }
                ?: computeProductContentHash(
                    internalProductId = id,
                    productName = name,
                    originalCode1 = c1,
                    originalCode2 = c2,
                    additionalEquivalences = eqList,
                    identifiedBarcode = bc,
                    identifiedBarcodeFormat = bcf,
                    unitOfMeasure = uom,
                    presentation = pres,
                    supplierName = sup,
                    active = act,
                    hasCorruptedCode = corr,
                    corruptionNote = cnote,
                )

            MasterProduct(
                id = id,
                internalProductId = id,
                productName = name,
                originalCode1 = c1,
                originalCode2 = c2,
                normalizedCode1 = norm1,
                normalizedCode2 = norm2,
                identifiedProviderCode = interp.identifiedProviderCode,
                identifiedBarcode = bc ?: interp.identifiedBarcode,
                identifiedBarcodeFormat = bcf ?: interp.identifiedBarcodeFormat,
                codeClassificationNote = interp.classificationNote,
                additionalEquivalences = eqList,
                normalizedAllCodes = normAll,
                searchTokens = tokens,
                unitOfMeasure = uom,
                presentation = pres,
                supplierName = sup,
                active = act,
                hasCorruptedCode = corr || interp.hasCorruptedCode,
                corruptionNote = cnote ?: interp.corruptionNote,
                modificationCount = mod,
                organizationId = MATHERRAM_ORG_ID,
                updatedAt = if (updMs > 0L) Timestamp(Date(updMs)) else null,
            ) to hash
        }
    }

    fun computeManifestDiff(
        remoteManifest: CatalogManifest,
        localChunksByChunkId: Map<String, String>,
    ): ManifestDiff {
        val remoteIds = remoteManifest.chunks.mapTo(HashSet()) { it.chunkId }
        val toDownload = mutableListOf<ManifestChunkEntry>()
        val unchanged = mutableListOf<ManifestChunkEntry>()

        remoteManifest.chunks.forEach { remote ->
            val localHash = localChunksByChunkId[remote.chunkId]
            if (localHash != null && localHash.equals(remote.contentHash, ignoreCase = true)) {
                unchanged.add(remote)
            } else {
                toDownload.add(remote)
            }
        }
        val toRemove = localChunksByChunkId.keys.filter { it !in remoteIds }
        return ManifestDiff(
            chunksToDownload = toDownload,
            chunksUnchanged = unchanged,
            chunkIdsToRemove = toRemove,
        )
    }

    fun computeManifestHash(entries: List<ManifestChunkEntry>): String {
        val canonical = entries
            .sortedBy { it.chunkId }
            .joinToString("\n") { "${it.chunkId}:${it.bucketKey}:${it.version}:${it.contentHash}:${it.itemCount}" }
        return sha256Hex(canonical)
    }

    fun sha256Hex(raw: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    fun CatalogChunkPayload.toManifestEntry(): ManifestChunkEntry =
        ManifestChunkEntry(
            chunkId = chunkId,
            bucketKey = bucketKey,
            version = version,
            contentHash = contentHash,
            itemCount = itemCount,
            byteSize = byteSize,
        )

    private fun encodeCompactItem(item: CompactProductItem): String = buildString {
        append('{')
        append("\"id\":"); appendJsonString(item.id)
        append(",\"name\":"); appendJsonString(item.name)
        append(",\"c1\":"); appendJsonString(item.c1)
        append(",\"c2\":"); appendJsonString(item.c2)
        if (item.eq.isNotEmpty()) {
            append(",\"eq\":[")
            item.eq.forEachIndexed { idx, s ->
                if (idx > 0) append(',')
                appendJsonString(s)
            }
            append(']')
        }
        item.bc?.let { append(",\"bc\":"); appendJsonString(it) }
        item.bcf?.let { append(",\"bcf\":"); appendJsonString(it) }
        append(",\"uom\":"); appendJsonString(item.uom)
        item.pres?.let { append(",\"pres\":"); appendJsonString(it) }
        item.sup?.let { append(",\"sup\":"); appendJsonString(it) }
        if (!item.act) append(",\"act\":false")
        if (item.mod != 0L) append(",\"mod\":").append(item.mod)
        if (item.corr) append(",\"corr\":true")
        item.cnote?.let { append(",\"cnote\":"); appendJsonString(it) }
        append(",\"hash\":"); appendJsonString(item.hash)
        if (item.updMs != 0L) append(",\"updMs\":").append(item.updMs)
        append('}')
    }

    private fun StringBuilder.appendJsonString(value: String) {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        append("\\u%04x".format(Locale.ROOT, ch.code))
                    } else {
                        append(ch)
                    }
                }
            }
        }
        append('"')
    }

    /**
     * Parser JSON ligero y sin dependencias Android para funcionar igual en Robolectric,
     * JVM unit tests y runtime Android.
     */
    private object JsonLite {
        fun parseArray(src: String): List<Any?> {
            val parser = Parser(src)
            val value = parser.readValue()
            @Suppress("UNCHECKED_CAST")
            return value as? List<Any?> ?: emptyList()
        }

        private class Parser(private val s: String) {
            private var pos = 0

            fun readValue(): Any? {
                skipWs()
                if (pos >= s.length) return null
                return when (val ch = s[pos]) {
                    '{' -> readObject()
                    '[' -> readArray()
                    '"' -> readString()
                    't', 'f' -> readBoolean()
                    'n' -> readNull()
                    else -> if (ch == '-' || ch in '0'..'9') readNumber() else {
                        throw IllegalArgumentException("JSON inválido en posición $pos: '$ch'")
                    }
                }
            }

            private fun readObject(): Map<String, Any?> {
                pos++ // {
                val map = LinkedHashMap<String, Any?>()
                skipWs()
                if (pos < s.length && s[pos] == '}') {
                    pos++
                    return map
                }
                while (pos < s.length) {
                    skipWs()
                    val key = readString()
                    skipWs()
                    if (pos >= s.length || s[pos] != ':') {
                        throw IllegalArgumentException("Se esperaba ':' en posición $pos")
                    }
                    pos++
                    val v = readValue()
                    map[key] = v
                    skipWs()
                    if (pos < s.length && s[pos] == ',') {
                        pos++
                        continue
                    }
                    if (pos < s.length && s[pos] == '}') {
                        pos++
                        break
                    }
                    throw IllegalArgumentException("Se esperaba ',' o '}' en posición $pos")
                }
                return map
            }

            private fun readArray(): List<Any?> {
                pos++ // [
                val list = ArrayList<Any?>()
                skipWs()
                if (pos < s.length && s[pos] == ']') {
                    pos++
                    return list
                }
                while (pos < s.length) {
                    list.add(readValue())
                    skipWs()
                    if (pos < s.length && s[pos] == ',') {
                        pos++
                        continue
                    }
                    if (pos < s.length && s[pos] == ']') {
                        pos++
                        break
                    }
                    throw IllegalArgumentException("Se esperaba ',' o ']' en posición $pos")
                }
                return list
            }

            private fun readString(): String {
                if (s[pos] != '"') throw IllegalArgumentException("Se esperaba '\"' en posición $pos")
                pos++
                val sb = StringBuilder()
                while (pos < s.length) {
                    val ch = s[pos++]
                    when (ch) {
                        '"' -> return sb.toString()
                        '\\' -> {
                            if (pos >= s.length) break
                            when (val esc = s[pos++]) {
                                '"' -> sb.append('"')
                                '\\' -> sb.append('\\')
                                '/' -> sb.append('/')
                                'b' -> sb.append('\b')
                                'f' -> sb.append('\u000C')
                                'n' -> sb.append('\n')
                                'r' -> sb.append('\r')
                                't' -> sb.append('\t')
                                'u' -> {
                                    val hex = s.substring(pos, (pos + 4).coerceAtMost(s.length))
                                    pos += 4
                                    sb.append(hex.toInt(16).toChar())
                                }
                                else -> sb.append(esc)
                            }
                        }
                        else -> sb.append(ch)
                    }
                }
                return sb.toString()
            }

            private fun readBoolean(): Boolean {
                return if (s.startsWith("true", pos)) {
                    pos += 4
                    true
                } else {
                    pos += 5
                    false
                }
            }

            private fun readNull(): Any? {
                pos += 4
                return null
            }

            private fun readNumber(): Number {
                val start = pos
                while (pos < s.length && s[pos] in "0123456789-.eE+") pos++
                val raw = s.substring(start, pos)
                return if ('.' in raw || 'e' in raw || 'E' in raw) raw.toDouble() else raw.toLong()
            }

            private fun skipWs() {
                while (pos < s.length && s[pos].isWhitespace()) pos++
            }
        }
    }
}
