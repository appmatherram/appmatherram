package com.example.domain.model

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

const val MATHERRAM_ORG_ID = "matherram"
const val INTERNAL_AUTH_DOMAIN = "staff.matherram.internal"
const val DEFAULT_LOCK_DURATION_SECONDS = 300L
const val CATALOG_SYNC_COLLECTION = "catalogSync"
const val CATALOG_CHUNKS_COLLECTION = "catalogChunks"
const val CATALOG_MANIFEST_DOC_ID = "manifest"
const val CATALOG_MIGRATION_DOC_ID = "migrationState"


private val USERNAME_FORMAT_REGEX = Regex("^[a-z0-9._-]{3,32}$")

fun normalizeUsername(raw: String): String =
    raw.trim().lowercase().replace(Regex("\\s+"), "")

fun isValidUsernameFormat(raw: String): Boolean =
    USERNAME_FORMAT_REGEX.matches(normalizeUsername(raw))

fun isStrongEnoughPassword(password: String): Boolean =
    password.length >= 8 && password.any { it.isLetter() } && password.any { it.isDigit() }

fun usernameToInternalAuthEmail(rawUsername: String): String =
    "${normalizeUsername(rawUsername)}@$INTERNAL_AUTH_DOMAIN"

enum class UserRole(val labelEs: String) {
    ADMIN("Administrador"),
    SUPERVISOR("Supervisor"),
    EMPLOYEE("Empleado");

    fun canImportInvoices(): Boolean = this == ADMIN || this == SUPERVISOR
    fun canValidateInvoices(): Boolean = this == ADMIN || this == SUPERVISOR
    fun canCloseReceptions(): Boolean = this == ADMIN || this == SUPERVISOR
    fun canApproveCorrections(): Boolean = this == ADMIN || this == SUPERVISOR
    fun canManageBarcodes(): Boolean = this == ADMIN || this == SUPERVISOR
    fun canManageCatalog(): Boolean = this == ADMIN || this == SUPERVISOR
    fun canViewReports(): Boolean = this == ADMIN || this == SUPERVISOR
    fun canViewAudit(): Boolean = this == ADMIN || this == SUPERVISOR
    fun canDeleteUnstartedInvoices(): Boolean = this == ADMIN || this == SUPERVISOR
    fun canDeleteStartedOrClosedReceptions(): Boolean = this == ADMIN
    fun canManageEmployees(): Boolean = this == ADMIN
    fun canManageSettings(): Boolean = this == ADMIN

    companion object {
        fun fromRaw(raw: String?): UserRole =
            entries.firstOrNull { it.name == raw } ?: EMPLOYEE
    }
}

enum class UserStatus(val labelEs: String) {
    PENDING_AUTHORIZATION("Pendiente de autorización"),
    ACTIVE("Activo"),
    REJECTED("Rechazado"),
    SUSPENDED("Suspendido"),
    DELETED("Eliminado");

    companion object {
        fun fromRaw(raw: String?, legacyActive: Boolean = false): UserStatus =
            entries.firstOrNull { it.name == raw }
                ?: if (legacyActive) ACTIVE else SUSPENDED
    }
}

enum class InvoiceSourceType(val labelEs: String) {
    PDF("PDF"),
    XML_CFDI("XML (CFDI)"),
    CAMERA_SCAN("Escáner documental"),
    PDF_AND_XML("XML + PDF adjunto");

    companion object {
        fun fromRaw(raw: String?): InvoiceSourceType =
            entries.firstOrNull { it.name == raw } ?: PDF
    }
}

enum class InvoiceStatus(val labelEs: String) {
    PENDING_VALIDATION("Pendiente de validación"),
    PENDING_RECEPTION("Pendiente de recepción"),
    IN_PROGRESS("En proceso"),
    PENDING_CLOSURE("Pendiente de cierre"),
    CLOSED_CLEAN("Finalizada sin incidencias"),
    CLOSED_WITH_INCIDENTS("Finalizada con incidencias"),
    CANCELLED("Cancelada");

    fun isOpenForCounting(): Boolean =
        this == PENDING_RECEPTION || this == IN_PROGRESS || this == PENDING_CLOSURE

    fun isTerminal(): Boolean =
        this == CLOSED_CLEAN || this == CLOSED_WITH_INCIDENTS || this == CANCELLED

    companion object {
        fun fromRaw(raw: String?): InvoiceStatus =
            entries.firstOrNull { it.name == raw } ?: PENDING_RECEPTION
    }
}

enum class ItemCountStatus(val labelEs: String) {
    PENDING("Pendiente"),
    IN_REVIEW("En revisión"),
    PARTIAL("Recepción parcial"),
    EXACT("Correcto"),
    DISCREPANCY("Con diferencia");

    fun isCounted(): Boolean = this == EXACT || this == DISCREPANCY
    fun hasAnyProgress(): Boolean = this == PARTIAL || this == EXACT || this == DISCREPANCY

