package com.example

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.data.import.SpreadsheetParser
import com.example.data.local.CatalogLocalCache
import com.example.data.local.LocalPreferencesStore
import com.example.data.remote.GoogleDriveEdgeClient
import com.example.data.remote.SupabaseAuthSession
import com.example.data.remote.SupabaseHttpClient
import com.example.data.remote.SupabaseRealtimeClient
import com.example.data.repository.ProductCatalogRepository
import com.example.data.repository.ReceptionOperationsRepository
import com.example.data.repository.ReceptionRepository
import com.example.data.repository.TasksAnnouncementsRepository
import com.example.data.sync.OfflineSyncWorker
import com.example.data.sync.PendingSyncOp
import com.example.data.sync.SyncOpStatus
import com.example.data.sync.SyncOpType
import com.example.domain.catalog.CodeInterpreter
import com.example.domain.model.ImportSourceFormat
import com.example.domain.model.MATHERRAM_ORG_ID
import com.example.domain.model.MasterProduct
import com.example.domain.model.TaskAssignment
import com.example.domain.model.TaskAssignmentStatus
import com.example.domain.model.TaskItem
import com.example.domain.model.TaskPriority
import com.example.domain.model.UserAccount
import com.example.domain.model.UserRole
import com.example.domain.model.UserStatus
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MasterPromptRemediationRobolectricTest {

    private fun testSession(uid: String = "uid_test_1") = SupabaseAuthSession(
        userId = uid,
        email = "$uid@matherram.mx",
        accessToken = "jwt-$uid",
        refreshToken = "refresh-$uid",
        expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + 3600L,
    )

    private fun jsonResponse(req: okhttp3.Request, code: Int, body: String): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
            .build()

    private fun activeUser(uid: String, role: UserRole, orgId: String = MATHERRAM_ORG_ID) = UserAccount(
        id = uid,
        userId = uid,
        username = uid,
        displayName = "Usuario $uid",
        role = role.name,
        active = true,
        status = UserStatus.ACTIVE.name,
        organizationId = orgId,
    )

    @Test
    fun attachTaskPhotoEvidence_sendsRealGoogleDriveFileId_andRejects409WithoutQueueing() {
        runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_task_ev_${UUID.randomUUID()}.db"
        val cache = CatalogLocalCache(ctx, dbName)

        // Create minimal valid JPEG file
        val srcFile = File(ctx.cacheDir, "task_src_${UUID.randomUUID()}.jpg")
        FileOutputStream(srcFile).use { fos ->
            val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            bmp.compress(Bitmap.CompressFormat.JPEG, 90, fos)
            bmp.recycle()
        }

        var capturedDriveRowId = ""
        var capturedDriveFileId = ""
        var failNextWithConflict = false

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            val buf = Buffer()
            req.body?.writeTo(buf)
            val bodyStr = buf.readUtf8()
            when {
                url.contains("drive-proxy") -> jsonResponse(
                    req,
                    200,
                    """{"fileId":"drv_row_101","driveFileId":"gdrv_real_999","storagePath":"drive://drv_row_101/ev.jpg","sha256":"${"a".repeat(64)}","byteSize":1024,"deduplicated":false}""",
                )
                url.contains("fn_attach_task_evidence") -> {
                    if (failNextWithConflict) {
                        jsonResponse(req, 409, """{"code":"409","message":"EVIDENCE_ROW_CONFLICT"}""")
                    } else {
                        val obj = JSONObject(bodyStr)
                        capturedDriveRowId = obj.getString("p_drive_row_id")
                        capturedDriveFileId = obj.getString("p_drive_file_id")
                        jsonResponse(req, 200, """{"evidence_id":"tev_1","drive_file_id":"gdrv_real_999"}""")
                    }
                }
                url.contains("fn_list_tasks_page") -> jsonResponse(req, 200, """{"items":[],"total_count":0,"has_more":false}""")
                url.contains("fn_get_inbox_badges") -> jsonResponse(req, 200, """{"pending_tasks":0,"review_tasks":0,"unread_announcements":0,"pending_confirm_announcements":0}""")
                else -> jsonResponse(req, 200, "{}")
            }
        }

        val http = SupabaseHttpClient.createForTesting(
            ctx,
            OkHttpClient.Builder().addInterceptor(interceptor).build(),
            testSession("uid_emp_1"),
        )
        val repo = TasksAnnouncementsRepository(ctx, cache, httpClientOverride = http)
        val emp = activeUser("uid_emp_1", UserRole.EMPLOYEE)
        val task = TaskItem(
            id = "tsk_1",
            title = "Ordenar pasillo",
            description = "Subir evidencia",
            priority = TaskPriority.NORMAL,
            assignments = listOf(
                TaskAssignment(
                    id = "tsa_1",
                    taskId = "tsk_1",
                    assigneeUid = "uid_emp_1",
                    assigneeName = "Emp 1",
                    status = TaskAssignmentStatus.IN_PROGRESS,
                ),
            ),
        )

        val okRes = repo.attachTaskPhotoEvidence(emp, task, "tsa_1", Uri.fromFile(srcFile), "Lista")
        assertTrue(okRes.isSuccess)
        assertEquals("drv_row_101", capturedDriveRowId)
        assertEquals("gdrv_real_999", capturedDriveFileId)
        assertNotEquals(capturedDriveRowId, capturedDriveFileId)
        assertEquals(0, cache.getAllPendingSyncOpsForOwner("uid_emp_1").size)

        // Permanent 409 conflict must fail directly and NOT enqueue offline
        failNextWithConflict = true
        val conflictRes = repo.attachTaskPhotoEvidence(emp, task, "tsa_1", Uri.fromFile(srcFile), "Conflicto")
        assertTrue(conflictRes.isFailure)
        assertEquals(0, cache.getAllPendingSyncOpsForOwner("uid_emp_1").size)

        srcFile.delete()
        cache.close()
        ctx.deleteDatabase(dbName)
        }
    }

    @Test
    fun catalogLocalCache_scopesTasksWhenUserBlank_preservesPendingOpsOnSignOut_andProtectsSharedFiles() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_cache_scoping_${UUID.randomUUID()}.db"
        val cache = CatalogLocalCache(ctx, dbName)

        val sharedPhoto = File(ctx.filesDir, "pending_evidence/shared_ev_${UUID.randomUUID()}.jpg").apply {
            parentFile?.mkdirs()
            writeText("jpeg-bytes")
        }
        val unreferencedPhoto = File(ctx.filesDir, "drive_cache/unref_${UUID.randomUUID()}.jpg").apply {
            parentFile?.mkdirs()
            writeText("stale-cache")
        }

        // Save 1 task for user A and enqueue pending op for user B
        cache.saveTasksPageCache(
            JSONArray().put(
                JSONObject()
                    .put("id", "tsk_shared_view")
                    .put("organization_id", MATHERRAM_ORG_ID)
                    .put("title", "Revisar bodega")
                    .put("description", "Detalle")
                    .put("status", "ACTIVE")
                    .put(
                        "assignments",
                        JSONArray().put(
                            JSONObject()
                                .put("id", "tsa_b")
                                .put("task_id", "tsk_shared_view")
                                .put("assignee_uid", "uid_b")
                                .put("assignee_name", "User B")
                                .put("status", "PENDING"),
                        ),
                    ),
            ),
            organizationId = MATHERRAM_ORG_ID,
        )
        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = "op_user_b_1",
                invoiceId = "tsk_shared_view",
                itemId = "tsa_b",
                opType = SyncOpType.TASK_START,
                payloadJson = JSONObject().put("p_assignment_id", "tsa_b").toString(),
                ownerUid = "uid_b",
                organizationId = MATHERRAM_ORG_ID,
            ),
        )
        // Referenced pending evidence file protected across signOut & unrelated task removal
        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = "op_mov_photo_keep",
                invoiceId = "inv_keep",
                itemId = "itm_keep",
                opType = SyncOpType.UPLOAD_EVIDENCE_PHOTO,
                payloadJson = JSONObject().put("localFilePath", sharedPhoto.absolutePath).toString(),
                ownerUid = "uid_a",
                organizationId = MATHERRAM_ORG_ID,
            ),
        )
        cache.putDriveFileCache("drive://unref", "gdrv_unref", "sha1", unreferencedPhoto.absolutePath, "image/jpeg", 10L)

        // When userId is null/blank, getCachedTasks must NOT leak uid_b's pending overlay
        val unscopedTasks = cache.getCachedTasks(MATHERRAM_ORG_ID, userId = null)
        assertEquals(1, unscopedTasks.size)
        assertEquals(TaskAssignmentStatus.PENDING, unscopedTasks.single().assignments.single().status)

        // SignOut preserves pending_sync_ops and pending photo while removing unreferenced drive_file_cache artifact
        cache.clearUserScopedOperationalStateOnSignOut("uid_a")
        assertEquals(2, cache.getPendingSyncOps(ownerUid = null).size)
        assertTrue("Pending evidence file must be preserved on sign-out", sharedPhoto.exists())
        assertFalse("Unreferenced cache file should be cleaned on sign-out", unreferencedPhoto.exists())

        sharedPhoto.delete()
        cache.close()
        ctx.deleteDatabase(dbName)
    }

    @Test
    fun offlineSyncWorker_drainsNonDefaultOrganizationOpsForOwner() {
        runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_worker_multi_org_${UUID.randomUUID()}.db"
        val cache = CatalogLocalCache(ctx, dbName)
        val prefs = LocalPreferencesStore(ctx)

        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = "op_org2_1",
                invoiceId = "inv_org2",
                itemId = "itm_org2",
                opType = SyncOpType.RECORD_MOVEMENT,
                payloadJson = JSONObject().put("p_operation_id", "op_org2_1").toString(),
                ownerUid = "uid_multi_1",
                organizationId = "org_sucursal_norte",
            ),
        )

        val synced = mutableListOf<String>()
        val http = SupabaseHttpClient.createForTesting(
            ctx,
            OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val buf = Buffer()
                req.body?.writeTo(buf)
                if (req.url.toString().contains("fn_record_reception_movement_v2")) {
                    synced += JSONObject(buf.readUtf8()).getString("p_operation_id")
                }
                jsonResponse(req, 200, "{}")
            }.build(),
            testSession("uid_multi_1"),
        )

        val res = OfflineSyncWorker.executeSyncQueue(cache, http, prefs, "uid_multi_1", "dev_m1")
        assertEquals(androidx.work.ListenableWorker.Result.success(), res)
        assertEquals(listOf("op_org2_1"), synced)
        assertEquals(0, cache.getAllPendingSyncOpsForOwner("uid_multi_1").size)

        cache.close()
        ctx.deleteDatabase(dbName)
    }
    }

    @Test
    fun productCatalogRepository_allocatesFreshSessionOnReimportAfterCompleted_andEdgeBackupParsesScope() {
        runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        if (FirebaseApp.getApps(ctx).isEmpty()) {
            FirebaseApp.initializeApp(ctx)
        }
        val dbName = "test_reimport_${UUID.randomUUID()}.db"
        val cache = CatalogLocalCache(ctx, dbName)

        // Pre-seed version 15 in SQLite
        cache.upsertProducts(
            listOf(
                MasterProduct(
                    internalProductId = "prod_existing_1",
                    productName = "PRODUCTO EXISTENTE",
                    originalCode1 = "00100",
                    normalizedCode1 = "00100",
                    syncVersion = 15L,
                ),
            ),
        )
        cache.finalizeChunkedManifestSync(
            manifestVersion = 15L,
            manifestHash = "h15",
            totalProducts = 1,
            supplierDataVersion = 2L,
            barcodeMappingsVersion = 2L,
            obsoleteChunkIds = emptyList(),
            activeChunkIds = emptySet(),
        )

        val usedSessionIds = mutableListOf<String>()
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            val buf = Buffer()
            req.body?.writeTo(buf)
            val bodyStr = buf.readUtf8()
            when {
                url.contains("fn_get_backend_capabilities") -> jsonResponse(
                    req,
                    200,
                    """{"schema_version":"202612260002","supports_catalog_delta_keyset":true,"supports_full_idempotency":true,"supports_chunk_manifest_import":true,"supports_compact_batch_response":true}""",
                )
                url.contains("fn_get_import_session_status") -> jsonResponse(
                    req,
                    200,
                    """{"found":true,"import_status":"COMPLETED","chunks_committed":1}""",
                )
                url.contains("fn_upsert_products_batch_v2") -> {
                    val obj = JSONObject(bodyStr)
                    usedSessionIds += obj.getString("p_import_session_id")
                    jsonResponse(
                        req,
                        200,
                        """{"batch_id":"${obj.getString("p_import_session_id")}","sync_version":16,"inserted_count":0,"updated_count":1,"total_products":1,"chunks_committed":1,"total_chunks_expected":1,"import_status":"COMPLETED"}""",
                    )
                }
                url.contains("backup-export") -> {
                    val obj = JSONObject(bodyStr)
                    assertEquals("OPERATIONAL", obj.getString("scope"))
                    assertEquals("OPERATIONAL", obj.getString("backupScope"))
                    jsonResponse(
                        req,
                        200,
                        """{"manifestId":"bkp_op_1","driveFileId":"gdrv_bkp_1","folderPath":"MATHERRAM/Respaldos","fileName":"op.json.gz","sha256":"abc","byteSize":4096,"backupScope":"OPERATIONAL","verifiedRestoreReady":true,"tableCounts":{"invoices":4},"warnings":[]}""",
                    )
                }
                else -> jsonResponse(req, 200, "{}")
            }
        }

        val http = SupabaseHttpClient.createForTesting(
            ctx,
            OkHttpClient.Builder().addInterceptor(interceptor).build(),
            testSession("uid_admin_1"),
        )
        val repo = ProductCatalogRepository(
            db = FirebaseFirestore.getInstance(),
            auth = FirebaseAuth.getInstance(),
            localCache = cache,
            appContext = ctx,
            httpClientOverride = http,
        )

        val csv = "Nombre,Codigo1\nPRODUCTO REIMPORTADO,00100\n".toByteArray()
        val workbook = SpreadsheetParser.parseBytes("reimport.csv", csv).getOrThrow()
        val mapping = SpreadsheetParser.ColumnMapping(
            sheetIndex = 0,
            nameCol = 0,
            code1Col = 1,
            code2Col = 1,
        )
        val itemRow = SpreadsheetParser.InterpretedImportRow(
            sourceRowNumber = 2,
            productName = "PRODUCTO REIMPORTADO",
            originalCode1 = "00100",
            originalCode2 = "",
            unitOfMeasure = "PZA",
            interpretation = CodeInterpreter.interpretRowCodes("00100", ""),
            action = SpreadsheetParser.RowAction.UPDATE_EXISTING,
            matchedProductId = "prod_existing_1",
        )
        val summary = SpreadsheetParser.ImportPreviewSummary(
            rowsProcessed = 1,
            validProducts = 1,
            newProducts = 0,
            existingProducts = 1,
            duplicateRows = 0,
            conflictRows = 0,
            incompleteRows = 0,
            needsReviewRows = 0,
            items = listOf(itemRow),
        )

        val detSha = ProductCatalogRepository.computeImportFileSha256(workbook, workbook.sheets.first().name, summary, listOf(itemRow))
        val oldSession = "imp_${detSha.take(16)}"

        val importRes = repo.executeBulkImport(
            actor = activeUser("uid_admin_1", UserRole.ADMIN),
            workbook = workbook,
            mapping = mapping,
            summary = summary,
            existingProductsById = emptyMap(),
            onProgress = { _, _ -> },
        )
        assertTrue(importRes.isSuccess)
        assertEquals(1, usedSessionIds.size)
        assertNotEquals("Completed deterministic session must allocate a fresh session on intentional re-import", oldSession, usedSessionIds.single())

        // Verify GoogleDriveEdgeClient backup scope & tableCounts fallback
        val bkpRes = GoogleDriveEdgeClient(http).triggerBackupToDrive(scope = "OPERATIONAL", verifyRoundtrip = true).getOrThrow()
        assertEquals("OPERATIONAL", bkpRes.backupScope)
        assertEquals(4, bkpRes.tableCounts["invoices"])
        assertEquals(4096L, bkpRes.byteSize)

        cache.close()
        ctx.deleteDatabase(dbName)
    }
    }

    @Test
    fun receptionRepository_observeViaRealtimeAndPoll_emitsWhenResyncSignalFires() {
        runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        if (FirebaseApp.getApps(ctx).isEmpty()) {
            FirebaseApp.initializeApp(ctx)
        }
        val http = SupabaseHttpClient.createForTesting(
            ctx,
            OkHttpClient.Builder().build(),
            testSession("uid_rt_obs"),
        )
        val rt = SupabaseRealtimeClient(http)
        val repo = ReceptionRepository(
            db = FirebaseFirestore.getInstance(),
            auth = FirebaseAuth.getInstance(),
            appContext = ctx,
            realtimeClient = rt,
            httpClientOverride = http,
        )

        var fetchCount = 0
        val emissions = mutableListOf<Int>()
        val collectJob = launch {
            repo.observeViaRealtimeAndPoll(
                tables = setOf("invoices"),
                invoiceId = null,
                pollIntervalMs = 60_000L,
            ) {
                ++fetchCount
            }.take(2).toList(emissions)
        }

        // Wait until first emission is collected, then simulate background -> foreground resume
        while (emissions.isEmpty()) {
            kotlinx.coroutines.delay(15L)
        }
        rt.setAppInForeground(false)
        rt.setAppInForeground(true)
        collectJob.join()

        assertEquals(listOf(1, 2), emissions)
        rt.disconnect()
    }
    }
}
