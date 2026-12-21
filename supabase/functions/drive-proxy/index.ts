import { requireStaffUser, jsonResponse } from "../_shared/auth.ts";
import {
  buildCanonicalFolderSegments,
  deletePrivateFileFromDrive,
  downloadPrivateFileFromDrive,
  ensureDriveFolderHierarchy,
  getDriveAccessToken,
  getDriveStorageQuota,
  isDriveOAuthConfigured,
  uploadPrivateFileToDrive,
} from "../_shared/driveClient.ts";

async function sha256Hex(bytes: Uint8Array): Promise<string> {
  const hashBuffer = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(hashBuffer))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

function decodeBase64(b64: string): Uint8Array {
  const bin = atob(b64);
  const bytes = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) {
    bytes[i] = bin.charCodeAt(i);
  }
  return bytes;
}

Deno.serve(async (req: Request) => {
  try {
    const authResult = await requireStaffUser(req);
    if (authResult instanceof Response) return authResult;
    const { staff, adminClient } = authResult;

    const url = new URL(req.url);
    const action = url.searchParams.get("action") ?? (req.method === "GET" ? "download" : "upload");

    if (action === "quota") {
      if (staff.role !== "ADMIN" && staff.role !== "SUPERVISOR") {
        return jsonResponse({ error: "Solo Administrador o Supervisor pueden consultar cuota." }, 403);
      }
      const quota = await getDriveStorageQuota();
      return jsonResponse(quota, 200);
    }

    if (action === "download") {
      const fileId = (url.searchParams.get("fileId") ?? "").trim();
      const storagePath = (url.searchParams.get("storagePath") ?? "").trim();
      if (!fileId && !storagePath) {
        return jsonResponse({ error: "Se requiere fileId o storagePath." }, 400);
      }

      let driveFileId = "";
      let mimeType = "application/octet-stream";
      let fileName = "archivo";

      if (fileId) {
        const { data: df } = await adminClient
          .from("drive_files")
          .select("id, drive_file_id, mime_type, file_name")
          .or(`id.eq.${fileId},drive_file_id.eq.${fileId}`)
          .eq("organization_id", staff.organizationId)
          .maybeSingle();
        if (df) {
          driveFileId = df.drive_file_id;
          mimeType = df.mime_type;
          fileName = df.file_name;
        }
      }

      if (!driveFileId && storagePath) {
        if (storagePath.startsWith("drive://")) {
          const idPart = storagePath.slice("drive://".length).split("/")[0];
          const { data: df } = await adminClient
            .from("drive_files")
            .select("id, drive_file_id, mime_type, file_name")
            .or(`id.eq.${idPart},drive_file_id.eq.${idPart}`)
            .eq("organization_id", staff.organizationId)
            .maybeSingle();
          if (df) {
            driveFileId = df.drive_file_id;
            mimeType = df.mime_type;
            fileName = df.file_name;
          }
        } else {
          const { data: ev } = await adminClient
            .from("evidence_photos")
            .select("drive_file_id")
            .eq("storage_path", storagePath)
            .maybeSingle();
          const candidateId = ev?.drive_file_id ?? "";
          if (candidateId) {
            const { data: df } = await adminClient
              .from("drive_files")
              .select("drive_file_id, mime_type, file_name")
              .eq("id", candidateId)
              .maybeSingle();
            if (df) {
              driveFileId = df.drive_file_id;
              mimeType = df.mime_type;
              fileName = df.file_name;
            }
          }
        }
      }

      if (!driveFileId) {
        return jsonResponse({ error: "Archivo no localizado en Google Drive." }, 404);
      }

      const driveRes = await downloadPrivateFileFromDrive(driveFileId);
      const headers = new Headers();
      headers.set("Content-Type", mimeType);
      headers.set("Content-Disposition", `inline; filename="${fileName.replace(/"/g, "")}"`);
      headers.set("Cache-Control", "private, max-age=86400");
      return new Response(driveRes.body, { status: 200, headers });
    }

    if (action === "upload") {
      if (req.method !== "POST") {
        return jsonResponse({ error: "Método no permitido." }, 405);
      }
      const contentType = req.headers.get("content-type") ?? "";
      let fileBytes: Uint8Array;
      let fileName = "documento";
      let mimeType = "application/octet-stream";
      let category: "FACTURA_PDF" | "FACTURA_XML" | "EVIDENCIA_FOTO" | "REPORTE" | "RESPALDO" = "EVIDENCIA_FOTO";
      let supplierName = "";
      let invoiceLabel = "";
      let receptionLabel = "";
      let invoiceId = "";
      let year: number | undefined;
      let month: number | undefined;

      if (contentType.includes("multipart/form-data")) {
        const form = await req.formData();
        const fileEntry = form.get("file");
        if (!(fileEntry instanceof File)) {
          return jsonResponse({ error: "Falta archivo binario en 'file'." }, 400);
        }
        fileBytes = new Uint8Array(await fileEntry.arrayBuffer());
        fileName = String(form.get("fileName") || fileEntry.name || "archivo");
        mimeType = String(form.get("mimeType") || fileEntry.type || "application/octet-stream");
        category = String(form.get("category") || "EVIDENCIA_FOTO") as typeof category;
        supplierName = String(form.get("supplierName") || "");
        invoiceLabel = String(form.get("invoiceLabel") || "");
        receptionLabel = String(form.get("receptionLabel") || "");
        invoiceId = String(form.get("invoiceId") || "");
        const yrRaw = Number(form.get("year") || 0);
        const moRaw = Number(form.get("month") || 0);
        if (yrRaw >= 2000) year = yrRaw;
        if (moRaw >= 1 && moRaw <= 12) month = moRaw;
      } else {
        const payload = await req.json();
        const b64 = String(payload.base64Data ?? "");
        if (!b64) {
          return jsonResponse({ error: "Falta contenido base64Data o multipart." }, 400);
        }
        fileBytes = decodeBase64(b64);
        fileName = String(payload.fileName ?? "archivo");
        mimeType = String(payload.mimeType ?? "application/octet-stream");
        category = String(payload.category ?? "EVIDENCIA_FOTO") as typeof category;
        supplierName = String(payload.supplierName ?? "");
        invoiceLabel = String(payload.invoiceLabel ?? "");
        receptionLabel = String(payload.receptionLabel ?? "");
        invoiceId = String(payload.invoiceId ?? "");
        if (Number(payload.year) >= 2000) year = Number(payload.year);
        if (Number(payload.month) >= 1 && Number(payload.month) <= 12) month = Number(payload.month);
      }

      if (fileBytes.byteLength === 0) {
        return jsonResponse({ error: "El archivo está vacío." }, 400);
      }
      if (fileBytes.byteLength > 25 * 1024 * 1024) {
        return jsonResponse({ error: "El archivo excede el límite operativo de 25 MB." }, 413);
      }

      const allowedCategories = ["FACTURA_PDF", "FACTURA_XML", "EVIDENCIA_FOTO", "REPORTE", "RESPALDO"];
      if (!allowedCategories.includes(category)) {
        return jsonResponse({ error: "Categoría de archivo inválida." }, 400);
      }

      if ((category === "RESPALDO") && staff.role !== "ADMIN") {
        return jsonResponse({ error: "Solo el Administrador puede subir respaldos." }, 403);
      }

      const digestHex = await sha256Hex(fileBytes);
      const { data: existingDup } = await adminClient
        .from("drive_files")
        .select("id, drive_file_id, folder_path, file_name, byte_size, sha256_hash")
        .eq("organization_id", staff.organizationId)
        .eq("sha256_hash", digestHex)
        .limit(1)
        .maybeSingle();

      if (existingDup) {
        return jsonResponse({
          fileId: existingDup.id,
          driveFileId: existingDup.drive_file_id,
          storagePath: `drive://${existingDup.id}/${existingDup.file_name}`,
          folderPath: existingDup.folder_path,
          sha256: existingDup.sha256_hash,
          byteSize: existingDup.byte_size,
          deduplicated: true,
        }, 200);
      }

      const segments = buildCanonicalFolderSegments({
        category,
        year,
        month,
        supplierName,
        invoiceLabel,
        receptionLabel,
      });
      const { folderId, folderPath } = await ensureDriveFolderHierarchy(
        adminClient,
        segments,
        staff.organizationId,
      );
      const accessToken = await getDriveAccessToken();
      const uploaded = await uploadPrivateFileToDrive({
        accessToken,
        folderId,
        fileName,
        mimeType,
        bytes: fileBytes,
      });

      const localRowId = `drv_${crypto.randomUUID().replace(/-/g, "")}`;
      const { error: insertErr } = await adminClient.from("drive_files").insert({
        id: localRowId,
        drive_file_id: uploaded.driveFileId,
        drive_folder_id: folderId,
        folder_path: folderPath,
        file_name: fileName,
        mime_type: mimeType,
        byte_size: uploaded.byteSize,
        sha256_hash: digestHex,
        category,
        invoice_id: invoiceId || null,
        reception_label: receptionLabel || invoiceLabel || null,
        uploaded_by_uid: staff.userId,
        organization_id: staff.organizationId,
      });
      if (insertErr) {
        throw new Error(`No se pudo registrar drive_files: ${insertErr.message}`);
      }

      return jsonResponse({
        fileId: localRowId,
        driveFileId: uploaded.driveFileId,
        storagePath: `drive://${localRowId}/${fileName}`,
        folderPath,
        sha256: digestHex,
        byteSize: uploaded.byteSize,
        deduplicated: false,
      }, 201);
    }

    if (action === "delete_reception") {
      if (req.method !== "POST") {
        return jsonResponse({ error: "Método no permitido." }, 405);
      }
      if (staff.role !== "ADMIN") {
        return jsonResponse({ error: "Solo el Administrador puede eliminar recepciones y sus archivos." }, 403);
      }
      const payload = await req.json().catch(() => ({}));
      const invoiceId = String(payload.invoiceId ?? "").trim();
      const reason = String(payload.reason ?? "").trim();
      if (!invoiceId) {
        return jsonResponse({ error: "Se requiere invoiceId." }, 400);
      }

      const { data: rpcRes, error: rpcErr } = await adminClient.rpc("fn_delete_reception_complete", {
        p_invoice_id: invoiceId,
        p_reason: reason,
        p_actor_uid: staff.userId,
      });
      if (rpcErr) {
        return jsonResponse({ error: rpcErr.message }, 400);
      }

      const driveFileIds = Array.isArray(rpcRes?.drive_file_ids_to_delete)
        ? (rpcRes.drive_file_ids_to_delete as string[])
        : [];
      const storagePathsDeleted = Array.isArray(rpcRes?.storage_paths_deleted)
        ? (rpcRes.storage_paths_deleted as string[])
        : [];

      let driveFilesDeleted = 0;
      const driveErrors: string[] = [];
      if (driveFileIds.length > 0 && isDriveOAuthConfigured()) {
        for (const dfId of driveFileIds) {
          if (!dfId) continue;
          try {
            const res = await deletePrivateFileFromDrive(dfId);
            if (res.deleted || res.notFound) {
              driveFilesDeleted++;
            }
          } catch (delErr) {
            driveErrors.push(delErr instanceof Error ? delErr.message : String(delErr));
          }
        }
      }

      return jsonResponse({
        deleted: true,
        invoiceId,
        folio: String(rpcRes?.folio ?? ""),
        driveRowsDeleted: Number(rpcRes?.drive_rows_deleted ?? 0),
        driveFilesDeleted,
        driveErrors,
        storagePathsDeleted,
      }, 200);
    }

    if (action === "delete_files") {
      if (req.method !== "POST") {
        return jsonResponse({ error: "Método no permitido." }, 405);
      }
      if (staff.role !== "ADMIN" && staff.role !== "SUPERVISOR") {
        return jsonResponse({ error: "Solo Administrador o Supervisor pueden eliminar archivos." }, 403);
      }
      const payload = await req.json().catch(() => ({}));
      const driveFileIds = Array.isArray(payload.driveFileIds)
        ? (payload.driveFileIds as unknown[]).map((x) => String(x ?? "").trim()).filter(Boolean)
        : [];

      let driveFilesDeleted = 0;
      const driveErrors: string[] = [];
      if (driveFileIds.length > 0 && isDriveOAuthConfigured()) {
        for (const dfId of driveFileIds) {
          try {
            const res = await deletePrivateFileFromDrive(dfId);
            if (res.deleted || res.notFound) {
              driveFilesDeleted++;
            }
          } catch (delErr) {
            driveErrors.push(delErr instanceof Error ? delErr.message : String(delErr));
          }
        }
      }
      return jsonResponse({ driveFilesDeleted, driveErrors }, 200);
    }

    return jsonResponse({ error: "Acción no soportada." }, 400);
  } catch (err) {
    const message = err instanceof Error ? err.message : "Error interno en drive-proxy.";
    console.error("[drive-proxy]", message);
    return jsonResponse({ error: message }, 500);
  }
});
