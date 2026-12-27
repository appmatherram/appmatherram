import { createServiceAdminClient, jsonResponse, requireStaffUser } from "../_shared/auth.ts";
import {
  buildCanonicalFolderSegments,
  deletePrivateFileFromDrive,
  ensureDriveFolderHierarchy,
  getDriveAccessToken,
  uploadPrivateFileToDrive,
} from "../_shared/driveClient.ts";

type BackupScope = "OPERATIONAL" | "FULL";

const SCHEMA_VERSION = "202612260002";

const ALL_TABLES = [
  "organizations",
  "warehouses",
  "users",
  "access_requests",
  "operational_settings",
  "catalog_versions",
  "products",
  "product_code_index",
  "product_modification_logs",
  "inventory_import_batches",
  "catalog_batch_idempotency",
  "supplier_mappings",
  "supplier_parsing_rules",
  "barcode_mappings",
  "drive_folders_cache",
  "drive_folder_write_leases",
  "drive_files",
  "invoices",
  "invoice_documents",
  "invoice_items",
  "invoice_duplicate_audit_notes",
  "reception_participants",
  "reception_movements",
  "reception_allocations",
  "reception_closure_snapshots",
  "physical_lot_reservations",
  "count_locks",
  "device_sync_heartbeats",
  "evidence_photos",
  "incidents",
  "tasks",
  "task_instruction_versions",
  "task_assignments",
  "task_evidences",
  "task_events",
  "announcements",
  "announcement_targets",
  "announcement_reads",
  "notifications",
  "deleted_entity_tombstones",
  "drive_deletion_queue",
  "drive_folder_deletion_queue",
  "operation_ids",
  "backup_manifests",
  "audit_logs",
] as const;

const OPERATIONAL_EXCLUDED_TABLES = new Set<string>([
  "products",
  "product_code_index",
  "operation_ids",
  "count_locks",
  "catalog_batch_idempotency",
]);

const CHILD_ORG_FILTER_VIA_INVOICE = new Set<string>([
  "invoice_documents",
  "invoice_items",
  "reception_participants",
  "reception_allocations",
]);

const KEYSET_COLUMN_BY_TABLE: Record<string, string | null> = {
  products: "internal_product_id",
  product_code_index: "code_key",
  drive_folders_cache: "folder_path",
  operation_ids: "operation_id",
  announcement_targets: null, // composite PK (announcement_id, user_id)
};

function sanitizeBackupError(raw: unknown): string {
  const msg = String(raw ?? "").trim();
  if (!msg) return "No se pudo completar el respaldo. Inténtalo nuevamente.";
  const lower = msg.toLowerCase();
  if (lower.includes("sqlstate") || lower.includes("pgrst") || lower.includes("relation \"") || lower.includes("column \"")) {
    return "No se pudo completar el respaldo por un error temporal de base de datos.";
  }
  return msg.length > 240 ? `${msg.slice(0, 237)}...` : msg;
}

async function sha256Hex(bytes: Uint8Array): Promise<string> {
  const hashBuffer = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(hashBuffer))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

function sanitizeRow(tableName: string, row: Record<string, unknown>): Record<string, unknown> {
  if (tableName !== "users") return row;
  const { fcm_token: _omittedToken, ...safeUser } = row;
  return safeUser;
}

async function verifySnapshotRoundtrip(params: {
  payloadBytes: Uint8Array;
  compressed: boolean;
  expectedOrgId: string;
  expectedScope: BackupScope;
  expectedDigestHex: string;
}): Promise<boolean> {
  const computedDigest = await sha256Hex(params.payloadBytes);
  if (computedDigest !== params.expectedDigestHex) {
    throw new Error("Falló la verificación SHA-256 del respaldo generado.");
  }
  let rawBytes = params.payloadBytes;
  if (params.compressed) {
    if (typeof DecompressionStream === "undefined") {
      return false;
    }
    const decompressedStream = new Blob([params.payloadBytes])
      .stream()
      .pipeThrough(new DecompressionStream("gzip"));
    const buf = await new Response(decompressedStream).arrayBuffer();
    rawBytes = new Uint8Array(buf);
  }
  const parsed = JSON.parse(new TextDecoder().decode(rawBytes)) as Record<string, unknown>;
  if (
    parsed.organization_id !== params.expectedOrgId ||
    parsed.backup_scope !== params.expectedScope ||
    !parsed.tables ||
    typeof parsed.tables !== "object"
  ) {
    throw new Error("La verificación de estructura del respaldo resultó inconsistente.");
  }
  return true;
}

