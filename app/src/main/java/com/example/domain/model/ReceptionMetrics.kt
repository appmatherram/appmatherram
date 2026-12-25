package com.example.domain.model

import com.example.domain.catalog.WarehouseCatalog
import kotlin.math.abs

/**
 * Motor determinista de cálculos logísticos de MATHERRAM.
 * Todas las operaciones aritméticas, validaciones, agregaciones de movimientos parciales,
 * reglas de distribución por bodega M1..M1000 e indicadores de cierre se calculan
 * por programación convencional (nunca mediante IA).
 */
object ReceptionCalculator {

    data class CountValidationResult(
        val isValid: Boolean,
        val warehouseQuantity: Int = 0,
        val difference: Int = 0,
        val targetStatus: ItemCountStatus = ItemCountStatus.PENDING,
        val requiresZeroConfirmation: Boolean = false,
        val errorMessage: String? = null,
    )

    data class MovementAllocationInput(
        val warehouseId: String,
        val quantity: Int?,
        val boxOrLotId: String = "",
        val hasEvidencePhoto: Boolean,
    )

    data class MovementCaptureValidation(
        val isValid: Boolean,
        val totalAllocatedToWarehouses: Int = 0,
        val remainingToDistribute: Int = 0,
        val normalizedAllocations: List<WarehouseStorageAllocation> = emptyList(),
        val requiresZeroConfirmation: Boolean = false,
        val errorMessage: String? = null,
    )

    data class ItemAggregationSummary(
        val itemId: String,
        val expectedQuantity: Long,
        val totalReceived: Long,
        val totalShelf: Long,
        val totalWarehouse: Long,
        val difference: Long,
        val movementCount: Int,
        val status: ItemCountStatus,
        val isDefinitiveShortage: Boolean,
        val isPartialWhileOpen: Boolean,
        val warehouseBreakdown: Map<String, Long>,
    )

    data class AggregatedInvoiceTotals(
        val totalCodes: Long,
        val totalExpectedPieces: Long,
        val reviewedCodes: Long,
        val partialCodes: Long,
        val completeCodes: Long,
        val correctCodes: Long,
        val shortageCodes: Long,
        val definitiveShortageCodes: Long,
        val overageCodes: Long,
        val discrepancyCodes: Long,
        val pendingCodes: Long,
        val totalReceivedPieces: Long,
        val totalShortagePieces: Long,
        val totalOveragePieces: Long,
        val totalShelfPieces: Long,
        val totalWarehousePieces: Long,
        val movementCount: Long,
        val reviewProgressPercent: Double,
        val accuracyPercent: Double?,
        val participantUids: List<String>,
        val participantNames: List<String>,
    )

    data class EmployeeContribution(
        val employeeUid: String,
        val employeeName: String,
        val movementCount: Int,
        val distinctItemsCount: Int,
        val codesCounted: Int,
        val exactCodes: Int,
        val discrepancyCodes: Int,
        val totalReceivedPieces: Long,
        val totalShelfPieces: Long,
        val totalWarehousePieces: Long,
        val warehouseIds: List<String>,
    )

    data class ClosureReadinessReport(
        val canClose: Boolean,
        val blockingReasons: List<String>,
        val activeParticipantNames: List<String>,
        val unreviewedItemsCount: Int,
        val hasShortagesOrOverages: Boolean,
    )

    data class ConsolidationAnalysis(
        val consolidatableCodeGroups: List<String>,
        val unitConflictCodes: List<String>,
    )

    /**
     * Valida la captura simple heredada y mantiene compatibilidad con cálculos existentes.
     */
    fun validatePhysicalCount(
        expectedQuantity: Int,
        receivedQuantity: Int?,
        shelfQuantity: Int?,
        zeroExplicitlyConfirmed: Boolean,
    ): CountValidationResult {
        if (receivedQuantity == null) {
            return CountValidationResult(
                isValid = false,
                errorMessage = "Ingresa la cantidad total de piezas contadas físicamente.",
            )
        }
        if (shelfQuantity == null) {
            return CountValidationResult(
                isValid = false,
                errorMessage = "Ingresa cuántas piezas se acomodarán en anaquel o gancho.",
            )
        }
        if (receivedQuantity < 0 || shelfQuantity < 0) {
            return CountValidationResult(
                isValid = false,
                errorMessage = "Las cantidades no pueden ser negativas.",
            )
        }
        if (shelfQuantity > receivedQuantity) {
            return CountValidationResult(
                isValid = false,
                errorMessage = "La cantidad para anaquel ($shelfQuantity) no puede superar las piezas contadas ($receivedQuantity).",
            )
        }
        if (receivedQuantity == 0 && !zeroExplicitlyConfirmed) {
            return CountValidationResult(
                isValid = false,
                warehouseQuantity = 0,
                difference = -expectedQuantity,
                targetStatus = ItemCountStatus.DISCREPANCY,
                requiresZeroConfirmation = true,
                errorMessage = "Confirma expresamente que llegaron 0 piezas de este producto.",
            )
        }

        val warehouseQuantity = receivedQuantity - shelfQuantity
        val difference = receivedQuantity - expectedQuantity
        val targetStatus = if (difference == 0) ItemCountStatus.EXACT else ItemCountStatus.DISCREPANCY

        return CountValidationResult(
            isValid = true,
            warehouseQuantity = warehouseQuantity,
            difference = difference,
            targetStatus = targetStatus,
            requiresZeroConfirmation = false,
        )
    }

