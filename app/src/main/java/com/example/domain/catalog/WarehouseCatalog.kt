package com.example.domain.catalog

/**
 * Catálogo determinista y programático de las 1,000 ubicaciones iniciales de bodega MATHERRAM:
 * Bodega M1 .. Bodega M1000, ordenadas estrictamente de forma numérica (M2 antes que M100).
 */
data class WarehouseLocation(
    val number: Int,
    val id: String,
    val displayName: String,
)

object WarehouseCatalog {
    const val MIN_WAREHOUSE = 1
    const val MAX_WAREHOUSE = 1000

    val allLocations: List<WarehouseLocation> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        (MIN_WAREHOUSE..MAX_WAREHOUSE).map { num ->
            WarehouseLocation(
                number = num,
                id = "M$num",
                displayName = "Bodega M$num",
            )
        }
    }

    private val byIdMap: Map<String, WarehouseLocation> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        allLocations.associateBy { it.id }
    }

    fun normalizeId(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim().uppercase()
            .removePrefix("BODEGA")
            .trim()
        val numberStr = if (cleaned.startsWith("M")) cleaned.substring(1) else cleaned
        val number = numberStr.toIntOrNull() ?: return null
        if (number !in MIN_WAREHOUSE..MAX_WAREHOUSE) return null
        return "M$number"
    }

    fun isValidId(raw: String?): Boolean = normalizeId(raw) != null

    fun findById(raw: String?): WarehouseLocation? {
        val norm = normalizeId(raw) ?: return null
        return byIdMap[norm]
    }

    /**
     * Búsqueda rápida priorizando coincidencias exactas y prefijos numéricos/textuales
     * conservando siempre el orden numérico M1..M1000.
     */
    fun search(query: String, recentIds: List<String> = emptyList(), limit: Int = 40): List<WarehouseLocation> {
        val q = query.trim().uppercase()
        if (q.isEmpty()) {
            val recent = recentIds.mapNotNull { findById(it) }.distinctBy { it.id }
            return (recent + allLocations).distinctBy { it.id }.take(limit)
        }
        val stripped = q.removePrefix("BODEGA").trim()
        val numericQuery = stripped.removePrefix("M")
        val exactMatch = normalizeId(q)?.let { byIdMap[it] }
        val prefixMatches = allLocations.filter { loc ->
            loc.id == stripped ||
                loc.id.startsWith(stripped) ||
                loc.number.toString().startsWith(numericQuery) ||
                loc.displayName.uppercase().contains(q)
        }
        return buildList {
            if (exactMatch != null) add(exactMatch)
            prefixMatches.forEach { if (it != exactMatch) add(it) }
        }.take(limit)
    }
}
