import { requireStaffUser, jsonResponse } from "../_shared/auth.ts";
import {
  buildCanonicalFolderSegments,
  deletePrivateFileFromDrive,
  downloadPrivateFileFromDrive,
  ensureDriveFolderHierarchy,
  getDriveAccessToken,
  getDriveStorageQuota,
  isDriveOAuthConfigured,
  listManagedDocumentFilesForOrphanScan,
  uploadPrivateFileToDrive,
  verifyPrivateFileExistsInDrive,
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

      const findOrgDriveFileByAnyId = async (candidate: string) => {
        const clean = candidate.trim();
        if (!clean) return null;
        const byRowId = await adminClient
          .from("drive_files")
          .select("id, drive_file_id, mime_type, file_name")
          .eq("id", clean)
          .eq("organization_id", staff.organizationId)
          .maybeSingle();
        if (byRowId.data) return byRowId.data;
        const byDriveId = await adminClient
          .from("drive_files")
          .select("id, drive_file_id, mime_type, file_name")
          .eq("drive_file_id", clean)
          .eq("organization_id", staff.organizationId)
          .maybeSingle();
        return byDriveId.data ?? null;
      };

      if (fileId) {
        const df = await findOrgDriveFileByAnyId(fileId);
        if (df) {
          driveFileId = df.drive_file_id;
          mimeType = df.mime_type;
          fileName = df.file_name;
        }
      }

      if (!driveFileId && storagePath) {
        if (storagePath.startsWith("drive://")) {
          const idPart = storagePath.slice("drive://".length).split("/")[0];
          const df = await findOrgDriveFileByAnyId(idPart);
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
            .eq("organization_id", staff.organizationId)
            .maybeSingle();
          const candidateId = ev?.drive_file_id ?? "";
          if (candidateId) {
            const df = await findOrgDriveFileByAnyId(candidateId);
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
      const cleanInvoiceId = invoiceId.trim();
      const { data: existingDup } = await adminClient
        .from("drive_files")
        .select("id, drive_file_id, folder_path, file_name, byte_size, sha256_hash, invoice_id, reception_label")
        .eq("organization_id", staff.organizationId)
        .eq("sha256_hash", digestHex)
        .limit(1)
        .maybeSingle();

      if (existingDup) {
        let canReuseExisting = Boolean(existingDup.drive_file_id);

        if (canReuseExisting) {
          const { data: activeQueue } = await adminClient
            .from("drive_deletion_queue")
            .select("id, status")
            .eq("organization_id", staff.organizationId)
            .eq("drive_file_id", existingDup.drive_file_id)
            .in("status", ["PENDING", "IN_PROGRESS", "FAILED"])
            .limit(1)
            .maybeSingle();

          if (activeQueue?.status === "IN_PROGRESS") {
            canReuseExisting = false;
          } else {
            const driveCheck = isDriveOAuthConfigured()
              ? await verifyPrivateFileExistsInDrive(existingDup.drive_file_id).catch(() => ({
                exists: true,
                trashed: false,
              }))
              : { exists: true, trashed: false };

            if (!driveCheck.exists || driveCheck.trashed) {
              canReuseExisting = false;
              if (activeQueue?.id) {
                await adminClient.rpc("fn_complete_drive_deletion_item", {
                  p_queue_id: activeQueue.id,
                  p_success: true,
                  p_error: null,
                  p_actor_uid: staff.userId,
                });
              }
              await adminClient
                .from("drive_files")
                .delete()
                .eq("id", existingDup.id)
                .eq("organization_id", staff.organizationId);
            } else if (activeQueue?.id) {
              // Cancel pending/failed queued deletion because an active upload just reused this file
              await adminClient.rpc("fn_complete_drive_deletion_item", {
                p_queue_id: activeQueue.id,
                p_success: true,
                p_error: null,
                p_actor_uid: staff.userId,
              });
            }
          }
        }

        if (canReuseExisting) {
          if (cleanInvoiceId && (!existingDup.invoice_id || existingDup.invoice_id === cleanInvoiceId)) {
            await adminClient
              .from("drive_files")
              .update({
                invoice_id: cleanInvoiceId,
                reception_label: receptionLabel || invoiceLabel || existingDup.reception_label || null,
              })
              .eq("id", existingDup.id)
              .eq("organization_id", staff.organizationId);
          }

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
        appProperties: {
          app: "MATHERRAM",
          organization_id: staff.organizationId,
          category,
          ...(cleanInvoiceId ? { invoice_id: cleanInvoiceId } : {}),
        },
      });
      if (!uploaded.driveFileId || !uploaded.driveFileId.trim()) {
        throw new Error("Google Drive no devolvió un ID de archivo válido.");
      }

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
        invoice_id: cleanInvoiceId || null,
        reception_label: receptionLabel || invoiceLabel || null,
        uploaded_by_uid: staff.userId,
        organization_id: staff.organizationId,
      });
      if (insertErr) {
        // Compensate ONLY the newly created Google Drive object (never a deduplicated/reused file)
        if (uploaded.driveFileId !== existingDup?.drive_file_id) {
          await deletePrivateFileFromDrive(uploaded.driveFileId).catch(async () => {
            await adminClient.from("drive_deletion_queue").insert({
              id: `ddq_${crypto.randomUUID().replace(/-/g, "")}`,
              drive_file_id: uploaded.driveFileId,
              drive_row_id: null,
              organization_id: staff.organizationId,
              source_invoice_id: cleanInvoiceId || null,
              source_folio: receptionLabel || invoiceLabel || "COMPENSACION",
              reason: `Compensación por fallo al registrar drive_files: ${insertErr.message}`.slice(0, 240),
              requested_by_uid: staff.userId,
              requested_by_name: staff.displayName,
              status: "PENDING",
            }).catch(() => {});
          });
        }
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

    type ClaimedQueueItem = {
      id: string;
      drive_file_id: string;
      retry_count: number;
      can_delete: boolean;
      source_invoice_id?: string | null;
      source_folio?: string;
    };

    const processDriveDeletionQueue = async (
      targetDriveFileIds: string[] | null,
      force: boolean,
    ): Promise<{
      processed: number;
      driveFilesDeleted: number;
      pendingDriveDeletions: number;
      pendingQueueCount: number;
      driveErrors: string[];
    }> => {
      const { data: claimedRaw, error: claimErr } = await adminClient.rpc("fn_claim_drive_deletion_batch", {
        p_org_id: staff.organizationId,
        p_drive_file_ids: targetDriveFileIds && targetDriveFileIds.length > 0 ? targetDriveFileIds : null,
        p_limit: 50,
        p_force: force,
        p_actor_uid: staff.userId,
      });
      if (claimErr) {
        throw new Error(`No se pudo consultar la cola de eliminación: ${claimErr.message}`);
      }

      const claimed = Array.isArray(claimedRaw) ? (claimedRaw as ClaimedQueueItem[]) : [];
      let driveFilesDeleted = 0;
      let pendingDriveDeletions = 0;
      const driveErrors: string[] = [];
      const oauthReady = isDriveOAuthConfigured();

      for (const item of claimed) {
        if (!item.can_delete) {
          continue;
        }
        if (!oauthReady) {
          const msg = "Falta configuración OAuth de Google Drive en secretos del servidor.";
          await adminClient.rpc("fn_complete_drive_deletion_item", {
            p_queue_id: item.id,
            p_success: false,
            p_error: msg,
            p_actor_uid: staff.userId,
          });
          pendingDriveDeletions++;
          if (!driveErrors.includes(msg)) driveErrors.push(msg);
          continue;
        }
        try {
          // Re-verify references right before calling physical Google Drive DELETE (TOCTOU guard)
          const { data: reverifyRes, error: reverifyErr } = await adminClient.rpc("fn_reverify_drive_file_before_delete", {
            p_org_id: staff.organizationId,
            p_queue_id: item.id,
            p_drive_file_id: item.drive_file_id,
            p_actor_uid: staff.userId,
          });
          if (reverifyErr || !reverifyRes?.can_delete) {
            continue;
          }
          const res = await deletePrivateFileFromDrive(item.drive_file_id);
          if (res.deleted || res.notFound) {
            await adminClient.rpc("fn_complete_drive_deletion_item", {
              p_queue_id: item.id,
              p_success: true,
              p_error: null,
              p_actor_uid: staff.userId,
            });
            driveFilesDeleted++;
          } else {
            const msg = `Google Drive no confirmó eliminación para ${item.drive_file_id}.`;
            await adminClient.rpc("fn_complete_drive_deletion_item", {
              p_queue_id: item.id,
              p_success: false,
              p_error: msg,
              p_actor_uid: staff.userId,
            });
            pendingDriveDeletions++;
            driveErrors.push(msg);
          }
        } catch (delErr) {
          const msg = delErr instanceof Error ? delErr.message : String(delErr);
          await adminClient.rpc("fn_complete_drive_deletion_item", {
            p_queue_id: item.id,
            p_success: false,
            p_error: msg,
            p_actor_uid: staff.userId,
          });
          pendingDriveDeletions++;
          driveErrors.push(msg);
        }
      }

      const { count } = await adminClient
        .from("drive_deletion_queue")
        .select("id", { count: "exact", head: true })
        .eq("organization_id", staff.organizationId)
        .in("status", ["PENDING", "IN_PROGRESS", "FAILED"]);

      return {
        processed: claimed.length,
        driveFilesDeleted,
        pendingDriveDeletions,
        pendingQueueCount: Number(count ?? pendingDriveDeletions),
        driveErrors,
      };
    };

    if (action === "delete_unstarted_invoice") {
      if (req.method !== "POST") {
        return jsonResponse({ error: "Método no permitido." }, 405);
      }
      if (staff.role !== "ADMIN" && staff.role !== "SUPERVISOR") {
        return jsonResponse({ error: "Solo Administrador o Supervisor pueden eliminar facturas sin recepción iniciada." }, 403);
      }
      const payload = await req.json().catch(() => ({}));
      const invoiceId = String(payload.invoiceId ?? "").trim();
      const reason = String(payload.reason ?? "").trim();
      const operationId = String(payload.operationId ?? "").trim();
      if (!invoiceId) {
        return jsonResponse({ error: "Se requiere invoiceId." }, 400);
      }
      if (reason.length < 4) {
        return jsonResponse({ error: "El motivo de eliminación es obligatorio (mínimo 4 caracteres)." }, 400);
      }

      const { data: rpcRes, error: rpcErr } = await adminClient.rpc("fn_delete_unstarted_invoice", {
        p_invoice_id: invoiceId,
        p_reason: reason,
        p_actor_uid: staff.userId,
        p_operation_id: operationId || null,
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
      const unlinkedDocuments = Array.isArray(rpcRes?.unlinked_files)
        ? (rpcRes.unlinked_files as string[])
        : [];
      const linkingWarnings = Array.isArray(rpcRes?.linking_warnings)
        ? (rpcRes.linking_warnings as string[])
        : unlinkedDocuments;
      const expectedDocumentsCount = Number(rpcRes?.expected_documents_count ?? 0);
      const linkedDriveFilesFound = Number(rpcRes?.linked_drive_files_found ?? 0);
      const rpcPhysicalVerified = Boolean(rpcRes?.physical_deletion_verified ?? (unlinkedDocuments.length === 0));

      const queueResult = driveFileIds.length > 0
        ? await processDriveDeletionQueue(driveFileIds, true)
        : { processed: 0, driveFilesDeleted: 0, pendingDriveDeletions: 0, pendingQueueCount: 0, driveErrors: [] };

      const physicalDeletionComplete = rpcPhysicalVerified &&
        unlinkedDocuments.length === 0 &&
        queueResult.pendingDriveDeletions === 0 &&
        queueResult.driveErrors.length === 0;

      return jsonResponse({
        deleted: true,
        idempotentReplay: Boolean(rpcRes?.idempotent_replay ?? false),
        invoiceId,
        folio: String(rpcRes?.folio ?? ""),
        expectedDocumentsCount,
        linkedDriveFilesFound,
        unlinkedDocuments,
        linkingWarnings,
        physicalDeletionComplete,
        driveRowsDeleted: Number(rpcRes?.drive_rows_deleted ?? 0),
        driveFilesDeleted: queueResult.driveFilesDeleted,
        pendingDriveDeletions: queueResult.pendingDriveDeletions,
        pendingQueueCount: queueResult.pendingQueueCount,
        driveErrors: queueResult.driveErrors,
        storagePathsDeleted,
      }, 200);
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
      const operationId = String(payload.operationId ?? "").trim();
      if (!invoiceId) {
        return jsonResponse({ error: "Se requiere invoiceId." }, 400);
      }
      if (reason.length < 4) {
        return jsonResponse({ error: "El motivo de eliminación es obligatorio (mínimo 4 caracteres)." }, 400);
      }

      const { data: rpcRes, error: rpcErr } = await adminClient.rpc("fn_delete_reception_complete", {
        p_invoice_id: invoiceId,
        p_reason: reason,
        p_actor_uid: staff.userId,
        p_operation_id: operationId || null,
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
      const unlinkedDocuments = Array.isArray(rpcRes?.unlinked_files)
        ? (rpcRes.unlinked_files as string[])
        : [];
      const linkingWarnings = Array.isArray(rpcRes?.linking_warnings)
        ? (rpcRes.linking_warnings as string[])
        : unlinkedDocuments;
      const expectedDocumentsCount = Number(rpcRes?.expected_documents_count ?? 0);
      const linkedDriveFilesFound = Number(rpcRes?.linked_drive_files_found ?? 0);
      const rpcPhysicalVerified = Boolean(rpcRes?.physical_deletion_verified ?? (unlinkedDocuments.length === 0));

      const queueResult = driveFileIds.length > 0
        ? await processDriveDeletionQueue(driveFileIds, true)
        : { processed: 0, driveFilesDeleted: 0, pendingDriveDeletions: 0, pendingQueueCount: 0, driveErrors: [] };

      const physicalDeletionComplete = rpcPhysicalVerified &&
        unlinkedDocuments.length === 0 &&
        queueResult.pendingDriveDeletions === 0 &&
        queueResult.driveErrors.length === 0;

      return jsonResponse({
        deleted: true,
        idempotentReplay: Boolean(rpcRes?.idempotent_replay ?? false),
        invoiceId,
        folio: String(rpcRes?.folio ?? ""),
        expectedDocumentsCount,
        linkedDriveFilesFound,
        unlinkedDocuments,
        linkingWarnings,
        physicalDeletionComplete,
        driveRowsDeleted: Number(rpcRes?.drive_rows_deleted ?? 0),
        driveFilesDeleted: queueResult.driveFilesDeleted,
        pendingDriveDeletions: queueResult.pendingDriveDeletions,
        pendingQueueCount: queueResult.pendingQueueCount,
        driveErrors: queueResult.driveErrors,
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
      const reason = String(payload.reason ?? "Depuración de archivos").trim();

      if (driveFileIds.length === 0) {
        return jsonResponse({ driveFilesDeleted: 0, rejectedCount: 0, pendingDriveDeletions: 0, driveErrors: [] }, 200);
      }

      const { data: verifyRes, error: verifyErr } = await adminClient.rpc("fn_verify_and_enqueue_drive_files", {
        p_org_id: staff.organizationId,
        p_drive_file_ids: driveFileIds,
        p_actor_uid: staff.userId,
        p_actor_name: staff.displayName,
        p_reason: reason,
      });
      if (verifyErr) {
        return jsonResponse({ error: verifyErr.message }, 400);
      }

      const allowedIds = Array.isArray(verifyRes?.allowed_ids) ? (verifyRes.allowed_ids as string[]) : [];
      const rejectedIds = Array.isArray(verifyRes?.rejected_ids) ? (verifyRes.rejected_ids as string[]) : [];

      const queueResult = allowedIds.length > 0
        ? await processDriveDeletionQueue(allowedIds, true)
        : { processed: 0, driveFilesDeleted: 0, pendingDriveDeletions: 0, pendingQueueCount: 0, driveErrors: [] };

      return jsonResponse({
        driveFilesDeleted: queueResult.driveFilesDeleted,
        rejectedCount: rejectedIds.length,
        pendingDriveDeletions: queueResult.pendingDriveDeletions,
        pendingQueueCount: queueResult.pendingQueueCount,
        driveErrors: queueResult.driveErrors,
      }, 200);
    }

    if (action === "retry_deletions") {
      if (req.method !== "POST") {
        return jsonResponse({ error: "Método no permitido." }, 405);
      }
      if (staff.role !== "ADMIN" && staff.role !== "SUPERVISOR") {
        return jsonResponse({ error: "Solo Administrador o Supervisor pueden reintentar eliminaciones." }, 403);
      }
      const payload = await req.json().catch(() => ({}));
      const force = Boolean(payload.force ?? false);
      const targetIds = Array.isArray(payload.driveFileIds)
        ? (payload.driveFileIds as unknown[]).map((x) => String(x ?? "").trim()).filter(Boolean)
        : null;

      const queueResult = await processDriveDeletionQueue(targetIds, force);
      const { data: pendingRows } = await adminClient
        .from("drive_deletion_queue")
        .select("id, drive_file_id, source_invoice_id, source_folio, status, retry_count, last_error, next_retry_at, updated_at")
        .eq("organization_id", staff.organizationId)
        .in("status", ["PENDING", "IN_PROGRESS", "FAILED"])
        .order("created_at", { ascending: false })
        .limit(50);

      return jsonResponse({
        processed: queueResult.processed,
        driveFilesDeleted: queueResult.driveFilesDeleted,
        pendingCount: pendingRows?.length ?? queueResult.pendingQueueCount,
        driveErrors: queueResult.driveErrors,
        items: pendingRows ?? [],
      }, 200);
    }

    if (action === "deletion_queue_status") {
      if (staff.role !== "ADMIN" && staff.role !== "SUPERVISOR") {
        return jsonResponse({ error: "Solo Administrador o Supervisor pueden consultar la cola de eliminación." }, 403);
      }
      const { data: pendingRows, error: qErr } = await adminClient
        .from("drive_deletion_queue")
        .select("id, drive_file_id, source_invoice_id, source_folio, status, retry_count, last_error, next_retry_at, updated_at")
        .eq("organization_id", staff.organizationId)
        .in("status", ["PENDING", "IN_PROGRESS", "FAILED"])
        .order("created_at", { ascending: false })
        .limit(50);
      if (qErr) {
        return jsonResponse({ error: qErr.message }, 400);
      }
      return jsonResponse({
        pendingCount: pendingRows?.length ?? 0,
        items: pendingRows ?? [],
      }, 200);
    }

    if (action === "recover_orphans") {
      if (req.method !== "POST") {
        return jsonResponse({ error: "Método no permitido." }, 405);
      }
      if (staff.role !== "ADMIN") {
        return jsonResponse({ error: "Solo el Administrador puede recuperar archivos huérfanos en Google Drive." }, 403);
      }
      const payload = await req.json().catch(() => ({}));
      const dryRun = payload.dryRun !== false;
      const confirmDelete = payload.confirmDelete === true;
      if (!dryRun && !confirmDelete) {
        return jsonResponse({
          error: "La vista previa es el modo predeterminado. Se requiere confirmación explícita (confirmDelete: true) para eliminar huérfanos.",
        }, 400);
      }
      const minAgeMinutes = Math.max(5, Math.min(1440, Number(payload.minAgeMinutes ?? 15) || 15));
      const reason = String(payload.reason ?? "Recuperación segura de archivos huérfanos en Google Drive").trim();

      const oauthReady = isDriveOAuthConfigured();
      const rawCandidates = oauthReady ? await listManagedDocumentFilesForOrphanScan(400) : [];
      const cutoffMs = Date.now() - minAgeMinutes * 60_000;
      const agedCandidates = rawCandidates.filter((c) => {
        if (!c.created_time) return true;
        const ts = Date.parse(c.created_time);
        return Number.isNaN(ts) || ts <= cutoffMs;
      });

      const { data: classifyRes, error: classifyErr } = await adminClient.rpc("fn_classify_and_recover_orphans", {
        p_org_id: staff.organizationId,
        p_candidates: agedCandidates,
        p_actor_uid: staff.userId,
        p_dry_run: dryRun,
        p_confirm_delete: !dryRun && confirmDelete,
        p_reason: reason,
      });
      if (classifyErr) {
        return jsonResponse({ error: classifyErr.message }, 400);
      }

      const orphanDriveIds = Array.isArray(classifyRes?.orphan_drive_ids)
        ? (classifyRes.orphan_drive_ids as string[])
        : [];
      const orphanNames = Array.isArray(classifyRes?.orphan_names)
        ? (classifyRes.orphan_names as string[])
        : [];
      const manualReviewCount = Number(classifyRes?.manual_review_count ?? 0);
      const manualReviewNames = Array.isArray(classifyRes?.manual_review_names)
        ? (classifyRes.manual_review_names as string[])
        : [];
      const manualReviewItems = Array.isArray(classifyRes?.manual_review_items)
        ? classifyRes.manual_review_items
        : [];
      const dbOrphansFound = Number(classifyRes?.db_orphans_found ?? 0);
      const driveOrphansFound = Number(classifyRes?.drive_orphans_found ?? 0);
      const protectedCount = Number(classifyRes?.protected_count ?? 0);
      const totalOrphansFound = Number(classifyRes?.total_orphans_found ?? orphanDriveIds.length);

      if (dryRun) {
        const { count } = await adminClient
          .from("drive_deletion_queue")
          .select("id", { count: "exact", head: true })
          .eq("organization_id", staff.organizationId)
          .in("status", ["PENDING", "IN_PROGRESS", "FAILED"]);

        return jsonResponse({
          dryRun: true,
          confirmDelete: false,
          driveConfigured: oauthReady,
          scannedDriveFiles: rawCandidates.length,
          agedCandidatesChecked: agedCandidates.length,
          dbOrphansFound,
          driveOrphansFound,
          orphansFound: totalOrphansFound,
          protectedCount,
          manualReviewCount,
          manualReviewNames,
          manualReviewItems,
          queuedForDeletion: 0,
          driveFilesDeleted: 0,
          pendingDriveDeletions: 0,
          pendingQueueCount: Number(count ?? 0),
          driveErrors: oauthReady ? [] : ["Google Drive OAuth no está configurado en el servidor; solo se revisaron metadatos de BD."],
          orphanNames,
        }, 200);
      }

      const queueResult = orphanDriveIds.length > 0
        ? await processDriveDeletionQueue(orphanDriveIds, true)
        : { processed: 0, driveFilesDeleted: 0, pendingDriveDeletions: 0, pendingQueueCount: 0, driveErrors: [] };

      return jsonResponse({
        dryRun: false,
        confirmDelete: true,
        driveConfigured: oauthReady,
        scannedDriveFiles: rawCandidates.length,
        agedCandidatesChecked: agedCandidates.length,
        dbOrphansFound,
        driveOrphansFound,
        orphansFound: totalOrphansFound,
        protectedCount,
        manualReviewCount,
        manualReviewNames,
        manualReviewItems,
        queuedForDeletion: orphanDriveIds.length,
        driveFilesDeleted: queueResult.driveFilesDeleted,
        pendingDriveDeletions: queueResult.pendingDriveDeletions,
        pendingQueueCount: queueResult.pendingQueueCount,
        driveErrors: queueResult.driveErrors,
        orphanNames,
      }, 200);
    }

    return jsonResponse({ error: "Acción no soportada." }, 400);
  } catch (err) {
    const message = err instanceof Error ? err.message : "Error interno en drive-proxy.";
    console.error("[drive-proxy]", message);
    return jsonResponse({ error: message }, 500);
  }
});