    /**
     * Regla obligatoria (§24-§26):
     * Piezas recibidas = piezas exhibidas + suma de piezas almacenadas en todas las bodegas M1..M1000.
     * Si warehouseQuantity == 0 (todo exhibido), NO solicita fotografías de caja de bodega.
     * Si alguna bodega recibe >= 1 pieza, valida existencia M1..M1000 y exige fotografía de evidencia.
     */
    fun validateMovementCapture(
        receivedQuantity: Int?,
        shelfQuantity: Int?,
        allocations: List<MovementAllocationInput>,
        zeroExplicitlyConfirmed: Boolean,
    ): MovementCaptureValidation {
        if (receivedQuantity == null) {
            return MovementCaptureValidation(
                isValid = false,
                errorMessage = "Ingresa la cantidad física recibida.",
            )
        }
        if (shelfQuantity == null) {
            return MovementCaptureValidation(
                isValid = false,
                errorMessage = "Ingresa la cantidad exhibida en anaquel o gancho.",
            )
        }
        if (receivedQuantity < 0 || shelfQuantity < 0) {
            return MovementCaptureValidation(
                isValid = false,
                errorMessage = "No se permiten cantidades negativas.",
            )
        }
        if (shelfQuantity > receivedQuantity) {
            return MovementCaptureValidation(
                isValid = false,
                remainingToDistribute = receivedQuantity - shelfQuantity,
                errorMessage = "Las piezas exhibidas ($shelfQuantity) no pueden superar las recibidas ($receivedQuantity).",
            )
        }
        if (receivedQuantity == 0 && !zeroExplicitlyConfirmed) {
            return MovementCaptureValidation(
                isValid = false,
                requiresZeroConfirmation = true,
                errorMessage = "Confirma expresamente que no llegó mercancía de este producto (0 piezas).",
            )
        }

        val requiredWarehouseTotal = receivedQuantity - shelfQuantity
        var allocatedSum = 0
        val normalizedList = mutableListOf<WarehouseStorageAllocation>()

        if (requiredWarehouseTotal == 0) {
            val anyPositiveAlloc = allocations.any { (it.quantity ?: 0) > 0 }
            if (anyPositiveAlloc) {
                return MovementCaptureValidation(
                    isValid = false,
                    totalAllocatedToWarehouses = allocations.sumOf { it.quantity ?: 0 },
                    remainingToDistribute = requiredWarehouseTotal - allocations.sumOf { it.quantity ?: 0 },
                    errorMessage = "Toda la mercancía fue exhibida; elimina las cantidades asignadas a bodega.",
                )
            }
            return MovementCaptureValidation(
                isValid = true,
                totalAllocatedToWarehouses = 0,
                remainingToDistribute = 0,
                normalizedAllocations = emptyList(),
            )
        }

        for ((index, alloc) in allocations.withIndex()) {
            val qty = alloc.quantity ?: 0
            if (qty < 0) {
                return MovementCaptureValidation(
                    isValid = false,
                    errorMessage = "La cantidad asignada en la distribución #${index + 1} no puede ser negativa.",
                )
            }
            if (qty == 0) continue

            val loc = WarehouseCatalog.findById(alloc.warehouseId)
                ?: return MovementCaptureValidation(
                    isValid = false,
                    errorMessage = if (alloc.warehouseId.isBlank()) {
                        "Selecciona una bodega (M1..M1000) para las $qty piezas asignadas."
                    } else {
                        "La bodega \"${alloc.warehouseId}\" no existe en el catálogo M1–M1000."
                    },
                )

            if (!alloc.hasEvidencePhoto) {
                return MovementCaptureValidation(
                    isValid = false,
                    errorMessage = "Adjunta o reutiliza la fotografía obligatoria de la caja para ${loc.displayName}.",
                )
            }

            allocatedSum += qty
            normalizedList.add(
                WarehouseStorageAllocation(
                    warehouseId = loc.id,
                    warehouseName = loc.displayName,
                    quantity = qty.toLong(),
                    boxOrLotId = alloc.boxOrLotId.trim().ifBlank { null },
                ),
            )
        }

        if (allocatedSum > receivedQuantity) {
            return MovementCaptureValidation(
                isValid = false,
                totalAllocatedToWarehouses = allocatedSum,
                remainingToDistribute = requiredWarehouseTotal - allocatedSum,
                errorMessage = "La suma almacenada en bodegas ($allocatedSum) excede el total permitido ($requiredWarehouseTotal).",
            )
        }

        val remaining = requiredWarehouseTotal - allocatedSum
        if (remaining != 0) {
            return MovementCaptureValidation(
                isValid = false,
                totalAllocatedToWarehouses = allocatedSum,
                remainingToDistribute = remaining,
                errorMessage = if (remaining > 0) {
                    "Faltan $remaining piezas por distribuir en bodega (Exhibición + Bodegas debe ser igual a $receivedQuantity)."
                } else {
                    "Excediste la distribución en bodega por ${abs(remaining)} piezas."
                },
            )
        }

        return MovementCaptureValidation(
            isValid = true,
            totalAllocatedToWarehouses = allocatedSum,
            remainingToDistribute = 0,
            normalizedAllocations = normalizedList,
        )
    }

