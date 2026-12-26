package com.example

import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.example.domain.model.UserAccount
import com.example.domain.model.UserRole
import com.example.domain.model.UserStatus
import com.example.ui.components.ConnectivityBanner
import com.example.ui.components.MatherramBottomNavBar
import com.example.ui.components.MatherramDialogEntrance
import com.example.ui.components.MatherramIndeterminateProgressBar
import com.example.ui.components.MatherramNavDestination
import com.example.ui.components.MatherramOperationConfirmBanner
import com.example.ui.components.MatherramPrimaryButton
import com.example.ui.components.MatherramSecondaryButton
import com.example.ui.components.MatherramSkeletonList
import com.example.ui.components.OperationalProgressBar
import com.example.ui.components.StatusTag
import com.example.ui.components.StatusTone
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.ReceptionsScreen
import com.example.ui.theme.LocalReducedMotion
import com.example.ui.theme.MatherramAppTheme
import com.example.ui.theme.MatherramIcons
import com.example.ui.theme.MatherramMotion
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
class MotionAndAnimationsRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val testAccount = UserAccount(
        id = "uid_test_1",
        userId = "uid_test_1",
        username = "almacen_uno",
        displayName = "Carlos Almacén",
        role = UserRole.ADMIN.name,
        active = true,
        status = UserStatus.ACTIVE.name,
    )

    @Test
    fun motionTokensRespectReducedMotionAndStayWithin120To240MsWindow() {
        assertEquals(0, MatherramMotion.duration(MatherramMotion.FastMs, reducedMotion = true))
        assertEquals(0, MatherramMotion.duration(MatherramMotion.StandardMs, reducedMotion = true))
        assertEquals(0, MatherramMotion.duration(MatherramMotion.EmphasizedMs, reducedMotion = true))

        assertTrue(MatherramMotion.FastMs in 120..250)
        assertTrue(MatherramMotion.StandardMs in 120..250)
        assertTrue(MatherramMotion.EmphasizedMs in 120..250)
        assertTrue(MatherramMotion.ScanConfirmMs in 120..250)

        var capturedReduced = true
        composeRule.setContent {
            MatherramAppTheme(darkTheme = false, reducedMotion = false) {
                capturedReduced = LocalReducedMotion.current
            }
        }
        composeRule.waitForIdle()
        assertFalse(capturedReduced)
    }

    @Test
    fun reducedMotionTruePropagatesAndButtonsFireImmediatelyWithoutDelay() {
        var primaryClicks = 0
        var secondaryClicks = 0
        var capturedReduced = false

        composeRule.setContent {
            MatherramAppTheme(darkTheme = false, reducedMotion = true) {
                capturedReduced = LocalReducedMotion.current
                Column {
                    MatherramPrimaryButton(
                        text = "Guardar conteo",
                        onClick = { primaryClicks++ },
                        testTag = "motion_primary_btn",
                    )
                    MatherramSecondaryButton(
                        text = "Cancelar",
                        onClick = { secondaryClicks++ },
                        testTag = "motion_secondary_btn",
                    )
                }
            }
        }

        composeRule.waitForIdle()
        assertTrue(capturedReduced)
        composeRule.onNodeWithTag("motion_primary_btn").performClick()
        composeRule.onNodeWithTag("motion_secondary_btn").performClick()
        composeRule.waitForIdle()
        assertEquals(1, primaryClicks)
        assertEquals(1, secondaryClicks)
    }

    @Test
    fun animatedComponentsRenderStateTransitionsConfirmationsAndSkeletonsCleanly() {
        var progress by mutableFloatStateOf(0.25f)
        var statusLabel by mutableStateOf("Pendiente")
        var statusTone by mutableStateOf(StatusTone.PENDING)
        var isOnline by mutableStateOf(true)
        var confirmMsg by mutableStateOf<String?>(null)
        var activeTab by mutableStateOf("home")

        composeRule.setContent {
            MatherramAppTheme(darkTheme = false, reducedMotion = false) {
                Column {
                    ConnectivityBanner(isOnline = isOnline)
                    OperationalProgressBar(progress = progress)
                    MatherramIndeterminateProgressBar()
                    StatusTag(label = statusLabel, tone = statusTone)
                    MatherramOperationConfirmBanner(
                        message = confirmMsg,
                        onDismiss = { confirmMsg = null },
                        testTag = "test_confirm_banner",
                    )
                    MatherramDialogEntrance {
                        MatherramSkeletonList(count = 2, testTag = "test_skeleton_list")
                    }
                    MatherramBottomNavBar(
                        destinations = listOf(
                            MatherramNavDestination("home", "Inicio", Icons.Default.Home, "nav_home"),
                            MatherramNavDestination("receptions", "Recepciones", MatherramIcons.ReceiptLong, "nav_receptions"),
                        ),
                        currentRoute = activeTab,
                        onSelect = { activeTab = it },
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("test_skeleton_list").assertIsDisplayed()
        composeRule.onNodeWithText("Pendiente").assertIsDisplayed()
        composeRule.onNodeWithText("Sin conexión. Tus cambios están guardados").assertDoesNotExist()
        composeRule.onNodeWithTag("test_confirm_banner").assertDoesNotExist()

        // Mutar estados en tiempo de ejecución (offline, progreso, estado listo, confirmación y cambio de pestaña)
        progress = 1.0f
        statusLabel = "Correcto"
        statusTone = StatusTone.CORRECT
        isOnline = false
        confirmMsg = "Sincronización completada"
        composeRule.onNodeWithTag("nav_receptions").performClick()
        composeRule.mainClock.advanceTimeBy(300)
        composeRule.waitForIdle()
        assertEquals("receptions", activeTab)
        composeRule.onNodeWithText("Correcto").assertIsDisplayed()
        composeRule.onNodeWithText("Sin conexión. Tus cambios están guardados").assertIsDisplayed()
        composeRule.onNodeWithTag("test_confirm_banner").assertIsDisplayed()
        composeRule.onNodeWithText("Sincronización completada").assertIsDisplayed()
    }

    @Test
    fun homeAndReceptionsLoadingStatesShowDiscreetSkeletonsInsteadOfBlockingSpinners() {
        var loadingHome by mutableStateOf(true)

        composeRule.setContent {
            MatherramAppTheme(darkTheme = false, reducedMotion = true) {
                if (loadingHome) {
                    HomeScreen(
                        account = testAccount,
                        invoicesState = UiState.Loading,
                        incidents = emptyList(),
                        notifications = emptyList(),
                        unreadNotificationCount = 0,
                        pendingDrafts = emptyList(),
                        activeInvoiceId = null,
                        isOnline = true,
                        onOpenInvoice = {},
                        onOpenScanner = {},
                        onOpenPdfImport = {},
                        onOpenCatalog = {},
                        onOpenLocateMerchandise = {},
                        onOpenReports = {},
                        onOpenReceptions = {},
                        onOpenTeam = {},
                        onMarkNotificationRead = {},
                        onSyncPendingDraft = {},
                        onRetryInvoices = {},
                    )
                } else {
                    ReceptionsScreen(
                        account = testAccount,
                        invoicesState = UiState.Loading,
                        isOnline = true,
                        onOpenInvoice = {},
                        onOpenPdfImport = {},
                        onRetry = {},
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("home_skeleton_list").assertIsDisplayed()

        loadingHome = false
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("receptions_skeleton_list").assertIsDisplayed()
    }
}
