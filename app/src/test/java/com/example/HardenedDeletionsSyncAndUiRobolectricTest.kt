package com.example

import android.content.Context
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.CatalogLocalCache
import com.example.data.remote.GoogleDriveEdgeClient
import com.example.data.remote.SupabaseAuthSession
import com.example.data.remote.SupabaseHttpClient
import com.example.data.repository.TasksAnnouncementsRepository
import com.example.data.sync.PendingSyncOp
import com.example.data.sync.SyncOpStatus
import com.example.data.sync.SyncOpType
import com.example.domain.model.InternalInboxBadges
import com.example.domain.model.Invoice
import com.example.domain.model.MATHERRAM_ORG_ID
import com.example.domain.model.MasterProduct
import com.example.domain.model.UserAccount
import com.example.domain.model.UserRole
import com.example.domain.model.UserStatus
import com.example.ui.components.MatherramDialogEntrance
import com.example.ui.screens.AnnouncementsScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.TasksScreen
import com.example.ui.theme.MatherramAppTheme
import com.example.ui.viewmodel.TasksAnnouncementsViewModel
import com.example.ui.viewmodel.UiState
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-xhdpi")
class HardenedDeletionsSyncAndUiRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val adminUser = UserAccount(
        id = "uid_admin_hard",
        userId = "uid_admin_hard",
        username = "gustavo_admin",
        displayName = "Gustavo Admin",
        role = UserRole.ADMIN.name,
        active = true,
        status = UserStatus.ACTIVE.name,
        organizationId = MATHERRAM_ORG_ID,
    )

    private val empUser = UserAccount(
        id = "uid_emp_hard",
        userId = "uid_emp_hard",
        username = "ana_bodega",
        displayName = "Ana Bodega",
        role = UserRole.EMPLOYEE.name,
        active = true,
        status = UserStatus.ACTIVE.name,
        organizationId = MATHERRAM_ORG_ID,
    )

    private fun seedRichCache(context: Context, cache: CatalogLocalCache): File {
        cache.upsertProducts(
            listOf(
                MasterProduct(
                    internalProductId = "CAT-001",
                    productName = "Pinza de electricista 8 pulg",
                    originalCode1 = "PIN-08",
                    normalizedCode1 = "PIN08",
                    unitOfMeasure = "PZA",
                    organizationId = MATHERRAM_ORG_ID,
                ),
            ),
        )
        val cachedDriveFile = File(context.cacheDir, "drive_cached_${UUID.randomUUID()}.pdf").apply {
            writeText("%PDF-1.4\ntest\n")
        }
        cache.putDriveFileCache(
            fileKey = "drive://drv_1/f.pdf",
            driveFileId = "gdf_1",
            sha256 = "sha_1",
            localPath = cachedDriveFile.absolutePath,
            mimeType = "application/pdf",
            byteSize = cachedDriveFile.length(),
        )
        cache.saveTasksPageCache(
            JSONArray().put(
                JSONObject().apply {
                    put("id", "tsk_del_1")
                    put("organization_id", MATHERRAM_ORG_ID)
                    put("title", "Conteo pasillo B")
                    put("description", "Revisar tarimas superiores")
                    put("priority", "HIGH")
                    put("status", "ACTIVE")
                    put("requires_photo_evidence", true)
                    put("created_by_uid", adminUser.uid)
                    put("created_by_name", adminUser.displayName)
                    put("version", 1)
                    put(
                        "assignments",
                        JSONArray().put(
                            JSONObject().apply {
                                put("id", "tsa_del_1")
                                put("task_id", "tsk_del_1")
                                put("assignee_uid", empUser.uid)
                                put("assignee_name", empUser.displayName)
                                put("status", "PENDING")
                                put("version", 1)
                                put("evidences", JSONArray())
                            },
                        ),
                    )
                    put("events", JSONArray())
                },
            ),
            MATHERRAM_ORG_ID,
            replaceExistingForOrg = true,
        )
        cache.saveAnnouncementsPageCache(
            JSONArray().put(
                JSONObject().apply {
                    put("id", "ann_conf_1")
                    put("organization_id", MATHERRAM_ORG_ID)
                    put("title", "Protocolo de descarga")
                    put("message", "Usar equipo completo al bajar tarimas.")
                    put("priority", "IMPORTANT")
                    put("audience_type", "ALL")
                    put("requires_read_confirmation", true)
                    put("is_active", true)
                    put("created_by_uid", adminUser.uid)
                    put("created_by_name", adminUser.displayName)
                    put("read_count", 1)
                    put("confirmed_count", 0)
                    put(
                        "my_read",
                        JSONObject().apply {
                            put("read_at", "2026-12-22T09:00:00Z")
                            put("confirmed_at", JSONObject.NULL)
                        },
                    )
                    put(
                        "reads",
                        JSONArray().put(
                            JSONObject().apply {
                                put("user_id", empUser.uid)
                                put("user_name", empUser.displayName)
                                put("read_at", "2026-12-22T09:00:00Z")
                                put("confirmed_at", JSONObject.NULL)
                            },
                        ),
                    )
                },
            ),
            MATHERRAM_ORG_ID,
            replaceExistingForOrg = true,
        )
        cache.saveInboxBadges(
            empUser.uid,
            InternalInboxBadges(
                pendingTasks = 1,
                reviewTasks = 0,
                unreadAnnouncements = 0,
                pendingConfirmAnnouncements = 1,
            ),
        )
        return cachedDriveFile
    }

    @Test
    fun signOutCleanup_preservesPendingSyncOpsAndPendingPhotosWhileClearingTransientCaches() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_signout_${UUID.randomUUID().toString().take(8)}.db"
        val cache = CatalogLocalCache(context, dbName)
        val cachedDriveFile = seedRichCache(context, cache)

        val pendingPhotoFile = File(context.filesDir, "pending_ev_photo_${UUID.randomUUID()}.jpg").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
        }
        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = "op_user_photo_1",
                invoiceId = "inv_1",
                itemId = "itm_1",
                opType = SyncOpType.UPLOAD_EVIDENCE_PHOTO,
                payloadJson = JSONObject().put("localFilePath", pendingPhotoFile.absolutePath).toString(),
                status = SyncOpStatus.PENDING,
                ownerUid = empUser.uid,
                organizationId = MATHERRAM_ORG_ID,
            ),
        )
        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = "op_user_session_1",
                invoiceId = "tsk_del_1",
                itemId = "tsa_del_1",
                opType = SyncOpType.TASK_START,
                payloadJson = "{}",
                status = SyncOpStatus.PENDING,
                ownerUid = empUser.uid,
                organizationId = MATHERRAM_ORG_ID,
            ),
        )
        assertEquals(1, cache.getProductCount())
        assertEquals(1, cache.getCachedTasks(MATHERRAM_ORG_ID).size)
        assertEquals(1, cache.getCachedAnnouncements(MATHERRAM_ORG_ID).size)
        assertEquals(2, cache.getTotalPendingSyncCount(empUser.uid, MATHERRAM_ORG_ID))
        assertNotNull(cache.getDriveFileCache("drive://drv_1/f.pdf"))

        cache.clearUserScopedOperationalStateOnSignOut(empUser.uid)

        // 1. Transient read caches and unreferenced Drive downloads are cleared
        assertEquals(0, cache.getCachedTasks(MATHERRAM_ORG_ID).size)
        assertEquals(0, cache.getCachedAnnouncements(MATHERRAM_ORG_ID).size)
        assertEquals(0, cache.getCachedInboxBadges(empUser.uid).pendingTasks)
        assertEquals(0, cache.getCachedInboxBadges(empUser.uid).pendingConfirmAnnouncements)
        assertNull(cache.getDriveFileCache("drive://drv_1/f.pdf"))
        assertFalse(cachedDriveFile.exists())

        // 2. Unsynced user operations AND referenced local photos are strictly preserved on device
        assertEquals(2, cache.getTotalPendingSyncCount(empUser.uid, MATHERRAM_ORG_ID))
        assertTrue(pendingPhotoFile.exists())

        // 3. Product catalog remains untouched to avoid 16k re-downloads
        assertEquals(1, cache.getProductCount())

        pendingPhotoFile.delete()
        cache.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun multiUserSameDevice_isolatesDraftsPendingOpsAndDeviceSessionIds(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_multiuser_${UUID.randomUUID().toString().take(8)}.db"
        val cache = CatalogLocalCache(context, dbName)
        val prefs = com.example.data.local.LocalPreferencesStore(context)

        val sessionA = prefs.getOrCreateDeviceSessionId("uid_alpha")
        val sessionB = prefs.getOrCreateDeviceSessionId("uid_beta")
        assertTrue(sessionA != sessionB)
        assertEquals(sessionA, prefs.getOrCreateDeviceSessionId("uid_alpha"))

        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = "op_alpha_1",
                invoiceId = "inv_shared",
                itemId = "itm_1",
                opType = SyncOpType.RECORD_MOVEMENT,
                payloadJson = "{\"a\":1}",
                ownerUid = "uid_alpha",
                organizationId = MATHERRAM_ORG_ID,
            ),
        )
        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = "op_beta_1",
                invoiceId = "inv_shared",
                itemId = "itm_2",
                opType = SyncOpType.RECORD_MOVEMENT,
                payloadJson = "{\"b\":2}",
                ownerUid = "uid_beta",
                organizationId = MATHERRAM_ORG_ID,
            ),
        )
        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = "op_legacy_unowned",
                invoiceId = "inv_shared",
                itemId = "itm_3",
                opType = SyncOpType.RECORD_MOVEMENT,
                payloadJson = "{\"legacy\":true}",
                ownerUid = "",
                organizationId = MATHERRAM_ORG_ID,
            ),
        )

        val alphaOps = cache.getAllPendingSyncOpsForUser("uid_alpha", MATHERRAM_ORG_ID)
        val betaOps = cache.getAllPendingSyncOpsForUser("uid_beta", MATHERRAM_ORG_ID)
        assertEquals(listOf("op_alpha_1"), alphaOps.map { it.operationId })
        assertEquals(listOf("op_beta_1"), betaOps.map { it.operationId })
        assertEquals(1, cache.getPendingSyncCountForInvoice("inv_shared", "uid_alpha", MATHERRAM_ORG_ID))
        assertEquals(1, cache.getPendingSyncCountForInvoice("inv_shared", "uid_beta", MATHERRAM_ORG_ID))
        assertEquals(listOf("op_legacy_unowned"), cache.getLegacyUnownedSyncOps(MATHERRAM_ORG_ID).map { it.operationId })

        assertTrue(cache.claimLegacySyncOpToUser("op_legacy_unowned", "uid_alpha"))
        assertEquals(0, cache.getLegacyUnownedSyncOps(MATHERRAM_ORG_ID).size)
        assertEquals(2, cache.getTotalPendingSyncCount("uid_alpha", MATHERRAM_ORG_ID))

        cache.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun offlineSyncQueue_supportsOver40OpsPerUserAndKeepsIndependentOpsUnblocked() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_over40_${UUID.randomUUID().toString().take(8)}.db"
        val cache = CatalogLocalCache(context, dbName)

        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = "op_conflict_head",
                invoiceId = "inv_1",
                itemId = "itm_conflict",
                opType = SyncOpType.RECORD_MOVEMENT,
                payloadJson = "{}",
                status = SyncOpStatus.CONFLICT,
                failureReasonCode = "SERVER_CONFLICT",
                ownerUid = empUser.uid,
                organizationId = MATHERRAM_ORG_ID,
            ),
        )
        repeat(45) { idx ->
            cache.enqueuePendingSyncOp(
                PendingSyncOp(
                    operationId = "op_bulk_$idx",
                    invoiceId = "inv_2",
                    itemId = "itm_$idx",
                    opType = SyncOpType.RECORD_MOVEMENT,
                    payloadJson = "{\"idx\":$idx}",
                    status = SyncOpStatus.PENDING,
                    ownerUid = empUser.uid,
                    organizationId = MATHERRAM_ORG_ID,
                ),
            )
        }

        val allOps = cache.getAllPendingSyncOpsForUser(empUser.uid, MATHERRAM_ORG_ID)
        assertEquals(46, allOps.size)
        val readyOps = allOps.filter { it.status != SyncOpStatus.CONFLICT && it.failureReasonCode.isNullOrBlank() }
        assertEquals(45, readyOps.size)

        cache.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun offlineAnnouncementReadCoalescing_neverDowngradesConfirmedRead() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_coalesce_${UUID.randomUUID().toString().take(8)}.db"
        val cache = CatalogLocalCache(context, dbName)
        seedRichCache(context, cache)

        val opId = "ann_read_ann_conf_1_${empUser.uid}"
        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = opId,
                invoiceId = "ann_conf_1",
                itemId = empUser.uid,
                opType = SyncOpType.ANNOUNCEMENT_READ,
                payloadJson = JSONObject().apply {
                    put("announcementId", "ann_conf_1")
                    put("confirm", true)
                    put(
                        "rpcParams",
                        JSONObject()
                            .put("p_announcement_id", "ann_conf_1")
                            .put("p_confirm", true),
                    )
                }.toString(),
            ),
        )

        // Subsequent open/read without confirm=true MUST NOT overwrite confirm=true in queue
        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = opId,
                invoiceId = "ann_conf_1",
                itemId = empUser.uid,
                opType = SyncOpType.ANNOUNCEMENT_READ,
                payloadJson = JSONObject().apply {
                    put("announcementId", "ann_conf_1")
                    put("confirm", false)
                    put(
                        "rpcParams",
                        JSONObject()
                            .put("p_announcement_id", "ann_conf_1")
                            .put("p_confirm", false),
                    )
                }.toString(),
            ),
        )

        val queued = cache.getPendingSyncOps().single { it.operationId == opId }
        val storedPayload = JSONObject(queued.payloadJson)
        assertTrue("confirm=true debe conservarse en cola", storedPayload.getBoolean("confirm"))
        assertTrue(storedPayload.getJSONObject("rpcParams").getBoolean("p_confirm"))

        // Optimistic confirmation lowers pendingConfirmAnnouncements to 0 cleanly
        cache.markAnnouncementReadOptimistically(
            announcementId = "ann_conf_1",
            userId = empUser.uid,
            userName = empUser.displayName,
            confirm = true,
            nowIso = "2026-12-22T09:05:00Z",
        )
        assertEquals(0, cache.getCachedInboxBadges(empUser.uid).pendingConfirmAnnouncements)

        cache.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun repositoryAndEdgeClient_enforceAdminRoleAndPerformTaskAnnouncementAndUserDeletes() {
        runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_deletes_${UUID.randomUUID().toString().take(8)}.db"
        val cache = CatalogLocalCache(context, dbName)
        seedRichCache(context, cache)

        val calls = mutableListOf<String>()
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            calls += url
            val json = when {
                url.contains("action=delete_task") -> JSONObject().apply {
                    put("deleted", true)
                    put("taskId", "tsk_del_1")
                    put("driveFilesDeleted", 1)
                    put("pendingQueueCount", 0)
                    put("foldersDeleted", 1)
                    put("pendingFolderQueueCount", 0)
                    put("deletedFolderPaths", JSONArray().put("MATHERRAM/Tareas/2026/12_Diciembre/Conteo_pasillo_B_tsk_del_1"))
                }.toString()
                url.contains("fn_delete_announcement") -> JSONObject().apply {
                    put("deleted", true)
                    put("announcement_id", "ann_conf_1")
                }.toString()
                url.contains("action=delete_user") -> JSONObject().apply {
                    put("deleted", true)
                    put("targetUserId", empUser.uid)
                    put("deletionMode", "TOMBSTONE")
                    put("idempotentReplay", false)
                    put("authDeleted", true)
                }.toString()
                else -> JSONObject().toString()
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(json.toResponseBody("application/json; charset=utf-8".toMediaType()))
                .build()
        }

        val okHttp = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val http = SupabaseHttpClient.createForTesting(
            context = context,
            customOkHttpClient = okHttp,
            session = SupabaseAuthSession(
                userId = adminUser.uid,
                email = "admin@matherram.mx",
                accessToken = "mock-jwt",
                refreshToken = "mock-refresh",
                expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + 3600L,
            ),
        )
        val repo = TasksAnnouncementsRepository(context, cache, httpClientOverride = http)
        repo.loadLocalSnapshot(adminUser)
        val edgeClient = GoogleDriveEdgeClient(http)

        // Employee is blocked from deleting tasks or announcements
        val empDelTask = repo.deleteTask(empUser, repo.tasks.value.first().id, "Intento no autorizado")
        val empDelAnn = repo.deleteAnnouncement(empUser, repo.announcements.value.first().id, "Intento no autorizado")
        assertTrue(empDelTask.isFailure)
        assertTrue(empDelAnn.isFailure)
        assertEquals(0, calls.size)

        // Admin deletes task -> evicts task from SQLite & StateFlow while keeping catalog intact
        val admDelTask = repo.deleteTask(adminUser, repo.tasks.value.first().id, "Tarea duplicada")
        assertTrue(admDelTask.isSuccess)
        assertTrue(repo.tasks.value.isEmpty())
        assertTrue(cache.getCachedTasks(MATHERRAM_ORG_ID).isEmpty())

        // Admin deletes announcement -> evicts announcement from SQLite & StateFlow
        val admDelAnn = repo.deleteAnnouncement(adminUser, repo.announcements.value.first().id, "Aviso vencido")
        assertTrue(admDelAnn.isSuccess)
        assertTrue(repo.announcements.value.isEmpty())
        assertTrue(cache.getCachedAnnouncements(MATHERRAM_ORG_ID).isEmpty())

        // Admin user deletion returns TOMBSTONE + authDeleted=true
        val delUserRes = edgeClient.adminDeleteEmployee(empUser.uid, "Baja de personal").getOrThrow()
        assertEquals(empUser.uid, delUserRes.targetUserId)
        assertTrue(delUserRes.authDeleted)
        assertEquals("TOMBSTONE", delUserRes.mode)
        assertEquals(1, cache.getProductCount())

        cache.close()
        context.deleteDatabase(dbName)
        Unit
        }
    }

    @Test
    fun homeAndAnnouncementsSeparateReadFromConfirmAndAdminDialogsRenderWithoutOom() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_ui_confirm_${UUID.randomUUID().toString().take(8)}.db"
        val cache = CatalogLocalCache(context, dbName)
        seedRichCache(context, cache)

        val mockInterceptor = Interceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            val json = when {
                url.contains("fn_list_tasks_page") -> JSONObject().apply {
                    put("items", JSONArray().put(
                        JSONObject().apply {
                            put("id", "tsk_del_1")
                            put("organization_id", MATHERRAM_ORG_ID)
                            put("title", "Conteo pasillo B")
                            put("description", "Revisar tarimas superiores")
                            put("priority", "HIGH")
                            put("status", "ACTIVE")
                            put("requires_photo_evidence", true)
                            put("created_by_uid", adminUser.uid)
                            put("created_by_name", adminUser.displayName)
                            put("version", 1)
                            put("assignments", JSONArray())
                            put("events", JSONArray())
                        },
                    ))
                }.toString()
                url.contains("fn_list_announcements_page") -> JSONObject().apply {
                    put(
                        "items",
                        JSONArray().put(
                            JSONObject().apply {
                                put("id", "ann_conf_1")
                                put("organization_id", MATHERRAM_ORG_ID)
                                put("title", "Protocolo de descarga")
                                put("message", "Usar equipo completo al bajar tarimas.")
                                put("priority", "IMPORTANT")
                                put("audience_type", "ALL")
                                put("requires_read_confirmation", true)
                                put("is_active", true)
                                put("created_by_uid", adminUser.uid)
                                put("created_by_name", adminUser.displayName)
                                put("read_count", 1)
                                put("confirmed_count", 0)
                                put(
                                    "my_read",
                                    JSONObject().apply {
                                        put("read_at", "2026-12-22T09:00:00Z")
                                        put("confirmed_at", JSONObject.NULL)
                                    },
                                )
                                put("reads", JSONArray())
                            },
                        ),
                    )
                }.toString()
                else -> JSONObject().toString()
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(json.toResponseBody("application/json; charset=utf-8".toMediaType()))
                .build()
        }
        val mockHttp = SupabaseHttpClient.createForTesting(
            context = context,
            customOkHttpClient = OkHttpClient.Builder().addInterceptor(mockInterceptor).build(),
            session = SupabaseAuthSession(
                userId = empUser.uid,
                email = "ana@matherram.mx",
                accessToken = "mock-jwt",
                refreshToken = "mock-refresh",
                expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + 3600L,
            ),
        )
        val repo = TasksAnnouncementsRepository(context, cache, httpClientOverride = mockHttp)
        runBlocking { repo.loadLocalSnapshot(empUser) }
        val vm = TasksAnnouncementsViewModel(
            appContext = context,
            currentAccountProvider = { empUser },
            repository = repo,
        )

        var mode = androidx.compose.runtime.mutableIntStateOf(0)
        var showRawDialog = androidx.compose.runtime.mutableStateOf(false)

        composeRule.setContent {
            MatherramAppTheme(darkTheme = false, reducedMotion = false) {
                when (mode.intValue) {
                    0 -> HomeScreen(
                        account = empUser,
                        invoicesState = UiState.Success(emptyList<Invoice>()),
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
                        inboxBadges = InternalInboxBadges(
                            pendingTasks = 0,
                            reviewTasks = 0,
                            unreadAnnouncements = 0,
                            pendingConfirmAnnouncements = 1,
                        ),
                        onOpenTasks = {},
                        onOpenAnnouncements = {},
                    )
                    1 -> AnnouncementsScreen(
                        account = empUser,
                        staffMembers = listOf(adminUser, empUser),
                        tasksViewModel = vm,
                        isOnline = true,
                        onNavigateBack = {},
                    )
                    2 -> TasksScreen(
                        account = adminUser,
                        staffMembers = listOf(adminUser, empUser),
                        tasksViewModel = vm,
                        isOnline = true,
                        onNavigateBack = {},
                    )
                    else -> {
                        if (showRawDialog.value) {
                            AlertDialog(
                                onDismissRequest = { showRawDialog.value = false },
                                properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
                                modifier = androidx.compose.ui.Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 24.dp)
                                    .widthIn(max = 440.dp),
                                title = { Text("Confirmación segura") },
                                text = {
                                    MatherramDialogEntrance {
                                        androidx.compose.foundation.layout.Column {
                                            Text("Contenido sin error de medición.")
                                            androidx.compose.material3.OutlinedTextField(
                                                value = "",
                                                onValueChange = {},
                                                label = { Text("Campo prueba") },
                                                minLines = 2,
                                            )
                                        }
                                    }
                                },
                                confirmButton = {
                                    TextButton(onClick = { showRawDialog.value = false }) { Text("Aceptar") }
                                },
                            )
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // Home shows "1 por confirmar" when unread=0 and pendingConfirm=1
        composeRule.onNodeWithTag("home_inbox_banner").assertIsDisplayed()
        composeRule.onNodeWithText("1 por confirmar").assertIsDisplayed()

        // Employee Announcements shows "Confirmación pendiente" (already opened/read, NOT "Nuevo")
        composeRule.runOnUiThread { mode.intValue = 1 }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("announcement_card_ann_conf_1").assertIsDisplayed()
        composeRule.onNodeWithText("Confirmación pendiente").assertIsDisplayed()
        composeRule.onAllNodesWithText("Nuevo").assertCountEquals(0)

        // Admin Tasks shows delete icon button -> opens confirmation dialog -> validates >= 4 char reason
        composeRule.runOnUiThread { mode.intValue = 2 }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("task_delete_button_tsk_del_1").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("task_delete_confirm_button").assertIsNotEnabled()
        composeRule.onNodeWithTag("task_delete_reason_input").performTextInput("Duplicada")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("task_delete_confirm_button").assertIsEnabled()
        composeRule.onNodeWithText("Cancelar").performClick()
        composeRule.waitForIdle()

        // AlertDialog with MatherramDialogEntrance + OutlinedTextField + reducedMotion=false renders cleanly with zero OOM
        composeRule.runOnUiThread {
            mode.intValue = 3
            showRawDialog.value = true
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Contenido sin error de medición.").assertIsDisplayed()

        cache.close()
        context.deleteDatabase(dbName)
    }
}