    /**
     * Agrega todos los movimientos individuales confirmados de una partida sin sobrescribir
     * los registros parciales de otros empleados.
     * Conserva compatibilidad hacia atrás con partidas históricas sin subcolección movements.
     */
    fun aggregateItemMovements(
        item: InvoiceItem,
        movements: List<ReceptionMovement>,
        invoiceIsClosed: Boolean = false,
    ): ItemAggregationSummary {
        val activeMovements = movements.filter { it.itemId == item.id && it.status != "SUPERSEDED" }
        val warehouseMap = linkedMapOf<String, Long>()

        if (activeMovements.isNotEmpty()) {
            val totalReceived = activeMovements.sumOf { it.receivedQuantity }
            val totalShelf = activeMovements.sumOf { it.shelfQuantity }
            val totalWarehouse = activeMovements.sumOf { it.warehouseQuantity }
            val anyZeroConfirm = activeMovements.any { it.recordType == "NO_ARRIVAL_CONFIRMATION" } || item.zeroConfirmed
            val anyDefinitiveShortageConfirm = activeMovements.any {
                it.recordType == "DEFINITIVE_SHORTAGE_CONFIRMATION" || it.recordType == "NO_ARRIVAL_CONFIRMATION"
            } || (item.statusEnum == ItemCountStatus.DISCREPANCY && (item.difference ?: 0L) < 0L)
            activeMovements.forEach { mv ->
                mv.allocations.forEach { alloc ->
                    if (alloc.warehouseId.isNotBlank() && alloc.quantity > 0L) {
                        warehouseMap[alloc.warehouseId] = (warehouseMap[alloc.warehouseId] ?: 0L) + alloc.quantity
                    }
                }
            }
            val diff = totalReceived - item.expectedQuantity
            val isDefinitiveShort = diff < 0L && (invoiceIsClosed || anyDefinitiveShortageConfirm || (totalReceived == 0L && anyZeroConfirm))
            val status = when {
                diff == 0L -> ItemCountStatus.EXACT
                totalReceived > item.expectedQuantity -> ItemCountStatus.DISCREPANCY
                isDefinitiveShort -> ItemCountStatus.DISCREPANCY
                else -> ItemCountStatus.PARTIAL
            }
            return ItemAggregationSummary(
                itemId = item.id,
                expectedQuantity = item.expectedQuantity,
                totalReceived = totalReceived,
                totalShelf = totalShelf,
                totalWarehouse = totalWarehouse,
                difference = diff,
                movementCount = activeMovements.size,
                status = status,
                isDefinitiveShortage = isDefinitiveShort,
                isPartialWhileOpen = diff < 0L && !isDefinitiveShort,
                warehouseBreakdown = warehouseMap,
            )
        }

        // Respaldo para partidas heredadas previas a la arquitectura de movimientos parciales
        val received = item.receivedQuantity ?: 0L
        val shelf = item.shelfQuantity ?: 0L
        val warehouse = item.warehouseQuantity ?: (received - shelf).coerceAtLeast(0L)
        val counted = item.statusEnum.isCounted()
        val diff = if (counted) received - item.expectedQuantity else -item.expectedQuantity
        val legacyDefinitive = counted && diff < 0L && (
            invoiceIsClosed ||
                item.zeroConfirmed ||
                (item.statusEnum == ItemCountStatus.DISCREPANCY && (item.difference ?: 0L) < 0L)
            )
        return ItemAggregationSummary(
            itemId = item.id,
            expectedQuantity = item.expectedQuantity,
            totalReceived = if (counted) received else 0L,
            totalShelf = if (counted) shelf else 0L,
            totalWarehouse = if (counted) warehouse else 0L,
            difference = diff,
            movementCount = if (counted) 1 else 0,
            status = item.statusEnum,
            isDefinitiveShortage = legacyDefinitive,
            isPartialWhileOpen = counted && diff < 0L && !legacyDefinitive,
            warehouseBreakdown = emptyMap(),
        )
    }

