package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.example.data.import.CfdiXmlParser
import com.example.data.import.PdfOptimizationStatus
import com.example.data.import.PdfOptimizer
import com.example.data.import.SpreadsheetParser
import com.example.data.local.CatalogLocalCache
import com.example.data.local.LocalPreferencesStore
import com.example.data.remote.GoogleDriveEdgeClient
import com.example.data.remote.SupabaseAuthSession
import com.example.data.remote.SupabaseException
import com.example.data.remote.SupabaseHttpClient
import com.example.data.remote.SupabaseRealtimeClient
import com.example.data.repository.ReceptionRepository
import com.example.data.repository.TasksAnnouncementsRepository
import com.example.data.sync.OfflineSyncWorker
import com.example.data.sync.PendingSyncOp
import com.example.data.sync.SyncOpStatus
import com.example.data.sync.SyncOpType
import com.example.domain.model.AnnouncementItem
import com.example.domain.model.ImportSourceFormat
import com.example.domain.model.LocalCountDraft
import com.example.domain.model.MATHERRAM_ORG_ID
import com.example.domain.model.UserAccount
import com.example.domain.model.UserRole
import com.example.domain.model.UserStatus
import com.example.ui.screens.ReportsHistoryScreen
import com.example.ui.theme.MatherramAppTheme
import com.example.ui.viewmodel.MainViewModel
import com.example.data.local.NetworkMonitor
import com.example.data.local.PreviewSeedData
import com.example.data.export.ReportExporter
import com.example.data.import.LocalInvoiceExtractor
import com.example.data.repository.ProductCatalogRepository
import com.example.data.repository.ReceptionOperationsRepository
import com.example.data.repository.UserRepository
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.flow.first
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-xhdpi")
class StabilizationAcceptanceRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun testSession(uid: String = "uid_emp_1", expOffsetSec: Long = 3600L) = SupabaseAuthSession(
        userId = uid,
        email = "$uid@matherram.mx",
        accessToken = "jwt-$uid",
        refreshToken = "refresh-$uid",
        expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + expOffsetSec,
    )

    private fun okJsonResponse(req: okhttp3.Request, code: Int, body: String): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
            .build()

    @Test
    fun offlineSyncWorker_drainsOver40OpsWithoutBlockingPermanentOrConflictOps(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_worker_45_${UUID.randomUUID()}.db"
        val cache = CatalogLocalCache(ctx, dbName)
        val prefs = LocalPreferencesStore(ctx)

        // 1 conflict + 1 retry-limit permanent op + 45 valid ops for uid_emp_1 + 1 op for uid_emp_2
        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = "op_conflict_0",
                invoiceId = "inv_1",
                itemId = "itm_0",
                opType = SyncOpType.RECORD_MOVEMENT,
                payloadJson = JSONObject().put("p_operation_id", "op_conflict_0").toString(),
                status = SyncOpStatus.CONFLICT,
                failureReasonCode = "SESSION_LOCK_CONFLICT",
                ownerUid = "uid_emp_1",
                organizationId = MATHERRAM_ORG_ID,
            ),
        )
        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = "op_perm_limit",
                invoiceId = "inv_1",
                itemId = "itm_perm",
                opType = SyncOpType.RECORD_MOVEMENT,
                payloadJson = JSONObject().put("p_operation_id", "op_perm_limit").toString(),
                status = SyncOpStatus.FAILED,
                retryCount = 12,
                ownerUid = "uid_emp_1",
                organizationId = MATHERRAM_ORG_ID,
            ),
        )
        repeat(45) { idx ->
            cache.enqueuePendingSyncOp(
                PendingSyncOp(
                    operationId = "op_mov_$idx",
                    invoiceId = "inv_batch",
                    itemId = "itm_$idx",
                    opType = SyncOpType.RECORD_MOVEMENT,
                    payloadJson = JSONObject().put("p_operation_id", "op_mov_$idx").toString(),
                    status = SyncOpStatus.PENDING,
                    ownerUid = "uid_emp_1",
                    organizationId = MATHERRAM_ORG_ID,
                ),
            )
        }
        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = "op_other_user",
                invoiceId = "inv_other",
                itemId = "itm_other",
                opType = SyncOpType.RECORD_MOVEMENT,
                payloadJson = JSONObject().put("p_operation_id", "op_other_user").toString(),
                status = SyncOpStatus.PENDING,
                ownerUid = "uid_emp_2",
                organizationId = MATHERRAM_ORG_ID,
            ),
        )

        val syncedMovementOps = mutableListOf<String>()
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            val buf = Buffer()
            req.body?.writeTo(buf)
            val bodyStr = buf.readUtf8()
            when {
                url.contains("fn_record_reception_movement_v2") -> {
                    val opId = JSONObject(bodyStr).getString("p_operation_id")
                    syncedMovementOps += opId
                    okJsonResponse(req, 200, """{"item_status":"PARTIAL"}""")
                }
                url.contains("fn_report_device_sync_status") -> okJsonResponse(req, 200, """{"ok":true}""")
                else -> okJsonResponse(req, 200, "{}")
            }
        }

        val http = SupabaseHttpClient.createForTesting(
            ctx,
            OkHttpClient.Builder().addInterceptor(interceptor).build(),
            testSession("uid_emp_1"),
        )
        val result = OfflineSyncWorker.executeSyncQueue(
            cache = cache,
            httpClient = http,
            prefsStore = prefs,
            ownerUid = "uid_emp_1",
            deviceSessionId = "dev_emp_1",
        )

        assertEquals(androidx.work.ListenableWorker.Result.success(), result)
        assertEquals(45, syncedMovementOps.size)
        assertTrue(syncedMovementOps.contains("op_mov_44"))

        // Quarantine & foreign ops remain untouched while valid ops drained completely
        val remainingEmp1 = cache.getAllPendingSyncOpsForUser("uid_emp_1", MATHERRAM_ORG_ID)
        assertEquals(2, remainingEmp1.size)
        assertTrue(remainingEmp1.any { it.operationId == "op_conflict_0" && it.status == SyncOpStatus.CONFLICT })
        assertTrue(remainingEmp1.any { it.operationId == "op_perm_limit" && it.failureReasonCode == "PERMANENT_RETRY_LIMIT" })
        assertEquals(1, cache.getAllPendingSyncOpsForUser("uid_emp_2", MATHERRAM_ORG_ID).size)

        cache.close()
        ctx.deleteDatabase(dbName)
    }

    @Test
    fun offlineSyncWorker_chainsTaskStartVersionIntoDependentTaskSubmitWithoutConflict(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_worker_task_chain_${UUID.randomUUID()}.db"
        val cache = CatalogLocalCache(ctx, dbName)
        val prefs = LocalPreferencesStore(ctx)

        val startOpId = "op_tsk_start_1"
        val submitOpId = "op_tsk_submit_1"
        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = startOpId,
                invoiceId = "tsk_1",
                itemId = "tsa_1",
                opType = SyncOpType.TASK_START,
                payloadJson = JSONObject()
                    .put("p_assignment_id", "tsa_1")
                    .put("p_target_status", "IN_PROGRESS")
                    .put("p_expected_version", 1)
                    .put("p_operation_id", startOpId)
                    .toString(),
                ownerUid = "uid_emp_1",
                organizationId = MATHERRAM_ORG_ID,
            ),
        )
        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = submitOpId,
                invoiceId = "tsk_1",
                itemId = "tsa_1",
                opType = SyncOpType.TASK_SUBMIT,
                payloadJson = JSONObject()
                    .put("p_assignment_id", "tsa_1")
                    .put("p_target_status", "SUBMITTED")
                    .put("p_expected_version", 1) // stale initial offline version!
                    .put("p_operation_id", submitOpId)
                    .toString(),
                dependsOnOpId = startOpId,
                ownerUid = "uid_emp_1",
                organizationId = MATHERRAM_ORG_ID,
            ),
        )

        var observedSubmitExpectedVersion = -1
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            val buf = Buffer()
            req.body?.writeTo(buf)
            val bodyJson = runCatching { JSONObject(buf.readUtf8()) }.getOrNull() ?: JSONObject()
            when {
                url.contains("fn_employee_update_task_assignment") -> {
                    val target = bodyJson.optString("p_target_status")
                    if (target == "IN_PROGRESS") {
                        okJsonResponse(req, 200, """{"assignment_id":"tsa_1","status":"IN_PROGRESS","version":2}""")
                    } else {
                        observedSubmitExpectedVersion = bodyJson.optInt("p_expected_version", -1)
                        if (observedSubmitExpectedVersion != 2) {
                            okJsonResponse(req, 409, """{"code":"409","message":"La tarea cambió en otro dispositivo"}""")
                        } else {
                            okJsonResponse(req, 200, """{"assignment_id":"tsa_1","status":"SUBMITTED","version":3}""")
                        }
                    }
                }
                url.contains("fn_report_device_sync_status") -> okJsonResponse(req, 200, """{"ok":true}""")
                else -> okJsonResponse(req, 200, "{}")
            }
        }

        val http = SupabaseHttpClient.createForTesting(
            ctx,
            OkHttpClient.Builder().addInterceptor(interceptor).build(),
            testSession("uid_emp_1"),
        )
        val result = OfflineSyncWorker.executeSyncQueue(
            cache = cache,
            httpClient = http,
            prefsStore = prefs,
            ownerUid = "uid_emp_1",
            deviceSessionId = "dev_emp_1",
        )

        assertEquals(androidx.work.ListenableWorker.Result.success(), result)
        assertEquals(2, observedSubmitExpectedVersion)
        assertEquals(0, cache.getAllPendingSyncOpsForUser("uid_emp_1", MATHERRAM_ORG_ID).size)

        cache.close()
        ctx.deleteDatabase(dbName)
    }

    @Test
    fun offlineSyncWorker_recoversLostHttpResponseViaOperationStatusCheckWithoutDuplicating(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_worker_lost_http_${UUID.randomUUID()}.db"
        val cache = CatalogLocalCache(ctx, dbName)
        val prefs = LocalPreferencesStore(ctx)

        prefs.saveCountDraft(
            LocalCountDraft(
                invoiceId = "inv_lost_1",
                itemId = "itm_lost_1",
                productCode = "MART-01",
                receivedQuantity = 10,
                shelfQuantity = 10,
                observations = "",
                savedAtEpochMs = System.currentTimeMillis(),
                ownerUid = "uid_emp_1",
                organizationId = MATHERRAM_ORG_ID,
            ),
        )
        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = "op_lost_http_1",
                invoiceId = "inv_lost_1",
                itemId = "itm_lost_1",
                opType = SyncOpType.RECORD_MOVEMENT,
                payloadJson = JSONObject().put("p_operation_id", "op_lost_http_1").toString(),
                ownerUid = "uid_emp_1",
                organizationId = MATHERRAM_ORG_ID,
            ),
        )

        var movementAttempts = 0
        var statusChecks = 0
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            when {
                url.contains("fn_record_reception_movement_v2") -> {
                    movementAttempts++
                    throw IOException("Simulated socket timeout after server commit")
                }
                url.contains("fn_check_operation_status") -> {
                    statusChecks++
                    okJsonResponse(req, 200, """{"applied":true,"operation_id":"op_lost_http_1","status":"APPLIED"}""")
                }
                url.contains("fn_report_device_sync_status") -> okJsonResponse(req, 200, """{"ok":true}""")
                else -> okJsonResponse(req, 200, "{}")
            }
        }

        val http = SupabaseHttpClient.createForTesting(
            ctx,
            OkHttpClient.Builder().addInterceptor(interceptor).build(),
            testSession("uid_emp_1"),
        )
        val result = OfflineSyncWorker.executeSyncQueue(
            cache = cache,
            httpClient = http,
            prefsStore = prefs,
            ownerUid = "uid_emp_1",
            deviceSessionId = "dev_emp_1",
        )

        assertEquals(androidx.work.ListenableWorker.Result.success(), result)
        assertEquals(1, movementAttempts)
        assertEquals(1, statusChecks)
        assertEquals(0, cache.getAllPendingSyncOpsForUser("uid_emp_1", MATHERRAM_ORG_ID).size)
        assertNull(prefs.observeCountDraft("inv_lost_1", "itm_lost_1", "uid_emp_1", MATHERRAM_ORG_ID).first())

        cache.close()
        ctx.deleteDatabase(dbName)
    }

    @Test
    fun supabaseHttpClient_suspendedRefresh403ClearsSessionWithoutDeletingPendingSyncOps(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_auth_403_${UUID.randomUUID()}.db"
        val cache = CatalogLocalCache(ctx, dbName)

        cache.enqueuePendingSyncOp(
            PendingSyncOp(
                operationId = "op_preserve_on_suspend",
                invoiceId = "inv_1",
                itemId = "itm_1",
                opType = SyncOpType.RECORD_MOVEMENT,
                payloadJson = "{}",
                ownerUid = "uid_susp",
                organizationId = MATHERRAM_ORG_ID,
            ),
        )

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            if (req.url.toString().contains("refresh_token")) {
                okJsonResponse(req, 403, """{"message":"Cuenta suspendida o no operativa"}""")
            } else {
                okJsonResponse(req, 200, "{}")
            }
        }

        // Token expired (expOffsetSec = -60) forces refresh on requireValidAccessToken()
        val http = SupabaseHttpClient.createForTesting(
            ctx,
            OkHttpClient.Builder().addInterceptor(interceptor).build(),
            testSession("uid_susp", expOffsetSec = -60L),
        )
        assertNotNull(http.session.value)

        var caught: SupabaseException? = null
        try {
            http.requireValidAccessToken()
        } catch (e: SupabaseException) {
            caught = e
        }

        assertNotNull(caught)
        assertEquals(403, caught!!.httpStatus)
        assertNull("Auth session must clear when refresh returns 403", http.session.value)
        assertEquals(
            "Pending offline sync ops must NEVER be deleted when auth session clears",
            1,
            cache.getAllPendingSyncOpsForUser("uid_susp", MATHERRAM_ORG_ID).size,
        )

        cache.close()
        ctx.deleteDatabase(dbName)
    }

    @Test
    fun tasksAnnouncementsRepository_rejects403OnAnnouncementReadWithoutQueueingOffline(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_ann_403_${UUID.randomUUID()}.db"
        val cache = CatalogLocalCache(ctx, dbName)

        val interceptor = Interceptor { chain ->
            okJsonResponse(chain.request(), 403, """{"message":"Acceso denegado: comunicado no dirigido a este empleado"}""")
        }
        val http = SupabaseHttpClient.createForTesting(
            ctx,
            OkHttpClient.Builder().addInterceptor(interceptor).build(),
            testSession("uid_emp_1"),
        )
        val repo = TasksAnnouncementsRepository(ctx, cache, httpClientOverride = http)
        val actor = UserAccount(
            id = "uid_emp_1",
            userId = "uid_emp_1",
            username = "ana",
            displayName = "Ana",
            role = UserRole.EMPLOYEE.name,
            active = true,
            status = UserStatus.ACTIVE.name,
            organizationId = MATHERRAM_ORG_ID,
        )

        val ann = AnnouncementItem(
            id = "ann_restricted_1",
            title = "Aviso restringido",
            message = "Solo destinatarios",
        )
        val res = repo.markAnnouncementRead(actor, announcement = ann, confirm = true)
        assertTrue("403 must fail rather than queueing offline", res.isFailure)
        assertEquals(0, cache.getAllPendingSyncOpsForUser("uid_emp_1", MATHERRAM_ORG_ID).size)

        cache.close()
        ctx.deleteDatabase(dbName)
    }

    @Test
    fun cfdiXmlParser_preservesFractionalQuantitiesPricesTaxesAndNeverUsesClaveProdServ() {
        val cfdiXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <cfdi:Comprobante xmlns:cfdi="http://www.sat.gob.mx/cfd/4"
                              xmlns:tfd="http://www.sat.gob.mx/TimbreFiscalDigital"
                              Version="4.0" Serie="A" Folio="4502" Fecha="2026-12-26T10:15:00">
              <cfdi:Emisor Rfc="TMA990101AAA" Nombre="TRUPER SA DE CV"/>
              <cfdi:Conceptos>
                <cfdi:Concepto ClaveProdServ="27111701"
                               NoIdentificacion=""
                               Cantidad="2.50"
                               ClaveUnidad="KGM"
                               Unidad="KG"
                               Descripcion="CLAVO ESTANDAR 2 1/2 PULGADAS"
                               ValorUnitario="125.50"
                               Importe="313.75"
                               Descuento="10.00">
                  <cfdi:Impuestos>
                    <cfdi:Traslados>
                      <cfdi:Traslado Base="303.75" Impuesto="002" TipoFactor="Tasa" TasaOCuota="0.160000" Importe="48.60"/>
                    </cfdi:Traslados>
                  </cfdi:Impuestos>
                </cfdi:Concepto>
              </cfdi:Conceptos>
              <cfdi:Complemento>
                <tfd:TimbreFiscalDigital UUID="123E4567-E89B-12D3-A456-426614174000"/>
              </cfdi:Complemento>
            </cfdi:Comprobante>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val draft = CfdiXmlParser.parseBytes("factura_a4502.xml", cfdiXml).getOrThrow()
        assertEquals("A-4502", draft.folio)
        assertEquals("TMA990101AAA", draft.supplierRfc)
        assertEquals("123E4567-E89B-12D3-A456-426614174000", draft.fiscalUuid)
        assertEquals(1, draft.items.size)

        val item = draft.items.single()
        assertFalse("ClaveProdServ must NEVER be promoted to productCode", item.productCode == "27111701")
        assertEquals("", item.productCode)
        assertNotNull(item.decimalQuantity)
        assertEquals(2.5, item.decimalQuantity ?: 0.0, 0.0001)
        assertEquals("2.50", item.originalQuantityText)
        assertEquals(125.50, item.unitPrice ?: 0.0, 0.0001)
        assertEquals(313.75, item.lineSubtotal ?: 0.0, 0.0001)
        assertEquals(10.00, item.lineDiscount ?: 0.0, 0.0001)
        assertEquals(48.60, item.lineTax ?: 0.0, 0.0001)
    }

    @Test
    fun spreadsheetParser_parsesOdsAndXlsxLeadingZeros_andRejectsCorruptArchives() {
        // 1. Minimal ODS archive with leading-zero string "00123"
        val odsBytes = ByteArrayOutputStream().use { bos ->
            ZipOutputStream(bos).use { zos ->
                zos.putNextEntry(ZipEntry("content.xml"))
                zos.write(
                    """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
                                             xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0"
                                             xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0">
                      <office:body><office:spreadsheet>
                        <table:table table:name="CatalogoODS">
                          <table:table-row>
                            <table:table-cell><text:p>Producto</text:p></table:table-cell>
                            <table:table-cell><text:p>Codigo1</text:p></table:table-cell>
                            <table:table-cell><text:p>Codigo2</text:p></table:table-cell>
                          </table:table-row>
                          <table:table-row>
                            <table:table-cell><text:p>BROCA SDS PLUS 1/4</text:p></table:table-cell>
                            <table:table-cell office:value-type="string"><text:p>00123</text:p></table:table-cell>
                            <table:table-cell office:value-type="string"><text:p>7501234500123</text:p></table:table-cell>
                          </table:table-row>
                        </table:table>
                      </office:spreadsheet></office:body>
                    </office:document-content>
                    """.trimIndent().toByteArray(Charsets.UTF_8),
                )
                zos.closeEntry()
            }
            bos.toByteArray()
        }
        val odsParsed = SpreadsheetParser.parseBytes("catalogo.ods", odsBytes).getOrThrow()
        assertEquals(ImportSourceFormat.ODS, odsParsed.format)
        assertEquals(64, odsParsed.rawFileSha256.length)
        assertEquals(listOf("Producto", "Codigo1", "Codigo2"), odsParsed.sheets.single().headers)
        assertEquals("00123", odsParsed.sheets.single().rows[0][1])

        // 2. Minimal XLSX archive with custom zero-pad formatCode="00000" on numeric value 45 -> "00045"
        val xlsxBytes = ByteArrayOutputStream().use { bos ->
            ZipOutputStream(bos).use { zos ->
                fun put(name: String, xml: String) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(xml.trimIndent().toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                put(
                    "[Content_Types].xml",
                    """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/></Types>""",
                )
                put(
                    "xl/workbook.xml",
                    """<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Hoja1" sheetId="1" r:id="rId1"/></sheets></workbook>""",
                )
                put(
                    "xl/_rels/workbook.xml.rels",
                    """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>""",
                )
                put(
                    "xl/styles.xml",
                    """
                    <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                      <numFmts count="1"><numFmt numFmtId="164" formatCode="00000"/></numFmts>
                      <cellXfs count="2">
                        <xf numFmtId="0" fontId="0" fillId="0" borderId="0"/>
                        <xf numFmtId="164" applyNumberFormat="1" fontId="0" fillId="0" borderId="0"/>
                      </cellXfs>
                    </styleSheet>
                    """,
                )
                put(
                    "xl/worksheets/sheet1.xml",
                    """
                    <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                      <sheetData>
                        <row r="1"><c r="A1" t="inlineStr"><is><t>Nombre</t></is></c><c r="B1" t="inlineStr"><is><t>Clave</t></is></c></row>
                        <row r="2"><c r="A2" t="inlineStr"><is><t>TAQUETE EXPANSIVO</t></is></c><c r="B2" s="1"><v>45</v></c></row>
                      </sheetData>
                    </worksheet>
                    """,
                )
            }
            bos.toByteArray()
        }
        val xlsxParsed = SpreadsheetParser.parseBytes("catalogo.xlsx", xlsxBytes).getOrThrow()
        assertEquals(ImportSourceFormat.XLSX, xlsxParsed.format)
        assertEquals(listOf("Nombre", "Clave"), xlsxParsed.sheets.single().headers)
        assertEquals("00045", xlsxParsed.sheets.single().rows[0][1])

        // 3. Corrupt XLSX/XLS bytes must be strictly rejected (never silently parsed as CSV!)
        val corruptBytes = "esto,no,es,un,zip\nfila2,valor,x,y\n".toByteArray(Charsets.UTF_8)
        assertTrue(SpreadsheetParser.parseBytes("danado.xlsx", corruptBytes).isFailure)
        assertTrue(SpreadsheetParser.parseBytes("danado.xls", corruptBytes).isFailure)
    }

    @Test
    fun receptionRepository_attachPdfToExistingXmlInvoiceRejectsMismatchedRfcBeforeUpload(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        if (FirebaseApp.getApps(ctx).isEmpty()) {
            FirebaseApp.initializeApp(ctx)
        }
        var driveUploadCount = 0
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            when {
                url.contains("/rest/v1/invoices") -> okJsonResponse(
                    req,
                    200,
                    JSONArray().put(
                        JSONObject().apply {
                            put("id", "inv_xml_1")
                            put("folio", "F-800")
                            put("supplier_name", "TRUPER SA")
                            put("supplier_rfc", "TMA990101AAA")
                            put("fiscal_uuid", "11111111-2222-3333-4444-555555555555")
                            put("status", "IN_PROGRESS")
                        },
                    ).toString(),
                )
                url.contains("drive-proxy") -> {
                    driveUploadCount++
                    okJsonResponse(req, 200, "{}")
                }
                else -> okJsonResponse(req, 200, "{}")
            }
        }
        val http = SupabaseHttpClient.createForTesting(
            ctx,
            OkHttpClient.Builder().addInterceptor(interceptor).build(),
            testSession("uid_sup_1"),
        )
        val repo = ReceptionRepository(
            db = FirebaseFirestore.getInstance(),
            auth = FirebaseAuth.getInstance(),
            appContext = ctx,
            httpClientOverride = http,
        )
        val sup = UserAccount(
            id = "uid_sup_1",
            userId = "uid_sup_1",
            username = "sup",
            displayName = "Supervisor",
            role = UserRole.SUPERVISOR.name,
            active = true,
            status = UserStatus.ACTIVE.name,
            organizationId = MATHERRAM_ORG_ID,
        )
        val dummyPdf = File(ctx.cacheDir, "other_supplier_${UUID.randomUUID()}.pdf").apply {
            writeText("%PDF-1.4\nDummy\n")
        }

        val mismatchResult = repo.attachPdfToExistingXmlInvoice(
            actor = sup,
            invoiceId = "inv_xml_1",
            pdfFileName = dummyPdf.name,
            localPdfPath = dummyPdf.absolutePath,
            pageCount = 1,
            extractedSupplierRfc = "OTR010101BBB",
            extractedFolio = "F-800",
            extractedFiscalUuid = "11111111-2222-3333-4444-555555555555",
        )
        assertTrue(mismatchResult.isFailure)
        assertTrue(mismatchResult.exceptionOrNull()?.message.orEmpty().contains("otro RFC"))
        assertEquals("No PDF should be uploaded to Drive on RFC mismatch", 0, driveUploadCount)

        dummyPdf.delete()
    }

    @Test
    fun pdfOptimizer_and_realtimeLifecycle_preserveContentAndPauseInBackground() {
        // Invalid PDF rejected cleanly
        val badRes = PdfOptimizer.optimizePdfBytes("not a pdf".toByteArray())
        assertEquals(PdfOptimizationStatus.INVALID_INPUT, badRes.status)

        // Realtime foreground/background lifecycle keeps activeConnectionCount at 0 when backgrounded
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val http = SupabaseHttpClient.createForTesting(
            ctx,
            OkHttpClient.Builder().build(),
            testSession("uid_rt_1"),
        )
        val rt = SupabaseRealtimeClient(http)
        rt.setAppInForeground(false)
        rt.connectForInvoice("inv_test_1")
        assertEquals(0, rt.activeConnectionCount.value)
        rt.disconnect()
    }

    @Test
    fun reportsHistoryScreen_showsLoadMoreButtonWhenHasMoreInvoicesAndTriggersCallback() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        if (FirebaseApp.getApps(ctx).isEmpty()) {
            FirebaseApp.initializeApp(ctx)
        }
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val activeNet = cm.activeNetwork
        if (activeNet != null) {
            val caps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
            org.robolectric.Shadows.shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            org.robolectric.Shadows.shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            org.robolectric.Shadows.shadowOf(cm).setNetworkCapabilities(activeNet, caps)
        }
        val firestore = FirebaseFirestore.getInstance()
        val auth = FirebaseAuth.getInstance()
        val prefs = LocalPreferencesStore(ctx)
        val cache = CatalogLocalCache.getInstance(ctx)
        val receptionRepo = ReceptionRepository(db = firestore, auth = auth, appContext = ctx)
        val opsRepo = ReceptionOperationsRepository(receptionRepo, cache)
        val catalogRepo = ProductCatalogRepository(db = firestore, auth = auth, localCache = cache, appContext = ctx)
        val userRepo = UserRepository(firestore, auth, ctx)
        val vm = MainViewModel(
            currentUserId = "uid_admin_rep",
            userRepository = userRepo,
            receptionRepository = receptionRepo,
            operationsRepository = opsRepo,
            catalogRepository = catalogRepo,
            pdfExtractor = LocalInvoiceExtractor(ctx),
            reportExporter = ReportExporter(ctx),
            preferencesStore = prefs,
            networkMonitor = NetworkMonitor(ctx),
            isPreviewMode = true,
            appContext = ctx,
        )
        val admin = PreviewSeedData.previewUser(UserRole.ADMIN)
        var loadMoreClicked = false

        composeRule.setContent {
            MatherramAppTheme(darkTheme = false) {
                ReportsHistoryScreen(
                    account = admin,
                    viewModel = vm,
                    onOpenInvoice = {},
                    hasMoreInvoices = true,
                    isLoadingMoreInvoices = false,
                    onLoadMoreInvoices = { loadMoreClicked = true },
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("reports_general_lazy_column")
            .performScrollToNode(hasTestTag("reports_invoices_load_more_button"))
        composeRule.onNodeWithTag("reports_invoices_load_more_button")
            .assertIsDisplayed()
            .performClick()
        assertTrue(loadMoreClicked)

        // Ensure BackupExportResult keeps explicit scope/verified flags
        val fakeClient = GoogleDriveEdgeClient(
            SupabaseHttpClient.createForTesting(
                ctx,
                OkHttpClient.Builder().addInterceptor { chain ->
                    okJsonResponse(
                        chain.request(),
                        200,
                        """{"manifestId":"bkp_1","driveFileId":"gdf_1","folderPath":"MATHERRAM/Respaldos","fileName":"bkp.json.gz","sha256":"abc","compressedBytes":2048,"backupScope":"FULL","verifiedRestoreReady":true,"warnings":[]}""",
                    )
                }.build(),
                testSession("uid_admin_rep"),
            ),
        )
        val bkpRes = runBlocking { fakeClient.triggerBackupToDrive(scope = "FULL", verifyRoundtrip = true).getOrThrow() }
        assertEquals("FULL", bkpRes.backupScope)
        assertTrue(bkpRes.verifiedRestoreReady)
        assertEquals(2048L, bkpRes.byteSize)
    }
}
