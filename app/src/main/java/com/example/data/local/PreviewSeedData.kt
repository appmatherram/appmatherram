package com.example.data.local

import com.example.domain.model.AuditLog
import com.example.domain.model.BarcodeMapping
import com.example.domain.model.CountLock
import com.example.domain.model.CountRecord
import com.example.domain.model.Incident
import com.example.domain.model.IncidentStatus
import com.example.domain.model.IncidentType
import com.example.domain.model.Invoice
import com.example.domain.model.InvoiceItem
import com.example.domain.model.InvoiceStatus
import com.example.domain.model.ItemCountStatus
import com.example.domain.model.MATHERRAM_ORG_ID
import com.example.domain.model.UserAccount
import com.example.domain.model.UserRole
import com.google.firebase.Timestamp
import java.util.Date

/**
 * Datos de referencia para Compose Previews y pruebas unitarias.
 */
object PreviewSeedData {

    fun previewUser(role: UserRole = UserRole.ADMIN): UserAccount {
        val now = Timestamp(Date())
        return UserAccount(
            id = "preview_user",
            userId = "preview_user",
            username = "admin.almacen",
            displayName = "Carlos Mendoza",
            role = role.name,
            active = true,
            mustChangePassword = false,
            organizationId = MATHERRAM_ORG_ID,
            createdAt = now,
            updatedAt = now,
        )
    }

    fun initialTeamUsers(): List<UserAccount> {
        val ts = Timestamp(Date(System.currentTimeMillis() - 86_400_000L))
        return listOf(
            UserAccount(
                id = "u_admin",
                userId = "u_admin",
                username = "admin.almacen",
                displayName = "Carlos Mendoza",
                role = UserRole.ADMIN.name,
                active = true,
                createdAt = ts,
                updatedAt = ts,
            ),
            UserAccount(
                id = "u_sup",
                userId = "u_sup",
                username = "maria.sup",
                displayName = "María Torres",
                role = UserRole.SUPERVISOR.name,
                active = true,
                createdAt = ts,
                updatedAt = ts,
            ),
            UserAccount(
                id = "u_emp1",
                userId = "u_emp1",
                username = "juan.almacen",
                displayName = "Juan Pérez",
                role = UserRole.EMPLOYEE.name,
                active = true,
                createdAt = ts,
                updatedAt = ts,
            ),
        )
    }

    fun initialInvoices(): List<Invoice> {
        val now = System.currentTimeMillis()
        val t1 = Timestamp(Date(now - 3_600_000L))
        val t2 = Timestamp(Date(now - 7_200_000L))
        val t3 = Timestamp(Date(now - 14_400_000L))
        return listOf(
            Invoice(
                id = "inv_prev_001",
                folio = "FAC-TRUP-4821",
                supplierName = "Truper Herramientas S.A. de C.V.",
                invoiceDate = "09/12/2026",
                fiscalUuid = "8A2F4B10-93C1-4E2A-9B01-7410F88E2109",
                fileSha256 = "prev_sha_001_a1b2c3d4e5f60718293a",
                pdfFileName = "FAC_TRUP_4821.pdf",
                pageCount = 2L,
                status = InvoiceStatus.IN_PROGRESS.name,
                totalCodes = 5L,
                totalExpectedPieces = 78L,
                reviewedCodes = 2L,
                correctCodes = 1L,
                shortageCodes = 1L,
                overageCodes = 0L,
                discrepancyCodes = 1L,
                pendingCodes = 3L,
                totalReceivedPieces = 26L,
                totalShortagePieces = 2L,
                totalOveragePieces = 0L,
                totalShelfPieces = 10L,
                totalWarehousePieces = 16L,
                participantUids = listOf("u_emp1"),
                participantNames = listOf("Juan Pérez"),
                startedAt = t1,
                createdByUid = "u_sup",
                createdByName = "María Torres",
                createdAt = t1,
                updatedAt = t1,
            ),
            Invoice(
                id = "inv_prev_002",
                folio = "FAC-URR-9104",
                supplierName = "Urrea Herramientas Profesionales",
                invoiceDate = "09/12/2026",
                fileSha256 = "prev_sha_002_b1c2d3e4f5a60718293b",
                pdfFileName = "FAC_URR_9104.pdf",
                pageCount = 1L,
                status = InvoiceStatus.PENDING_CLOSURE.name,
                totalCodes = 3L,
                totalExpectedPieces = 30L,
                reviewedCodes = 3L,
                correctCodes = 2L,
                shortageCodes = 0L,
                overageCodes = 1L,
                discrepancyCodes = 1L,
                pendingCodes = 0L,
                totalReceivedPieces = 32L,
                totalShortagePieces = 0L,
                totalOveragePieces = 2L,
                totalShelfPieces = 12L,
                totalWarehousePieces = 20L,
                participantUids = listOf("u_emp1", "u_sup"),
                participantNames = listOf("Juan Pérez", "María Torres"),
                startedAt = t2,
                createdByUid = "u_sup",
                createdByName = "María Torres",
                createdAt = t2,
                updatedAt = t1,
            ),
            Invoice(
                id = "inv_prev_003",
                folio = "FAC-AUST-2039",
                supplierName = "Austromex Abrasivos S.A.",
                invoiceDate = "08/12/2026",
                fileSha256 = "prev_sha_003_c1d2e3f4a5b60718293c",
                pdfFileName = "FAC_AUST_2039.pdf",
                pageCount = 1L,
                status = InvoiceStatus.PENDING_RECEPTION.name,
                totalCodes = 3L,
                totalExpectedPieces = 120L,
                reviewedCodes = 0L,
                correctCodes = 0L,
                shortageCodes = 0L,
                overageCodes = 0L,
                discrepancyCodes = 0L,
                pendingCodes = 3L,
                createdByUid = "u_sup",
                createdByName = "María Torres",
                createdAt = t3,
                updatedAt = t3,
            ),
        )
    }

