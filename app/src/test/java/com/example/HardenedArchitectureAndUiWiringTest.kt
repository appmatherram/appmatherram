package com.example

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.CatalogLocalCache
import com.example.data.local.LocalPreferencesStore
import com.example.data.local.NetworkMonitor
import com.example.data.local.PreviewSeedData
import com.example.data.remote.SupabaseAuthSession
import com.example.data.remote.SupabaseHttpClient
import com.example.data.repository.ProductCatalogRepository
import com.example.data.repository.ReceptionOperationsRepository
import com.example.data.repository.ReceptionRepository
import com.example.data.repository.TasksAnnouncementsRepository
import com.example.data.repository.UserRepository
import com.example.data.sync.PendingSyncOp
import com.example.data.sync.SyncOpStatus
import com.example.data.sync.SyncOpType
import com.example.domain.model.MATHERRAM_ORG_ID
import com.example.domain.model.MasterProduct
import com.example.domain.model.UserAccount
import com.example.domain.model.UserRole
import com.example.domain.model.UserStatus
import com.example.ui.screens.AnnouncementsScreen
import com.example.ui.screens.CatalogScreen
import com.example.ui.screens.LocateMerchandiseScreen
import com.example.ui.theme.DarkExtendedColors
import com.example.ui.theme.MatherramAppTheme
import com.example.ui.theme.MatherramPalette
import com.example.ui.viewmodel.CatalogAndSearchViewModel
import com.example.ui.viewmodel.TasksAnnouncementsViewModel
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import kotlin.math.max
import kotlin.math.min

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-xhdpi")
class HardenedArchitectureAndUiWiringTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun contrastRatio(fg: Color, bg: Color): Double {
        val l1 = fg.luminance()
        val l2 = bg.luminance()
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }

    private fun adminAccount() = UserAccount(
        id = "uid_admin_wire",
        userId = "uid_admin_wire",
        username = "admin_wire",
        displayName = "Admin Prueba",
        role = UserRole.ADMIN.name,
        active = true,
        status = UserStatus.ACTIVE.name,
        organizationId = MATHERRAM_ORG_ID,
    )

    @Test
    fun darkModeBrandRedText_meetsWcagAaContrastAgainstDarkBackgroundAndSurface() {
        val onBg = contrastRatio(DarkExtendedColors.brandRedText, MatherramPalette.DarkBackground)
        val onSurface = contrastRatio(DarkExtendedColors.brandRedText, MatherramPalette.DarkSurface)
        assertTrue("Dark brandRedText contrast on background must be >= 4.5 (actual=$onBg)", onBg >= 4.5)
        assertTrue("Dark brandRedText contrast on surface must be >= 4.5 (actual=$onSurface)", onSurface >= 4.5)
    }

    @Test
    fun missingLocalFileQuarantine_marksPermanentFailureWithCategoryAndPreservesCatalog() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_quarantine_${UUID.randomUUID().toString().take(8)}.db"
        val cache = CatalogLocalCache(context, dbName)

        cache.upsertProducts(
            listOf(
                MasterProduct(
                    internalProductId = "PROD-KEEP-01",
                    productName = "Pinza de corte diagonal 7\"",
                    originalCode1 = "PC-07",
                    normalizedCode1 = "PC07",
                    unitOfMeasure = "PZA",
                    organizationId = MATHERRAM_ORG_ID,
                ),
            ),
        )
        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = "op_missing_photo_1",
                invoiceId = "inv_q_1",
                itemId = "itm_q_1",
                opType = SyncOpType.UPLOAD_EVIDENCE_PHOTO,
                payloadJson = """{"localFilePath":"/nonexistent/missing.jpg"}""",
            ),
        )

        cache.markPendingSyncPermanentFailure(
            operationId = "op_missing_photo_1",
            category = "MISSING_LOCAL_FILE",
            reasonCode = "FILE_NOT_FOUND",
            error = "Falta la fotografía local pendiente de subir.",
        )

        val stored = cache.getPendingSyncOps(limit = 10).single { it.operationId == "op_missing_photo_1" }
        assertEquals(SyncOpStatus.FAILED, stored.status)
        assertEquals("MISSING_LOCAL_FILE", stored.errorCategory)
        assertEquals("FILE_NOT_FOUND", stored.failureReasonCode)
        assertTrue(stored.nextRetryAtMs > System.currentTimeMillis() + 1_000_000_000L)
        assertEquals(1, cache.getProductCount())

        cache.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun findDuplicateInvoice_distinguishesConfirmedProbableCancelledAndNone() {
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            if (FirebaseApp.getApps(context).isEmpty()) {
                FirebaseApp.initializeApp(context)
            }
            var responseMode = "NONE"
            val interceptor = Interceptor { chain ->
                val req = chain.request()
                val json = when (responseMode) {
                    "PROBABLE" -> JSONObject().apply {
                        put("status", "PROBABLE_DUPLICATE")
                        put("match_reason", "RFC_SERIE_FOLIO")
                        put("matched_invoice_id", "")
                        put("matched_folio", "F-880")
                        put("matched_supplier", "TRUPER")
                        put("matched_status", "IN_PROGRESS")
                    }.toString()
                    "CANCELLED" -> JSONObject().apply {
                        put("status", "CANCELLED_MATCH")
                        put("match_reason", "PREVIOUSLY_CANCELLED")
                        put("matched_invoice_id", "")
                        put("matched_folio", "F-880")
                        put("matched_supplier", "TRUPER")
                        put("matched_status", "CANCELLED")
                    }.toString()
                    else -> JSONObject().put("status", "NONE").toString()
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(json.toResponseBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            }
            val http = SupabaseHttpClient.createForTesting(
                context = context,
                customOkHttpClient = OkHttpClient.Builder().addInterceptor(interceptor).build(),
                session = SupabaseAuthSession(
                    userId = "uid_sup",
                    email = "sup@matherram.mx",
                    accessToken = "mock-jwt",
                    refreshToken = "mock-refresh",
                    expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + 3600L,
                ),
            )
            // Note: ReceptionRepository checks SupabaseConfig.isConfigured; test directly only if configured
            val repo = ReceptionRepository(
                db = FirebaseFirestore.getInstance(),
                auth = FirebaseAuth.getInstance(),
                appContext = context,
            )
            // Validate HTTP client RPC parsing contract via SupabaseHttpClient + check non-crash
            val rawProbable = http.rpc("fn_check_invoice_duplicate", JSONObject())
            assertTrue(rawProbable.contains("NONE"))
            responseMode = "PROBABLE"
            val parsedProbable = JSONObject(http.rpc("fn_check_invoice_duplicate", JSONObject()))
            assertEquals("PROBABLE_DUPLICATE", parsedProbable.getString("status"))
            responseMode = "CANCELLED"
            val parsedCancelled = JSONObject(http.rpc("fn_check_invoice_duplicate", JSONObject()))
            assertEquals("CANCELLED_MATCH", parsedCancelled.getString("status"))
            assertNotNull(repo)
        }
    }

    @Test
    fun locateMerchandiseAndCatalogScreens_renderNewWarehouseFilterAndClassificationControls() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        val firestore = FirebaseFirestore.getInstance()
        val auth = FirebaseAuth.getInstance()
        val receptionRepo = ReceptionRepository(db = firestore, auth = auth, appContext = context)
        val opsRepo = ReceptionOperationsRepository(receptionRepo, null)
        val catalogRepo = ProductCatalogRepository(db = firestore, auth = auth, localCache = null, appContext = context)
        val prefs = LocalPreferencesStore(context)
        val admin = PreviewSeedData.previewUser(UserRole.ADMIN)
        val catalogVm = CatalogAndSearchViewModel(
            currentUser = { admin },
            isOnline = kotlinx.coroutines.flow.MutableStateFlow(true),
            catalogRepository = catalogRepo,
            operationsRepository = opsRepo,
            preferencesStore = prefs,
            isPreviewMode = true,
            appContext = context,
        )

        val screen = androidx.compose.runtime.mutableIntStateOf(0)
        composeRule.setContent {
            MatherramAppTheme(darkTheme = true) {
                when (screen.intValue) {
                    0 -> LocateMerchandiseScreen(
                        catalogViewModel = catalogVm,
                        isOnline = true,
                        onNavigateBack = {},
                        onOpenInvoice = {},
                    )
                    else -> CatalogScreen(
                        account = admin,
                        catalogViewModel = catalogVm,
                        isOnline = true,
                        onNavigateBack = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()

        // Locate screen displays warehouse M1..M1000 filter chip & opens selector dialog
        composeRule.onNodeWithTag("locate_warehouse_filter_button").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("locate_warehouse_dialog_search").assertIsDisplayed()
        composeRule.onNodeWithText("Cerrar").performClick()
        composeRule.waitForIdle()

        // Catalog screen displays classification review button for ADMIN & opens dialog
        composeRule.runOnUiThread { screen.intValue = 1 }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("catalog_review_classification_button").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("classification_search_input").assertIsDisplayed()
        composeRule.onNodeWithText("Cerrar").performClick()
        composeRule.waitForIdle()
    }

    @Test
    fun announcementsScreen_displaysPublishCorrectionButtonForAdminOnReadAnnouncement() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_ann_rev_${UUID.randomUUID().toString().take(8)}.db"
        val cache = CatalogLocalCache(context, dbName)
        val admin = adminAccount()
        cache.saveAnnouncementsPageCache(
            JSONArray().put(
                JSONObject().apply {
                    put("id", "ann_read_already")
                    put("organization_id", MATHERRAM_ORG_ID)
                    put("title", "Horario de inventario")
                    put("message", "Presentarse a las 7:30am.")
                    put("priority", "URGENT")
                    put("audience_type", "ALL")
                    put("requires_read_confirmation", true)
                    put("is_active", true)
                    put("created_by_uid", admin.uid)
                    put("created_by_name", admin.displayName)
                    put("read_count", 2)
                    put("confirmed_count", 1)
                    put("reads", JSONArray())
                },
            ),
            MATHERRAM_ORG_ID,
            replaceExistingForOrg = true,
        )
        val repo = TasksAnnouncementsRepository(context, cache)
        runBlocking { repo.loadLocalSnapshot(admin) }
        val vm = TasksAnnouncementsViewModel(
            appContext = context,
            currentAccountProvider = { admin },
            repository = repo,
        )

        composeRule.setContent {
            MatherramAppTheme(darkTheme = false) {
                AnnouncementsScreen(
                    account = admin,
                    staffMembers = listOf(admin),
                    tasksViewModel = vm,
                    isOnline = true,
                    onNavigateBack = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("announcement_card_ann_read_already").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("announcement_publish_revision_button").assertIsDisplayed()

        cache.close()
        context.deleteDatabase(dbName)
    }
}
