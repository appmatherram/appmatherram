package com.example.domain.catalog

import com.example.domain.model.CompatibilityEvaluation
import com.example.domain.model.CompatibilityStatus
import com.example.domain.model.MasterProduct
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Comparador local 100% determinista de productos ferreteros MATHERRAM (sin modelos generativos):
 * - Normalización sin acentos ni ruido tipográfico + diccionario de abreviaturas ferreteras y
 *   sinónimos configurables por el usuario.
 * - Extracción estructurada mediante expresiones regulares de tipo, variante/subtipo, marca,
 *   material, medidas métricas/imperiales/fracciones, diámetros (Ø/diam), capacidades (L/ml/gal/kg/g/oz),
 *   voltaje, potencia (W/HP), presentación, empaque y modelos alfanuméricos.
 * - Métricas de similitud léxica combinadas: Levenshtein, Jaro-Winkler y superposición Jaccard.
 * - Regla estricta de seguridad: cualquier conflicto esencial (medida, diámetro, capacidad,
 *   voltaje, potencia, empaque, marca, tipo o subtipo) produce INCOMPATIBLE aunque la similitud
 *   léxica supere el 90%; si faltan atributos suficientes produce AMBIGUOUS sin asumir coincidencia.
 */
object LocalProductComparator {

    val BUILTIN_ABBREVIATIONS: Map<String, String> = mapOf(
        "COMB" to "combinada",
        "COMBI" to "combinada",
        "MIXTA" to "combinada",
        "AJUST" to "ajustable",
        "PERICO" to "ajustable",
        "STILSON" to "stilson",
        "STILLSON" to "stilson",
        "DESARM" to "desarmador",
        "DESTORN" to "desarmador",
        "DESTORNILLADOR" to "desarmador",
        "FLEX" to "flexometro",
        "IMP" to "impacto",
        "GALV" to "galvanizado",
        "GALVANIZADA" to "galvanizado",
        "INOX" to "inoxidable",
        "INEX" to "inoxidable",
        "ALUM" to "aluminio",
        "BRNC" to "bronce",
        "CU" to "cobre",
        "HEX" to "hexagonal",
        "PHIL" to "phillips",
        "PH" to "phillips",
        "PL" to "plano",
        "PZA" to "pieza",
        "PZAS" to "piezas",
        "PZ" to "piezas",
        "JGO" to "juego",
        "PAQ" to "paquete",
        "CJA" to "caja",
        "BLIST" to "blister",
        "HERR" to "herramienta",
        "MART" to "martillo",
        "PINZ" to "pinza",
        "PINZAS" to "pinza",
        "TAL" to "taladro",
        "ESM" to "esmeril",
        "ROTOM" to "rotomartillo",
        "LLAV" to "llave",
        "LLV" to "llave",
        "PTA" to "punta",
        "CORT" to "corte",
        "RED" to "redondo",
        "CUAD" to "cuadrado",
        "CIL" to "cilindrico",
        "EXT" to "extension",
        "DIAM" to "diametro",
        "CONC" to "concreto",
        "MAD" to "madera",
        "MET" to "metal",
    )

    private val PRODUCT_FAMILIES = setOf(
        "llave", "dado", "martillo", "pinza", "desarmador", "flexometro", "disco",
        "broca", "taladro", "rotomartillo", "esmeril", "lija", "carda", "valvula",
        "codo", "tee", "niples", "tuerca", "tornillo", "pija", "clavo", "taquete",
        "candado", "chapa", "cerradura", "cinta", "guante", "lente", "bota", "casco",
        "manguera", "bomba", "tinaco", "foco", "lampara", "apagador", "contacto",
        "cable", "extension", "multimetro", "soldadura", "electrodo", "silicon",
        "pegamento", "pintura", "brocha", "rodillo", "segueta", "arco",
        "carretilla", "pala", "pico", "escalera", "compresor", "tubo", "adaptador",
        "llana", "cuchara", "espátula", "espatula", "cincel", "serrucho", "lima",
    )

