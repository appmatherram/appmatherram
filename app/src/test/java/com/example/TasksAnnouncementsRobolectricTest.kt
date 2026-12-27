package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.CatalogLocalCache
import com.example.data.remote.SupabaseAuthSession
import com.example.data.remote.SupabaseHttpClient
import com.example.data.repository.TasksAnnouncementsRepository
import com.example.data.sync.PendingSyncOp
import com.example.data.sync.SyncOpStatus
import com.example.data.sync.SyncOpType
import com.example.domain.model.AnnouncementAudience
import com.example.domain.model.AnnouncementPriority
import com.example.domain.model.InternalInboxBadges
import com.example.domain.model.Invoice
import com.example.domain.model.MATHERRAM_ORG_ID
import com.example.domain.model.MasterProduct
import com.example.domain.model.TaskAssignmentStatus
import com.example.domain.model.TaskPriority
import com.example.domain.model.UserAccount
import com.example.domain.model.UserRole
import com.example.domain.model.UserStatus
import com.example.ui.screens.AnnouncementsScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.TasksScreen
import com.example.ui.theme.MatherramAppTheme
import com.example.ui.viewmodel.TasksAnnouncementsViewModel
import com.example.ui.viewmodel.UiState
import kotlinx.coroutines.runBlocking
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
class TasksAnnouncementsRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val adminUser = UserAccount(
        id = "uid_admin_1",
        userId = "uid_admin_1",
        username = "admin_jefe",
        displayName = "Administrador",
        role = UserRole.ADMIN.name,
        active = true,
        status = UserStatus.ACTIVE.name,
        organizationId = MATHERRAM_ORG_ID,
    )

    private val emp1 = UserAccount(
        id = "uid_emp_1",
        userId = "uid_emp_1",
        username = "ana_bodega",
        displayName = "Ana Bodega",
        role = UserRole.EMPLOYEE.name,
        active = true,
        status = UserStatus.ACTIVE.name,
        organizationId = MATHERRAM_ORG_ID,
    )

    private val emp2 = UserAccount(
        id = "uid_emp_2",
        userId = "uid_emp_2",
        username = "luis_piso",
        displayName = "Luis Piso",
        role = UserRole.EMPLOYEE.name,
        active = true,
        status = UserStatus.ACTIVE.name,
        organizationId = MATHERRAM_ORG_ID,
    )

    private fun seedTasksAndAnnouncements(cache: CatalogLocalCache) {
        val tasksArr = JSONArray().put(
            JSONObject().apply {
                put("id", "tsk_01")
                put("organization_id", MATHERRAM_ORG_ID)
                put("title", "Contar tarima de llaves")
                put("description", "Revisar estante M12 y tomar foto")
                put("priority", "HIGH")
                put("status", "ACTIVE")
                put("requires_photo_evidence", true)
                put("created_by_uid", adminUser.uid)
                put("created_by_name", adminUser.displayName)
                put("version", 1)
                put(
                    "assignments",
                    JSONArray()
                        .put(
                            JSONObject().apply {
                                put("id", "tsa_emp1")
                                put("task_id", "tsk_01")
                                put("assignee_uid", emp1.uid)
                                put("assignee_name", emp1.displayName)
                                put("status", "PENDING")
                                put("version", 1)
                                put("evidences", JSONArray())
                            },
                        )
                        .put(
                            JSONObject().apply {
                                put("id", "tsa_emp2")
                                put("task_id", "tsk_01")
                                put("assignee_uid", emp2.uid)
                                put("assignee_name", emp2.displayName)
                                put("status", "SUBMITTED")
                                put("version", 2)
                                put("evidences", JSONArray())
                            },
                        ),
                )
                put("events", JSONArray())
            },
        )
        cache.saveTasksPageCache(tasksArr, MATHERRAM_ORG_ID, replaceExistingForOrg = true)

        val annArr = JSONArray()
            .put(
                JSONObject().apply {
                    put("id", "ann_unread_1")
                    put("organization_id", MATHERRAM_ORG_ID)
                    put("title", "Inventario viernes 8am")
                    put("message", "Todos llegan puntual al área de recepción.")
                    put("priority", "IMPORTANT")
                    put("audience_type", "ALL")
                    put("requires_read_confirmation", true)
                    put("is_active", true)
                    put("created_by_uid", adminUser.uid)
                    put("created_by_name", adminUser.displayName)
                    put("read_count", 0)
                    put("reads", JSONArray())
                },
            )
            .put(
                JSONObject().apply {
                    put("id", "ann_read_locked")
                    put("organization_id", MATHERRAM_ORG_ID)
                    put("title", "Uso obligatorio de faja")
                    put("message", "Usar faja en maniobras pesadas.")
                    put("priority", "NORMAL")
                    put("audience_type", "ALL")
                    put("requires_read_confirmation", false)
                    put("is_active", true)
                    put("created_by_uid", adminUser.uid)
                    put("created_by_name", adminUser.displayName)
                    put("read_count", 1)
                    put(
                        "reads",
                        JSONArray().put(
                            JSONObject().apply {
                                put("user_id", emp1.uid)
                                put("user_name", emp1.displayName)
                                put("read_at", "2026-12-22T09:00:00Z")
                            },
                        ),
                    )
                },
            )
        cache.saveAnnouncementsPageCache(annArr, MATHERRAM_ORG_ID, replaceExistingForOrg = true)
        cache.saveInboxBadges(emp1.uid, InternalInboxBadges(pendingTasks = 1, reviewTasks = 0, unreadAnnouncements = 1))
    }

    @Test
    fun sqliteCachePreservesCatalogAndAppliesOfflineTaskAndAnnouncementOverlays() {
        runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_tasks_cache_${UUID.randomUUID().toString().take(8)}.db"
        val cache = CatalogLocalCache(context, dbName)

        // Preserva productos del catálogo existente
        cache.upsertProducts(
            listOf(
                MasterProduct(
                    internalProductId = "PROD-16K-01",
                    productName = "Cemento Gris 50kg",
                    originalCode1 = "CEM50",
                    normalizedCode1 = "CEM50",
                    unitOfMeasure = "BTO",
                    organizationId = MATHERRAM_ORG_ID,
                ),
            ),
        )
        seedTasksAndAnnouncements(cache)

        // Encola inicio offline de tsa_emp1 y lectura offline de ann_unread_1 con propietario explícito
        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = "op_start_1",
                invoiceId = "tsk_01",
                itemId = "tsa_emp1",
                opType = SyncOpType.TASK_START,
                payloadJson = JSONObject().put("comment", "Iniciando conteo").toString(),
                status = SyncOpStatus.PENDING,
                ownerUid = emp1.uid,
                organizationId = MATHERRAM_ORG_ID,
            ),
        )
        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = "op_ann_read_1",
                invoiceId = "ann_unread_1",
                itemId = emp1.uid,
                opType = SyncOpType.ANNOUNCEMENT_READ,
                payloadJson = JSONObject().put("confirm", true).toString(),
                status = SyncOpStatus.PENDING,
                ownerUid = emp1.uid,
                organizationId = MATHERRAM_ORG_ID,
            ),
        )

        val tasks = cache.getCachedTasks(MATHERRAM_ORG_ID, userId = emp1.uid)
        assertEquals(1, tasks.size)
        val emp1Asg = tasks.first().assignmentForUser(emp1.uid)!!
        assertEquals(TaskAssignmentStatus.IN_PROGRESS, emp1Asg.status)
        assertEquals("Iniciando conteo", emp1Asg.employeeComment)
        assertEquals("PENDING", emp1Asg.localSyncBadge.name)

        val anns = cache.getCachedAnnouncements(MATHERRAM_ORG_ID, userId = emp1.uid)
        assertEquals(2, anns.size)
        val unreadAnn = anns.first { it.id == "ann_unread_1" }
        assertTrue(unreadAnn.isReadByCurrentUser)
        assertTrue(unreadAnn.isConfirmedByCurrentUser)
        val lockedAnn = anns.first { it.id == "ann_read_locked" }
        assertFalse("Comunicado ya leído no permite edición silenciosa", lockedAnn.canAdminEdit)

        // Catálogo maestro intacto
        assertEquals(1, cache.getProductCount())
        cache.close()
        context.deleteDatabase(dbName)
        }
    }

    @Test
    fun repositoryEnforcesPermissionGuardsAcrossRolesAndOwnership() {
        runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_tasks_perm_${UUID.randomUUID().toString().take(8)}.db"
        val cache = CatalogLocalCache(context, dbName)
        seedTasksAndAnnouncements(cache)
        val repo = TasksAnnouncementsRepository(context, cache)
        repo.loadLocalSnapshot(emp1)
        val task = repo.tasks.value.first()
        val lockedAnn = repo.announcements.value.first { it.id == "ann_read_locked" }

        // 1. Empleado no puede crear tarea
        val empCreate = repo.createTask(emp1, "Nueva tarea", "", TaskPriority.NORMAL, false, null, listOf(emp2.uid))
        assertTrue(empCreate.isFailure)

        // 2. Empleado no puede aprobar entrega
        val empReview = repo.reviewTaskAssignment(emp1, "tsa_emp2", emp2.uid, approve = true, comment = "ok", expectedVersion = 2)
        assertTrue(empReview.isFailure)

        // 3. Admin no puede autoaprobar su propia entrega
        val selfReview = repo.reviewTaskAssignment(adminUser, "tsa_self", adminUser.uid, approve = true, comment = "ok", expectedVersion = 1)
        assertTrue(selfReview.isFailure)

        // 4. Empleado no puede modificar tarea de compañero
        val peerMod = repo.employeeUpdateAssignment(emp1, task, "tsa_emp2", TaskAssignmentStatus.SUBMITTED, "listo", 2)
        assertTrue(peerMod.isFailure)

        // 5. No se puede editar silenciosamente comunicado ya leído
        val silentEdit = repo.updateAnnouncement(adminUser, lockedAnn, "Otro título", "Otro mensaje", AnnouncementPriority.NORMAL, false)
        assertTrue(silentEdit.isFailure)

        // 6. Empleado no puede crear comunicados
        val empAnn = repo.createAnnouncement(emp1, "Aviso", "Mensaje", AnnouncementPriority.NORMAL, AnnouncementAudience.ALL, false, emptyList())
        assertTrue(empAnn.isFailure)

        cache.close()
        context.deleteDatabase(dbName)
        }
    }

    @Test
    fun repositoryHandlesMissingPgrst202SchemaGracefullyAndRecoversOnForceProbe() {
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val dbName = "test_pgrst202_${UUID.randomUUID().toString().take(8)}.db"
            val cache = CatalogLocalCache(context, dbName)
            seedTasksAndAnnouncements(cache)

            var callCount = 0
            var serveDeployedSchema = false
            val mockOkHttp = okhttp3.OkHttpClient.Builder()
                .addInterceptor { chain ->
                    callCount += 1
                    val media = okhttp3.MediaType.Companion.run { "application/json".toMediaType() }
                    val req = chain.request()
                    val (code, msg, jsonBody) = if (!serveDeployedSchema) {
                        Triple(
                            404,
                            "Not Found",
                            """{"code":"PGRST202","details":"Searched for the function public.fn_get_internal_inbox_badges","message":"Could not find the function public.fn_get_internal_inbox_badges without parameters in the schema cache"}""",
                        )
                    } else {
                        Triple(
                            200,
                            "OK",
                            """{"pending_tasks":3,"review_tasks":1,"unread_announcements":2}""",
                        )
                    }
                    val rb = okhttp3.ResponseBody.Companion.run { jsonBody.toResponseBody(media) }
                    okhttp3.Response.Builder()
                        .request(req)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(code)
                        .message(msg)
                        .body(rb)
                        .build()
                }
                .build()

            val http = SupabaseHttpClient.createForTesting(
                context = context,
                customOkHttpClient = mockOkHttp,
                session = SupabaseAuthSession(
                    userId = emp1.uid,
                    email = "ana@matherram.mx",
                    accessToken = "test-jwt",
                    refreshToken = "test-refresh",
                    expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + 3600L,
                ),
            )
            val repo = TasksAnnouncementsRepository(context, cache, httpClientOverride = http)

            // 1. Primera consulta detecta PGRST202 -> activa modo local sin fallar
            val badgesRes = repo.refreshInboxBadges(emp1)
            assertTrue(badgesRes.isSuccess)
            assertTrue(repo.backendMigrationPending.value)
            assertEquals(1, callCount)

            // 2. Consultas automáticas subsecuentes no saturan PostgREST (circuit-breaker activo)
            val tasksRes = repo.refreshTasks(emp1)
            val annRes = repo.refreshAnnouncements(emp1)
            assertTrue(tasksRes.isSuccess)
            assertTrue(annRes.isSuccess)
            assertEquals(1, tasksRes.getOrThrow().size)
            assertEquals(2, annRes.getOrThrow().size)
            assertEquals("No debe repetir llamadas HTTP mientras backendMigrationPending = true", 1, callCount)

            // 3. Cuando el backend ya tiene la migración y el usuario fuerza recarga, se recupera limpio
            serveDeployedSchema = true
            val recovered = repo.refreshInboxBadges(emp1, forceProbe = true)
            assertTrue(recovered.isSuccess)
            assertFalse(repo.backendMigrationPending.value)
            assertEquals(3, recovered.getOrThrow().pendingTasks)
            assertEquals(2, recovered.getOrThrow().unreadAnnouncements)
            assertEquals(2, callCount)

            cache.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun homeAndTasksAndAnnouncementsScreensRenderBadgesAndRoleControls() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_ui_${UUID.randomUUID().toString().take(8)}.db"
        val cache = CatalogLocalCache(context, dbName)
        seedTasksAndAnnouncements(cache)
        val repo = TasksAnnouncementsRepository(context, cache)
        runBlocking { repo.loadLocalSnapshot(adminUser) }
        val vm = TasksAnnouncementsViewModel(
            appContext = context,
            currentAccountProvider = { emp1 },
            repository = repo,
        )
        val activeScreen = androidx.compose.runtime.mutableIntStateOf(0)

        composeRule.setContent {
            MatherramAppTheme(darkTheme = false) {
                when (activeScreen.intValue) {
                    0 -> HomeScreen(
                        account = emp1,
                        invoicesState = UiState.Success(emptyList<Invoice>()),
                        incidents = emptyList(),
                        notifications = emptyList(),
                        unreadNotificationCount = 0,
                        pendingDrafts = emptyList(),
                        activeInvoiceId = null,
                        isOnline = false,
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
                        inboxBadges = InternalInboxBadges(pendingTasks = 2, reviewTasks = 0, unreadAnnouncements = 1),
                        onOpenTasks = {},
                        onOpenAnnouncements = {},
                    )
                    1 -> TasksScreen(
                        account = adminUser,
                        staffMembers = listOf(adminUser, emp1, emp2),
                        tasksViewModel = vm,
                        isOnline = true,
                        onNavigateBack = {},
                    )
                    else -> AnnouncementsScreen(
                        account = emp1,
                        staffMembers = listOf(adminUser, emp1, emp2),
                        tasksViewModel = vm,
                        isOnline = false,
                        onNavigateBack = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("home_inbox_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("home_tasks_button").assertIsDisplayed()
        composeRule.onNodeWithTag("home_announcements_button").assertIsDisplayed()
        composeRule.onNodeWithText("2 pendiente(s)").assertIsDisplayed()
        composeRule.onNodeWithText("1 sin leer").assertIsDisplayed()

        // Admin en TasksScreen ve progreso grupal y botón crear
        composeRule.runOnUiThread { activeScreen.intValue = 1 }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tasks_create_button").assertIsDisplayed()
        composeRule.onNodeWithTag("task_card_tsk_01").assertIsDisplayed()
        composeRule.onNodeWithText("1/2 listo(s)").assertIsDisplayed()
        composeRule.onNodeWithText("Listo: Luis · Pendiente: Ana").assertIsDisplayed()

        // Comunicados muestra indicador de no leídos para empleado
        composeRule.runOnUiThread { activeScreen.intValue = 2 }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("announcement_card_ann_unread_1").assertIsDisplayed()
        composeRule.onNodeWithTag("announcement_card_ann_read_locked").assertIsDisplayed()

        cache.close()
        context.deleteDatabase(dbName)
    }
}
