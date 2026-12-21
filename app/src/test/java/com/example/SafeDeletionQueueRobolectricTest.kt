package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.CatalogLocalCache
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
import com.example.ui.viewmodel.UiState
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
}