    /**
     * Calcula los totales e indicadores de una factura distinguiendo claramente:
     * avance de revisión vs exactitud, recepción parcial abierta vs faltante definitivo,
     * y sin compensar sobrantes de un producto contra faltantes de otro (§35).
     */
    fun computeInvoiceTotals(
        items: List<InvoiceItem>,
        movements: List<ReceptionMovement> = emptyList(),
        invoiceIsClosed: Boolean = false,
    ): AggregatedInvoiceTotals {
        val activeItems = items.filter { !it.excludedNonInventory }
        val totalCodes = activeItems.size.toLong()
        var totalExpectedPieces = 0L
        var reviewedCodes = 0L
        var partialCodes = 0L
        var completeCodes = 0L
        var correctCodes = 0L
        var shortageCodes = 0L
        var definitiveShortageCodes = 0L
        var overageCodes = 0L
        var totalReceivedPieces = 0L
        var totalShortagePieces = 0L
        var totalOveragePieces = 0L
        var totalShelfPieces = 0L
        var totalWarehousePieces = 0L
        var totalMovementCount = 0L

        val participantMap = linkedMapOf<String, String>()
        movements.filter { it.status != "SUPERSEDED" }.forEach { mv ->
            if (mv.employeeUid.isNotBlank() && mv.employeeName.isNotBlank()) {
                participantMap[mv.employeeUid] = mv.employeeName
            }
        }

        for (item in activeItems) {
            totalExpectedPieces += item.expectedQuantity
            val agg = aggregateItemMovements(item, movements, invoiceIsClosed)
            totalMovementCount += agg.movementCount.toLong()

            if (agg.movementCount > 0 || item.statusEnum.isCounted()) {
                reviewedCodes++
                totalReceivedPieces += agg.totalReceived
                totalShelfPieces += agg.totalShelf
                totalWarehousePieces += agg.totalWarehouse

                if (item.countedByUid != null && item.countedByName != null) {
                    participantMap.putIfAbsent(item.countedByUid, item.countedByName)
                }

                when {
                    agg.difference == 0L -> {
                        completeCodes++
                        correctCodes++
                    }
                    agg.difference < 0L -> {
                        if (agg.isDefinitiveShortage) {
                            definitiveShortageCodes++
                        } else {
                            partialCodes++
                        }
                        shortageCodes++
                        totalShortagePieces += abs(agg.difference)
                    }
                    else -> {
                        completeCodes++
                        overageCodes++
                        totalOveragePieces += agg.difference
                    }
                }
            }
        }

        val discrepancyCodes = shortageCodes + overageCodes
        val pendingCodes = (totalCodes - reviewedCodes).coerceAtLeast(0L)
        val reviewProgress = if (totalCodes == 0L) 0.0 else (reviewedCodes.toDouble() / totalCodes.toDouble()) * 100.0
        val exactDenominator = completeCodes + definitiveShortageCodes
        val accuracy = if (exactDenominator == 0L) null else (correctCodes.toDouble() / exactDenominator.toDouble()) * 100.0

        val uids = participantMap.keys.take(50)
        val names = uids.map { participantMap[it].orEmpty() }

        return AggregatedInvoiceTotals(
            totalCodes = totalCodes,
            totalExpectedPieces = totalExpectedPieces,
            reviewedCodes = reviewedCodes,
            partialCodes = partialCodes,
            completeCodes = completeCodes,
            correctCodes = correctCodes,
            shortageCodes = shortageCodes,
            definitiveShortageCodes = definitiveShortageCodes,
            overageCodes = overageCodes,
            discrepancyCodes = discrepancyCodes,
            pendingCodes = pendingCodes,
            totalReceivedPieces = totalReceivedPieces,
            totalShortagePieces = totalShortagePieces,
            totalOveragePieces = totalOveragePieces,
            totalShelfPieces = totalShelfPieces,
            totalWarehousePieces = totalWarehousePieces,
            movementCount = totalMovementCount,
            reviewProgressPercent = reviewProgress,
            accuracyPercent = accuracy,
            participantUids = uids,
            participantNames = names,
        )
    }

