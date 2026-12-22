package com.example

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.example.data.remote.EmptyFolderCleanupResult
import com.example.data.remote.FolderCleanupItem
import com.example.data.remote.formatFriendlyDriveFolderName
import com.example.domain.model.Invoice
import com.example.domain.model.UserAccount
import com.example.domain.model.UserRole
import com.example.domain.model.UserStatus
import com.example.security.sanitizeTechnicalErrorText
import com.example.security.toUserFacingErrorMessage
import com.example.ui.screens.EmptyDriveFoldersPreviewDialog
import com.example.ui.screens.ReceptionsScreen
import com.example.ui.theme.MatherramAppTheme
import com.example.ui.viewmodel.DeletionFeedbackSummary
import com.example.ui.viewmodel.UiState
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
class UiRedesignAndFolderCleanupRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun sampleAccount(role: UserRole = UserRole.ADMIN) = UserAccount(
        userId = "uid_admin",
        username = "gustavo",
        displayName = "Gustavo",
        role = role.name,
        status = UserStatus.ACTIVE.name,
        active = true,
    )

    @Test
    fun formatFriendlyDriveFolderName_stripsTechnicalPathsAndInternalHashes() {
        assertEquals(
            "PRUEBA-DRIVE-001",
            formatFriendlyDriveFolderName("MATHERRAM/Facturas/2026/12_Diciembre/INVOICE DRAFT/PRUEBA-DRIVE-001_inv_7cb7e525465d4e34"),
        )
        assertEquals(
            "F-9021",
            formatFriendlyDriveFolderName("F-9021_rec_abcdef123456"),
        )
        assertEquals(
            "Evidencias Bodega",
            formatFriendlyDriveFolderName("Evidencias Bodega"),
        )
    }

    @Test
    fun errorSanitizer_neverLeaksRawJsSqlMigrationOrRpcErrorsToEmployees() {
        val rawJsToast = "adminClient.rpc(...).catch is not a function"
        val cleanJs = sanitizeTechnicalErrorText(rawJsToast, "No se pudo completar la operación en este momento.")
        assertEquals("No se pudo completar la operación en este momento.", cleanJs)
        assertFalse(cleanJs.contains("adminClient"))
        assertFalse(cleanJs.contains(".catch"))

        val rawPgrst = "Could not find the function public.fn_list_tasks_page in schema cache (PGRST202)"
        val cleanPgrst = sanitizeTechnicalErrorText(rawPgrst, "Servicio actualizándose.")
        assertEquals("Servicio actualizándose.", cleanPgrst)

        val rawMigration = "Falta migración 202612220001 en Supabase"
        val cleanMig = sanitizeTechnicalErrorText(rawMigration, "Servicio no disponible.")
        assertEquals("Servicio no disponible.", cleanMig)

        val offlineMsg = toUserFacingErrorMessage(
            IllegalStateException("Unable to resolve host api.example.com"),
            "No se pudo conectar.",
        )
        assertEquals("Sin conexión con el servidor. Los cambios se guardaron en este equipo.", offlineMsg)
    }

    @Test
    fun emptyFoldersPreviewDialog_showsCleanHierarchyNoRawPathsHidesZeroesAndConfirmsSelection() {
        var confirmedArg: Boolean? = null
        val preview = EmptyFolderCleanupResult(
            dryRun = true,
            scannedFolders = 5,
            emptyFoldersFound = 2,
            occupiedOrTrashedCount = 3,
            protectedCount = 0,
            recoveredOwnershipCount = 1,
            emptyFolderPaths = listOf(
                "MATHERRAM/Facturas/2026/12_Diciembre/INVOICE DRAFT/PRUEBA-DRIVE-001_inv_7cb7e525465d4e34",
                "MATHERRAM/Facturas/2026/12_Diciembre/INVOICE DRAFT/F-202_inv_abc123456789",
            ),
            emptyFolderItems = listOf(
                FolderCleanupItem(
                    id = "fld_1",
                    name = "PRUEBA-DRIVE-001",
                    path = "MATHERRAM/Facturas/2026/12_Diciembre/INVOICE DRAFT/PRUEBA-DRIVE-001_inv_7cb7e525465d4e34",
                ),
                FolderCleanupItem(
                    id = "fld_2",
                    name = "F-202",
                    path = "MATHERRAM/Facturas/2026/12_Diciembre/INVOICE DRAFT/F-202_inv_abc123456789",
                ),
            ),
            manualReviewCount = 1,
            manualReviewItems = listOf(
                FolderCleanupItem(
                    id = "fld_3",
                    name = "PRUEBA-DRIVE-001_inv_d0d04473f7a84a52",
                    reason = "No se pudo comprobar que esta carpeta pertenece a MATHERRAM.",
                    path = "MATHERRAM/Facturas/2026/12_Diciembre/INVOICE DRAFT/PRUEBA-DRIVE-001_inv_d0d04473f7a84a52",
                ),
            ),
        )

        composeRule.setContent {
            MatherramAppTheme(darkTheme = true) {
                EmptyDriveFoldersPreviewDialog(
                    folderPreview = preview,
                    isOnline = true,
                    isCleaningEmptyFolders = false,
                    onConfirmDelete = { confirmedArg = it },
                    onDismiss = {},
                )
            }
        }

        // Clean header, concise count, and zero raw Drive paths or internal _inv_ hashes
        composeRule.onNodeWithText("Carpetas vacías").assertIsDisplayed()
        composeRule.onNodeWithText("2 carpeta(s) lista(s) para eliminar").assertIsDisplayed()
        composeRule.onNodeWithText("Se conservarán las carpetas que contienen archivos.").assertIsDisplayed()
        composeRule.onNodeWithText("Se identificaron 1 carpeta(s) de MATHERRAM automáticamente.").assertIsDisplayed()
        composeRule.onAllNodesWithText("MATHERRAM/Facturas", substring = true).assertCountEquals(0)
        composeRule.onAllNodesWithText("_inv_", substring = true).assertCountEquals(0)
        composeRule.onAllNodesWithText("Protegidas (raíz", substring = true).assertCountEquals(0)

        // Collapsible folder list initially collapsed, then reveals friendly names when clicked
        composeRule.onNodeWithTag("empty_folders_toggle_list").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("PRUEBA-DRIVE-001").assertIsDisplayed()
        composeRule.onNodeWithText("F-202").assertIsDisplayed()

        // Manual review card shows friendly name & plain reason
        composeRule.onNodeWithTag("empty_folders_manual_review_card").assertIsDisplayed()
        composeRule.onNodeWithText("1 carpeta(s) requieren revisión").assertIsDisplayed()
        composeRule.onNodeWithText("• PRUEBA-DRIVE-001").assertIsDisplayed()
        composeRule.onNodeWithText("No se pudo comprobar que esta carpeta pertenece a MATHERRAM.").assertIsDisplayed()

        // Confirm button disabled until checkbox is checked
        composeRule.onNodeWithTag("confirm_recover_empty_folders_button").assertIsNotEnabled()
        composeRule.onNodeWithTag("empty_folder_delete_confirm_checkbox").performClick()
        composeRule.onNodeWithTag("confirm_recover_empty_folders_button").assertIsEnabled().performClick()
        assertEquals(true, confirmedArg)
    }

    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h640dp-mdpi")
    fun emptyFoldersPreviewDialog_zeroCleanableAndTwoManualReview_rendersClearlyOnNarrowPhone() {
        val preview = EmptyFolderCleanupResult(
            dryRun = true,
            scannedFolders = 2,
            emptyFoldersFound = 0,
            manualReviewCount = 2,
            manualReviewItems = listOf(
                FolderCleanupItem(
                    id = "fld_a",
                    name = "PRUEBA-DRIVE-001",
                    reason = "No se pudo comprobar que esta carpeta pertenece a MATHERRAM.",
                ),
                FolderCleanupItem(
                    id = "fld_b",
                    name = "F-COMPARTIDA",
                    reason = "Carpeta compartida o sin propiedad exclusiva.",
                ),
            ),
        )

        composeRule.setContent {
            MatherramAppTheme(darkTheme = false) {
                EmptyDriveFoldersPreviewDialog(
                    folderPreview = preview,
                    isOnline = true,
                    isCleaningEmptyFolders = false,
                    onConfirmDelete = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText("No hay carpetas vacías listas para eliminar.").assertIsDisplayed()
        composeRule.onNodeWithText("2 carpeta(s) requieren revisión").assertIsDisplayed()
        composeRule.onNodeWithText("• F-COMPARTIDA").assertIsDisplayed()
        composeRule.onNodeWithText("Carpeta compartida o sin propiedad exclusiva.").assertIsDisplayed()
        composeRule.onNodeWithTag("confirm_recover_empty_folders_button").assertIsNotEnabled()
    }

    @Test
    @Config(sdk = [36], qualifiers = "w840dp-h900dp-xhdpi")
    fun receptionsDeletionBanner_showsCleanNonTechnicalSummaryHidesZeroesAndExpandsFolders() {
        val summary = DeletionFeedbackSummary(
            folio = "PRUEBA-DRIVE-001",
            driveFilesDeleted = 2,
            pendingQueueCount = 0,
            physicalDeletionComplete = true,
            foldersDeleted = 1,
            pendingFolderQueueCount = 0,
            foldersPendingReview = 1,
            deletedFolderNames = listOf("PRUEBA-DRIVE-001"),
            manualReviewFolders = listOf(
                FolderCleanupItem(
                    id = "fld_2",
                    name = "PRUEBA-DRIVE-002",
                    reason = "No se pudo comprobar que esta carpeta pertenece a MATHERRAM.",
                ),
            ),
        )

        composeRule.setContent {
            MatherramAppTheme(darkTheme = false) {
                ReceptionsScreen(
                    account = sampleAccount(),
                    invoicesState = UiState.Success(emptyList<Invoice>()),
                    isOnline = true,
                    onOpenInvoice = {},
                    onOpenPdfImport = {},
                    onRetry = {},
                    lastDeletionSummary = summary,
                    onDismissDeletionSummary = {},
                )
            }
        }

        composeRule.onNodeWithTag("receptions_deletion_result_banner").assertIsDisplayed()
        composeRule.onNodeWithText("PRUEBA-DRIVE-001 · Eliminación completada", substring = false).assertIsDisplayed()
        composeRule.onNodeWithText("2 archivo(s) eliminado(s) · 1 carpeta(s) eliminada(s) · 1 en revisión", substring = false).assertIsDisplayed()
        // Zero technical jargon
        composeRule.onAllNodesWithText("Borrado físico", substring = true).assertCountEquals(0)
        composeRule.onAllNodesWithText("cola", substring = true, ignoreCase = true).assertCountEquals(0)

        // Expand collapsible folder details
        composeRule.onNodeWithTag("deletion_banner_toggle_folders").performClick()
        composeRule.onNodeWithText("Eliminada: PRUEBA-DRIVE-001").assertIsDisplayed()
        composeRule.onNodeWithText("En revisión (PRUEBA-DRIVE-002): No se pudo comprobar que esta carpeta pertenece a MATHERRAM.").assertIsDisplayed()
    }
}