Deno.serve(async (req: Request) => {
  try {
    if (req.method !== "POST") {
      return jsonResponse({ error: "Método no permitido. Usa POST." }, 405);
    }

    const cronSecret = (Deno.env.get("BACKUP_CRON_SECRET") ?? "").trim();
    const incomingCronSecret = (req.headers.get("x-cron-secret") ?? "").trim();

    let triggeredByUid: string | null = null;
    let triggeredBySource = "ADMIN";
    let targetOrgId = "matherram";
    let adminClient = createServiceAdminClient();

    if (cronSecret && incomingCronSecret && cronSecret === incomingCronSecret) {
      triggeredBySource = "CRON";
      targetOrgId = "matherram";
    } else {
      const authResult = await requireStaffUser(req, ["ADMIN"]);
      if (authResult instanceof Response) return authResult;
      triggeredByUid = authResult.staff.userId;
      targetOrgId = authResult.staff.organizationId;
      adminClient = authResult.adminClient;
    }

    let requestedScopeRaw = "";
    try {
      const body = (await req.json()) as Record<string, unknown>;
      requestedScopeRaw = String(body?.backupScope ?? body?.backup_scope ?? body?.scope ?? "").trim().toUpperCase();
    } catch {
      requestedScopeRaw = "";
    }
    const backupScope: BackupScope = requestedScopeRaw === "OPERATIONAL" ? "OPERATIONAL" : "FULL";
    const selectedTables = ALL_TABLES.filter((tbl) =>
      backupScope === "FULL" ? true : !OPERATIONAL_EXCLUDED_TABLES.has(tbl),
    );

    const rowCounts: Record<string, number> = {};
    let orgInvoiceIds: Set<string> = new Set();
    const orgUserIds: Set<string> = new Set();
    let uncompressedByteSize = 0;

    const encoder = new TextEncoder();
    const generatedAt = new Date().toISOString();

    const jsonStream = new ReadableStream<Uint8Array>({
      async start(controller) {
        const enqueueText = (chunk: string) => {
          const encoded = encoder.encode(chunk);
          uncompressedByteSize += encoded.byteLength;
          controller.enqueue(encoded);
        };

        try {
          const headerJson = JSON.stringify({
            backup_format: "matherram-pg-snapshot-v3",
            schema_version: SCHEMA_VERSION,
            backup_scope: backupScope,
            generated_at: generatedAt,
            organization_id: targetOrgId,
          });
          enqueueText(`${headerJson.slice(0, -1)},"tables":{`);

          let firstTable = true;
          for (const table of selectedTables) {
            if (!firstTable) enqueueText(",");
            firstTable = false;
            enqueueText(`${JSON.stringify(table)}:[`);

            let tableCount = 0;
            let firstRow = true;

            const pushRow = (rowObj: Record<string, unknown>) => {
              if (!firstRow) enqueueText(",");
              firstRow = false;
              enqueueText(JSON.stringify(rowObj));
              tableCount++;
            };

            if (!(CHILD_ORG_FILTER_VIA_INVOICE.has(table) && orgInvoiceIds.size === 0)) {
              const pageSize = 1000;
              const pkColumn = table in KEYSET_COLUMN_BY_TABLE ? KEYSET_COLUMN_BY_TABLE[table] : "id";

              if (pkColumn === null) {
                let offset = 0;
                while (true) {
                  const { data, error } = await adminClient
                    .from(table)
                    .select("*")
                    .eq("organization_id", targetOrgId)
                    .order("announcement_id", { ascending: true })
                    .order("user_id", { ascending: true })
                    .range(offset, offset + pageSize - 1);
                  if (error) {
                    throw new Error(`Error exportando tabla ${table}: ${error.message}`);
                  }
                  const batch = (data ?? []) as Array<Record<string, unknown>>;
                  for (const row of batch) {
                    pushRow(sanitizeRow(table, row));
                  }
                  if (batch.length < pageSize) break;
                  offset += pageSize;
                }
              } else {
                let lastPk: string | null = null;
                while (true) {
                  let query = adminClient.from(table).select("*");
                  if (table === "organizations") {
                    query = query.eq("id", targetOrgId);
                  } else if (!CHILD_ORG_FILTER_VIA_INVOICE.has(table)) {
                    query = query.eq("organization_id", targetOrgId);
                  }
                  query = query.order(pkColumn, { ascending: true });
                  if (lastPk !== null) {
                    query = query.gt(pkColumn, lastPk);
                  }
                  const { data, error } = await query.limit(pageSize);
                  if (error) {
                    throw new Error(`Error exportando tabla ${table}: ${error.message}`);
                  }
                  const batch = (data ?? []) as Array<Record<string, unknown>>;
                  if (batch.length === 0) break;

                  for (const row of batch) {
                    if (CHILD_ORG_FILTER_VIA_INVOICE.has(table)) {
                      if (orgInvoiceIds.has(String(row.invoice_id ?? ""))) {
                        pushRow(sanitizeRow(table, row));
                      }
                    } else {
                      const cleanRow = sanitizeRow(table, row);
                      if (table === "invoices" && row.id != null) {
                        orgInvoiceIds.add(String(row.id));
                      }
                      if (table === "users" && row.id != null) {
                        orgUserIds.add(String(row.id));
                      }
                      pushRow(cleanRow);
                    }
                  }

                  const nextPkRaw = batch[batch.length - 1]?.[pkColumn];
                  const nextPk = nextPkRaw == null ? null : String(nextPkRaw);
                  if (batch.length < pageSize || nextPk === null || nextPk === lastPk) {
                    break;
                  }
                  lastPk = nextPk;
                }
              }
            }

            enqueueText("]");
            rowCounts[table] = tableCount;
          }

          enqueueText("}");

          if (backupScope === "FULL") {
            enqueueText(',"auth_users":[');
            let authCount = 0;
            let firstAuth = true;
            let page = 1;
            const perPage = 1000;
            while (true) {
              const { data: authPage, error: authListErr } = await adminClient.auth.admin.listUsers({
                page,
                perPage,
              });
              if (authListErr) {
                throw new Error(`Error exportando cuentas Auth: ${authListErr.message}`);
              }
              const authUsers = authPage?.users ?? [];
              for (const au of authUsers) {
                if (!orgUserIds.has(au.id)) continue;
                const safeAuth = {
                  id: au.id,
                  email: au.email ?? null,
                  created_at: au.created_at ?? null,
                  last_sign_in_at: au.last_sign_in_at ?? null,
                  email_confirmed_at: au.email_confirmed_at ?? null,
                  user_metadata: au.user_metadata ?? {},
                };
                if (!firstAuth) enqueueText(",");
                firstAuth = false;
                enqueueText(JSON.stringify(safeAuth));
                authCount++;
              }
              if (authUsers.length < perPage) break;
              page++;
            }
            enqueueText("]");
            rowCounts["auth_users"] = authCount;
          }

          enqueueText("}");
          controller.close();
        } catch (streamErr) {
          controller.error(streamErr);
        }
      },
    });

    const supportsGzip = typeof CompressionStream !== "undefined";
    const outputStream = supportsGzip
      ? jsonStream.pipeThrough(new CompressionStream("gzip"))
      : jsonStream;

    const bytes = new Uint8Array(await new Response(outputStream).arrayBuffer());
    const mimeType = supportsGzip ? "application/gzip" : "application/json";
    const extension = supportsGzip ? "json.gz" : "json";
    const digestHex = await sha256Hex(bytes);

    const verifiedRestoreReady = await verifySnapshotRoundtrip({
      payloadBytes: bytes,
      compressed: supportsGzip,
      expectedOrgId: targetOrgId,
      expectedScope: backupScope,
      expectedDigestHex: digestHex,
    });

    const timestampTag = new Date().toISOString().replace(/[:.]/g, "-");
    const scopeSlug = backupScope === "OPERATIONAL" ? "operativo" : "completo";
    const fileName = `${targetOrgId}_respaldo_${scopeSlug}_${timestampTag}.${extension}`;

    const segments = buildCanonicalFolderSegments({ category: "RESPALDO" });
    const { folderId, folderPath } = await ensureDriveFolderHierarchy(adminClient, segments, targetOrgId);
    const accessToken = await getDriveAccessToken();
    const uploaded = await uploadPrivateFileToDrive({
      accessToken,
      folderId,
      fileName,
      mimeType,
      bytes,
      appProperties: {
        app: "MATHERRAM",
        organization_id: targetOrgId,
        category: "RESPALDO",
        backup_scope: backupScope,
        schema_version: SCHEMA_VERSION,
        sha256: digestHex,
        compression: supportsGzip ? "gzip" : "none",
      },
    });

    const driveRowId = `drv_${crypto.randomUUID().replace(/-/g, "")}`;
    const { error: driveInsErr } = await adminClient.from("drive_files").insert({
      id: driveRowId,
      drive_file_id: uploaded.driveFileId,
      drive_folder_id: folderId,
      folder_path: folderPath,
      file_name: fileName,
      mime_type: mimeType,
      byte_size: uploaded.byteSize,
      sha256_hash: digestHex,
      category: "RESPALDO",
      uploaded_by_uid: triggeredByUid,
      organization_id: targetOrgId,
    });
    if (driveInsErr) {
      try {
        await deletePrivateFileFromDrive(uploaded.driveFileId);
      } catch (cleanupErr) {
        console.warn("[backup-export] Drive rollback failed:", cleanupErr instanceof Error ? cleanupErr.message : String(cleanupErr));
      }
      throw new Error(`Error registrando respaldo en drive_files: ${driveInsErr.message}`);
    }

    const manifestId = `bkp_${crypto.randomUUID().replace(/-/g, "")}`;
    const { error: manifestErr } = await adminClient.from("backup_manifests").insert({
      id: manifestId,
      drive_file_id: driveRowId,
      file_name: fileName,
      sha256_hash: digestHex,
      byte_size: uploaded.byteSize,
      row_counts: rowCounts,
      backup_scope: backupScope,
      verified_restore_ready: verifiedRestoreReady,
      schema_version: SCHEMA_VERSION,
      triggered_by_uid: triggeredByUid,
      triggered_by_source: triggeredBySource,
      organization_id: targetOrgId,
    });
    if (manifestErr) {
      const { error: delRowErr } = await adminClient
        .from("drive_files")
        .delete()
        .eq("id", driveRowId)
        .eq("organization_id", targetOrgId);
      if (delRowErr) {
        console.warn("[backup-export] drive_files rollback failed:", delRowErr.message);
      }
      try {
        await deletePrivateFileFromDrive(uploaded.driveFileId);
      } catch (cleanupErr) {
        console.warn("[backup-export] Drive rollback after manifest error failed:", cleanupErr instanceof Error ? cleanupErr.message : String(cleanupErr));
      }
      throw new Error(`Error registrando manifiesto de respaldo: ${manifestErr.message}`);
    }

    return jsonResponse({
      manifestId,
      driveFileId: uploaded.driveFileId,
      folderPath,
      fileName,
      mimeType,
      compression: supportsGzip ? "gzip" : "none",
      backupScope,
      verifiedRestoreReady,
      schemaVersion: SCHEMA_VERSION,
      uncompressedByteSize,
      sha256: digestHex,
      byteSize: uploaded.byteSize,
      compressedBytes: uploaded.byteSize,
      rowCounts,
      tableCounts: rowCounts,
    }, 201);
  } catch (err) {
    const rawMessage = err instanceof Error ? err.message : "Error generando respaldo.";
    console.error("[backup-export]", rawMessage);
    return jsonResponse({ error: sanitizeBackupError(rawMessage) }, 500);
  }
});