    fun initialInvoiceItems(): Map<String, List<InvoiceItem>> {
        val ts = Timestamp(Date(System.currentTimeMillis() - 1_800_000L))
        return mapOf(
            "inv_prev_001" to listOf(
                InvoiceItem(
                    id = "itm_101",
                    invoiceId = "inv_prev_001",
                    lineNumber = 1L,
                    sourcePage = 1L,
                    productCode = "16765",
                    description = "Martillo uña recta 16 oz mango fibra de vidrio Truper",
                    unitOfMeasure = "PZA",
                    expectedQuantity = 12L,
                    status = ItemCountStatus.EXACT.name,
                    receivedQuantity = 12L,
                    shelfQuantity = 4L,
                    warehouseQuantity = 8L,
                    difference = 0L,
                    countedByUid = "u_emp1",
                    countedByName = "Juan Pérez",
                    countedAt = ts,
                    version = 2L,
                ),
                InvoiceItem(
                    id = "itm_102",
                    invoiceId = "inv_prev_001",
                    lineNumber = 2L,
                    sourcePage = 1L,
                    productCode = "17362",
                    description = "Pinza de presión 10\" mordaza curva Pretul",
                    unitOfMeasure = "PZA",
                    expectedQuantity = 16L,
                    status = ItemCountStatus.DISCREPANCY.name,
                    receivedQuantity = 14L,
                    shelfQuantity = 6L,
                    warehouseQuantity = 8L,
                    difference = -2L,
                    countedByUid = "u_emp1",
                    countedByName = "Juan Pérez",
                    countedAt = ts,
                    observations = "Caja exterior llegó abierta, faltan 2 piezas.",
                    version = 2L,
                ),
                InvoiceItem(
                    id = "itm_103",
                    invoiceId = "inv_prev_001",
                    lineNumber = 3L,
                    sourcePage = 1L,
                    productCode = "12640",
                    description = "Flexómetro grip 5 m cinta ancha 19 mm",
                    unitOfMeasure = "PZA",
                    expectedQuantity = 20L,
                    status = ItemCountStatus.PENDING.name,
                    version = 1L,
                ),
                InvoiceItem(
                    id = "itm_104",
                    invoiceId = "inv_prev_001",
                    lineNumber = 4L,
                    sourcePage = 2L,
                    productCode = "14114",
                    description = "Juego de llaves combinadas 11 pzas milimétricas",
                    unitOfMeasure = "JGO",
                    expectedQuantity = 10L,
                    status = ItemCountStatus.PENDING.name,
                    version = 1L,
                ),
                InvoiceItem(
                    id = "itm_105",
                    invoiceId = "inv_prev_001",
                    lineNumber = 5L,
                    sourcePage = 2L,
                    productCode = "11635",
                    description = "Disco de corte metal 4-1/2\" x 1.0 mm paquete",
                    unitOfMeasure = "PZA",
                    expectedQuantity = 20L,
                    doubtfulData = true,
                    doubtfulReason = "Cantidad verificada manualmente contra PDF",
                    status = ItemCountStatus.PENDING.name,
                    version = 1L,
                ),
            ),
            "inv_prev_002" to listOf(
                InvoiceItem(
                    id = "itm_201",
                    invoiceId = "inv_prev_002",
                    lineNumber = 1L,
                    sourcePage = 1L,
                    productCode = "UR-710",
                    description = "Llave Stilson 14\" uso pesado hierro maleable",
                    unitOfMeasure = "PZA",
                    expectedQuantity = 10L,
                    status = ItemCountStatus.EXACT.name,
                    receivedQuantity = 10L,
                    shelfQuantity = 4L,
                    warehouseQuantity = 6L,
                    difference = 0L,
                    countedByUid = "u_emp1",
                    countedByName = "Juan Pérez",
                    countedAt = ts,
                    version = 2L,
                ),
                InvoiceItem(
                    id = "itm_202",
                    invoiceId = "inv_prev_002",
                    lineNumber = 2L,
                    sourcePage = 1L,
                    productCode = "UR-820",
                    description = "Dado impacto cuadro 1/2\" 19 mm 6 puntas",
                    unitOfMeasure = "PZA",
                    expectedQuantity = 12L,
                    status = ItemCountStatus.DISCREPANCY.name,
                    receivedQuantity = 14L,
                    shelfQuantity = 5L,
                    warehouseQuantity = 9L,
                    difference = 2L,
                    countedByUid = "u_sup",
                    countedByName = "María Torres",
                    countedAt = ts,
                    observations = "Llegaron 2 piezas adicionales en bolsa sellada.",
                    version = 2L,
                ),
                InvoiceItem(
                    id = "itm_203",
                    invoiceId = "inv_prev_002",
                    lineNumber = 3L,
                    sourcePage = 1L,
                    productCode = "UR-905",
                    description = "Desarmador plano 1/4\" x 6\" barra cuadrada",
                    unitOfMeasure = "PZA",
                    expectedQuantity = 8L,
                    status = ItemCountStatus.EXACT.name,
                    receivedQuantity = 8L,
                    shelfQuantity = 3L,
                    warehouseQuantity = 5L,
                    difference = 0L,
                    countedByUid = "u_emp1",
                    countedByName = "Juan Pérez",
                    countedAt = ts,
                    version = 2L,
                ),
            ),
            "inv_prev_003" to listOf(
                InvoiceItem(
                    id = "itm_301",
                    invoiceId = "inv_prev_003",
                    lineNumber = 1L,
                    sourcePage = 1L,
                    productCode = "AUS-224",
                    description = "Disco laminado zirconia 4-1/2\" grano 60",
                    unitOfMeasure = "PZA",
                    expectedQuantity = 50L,
                    status = ItemCountStatus.PENDING.name,
                ),
                InvoiceItem(
                    id = "itm_302",
                    invoiceId = "inv_prev_003",
                    lineNumber = 2L,
                    sourcePage = 1L,
                    productCode = "AUS-118",
                    description = "Lija de agua grano 220 hoja estándar",
                    unitOfMeasure = "PZA",
                    expectedQuantity = 50L,
                    status = ItemCountStatus.PENDING.name,
                ),
                InvoiceItem(
                    id = "itm_303",
                    invoiceId = "inv_prev_003",
                    lineNumber = 3L,
                    sourcePage = 1L,
                    productCode = "AUS-509",
                    description = "Carda copa alambre trenzado 3\" para esmeril",
                    unitOfMeasure = "PZA",
                    expectedQuantity = 20L,
                    status = ItemCountStatus.PENDING.name,
                ),
            ),
        )
    }