    /**
     * Resume la participación individual por empleado a partir de movimientos reales
     * (y conteos heredados si no hay movimientos).
     */
    fun computeEmployeeContributions(
        items: List<InvoiceItem>,
        movements: List<ReceptionMovement> = emptyList(),
    ): List<EmployeeContribution> {
        val activeMovements = movements.filter { it.status != "SUPERSEDED" && it.employeeUid.isNotBlank() }
        if (activeMovements.isNotEmpty()) {
            return activeMovements
                .groupBy { it.employeeUid }
                .map { (uid, mvs) ->
                    val name = mvs.firstOrNull { it.employeeName.isNotBlank() }?.employeeName ?: uid
                    val distinctItems = mvs.map { it.itemId }.toSet().size
                    val warehouses = mvs.flatMap { it.warehouseIds }.distinct()
                    EmployeeContribution(
                        employeeUid = uid,
                        employeeName = name,
                        movementCount = mvs.size,
                        distinctItemsCount = distinctItems,
                        codesCounted = distinctItems,
                        exactCodes = 0,
                        discrepancyCodes = 0,
                        totalReceivedPieces = mvs.sumOf { it.receivedQuantity },
                        totalShelfPieces = mvs.sumOf { it.shelfQuantity },
                        totalWarehousePieces = mvs.sumOf { it.warehouseQuantity },
                        warehouseIds = warehouses,
                    )
                }
                .sortedByDescending { it.totalReceivedPieces }
        }

        return items
            .filter { it.statusEnum.isCounted() && !it.countedByUid.isNullOrBlank() }
            .groupBy { it.countedByUid!! }
            .map { (uid, employeeItems) ->
                val name = employeeItems.firstNotNullOfOrNull { it.countedByName } ?: uid
                EmployeeContribution(
                    employeeUid = uid,
                    employeeName = name,
                    movementCount = employeeItems.size,
                    distinctItemsCount = employeeItems.size,
                    codesCounted = employeeItems.size,
                    exactCodes = employeeItems.count { it.statusEnum == ItemCountStatus.EXACT },
                    discrepancyCodes = employeeItems.count { it.statusEnum == ItemCountStatus.DISCREPANCY },
                    totalReceivedPieces = employeeItems.sumOf { it.receivedQuantity ?: 0L },
                    totalShelfPieces = employeeItems.sumOf { it.shelfQuantity ?: 0L },
                    totalWarehousePieces = employeeItems.sumOf { it.warehouseQuantity ?: 0L },
                    warehouseIds = emptyList(),
                )
            }
            .sortedByDescending { it.codesCounted }
    }

