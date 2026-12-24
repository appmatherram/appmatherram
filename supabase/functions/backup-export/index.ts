import { createServiceAdminClient, jsonResponse, requireStaffUser } from "../_shared/auth.ts";
import {
  buildCanonicalFolderSegments,
  deletePrivateFileFromDrive,
  ensureDriveFolderHierarchy,
  getDriveAccessToken,
  uploadPrivateFileToDrive,
} from "../_shared/driveClient.ts";

async function sha256Hex(bytes: Uint8Array): Promise<string> {
  const hashBuffer = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(hashBuffer))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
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

    const tables = [
      "organizations",
      "warehouses",
      "users",
      "access_requests",
      "operational_settings",
      "catalog_versions",
      "products",
      "product_modification_logs",
      "inventory_import_batches",
      "supplier_mappings",
      "supplier_parsing_rules",
      "barcode_mappings",
      "drive_folders_cache",
      "drive_files",
      "invoices",
      "invoice_documents",
      "invoice_items",
      "reception_participants",
      "reception_movements",
      "reception_allocations",
      "reception_closure_snapshots",
      "physical_lot_reservations",
      "count_locks",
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
      "backup_manifests",
      "audit_logs",
    ] as const;

    const childOrgFilterViaInvoice = new Set([
      "invoice_documents",
      "invoice_items",
      "reception_participants",
      "reception_allocations",
    ]);

    const snapshot: Record<string, unknown> = {
      backup_format: "matherram-pg-snapshot-v2",
      generated_at: new Date().toISOString(),
      organization_id: targetOrgId,
      tables: {},
    };
    const rowCounts: Record<string, number> = {};
    const tablesObj = snapshot.tables as Record<string, unknown[]>;
    let orgInvoiceIds: Set<string> | null = null;

    for (const table of tables) {
      const allRows: unknown[] = [];
      let offset = 0;
      const pageSize = 1000;
      while (true) {
        let query = adminClient.from(table).select("*");
        if (table === "organizations") {
          query = query.eq("id", targetOrgId);
        } else if (!childOrgFilterViaInvoice.has(table)) {
          query = query.eq("organization_id", targetOrgId);
        }
        const { data, error } = await query.range(offset, offset + pageSize - 1);
        if (error) {
          throw new Error(`Error exportando tabla ${table}: ${error.message}`);
        }
        const batch = (data ?? []) as Array<Record<string, unknown>>;
        const sanitizeRow = (row: Record<string, unknown>) => {
          if (table !== "users") return row;
          const { fcm_token: _omittedToken, ...safeUser } = row;
          return safeUser;
        };
        if (childOrgFilterViaInvoice.has(table) && orgInvoiceIds !== null) {
          for (const row of batch) {
            if (orgInvoiceIds.has(String(row.invoice_id ?? ""))) {
              allRows.push(sanitizeRow(row));
            }
          }
        } else {
          for (const row of batch) {
            allRows.push(sanitizeRow(row));
          }
        }
        if (batch.length < pageSize) break;
        offset += pageSize;
      }
      if (table === "invoices") {
        orgInvoiceIds = new Set(allRows.map((r) => String((r as Record<string, unknown>).id ?? "")));
      }
      tablesObj[table] = allRows;
      rowCounts[table] = allRows.length;
    }

    const jsonString = JSON.stringify(snapshot);
    const bytes = new TextEncoder().encode(jsonString);
    const digestHex = await sha256Hex(bytes);
    const timestampTag = new Date().toISOString().replace(/[:.]/g, "-");
    const fileName = `${targetOrgId}_respaldo_${timestampTag}.json`;

    const segments = buildCanonicalFolderSegments({ category: "RESPALDO" });
    const { folderId, folderPath } = await ensureDriveFolderHierarchy(adminClient, segments, targetOrgId);
    const accessToken = await getDriveAccessToken();
    const uploaded = await uploadPrivateFileToDrive({
      accessToken,
      folderId,
      fileName,
      mimeType: "application/json",
      bytes,
      appProperties: {
        app: "MATHERRAM",
        organization_id: targetOrgId,
        category: "RESPALDO",
      },
    });

    const driveRowId = `drv_${crypto.randomUUID().replace(/-/g, "")}`;
    const { error: driveInsErr } = await adminClient.from("drive_files").insert({
      id: driveRowId,
      drive_file_id: uploaded.driveFileId,
      drive_folder_id: folderId,
      folder_path: folderPath,
      file_name: fileName,
      mime_type: "application/json",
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
      sha256: digestHex,
      byteSize: uploaded.byteSize,
      rowCounts,
    }, 201);
  } catch (err) {
    const message = err instanceof Error ? err.message : "Error generando respaldo.";
    console.error("[backup-export]", message);
    return jsonResponse({ error: message }, 500);
  }
});