    private val PRODUCT_SUBTYPES = setOf(
        "combinada", "ajustable", "stilson", "allen", "torx", "criquet", "matraca",
        "presion", "corte", "punta", "chofer", "electricista", "mecanica",
        "phillips", "plano", "estrella", "estrecha", "larga", "corta", "profundo",
        "impacto", "una", "bola", "hule", "goma", "carpintero", "albanil",
        "laminado", "desbaste", "diamante", "madera", "concreto", "metal",
        "inalambrico", "electrico", "neumatico", "hidraulico", "manual",
        "redonda", "plana", "hexagonal", "cuadrada", "esfera", "compuerta", "check",
    )

    private val KNOWN_BRANDS = setOf(
        "truper", "pretul", "urrea", "surtek", "foset", "volteck", "hermex",
        "fiero", "klintek", "austromex", "fandeli", "dewalt", "makita", "bosch",
        "milwaukee", "stanley", "black+decker", "craftsman", "irwin", "loctite",
        "3m", "sika", "fester", "berel", "comex", "rotoplas", "iusa", "nacobre",
        "square", "schneider", "condumex", "byp", "lock", "phillips", "yale",
        "hilti", "ryobi", "mikels", "dogotuls",
    )

    private val KNOWN_MATERIALS = setOf(
        "acero", "inoxidable", "galvanizado", "cromo", "vanadio", "bronce",
        "cobre", "laton", "aluminio", "pvc", "cpvc", "abs", "polipropileno",
        "nylon", "fibra", "madera", "hule", "neopreno", "zirconia", "carburo",
        "hierro", "fierro", "plastico",
    )

    private val KNOWN_PRESENTATIONS = setOf(
        "caja", "blister", "juego", "paquete", "rollo", "bolsa", "cubeta", "bote",
        "lata", "tira", "par", "kit", "surtido", "granel",
    )

    private val STOP_WORDS = setOf(
        "de", "la", "el", "en", "con", "para", "por", "y", "a", "del", "las", "los",
        "un", "una", "unos", "tipo", "marca", "modelo", "mod", "uso", "std", "estandar",
    )

    data class CapacitySpec(
        val kind: String, // VOLUME_ML | MASS_G
        val canonicalValue: Double,
        val rawLabel: String,
    )

    data class ExtractedSpecs(
        val families: Set<String>,
        val subtypes: Set<String>,
        val brands: Set<String>,
        val materials: Set<String>,
        val presentations: Set<String>,
        val measureTokensMm: Set<Double>,
        val diameterTokensMm: Set<Double>,
        val rawMeasureLabels: List<String>,
        val capacities: List<CapacitySpec>,
        val voltages: Set<String>,
        val wattages: Set<String>,
        val packCounts: Set<Int>,
        val modelTokens: Set<String>,
        val meaningfulWords: Set<String>,
        val canonicalText: String,
    )

    fun normalizeAndExpandWords(
        raw: String,
        customSynonyms: Map<String, String> = emptyMap(),
    ): List<String> {
        val clean = CodeInterpreter.stripAccents(raw)
            .lowercase(Locale.ROOT)
            .replace("×", " x ")
            .replace("ø", " diam ")
            .replace("\"", " pulg ")
            .replace("”", " pulg ")

        val normalizedCustom = customSynonyms.entries.associate { (k, v) ->
            CodeInterpreter.stripAccents(k.trim()).lowercase(Locale.ROOT) to
                CodeInterpreter.stripAccents(v.trim()).lowercase(Locale.ROOT)
        }

        return clean.split(Regex("[^a-z0-9./+-]+"))
            .map { it.trim('.', '-', '/', '+') }
            .filter { it.isNotEmpty() }
            .flatMap { token ->
                val lower = token.lowercase(Locale.ROOT)
                val upper = token.uppercase(Locale.ROOT)
                val expanded = normalizedCustom[lower] ?: BUILTIN_ABBREVIATIONS[upper] ?: lower
                expanded.split(Regex("\\s+")).filter { it.isNotEmpty() }
            }
    }

