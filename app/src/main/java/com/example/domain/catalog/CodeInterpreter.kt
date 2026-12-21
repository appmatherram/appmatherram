package com.example.domain.catalog

import com.example.domain.model.CodeKind
import java.util.Locale

/**
 * Motor determinista de validación, normalización y clasificación fila por fila
 * de códigos de proveedor y códigos de barras comerciales (EAN-8, EAN-13, UPC-A, UPC-E, GTIN-14).
 * Conserva ceros iniciales, detecta notación científica corrupta de Excel y jamás
 * adivina identidades globales por posición de columna.
 */
object CodeInterpreter {

    private val SCIENTIFIC_NOTATION_REGEX = Regex("^[+-]?\\d+(?:[.,]\\d+)?[eE][+-]?\\d+$")
    private val DIGITS_ONLY_REGEX = Regex("^\\d+$")
    private val ALPHANUMERIC_WITH_LETTERS_REGEX = Regex(".*[A-Za-z].*")
    private val NON_CODE_DECORATION_REGEX = Regex("\\s+")

    data class InterpretedCode(
        val rawValue: String,
        val normalizedValue: String,
        val kind: CodeKind,
        val barcodeFormat: String? = null,
        val validCheckDigit: Boolean = false,
        val isCorruptedScientific: Boolean = false,
        val confidence: Int = 0,
    )

    data class RowCodeInterpretation(
        val code1: InterpretedCode,
        val code2: InterpretedCode,
        val identifiedProviderCode: String?,
        val identifiedBarcode: String?,
        val identifiedBarcodeFormat: String?,
        val ambiguous: Boolean,
        val hasCorruptedCode: Boolean,
        val corruptionNote: String?,
        val classificationNote: String,
    )

    fun isScientificNotationCorruption(raw: String): Boolean {
        val trimmed = raw.trim()
        return SCIENTIFIC_NOTATION_REGEX.matches(trimmed)
    }

    /**
     * Conserva separadores significativos (-, /, .) y letras, eliminando solo espacios
     * redundantes y pasando a mayúsculas para búsquedas sin distinguir mayúsculas/minúsculas.
     */
    fun normalize(raw: String): String = normalizeForSearch(raw)

    fun normalizeForSearch(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return NON_CODE_DECORATION_REGEX.replace(trimmed, "").uppercase(Locale.ROOT)
    }

    /**
     * Genera variantes adicionales seguras de búsqueda sin destruir la clave original
     * (por ejemplo, si el usuario captura con o sin ceros iniciales o con espacios).
     */
    fun buildSearchVariants(raw: String): List<String> {
        val base = normalizeForSearch(raw)
        if (base.isEmpty()) return emptyList()
        val variants = linkedSetOf(base)
        if (DIGITS_ONLY_REGEX.matches(base)) {
            val trimmedLeadingZeros = base.trimStart('0')
            if (trimmedLeadingZeros.isNotEmpty() && trimmedLeadingZeros != base) {
                variants.add(trimmedLeadingZeros)
            }
        }
        return variants.toList()
    }

    fun detectGtinBarcodeFormat(digits: String): Pair<String, Boolean>? {
        if (!DIGITS_ONLY_REGEX.matches(digits)) return null
        return when (digits.length) {
            8 -> "EAN-8" to verifyMod10CheckDigit(digits)
            12 -> "UPC-A" to verifyMod10CheckDigit(digits)
            13 -> "EAN-13" to verifyMod10CheckDigit(digits)
            14 -> "GTIN-14" to verifyMod10CheckDigit(digits)
            6, 7 -> null // demasiado corto para GTIN estándar
            else -> null
        }
    }

    fun verifyUpcECheckDigit(digits: String): Boolean {
        if (!DIGITS_ONLY_REGEX.matches(digits)) return false
        if (digits.length != 8 && digits.length != 6) return false
        if (digits.length == 8 && (digits[0] == '0' || digits[0] == '1')) {
            val expanded = expandUpcEToUpcA(digits) ?: return false
            return verifyMod10CheckDigit(expanded)
        }
        return false
    }

    private fun expandUpcEToUpcA(upcE: String): String? {
        if (upcE.length != 8) return null
        val ns = upcE[0]
        val d1 = upcE[1]
        val d2 = upcE[2]
        val d3 = upcE[3]
        val d4 = upcE[4]
        val d5 = upcE[5]
        val d6 = upcE[6]
        val check = upcE[7]
        val body = when (d6) {
            '0', '1', '2' -> "$ns$d1$d2${d6}0000$d3$d4$d5"
            '3' -> "$ns$d1$d2${d3}00000$d4$d5"
            '4' -> "$ns$d1$d2$d3${d4}00000$d5"
            else -> "$ns$d1$d2$d3$d4${d5}0000$d6"
        }
        return "$body$check"
    }