    fun initialIncidents(): List<Incident> {
        val ts = Timestamp(Date(System.currentTimeMillis() - 1_500_000L))
        return listOf(
            Incident(
                id = "inc_prev_1",
                invoiceId = "inv_prev_001",
                invoiceFolio = "FAC-TRUP-4821",
                itemId = "itm_102",
                productCode = "17362",
                productDescription = "Pinza de presión 10\" mordaza curva Pretul",
                incidentType = IncidentType.SHORTAGE.name,
                status = IncidentStatus.OPEN.name,
                expectedQuantity = 16L,
                reportedQuantity = 14L,
                reason = "Caja exterior llegó abierta, faltan 2 piezas.",
                reportedByUid = "u_emp1",
                reportedByName = "Juan Pérez",
                createdAt = ts,
                updatedAt = ts,
            ),
            Incident(
                id = "inc_prev_2",
                invoiceId = "inv_prev_002",
                invoiceFolio = "FAC-URR-9104",
                itemId = "itm_202",
                productCode = "UR-820",
                productDescription = "Dado impacto cuadro 1/2\" 19 mm 6 puntas",
                incidentType = IncidentType.OVERAGE.name,
                status = IncidentStatus.OPEN.name,
                expectedQuantity = 12L,
                reportedQuantity = 14L,
                reason = "Llegaron 2 piezas adicionales en bolsa sellada.",
                reportedByUid = "u_sup",
                reportedByName = "María Torres",
                createdAt = ts,
                updatedAt = ts,
            ),
        )
    }