    fun extractSpecs(
        description: String,
        customSynonyms: Map<String, String> = emptyMap(),
    ): ExtractedSpecs {
        val cleanRaw = CodeInterpreter.stripAccents(description)
            .lowercase(Locale.ROOT)
            .replace("×", " x ")
        val tokens = normalizeAndExpandWords(description, customSynonyms)

        val families = tokens.filter { it in PRODUCT_FAMILIES }.toSet()
        val subtypes = tokens.filter { it in PRODUCT_SUBTYPES }.toSet()
        val brands = tokens.filter { it in KNOWN_BRANDS }.toSet()
        val materials = tokens.filter { it in KNOWN_MATERIALS }.toSet()
        val presentations = tokens.filter { it in KNOWN_PRESENTATIONS }.toSet()

        val measuresMm = linkedSetOf<Double>()
        val diametersMm = linkedSetOf<Double>()
        val rawMeasures = mutableListOf<String>()

        // Diámetros explícitos: "ø 3/8\"", "diam 12mm", "diametro 1/2 pulg"
        Regex("(?:ø|diam(?:etro)?)\\s*(\\d+\\s*-\\s*)?(\\d+(?:/\\d+|\\.\\d+)?)\\s*(mm|cm|m|\"|pulg(?:adas)?|in\\b)?")
            .findAll(cleanRaw)
            .forEach { m ->
                val whole = m.groupValues[1].replace("-", "").trim().toDoubleOrNull() ?: 0.0
                val frac = parseNumberOrFraction(m.groupValues[2]) ?: return@forEach
                val unit = m.groupValues[3]
                val mm = when {
                    unit == "cm" -> (whole + frac) * 10.0
                    unit == "m" -> (whole + frac) * 1000.0
                    unit.contains("\"") || unit.startsWith("pulg") || unit == "in" ->
                        roundTenth((whole + frac) * 25.4)
                    else -> whole + frac // mm implícito o valor directo
                }
                diametersMm.add(mm)
                measuresMm.add(mm)
                rawMeasures.add(m.value.trim())
            }

        // Métrico: "19mm", "19 mm", "12.5 cm", "1.5 m"
        Regex("(\\d+(?:\\.\\d+)?)\\s*(mm|cm|m)(?=[^a-z]|$)").findAll(cleanRaw).forEach { m ->
            val value = m.groupValues[1].toDoubleOrNull() ?: return@forEach
            val unit = m.groupValues[2]
            val mm = when (unit) {
                "mm" -> value
                "cm" -> value * 10.0
                "m" -> value * 1000.0
                else -> value
            }
            measuresMm.add(mm)
            rawMeasures.add("${m.groupValues[1]} $unit")
        }

        // Imperial / fracciones: "4-1/2\"", "1/2\"", "3/8 pulg", "10 in"
        Regex("(\\d+\\s*-\\s*)?(\\d+(?:/\\d+|\\.\\d+)?)\\s*(?:\"|pulg(?:adas)?|in\\b)").findAll(cleanRaw).forEach { m ->
            val wholePart = m.groupValues[1].replace("-", "").trim().toDoubleOrNull() ?: 0.0
            val fracPart = parseNumberOrFraction(m.groupValues[2]) ?: return@forEach
            val inches = wholePart + fracPart
            val mm = roundTenth(inches * 25.4)
            measuresMm.add(mm)
            rawMeasures.add(m.value.trim())
        }

        // Capacidades y pesos: "500 ml", "1 l", "4 lt", "19 litros", "1 gal", "16 oz", "2 kg", "500 gr"
        val capacities = mutableListOf<CapacitySpec>()
        Regex("(\\d+(?:\\.\\d+)?)\\s*(ml|l|lt|lts|litro|litros|gal|galon|galones|kg|g|gr|oz|lb)\\b")
            .findAll(cleanRaw)
            .forEach { m ->
                val value = m.groupValues[1].toDoubleOrNull() ?: return@forEach
                val unit = m.groupValues[2]
                val spec = when (unit) {
                    "ml" -> CapacitySpec("VOLUME_ML", value, m.value.trim())
                    "l", "lt", "lts", "litro", "litros" -> CapacitySpec("VOLUME_ML", value * 1000.0, m.value.trim())
                    "gal", "galon", "galones" -> CapacitySpec("VOLUME_ML", value * 3785.4, m.value.trim())
                    "g", "gr" -> CapacitySpec("MASS_G", value, m.value.trim())
                    "kg" -> CapacitySpec("MASS_G", value * 1000.0, m.value.trim())
                    "oz" -> CapacitySpec("MASS_G", value * 28.35, m.value.trim())
                    "lb" -> CapacitySpec("MASS_G", value * 453.59, m.value.trim())
                    else -> null
                }
                if (spec != null) capacities.add(spec)
            }

        val voltages = Regex("(\\d+(?:\\.\\d+)?)\\s*(v|volts|vca|vcd)\\b").findAll(cleanRaw)
            .map { "${it.groupValues[1]}V" }
            .toSet()

        val wattages = Regex("(\\d+(?:\\.\\d+)?)\\s*(w|watts|hp)\\b").findAll(cleanRaw)
            .map { "${it.groupValues[1]}${it.groupValues[2].uppercase(Locale.ROOT)}" }
            .toSet()

        val packCounts = linkedSetOf<Int>()
        Regex("(?:con\\s+|x\\s+|paq\\s+|jgo\\s+|c/|de\\s+)?(\\d+)\\s*(?:pza|pzas|piezas|pz)\\b").findAll(cleanRaw)
            .forEach { m ->
                m.groupValues[1].toIntOrNull()?.let { if (it in 2..10000) packCounts.add(it) }
            }

        val modelTokens = tokens.filter { t ->
            t.length >= 3 &&
                t.any { it.isLetter() } &&
                t.any { it.isDigit() } &&
                !Regex("^\\d+(?:mm|cm|m|v|w|hp|oz|kg|g|gr|l|lt|ml|gal|in|pza|pzas|lb)$").matches(t)
        }.toSet()

        val meaningful = tokens.filter {
            it.length >= 2 && it !in STOP_WORDS && !Regex("^\\d+$").matches(it)
        }.toSet()

        return ExtractedSpecs(
            families = families,
            subtypes = subtypes,
            brands = brands,
            materials = materials,
            presentations = presentations,
            measureTokensMm = measuresMm,
            diameterTokensMm = diametersMm,
            rawMeasureLabels = rawMeasures.distinct(),
            capacities = capacities,
            voltages = voltages,
            wattages = wattages,
            packCounts = packCounts,
            modelTokens = modelTokens,
            meaningfulWords = meaningful,
            canonicalText = tokens.filter { it !in STOP_WORDS }.joinToString(" "),
        )
    }

