package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.data.export.ReportExporter
import com.example.data.import.LocalInvoiceExtractor
import com.example.data.local.LocalPreferencesStore
import com.example.data.local.NetworkMonitor
import com.example.data.local.PreviewSeedData
import com.example.data.repository.ProductCatalogRepository
import com.example.data.repository.ReceptionOperationsRepository
import com.example.data.repository.ReceptionRepository
import com.example.data.repository.UserRepository
import com.example.domain.model.UserRole
import com.example.ui.theme.MatherramAppTheme
import com.example.ui.viewmodel.CatalogAndSearchViewModel
import com.example.ui.viewmodel.MainViewModel
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-xhdpi")
class BottomNavigationRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun bottomNavigationButtonsSwitchAllTabsAndReturnHomeRepeatedly() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        val firestore = FirebaseFirestore.getInstance()
        val auth = FirebaseAuth.getInstance()
        val prefs = LocalPreferencesStore(context)
        val receptionRepo = ReceptionRepository(db = firestore, auth = auth, appContext = context)
        val opsRepo = ReceptionOperationsRepository(receptionRepo, null)
        val catalogRepo = ProductCatalogRepository(db = firestore, auth = auth, localCache = null, appContext = context)

        val account = PreviewSeedData.previewUser(UserRole.ADMIN)
        val mainViewModel = MainViewModel(
            currentUserId = account.userId,
            userRepository = UserRepository(firestore, auth, context),
            receptionRepository = receptionRepo,
            operationsRepository = opsRepo,
            catalogRepository = catalogRepo,
            pdfExtractor = LocalInvoiceExtractor(context),
            reportExporter = ReportExporter(context),
            preferencesStore = prefs,
            networkMonitor = NetworkMonitor(context),
            isPreviewMode = true,
            appContext = context,
        )
        val catalogViewModel = CatalogAndSearchViewModel(
            currentUser = { account },
            isOnline = mainViewModel.isOnline,
            catalogRepository = catalogRepo,
            operationsRepository = opsRepo,
            preferencesStore = prefs,
            isPreviewMode = true,
            appContext = context,
        )

        composeRule.setContent {
            MatherramAppTheme(darkTheme = false) {
                OperationalWorkspaceScaffold(
                    account = account,
                    viewModel = mainViewModel,
                    catalogViewModel = catalogViewModel,
                    onSignOut = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("nav_home").assertIsSelected()
        composeRule.onNodeWithTag("home_import_pdf_button").assertIsDisplayed()

        // Navigate Home -> Receptions -> Home
        composeRule.onNodeWithTag("nav_receptions").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("nav_receptions").assertIsSelected()
        composeRule.onNodeWithTag("nav_home").assertIsNotSelected()
        composeRule.onNodeWithTag("receptions_search_input").assertIsDisplayed()

        composeRule.onNodeWithTag("nav_home").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("nav_home").assertIsSelected()
        composeRule.onNodeWithTag("home_import_pdf_button").assertIsDisplayed()

        // Navigate Home -> Scanner -> Reports -> Account -> Home
        composeRule.onNodeWithTag("nav_scanner").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("nav_scanner").assertIsSelected()
        composeRule.onNodeWithTag("scanner_select_invoice_button").assertIsDisplayed()

        composeRule.onNodeWithTag("nav_reports").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("nav_reports").assertIsSelected()
        composeRule.onNodeWithText("Resumen general").assertIsDisplayed()

        composeRule.onNodeWithTag("nav_account").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("nav_account").assertIsSelected()
        composeRule.onNodeWithTag("sign_out_button").assertIsDisplayed()

        composeRule.onNodeWithTag("nav_home").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("nav_home").assertIsSelected()
        composeRule.onNodeWithTag("home_import_pdf_button").assertIsDisplayed()

        // Revisit tabs and sub-screen then return via bottom nav
        composeRule.onNodeWithTag("home_catalog_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("top_bar_back_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("home_import_pdf_button").assertIsDisplayed()

        composeRule.onNodeWithTag("nav_reports").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Resumen general").assertIsDisplayed()

        composeRule.onNodeWithTag("nav_receptions").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("receptions_search_input").assertIsDisplayed()

        composeRule.onNodeWithTag("nav_home").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("home_import_pdf_button").assertIsDisplayed()
    }
}