    /**
     * Validación estándar GS1 Mod-10 para EAN-8, UPC-A, EAN-13 y GTIN-14.
     */
    fun verifyMod10CheckDigit(digits: String): Boolean {
        if (digits.length !in setOf(8, 12, 13, 14) || !DIGITS_ONLY_REGEX.matches(digits)) return false
        val body = digits.dropLast(1)
        val expectedCheck = digits.last().digitToInt()
        var sum = 0
        // Ponderación GS1 desde la derecha (posición más a la derecha de body lleva peso 3)
        var weight = 3
        for (i in body.length - 1 downTo 0) {
            sum += body[i].digitToInt() * weight
            weight = if (weight == 3) 1 else 3
        }
        val computed = (10 - (sum % 10)) % 10
        return computed == expectedCheck
    }

    fun interpretSingleCode(raw: String, knownBarcodes: Set<String> = emptySet()): InterpretedCode {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return InterpretedCode("", "", CodeKind.EMPTY)
        }
        if (isScientificNotationCorruption(trimmed)) {
            return InterpretedCode(
                rawValue = trimmed,
                normalizedValue = normalizeForSearch(trimmed),
                kind = CodeKind.CORRUPTED_SCIENTIFIC,
                isCorruptedScientific = true,
                confidence = 0,
            )
        }
        val normalized = normalizeForSearch(trimmed)
        if (normalized in knownBarcodes) {
            val gtin = detectGtinBarcodeFormat(normalized)
            return InterpretedCode(
                rawValue = trimmed,
                normalizedValue = normalized,
                kind = CodeKind.COMMERCIAL_BARCODE,
                barcodeFormat = gtin?.first ?: "EQUIVALENCIA",
                validCheckDigit = gtin?.second ?: true,
                confidence = 98,
            )
        }

        val gtinMatch = detectGtinBarcodeFormat(normalized)
        if (gtinMatch != null) {
            val (fmt, validCheck) = gtinMatch
            return InterpretedCode(
                rawValue = trimmed,
                normalizedValue = normalized,
                kind = if (validCheck) CodeKind.COMMERCIAL_BARCODE else CodeKind.AMBIGUOUS,
                barcodeFormat = fmt,
                validCheckDigit = validCheck,
                confidence = if (validCheck) 95 else 55,
            )
        }

        if (verifyUpcECheckDigit(normalized)) {
            return InterpretedCode(
                rawValue = trimmed,
                normalizedValue = normalized,
                kind = CodeKind.COMMERCIAL_BARCODE,
                barcodeFormat = "UPC-E",
                validCheckDigit = true,
                confidence = 92,
            )
        }