    fun evaluateCompatibility(
        invoiceDescription: String,
        invoiceProviderCode: String?,
        masterProduct: MasterProduct,
        customSynonyms: Map<String, String> = emptyMap(),
    ): CompatibilityEvaluation {
        val inv = extractSpecs(invoiceDescription, customSynonyms)
        val cat = extractSpecs(masterProduct.productName, customSynonyms)

        val matching = mutableListOf<String>()
        val differing = mutableListOf<String>()
        val missing = mutableListOf<String>()

        // 1. Tipo / Familia
        val commonFamilies = inv.families intersect cat.families
        if (inv.families.isNotEmpty() && cat.families.isNotEmpty()) {
            if (commonFamilies.isEmpty()) {
                differing.add(
                    "Tipo de producto: factura indica ${inv.families.joinToString("/")} vs catálogo ${cat.families.joinToString("/")}",
                )
            } else {
                matching.add("Tipo: ${commonFamilies.joinToString(", ")}")
            }
        } else if (inv.families.isNotEmpty() || cat.families.isNotEmpty()) {
            missing.add("Tipo de producto solo especificado en uno de los registros")
        }

        // 2. Subtipo / variante funcional (ej. combinada vs ajustable)
        if (inv.subtypes.isNotEmpty() && cat.subtypes.isNotEmpty()) {
            val commonSub = inv.subtypes intersect cat.subtypes
            if (commonSub.isEmpty()) {
                differing.add(
                    "Variante funcional: ${inv.subtypes.joinToString("/")} vs ${cat.subtypes.joinToString("/")}",
                )
            } else {
                matching.add("Variante: ${commonSub.joinToString(", ")}")
            }
        } else if (inv.subtypes.isNotEmpty() || cat.subtypes.isNotEmpty()) {
            missing.add("Subtipo/variante solo especificado en un texto")
        }

        // 3. Marca
        if (inv.brands.isNotEmpty() && cat.brands.isNotEmpty()) {
            val commonBrands = inv.brands intersect cat.brands
            if (commonBrands.isEmpty()) {
                differing.add("Marca: ${inv.brands.joinToString("/")} vs ${cat.brands.joinToString("/")}")
            } else {
                matching.add("Marca: ${commonBrands.joinToString(", ").uppercase(Locale.ROOT)}")
            }
        }

        // 4. Diámetros explícitos
        if (inv.diameterTokensMm.isNotEmpty() && cat.diameterTokensMm.isNotEmpty()) {
            val invD = inv.diameterTokensMm.sorted()
            val catD = cat.diameterTokensMm.sorted()
            val badInv = invD.filter { d -> catD.none { abs(it - d) <= 0.25 } }
            val badCat = catD.filter { d -> invD.none { abs(it - d) <= 0.25 } }
            if (badInv.isNotEmpty() || badCat.isNotEmpty()) {
                differing.add("Diámetro distinto entre factura y catálogo")
            } else {
                matching.add("Diámetro coincidente")
            }
        }

        // 5. Medidas físicas métricas/imperiales (tolerancia 0.25 mm para conversión 1/2" <-> 12.7 mm, bloquea 19 vs 18 mm)
        if (inv.measureTokensMm.isNotEmpty() && cat.measureTokensMm.isNotEmpty()) {
            val invSorted = inv.measureTokensMm.sorted()
            val catSorted = cat.measureTokensMm.sorted()
            val unmatchedInv = invSorted.filter { m -> catSorted.none { abs(it - m) <= 0.25 } }
            val unmatchedCat = catSorted.filter { m -> invSorted.none { abs(it - m) <= 0.25 } }
            if (unmatchedInv.isNotEmpty() || unmatchedCat.isNotEmpty()) {
                differing.add(
                    "Diferencia de medida: factura [${inv.rawMeasureLabels.joinToString(", ")}] vs catálogo [${cat.rawMeasureLabels.joinToString(", ")}]",
                )
            } else {
                matching.add("Medida coincidente (${inv.rawMeasureLabels.joinToString(", ")})")
            }
        } else if (inv.measureTokensMm.isNotEmpty() || cat.measureTokensMm.isNotEmpty()) {
            missing.add("Medida física no especificada en ambos textos")
        }

        // 6. Capacidades y pesos (L/ml/gal/kg/g/oz)
        val invCapByKind = inv.capacities.groupBy { it.kind }
        val catCapByKind = cat.capacities.groupBy { it.kind }
        for (kind in (invCapByKind.keys intersect catCapByKind.keys)) {
            val iList = invCapByKind[kind].orEmpty()
            val cList = catCapByKind[kind].orEmpty()
            val anyMismatch = iList.any { iv -> cList.none { abs(it.canonicalValue - iv.canonicalValue) <= max(1.0, iv.canonicalValue * 0.02) } } ||
                cList.any { cv -> iList.none { abs(it.canonicalValue - cv.canonicalValue) <= max(1.0, cv.canonicalValue * 0.02) } }
            if (anyMismatch) {
                differing.add(
                    "Capacidad/peso: factura [${iList.joinToString { it.rawLabel }}] vs catálogo [${cList.joinToString { it.rawLabel }}]",
                )
            } else {
                matching.add("Capacidad/peso coincidente (${iList.first().rawLabel})")
            }
        }

        // 7. Voltaje / Potencia
        if (inv.voltages.isNotEmpty() && cat.voltages.isNotEmpty()) {
            if ((inv.voltages intersect cat.voltages).isEmpty()) {
                differing.add("Voltaje: ${inv.voltages.joinToString()} vs ${cat.voltages.joinToString()}")
            } else {
                matching.add("Voltaje ${inv.voltages.joinToString()}")
            }
        }
        if (inv.wattages.isNotEmpty() && cat.wattages.isNotEmpty()) {
            if ((inv.wattages intersect cat.wattages).isEmpty()) {
                differing.add("Potencia: ${inv.wattages.joinToString()} vs ${cat.wattages.joinToString()}")
            } else {
                matching.add("Potencia ${inv.wattages.joinToString()}")
            }
        }

        // 8. Empaque / piezas por juego
        if (inv.packCounts.isNotEmpty() && cat.packCounts.isNotEmpty()) {
            if ((inv.packCounts intersect cat.packCounts).isEmpty()) {
                differing.add("Piezas por empaque: ${inv.packCounts.joinToString()} vs ${cat.packCounts.joinToString()}")
            } else {
                matching.add("Empaque ${inv.packCounts.joinToString()} pzas")
            }
        } else if (inv.presentations.isNotEmpty() && cat.presentations.isNotEmpty()) {
            val commonPres = inv.presentations intersect cat.presentations
            if (commonPres.isEmpty()) {
                differing.add("Presentación: ${inv.presentations.joinToString("/")} vs ${cat.presentations.joinToString("/")}")
            } else {
                matching.add("Presentación: ${commonPres.joinToString()}")
            }
        }

        // 9. Modelos alfanuméricos
        if (inv.modelTokens.isNotEmpty() && cat.modelTokens.isNotEmpty()) {
            val commonModels = inv.modelTokens intersect cat.modelTokens
            if (commonModels.isEmpty()) {
                differing.add("Modelo: ${inv.modelTokens.joinToString()} vs ${cat.modelTokens.joinToString()}")
            } else {
                matching.add("Modelo ${commonModels.joinToString()}")
            }
        }

        // 10. Materiales
        if (inv.materials.isNotEmpty() && cat.materials.isNotEmpty()) {
            val commonMat = inv.materials intersect cat.materials
            if (commonMat.isEmpty()) {
                differing.add("Material: ${inv.materials.joinToString()} vs ${cat.materials.joinToString()}")
            } else {
                matching.add("Material: ${commonMat.joinToString()}")
            }
        }

        // Coincidencia exacta de código contra catálogo maestro
        val normInvCode = invoiceProviderCode?.let { CodeInterpreter.normalizeForSearch(it) }.orEmpty()
        val codeMatches = normInvCode.isNotEmpty() && normInvCode in masterProduct.normalizedAllCodes
        if (codeMatches) {
            matching.add("Código comercial coincidente ($normInvCode)")
        }

        val jaccard = jaccardSimilarity(inv.meaningfulWords, cat.meaningfulWords)
        val jaroWinkler = jaroWinklerSimilarity(inv.canonicalText, cat.canonicalText)
        val levenshtein = levenshteinSimilarity(inv.canonicalText, cat.canonicalText)
        val combinedLexical = (jaccard * 0.45 + jaroWinkler * 0.35 + levenshtein * 0.20)
            .coerceIn(0.0, 1.0)

        val overlapWords = (inv.meaningfulWords intersect cat.meaningfulWords).size
        val minWords = min(inv.meaningfulWords.size, cat.meaningfulWords.size).coerceAtLeast(1)
        val wordRatio = overlapWords.toDouble() / minWords.toDouble()

        val hasCriticalMissingGap = missing.isNotEmpty() || ((inv.families.isEmpty() || cat.families.isEmpty()) && !codeMatches)
        val hasEnoughConfirmedAttrs = matching.count { !it.startsWith("Código comercial") } >= 1

        return when {
            differing.isNotEmpty() -> CompatibilityEvaluation(
                status = CompatibilityStatus.INCOMPATIBLE,
                matchingSpecs = matching,
                differingSpecs = differing,
                missingSpecs = missing,
                justification = differing.joinToString("; "),
                recommendReview = true,
                lexicalSimilarity = combinedLexical,
            )
            hasEnoughConfirmedAttrs && !hasCriticalMissingGap && wordRatio >= 0.45 && combinedLexical >= 0.35 ->
                CompatibilityEvaluation(
                    status = CompatibilityStatus.COMPATIBLE,
                    matchingSpecs = matching,
                    differingSpecs = emptyList(),
                    missingSpecs = missing,
                    justification = matching.joinToString(" · "),
                    recommendReview = false,
                    lexicalSimilarity = combinedLexical,
                )
            codeMatches && !hasCriticalMissingGap && commonFamiliesSafe(inv, cat) && wordRatio >= 0.30 && (hasEnoughConfirmedAttrs || combinedLexical >= 0.40) ->
                CompatibilityEvaluation(
                    status = CompatibilityStatus.COMPATIBLE,
                    matchingSpecs = matching,
                    differingSpecs = emptyList(),
                    missingSpecs = missing,
                    justification = "Código coincidente y especificaciones consistentes (${matching.joinToString(", ")})",
                    recommendReview = false,
                    lexicalSimilarity = combinedLexical,
                )
            else -> CompatibilityEvaluation(
                status = CompatibilityStatus.AMBIGUOUS,
                matchingSpecs = matching,
                differingSpecs = emptyList(),
                missingSpecs = missing.ifEmpty {
                    listOf("Faltan atributos verificables suficientes para confirmar compatibilidad")
                },
                justification = buildString {
                    append("Coincidencia parcial o incompleta (${(combinedLexical * 100).toInt()}% léxica); ")
                    append("no se asume equivalencia automática sin validar especificaciones.")
                },
                recommendReview = true,
                lexicalSimilarity = combinedLexical,
            )
        }
    }