    companion object {
        fun fromRaw(raw: String?): ItemCountStatus =
            entries.firstOrNull { it.name == raw } ?: PENDING
    }
}

enum class ProductAssociationStatus(val labelEs: String) {
    PENDING("Pendiente de relacionar"),
    AUTO_MATCHED("Relacionada automáticamente"),
    MANUAL_MATCHED("Relacionada manualmente"),
    DOUBTFUL_MATCH("Coincidencia dudosa"),
    INCOMPATIBLE("Producto incompatible"),
    NON_INVENTORY("Concepto no inventariable");

    fun isResolvedForReception(): Boolean =
        this == AUTO_MATCHED || this == MANUAL_MATCHED || this == NON_INVENTORY

    companion object {
        fun fromRaw(raw: String?): ProductAssociationStatus {
            val normalized = raw?.trim()?.uppercase().orEmpty()
            return when (normalized) {
                "MANUALLY_ASSOCIATED", "MANUAL_OVERRIDE" -> MANUAL_MATCHED
                "INCOMPATIBLE_BLOCKED", "INCOMPATIBLE_OVERRIDDEN" -> INCOMPATIBLE
                else -> entries.firstOrNull { it.name == normalized } ?: PENDING
            }
        }
    }
}

enum class IncidentType(val labelEs: String) {
    SHORTAGE("Faltante"),
    OVERAGE("Sobrante"),
    UNBILLED_MERCHANDISE("Mercancía no facturada"),
    CORRECTION_REQUEST("Solicitud de corrección"),
    DAMAGED("Mercancía dañada"),
    CATALOG_CONFLICT("Conflicto de catálogo"),
    CATALOG_CORRUPTION("Código dañado en archivo");

    companion object {
        fun fromRaw(raw: String?): IncidentType =
            entries.firstOrNull { it.name == raw } ?: SHORTAGE
    }
}

enum class IncidentStatus(val labelEs: String) {
    OPEN("Abierta"),
    APPROVED("Autorizada"),
    REJECTED("Rechazada"),
    RESOLVED("Atendida");

    companion object {
        fun fromRaw(raw: String?): IncidentStatus =
            entries.firstOrNull { it.name == raw } ?: OPEN
    }
}

enum class ParticipantStatus(val labelEs: String) {
    ACTIVE("Trabajando"),
    FINISHED("Finalizado"),
    REACTIVATED("Reincorporado"),
    RESOLVED_BY_SUPERVISOR("Resuelto por supervisor");

    fun isOpen(): Boolean = this == ACTIVE || this == REACTIVATED

    companion object {
        fun fromRaw(raw: String?): ParticipantStatus =
            entries.firstOrNull { it.name == raw } ?: ACTIVE
    }
}

enum class ImportSourceFormat(val labelEs: String) {
    XLSX("Excel (.xlsx)"),
    XLS("Excel 97-2003 (.xls)"),
    ODS("OpenDocument (.ods)"),
    CSV("CSV (.csv)");
}

enum class CodeKind(val labelEs: String) {
    COMMERCIAL_BARCODE("Código de barras comercial"),
    PROVIDER_CODE("Código de proveedor"),
    AMBIGUOUS("Código válido ambiguo"),
    CORRUPTED_SCIENTIFIC("Código dañado por notación científica"),
    EMPTY("Vacío");
}

enum class CompatibilityStatus(val labelEs: String) {
    COMPATIBLE("Compatible"),
    INCOMPATIBLE("Incompatible"),
    AMBIGUOUS("Pendiente de verificación");
}

enum class NotificationType(val labelEs: String) {
    ACCESS_REQUEST("Solicitud de nuevo usuario"),
    ACCOUNT_APPROVED("Cuenta autorizada"),
    READY_FOR_CLOSURE("Recepción lista para cierre"),
    PENDING_INCIDENT("Incidencia pendiente"),
    PRODUCT_CONFLICT("Conflicto de producto"),
    PENDING_REVIEW("Movimiento pendiente de revisión");

    companion object {
        fun fromRaw(raw: String?): NotificationType =
            entries.firstOrNull { it.name == raw } ?: PENDING_REVIEW
    }
}

@Keep
@IgnoreExtraProperties
data class UserAccount(
    @DocumentId val id: String = "",
    val userId: String = "",
    val username: String = "",
    val displayName: String = "",
    val role: String = UserRole.EMPLOYEE.name,
    val active: Boolean = false,
    val status: String = UserStatus.ACTIVE.name,
    val statusReason: String? = null,
    val mustChangePassword: Boolean = false,
    val approvedByUid: String? = null,
    val approvedByName: String? = null,
    val approvedAt: Timestamp? = null,
    val rejectedByUid: String? = null,
    val rejectedByName: String? = null,
    val suspendedByUid: String? = null,
    val suspendedByName: String? = null,
    val fcmToken: String? = null,
    val organizationId: String = MATHERRAM_ORG_ID,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
) {
    val roleEnum: UserRole get() = UserRole.fromRaw(role)
    val statusEnum: UserStatus get() = UserStatus.fromRaw(status, legacyActive = active)
    val isOperational: Boolean get() = active && statusEnum == UserStatus.ACTIVE
    val uid: String get() = userId.ifBlank { id }
}

