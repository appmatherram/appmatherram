package com.example.data.remote

import com.example.domain.catalog.CodeInterpreter
import com.example.domain.model.AccessRequest
import com.example.domain.model.AuditLog
import com.example.domain.model.BarcodeMapping
import com.example.domain.model.CountLock
import com.example.domain.model.CountRecord
import com.example.domain.model.EvidencePhotoRecord
import com.example.domain.model.Incident
import com.example.domain.model.InventoryImportBatch
import com.example.domain.model.Invoice
import com.example.domain.model.InvoiceItem
import com.example.domain.model.MATHERRAM_ORG_ID
import com.example.domain.model.MasterProduct
import com.example.domain.model.NotificationItem
import com.example.domain.model.OperationalSettings
import com.example.domain.model.PhysicalLotReservation
import com.example.domain.model.ProductModificationLog
import com.example.domain.model.ReceptionMovement
import com.example.domain.model.ReceptionParticipant
import com.example.domain.model.SupplierParsingRule
import com.example.domain.model.SupplierProductMapping
import com.example.domain.model.UserAccount
import com.example.domain.model.WarehouseStorageAllocation
import com.google.firebase.Timestamp
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object SupabaseMappers {

    fun parseIsoTimestamp(raw: String?): Timestamp? {
        if (raw.isNullOrBlank() || raw == "null") return null
        val cleaned = raw.trim()
            .replace(Regex("\\.\\d+"), "")
            .replace(Regex("\\+00:00$"), "Z")
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ssZ",
            "yyyy-MM-dd HH:mm:ss",
        )
        for (pattern in patterns) {
            runCatching {
                val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                val date: Date? = sdf.parse(cleaned)
                if (date != null) return Timestamp(date)
            }
        }
        return null
    }

    fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return List(length()) { optString(it, "") }.filter { it.isNotBlank() }
    }

    fun List<String>.toJsonArray(): JSONArray = JSONArray().apply {
        forEach { put(it) }
    }

    fun JSONObject.optStringOrNull(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val v = optString(key, "")
        return v.takeIf { it.isNotBlank() && it != "null" }
    }

    fun JSONObject.optLongOrNull(key: String): Long? =
        if (!has(key) || isNull(key)) null else optLong(key)

    fun JSONObject.toUserAccount(): UserAccount {
        val uid = optString("id", optString("user_id", ""))
        return UserAccount(
            id = uid,
            userId = uid,
            username = optString("username", ""),
            displayName = optString("display_name", ""),
            role = optString("role", "EMPLOYEE"),
            active = optBoolean("active", false),
            status = optString("status", "PENDING_AUTHORIZATION"),
            statusReason = optStringOrNull("status_reason"),
            mustChangePassword = optBoolean("must_change_password", false),
            approvedByUid = optStringOrNull("approved_by_uid"),
            approvedByName = optStringOrNull("approved_by_name"),
            approvedAt = parseIsoTimestamp(optStringOrNull("approved_at")),
            rejectedByUid = optStringOrNull("rejected_by_uid"),
            rejectedByName = optStringOrNull("rejected_by_name"),
            suspendedByUid = optStringOrNull("suspended_by_uid"),
            suspendedByName = optStringOrNull("suspended_by_name"),
            fcmToken = optStringOrNull("fcm_token"),
            organizationId = optString("organization_id", MATHERRAM_ORG_ID),
            createdAt = parseIsoTimestamp(optStringOrNull("created_at")),
            updatedAt = parseIsoTimestamp(optStringOrNull("updated_at")),
        )
    }

    fun JSONObject.toAccessRequest(): AccessRequest = AccessRequest(
        id = optString("id", optString("user_id", "")),
        userId = optString("user_id", ""),
        username = optString("username", ""),
        displayName = optString("display_name", ""),
        status = optString("status", "PENDING_AUTHORIZATION"),
        decisionReason = optStringOrNull("decision_reason"),
        reviewedByUid = optStringOrNull("reviewed_by_uid"),
        reviewedByName = optStringOrNull("reviewed_by_name"),
        assignedRole = optStringOrNull("assigned_role"),
        organizationId = optString("organization_id", MATHERRAM_ORG_ID),
        createdAt = parseIsoTimestamp(optStringOrNull("created_at")),
        updatedAt = parseIsoTimestamp(optStringOrNull("updated_at")),
    )

    fun JSONObject.toOperationalSettings(): OperationalSettings = OperationalSettings(
        id = optString("id", "warehouse_default"),
        lockDurationSeconds = optLong("lock_duration_seconds", 300L),
        requirePhotoOnIncident = optBoolean("require_photo_on_incident", false),
        allowAdminDuplicateOverride = optBoolean("allow_admin_duplicate_override", true),
        organizationId = optString("organization_id", MATHERRAM_ORG_ID),
        updatedByUid = optString("updated_by_uid", ""),
        updatedAt = parseIsoTimestamp(optStringOrNull("updated_at")),
    )

    fun JSONObject.toNotificationItem(): NotificationItem = NotificationItem(
        id = optString("id", ""),
        targetRole = optString("target_role", "ADMIN"),
        targetUid = optStringOrNull("target_uid"),
        type = optString("type", "PENDING_REVIEW"),
        title = optString("title", ""),
        body = optString("body", ""),
        referenceCollection = optString("reference_collection", ""),
        referenceId = optString("reference_id", ""),
        readByUids = optJSONArray("read_by_uids").toStringList(),
        createdByUid = optString("created_by_uid", ""),
        organizationId = optString("organization_id", MATHERRAM_ORG_ID),
        createdAt = parseIsoTimestamp(optStringOrNull("created_at")),
    )

    fun JSONObject.toMasterProduct(): MasterProduct {
        val pid = optString("internal_product_id", "")
        val productName = optString("product_name", "")
        val code1 = optString("original_code1", "")
        val code2 = optString("original_code2", "")
        val equivalences = optJSONArray("additional_equivalences").toStringList()
        val rawAllCodes = optJSONArray("normalized_all_codes").toStringList()
        val allCodes = rawAllCodes.ifEmpty {
            listOf(code1, code2)
                .plus(equivalences)
                .flatMap { CodeInterpreter.buildSearchVariants(it) }
                .distinct()
        }
        val rawTokens = optJSONArray("search_tokens").toStringList()
        val searchTokens = rawTokens.ifEmpty {
            CodeInterpreter.buildSearchTokens(productName, code1, code2, equivalences)
        }
        return MasterProduct(
            id = pid,
            internalProductId = pid,
            productName = productName,
            originalCode1 = code1,
            originalCode2 = code2,
            normalizedCode1 = optString("normalized_code1", ""),
            normalizedCode2 = optString("normalized_code2", ""),
            identifiedProviderCode = optStringOrNull("identified_provider_code"),
            identifiedBarcode = optStringOrNull("identified_barcode"),
            identifiedBarcodeFormat = optStringOrNull("identified_barcode_format"),
            codeClassificationNote = optStringOrNull("code_classification_note"),
            additionalEquivalences = equivalences,
            normalizedAllCodes = allCodes,
            searchTokens = searchTokens,
            unitOfMeasure = optString("unit_of_measure", "PZA"),
            presentation = optStringOrNull("presentation"),
            supplierName = optStringOrNull("supplier_name"),
            active = optBoolean("active", true),
            hasCorruptedCode = optBoolean("has_corrupted_code", false),
            corruptionNote = optStringOrNull("corruption_note"),
            importBatchId = optStringOrNull("import_batch_id"),
            modificationCount = optLong("modification_count", 0L),
            syncVersion = optLong("sync_version", 0L),
            organizationId = optString("organization_id", MATHERRAM_ORG_ID),
            createdAt = parseIsoTimestamp(optStringOrNull("created_at")),
            updatedAt = parseIsoTimestamp(optStringOrNull("updated_at")),
        )
    }

    fun MasterProduct.toSupabaseJson(): JSONObject = JSONObject().apply {
        put("internal_product_id", internalProductId)
        put("product_name", productName)
        put("original_code1", originalCode1)
        put("original_code2", originalCode2)
        put("normalized_code1", normalizedCode1)
        put("normalized_code2", normalizedCode2)
        put("identified_provider_code", identifiedProviderCode ?: JSONObject.NULL)
        put("identified_barcode", identifiedBarcode ?: JSONObject.NULL)
        put("identified_barcode_format", identifiedBarcodeFormat ?: JSONObject.NULL)
        put("code_classification_note", codeClassificationNote ?: JSONObject.NULL)
        put("additional_equivalences", additionalEquivalences.toJsonArray())
        // Omitimos normalized_all_codes y search_tokens en PostgreSQL: se reconstruyen en SQLite local (ahorra ~65% de espacio)
        put("unit_of_measure", unitOfMeasure)
        put("presentation", presentation ?: JSONObject.NULL)
        put("supplier_name", supplierName ?: JSONObject.NULL)
        put("active", active)
        put("has_corrupted_code", hasCorruptedCode)
        put("corruption_note", corruptionNote ?: JSONObject.NULL)
        put("import_batch_id", importBatchId ?: JSONObject.NULL)
        put("modification_count", modificationCount)
        put("organization_id", organizationId)
    }

    fun JSONObject.toProductModificationLog(): ProductModificationLog = ProductModificationLog(
        id = optString("id", ""),
        internalProductId = optString("internal_product_id", ""),
        action = optString("action", ""),
        summary = optString("summary", ""),
        actorUid = optString("actor_uid", ""),
        actorName = optString("actor_name", ""),
        organizationId = optString("organization_id", MATHERRAM_ORG_ID),
        createdAt = parseIsoTimestamp(optStringOrNull("created_at")),
    )

    fun JSONObject.toInventoryImportBatch(): InventoryImportBatch = InventoryImportBatch(
        id = optString("id", ""),
        fileName = optString("file_name", ""),
        sheetName = optStringOrNull("sheet_name"),
        fileFormat = optString("file_format", ""),
        totalRowsRead = optLong("total_rows_read", 0L),
        validRows = optLong("valid_rows", 0L),
        insertedCount = optLong("inserted_count", 0L),
        updatedCount = optLong("updated_count", 0L),
        duplicateCount = optLong("duplicate_count", 0L),
        conflictCount = optLong("conflict_count", 0L),
        incompleteCount = optLong("incomplete_count", 0L),
        needsReviewCount = optLong("needs_review_count", 0L),
        importedByUid = optString("imported_by_uid", ""),
        importedByName = optString("imported_by_name", ""),
        organizationId = optString("organization_id", MATHERRAM_ORG_ID),
        createdAt = parseIsoTimestamp(optStringOrNull("created_at")),
    )

    fun JSONObject.toSupplierProductMapping(): SupplierProductMapping = SupplierProductMapping(
        id = optString("id", ""),
        supplierKey = optString("supplier_key", ""),
        supplierRfc = optStringOrNull("supplier_rfc"),
        supplierName = optString("supplier_name", ""),
        providerCode = optString("provider_code", ""),
        normalizedProviderCode = optString("normalized_provider_code", ""),
        internalProductId = optString("internal_product_id", ""),
        masterProductName = optString("master_product_name", ""),
        confirmedByUid = optString("confirmed_by_uid", ""),
        confirmedByName = optString("confirmed_by_name", ""),
        active = optBoolean("active", true),
        organizationId = optString("organization_id", MATHERRAM_ORG_ID),
        createdAt = parseIsoTimestamp(optStringOrNull("created_at")),
        updatedAt = parseIsoTimestamp(optStringOrNull("updated_at")),
    )

    fun JSONObject.toSupplierParsingRule(): SupplierParsingRule = SupplierParsingRule(
        id = optString("id", ""),
        supplierRfc = optString("supplier_rfc", ""),
        supplierName = optString("supplier_name", ""),
        templateId = optString("template_id", "v1"),
        formatVersion = optLong("format_version", 1L),
        codePlacement = optString("code_placement", "COLUMN"),
        separator = optStringOrNull("separator"),
        codeRegex = optStringOrNull("code_regex"),
        codeColumnIndex = optLongOrNull("code_column_index"),
        quantityColumnIndex = optLongOrNull("quantity_column_index"),
        unitColumnIndex = optLongOrNull("unit_column_index"),
        descriptionColumnIndex = optLongOrNull("description_column_index"),
        headerMarkers = optJSONArray("header_markers").toStringList(),
        dateFormatHint = optStringOrNull("date_format_hint"),
        folioMarker = optStringOrNull("folio_marker"),
        ignoredLineKeywords = optJSONArray("ignored_line_keywords").toStringList(),
        layoutSignature = optStringOrNull("layout_signature"),
        active = optBoolean("active", true),
        prefersXmlNoIdentificacion = optBoolean("prefers_xml_no_identificacion", true),
        updatedByUid = optString("updated_by_uid", ""),
        updatedByName = optString("updated_by_name", ""),
        organizationId = optString("organization_id", MATHERRAM_ORG_ID),
        createdAt = parseIsoTimestamp(optStringOrNull("created_at")),
        updatedAt = parseIsoTimestamp(optStringOrNull("updated_at")),
    )

    fun JSONObject.toBarcodeMapping(): BarcodeMapping = BarcodeMapping(
        id = optString("id", ""),
        barcode = optString("barcode", ""),
        barcodeFormat = optStringOrNull("barcode_format"),
        internalCode = optString("internal_code", ""),
        internalProductId = optStringOrNull("internal_product_id"),
        productDescription = optString("product_description", ""),
        supplierName = optStringOrNull("supplier_name"),
        supplierRfc = optStringOrNull("supplier_rfc"),
        unitOfMeasure = optStringOrNull("unit_of_measure"),
        presentation = optStringOrNull("presentation"),
        verifiedByUid = optString("verified_by_uid", ""),
        verifiedByName = optString("verified_by_name", ""),
        organizationId = optString("organization_id", MATHERRAM_ORG_ID),
        createdAt = parseIsoTimestamp(optStringOrNull("created_at")),
        updatedAt = parseIsoTimestamp(optStringOrNull("updated_at")),
    )

    fun JSONObject.toInvoice(): Invoice = Invoice(
        id = optString("id", ""),
        organizationId = optString("organization_id", MATHERRAM_ORG_ID),
        folio = optString("folio", ""),
        serie = optStringOrNull("serie"),
        supplierName = optString("supplier_name", ""),
        supplierRfc = optStringOrNull("supplier_rfc"),
        invoiceDate = optString("invoice_date", ""),
        fiscalUuid = optStringOrNull("fiscal_uuid"),
        sourceType = optString("source_type", "PDF"),
        fileSha256 = optString("file_sha256", ""),
        xmlSha256 = optStringOrNull("xml_sha256"),
        pdfFileName = optStringOrNull("pdf_file_name"),
        xmlFileName = optStringOrNull("xml_file_name"),
        localPdfPath = optStringOrNull("local_pdf_path"),
        storagePdfPath = optStringOrNull("storage_pdf_path"),
        storageXmlPath = optStringOrNull("storage_xml_path"),
        drivePdfFileId = optStringOrNull("drive_pdf_file_id"),
        driveXmlFileId = optStringOrNull("drive_xml_file_id"),
        importAuditSummary = optStringOrNull("import_audit_summary"),
        pageCount = optLong("page_count", 1L),
        status = optString("status", "PENDING_RECEPTION"),
        totalCodes = optLong("total_codes", 0L),
        totalExpectedPieces = optLong("total_expected_pieces", 0L),
        reviewedCodes = optLong("reviewed_codes", 0L),
        partialCodes = optLong("partial_codes", 0L),
        correctCodes = optLong("correct_codes", 0L),
        shortageCodes = optLong("shortage_codes", 0L),
        overageCodes = optLong("overage_codes", 0L),
        discrepancyCodes = optLong("discrepancy_codes", 0L),
        pendingCodes = optLong("pending_codes", 0L),
        totalReceivedPieces = optLong("total_received_pieces", 0L),
        totalShortagePieces = optLong("total_shortage_pieces", 0L),
        totalOveragePieces = optLong("total_overage_pieces", 0L),
        totalShelfPieces = optLong("total_shelf_pieces", 0L),
        totalWarehousePieces = optLong("total_warehouse_pieces", 0L),
        movementCount = optLong("movement_count", 0L),
        participantUids = optJSONArray("participant_uids").toStringList(),
        participantNames = optJSONArray("participant_names").toStringList(),
        startedAt = parseIsoTimestamp(optStringOrNull("started_at")),
        closedAt = parseIsoTimestamp(optStringOrNull("closed_at")),
        closedByUid = optStringOrNull("closed_by_uid"),
        closedByName = optStringOrNull("closed_by_name"),
        closureNotes = optStringOrNull("closure_notes"),
        reopenCount = optLong("reopen_count", 0L),
        createdByUid = optString("created_by_uid", ""),
        createdByName = optString("created_by_name", ""),
        createdAt = parseIsoTimestamp(optStringOrNull("created_at")),
        updatedAt = parseIsoTimestamp(optStringOrNull("updated_at")),
    )

    fun JSONObject.toInvoiceItem(): InvoiceItem = InvoiceItem(
        id = optString("id", ""),
        invoiceId = optString("invoice_id", ""),
        organizationId = optString("organization_id", MATHERRAM_ORG_ID),
        lineNumber = optLong("line_number", 1L),
        sourcePage = optLong("source_page", 1L),
        productCode = optString("product_code", ""),
        alternativeCodes = optJSONArray("alternative_codes").toStringList(),
        scannedBarcode = optStringOrNull("scanned_barcode"),
        satClaveProdServ = optStringOrNull("sat_clave_prod_serv"),
        satClaveUnidad = optStringOrNull("sat_clave_unidad"),
        description = optString("description", ""),
        unitOfMeasure = optStringOrNull("unit_of_measure"),
        originalInvoiceQuantity = optLongOrNull("original_invoice_quantity"),
        originalInvoiceUnit = optStringOrNull("original_invoice_unit"),
        conversionFactor = optLong("conversion_factor", 1L),
        conversionValidatedByUid = optStringOrNull("conversion_validated_by_uid"),
        conversionValidatedByName = optStringOrNull("conversion_validated_by_name"),
        expectedQuantity = optLong("expected_quantity", 0L),
        doubtfulData = optBoolean("doubtful_data", false),
        doubtfulReason = optStringOrNull("doubtful_reason"),
        consolidatedCount = optLong("consolidated_count", 1L),
        internalProductId = optStringOrNull("internal_product_id"),
        matchedProductName = optStringOrNull("matched_product_name"),
        catalogCode1 = optStringOrNull("catalog_code1"),
        catalogCode2 = optStringOrNull("catalog_code2"),
        associationStatus = optString("association_status", "PENDING"),
        associationJustification = optStringOrNull("association_justification"),
        associationOverrideByUid = optStringOrNull("association_override_by_uid"),
        associationOverrideByName = optStringOrNull("association_override_by_name"),
        associationOverrideReason = optStringOrNull("association_override_reason"),
        excludedNonInventory = optBoolean("excluded_non_inventory", false),
        exclusionReason = optStringOrNull("exclusion_reason"),
        status = optString("status", "PENDING"),
        receivedQuantity = optLongOrNull("received_quantity"),
        shelfQuantity = optLongOrNull("shelf_quantity"),
        warehouseQuantity = optLongOrNull("warehouse_quantity"),
        difference = optLongOrNull("difference"),
        movementCount = optLong("movement_count", 0L),
        zeroConfirmed = optBoolean("zero_confirmed", false),
        countedByUid = optStringOrNull("counted_by_uid"),
        countedByName = optStringOrNull("counted_by_name"),
        countedAt = parseIsoTimestamp(optStringOrNull("counted_at")),
        observations = optStringOrNull("observations"),
        evidencePhotoUri = optStringOrNull("evidence_photo_uri"),
        warehouseSummary = optStringOrNull("warehouse_summary"),
        lockedByUid = optStringOrNull("locked_by_uid"),
        lockedByName = optStringOrNull("locked_by_name"),
        lockSessionId = optStringOrNull("lock_session_id"),
        lockExpiresAtEpochMs = optLongOrNull("lock_expires_at_epoch_ms"),
        lastOperationId = optStringOrNull("last_operation_id"),
        version = optLong("version", 1L),
        createdAt = parseIsoTimestamp(optStringOrNull("created_at")),
        updatedAt = parseIsoTimestamp(optStringOrNull("updated_at")),
    )

    fun JSONObject.toReceptionMovement(): ReceptionMovement {
        val allocsArr = optJSONArray("allocations")
        val allocs = if (allocsArr == null) emptyList() else List(allocsArr.length()) { idx ->
            val a = allocsArr.optJSONObject(idx) ?: JSONObject()
            WarehouseStorageAllocation(
                warehouseId = a.optString("warehouseId", a.optString("warehouse_id", "")),
                warehouseName = a.optString("warehouseName", a.optString("warehouse_name", "")),
                quantity = a.optLong("quantity", 0L),
                boxOrLotId = a.optStringOrNull("boxOrLotId") ?: a.optStringOrNull("box_or_lot_id"),
                evidencePhotoId = a.optStringOrNull("evidencePhotoId") ?: a.optStringOrNull("evidence_photo_id"),
                evidenceStoragePath = a.optStringOrNull("evidenceStoragePath") ?: a.optStringOrNull("evidence_storage_path"),
                evidenceThumbnailUri = a.optStringOrNull("evidenceThumbnailUri"),
            )
        }
        return ReceptionMovement(
            id = optString("id", ""),
            operationId = optString("operation_id", ""),
            invoiceId = optString("invoice_id", ""),
            invoiceFolio = optString("invoice_folio", ""),
            itemId = optString("item_id", ""),
            internalProductId = optStringOrNull("internal_product_id"),
            providerCode = optString("provider_code", ""),
            catalogCode1 = optStringOrNull("catalog_code1"),
            catalogCode2 = optStringOrNull("catalog_code2"),
            invoiceDescription = optString("invoice_description", ""),
            masterProductName = optStringOrNull("master_product_name"),
            expectedInvoiceQuantity = optLong("expected_invoice_quantity", 0L),
            receivedQuantity = optLong("received_quantity", 0L),
            shelfQuantity = optLong("shelf_quantity", 0L),
            warehouseQuantity = optLong("warehouse_quantity", 0L),
            allocations = allocs,
            warehouseIds = optJSONArray("warehouse_ids").toStringList(),
            evidencePhotoIds = optJSONArray("evidence_photo_ids").toStringList(),
            boxOrLotId = optStringOrNull("box_or_lot_id"),
            employeeUid = optString("employee_uid", ""),
            employeeName = optString("employee_name", ""),
            receivedAtDeviceMs = optLong("received_at_device_ms", 0L),
            accommodatedAtDeviceMs = optLong("accommodated_at_device_ms", 0L),
            recordType = optString("record_type", "PARTIAL_RECEPTION"),
            observations = optStringOrNull("observations"),
            authorizedByUid = optStringOrNull("authorized_by_uid"),
            authorizedByName = optStringOrNull("authorized_by_name"),
            status = optString("status", "CONFIRMED"),
            organizationId = optString("organization_id", MATHERRAM_ORG_ID),
            createdAt = parseIsoTimestamp(optStringOrNull("created_at")),
            updatedAt = parseIsoTimestamp(optStringOrNull("updated_at")),
        )
    }

    fun JSONObject.toReceptionParticipant(): ReceptionParticipant = ReceptionParticipant(
        id = optString("id", ""),
        invoiceId = optString("invoice_id", ""),
        userId = optString("user_id", ""),
        displayName = optString("display_name", ""),
        role = optString("role", "EMPLOYEE"),
        status = optString("status", "ACTIVE"),
        movementCount = optLong("movement_count", 0L),
        distinctItemsCount = optLong("distinct_items_count", 0L),
        totalReceivedPieces = optLong("total_received_pieces", 0L),
        totalShelfPieces = optLong("total_shelf_pieces", 0L),
        totalWarehousePieces = optLong("total_warehouse_pieces", 0L),
        resolvedByUid = optStringOrNull("resolved_by_uid"),
        resolvedByName = optStringOrNull("resolved_by_name"),
        resolutionNote = optStringOrNull("resolution_note"),
        organizationId = optString("organization_id", MATHERRAM_ORG_ID),
        startedAt = parseIsoTimestamp(optStringOrNull("started_at")),
        finishedAt = parseIsoTimestamp(optStringOrNull("finished_at")),
        reactivatedAt = parseIsoTimestamp(optStringOrNull("reactivated_at")),
        updatedAt = parseIsoTimestamp(optStringOrNull("updated_at")),
    )

    fun JSONObject.toCountLock(): CountLock = CountLock(
        id = optString("id", ""),
        invoiceId = optString("invoice_id", ""),
        itemId = optString("item_id", ""),
        organizationId = optString("organization_id", MATHERRAM_ORG_ID),
        lockedByUid = optString("locked_by_uid", ""),
        lockedByName = optString("locked_by_name", ""),
        sessionId = optString("session_id", ""),
        active = optBoolean("active", false),
        expiresAtEpochMs = optLong("expires_at_epoch_ms", 0L),
        acquiredAt = parseIsoTimestamp(optStringOrNull("acquired_at")),
        updatedAt = parseIsoTimestamp(optStringOrNull("updated_at")),
    )

    fun JSONObject.toEvidencePhotoRecord(): EvidencePhotoRecord = EvidencePhotoRecord(
        id = optString("id", ""),
        photoId = optString("photo_id", ""),
        invoiceId = optString("invoice_id", ""),
        itemId = optString("item_id", ""),
        movementId = optString("movement_id", ""),
        productCode = optString("product_code", ""),
        internalProductId = optStringOrNull("internal_product_id"),
        warehouseId = optString("warehouse_id", ""),
        boxOrLotId = optStringOrNull("box_or_lot_id"),
        storedQuantity = optLong("stored_quantity", 0L),
        employeeUid = optString("employee_uid", ""),
        employeeName = optString("employee_name", ""),
        storagePath = optString("storage_path", ""),
        thumbnailStoragePath = optStringOrNull("thumbnail_storage_path"),
        localPreviewPath = optStringOrNull("local_preview_path"),
        compressedBytes = optLong("compressed_bytes", 0L),
        widthPx = optLong("width_px", 0L),
        heightPx = optLong("height_px", 0L),
        legibilityExceptionUsed = optBoolean("legibility_exception_used", false),
        reusedFromPhotoId = optStringOrNull("reused_from_photo_id"),
        driveFileId = optStringOrNull("drive_file_id"),
        sha256Hash = optStringOrNull("sha256_hash"),
        status = optString("status", "CONFIRMED"),
        organizationId = optString("organization_id", MATHERRAM_ORG_ID),
        createdAt = parseIsoTimestamp(optStringOrNull("created_at")),
    )

    fun JSONObject.toPhysicalLotReservation(): PhysicalLotReservation = PhysicalLotReservation(
        id = optString("id", ""),
        invoiceId = optString("invoice_id", ""),
        itemId = optString("item_id", ""),
        lotKey = optString("lot_key", ""),
        rawLotLabel = optString("raw_lot_label", ""),
        status = optString("status", "IN_PROCESS"),
        reservedByUid = optString("reserved_by_uid", ""),
        reservedByName = optString("reserved_by_name", ""),
        operationId = optStringOrNull("operation_id"),
        quantity = optLong("quantity", 0L),
        organizationId = optString("organization_id", MATHERRAM_ORG_ID),
        createdAt = parseIsoTimestamp(optStringOrNull("created_at")),
        updatedAt = parseIsoTimestamp(optStringOrNull("updated_at")),
    )

    fun JSONObject.toCountRecordFromMovement(): CountRecord {
        val mv = toReceptionMovement()
        return CountRecord(
            id = mv.id.ifBlank { mv.operationId },
            operationId = mv.operationId,
            invoiceId = mv.invoiceId,
            invoiceFolio = mv.invoiceFolio,
            itemId = mv.itemId,
            productCode = mv.providerCode,
            productDescription = mv.masterProductName ?: mv.invoiceDescription,
            employeeUid = mv.employeeUid,
            employeeName = mv.employeeName,
            expectedQuantity = mv.expectedInvoiceQuantity,
            receivedQuantity = mv.receivedQuantity,
            shelfQuantity = mv.shelfQuantity,
            warehouseQuantity = mv.warehouseQuantity,
            difference = mv.receivedQuantity - mv.expectedInvoiceQuantity,
            recordType = mv.recordType,
            observations = mv.observations,
            evidencePhotoUri = mv.allocations.firstOrNull { !it.evidenceStoragePath.isNullOrBlank() }?.evidenceStoragePath,
            organizationId = mv.organizationId,
            createdAt = mv.createdAt,
        )
    }

    fun JSONObject.toIncident(): Incident = Incident(
        id = optString("id", ""),
        invoiceId = optString("invoice_id", ""),
        invoiceFolio = optString("invoice_folio", ""),
        itemId = optStringOrNull("item_id"),
        movementId = optStringOrNull("movement_id"),
        productCode = optString("product_code", ""),
        productDescription = optStringOrNull("product_description"),
        incidentType = optString("incident_type", "SHORTAGE"),
        category = optString("category", "SUPPLIER_VARIANCE"),
        status = optString("status", "OPEN"),
        expectedQuantity = optLongOrNull("expected_quantity"),
        reportedQuantity = optLongOrNull("reported_quantity"),
        proposedReceivedQuantity = optLongOrNull("proposed_received_quantity"),
        proposedShelfQuantity = optLongOrNull("proposed_shelf_quantity"),
        proposedWarehouseQuantity = optLongOrNull("proposed_warehouse_quantity"),
        reason = optString("reason", ""),
        evidencePhotoUri = optStringOrNull("evidence_photo_uri"),
        reportedByUid = optString("reported_by_uid", ""),
        reportedByName = optString("reported_by_name", ""),
        resolvedByUid = optStringOrNull("resolved_by_uid"),
        resolvedByName = optStringOrNull("resolved_by_name"),
        resolutionNote = optStringOrNull("resolution_note"),
        organizationId = optString("organization_id", MATHERRAM_ORG_ID),
        createdAt = parseIsoTimestamp(optStringOrNull("created_at")),
        updatedAt = parseIsoTimestamp(optStringOrNull("updated_at")),
    )

    fun JSONObject.toAuditLog(): AuditLog = AuditLog(
        id = optString("id", ""),
        action = optString("action", ""),
        actorUid = optString("actor_uid", ""),
        actorName = optString("actor_name", ""),
        actorRole = optString("actor_role", "EMPLOYEE"),
        targetCollection = optString("target_collection", ""),
        targetId = optString("target_id", ""),
        summary = optString("summary", ""),
        organizationId = optString("organization_id", MATHERRAM_ORG_ID),
        createdAt = parseIsoTimestamp(optStringOrNull("created_at")),
    )
}