    fun levenshteinDistance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(
                    min(curr[j - 1] + 1, prev[j] + 1),
                    prev[j - 1] + cost,
                )
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.length]
    }

    fun levenshteinSimilarity(a: String, b: String): Double {
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 1.0
        return (1.0 - levenshteinDistance(a, b).toDouble() / maxLen.toDouble()).coerceIn(0.0, 1.0)
    }

    fun jaroWinklerSimilarity(s1: String, s2: String): Double {
        if (s1 == s2) return 1.0
        if (s1.isEmpty() || s2.isEmpty()) return 0.0
        val matchWindow = (max(s1.length, s2.length) / 2 - 1).coerceAtLeast(0)
        val s1Matches = BooleanArray(s1.length)
        val s2Matches = BooleanArray(s2.length)
        var matches = 0
        for (i in s1.indices) {
            val start = max(0, i - matchWindow)
            val end = min(i + matchWindow + 1, s2.length)
            for (j in start until end) {
                if (s2Matches[j] || s1[i] != s2[j]) continue
                s1Matches[i] = true
                s2Matches[j] = true
                matches++
                break
            }
        }
        if (matches == 0) return 0.0
        var transpositions = 0.0
        var k = 0
        for (i in s1.indices) {
            if (!s1Matches[i]) continue
            while (!s2Matches[k]) k++
            if (s1[i] != s2[k]) transpositions += 1.0
            k++
        }
        val m = matches.toDouble()
        val jaro = ((m / s1.length) + (m / s2.length) + ((m - transpositions / 2.0) / m)) / 3.0
        var prefix = 0
        val maxPrefix = min(4, min(s1.length, s2.length))
        while (prefix < maxPrefix && s1[prefix] == s2[prefix]) prefix++
        return (jaro + prefix * 0.1 * (1.0 - jaro)).coerceIn(0.0, 1.0)
    }

    fun jaccardSimilarity(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() && b.isEmpty()) return 1.0
        val union = (a union b).size
        if (union == 0) return 0.0
        return (a intersect b).size.toDouble() / union.toDouble()
    }

    private fun commonFamiliesSafe(inv: ExtractedSpecs, cat: ExtractedSpecs): Boolean {
        if (inv.families.isNotEmpty() && cat.families.isNotEmpty()) {
            return (inv.families intersect cat.families).isNotEmpty()
        }
        return true
    }

    private fun parseNumberOrFraction(raw: String): Double? {
        if (raw.contains('/')) {
            val parts = raw.split('/')
            if (parts.size == 2) {
                val n = parts[0].toDoubleOrNull() ?: return null
                val d = parts[1].toDoubleOrNull() ?: return null
                if (d != 0.0) return n / d
            }
            return null
        }
        return raw.toDoubleOrNull()
    }

    private fun roundTenth(v: Double): Double = (v * 10.0).toLong() / 10.0
}
