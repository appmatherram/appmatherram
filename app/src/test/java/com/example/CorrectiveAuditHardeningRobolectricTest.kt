package com.example

import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.LocalPreferencesStore
import com.example.data.sync.PendingSyncOp
import com.example.data.sync.SyncOpStatus
import com.example.data.sync.SyncOpType
import com.example.domain.model.Invoice
import com.example.domain.model.MATHERRAM_ORG_ID
import com.example.domain.model.MasterProduct
import com.example.domain.model.UserAccount
import com.example.domain.model.UserRole
import com.example.domain.model.UserStatus
import com.example.security.sanitizeTechnicalErrorText
import com.example.ui.screens.MasterProductRow
import com.example.ui.screens.ReceptionsScreen
import com.example.ui.theme.MatherramAppTheme
import com.example.ui.viewmodel.UiState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-xhdpi")
class CorrectiveAuditHardeningRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun adminAccount() = UserAccount(
        id = "uid_audit_admin",
        userId = "uid_audit_admin",
        username = "admin_audit",
        displayName = "Administrador Auditoría",
        role = UserRole.ADMIN.name,
        active = true,
        status = UserStatus.ACTIVE.name,
        organizationId = MATHERRAM_ORG_ID,
    )

    @Test
    fun localPreferencesStore_producesPersistentNonBlankDeviceSessionId() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = LocalPreferencesStore(context)
        val first = store.getOrCreateDeviceSessionId()
        val second = store.getOrCreateDeviceSessionId()

        assertTrue("Device session ID must be non-blank", first.isNotBlank())
        assertTrue("Device session ID should use dev_ prefix", first.startsWith("dev_"))
        assertEquals("Device session ID must persist across reads", first, second)
    }

    @Test
    fun masterProductRow_hidesInternalIdsAndShowsFriendlyFallbacksWhenCodesOrSupplierBlank() {
        val product = MasterProduct(
            internalProductId = "prod_internal_secret_9911",
            productName = "Válvula Check Bronce 1/2",
            originalCode1 = "",
            originalCode2 = "",
            normalizedCode1 = "",
            normalizedCode2 = "",
            unitOfMeasure = "PZA",
            supplierName = null,
            presentation = null,
            organizationId = MATHERRAM_ORG_ID,
        )

        composeRule.setContent {
            MatherramAppTheme(darkTheme = false) {
                MasterProductRow(
                    product = product,
                    canManage = true,
                    onEdit = {},
                    onViewHistory = {},
                    onToggleActive = {},
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("catalog_product_prod_internal_secret_9911").assertIsDisplayed()
        composeRule.onNodeWithText("Válvula Check Bronce 1/2").assertIsDisplayed()
        composeRule.onNodeWithText("Código pendiente de registro").assertIsDisplayed()
        composeRule.onNodeWithText("Sin proveedor registrado").assertIsDisplayed()
        composeRule.onAllNodesWithText("prod_internal_secret_9911", substring = true).assertCountEquals(0)
        composeRule.onAllNodesWithText("ID:", substring = true).assertCountEquals(0)
    }

    @Test
    fun receptionsDeletionQueueBanner_sanitizesRawSqlPgrstErrors() {
        val rawOp = PendingSyncOp(
            operationId = "del_inv_test_1",
            invoiceId = "inv_test_1",
            itemId = "",
            opType = SyncOpType.DELETE_UNSTARTED_INVOICE,
            payloadJson = "{}",
            status = SyncOpStatus.FAILED,
            lastError = "Supabase HTTP 404 PGRST202 public.fn_delete_unstarted_invoice missing in schema cache",
        )

        composeRule.setContent {
            MatherramAppTheme(darkTheme = false) {
                ReceptionsScreen(
                    account = adminAccount(),
                    invoicesState = UiState.Success(emptyList<Invoice>()),
                    isOnline = true,
                    onOpenInvoice = {},
                    onOpenPdfImport = {},
                    onRetry = {},
                    pendingDeletionOps = listOf(rawOp),
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("receptions_deletion_queue_banner").assertIsDisplayed()
        composeRule.onAllNodesWithText("PGRST202", substring = true).assertCountEquals(0)
        composeRule.onAllNodesWithText("fn_delete_unstarted_invoice", substring = true).assertCountEquals(0)
        composeRule.onNodeWithText("Algunos elementos quedaron pendientes por actualizar en la nube.").assertIsDisplayed()

        val sanitizedSessionErr = sanitizeTechnicalErrorText(
            "SESSION_LOCK_CONFLICT: PostgreSQL error code 42501 on public.count_locks",
            "Esta partida está siendo contada en otro dispositivo.",
        )
        assertFalse(sanitizedSessionErr.contains("42501"))
        assertFalse(sanitizedSessionErr.contains("count_locks"))
    }
}