        // Contiene letras o separadores típicos de SKU proveedor o es un código numérico corto
        val hasLetters = ALPHANUMERIC_WITH_LETTERS_REGEX.matches(normalized)
        val looksLikeProvider = hasLetters || normalized.contains('-') || normalized.contains('/') ||
            normalized.contains('.') || normalized.length <= 7
        return InterpretedCode(
            rawValue = trimmed,
            normalizedValue = normalized,
            kind = if (looksLikeProvider) CodeKind.PROVIDER_CODE else CodeKind.AMBIGUOUS,
            confidence = if (hasLetters) 85 else 60,
        )
    }

    /**
     * Interpreta ambos códigos de una misma fila de manera independiente (sin importar
     * si en esa fila el código de proveedor viene en Columna 1 o Columna 2).
     */
    fun interpretRowCodes(
        rawCode1: String,
        rawCode2: String,
        knownBarcodes: Set<String> = emptySet(),
    ): RowCodeInterpretation {
        val c1 = interpretSingleCode(rawCode1, knownBarcodes)
        val c2 = interpretSingleCode(rawCode2, knownBarcodes)

        val corruptedReasons = buildList {
            if (c1.isCorruptedScientific) add("Código 1 con notación científica (${c1.rawValue})")
            if (c2.isCorruptedScientific) add("Código 2 con notación científica (${c2.rawValue})")
        }

        var providerCode: String? = null
        var barcode: String? = null
        var barcodeFormat: String? = null
        var ambiguous = false
        val note: String

        when {
            c1.kind == CodeKind.EMPTY && c2.kind == CodeKind.EMPTY -> {
                ambiguous = false
                note = "Sin códigos capturados."
            }
            c1.kind == CodeKind.COMMERCIAL_BARCODE && c2.kind == CodeKind.PROVIDER_CODE -> {
                barcode = c1.rawValue
                barcodeFormat = c1.barcodeFormat
                providerCode = c2.rawValue
                note = "Código 1 identificado como $barcodeFormat; Código 2 como código de proveedor."
            }
            c2.kind == CodeKind.COMMERCIAL_BARCODE && c1.kind == CodeKind.PROVIDER_CODE -> {
                providerCode = c1.rawValue
                barcode = c2.rawValue
                barcodeFormat = c2.barcodeFormat
                note = "Código 1 identificado como código de proveedor; Código 2 como $barcodeFormat."
            }
            c1.kind == CodeKind.COMMERCIAL_BARCODE && c2.kind == CodeKind.AMBIGUOUS -> {
                barcode = c1.rawValue
                barcodeFormat = c1.barcodeFormat
                providerCode = c2.rawValue
                note = "Código 1 validado como $barcodeFormat; Código 2 asignado como código de proveedor."
            }
            c2.kind == CodeKind.COMMERCIAL_BARCODE && c1.kind == CodeKind.AMBIGUOUS -> {
                providerCode = c1.rawValue
                barcode = c2.rawValue
                barcodeFormat = c2.barcodeFormat
                note = "Código 2 validado como $barcodeFormat; Código 1 asignado como código de proveedor."
            }
            c1.kind == CodeKind.COMMERCIAL_BARCODE && c2.kind == CodeKind.EMPTY -> {
                barcode = c1.rawValue
                barcodeFormat = c1.barcodeFormat
                note = "Solo se recibió $barcodeFormat válido."
            }
            c2.kind == CodeKind.COMMERCIAL_BARCODE && c1.kind == CodeKind.EMPTY -> {
                barcode = c2.rawValue
                barcodeFormat = c2.barcodeFormat
                note = "Solo se recibió $barcodeFormat válido."
            }
            c1.kind == CodeKind.PROVIDER_CODE && c2.kind == CodeKind.EMPTY -> {
                providerCode = c1.rawValue
                note = "Solo se recibió código de proveedor."
            }
            c2.kind == CodeKind.PROVIDER_CODE && c1.kind == CodeKind.EMPTY -> {
                providerCode = c2.rawValue
                note = "Solo se recibió código de proveedor."
            }
            else -> {
                // Ambiguo: ambos son alfanuméricos, ambos numéricos sin dígito verificador GTIN válido, etc.
                ambiguous = true
                note = "Identificación ambigua: se conservan ambos códigos activos para búsqueda y equivalencias."
            }
        }

        return RowCodeInterpretation(
            code1 = c1,
            code2 = c2,
            identifiedProviderCode = providerCode,
            identifiedBarcode = barcode,
            identifiedBarcodeFormat = barcodeFormat,
            ambiguous = ambiguous,
            hasCorruptedCode = corruptedReasons.isNotEmpty(),
            corruptionNote = corruptedReasons.joinToString("; ").ifBlank { null },
            classificationNote = note,
        )
    }

    /**
     * Genera tokens indexados para consultas Firestore `array-contains` sin descargar todo el catálogo.
     */
    fun buildSearchTokens(
        productName: String,
        code1: String,
        code2: String,
        equivalences: List<String> = emptyList(),
    ): List<String> {
        val tokens = linkedSetOf<String>()
        listOf(code1, code2).plus(equivalences).forEach { code ->
            buildSearchVariants(code).forEach { variant ->
                tokens.add(variant)
            }
        }
        val cleanName = stripAccents(productName).uppercase(Locale.ROOT)
        cleanName.split(Regex("[^A-Z0-9./\"-]+"))
            .map { it.trim('-', '.', '/') }
            .filter { it.length >= 2 }
            .forEach { word ->
                tokens.add(word)
                // Si el token incluye número con medida pegada ("19MM"), agregar ambos
                val numUnit = Regex("^(\\d+(?:[.,]\\d+)?)([A-Z]+)$").matchEntire(word)
                if (numUnit != null) {
                    tokens.add(numUnit.groupValues[1])
                }
            }
        return tokens.take(60)
    }

    fun stripAccents(input: String): String {
        val normalized = java.text.Normalizer.normalize(input, java.text.Normalizer.Form.NFD)
        return Regex("\\p{InCombiningDiacriticalMarks}+").replace(normalized, "")
    }
}
