package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.CatalogLocalCache
import com.example.data.remote.GoogleDriveEdgeClient
import com.example.data.remote.SupabaseAuthSession
import com.example.data.remote.SupabaseHttpClient
import com.example.data.remote.SupabaseMappers.toEvidencePhotoRecord
import com.example.data.remote.SupabaseMappers.toInvoice
import com.example.data.sync.PendingSyncOp
import com.example.data.sync.SyncOpStatus
import com.example.data.sync.SyncOpType
import com.example.domain.model.Invoice
import com.example.domain.model.InvoiceStatus
import com.example.domain.model.UserAccount
import com.example.domain.model.UserRole
import com.example.domain.model.UserStatus
import com.example.ui.screens.ReceptionsScreen
import com.example.ui.theme.MatherramAppTheme
import com.example.ui.viewmodel.DeletionFeedbackSummary
import com.example.ui.viewmodel.UiState
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-xhdpi")
class SafeDeletionQueueRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun newCache(): CatalogLocalCache {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        return CatalogLocalCache(ctx, "test_deletion_${UUID.randomUUID()}.db")
    }

    private fun sampleAccount(role: UserRole) = UserAccount(
        userId = "uid_${role.name.lowercase()}",
        username = role.name.lowercase(),
        displayName = role.labelEs,
        role = role.name,
        status = UserStatus.ACTIVE.name,
        active = true,
    )

    private fun sampleInvoice(id: String, folio: String, status: InvoiceStatus) = Invoice(
        id = id,
        folio = folio,
        supplierName = "Proveedor Prueba S.A.",
        invoiceDate = "2026-12-20",
        status = status.name,
        totalCodes = 10,
        reviewedCodes = if (status == InvoiceStatus.PENDING_RECEPTION || status == InvoiceStatus.PENDING_VALIDATION) 0 else 5,
        totalExpectedPieces = 100,
    )

    @Test
    fun roleAndInvoiceDeletionRules_enforceAuthorizedRolesAndStates() {
        assertFalse(UserRole.EMPLOYEE.canDeleteUnstartedInvoices())
        assertFalse(UserRole.EMPLOYEE.canDeleteStartedOrClosedReceptions())
        assertTrue(UserRole.SUPERVISOR.canDeleteUnstartedInvoices())
        assertFalse(UserRole.SUPERVISOR.canDeleteStartedOrClosedReceptions())
        assertTrue(UserRole.ADMIN.canDeleteUnstartedInvoices())
        assertTrue(UserRole.ADMIN.canDeleteStartedOrClosedReceptions())

        val unstarted = sampleInvoice("inv_u", "F-100", InvoiceStatus.PENDING_RECEPTION)
        val pendingVal = sampleInvoice("inv_pv", "F-101", InvoiceStatus.PENDING_VALIDATION)
        val inProgress = sampleInvoice("inv_ip", "F-102", InvoiceStatus.IN_PROGRESS)
        val closedClean = sampleInvoice("inv_cc", "F-103", InvoiceStatus.CLOSED_CLEAN)

        assertTrue(unstarted.isUnstarted)
        assertTrue(pendingVal.isUnstarted)
        assertFalse(inProgress.isUnstarted)
        assertFalse(closedClean.isUnstarted)

        // Employee cannot delete anything
        assertFalse(unstarted.canBeDeletedBy(UserRole.EMPLOYEE))
        assertFalse(inProgress.canBeDeletedBy(UserRole.EMPLOYEE))

        // Supervisor can delete unstarted invoices only
        assertTrue(unstarted.canBeDeletedBy(UserRole.SUPERVISOR))
        assertTrue(pendingVal.canBeDeletedBy(UserRole.SUPERVISOR))
        assertFalse(inProgress.canBeDeletedBy(UserRole.SUPERVISOR))
        assertFalse(closedClean.canBeDeletedBy(UserRole.SUPERVISOR))

        // Admin can delete unstarted, started, and closed receptions
        assertTrue(unstarted.canBeDeletedBy(UserRole.ADMIN))
        assertTrue(inProgress.canBeDeletedBy(UserRole.ADMIN))
        assertTrue(closedClean.canBeDeletedBy(UserRole.ADMIN))
    }

    @Test
    fun enqueueDeletionSyncOp_preventsDuplicatesAndCancelsPriorPendingOpsForInvoice() {
        val cache = newCache()

        // Existing movement/photo ops for inv_1 should be removed once invoice deletion is queued
        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = "mov_before_delete",
                invoiceId = "inv_1",
                itemId = "itm_1",
                opType = SyncOpType.RECORD_MOVEMENT,
                payloadJson = "{}",
            ),
        )
        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = "mov_other_invoice",
                invoiceId = "inv_2",
                itemId = "itm_2",
                opType = SyncOpType.RECORD_MOVEMENT,
                payloadJson = "{}",
            ),
        )

        val firstOpId = cache.enqueueDeletionSyncOp(
            PendingSyncOp(
                operationId = "del_rec_inv_1_a",
                invoiceId = "inv_1",
                itemId = "",
                opType = SyncOpType.DELETE_RECEPTION,
                payloadJson = """{"invoiceId":"inv_1","reason":"Folio duplicado"}""",
                status = SyncOpStatus.FAILED,
                lastError = "Sin conexión temporal",
                nextRetryAtMs = 999_999L,
            ),
        )
        assertEquals("del_rec_inv_1_a", firstOpId)

        // Second enqueue for the same invoice must deduplicate and keep original operationId
        val duplicateOpId = cache.enqueueDeletionSyncOp(
            PendingSyncOp(
                operationId = "del_rec_inv_1_b",
                invoiceId = "inv_1",
                itemId = "",
                opType = SyncOpType.DELETE_RECEPTION,
                payloadJson = """{"invoiceId":"inv_1","reason":"Folio duplicado"}""",
                status = SyncOpStatus.FAILED,
                lastError = "Reintento registrado",
                nextRetryAtMs = 123_456L,
            ),
        )
        assertEquals("del_rec_inv_1_a", duplicateOpId)
        assertTrue(cache.isDeletionQueuedForInvoice("inv_1"))
        assertFalse(cache.isDeletionQueuedForInvoice("inv_2"))

        // Global Drive retry queue also deduplicates cleanly
        val r1 = cache.enqueueDeletionSyncOp(
            PendingSyncOp(
                operationId = "retry_drive_deletions",
                invoiceId = "",
                itemId = "",
                opType = SyncOpType.RETRY_DRIVE_DELETIONS,
                payloadJson = "{}",
                status = SyncOpStatus.FAILED,
                lastError = "Google Drive 503",
            ),
        )
        val r2 = cache.enqueueDeletionSyncOp(
            PendingSyncOp(
                operationId = "retry_drive_deletions_alt",
                invoiceId = "",
                itemId = "",
                opType = SyncOpType.RETRY_DRIVE_DELETIONS,
                payloadJson = "{}",
                status = SyncOpStatus.FAILED,
                lastError = "Google Drive 503 otra vez",
            ),
        )
        assertEquals("retry_drive_deletions", r1)
        assertEquals("retry_drive_deletions", r2)

        val deletionOps = cache.getPendingDeletionOps()
        assertEquals(2, deletionOps.size)
        assertEquals(1, cache.getPendingSyncCountForInvoice("inv_1"))
        assertEquals(1, cache.getPendingSyncCountForInvoice("inv_2"))

        // Reset retry timestamps & in-flight state transition
        cache.markPendingSyncInFlight(firstOpId)
        assertEquals(
            SyncOpStatus.IN_FLIGHT,
            cache.getPendingDeletionOps().first { it.operationId == firstOpId }.status,
        )
        cache.resetRetryTimestampsForImmediateRetry()
        assertTrue(cache.getPendingDeletionOps().all { it.nextRetryAtMs == 0L })
        cache.close()
    }

    @Test
    fun receptionsScreen_displaysRetryBannerEnforcesRoleDeleteButtonsAndQueuedState() {
        val unstarted = sampleInvoice("inv_unstarted", "FAC-001", InvoiceStatus.PENDING_RECEPTION)
        val closed = sampleInvoice("inv_closed", "FAC-002", InvoiceStatus.CLOSED_CLEAN)
        val queuedInv = sampleInvoice("inv_queued", "FAC-003", InvoiceStatus.PENDING_RECEPTION)
        var retried = false

        val queuedInvoiceOp = PendingSyncOp(
            operationId = "del_inv_inv_queued",
            invoiceId = queuedInv.id,
            itemId = "",
            opType = SyncOpType.DELETE_UNSTARTED_INVOICE,
            payloadJson = """{"invoiceId":"inv_queued","reason":"Duplicada"}""",
            status = SyncOpStatus.FAILED,
            retryCount = 1,
            lastError = "Error temporal de red con Google Drive",
        )

        composeRule.setContent {
            MatherramAppTheme(darkTheme = false) {
                ReceptionsScreen(
                    account = sampleAccount(UserRole.SUPERVISOR),
                    invoicesState = UiState.Success(listOf(unstarted, closed, queuedInv)),
                    isOnline = false,
                    onOpenInvoice = {},
                    onOpenPdfImport = {},
                    onRetry = {},
                    onDeleteInvoice = { _, _ -> },
                    pendingDeletionOps = listOf(queuedInvoiceOp),
                    onRetryPendingDeletions = { retried = true },
                )
            }
        }
        composeRule.waitForIdle()

        // Retry banner visible and clickable even offline
        composeRule.onNodeWithTag("receptions_deletion_queue_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("receptions_retry_deletions_button").performClick()
        assertTrue(retried)

        // Supervisor can delete unstarted invoice, NOT closed reception, and NOT already-queued invoice
        composeRule.onNodeWithTag("delete_invoice_button_${unstarted.id}").assertIsDisplayed()
        composeRule.onNodeWithTag("delete_invoice_button_${closed.id}").assertDoesNotExist()
        composeRule.onNodeWithTag("delete_invoice_button_${queuedInv.id}").assertDoesNotExist()
    }

    @Test
    fun receptionsScreen_adminCanDeleteClosedReceptionUnlessAlreadyDeleting() {
        val closed = sampleInvoice("inv_closed", "FAC-002", InvoiceStatus.CLOSED_CLEAN)
        val deleting = sampleInvoice("inv_deleting", "FAC-004", InvoiceStatus.IN_PROGRESS)

        composeRule.setContent {
            MatherramAppTheme(darkTheme = false) {
                ReceptionsScreen(
                    account = sampleAccount(UserRole.ADMIN),
                    invoicesState = UiState.Success(listOf(closed, deleting)),
                    isOnline = true,
                    onOpenInvoice = {},
                    onOpenPdfImport = {},
                    onRetry = {},
                    onDeleteInvoice = { _, _ -> },
                    deletingInvoiceIds = setOf(deleting.id),
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("delete_invoice_button_${closed.id}").assertIsDisplayed()
        composeRule.onNodeWithTag("delete_invoice_button_${deleting.id}").assertDoesNotExist()
    }

    @Test
    fun supabaseMappers_preserveDriveFileIdsAndEvidenceSha256() {
        val invJson = JSONObject().apply {
            put("id", "inv_map_1")
            put("folio", "F-MAP-01")
            put("supplier_name", "Proveedor Test")
            put("invoice_date", "2026-12-20")
            put("storage_pdf_path", "drive://drv_pdf_1/factura.pdf")
            put("drive_pdf_file_id", "gdrv_pdf_real_01")
            put("storage_xml_path", "drive://drv_xml_1/factura.xml")
            put("drive_xml_file_id", "gdrv_xml_real_01")
        }
        val invoice = invJson.toInvoice()
        assertEquals("gdrv_pdf_real_01", invoice.drivePdfFileId)
        assertEquals("gdrv_xml_real_01", invoice.driveXmlFileId)

        val evJson = JSONObject().apply {
            put("id", "ev_1")
            put("photo_id", "ev_1")
            put("invoice_id", "inv_map_1")
            put("item_id", "itm_1")
            put("storage_path", "drive://drv_ev_1/ev_1.jpg")
            put("drive_file_id", "drv_ev_1")
            put("sha256_hash", "abc123sha")
        }
        val ev = evJson.toEvidencePhotoRecord()
        assertEquals("drv_ev_1", ev.driveFileId)
        assertEquals("abc123sha", ev.sha256Hash)
    }

    @Test
    fun dummyPdfUploadDeletionAndOrphanRecovery_roundTripAgainstInMemoryMockEdgeClient() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val mockDriveFiles = linkedMapOf<String, JSONObject>()
        var nextAction = ""

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val action = req.url.queryParameter("action").orEmpty()
            nextAction = action
            val bodyJson = when (action) {
                "upload" -> {
                    val gId = "gdrv_dummy_pdf_1"
                    val rowId = "drv_dummy_row_1"
                    mockDriveFiles[gId] = JSONObject().put("id", gId).put("name", "factura_ficticia.pdf")
                    JSONObject().apply {
                        put("fileId", rowId)
                        put("driveFileId", gId)
                        put("storagePath", "drive://$rowId/factura_ficticia.pdf")
                        put("folderPath", "MATHERRAM/Facturas")
                        put("sha256", "dummy_sha256_pdf")
                        put("byteSize", 28)
                        put("deduplicated", false)
                    }
                }
                "delete_unstarted_invoice" -> {
                    mockDriveFiles.remove("gdrv_dummy_pdf_1")
                    JSONObject().apply {
                        put("deleted", true)
                        put("invoiceId", "inv_dummy_pdf")
                        put("folio", "F-DUMMY")
                        put("expectedDocumentsCount", 1)
                        put("linkedDriveFilesFound", 1)
                        put("unlinkedDocuments", JSONArray())
                        put("physicalDeletionComplete", true)
                        put("driveRowsDeleted", 1)
                        put("driveFilesDeleted", 1)
                        put("pendingDriveDeletions", 0)
                        put("pendingQueueCount", 0)
                        put("driveErrors", JSONArray())
                        put("storagePathsDeleted", JSONArray().put("drive://drv_dummy_row_1/factura_ficticia.pdf"))
                    }
                }
                "delete_reception" -> {
                    JSONObject().apply {
                        put("deleted", true)
                        put("invoiceId", "inv_broken_link")
                        put("folio", "F-BROKEN")
                        put("expectedDocumentsCount", 1)
                        put("linkedDriveFilesFound", 0)
                        put("unlinkedDocuments", JSONArray().put("PDF (sin_vinculo.pdf) sin ID/vínculo activo en Drive/Supabase"))
                        put("physicalDeletionComplete", false)
                        put("driveRowsDeleted", 0)
                        put("driveFilesDeleted", 0)
                        put("pendingDriveDeletions", 0)
                        put("pendingQueueCount", 0)
                        put("driveErrors", JSONArray())
                    }
                }
                "recover_orphans" -> {
                    JSONObject().apply {
                        put("dryRun", false)
                        put("driveConfigured", true)
                        put("scannedDriveFiles", 2)
                        put("dbOrphansFound", 1)
                        put("driveOrphansFound", 0)
                        put("orphansFound", 1)
                        put("protectedCount", 1)
                        put("queuedForDeletion", 1)
                        put("driveFilesDeleted", 1)
                        put("pendingDriveDeletions", 0)
                        put("pendingQueueCount", 0)
                        put("driveErrors", JSONArray())
                        put("orphanNames", JSONArray().put("huerfano_dummy.pdf"))
                    }
                }
                else -> JSONObject()
            }.toString()

            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(bodyJson.toResponseBody("application/json; charset=utf-8".toMediaType()))
                .build()
        }

        val okHttp = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val session = SupabaseAuthSession(
            userId = "uid_admin_test",
            email = "admin@matherram.local",
            accessToken = "mock-jwt",
            refreshToken = "mock-refresh",
            expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + 3600L,
        )
        val httpClient = SupabaseHttpClient.createForTesting(ctx, okHttp, session)
        val edgeClient = GoogleDriveEdgeClient(httpClient)

        // 1. Dummy PDF upload returns real IDs
        val dummyPdfBytes = "%PDF-1.4\n% FICTITIOUS TEST PDF\n".toByteArray()
        val uploaded = edgeClient.uploadPrivateFile(
            bytes = dummyPdfBytes,
            fileName = "factura_ficticia.pdf",
            mimeType = "application/pdf",
            category = "FACTURA_PDF",
            supplierName = "Proveedor Ficticio",
            invoiceLabel = "F-DUMMY_inv_dummy_pdf",
            invoiceId = "inv_dummy_pdf",
        ).getOrThrow()
        assertEquals("upload", nextAction)
        assertEquals("drv_dummy_row_1", uploaded.fileId)
        assertEquals("gdrv_dummy_pdf_1", uploaded.driveFileId)
        assertTrue(mockDriveFiles.containsKey("gdrv_dummy_pdf_1"))

        // 2. Deleting linked invoice removes dummy PDF physically and reports exact count
        val delOk = edgeClient.deleteUnstartedInvoice("inv_dummy_pdf", "Prueba ficticia").getOrThrow()
        assertEquals(1, delOk.driveFilesDeleted)
        assertEquals(0, delOk.pendingQueueCount)
        assertTrue(delOk.physicalDeletionComplete)
        assertTrue(delOk.unlinkedDocuments.isEmpty())
        assertFalse(mockDriveFiles.containsKey("gdrv_dummy_pdf_1"))

        // 3. Missing link refuses to declare physical deletion complete
        val delBroken = edgeClient.deleteReceptionAndDriveFiles("inv_broken_link", "Prueba sin vínculo").getOrThrow()
        assertFalse(delBroken.physicalDeletionComplete)
        assertEquals(1, delBroken.unlinkedDocuments.size)
        assertEquals(0, delBroken.driveFilesDeleted)

        // 4. Orphan recovery deletes verified orphan only when confirmDelete = true while preserving active file count
        val rec = edgeClient.recoverOrphanDriveFiles(
            dryRun = false,
            confirmDelete = true,
            reason = "Limpieza de prueba",
        ).getOrThrow()
        assertEquals(1, rec.driveFilesDeleted)
        assertEquals(1, rec.protectedCount)
        assertEquals(0, rec.pendingQueueCount)
    }

    @Test
    fun recoverOrphanDriveFiles_defaultsToPreview_refusesUnconfirmedDelete_andParsesManualReview() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val recordedRequests = mutableListOf<Pair<String, String>>()

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val action = req.url.queryParameter("action").orEmpty()
            val buffer = okio.Buffer()
            req.body?.writeTo(buffer)
            val bodyStr = buffer.readUtf8()
            recordedRequests += action to bodyStr

            val respJson = JSONObject().apply {
                put("dryRun", true)
                put("confirmDelete", false)
                put("driveConfigured", true)
                put("scannedDriveFiles", 5)
                put("dbOrphansFound", 0)
                put("driveOrphansFound", 1)
                put("orphansFound", 1)
                put("protectedCount", 2) // 1 active + 1 other org
                put("manualReviewCount", 2) // 1 unproven owner + 1 shared file
                put("manualReviewNames", JSONArray().put("sin_dueno.pdf").put("compartido.pdf"))
                put("queuedForDeletion", 0)
                put("driveFilesDeleted", 0)
                put("pendingDriveDeletions", 0)
                put("pendingQueueCount", 0)
                put("driveErrors", JSONArray())
                put("orphanNames", JSONArray().put("huerfano_verificado.pdf"))
            }.toString()

            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(respJson.toResponseBody("application/json; charset=utf-8".toMediaType()))
                .build()
        }

        val okHttp = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val session = SupabaseAuthSession(
            userId = "uid_admin_test",
            email = "admin@matherram.local",
            accessToken = "mock-jwt",
            refreshToken = "mock-refresh",
            expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + 3600L,
        )
        val edgeClient = GoogleDriveEdgeClient(SupabaseHttpClient.createForTesting(ctx, okHttp, session))

        // 1. Default call MUST request dryRun = true and confirmDelete = false
        val preview = edgeClient.recoverOrphanDriveFiles().getOrThrow()
        assertTrue(preview.dryRun)
        assertFalse(preview.confirmDelete)
        assertEquals(2, preview.protectedCount)
        assertEquals(2, preview.manualReviewCount)
        assertEquals(listOf("sin_dueno.pdf", "compartido.pdf"), preview.manualReviewNames)
        assertEquals(0, preview.driveFilesDeleted)
        val sentPayload = JSONObject(recordedRequests.single().second)
        assertTrue(sentPayload.getBoolean("dryRun"))
        assertFalse(sentPayload.getBoolean("confirmDelete"))

        // 2. Calling with dryRun = false without confirmDelete = true MUST fail locally before hitting the network
        val rejected = edgeClient.recoverOrphanDriveFiles(dryRun = false, confirmDelete = false)
        assertTrue(rejected.isFailure)
        assertEquals(1, recordedRequests.size)
    }

    @Test
    fun deduplicatedUploadRollback_neverDeletesReusedDriveFileOnSubsequentFailure() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val deletedDriveIds = mutableListOf<String>()

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val action = req.url.queryParameter("action").orEmpty()
            val buffer = okio.Buffer()
            req.body?.writeTo(buffer)
            val reqJson = runCatching { JSONObject(buffer.readUtf8()) }.getOrNull() ?: JSONObject()

            val respJson = when (action) {
                "delete_files" -> {
                    val arr = reqJson.optJSONArray("driveFileIds") ?: JSONArray()
                    for (i in 0 until arr.length()) {
                        deletedDriveIds += arr.getString(i)
                    }
                    JSONObject().put("driveFilesDeleted", arr.length())
                }
                else -> JSONObject()
            }.toString()

            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(respJson.toResponseBody("application/json; charset=utf-8".toMediaType()))
                .build()
        }

        val okHttp = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val session = SupabaseAuthSession(
            userId = "uid_admin_test",
            email = "admin@matherram.local",
            accessToken = "mock-jwt",
            refreshToken = "mock-refresh",
            expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + 3600L,
        )
        val edgeClient = GoogleDriveEdgeClient(SupabaseHttpClient.createForTesting(ctx, okHttp, session))

        // Simulate reused PDF via SHA-256 deduplication + newly uploaded XML failing DB write
        val reusedPdf = com.example.data.media.EvidencePhotoManager.UploadedInvoiceDocument(
            fileName = "duplicada.pdf",
            storagePath = "drive://drv_existing_pdf/duplicada.pdf",
            googleDriveFileId = "gdrv_reused_shared_pdf",
            driveRowId = "drv_existing_pdf",
            sha256Hex = "sha256_same",
            deduplicated = true,
        )
        val newXml = com.example.data.media.EvidencePhotoManager.UploadedInvoiceDocument(
            fileName = "nueva.xml",
            storagePath = "drive://drv_new_xml/nueva.xml",
            googleDriveFileId = "gdrv_brand_new_xml",
            driveRowId = "drv_new_xml",
            sha256Hex = "sha256_xml_new",
            deduplicated = false,
        )

        val idsToRollback = listOfNotNull(
            reusedPdf.takeIf { !it.deduplicated }?.googleDriveFileId,
            newXml.takeIf { !it.deduplicated }?.googleDriveFileId,
        )
        if (idsToRollback.isNotEmpty()) {
            edgeClient.deleteDriveFiles(idsToRollback).getOrThrow()
        }

        assertEquals(listOf("gdrv_brand_new_xml"), deletedDriveIds)
        assertFalse(deletedDriveIds.contains("gdrv_reused_shared_pdf"))
    }

    @Test
    fun googleDriveEdgeClient_mapsLegacyEvidenceStoragePathSqlErrorToActionableDeployMessage() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val interceptor = Interceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(400)
                .message("Bad Request")
                .body("""{"error":"column rm.evidence_storage_path does not exist"}""".toResponseBody("application/json; charset=utf-8".toMediaType()))
                .build()
        }
        val okHttp = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val session = SupabaseAuthSession(
            userId = "uid_admin_test",
            email = "admin@matherram.local",
            accessToken = "mock-jwt",
            refreshToken = "mock-refresh",
            expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + 3600L,
        )
        val edgeClient = GoogleDriveEdgeClient(SupabaseHttpClient.createForTesting(ctx, okHttp, session))

        val res = edgeClient.deleteReceptionAndDriveFiles("inv_test", "Prueba error SQL")
        assertTrue(res.isFailure)
        val ex = res.exceptionOrNull() as? com.example.data.remote.SupabaseException
        val msg = ex?.message.orEmpty()
        assertTrue(ex?.isSchemaMissing == true)
        assertEquals(com.example.data.remote.SupabaseErrorCategory.SCHEMA_MISSING, ex?.category)
        assertTrue(msg.contains("actualización del servidor", ignoreCase = true))
        assertFalse(msg.contains(".sql"))
        assertFalse(msg.contains("evidence_storage_path"))
        assertFalse(msg.contains("drive-proxy"))
    }

    @Test
    fun receptionsScreen_displaysDeletedVsPendingCountsAndUnlinkedDocumentWarningBanner() {
        val summary = DeletionFeedbackSummary(
            folio = "F-909",
            driveFilesDeleted = 2,
            pendingQueueCount = 1,
            expectedDocumentsCount = 4,
            linkedDriveFilesFound = 3,
            unlinkedDocuments = listOf("PDF (F-909.pdf) sin ID/vínculo activo en Drive/Supabase"),
            physicalDeletionComplete = false,
        )
        var dismissed = false

        composeRule.setContent {
            MatherramAppTheme(darkTheme = false) {
                ReceptionsScreen(
                    account = sampleAccount(UserRole.ADMIN),
                    invoicesState = UiState.Success(emptyList()),
                    isOnline = true,
                    onOpenInvoice = {},
                    onOpenPdfImport = {},
                    onRetry = {},
                    lastDeletionSummary = summary,
                    onDismissDeletionSummary = { dismissed = true },
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("receptions_deletion_result_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("dismiss_deletion_result_banner_button").performClick()
        assertTrue(dismissed)
    }

    @Test
    fun recoverEmptyDriveFolders_defaultsToPreview_refusesUnconfirmedDelete_andParsesCounts() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val recordedRequests = mutableListOf<Pair<String, String>>()

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val action = req.url.queryParameter("action").orEmpty()
            val buffer = okio.Buffer()
            req.body?.writeTo(buffer)
            val reqBody = buffer.readUtf8()
            recordedRequests += action to reqBody

            val reqJson = runCatching { JSONObject(reqBody) }.getOrNull() ?: JSONObject()
            val isDryRun = reqJson.optBoolean("dryRun", true)
            val respJson = JSONObject().apply {
                put("dryRun", isDryRun)
                put("confirmDelete", reqJson.optBoolean("confirmDelete", false))
                put("driveConfigured", true)
                put("scannedFolders", 8)
                put("emptyFoldersFound", 2)
                put("occupiedOrTrashedCount", 3) // occupied + paginated + trashed
                put("protectedCount", 2) // MATHERRAM root + foreign org
                put("manualReviewCount", 1) // shared folder
                put("manualReviewPaths", JSONArray().put("MATHERRAM/Evidencias/2026/12_Diciembre/COMPARTIDA"))
                put(
                    "emptyFolderPaths",
                    JSONArray()
                        .put("MATHERRAM/Facturas/2026/12_Diciembre/PROV/F100")
                        .put("MATHERRAM/Facturas/2026/12_Diciembre/PROV"),
                )
                put("foldersDeleted", if (isDryRun) 0 else 2)
                put("pendingFolderDeletions", 0)
                put("foldersSkipped", if (isDryRun) 0 else 0)
                put("pendingFolderCount", 0)
                put("folderErrors", JSONArray())
                put(
                    "deletedFolderPaths",
                    if (isDryRun) JSONArray()
                    else JSONArray()
                        .put("MATHERRAM/Facturas/2026/12_Diciembre/PROV/F100")
                        .put("MATHERRAM/Facturas/2026/12_Diciembre/PROV"),
                )
            }.toString()

            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(respJson.toResponseBody("application/json; charset=utf-8".toMediaType()))
                .build()
        }

        val okHttp = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val session = SupabaseAuthSession(
            userId = "uid_admin_test",
            email = "admin@matherram.local",
            accessToken = "mock-jwt",
            refreshToken = "mock-refresh",
            expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + 3600L,
        )
        val edgeClient = GoogleDriveEdgeClient(SupabaseHttpClient.createForTesting(ctx, okHttp, session))

        // 1. Default preview call sends dryRun = true, confirmDelete = false
        val preview = edgeClient.recoverEmptyDriveFolders().getOrThrow()
        assertTrue(preview.dryRun)
        assertFalse(preview.confirmDelete)
        assertEquals(2, preview.emptyFoldersFound)
        assertEquals(3, preview.occupiedOrTrashedCount)
        assertEquals(2, preview.protectedCount)
        assertEquals(1, preview.manualReviewCount)
        assertEquals(0, preview.foldersDeleted)
        assertEquals("recover_empty_folders", recordedRequests.single().first)

        // 2. Unconfirmed execute fails locally before network call
        val rejected = edgeClient.recoverEmptyDriveFolders(dryRun = false, confirmDelete = false)
        assertTrue(rejected.isFailure)
        assertEquals(1, recordedRequests.size)

        // 3. Confirmed execute deletes verified nested empty folders and returns audit counts
        val executed = edgeClient.recoverEmptyDriveFolders(
            dryRun = false,
            confirmDelete = true,
            reason = "Limpieza confirmada en pruebas",
        ).getOrThrow()
        assertFalse(executed.dryRun)
        assertTrue(executed.confirmDelete)
        assertEquals(2, executed.foldersDeleted)
        assertEquals(0, executed.pendingFolderCount)
        assertEquals(2, executed.deletedFolderPaths.size)
    }

    @Test
    fun deleteReceptionAndRetry_parseEmptyFolderDeletionAndPendingCounts() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val interceptor = Interceptor { chain ->
            val action = chain.request().url.queryParameter("action").orEmpty()
            val bodyJson = when (action) {
                "delete_reception" -> JSONObject().apply {
                    put("deleted", true)
                    put("invoiceId", "inv_folder_test")
                    put("folio", "F-FLD-01")
                    put("driveRowsDeleted", 2)
                    put("driveFilesDeleted", 2)
                    put("pendingDriveDeletions", 0)
                    put("pendingQueueCount", 0)
                    put("driveErrors", JSONArray())
                    put("foldersDeleted", 1)
                    put("pendingFolderDeletions", 1)
                    put("foldersSkipped", 1)
                    put("pendingFolderQueueCount", 1)
                    put("folderErrors", JSONArray().put("Error temporal eliminando carpeta padre"))
                    put("deletedFolderPaths", JSONArray().put("MATHERRAM/Facturas/2026/12_Diciembre/PROV/F-FLD-01"))
                }
                "retry_deletions" -> JSONObject().apply {
                    put("processed", 1)
                    put("driveFilesDeleted", 0)
                    put("pendingCount", 0)
                    put("driveErrors", JSONArray())
                    put("items", JSONArray())
                    put("foldersDeleted", 1)
                    put("pendingFolderDeletions", 0)
                    put("foldersSkipped", 0)
                    put("pendingFolderCount", 0)
                    put("folderErrors", JSONArray())
                    put("deletedFolderPaths", JSONArray().put("MATHERRAM/Facturas/2026/12_Diciembre/PROV"))
                }
                else -> JSONObject()
            }.toString()

            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(bodyJson.toResponseBody("application/json; charset=utf-8".toMediaType()))
                .build()
        }

        val okHttp = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val session = SupabaseAuthSession(
            userId = "uid_admin_test",
            email = "admin@matherram.local",
            accessToken = "mock-jwt",
            refreshToken = "mock-refresh",
            expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + 3600L,
        )
        val edgeClient = GoogleDriveEdgeClient(SupabaseHttpClient.createForTesting(ctx, okHttp, session))

        val delRes = edgeClient.deleteReceptionAndDriveFiles("inv_folder_test", "Prueba limpieza carpetas").getOrThrow()
        assertEquals(2, delRes.driveFilesDeleted)
        assertEquals(1, delRes.foldersDeleted)
        assertEquals(1, delRes.pendingFolderDeletions)
        assertEquals(1, delRes.pendingFolderQueueCount)
        assertEquals(1, delRes.foldersSkipped)
        assertEquals(listOf("Error temporal eliminando carpeta padre"), delRes.folderErrors)

        val retryRes = edgeClient.retryDriveDeletions(force = true).getOrThrow()
        assertEquals(1, retryRes.foldersDeleted)
        assertEquals(0, retryRes.pendingFolderCount)
        assertEquals(listOf("MATHERRAM/Facturas/2026/12_Diciembre/PROV"), retryRes.deletedFolderPaths)
    }

    @Test
    fun concurrentFolderCleanup_leavesUncertainFoldersInManualReviewAndDisplaysBannerCount() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val interceptor = Interceptor { chain ->
            val action = chain.request().url.queryParameter("action").orEmpty()
            val bodyJson = when (action) {
                "delete_reception" -> JSONObject().apply {
                    put("deleted", true)
                    put("invoiceId", "inv_conc_1")
                    put("folio", "F-CONC-01")
                    put("driveRowsDeleted", 1)
                    put("driveFilesDeleted", 1)
                    put("pendingDriveDeletions", 0)
                    put("pendingQueueCount", 0)
                    put("driveErrors", JSONArray())
                    put("foldersDeleted", 0)
                    put("pendingFolderDeletions", 0)
                    put("foldersSkipped", 0)
                    put("foldersPendingReview", 2)
                    put("pendingFolderQueueCount", 0)
                    put("folderErrors", JSONArray())
                    put("deletedFolderPaths", JSONArray())
                    put(
                        "manualReviewFolderPaths",
                        JSONArray()
                            .put("MATHERRAM/Facturas/2026/12_Diciembre/TRUPER")
                            .put("MATHERRAM/Facturas/2026/12_Diciembre/TRUPER/F-CONC-01"),
                    )
                }
                else -> JSONObject()
            }.toString()

            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(bodyJson.toResponseBody("application/json; charset=utf-8".toMediaType()))
                .build()
        }

        val okHttp = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val session = SupabaseAuthSession(
            userId = "uid_admin_test",
            email = "admin@matherram.local",
            accessToken = "mock-jwt",
            refreshToken = "mock-refresh",
            expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + 3600L,
        )
        val edgeClient = GoogleDriveEdgeClient(SupabaseHttpClient.createForTesting(ctx, okHttp, session))
        val res = edgeClient.deleteReceptionAndDriveFiles("inv_conc_1", "Prueba concurrencia").getOrThrow()

        assertEquals(0, res.foldersDeleted)
        assertEquals(2, res.foldersPendingReview)
        assertEquals(2, res.manualReviewFolderPaths.size)

        composeRule.setContent {
            MatherramAppTheme(darkTheme = false) {
                ReceptionsScreen(
                    account = sampleAccount(UserRole.ADMIN),
                    invoicesState = UiState.Success(emptyList()),
                    isOnline = true,
                    onOpenInvoice = {},
                    onOpenPdfImport = {},
                    onRetry = {},
                    onDeleteInvoice = { _, _ -> },
                    lastDeletionSummary = DeletionFeedbackSummary(
                        folio = res.folio,
                        driveFilesDeleted = res.driveFilesDeleted,
                        pendingQueueCount = res.pendingQueueCount,
                        physicalDeletionComplete = true,
                        foldersDeleted = res.foldersDeleted,
                        pendingFolderQueueCount = res.pendingFolderQueueCount,
                        foldersPendingReview = res.foldersPendingReview,
                    ),
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("receptions_deletion_result_banner").assertIsDisplayed()
        composeRule.onNodeWithText("2 en revisión", substring = true).assertIsDisplayed()
    }
}