@Keep
@IgnoreExtraProperties
data class AccessRequest(
    @DocumentId val id: String = "",
    val userId: String = "",
    val username: String = "",
    val displayName: String = "",
    val status: String = UserStatus.PENDING_AUTHORIZATION.name,
    val decisionReason: String? = null,
    val reviewedByUid: String? = null,
    val reviewedByName: String? = null,
    val assignedRole: String? = null,
    val organizationId: String = MATHERRAM_ORG_ID,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
) {
    val statusEnum: UserStatus get() = UserStatus.fromRaw(status, legacyActive = false)
}

@Keep
@IgnoreExtraProperties
data class MasterProduct(
    @DocumentId val id: String = "",
    val internalProductId: String = "",
    val productName: String = "",
    val originalCode1: String = "",
    val originalCode2: String = "",
    val normalizedCode1: String = "",
    val normalizedCode2: String = "",
    val identifiedProviderCode: String? = null,
    val identifiedBarcode: String? = null,
    val identifiedBarcodeFormat: String? = null,
    val codeClassificationNote: String? = null,
    val additionalEquivalences: List<String> = emptyList(),
    val normalizedAllCodes: List<String> = emptyList(),
    val searchTokens: List<String> = emptyList(),
    val unitOfMeasure: String = "PZA",
    val presentation: String? = null,
    val supplierName: String? = null,
    val active: Boolean = true,
    val hasCorruptedCode: Boolean = false,
    val corruptionNote: String? = null,
    val importBatchId: String? = null,
    val modificationCount: Long = 0L,
    val syncVersion: Long = 0L,
    val organizationId: String = MATHERRAM_ORG_ID,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class ProductCodeEntry(
    @DocumentId val id: String = "",
    val normalizedCode: String = "",
    val rawCode: String = "",
    val internalProductId: String = "",
    val codeKind: String = CodeKind.AMBIGUOUS.name,
    val barcodeFormat: String? = null,
    val active: Boolean = true,
    val organizationId: String = MATHERRAM_ORG_ID,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class ProductModificationLog(
    @DocumentId val id: String = "",
    val internalProductId: String = "",
    val action: String = "",
    val summary: String = "",
    val actorUid: String = "",
    val actorName: String = "",
    val organizationId: String = MATHERRAM_ORG_ID,
    @ServerTimestamp val createdAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class InventoryImportBatch(
    @DocumentId val id: String = "",
    val fileName: String = "",
    val sheetName: String? = null,
    val fileFormat: String = "",
    val totalRowsRead: Long = 0L,
    val validRows: Long = 0L,
    val insertedCount: Long = 0L,
    val updatedCount: Long = 0L,
    val duplicateCount: Long = 0L,
    val conflictCount: Long = 0L,
    val incompleteCount: Long = 0L,
    val needsReviewCount: Long = 0L,
    val importedByUid: String = "",
    val importedByName: String = "",
    val organizationId: String = MATHERRAM_ORG_ID,
    @ServerTimestamp val createdAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class SupplierProductMapping(
    @DocumentId val id: String = "",
    val supplierKey: String = "",
    val supplierRfc: String? = null,
    val supplierName: String = "",
    val providerCode: String = "",
    val normalizedProviderCode: String = "",
    val internalProductId: String = "",
    val masterProductName: String = "",
    val confirmedByUid: String = "",
    val confirmedByName: String = "",
    val active: Boolean = true,
    val organizationId: String = MATHERRAM_ORG_ID,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class SupplierParsingRule(
    @DocumentId val id: String = "",
    val supplierRfc: String = "",
    val supplierName: String = "",
    val templateId: String = "v1",
    val formatVersion: Long = 1L,
    val codePlacement: String = "COLUMN", // COLUMN | DESCRIPTION_PREFIX | AFTER_SEPARATOR | REGEX | XML_NO_IDENTIFICACION
    val separator: String? = null,
    val codeRegex: String? = null,
    val codeColumnIndex: Long? = null,
    val quantityColumnIndex: Long? = null,
    val unitColumnIndex: Long? = null,
    val descriptionColumnIndex: Long? = null,
    val headerMarkers: List<String> = emptyList(),
    val dateFormatHint: String? = null,
    val folioMarker: String? = null,
    val ignoredLineKeywords: List<String> = emptyList(),
    val layoutSignature: String? = null,
    val active: Boolean = true,
    val prefersXmlNoIdentificacion: Boolean = true,
    val updatedByUid: String = "",
    val updatedByName: String = "",
    val organizationId: String = MATHERRAM_ORG_ID,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class BarcodeMapping(
    @DocumentId val id: String = "",
    val barcode: String = "",
    val barcodeFormat: String? = null,
    val internalCode: String = "",
    val internalProductId: String? = null,
    val productDescription: String = "",
    val supplierName: String? = null,
    val supplierRfc: String? = null,
    val unitOfMeasure: String? = null,
    val presentation: String? = null,
    val verifiedByUid: String = "",
    val verifiedByName: String = "",
    val organizationId: String = MATHERRAM_ORG_ID,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class WarehouseStorageAllocation(
    val warehouseId: String = "",
    val warehouseName: String = "",
    val quantity: Long = 0L,
    val boxOrLotId: String? = null,
    val evidencePhotoId: String? = null,
    val evidenceStoragePath: String? = null,
    val evidenceThumbnailUri: String? = null,
)

@Keep
@IgnoreExtraProperties
data class ReceptionMovement(
    @DocumentId val id: String = "",
    val operationId: String = "",
    val invoiceId: String = "",
    val invoiceFolio: String = "",
    val itemId: String = "",
    val internalProductId: String? = null,
    val providerCode: String = "",
    val catalogCode1: String? = null,
    val catalogCode2: String? = null,
    val invoiceDescription: String = "",
    val masterProductName: String? = null,
    val expectedInvoiceQuantity: Long = 0L,
    val receivedQuantity: Long = 0L,
    val shelfQuantity: Long = 0L,
    val warehouseQuantity: Long = 0L,
    val allocations: List<WarehouseStorageAllocation> = emptyList(),
    val warehouseIds: List<String> = emptyList(),
    val evidencePhotoIds: List<String> = emptyList(),
    val boxOrLotId: String? = null,
    val employeeUid: String = "",
    val employeeName: String = "",
    val receivedAtDeviceMs: Long = 0L,
    val accommodatedAtDeviceMs: Long = 0L,
    val recordType: String = "PARTIAL_RECEPTION", // PARTIAL_RECEPTION | AUTHORIZED_CORRECTION | NO_ARRIVAL_CONFIRMATION
    val observations: String? = null,
    val authorizedByUid: String? = null,
    val authorizedByName: String? = null,
    val status: String = "CONFIRMED", // CONFIRMED | PENDING_UPLOAD | SUPERSEDED
    val organizationId: String = MATHERRAM_ORG_ID,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class ReceptionParticipant(
    @DocumentId val id: String = "",
    val invoiceId: String = "",
    val userId: String = "",
    val displayName: String = "",
    val role: String = UserRole.EMPLOYEE.name,
    val status: String = ParticipantStatus.ACTIVE.name,
    val movementCount: Long = 0L,
    val distinctItemsCount: Long = 0L,
    val totalReceivedPieces: Long = 0L,
    val totalShelfPieces: Long = 0L,
    val totalWarehousePieces: Long = 0L,
    val resolvedByUid: String? = null,
    val resolvedByName: String? = null,
    val resolutionNote: String? = null,
    val organizationId: String = MATHERRAM_ORG_ID,
    @ServerTimestamp val startedAt: Timestamp? = null,
    @ServerTimestamp val finishedAt: Timestamp? = null,
    @ServerTimestamp val reactivatedAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
) {
    val statusEnum: ParticipantStatus get() = ParticipantStatus.fromRaw(status)
}

@Keep
@IgnoreExtraProperties
data class PhysicalLotReservation(
    @DocumentId val id: String = "",
    val invoiceId: String = "",
    val itemId: String = "",
    val lotKey: String = "",
    val rawLotLabel: String = "",
    val status: String = "IN_PROCESS", // IN_PROCESS | CONFIRMED | RELEASED
    val reservedByUid: String = "",
    val reservedByName: String = "",
    val operationId: String? = null,
    val quantity: Long = 0L,
    val organizationId: String = MATHERRAM_ORG_ID,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class EvidencePhotoRecord(
    @DocumentId val id: String = "",
    val photoId: String = "",
    val invoiceId: String = "",
    val itemId: String = "",
    val movementId: String = "",
    val productCode: String = "",
    val internalProductId: String? = null,
    val warehouseId: String = "",
    val boxOrLotId: String? = null,
    val storedQuantity: Long = 0L,
    val employeeUid: String = "",
    val employeeName: String = "",
    val storagePath: String = "",
    val thumbnailStoragePath: String? = null,
    val localPreviewPath: String? = null,
    val compressedBytes: Long = 0L,
    val widthPx: Long = 0L,
    val heightPx: Long = 0L,
    val legibilityExceptionUsed: Boolean = false,
    val reusedFromPhotoId: String? = null,
    val driveFileId: String? = null,
    val sha256Hash: String? = null,
    val status: String = "CONFIRMED", // PENDING_UPLOAD | CONFIRMED
    val organizationId: String = MATHERRAM_ORG_ID,
    @ServerTimestamp val createdAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class NotificationItem(
    @DocumentId val id: String = "",
    val targetRole: String = UserRole.ADMIN.name, // ADMIN | SUPERVISOR | ALL | USER
    val targetUid: String? = null,
    val type: String = NotificationType.PENDING_REVIEW.name,
    val title: String = "",
    val body: String = "",
    val referenceCollection: String = "",
    val referenceId: String = "",
    val readByUids: List<String> = emptyList(),
    val createdByUid: String = "",
    val organizationId: String = MATHERRAM_ORG_ID,
    @ServerTimestamp val createdAt: Timestamp? = null,
) {
    val typeEnum: NotificationType get() = NotificationType.fromRaw(type)
}

@Keep
@IgnoreExtraProperties
data class Invoice(
    @DocumentId val id: String = "",
    val organizationId: String = MATHERRAM_ORG_ID,
    val folio: String = "",
    val serie: String? = null,
    val supplierName: String = "",
    val supplierRfc: String? = null,
    val invoiceDate: String = "",
    val fiscalUuid: String? = null,
    val sourceType: String = InvoiceSourceType.PDF.name,
    val fileSha256: String = "",
    val xmlSha256: String? = null,
    val pdfFileName: String? = null,
    val xmlFileName: String? = null,
    val localPdfPath: String? = null,
    val storagePdfPath: String? = null,
    val storageXmlPath: String? = null,
    val drivePdfFileId: String? = null,
    val driveXmlFileId: String? = null,
    val importAuditSummary: String? = null,
    val pageCount: Long = 1L,
    val status: String = InvoiceStatus.PENDING_RECEPTION.name,
    val totalCodes: Long = 0L,
    val totalExpectedPieces: Long = 0L,
    val reviewedCodes: Long = 0L,
    val partialCodes: Long = 0L,
    val correctCodes: Long = 0L,
    val shortageCodes: Long = 0L,
    val overageCodes: Long = 0L,
    val discrepancyCodes: Long = 0L,
    val pendingCodes: Long = 0L,
    val totalReceivedPieces: Long = 0L,
    val totalShortagePieces: Long = 0L,
    val totalOveragePieces: Long = 0L,
    val totalShelfPieces: Long = 0L,
    val totalWarehousePieces: Long = 0L,
    val movementCount: Long = 0L,
    val participantUids: List<String> = emptyList(),
    val participantNames: List<String> = emptyList(),
    val startedAt: Timestamp? = null,
    val closedAt: Timestamp? = null,
    val closedByUid: String? = null,
    val closedByName: String? = null,
    val closureNotes: String? = null,
    val reopenCount: Long = 0L,
    val createdByUid: String = "",
    val createdByName: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
) {
    val statusEnum: InvoiceStatus get() = InvoiceStatus.fromRaw(status)
    val sourceTypeEnum: InvoiceSourceType get() = InvoiceSourceType.fromRaw(sourceType)

    /** Avance de revisión = códigos revisados / códigos facturados * 100 */
    val reviewProgressPercent: Double
        get() = if (totalCodes <= 0L) 0.0 else (reviewedCodes.toDouble() / totalCodes.toDouble()) * 100.0

    /** Exactitud de recepción = códigos sin diferencias / códigos revisados * 100; null si 0 revisados */
    val accuracyPercent: Double?
        get() = if (reviewedCodes <= 0L) null else (correctCodes.toDouble() / reviewedCodes.toDouble()) * 100.0

    val isUnstarted: Boolean
        get() = (statusEnum == InvoiceStatus.PENDING_VALIDATION || statusEnum == InvoiceStatus.PENDING_RECEPTION) &&
            movementCount == 0L &&
            reviewedCodes == 0L &&
            totalReceivedPieces == 0L &&
            startedAt == null

    fun canBeDeletedBy(role: UserRole): Boolean = when {
        role.canDeleteStartedOrClosedReceptions() -> true
        role.canDeleteUnstartedInvoices() -> isUnstarted
        else -> false
    }
}

@Keep
@IgnoreExtraProperties
data class InvoiceItem(
    @DocumentId val id: String = "",
    val invoiceId: String = "",
    val organizationId: String = MATHERRAM_ORG_ID,
    val lineNumber: Long = 1L,
    val sourcePage: Long = 1L,
    val productCode: String = "",
    val alternativeCodes: List<String> = emptyList(),
    val scannedBarcode: String? = null,
    val satClaveProdServ: String? = null,
    val satClaveUnidad: String? = null,
    val description: String = "",
    val unitOfMeasure: String? = null,
    val originalInvoiceQuantity: Long? = null,
    val originalInvoiceUnit: String? = null,
    val conversionFactor: Long = 1L,
    val conversionValidatedByUid: String? = null,
    val conversionValidatedByName: String? = null,
    val expectedQuantity: Long = 0L,
    val doubtfulData: Boolean = false,
    val doubtfulReason: String? = null,
    val consolidatedCount: Long = 1L,
    val internalProductId: String? = null,
    val matchedProductName: String? = null,
    val catalogCode1: String? = null,
    val catalogCode2: String? = null,
    val associationStatus: String = ProductAssociationStatus.PENDING.name,
    val associationJustification: String? = null,
    val associationOverrideByUid: String? = null,
    val associationOverrideByName: String? = null,
    val associationOverrideReason: String? = null,
    val excludedNonInventory: Boolean = false,
    val exclusionReason: String? = null,
    val status: String = ItemCountStatus.PENDING.name,
    val receivedQuantity: Long? = null,
    val shelfQuantity: Long? = null,
    val warehouseQuantity: Long? = null,
    val difference: Long? = null,
    val movementCount: Long = 0L,
    val zeroConfirmed: Boolean = false,
    val countedByUid: String? = null,
    val countedByName: String? = null,
    val countedAt: Timestamp? = null,
    val observations: String? = null,
    val evidencePhotoUri: String? = null,
    val warehouseSummary: String? = null,
    val lockedByUid: String? = null,
    val lockedByName: String? = null,
    val lockSessionId: String? = null,
    val lockExpiresAtEpochMs: Long? = null,
    val lastOperationId: String? = null,
    val version: Long = 1L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
) {
    val statusEnum: ItemCountStatus get() = ItemCountStatus.fromRaw(status)
    val associationStatusEnum: ProductAssociationStatus
        get() = ProductAssociationStatus.fromRaw(associationStatus)

    fun hasActiveLock(nowEpochMs: Long = System.currentTimeMillis()): Boolean {
        val uid = lockedByUid
        val expires = lockExpiresAtEpochMs
        return !uid.isNullOrBlank() && expires != null && expires > nowEpochMs
    }

    fun isLockedByAnother(currentUid: String, nowEpochMs: Long = System.currentTimeMillis()): Boolean =
        hasActiveLock(nowEpochMs) && lockedByUid != currentUid
}

@Keep
@IgnoreExtraProperties
data class CountLock(
    @DocumentId val id: String = "",
    val invoiceId: String = "",
    val itemId: String = "",
    val organizationId: String = MATHERRAM_ORG_ID,
    val lockedByUid: String = "",
    val lockedByName: String = "",
    val sessionId: String = "",
    val active: Boolean = false,
    val expiresAtEpochMs: Long = 0L,
    @ServerTimestamp val acquiredAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
) {
    fun isEffectivelyActive(nowEpochMs: Long = System.currentTimeMillis()): Boolean =
        active && expiresAtEpochMs > nowEpochMs
}

@Keep
@IgnoreExtraProperties
data class CountRecord(
    @DocumentId val id: String = "",
    val operationId: String = "",
    val invoiceId: String = "",
    val invoiceFolio: String = "",
    val itemId: String = "",
    val productCode: String = "",
    val productDescription: String = "",
    val employeeUid: String = "",
    val employeeName: String = "",
    val expectedQuantity: Long = 0L,
    val receivedQuantity: Long = 0L,
    val shelfQuantity: Long = 0L,
    val warehouseQuantity: Long = 0L,
    val difference: Long = 0L,
    val recordType: String = "INITIAL_COUNT",
    val observations: String? = null,
    val evidencePhotoUri: String? = null,
    val authorizedByUid: String? = null,
    val authorizedByName: String? = null,
    val organizationId: String = MATHERRAM_ORG_ID,
    @ServerTimestamp val createdAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class Incident(
    @DocumentId val id: String = "",
    val invoiceId: String = "",
    val invoiceFolio: String = "",
    val itemId: String? = null,
    val movementId: String? = null,
    val productCode: String = "",
    val productDescription: String? = null,
    val incidentType: String = IncidentType.SHORTAGE.name,
    val category: String = "SUPPLIER_VARIANCE", // SUPPLIER_VARIANCE | CAPTURE_ERROR | CATALOG_REVIEW
    val status: String = IncidentStatus.OPEN.name,
    val expectedQuantity: Long? = null,
    val reportedQuantity: Long? = null,
    val proposedReceivedQuantity: Long? = null,
    val proposedShelfQuantity: Long? = null,
    val proposedWarehouseQuantity: Long? = null,
    val reason: String = "",
    val evidencePhotoUri: String? = null,
    val reportedByUid: String = "",
    val reportedByName: String = "",
    val resolvedByUid: String? = null,
    val resolvedByName: String? = null,
    val resolutionNote: String? = null,
    val organizationId: String = MATHERRAM_ORG_ID,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
) {
    val typeEnum: IncidentType get() = IncidentType.fromRaw(incidentType)
    val statusEnum: IncidentStatus get() = IncidentStatus.fromRaw(status)
}

@Keep
@IgnoreExtraProperties
data class AuditLog(
    @DocumentId val id: String = "",
    val action: String = "",
    val actorUid: String = "",
    val actorName: String = "",
    val actorRole: String = UserRole.EMPLOYEE.name,
    val targetCollection: String = "",
    val targetId: String = "",
    val summary: String = "",
    val organizationId: String = MATHERRAM_ORG_ID,
    @ServerTimestamp val createdAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class OperationalSettings(
    @DocumentId val id: String = "warehouse_default",
    val lockDurationSeconds: Long = DEFAULT_LOCK_DURATION_SECONDS,
    val requirePhotoOnIncident: Boolean = false,
    val allowAdminDuplicateOverride: Boolean = true,
    val organizationId: String = MATHERRAM_ORG_ID,
    val updatedByUid: String = "",
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

/**
 * Resultado de validación inteligente de compatibilidad entre partida de factura y producto maestro.
 */
data class CompatibilityEvaluation(
    val status: CompatibilityStatus,
    val matchingSpecs: List<String> = emptyList(),
    val differingSpecs: List<String> = emptyList(),
    val missingSpecs: List<String> = emptyList(),
    val justification: String = "",
    val recommendReview: Boolean = false,
    val lexicalSimilarity: Double = 0.0,
)

/**
 * Modelo de partida extraída de PDF/XML/Escáner o captura manual antes de confirmación humana.
 */
data class ExtractedInvoiceDraft(
    val folio: String,
    val serie: String? = null,
    val supplierName: String,
    val supplierRfc: String? = null,
    val invoiceDate: String,
    val fiscalUuid: String?,
    val sourceType: InvoiceSourceType = InvoiceSourceType.PDF,
    val fileSha256: String,
    val pdfFileName: String,
    val xmlFileName: String? = null,
    val localPdfPath: String,
    val localXmlPath: String? = null,
    val pageCount: Int,
    val items: List<ExtractedLineItemDraft>,
    val deletedLinesAudit: List<String> = emptyList(),
    val extractionNote: String? = null,
    val appliedTemplateId: String? = null,
    val localOriginalPdfPath: String? = null,
    val originalFileSha256: String? = null,
)

data class ExtractedLineItemDraft(
    val tempId: String,
    val lineNumber: Int,
    val sourcePage: Int,
    val productCode: String,
    val alternativeCodes: List<String> = emptyList(),
    val scannedBarcode: String? = null,
    val satClaveProdServ: String? = null,
    val satClaveUnidad: String? = null,
    val description: String,
    val expectedQuantity: Int,
    val originalQuantity: Int = expectedQuantity,
    val decimalQuantity: Double? = null,
    val originalQuantityText: String? = null,
    val unitPrice: Double? = null,
    val lineSubtotal: Double? = null,
    val lineDiscount: Double? = null,
    val lineTax: Double? = null,
    val unitOfMeasure: String,
    val originalUnitOfMeasure: String = unitOfMeasure,
    val conversionFactor: Int = 1,
    val doubtfulData: Boolean,
    val doubtfulReason: String?,
    val consolidatedCount: Int = 1,
    val internalProductId: String? = null,
    val matchedProductName: String? = null,
    val matchedCode1: String? = null,
    val matchedCode2: String? = null,
    val associationStatus: ProductAssociationStatus = ProductAssociationStatus.PENDING,
    val compatibility: CompatibilityEvaluation? = null,
    val excludedNonInventory: Boolean = false,
    val exclusionReason: String? = null,
    val overrideReason: String? = null,
    val overrideByUid: String? = null,
    val overrideByName: String? = null,
)

data class LocalStorageAllocationDraft(
    val id: String,
    val warehouseId: String,
    val quantity: Int,
    val boxOrLotId: String = "",
    val localRawPhotoPath: String? = null,
    val compressedPhotoPath: String? = null,
    val compressedBytes: Long = 0L,
    val legibilityExceptionUsed: Boolean = false,
    val reusedFromPhotoId: String? = null,
    val reusedFromLabel: String? = null,
    val uploadedPhotoId: String? = null,
    val uploadedStoragePath: String? = null,
)

data class LocalCountDraft(
    val invoiceId: String,
    val itemId: String,
    val operationId: String = "",
    val productCode: String,
    val receivedQuantity: Int,
    val shelfQuantity: Int,
    val boxOrLotId: String = "",
    val observations: String,
    val evidencePhotoUri: String? = null,
    val allocations: List<LocalStorageAllocationDraft> = emptyList(),
    val pendingUpload: Boolean = false,
    val markComplete: Boolean = false,
    val savedAtEpochMs: Long,
    val ownerUid: String = "",
    val organizationId: String = MATHERRAM_ORG_ID,
)

@Keep
@IgnoreExtraProperties
data class CatalogManifestChunkEntryDoc(
    val chunkId: String = "",
    val bucketKey: String = "",
    val version: Long = 1L,
    val contentHash: String = "",
    val itemCount: Int = 0,
    val byteSize: Int = 0,
)

@Keep
@IgnoreExtraProperties
data class CatalogManifestDoc(
    @DocumentId val id: String = CATALOG_MANIFEST_DOC_ID,
    val organizationId: String = MATHERRAM_ORG_ID,
    val schemaVersion: Int = 1,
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
    val chunks: List<CatalogManifestChunkEntryDoc> = emptyList(),
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class CatalogChunkDoc(
    @DocumentId val id: String = "",
    val organizationId: String = MATHERRAM_ORG_ID,
    val chunkId: String = "",
    val bucketKey: String = "",
    val version: Long = 1L,
    val schemaVersion: Int = 1,
    val contentHash: String = "",
    val itemCount: Int = 0,
    val byteSize: Int = 0,
    val payloadJson: String = "[]",
    @ServerTimestamp val createdAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class CatalogMigrationStateDoc(
    @DocumentId val id: String = CATALOG_MIGRATION_DOC_ID,
    val organizationId: String = MATHERRAM_ORG_ID,
    val status: String = "IDLE", // IDLE | IN_PROGRESS | COMPLETED | PAUSED_QUOTA
    val lastProcessedProductId: String? = null,
    val processedProducts: Int = 0,
    val totalEstimatedProducts: Int = 0,
    val targetVersion: Long = 1L,
    val chunksWritten: Int = 0,
    val updatedByUid: String = "",
    val updatedByName: String = "",
    val lastError: String? = null,
    val updatedAtMs: Long = 0L,
)

enum class CatalogSyncPhase {
    IDLE,
    UPDATING,
    UP_TO_DATE,
    OFFLINE_LOCAL,
    ERROR,
}

data class CatalogSyncStatus(
    val phase: CatalogSyncPhase = CatalogSyncPhase.IDLE,
    val localProductCount: Int = 0,
    val manifestVersion: Long = 0L,
    val lastSyncEpochMs: Long = 0L,
    val totalChunksCount: Int = 0,
    val downloadedChunksThisSync: Int = 0,
    val chunksTotalInSync: Int = 0,
    val userMessage: String = "",
    val isPendingMigration: Boolean = false,
) {
    val employeeBannerLabel: String
        get() = when (phase) {
            CatalogSyncPhase.UPDATING -> "Actualizando catálogo..."
            CatalogSyncPhase.UP_TO_DATE -> "Catálogo actualizado"
            CatalogSyncPhase.OFFLINE_LOCAL -> "Catálogo disponible sin conexión"
            CatalogSyncPhase.ERROR -> "No se pudo actualizar el catálogo"
            CatalogSyncPhase.IDLE -> if (localProductCount > 0) "Catálogo actualizado" else ""
        }
}

data class BackendCapabilities(
    val schemaVersion: String = "unknown",
    val organizationId: String = MATHERRAM_ORG_ID,
    val supportsDefinitiveShortage: Boolean = false,
    val supportsBackendCapabilities: Boolean = false,
    val supportsDualShaDuplicateCheck: Boolean = false,
    val supportsDeviceSyncHeartbeats: Boolean = false,
    val supportsFullIdempotency: Boolean = false,
    val supportsCanonicalAssociations: Boolean = false,
    val supportsCatalogDeltaKeyset: Boolean = false,
    val supportsChunkManifestImport: Boolean = false,
    val supportsCompactBatchResponse: Boolean = false,
    val supportsServerCompatibilityCheck: Boolean = false,
    val supportsAdminUnrecoverableDevice: Boolean = false,
    val supportsStrictEvidenceCategory: Boolean = false,
    val supportsInvoicePagination: Boolean = false,
    val supportsOperationStatusCheck: Boolean = false,
    val supportsPerInvoiceDeviceOverride: Boolean = false,
    val supportsScopedBackups: Boolean = false,
    val checkedAtEpochMs: Long = System.currentTimeMillis(),
) {
    val isAudit20261225Ready: Boolean
        get() = supportsDefinitiveShortage &&
            supportsBackendCapabilities &&
            supportsDualShaDuplicateCheck &&
            supportsDeviceSyncHeartbeats &&
            supportsFullIdempotency &&
            supportsCanonicalAssociations
}

data class ShortageFinalizationResult(
    val movementId: String,
    val operationId: String,
    val invoiceId: String,
    val itemId: String,
    val receivedQuantity: Long,
    val expectedQuantity: Long,
    val difference: Long,
    val idempotentReplay: Boolean = false,
)

@Keep
data class BlockingDeviceHeartbeat(
    val sessionId: String,
    val userId: String,
    val displayName: String,
    val pendingOpsCount: Int = 0,
    val conflictOpsCount: Int = 0,
    val lastHeartbeatAt: String = "",
    val lastError: String? = null,
)

data class BulkImportResumeCheckpoint(
    val importSessionId: String,
    val fileName: String,
    val sheetName: String? = null,
    val fileFormat: String = "XLSX",
    val fileSha256: String,
    val totalRows: Long,
    val validRows: Long,
    val totalChunks: Int,
    val committedChunks: Int,
    val committedChunkIndices: List<Int> = emptyList(),
    val insertedCount: Long = 0L,
    val updatedCount: Long = 0L,
    val duplicateCount: Long = 0L,
    val conflictCount: Long = 0L,
    val incompleteCount: Long = 0L,
    val needsReviewCount: Long = 0L,
    val updatedAtMs: Long = System.currentTimeMillis(),
)