    fun initialBarcodeMappings(): List<BarcodeMapping> {
        val ts = Timestamp(Date(System.currentTimeMillis() - 10_000_000L))
        return listOf(
            BarcodeMapping(
                id = "bc_7501206600123",
                barcode = "7501206600123",
                barcodeFormat = "EAN-13",
                internalCode = "16765",
                productDescription = "Martillo uña recta 16 oz mango fibra de vidrio Truper",
                supplierName = "Truper Herramientas S.A. de C.V.",
                unitOfMeasure = "PZA",
                presentation = "Pieza individual",
                verifiedByUid = "u_sup",
                verifiedByName = "María Torres",
                createdAt = ts,
                updatedAt = ts,
            ),
            BarcodeMapping(
                id = "bc_7506240612640",
                barcode = "7506240612640",
                barcodeFormat = "EAN-13",
                internalCode = "12640",
                productDescription = "Flexómetro grip 5 m cinta ancha 19 mm",
                supplierName = "Truper Herramientas S.A. de C.V.",
                unitOfMeasure = "PZA",
                presentation = "Blíster",
                verifiedByUid = "u_sup",
                verifiedByName = "María Torres",
                createdAt = ts,
                updatedAt = ts,
            ),
        )
    }

    fun initialCountRecords(): List<CountRecord> {
        val ts = Timestamp(Date(System.currentTimeMillis() - 1_800_000L))
        return listOf(
            CountRecord(
                id = "op_prev_1",
                operationId = "op_prev_1",
                invoiceId = "inv_prev_001",
                invoiceFolio = "FAC-TRUP-4821",
                itemId = "itm_101",
                productCode = "16765",
                productDescription = "Martillo uña recta 16 oz mango fibra de vidrio Truper",
                employeeUid = "u_emp1",
                employeeName = "Juan Pérez",
                expectedQuantity = 12L,
                receivedQuantity = 12L,
                shelfQuantity = 4L,
                warehouseQuantity = 8L,
                difference = 0L,
                recordType = "INITIAL_COUNT",
                createdAt = ts,
            ),
            CountRecord(
                id = "op_prev_2",
                operationId = "op_prev_2",
                invoiceId = "inv_prev_001",
                invoiceFolio = "FAC-TRUP-4821",
                itemId = "itm_102",
                productCode = "17362",
                productDescription = "Pinza de presión 10\" mordaza curva Pretul",
                employeeUid = "u_emp1",
                employeeName = "Juan Pérez",
                expectedQuantity = 16L,
                receivedQuantity = 14L,
                shelfQuantity = 6L,
                warehouseQuantity = 8L,
                difference = -2L,
                recordType = "INITIAL_COUNT",
                observations = "Caja exterior llegó abierta, faltan 2 piezas.",
                createdAt = ts,
            ),
        )
    }

    fun initialAuditLogs(): List<AuditLog> {
        val ts = Timestamp(Date(System.currentTimeMillis() - 3_600_000L))
        return listOf(
            AuditLog(
                id = "aud_prev_1",
                action = "INVOICE_IMPORTED",
                actorUid = "u_sup",
                actorName = "María Torres",
                actorRole = UserRole.SUPERVISOR.name,
                targetCollection = "invoices",
                targetId = "inv_prev_001",
                summary = "Factura FAC-TRUP-4821 registrada con 5 códigos y 78 piezas.",
                createdAt = ts,
            ),
            AuditLog(
                id = "aud_prev_2",
                action = "COUNT_CONFIRMED",
                actorUid = "u_emp1",
                actorName = "Juan Pérez",
                actorRole = UserRole.EMPLOYEE.name,
                targetCollection = "invoices/inv_prev_001/items",
                targetId = "itm_102",
                summary = "Código 17362 contado: 14 pzas (anaquel 6 / bodega 8).",
                createdAt = ts,
            ),
        )
    }

    fun initialLocks(): Map<String, List<CountLock>> = emptyMap()
}