    /**
     * Verifica todas las condiciones obligatorias antes de permitir el cierre general de una recepción (§34).
     */
    fun evaluateClosureReadiness(
        items: List<InvoiceItem>,
        movements: List<ReceptionMovement>,
        participants: List<ReceptionParticipant>,
        pendingUploadCount: Int,
        localDraftCountForInvoice: Int,
        activeLocksCount: Int,
        activeLotsCount: Int,
        openCorrectionRequestsCount: Int = 0,
        movementsMissingEvidenceCount: Int = 0,
        pendingOfflineSyncCountForInvoice: Int = 0,
    ): ClosureReadinessReport {
        val reasons = mutableListOf<String>()
        val activeParts = participants.filter { it.statusEnum.isOpen() }.map { it.displayName.ifBlank { it.userId } }
        if (activeParts.isNotEmpty()) {
            reasons.add("Participantes aún activos: ${activeParts.joinToString(", ")}")
        }
        if (pendingOfflineSyncCountForInvoice > 0) {
            reasons.add("Existen $pendingOfflineSyncCountForInvoice operaciones en cola offline pendientes de sincronizar")
        }
        if (pendingUploadCount > 0) {
            reasons.add("Existen $pendingUploadCount evidencias fotográficas pendientes de subida")
        }
        if (localDraftCountForInvoice > 0) {
            reasons.add("Existen $localDraftCountForInvoice borradores locales sin confirmar")
        }
        if (activeLocksCount > 0) {
            reasons.add("Hay $activeLocksCount partidas en revisión activa")
        }
        if (activeLotsCount > 0) {
            reasons.add("Hay $activeLotsCount lotes o cajas en proceso sin finalizar")
        }
        if (openCorrectionRequestsCount > 0) {
            reasons.add("Existen $openCorrectionRequestsCount solicitudes de corrección abiertas sin resolver")
        }
        if (movementsMissingEvidenceCount > 0) {
            reasons.add("Existen $movementsMissingEvidenceCount movimientos en bodega sin fotografía de evidencia vinculada")
        }

        val activeItems = items.filter { !it.excludedNonInventory }
        val unreviewed = activeItems.count { item ->
            val agg = aggregateItemMovements(item, movements, invoiceIsClosed = true)
            agg.movementCount == 0 && !item.statusEnum.isCounted()
        }
        if (unreviewed > 0) {
            reasons.add("Faltan $unreviewed productos por revisar o confirmar en 0 piezas")
        }

        val hasVariances = activeItems.any { item ->
            val agg = aggregateItemMovements(item, movements, invoiceIsClosed = true)
            agg.difference != 0L
        }

        return ClosureReadinessReport(
            canClose = reasons.isEmpty(),
            blockingReasons = reasons,
            activeParticipantNames = activeParts,
            unreviewedItemsCount = unreviewed,
            hasShortagesOrOverages = hasVariances,
        )
    }

    /**
     * Conversión autorizada de unidades facturadas a piezas esperadas para recepción (§17).
     */
    fun calculateExpectedPiecesWithConversion(
        originalQuantity: Int,
        conversionFactor: Int,
    ): Int {
        require(originalQuantity >= 1) { "La cantidad original debe ser al menos 1." }
        require(conversionFactor >= 1) { "El factor de conversión debe ser al menos 1." }
        return originalQuantity * conversionFactor
    }

    fun analyzeDuplicateLines(items: List<ExtractedLineItemDraft>): ConsolidationAnalysis {
        val byCode = items.filter { !it.excludedNonInventory }.groupBy { it.productCode.trim() }
        val consolidatable = mutableListOf<String>()
        val conflicts = mutableListOf<String>()

        byCode.forEach { (code, group) ->
            if (code.isNotBlank() && group.size > 1) {
                val units = group.map { it.unitOfMeasure.trim().uppercase() }.toSet()
                if (units.size <= 1) {
                    consolidatable.add(code)
                } else {
                    conflicts.add(code)
                }
            }
        }
        return ConsolidationAnalysis(
            consolidatableCodeGroups = consolidatable,
            unitConflictCodes = conflicts,
        )
    }

    fun consolidateSameUnitLines(items: List<ExtractedLineItemDraft>): List<ExtractedLineItemDraft> {
        val grouped = linkedMapOf<Pair<String, String>, MutableList<ExtractedLineItemDraft>>()
        items.forEach { item ->
            val key = item.productCode.trim() to item.unitOfMeasure.trim().uppercase()
            grouped.getOrPut(key) { mutableListOf() }.add(item)
        }
        var lineIdx = 1
        return grouped.values.map { group ->
            val first = group.first()
            if (group.size == 1) {
                first.copy(lineNumber = lineIdx++)
            } else {
                val totalQty = group.sumOf { it.expectedQuantity }
                val totalOrig = group.sumOf { it.originalQuantity }
                val anyDoubtful = group.any { it.doubtfulData }
                val combinedReasons = group.mapNotNull { it.doubtfulReason }.distinct().joinToString("; ").ifBlank { null }
                first.copy(
                    lineNumber = lineIdx++,
                    expectedQuantity = totalQty,
                    originalQuantity = totalOrig,
                    doubtfulData = anyDoubtful,
                    doubtfulReason = combinedReasons,
                    consolidatedCount = group.sumOf { it.consolidatedCount },
                )
            }
        }
    }

    fun formatPercent(value: Double?): String {
        if (value == null) return "No disponible"
        val rounded = (value * 10.0).toLong() / 10.0
        return if (rounded % 1.0 == 0.0) "${rounded.toInt()}%" else "${rounded}%"
    }
}
