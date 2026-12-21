import { createServiceAdminClient, jsonResponse, requireStaffUser } from "../_shared/auth.ts";
import {
  buildCanonicalFolderSegments,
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
    let adminClient = createServiceAdminClient();

    if (cronSecret && incomingCronSecret && cronSecret === incomingCronSecret) {
      triggeredBySource = "CRON";
    } else {
      const authResult = await requireStaffUser(req, ["ADMIN"]);
      if (authResult instanceof Response) return authResult;
      triggeredByUid = authResult.staff.userId;
      adminClient = authResult.adminClient;
    }

    const tables = [
      "organizations",
      "users",
      "access_requests",
      "operational_settings",
      "catalog_versions",
      "products",
      "supplier_mappings",
      "supplier_parsing_rules",
      "barcode_mappings",
      "invoices",
      "invoice_documents",
      "invoice_items",
      "reception_participants",
      "reception_movements",
      "reception_allocations",
      "evidence_photos",
      "incidents",
      "drive_files",
      "audit_logs",
    ] as const;

    const snapshot: Record<string, unknown> = {
      backup_format: "matherram-pg-snapshot-v1",
      generated_at: new Date().toISOString(),
      organization_id: "matherram",
      tables: {},
    };
    const rowCounts: Record<string, number> = {};
    const tablesObj = snapshot.tables as Record<string, unknown[]>;

    for (const table of tables) {
      const allRows: unknown[] = [];
      let offset = 0;
      const pageSize = 1000;
      while (true) {
        const { data, error } = await adminClient
          .from(table)
          .select("*")
          .range(offset, offset + pageSize - 1);
        if (error) {
          throw new Error(`Error exportando tabla ${table}: ${error.message}`);
        }
        const batch = data ?? [];
        allRows.push(...batch);
        if (batch.length < pageSize) break;
        offset += pageSize;
      }
      tablesObj[table] = allRows;
      rowCounts[table] = allRows.length;
    }

    const jsonString = JSON.stringify(snapshot);
    const bytes = new TextEncoder().encode(jsonString);
    const digestHex = await sha256Hex(bytes);
    const timestampTag = new Date().toISOString().replace(/[:.]/g, "-");
    const fileName = `matherram_respaldo_${timestampTag}.json`;

    const segments = buildCanonicalFolderSegments({ category: "RESPALDO" });
    const { folderId, folderPath } = await ensureDriveFolderHierarchy(adminClient, segments, "matherram");
    const accessToken = await getDriveAccessToken();
    const uploaded = await uploadPrivateFileToDrive({
      accessToken,
      folderId,
      fileName,
      mimeType: "application/json",
      bytes,
      appProperties: {
        app: "MATHERRAM",
        organization_id: "matherram",
        category: "RESPALDO",
      },
    });

    const driveRowId = `drv_${crypto.randomUUID().replace(/-/g, "")}`;
    await adminClient.from("drive_files").insert({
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
      organization_id: "matherram",
    });

    const manifestId = `bkp_${crypto.randomUUID().replace(/-/g, "")}`;
    await adminClient.from("backup_manifests").insert({
      id: manifestId,
      drive_file_id: driveRowId,
      file_name: fileName,
      sha256_hash: digestHex,
      byte_size: uploaded.byteSize,
      row_counts: rowCounts,
      triggered_by_uid: triggeredByUid,
      triggered_by_source: triggeredBySource,
      organization_id: "matherram",
    });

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
