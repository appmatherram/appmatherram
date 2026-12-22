import { requireStaffUser, jsonResponse } from "../_shared/auth.ts";
import {
  buildCanonicalFolderSegments,
  deletePrivateEmptyFolderFromDrive,
  deletePrivateFileFromDrive,
  downloadPrivateFileFromDrive,
  ensureDriveFolderHierarchy,
  formatFriendlyFolderName,
  getDriveAccessToken,
  getDriveStorageQuota,
  getFileParentIdsFromDrive,
  inspectDriveFolderForSafeDeletion,
  inspectDriveFolderMetadataForScan,
  isDedicatedLeafFolderPath,
  isDriveOAuthConfigured,
  isProtectedMatherramFolderPath,
  listManagedDocumentFilesForOrphanScan,
  listManagedEmptyFolderCandidatesForScan,
  patchDriveFolderAppProperties,
  resolveDriveFolderAncestryInMatherram,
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
          let candidateId = ev?.drive_file_id ?? "";
          if (!candidateId) {
            const { data: tev } = await adminClient
              .from("task_evidences")
              .select("drive_file_id, drive_row_id")
              .eq("storage_path", storagePath)
              .eq("organization_id", staff.organizationId)
              .maybeSingle();
            candidateId = tev?.drive_row_id ?? tev?.drive_file_id ?? "";
          }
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
      let category: "FACTURA_PDF" | "FACTURA_XML" | "EVIDENCIA_FOTO" | "TAREA_EVIDENCIA" | "REPORTE" | "RESPALDO" = "EVIDENCIA_FOTO";
      let supplierName = "";
      let invoiceLabel = "";
      let receptionLabel = "";
      let taskLabel = "";
      let invoiceId = "";
      let taskId = "";
      let taskAssignmentId = "";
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
        taskLabel = String(form.get("taskLabel") || "");
        invoiceId = String(form.get("invoiceId") || "");
        taskId = String(form.get("taskId") || "");
        taskAssignmentId = String(form.get("taskAssignmentId") || "");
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
        taskLabel = String(payload.taskLabel ?? "");
        invoiceId = String(payload.invoiceId ?? "");
        taskId = String(payload.taskId ?? "");
        taskAssignmentId = String(payload.taskAssignmentId ?? "");
        if (Number(payload.year) >= 2000) year = Number(payload.year);
        if (Number(payload.month) >= 1 && Number(payload.month) <= 12) month = Number(payload.month);
      }

      if (fileBytes.byteLength === 0) {
        return jsonResponse({ error: "El archivo está vacío." }, 400);
      }
      if (fileBytes.byteLength > 25 * 1024 * 1024) {
        return jsonResponse({ error: "El archivo excede el límite operativo de 25 MB." }, 413);
      }

      const allowedCategories = ["FACTURA_PDF", "FACTURA_XML", "EVIDENCIA_FOTO", "TAREA_EVIDENCIA", "REPORTE", "RESPALDO"];
      if (!allowedCategories.includes(category)) {
        return jsonResponse({ error: "Categoría de archivo inválida." }, 400);
      }

      if ((category === "RESPALDO") && staff.role !== "ADMIN") {
        return jsonResponse({ error: "Solo el Administrador puede subir respaldos." }, 403);
      }

      const digestHex = await sha256Hex(fileBytes);
      const cleanInvoiceId = invoiceId.trim();
      const cleanTaskId = taskId.trim();
      const cleanTaskAssignmentId = taskAssignmentId.trim();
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
        taskLabel: taskLabel || cleanTaskId,
      });
      const leaseFolderPaths: string[] = [];
      for (let i = 2; i < segments.length; i++) {
        leaseFolderPaths.push(segments.slice(0, i + 1).join("/"));
      }
      let writeLeaseToken = "";
      if (leaseFolderPaths.length > 0) {
        try {
          const { data: leaseData } = await adminClient.rpc("fn_acquire_drive_folder_write_lease", {
            p_org_id: staff.organizationId,
            p_folder_paths: leaseFolderPaths,
            p_invoice_id: cleanInvoiceId || cleanTaskId || null,
            p_holder_uid: staff.userId,
            p_operation_kind: "UPLOAD",
            p_ttl_seconds: 300,
          });
          writeLeaseToken = String((leaseData as Record<string, unknown> | null)?.lease_token ?? "").trim();
        } catch {
          writeLeaseToken = "";
        }
      }

      try {
        const { folderId, folderPath, folderEntries } = await ensureDriveFolderHierarchy(
          adminClient,
          segments,
          staff.organizationId,
        );
        if (writeLeaseToken && folderEntries.length > 0) {
          try {
            await adminClient.rpc("fn_bind_drive_folder_write_lease_ids", {
              p_lease_token: writeLeaseToken,
              p_org_id: staff.organizationId,
              p_folder_entries: folderEntries,
            });
          } catch {
            // Best-effort lease folder ID binding
          }
        }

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
            ...(cleanTaskId ? { task_id: cleanTaskId } : {}),
            ...(cleanTaskAssignmentId ? { task_assignment_id: cleanTaskAssignmentId } : {}),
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
          task_id: cleanTaskId || null,
          task_assignment_id: cleanTaskAssignmentId || null,
          reception_label: receptionLabel || invoiceLabel || taskLabel || null,
          uploaded_by_uid: staff.userId,
          organization_id: staff.organizationId,
        });
        if (insertErr) {
          // Compensate ONLY the newly created Google Drive object (never a deduplicated/reused file)
          if (uploaded.driveFileId !== existingDup?.drive_file_id) {
            await deletePrivateFileFromDrive(uploaded.driveFileId).catch(async () => {
              try {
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
                });
              } catch {
                // Best-effort compensation enqueue
              }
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
      } finally {
        if (writeLeaseToken) {
          try {
            await adminClient.rpc("fn_release_drive_folder_write_lease", {
              p_lease_token: writeLeaseToken,
              p_org_id: staff.organizationId,
            });
          } catch {
            // Best-effort lease release
          }
        }
      }
    }

    type ClaimedQueueItem = {
      id: string;
      drive_file_id: string;
      retry_count: number;
      can_delete: boolean;
      source_invoice_id?: string | null;
      source_folio?: string;
    };

    type CandidateFolderInput = {
      drive_folder_id: string;
      folder_path: string;
      folder_name: string;
      parent_drive_id: string | null;
      depth: number;
    };

    const resolveAndExpandCandidateFolders = async (
      rawCandidates: unknown,
      discoveredParentIds: string[],
    ): Promise<CandidateFolderInput[]> => {
      const folderMap = new Map<string, CandidateFolderInput>();
      if (Array.isArray(rawCandidates)) {
        for (const raw of rawCandidates) {
          if (!raw || typeof raw !== "object") continue;
          const obj = raw as Record<string, unknown>;
          const id = String(obj.drive_folder_id ?? "").trim();
          const folderPath = String(obj.folder_path ?? "").trim().replace(/^\/+|\/+$/g, "");
          if (!id || !folderPath || isProtectedMatherramFolderPath(folderPath)) continue;
          const depth = Number(obj.depth ?? Math.max(0, folderPath.split("/").filter(Boolean).length - 1));
          if (depth < 2) continue;
          const parts = folderPath.split("/").filter(Boolean);
          folderMap.set(id, {
            drive_folder_id: id,
            folder_path: folderPath,
            folder_name: String(obj.folder_name ?? parts[parts.length - 1] ?? "").trim(),
            parent_drive_id: obj.parent_drive_id ? String(obj.parent_drive_id).trim() : null,
            depth,
          });
        }
      }

      const uniqueParentIds = [...new Set(discoveredParentIds.map((p) => p.trim()).filter(Boolean))];
      if (uniqueParentIds.length > 0 && isDriveOAuthConfigured()) {
        try {
          const accessToken = await getDriveAccessToken();
          for (const parentId of uniqueParentIds) {
            if (folderMap.has(parentId)) continue;
            const ancestry = await resolveDriveFolderAncestryInMatherram(accessToken, parentId).catch(() => null);
            if (!ancestry || !ancestry.verifiedInMatherram || ancestry.depth < 2) continue;
            const parts = ancestry.resolvedPath.split("/").filter(Boolean);
            const idChain = [parentId, ...ancestry.parentIdsChain];
            for (let offset = 0; offset < idChain.length; offset++) {
              const currentId = idChain[offset];
              const subLength = parts.length - offset;
              const subDepth = subLength - 1;
              if (!currentId || subDepth < 2) break;
              const subPath = parts.slice(0, subLength).join("/");
              if (isProtectedMatherramFolderPath(subPath)) break;
              if (!folderMap.has(currentId)) {
                folderMap.set(currentId, {
                  drive_folder_id: currentId,
                  folder_path: subPath,
                  folder_name: parts[subLength - 1] ?? "",
                  parent_drive_id: idChain[offset + 1] ?? null,
                  depth: subDepth,
                });
              }
            }
          }
        } catch {
          // Best-effort parent expansion; DB candidates still processed safely
        }
      }

      return [...folderMap.values()].sort(
        (a, b) => b.depth - a.depth || b.folder_path.length - a.folder_path.length,
      );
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
      discoveredParentIds: string[];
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
      const discoveredParentIds = new Set<string>();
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
          const parents = await getFileParentIdsFromDrive(item.drive_file_id);
          for (const p of parents) discoveredParentIds.add(p);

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
        discoveredParentIds: [...discoveredParentIds],
      };
    };

    type ClaimedFolderQueueItem = {
      id: string;
      drive_folder_id: string;
      folder_path: string;
      folder_name: string;
      parent_drive_id: string | null;
      depth: number;
      source_invoice_id: string | null;
      source_folio: string;
      reason: string;
      retry_count: number;
      can_delete: boolean;
      manual_review?: boolean;
      defer_reason: string | null;
    };

    type FolderCleanupItemInfo = {
      id: string;
      name: string;
      path: string;
      reason: string;
    };

    const recoverAndPatchFolderOwnership = async (
      rawFolders: Array<Record<string, unknown>>,
    ): Promise<{ recoveredCount: number; patchedIds: Set<string>; recoveredIds: Set<string> }> => {
      const recoveredIds = new Set<string>();
      const patchedIds = new Set<string>();
      if (rawFolders.length === 0) {
        return { recoveredCount: 0, patchedIds, recoveredIds };
      }
      try {
        const { data: recData, error: recErr } = await adminClient.rpc("fn_recover_drive_folder_ownership", {
          p_org_id: staff.organizationId,
          p_candidates: rawFolders,
          p_actor_uid: staff.userId,
        });
        if (recErr || !recData) {
          return { recoveredCount: 0, patchedIds, recoveredIds };
        }
        const items = Array.isArray(recData.recovered_items)
          ? (recData.recovered_items as Array<Record<string, unknown>>)
          : [];
        for (const it of items) {
          const fid = String(it.drive_folder_id ?? "").trim();
          if (fid) recoveredIds.add(fid);
        }
        if (isDriveOAuthConfigured() && items.some((it) => Boolean(it.needs_drive_patch))) {
          try {
            const accessToken = await getDriveAccessToken();
            for (const it of items) {
              const fid = String(it.drive_folder_id ?? "").trim();
              if (!fid || !Boolean(it.needs_drive_patch)) continue;
              const patchRes = await patchDriveFolderAppProperties(
                accessToken,
                fid,
                staff.organizationId,
                "MANAGED_FOLDER",
              );
              if (patchRes.patched) {
                patchedIds.add(fid);
              }
            }
          } catch {
            // Best-effort Drive metadata tagging
          }
        }
        return {
          recoveredCount: Number(recData.newly_linked_count ?? recData.recovered_count ?? 0),
          patchedIds,
          recoveredIds,
        };
      } catch {
        return { recoveredCount: 0, patchedIds, recoveredIds };
      }
    };

    const processDriveFolderCleanupQueue = async (
      targetFolderIds: string[] | null,
      force: boolean,
      auditContext: { action: string; targetId: string; reason: string },
      mode: "AUTO" | "ADMIN_CONFIRMED" = "AUTO",
      selfCleanupInvoiceId: string | null = null,
    ): Promise<{
      processed: number;
      foldersDeleted: number;
      pendingFolderDeletions: number;
      foldersSkipped: number;
      foldersPendingReview: number;
      pendingFolderQueueCount: number;
      folderErrors: string[];
      deletedFolderPaths: string[];
      deletedFolderItems: FolderCleanupItemInfo[];
      skippedReasons: string[];
      manualReviewPaths: string[];
      manualReviewReasons: string[];
      manualReviewItems: FolderCleanupItemInfo[];
    }> => {
      const { data: claimedRaw, error: claimErr } = await adminClient.rpc("fn_claim_drive_folder_cleanup_batch", {
        p_org_id: staff.organizationId,
        p_drive_folder_ids: targetFolderIds && targetFolderIds.length > 0 ? targetFolderIds : null,
        p_limit: 100,
        p_force: force,
        p_actor_uid: staff.userId,
        p_mode: mode,
        p_quiet_window_seconds: 120,
        p_self_cleanup_invoice_id: selfCleanupInvoiceId,
      });
      if (claimErr) {
        throw new Error(`No se pudo consultar la cola de carpetas vacías: ${claimErr.message}`);
      }

      const claimed = Array.isArray(claimedRaw) ? (claimedRaw as ClaimedFolderQueueItem[]) : [];
      let foldersDeleted = 0;
      let pendingFolderDeletions = 0;
      let foldersSkipped = 0;
      let foldersPendingReview = 0;
      const folderErrors: string[] = [];
      const deletedFolderPaths: string[] = [];
      const deletedFolderItems: FolderCleanupItemInfo[] = [];
      const skippedReasons: string[] = [];
      const manualReviewPaths: string[] = [];
      const manualReviewReasons: string[] = [];
      const manualReviewItems: FolderCleanupItemInfo[] = [];
      const oauthReady = isDriveOAuthConfigured();

      const pushManualReview = (folderId: string, folderName: string, folderPath: string, reasonText: string) => {
        foldersPendingReview++;
        if (!manualReviewPaths.includes(folderPath)) manualReviewPaths.push(folderPath);
        manualReviewReasons.push(`${folderPath}: ${reasonText}`);
        if (!manualReviewItems.some((m) => m.id === folderId)) {
          manualReviewItems.push({
            id: folderId,
            name: formatFriendlyFolderName(folderName, folderPath),
            path: folderPath,
            reason: reasonText,
          });
        }
      };

      for (const item of claimed) {
        if (!item.can_delete) {
          const reasonLabel = item.defer_reason?.trim() || "Omitida por verificación previa";
          if (item.manual_review) {
            pushManualReview(item.drive_folder_id, item.folder_name, item.folder_path, reasonLabel);
          } else if (reasonLabel.toLowerCase().includes("pendientes")) {
            pendingFolderDeletions++;
            folderErrors.push(`${item.folder_path}: ${reasonLabel}`);
          } else {
            foldersSkipped++;
            skippedReasons.push(`${item.folder_path}: ${reasonLabel}`);
          }
          continue;
        }

        if (!oauthReady) {
          const msg = "Falta configuración OAuth de Google Drive para verificar/limpiar carpetas.";
          await adminClient.rpc("fn_complete_drive_folder_cleanup_item", {
            p_queue_id: item.id,
            p_success: false,
            p_error: msg,
            p_skipped: false,
            p_actor_uid: staff.userId,
            p_manual_review: false,
          });
          pendingFolderDeletions++;
          if (!folderErrors.includes(msg)) folderErrors.push(msg);
          continue;
        }

        try {
          const { data: reverifyRes, error: reverifyErr } = await adminClient.rpc("fn_reverify_drive_folder_before_delete", {
            p_org_id: staff.organizationId,
            p_queue_id: item.id,
            p_drive_folder_id: item.drive_folder_id,
            p_actor_uid: staff.userId,
            p_mode: mode,
            p_quiet_window_seconds: 120,
            p_self_cleanup_invoice_id: selfCleanupInvoiceId,
          });

          if (reverifyRes?.inspect_only) {
            const inspectShared = await inspectDriveFolderForSafeDeletion({
              driveFolderId: item.drive_folder_id,
              expectedFolderPath: item.folder_path,
              expectedOrgId: staff.organizationId,
              hasTrustedDbCacheMatch: Boolean(reverifyRes?.has_cache_lock),
              minQuietAgeMs: 120_000,
              bypassRecentModifiedCheckForVerifiedLeaf: false,
              sourceInvoiceId: item.source_invoice_id,
            });
            if (inspectShared.alreadyGone) {
              await adminClient.rpc("fn_complete_drive_folder_cleanup_item", {
                p_queue_id: item.id,
                p_success: true,
                p_error: null,
                p_skipped: false,
                p_actor_uid: staff.userId,
                p_manual_review: false,
              });
              foldersSkipped++;
              if (inspectShared.reason) skippedReasons.push(`${item.folder_path}: ${inspectShared.reason}`);
            } else if (
              inspectShared.activeChildCount > 0 ||
              inspectShared.trashedChildCount > 0 ||
              !inspectShared.requiresManualReview && !inspectShared.safeToDelete
            ) {
              const skipMsg = inspectShared.reason || "Conservada porque contiene archivos o subcarpetas";
              await adminClient.rpc("fn_complete_drive_folder_cleanup_item", {
                p_queue_id: item.id,
                p_success: false,
                p_error: skipMsg,
                p_skipped: true,
                p_actor_uid: staff.userId,
                p_manual_review: false,
              });
              foldersSkipped++;
              skippedReasons.push(`${item.folder_path}: ${skipMsg}`);
            } else {
              const reviewMsg = !inspectShared.safeToDelete && inspectShared.reason
                ? inspectShared.reason
                : "Carpeta compartida vacía; requiere confirmación del administrador";
              await adminClient.rpc("fn_complete_drive_folder_cleanup_item", {
                p_queue_id: item.id,
                p_success: false,
                p_error: reviewMsg,
                p_skipped: false,
                p_actor_uid: staff.userId,
                p_manual_review: true,
              });
              pushManualReview(item.drive_folder_id, item.folder_name, item.folder_path, reviewMsg);
            }
            continue;
          }

          if (reverifyErr || !reverifyRes?.can_delete) {
            const msg = String(reverifyRes?.reason ?? reverifyErr?.message ?? "Reverificación de BD rechazó borrado de carpeta.");
            if (reverifyRes?.manual_review) {
              pushManualReview(item.drive_folder_id, item.folder_name, item.folder_path, msg);
            } else if (reverifyRes?.defer) {
              pendingFolderDeletions++;
              folderErrors.push(`${item.folder_path}: ${msg}`);
            } else {
              foldersSkipped++;
              skippedReasons.push(`${item.folder_path}: ${msg}`);
            }
            continue;
          }

          const { data: cacheRow } = await adminClient
            .from("drive_folders_cache")
            .select("folder_path")
            .eq("organization_id", staff.organizationId)
            .eq("drive_folder_id", item.drive_folder_id)
            .maybeSingle();

          const allowLeafBypass = Boolean(
            selfCleanupInvoiceId &&
            item.source_invoice_id === selfCleanupInvoiceId &&
            reverifyRes?.is_self_leaf_cleanup &&
            isDedicatedLeafFolderPath(item.folder_path, item.source_invoice_id),
          );

          const inspection = await inspectDriveFolderForSafeDeletion({
            driveFolderId: item.drive_folder_id,
            expectedFolderPath: item.folder_path,
            expectedOrgId: staff.organizationId,
            hasTrustedDbCacheMatch: Boolean(cacheRow),
            minQuietAgeMs: 120_000,
            bypassRecentModifiedCheckForVerifiedLeaf: allowLeafBypass,
            sourceInvoiceId: item.source_invoice_id,
          });

          if (inspection.alreadyGone) {
            await adminClient.rpc("fn_complete_drive_folder_cleanup_item", {
              p_queue_id: item.id,
              p_success: true,
              p_error: null,
              p_skipped: false,
              p_actor_uid: staff.userId,
              p_manual_review: false,
            });
            foldersSkipped++;
            if (inspection.reason) skippedReasons.push(`${item.folder_path}: ${inspection.reason}`);
            continue;
          }

          if (!inspection.safeToDelete) {
            const stopReason = inspection.reason || "Carpeta no vacía o pendiente de verificación";
            await adminClient.rpc("fn_complete_drive_folder_cleanup_item", {
              p_queue_id: item.id,
              p_success: false,
              p_error: stopReason,
              p_skipped: !inspection.requiresManualReview,
              p_actor_uid: staff.userId,
              p_manual_review: inspection.requiresManualReview,
            });
            if (inspection.requiresManualReview) {
              pushManualReview(item.drive_folder_id, item.folder_name, item.folder_path, stopReason);
            } else {
              foldersSkipped++;
              skippedReasons.push(`${item.folder_path}: ${stopReason}`);
            }
            continue;
          }

          // Final pre-DELETE atomic Postgres lock & write_epoch check (stops TOCTOU races if an upload started during Drive inspection)
          const { data: lockConfirmRes, error: lockConfirmErr } = await adminClient.rpc("fn_confirm_drive_folder_lock_for_delete", {
            p_org_id: staff.organizationId,
            p_queue_id: item.id,
            p_drive_folder_id: item.drive_folder_id,
            p_expected_write_epoch: reverifyRes.write_epoch ?? null,
            p_actor_uid: staff.userId,
            p_mode: mode,
            p_quiet_window_seconds: 120,
            p_self_cleanup_invoice_id: selfCleanupInvoiceId,
          });
          if (lockConfirmErr || !lockConfirmRes?.can_delete) {
            const msg = String(
              lockConfirmRes?.reason ??
              lockConfirmErr?.message ??
              "Otro usuario modificó la carpeta justo antes de borrarla; se conserva para revisión.",
            );
            if (lockConfirmRes?.manual_review) {
              pushManualReview(item.drive_folder_id, item.folder_name, item.folder_path, msg);
            } else {
              foldersSkipped++;
              skippedReasons.push(`${item.folder_path}: ${msg}`);
            }
            continue;
          }

          const delRes = await deletePrivateEmptyFolderFromDrive(item.drive_folder_id);
          if (delRes.deleted) {
            await adminClient.rpc("fn_complete_drive_folder_cleanup_item", {
              p_queue_id: item.id,
              p_success: true,
              p_error: null,
              p_skipped: false,
              p_actor_uid: staff.userId,
              p_manual_review: false,
            });
            foldersDeleted++;
            const cleanPath = inspection.resolvedPath || item.folder_path;
            deletedFolderPaths.push(cleanPath);
            deletedFolderItems.push({
              id: item.drive_folder_id,
              name: formatFriendlyFolderName(item.folder_name, cleanPath),
              path: cleanPath,
              reason: "Carpeta vacía eliminada automáticamente",
            });
          } else if (delRes.notFound) {
            await adminClient.rpc("fn_complete_drive_folder_cleanup_item", {
              p_queue_id: item.id,
              p_success: true,
              p_error: null,
              p_skipped: false,
              p_actor_uid: staff.userId,
              p_manual_review: false,
            });
            foldersSkipped++;
            skippedReasons.push(`${item.folder_path}: Carpeta ya no existía en Drive`);
          } else {
            const msg = `No se pudo confirmar la eliminación de la carpeta ${formatFriendlyFolderName(item.folder_name, item.folder_path)}.`;
            await adminClient.rpc("fn_complete_drive_folder_cleanup_item", {
              p_queue_id: item.id,
              p_success: false,
              p_error: msg,
              p_skipped: false,
              p_actor_uid: staff.userId,
              p_manual_review: false,
            });
            pendingFolderDeletions++;
            folderErrors.push(msg);
          }
        } catch (folderErr) {
          const msg = folderErr instanceof Error ? folderErr.message : String(folderErr);
          await adminClient.rpc("fn_complete_drive_folder_cleanup_item", {
            p_queue_id: item.id,
            p_success: false,
            p_error: msg,
            p_skipped: false,
            p_actor_uid: staff.userId,
            p_manual_review: false,
          });
          pendingFolderDeletions++;
          folderErrors.push(`${item.folder_path}: ${msg}`);
        }
      }

      const { count: activeFolderCount } = await adminClient
        .from("drive_folder_deletion_queue")
        .select("id", { count: "exact", head: true })
        .eq("organization_id", staff.organizationId)
        .in("status", ["PENDING", "IN_PROGRESS", "FAILED"]);

      const pendingFolderQueueCount = Number(activeFolderCount ?? pendingFolderDeletions);

      if (
        claimed.length > 0 ||
        foldersDeleted > 0 ||
        foldersSkipped > 0 ||
        foldersPendingReview > 0 ||
        pendingFolderQueueCount > 0
      ) {
        try {
          await adminClient.rpc("fn_record_drive_folder_cleanup_audit", {
            p_org_id: staff.organizationId,
            p_actor_uid: staff.userId,
            p_action: auditContext.action,
            p_target_id: auditContext.targetId,
            p_reason: auditContext.reason,
            p_deleted_count: foldersDeleted,
            p_pending_count: pendingFolderQueueCount,
            p_skipped_count: foldersSkipped,
            p_details: {
              cleanup_mode: mode,
              deleted_folder_paths: deletedFolderPaths,
              skipped_reasons: skippedReasons.slice(0, 25),
              pending_errors: folderErrors.slice(0, 25),
              manual_review_paths: manualReviewPaths.slice(0, 25),
              manual_review_reasons: manualReviewReasons.slice(0, 25),
            },
            p_manual_review_count: foldersPendingReview,
          });
        } catch {
          // Best-effort folder cleanup audit logging
        }
      }

      return {
        processed: claimed.length,
        foldersDeleted,
        pendingFolderDeletions,
        foldersSkipped,
        foldersPendingReview,
        pendingFolderQueueCount,
        folderErrors,
        deletedFolderPaths,
        deletedFolderItems,
        skippedReasons,
        manualReviewPaths,
        manualReviewReasons,
        manualReviewItems,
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
        : {
          processed: 0,
          driveFilesDeleted: 0,
          pendingDriveDeletions: 0,
          pendingQueueCount: 0,
          driveErrors: [],
          discoveredParentIds: [],
        };

      const candidateFolders = await resolveAndExpandCandidateFolders(
        rpcRes?.candidate_folders,
        queueResult.discoveredParentIds,
      );
      let folderResult = {
        processed: 0,
        foldersDeleted: 0,
        pendingFolderDeletions: 0,
        foldersSkipped: 0,
        foldersPendingReview: 0,
        pendingFolderQueueCount: 0,
        folderErrors: [] as string[],
        deletedFolderPaths: [] as string[],
        deletedFolderItems: [] as FolderCleanupItemInfo[],
        skippedReasons: [] as string[],
        manualReviewPaths: [] as string[],
        manualReviewReasons: [] as string[],
        manualReviewItems: [] as FolderCleanupItemInfo[],
      };
      if (candidateFolders.length > 0) {
        await recoverAndPatchFolderOwnership(
          candidateFolders.map((c) => ({
            ...c,
            source_invoice_id: invoiceId,
            matherram_folder_verified: true,
          })),
        );
        const { data: enqueueFolderRes } = await adminClient.rpc("fn_enqueue_drive_folder_cleanup", {
          p_org_id: staff.organizationId,
          p_folders: candidateFolders,
          p_source_invoice_id: invoiceId,
          p_source_folio: String(rpcRes?.folio ?? ""),
          p_reason: `Limpieza de carpetas vacías tras eliminar factura: ${reason}`,
          p_actor_uid: staff.userId,
        });
        const enqueuedFolderIds = Array.isArray(enqueueFolderRes?.folder_ids)
          ? (enqueueFolderRes.folder_ids as string[])
          : candidateFolders.map((c) => c.drive_folder_id);

        if (queueResult.pendingDriveDeletions === 0 && queueResult.driveErrors.length === 0) {
          folderResult = await processDriveFolderCleanupQueue(enqueuedFolderIds, true, {
            action: "DRIVE_EMPTY_FOLDERS_CLEANUP",
            targetId: invoiceId,
            reason: `Limpieza automática tras eliminar factura ${String(rpcRes?.folio ?? invoiceId)}: ${reason}`,
          }, "AUTO", invoiceId);
        } else {
          const { count: activeFolderCount } = await adminClient
            .from("drive_folder_deletion_queue")
            .select("id", { count: "exact", head: true })
            .eq("organization_id", staff.organizationId)
            .in("status", ["PENDING", "IN_PROGRESS", "FAILED"]);
          const deferredPending = enqueuedFolderIds.length;
          const totalFolderPending = Number(activeFolderCount ?? deferredPending);
          folderResult = {
            ...folderResult,
            pendingFolderDeletions: deferredPending,
            pendingFolderQueueCount: totalFolderPending,
            folderErrors: ["Limpieza de carpetas en espera de confirmar borrado de archivos."],
          };
          try {
            await adminClient.rpc("fn_record_drive_folder_cleanup_audit", {
              p_org_id: staff.organizationId,
              p_actor_uid: staff.userId,
              p_action: "DRIVE_EMPTY_FOLDERS_DEFERRED",
              p_target_id: invoiceId,
              p_reason: reason,
              p_deleted_count: 0,
              p_pending_count: totalFolderPending,
              p_skipped_count: 0,
              p_details: {
                pending_errors: ["En espera de confirmar eliminación física de PDF/XML/evidencias en Google Drive."],
                candidate_paths: candidateFolders.map((c) => c.folder_path),
              },
              p_manual_review_count: 0,
            });
          } catch {
            // Best-effort deferred audit logging
          }
        }
      }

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
        foldersDeleted: folderResult.foldersDeleted,
        pendingFolderDeletions: folderResult.pendingFolderDeletions,
        foldersSkipped: folderResult.foldersSkipped,
        foldersPendingReview: folderResult.foldersPendingReview,
        pendingFolderQueueCount: folderResult.pendingFolderQueueCount,
        folderErrors: folderResult.folderErrors,
        deletedFolderPaths: folderResult.deletedFolderPaths,
        deletedFolderItems: folderResult.deletedFolderItems,
        manualReviewFolderPaths: folderResult.manualReviewPaths,
        manualReviewItems: folderResult.manualReviewItems,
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
        : {
          processed: 0,
          driveFilesDeleted: 0,
          pendingDriveDeletions: 0,
          pendingQueueCount: 0,
          driveErrors: [],
          discoveredParentIds: [],
        };

      const candidateFolders = await resolveAndExpandCandidateFolders(
        rpcRes?.candidate_folders,
        queueResult.discoveredParentIds,
      );
      let folderResult = {
        processed: 0,
        foldersDeleted: 0,
        pendingFolderDeletions: 0,
        foldersSkipped: 0,
        foldersPendingReview: 0,
        pendingFolderQueueCount: 0,
        folderErrors: [] as string[],
        deletedFolderPaths: [] as string[],
        deletedFolderItems: [] as FolderCleanupItemInfo[],
        skippedReasons: [] as string[],
        manualReviewPaths: [] as string[],
        manualReviewReasons: [] as string[],
        manualReviewItems: [] as FolderCleanupItemInfo[],
      };
      if (candidateFolders.length > 0) {
        await recoverAndPatchFolderOwnership(
          candidateFolders.map((c) => ({
            ...c,
            source_invoice_id: invoiceId,
            matherram_folder_verified: true,
          })),
        );
        const { data: enqueueFolderRes } = await adminClient.rpc("fn_enqueue_drive_folder_cleanup", {
          p_org_id: staff.organizationId,
          p_folders: candidateFolders,
          p_source_invoice_id: invoiceId,
          p_source_folio: String(rpcRes?.folio ?? ""),
          p_reason: `Limpieza de carpetas vacías tras eliminar recepción: ${reason}`,
          p_actor_uid: staff.userId,
        });
        const enqueuedFolderIds = Array.isArray(enqueueFolderRes?.folder_ids)
          ? (enqueueFolderRes.folder_ids as string[])
          : candidateFolders.map((c) => c.drive_folder_id);

        if (queueResult.pendingDriveDeletions === 0 && queueResult.driveErrors.length === 0) {
          folderResult = await processDriveFolderCleanupQueue(enqueuedFolderIds, true, {
            action: "DRIVE_EMPTY_FOLDERS_CLEANUP",
            targetId: invoiceId,
            reason: `Limpieza automática tras eliminar recepción ${String(rpcRes?.folio ?? invoiceId)}: ${reason}`,
          }, "AUTO", invoiceId);
        } else {
          const { count: activeFolderCount } = await adminClient
            .from("drive_folder_deletion_queue")
            .select("id", { count: "exact", head: true })
            .eq("organization_id", staff.organizationId)
            .in("status", ["PENDING", "IN_PROGRESS", "FAILED"]);
          const deferredPending = enqueuedFolderIds.length;
          const totalFolderPending = Number(activeFolderCount ?? deferredPending);
          folderResult = {
            ...folderResult,
            pendingFolderDeletions: deferredPending,
            pendingFolderQueueCount: totalFolderPending,
            folderErrors: ["Limpieza de carpetas en espera de confirmar borrado de archivos."],
          };
          try {
            await adminClient.rpc("fn_record_drive_folder_cleanup_audit", {
              p_org_id: staff.organizationId,
              p_actor_uid: staff.userId,
              p_action: "DRIVE_EMPTY_FOLDERS_DEFERRED",
              p_target_id: invoiceId,
              p_reason: reason,
              p_deleted_count: 0,
              p_pending_count: totalFolderPending,
              p_skipped_count: 0,
              p_details: {
                pending_errors: ["En espera de confirmar eliminación física de PDF/XML/evidencias en Google Drive."],
                candidate_paths: candidateFolders.map((c) => c.folder_path),
              },
              p_manual_review_count: 0,
            });
          } catch {
            // Best-effort deferred audit logging
          }
        }
      }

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
        foldersDeleted: folderResult.foldersDeleted,
        pendingFolderDeletions: folderResult.pendingFolderDeletions,
        foldersSkipped: folderResult.foldersSkipped,
        foldersPendingReview: folderResult.foldersPendingReview,
        pendingFolderQueueCount: folderResult.pendingFolderQueueCount,
        folderErrors: folderResult.folderErrors,
        deletedFolderPaths: folderResult.deletedFolderPaths,
        deletedFolderItems: folderResult.deletedFolderItems,
        manualReviewFolderPaths: folderResult.manualReviewPaths,
        manualReviewItems: folderResult.manualReviewItems,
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
      // After retrying file deletions, also recover/enqueue any newly discovered parent folders and drain pending empty folder cleanups
      if (queueResult.discoveredParentIds.length > 0) {
        const extraFolders = await resolveAndExpandCandidateFolders([], queueResult.discoveredParentIds);
        if (extraFolders.length > 0) {
          await recoverAndPatchFolderOwnership(
            extraFolders.map((c) => ({ ...c, matherram_folder_verified: true })),
          );
          try {
            await adminClient.rpc("fn_enqueue_drive_folder_cleanup", {
              p_org_id: staff.organizationId,
              p_folders: extraFolders,
              p_source_invoice_id: null,
              p_source_folio: "REINTENTO_ARCHIVOS",
              p_reason: "Carpetas descubiertas al completar reintento de archivos",
              p_actor_uid: staff.userId,
            });
          } catch {
            // Best-effort enqueue
          }
        }
      }

      const folderResult = await processDriveFolderCleanupQueue(null, force, {
        action: "DRIVE_EMPTY_FOLDERS_RETRY",
        targetId: "retry_queue",
        reason: "Reintento de limpieza segura de carpetas vacías en Google Drive",
      }, "AUTO");

      const { data: pendingRows } = await adminClient
        .from("drive_deletion_queue")
        .select("id, drive_file_id, source_invoice_id, source_folio, status, retry_count, last_error, next_retry_at, updated_at")
        .eq("organization_id", staff.organizationId)
        .in("status", ["PENDING", "IN_PROGRESS", "FAILED"])
        .order("created_at", { ascending: false })
        .limit(50);

      const { data: pendingFolderRows } = await adminClient
        .from("drive_folder_deletion_queue")
        .select("id, drive_folder_id, folder_path, folder_name, source_invoice_id, source_folio, status, retry_count, last_error, review_reason, next_retry_at, updated_at")
        .eq("organization_id", staff.organizationId)
        .in("status", ["PENDING", "IN_PROGRESS", "FAILED", "MANUAL_REVIEW"])
        .order("depth", { ascending: false })
        .limit(50);

      const mappedFolderItems = (pendingFolderRows ?? []).map((f: Record<string, unknown>) => ({
        id: String(f.id ?? ""),
        drive_file_id: `folder:${formatFriendlyFolderName(String(f.folder_name ?? ""), String(f.folder_path ?? ""))}`,
        source_invoice_id: f.source_invoice_id ?? null,
        source_folio: String(f.source_folio ?? "CARPETA"),
        status: String(f.status ?? "PENDING"),
        retry_count: Number(f.retry_count ?? 0),
        last_error: f.review_reason ?? f.last_error ?? null,
        next_retry_at: f.next_retry_at ?? null,
        updated_at: f.updated_at ?? null,
      }));

      const filesPendingCount = pendingRows?.length ?? queueResult.pendingQueueCount;
      const autoPendingFolders = (pendingFolderRows ?? []).filter((r: Record<string, unknown>) => r.status !== "MANUAL_REVIEW");
      const manualReviewFolders = (pendingFolderRows ?? []).filter((r: Record<string, unknown>) => r.status === "MANUAL_REVIEW");
      const foldersPendingCount = autoPendingFolders.length;

      return jsonResponse({
        processed: queueResult.processed + folderResult.processed,
        driveFilesDeleted: queueResult.driveFilesDeleted,
        foldersDeleted: folderResult.foldersDeleted,
        pendingFolderDeletions: folderResult.pendingFolderDeletions,
        foldersSkipped: folderResult.foldersSkipped,
        foldersPendingReview: Math.max(folderResult.foldersPendingReview, manualReviewFolders.length),
        pendingFilesCount: filesPendingCount,
        pendingFolderCount: foldersPendingCount,
        pendingCount: filesPendingCount + foldersPendingCount,
        driveErrors: queueResult.driveErrors,
        folderErrors: folderResult.folderErrors,
        deletedFolderPaths: folderResult.deletedFolderPaths,
        deletedFolderItems: folderResult.deletedFolderItems,
        manualReviewFolderPaths: folderResult.manualReviewPaths,
        manualReviewItems: folderResult.manualReviewItems,
        items: [...(pendingRows ?? []), ...mappedFolderItems],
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
      const { data: pendingFolderRows } = await adminClient
        .from("drive_folder_deletion_queue")
        .select("id, drive_folder_id, folder_path, source_invoice_id, source_folio, status, retry_count, last_error, review_reason, next_retry_at, updated_at")
        .eq("organization_id", staff.organizationId)
        .in("status", ["PENDING", "IN_PROGRESS", "FAILED", "MANUAL_REVIEW"])
        .order("depth", { ascending: false })
        .limit(50);

      const mappedFolderItems = (pendingFolderRows ?? []).map((f: Record<string, unknown>) => ({
        id: String(f.id ?? ""),
        drive_file_id: `folder:${String(f.folder_path ?? f.drive_folder_id ?? "")}`,
        source_invoice_id: f.source_invoice_id ?? null,
        source_folio: String(f.source_folio ?? "CARPETA"),
        status: String(f.status ?? "PENDING"),
        retry_count: Number(f.retry_count ?? 0),
        last_error: f.review_reason ?? f.last_error ?? null,
        next_retry_at: f.next_retry_at ?? null,
        updated_at: f.updated_at ?? null,
      }));
      const filesCount = pendingRows?.length ?? 0;
      const autoFoldersCount = (pendingFolderRows ?? []).filter((r: Record<string, unknown>) => r.status !== "MANUAL_REVIEW").length;
      const reviewFoldersCount = (pendingFolderRows ?? []).filter((r: Record<string, unknown>) => r.status === "MANUAL_REVIEW").length;
      return jsonResponse({
        pendingCount: filesCount + autoFoldersCount,
        pendingFilesCount: filesCount,
        pendingFolderCount: autoFoldersCount,
        pendingReviewFolderCount: reviewFoldersCount,
        items: [...(pendingRows ?? []), ...mappedFolderItems],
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
        : {
          processed: 0,
          driveFilesDeleted: 0,
          pendingDriveDeletions: 0,
          pendingQueueCount: 0,
          driveErrors: [],
          discoveredParentIds: [],
        };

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

    if (action === "recover_empty_folders") {
      if (req.method !== "POST") {
        return jsonResponse({ error: "Método no permitido." }, 405);
      }
      if (staff.role !== "ADMIN") {
        return jsonResponse({ error: "Solo el Administrador puede analizar o limpiar carpetas vacías en Google Drive." }, 403);
      }
      const payload = await req.json().catch(() => ({}));
      const dryRun = payload.dryRun !== false;
      const confirmDelete = payload.confirmDelete === true;
      if (!dryRun && !confirmDelete) {
        return jsonResponse({
          error: "La vista previa es el modo predeterminado. Se requiere confirmación explícita (confirmDelete: true) para eliminar carpetas vacías.",
        }, 400);
      }
      const minAgeMinutes = Math.max(5, Math.min(1440, Number(payload.minAgeMinutes ?? 15) || 15));
      const reason = String(payload.reason ?? "Limpieza administrativa de carpetas vacías de MATHERRAM").trim();

      const oauthReady = isDriveOAuthConfigured();
      const candidates = oauthReady ? await listManagedEmptyFolderCandidatesForScan(250, minAgeMinutes) : [];
      const scannedIds = new Set(candidates.map((c) => c.drive_folder_id));

      // Also include any folders queued in MANUAL_REVIEW that were missed by minAgeMinutes filter
      const { data: reviewQueueRows } = await adminClient
        .from("drive_folder_deletion_queue")
        .select("drive_folder_id, folder_path, folder_name, parent_drive_id, depth, source_invoice_id")
        .eq("organization_id", staff.organizationId)
        .eq("status", "MANUAL_REVIEW")
        .limit(50);

      if (oauthReady && Array.isArray(reviewQueueRows)) {
        for (const r of reviewQueueRows) {
          const fid = String(r.drive_folder_id ?? "").trim();
          if (!fid || scannedIds.has(fid)) continue;
          const liveMeta = await inspectDriveFolderMetadataForScan(fid).catch(() => null);
          if (liveMeta) {
            candidates.push({
              ...liveMeta,
              ...(r.source_invoice_id ? { source_invoice_id: String(r.source_invoice_id) } : {}),
            } as typeof liveMeta & { source_invoice_id?: string });
            scannedIds.add(fid);
          }
        }
      }

      // Recover historical ownership from trustworthy Supabase records & stamp Drive appProperties before classification
      const recovery = await recoverAndPatchFolderOwnership(
        candidates as unknown as Array<Record<string, unknown>>,
      );
      for (const c of candidates) {
        if (recovery.patchedIds.has(c.drive_folder_id)) {
          c.app_properties = {
            ...(c.app_properties ?? {}),
            app: "MATHERRAM",
            organization_id: staff.organizationId,
          };
        }
      }

      const { data: classifyRes, error: classifyErr } = await adminClient.rpc("fn_classify_empty_drive_folders", {
        p_org_id: staff.organizationId,
        p_candidates: candidates,
        p_actor_uid: staff.userId,
        p_dry_run: dryRun,
        p_confirm_delete: !dryRun && confirmDelete,
        p_reason: reason,
      });
      if (classifyErr) {
        return jsonResponse({ error: classifyErr.message }, 400);
      }

      const emptyFolderIds = Array.isArray(classifyRes?.empty_folder_ids)
        ? (classifyRes.empty_folder_ids as string[])
        : [];
      const emptyFolderPaths = Array.isArray(classifyRes?.empty_folder_paths)
        ? (classifyRes.empty_folder_paths as string[])
        : [];
      const manualReviewPaths = Array.isArray(classifyRes?.manual_review_paths)
        ? (classifyRes.manual_review_paths as string[])
        : [];

      const mapClassifiedItems = (rawArr: unknown, fallbackReason: string): FolderCleanupItemInfo[] => {
        if (!Array.isArray(rawArr)) return [];
        return rawArr
          .filter((x): x is Record<string, unknown> => Boolean(x && typeof x === "object"))
          .map((x) => {
            const path = String(x.folder_path ?? "");
            const rawName = String(x.friendly_name ?? x.folder_name ?? "");
            return {
              id: String(x.drive_folder_id ?? ""),
              name: formatFriendlyFolderName(rawName, path),
              path,
              reason: String(x.reason ?? fallbackReason),
            };
          });
      };

      const emptyFolderItems = mapClassifiedItems(classifyRes?.empty_folder_items, "Carpeta vacía verificada");
      const classifiedManualItems = mapClassifiedItems(
        classifyRes?.manual_review_items,
        "No se pudo comprobar que esta carpeta pertenece a MATHERRAM.",
      );

      const scannedFolders = Number(classifyRes?.scanned_folders ?? candidates.length);
      const emptyFoldersFound = Number(classifyRes?.empty_folders_found ?? emptyFolderIds.length);
      const occupiedOrTrashedCount = Number(classifyRes?.occupied_or_trashed_count ?? 0);
      const protectedCount = Number(classifyRes?.protected_count ?? 0);
      const manualReviewCount = Number(classifyRes?.manual_review_count ?? 0);

      if (dryRun) {
        const { count: pendingFolderCount } = await adminClient
          .from("drive_folder_deletion_queue")
          .select("id", { count: "exact", head: true })
          .eq("organization_id", staff.organizationId)
          .in("status", ["PENDING", "IN_PROGRESS", "FAILED"]);

        return jsonResponse({
          dryRun: true,
          confirmDelete: false,
          driveConfigured: oauthReady,
          scannedFolders,
          emptyFoldersFound,
          emptyFolderPaths,
          emptyFolderItems,
          occupiedOrTrashedCount,
          protectedCount,
          manualReviewCount,
          manualReviewPaths,
          manualReviewItems: classifiedManualItems,
          recoveredOwnershipCount: recovery.recoveredCount,
          foldersDeleted: 0,
          pendingFolderDeletions: 0,
          foldersSkipped: 0,
          pendingFolderCount: Number(pendingFolderCount ?? 0),
          folderErrors: oauthReady ? [] : ["Google Drive no está conectado en el servidor."],
          deletedFolderPaths: [],
          deletedFolderItems: [],
        }, 200);
      }

      const cleanupRes = emptyFolderIds.length > 0
        ? await processDriveFolderCleanupQueue(emptyFolderIds, true, {
          action: "DRIVE_EMPTY_FOLDERS_MANUAL_RECOVERY",
          targetId: "empty_folder_scan",
          reason,
        }, "ADMIN_CONFIRMED")
        : {
          processed: 0,
          foldersDeleted: 0,
          pendingFolderDeletions: 0,
          foldersSkipped: 0,
          foldersPendingReview: 0,
          pendingFolderQueueCount: 0,
          folderErrors: [] as string[],
          deletedFolderPaths: [] as string[],
          deletedFolderItems: [] as FolderCleanupItemInfo[],
          skippedReasons: [] as string[],
          manualReviewPaths: [] as string[],
          manualReviewReasons: [] as string[],
          manualReviewItems: [] as FolderCleanupItemInfo[],
        };

      const mergedManualItemsMap = new Map<string, FolderCleanupItemInfo>();
      for (const item of [...classifiedManualItems, ...cleanupRes.manualReviewItems]) {
        const key = item.id || item.path || item.name;
        if (!mergedManualItemsMap.has(key)) mergedManualItemsMap.set(key, item);
      }
      const mergedManualReviewPaths = [...new Set([...manualReviewPaths, ...cleanupRes.manualReviewPaths])];
      const mergedManualReviewCount = Math.max(manualReviewCount, mergedManualReviewPaths.length, cleanupRes.foldersPendingReview);

      return jsonResponse({
        dryRun: false,
        confirmDelete: true,
        driveConfigured: oauthReady,
        scannedFolders,
        emptyFoldersFound,
        emptyFolderPaths,
        emptyFolderItems,
        occupiedOrTrashedCount,
        protectedCount,
        manualReviewCount: mergedManualReviewCount,
        manualReviewPaths: mergedManualReviewPaths,
        manualReviewItems: [...mergedManualItemsMap.values()],
        recoveredOwnershipCount: recovery.recoveredCount,
        foldersDeleted: cleanupRes.foldersDeleted,
        pendingFolderDeletions: cleanupRes.pendingFolderDeletions,
        foldersSkipped: cleanupRes.foldersSkipped,
        foldersPendingReview: cleanupRes.foldersPendingReview,
        pendingFolderCount: cleanupRes.pendingFolderQueueCount,
        folderErrors: cleanupRes.folderErrors,
        deletedFolderPaths: cleanupRes.deletedFolderPaths,
        deletedFolderItems: cleanupRes.deletedFolderItems,
      }, 200);
    }

    return jsonResponse({ error: "Acción no soportada." }, 400);
  } catch (err) {
    const message = err instanceof Error ? err.message : "Error interno en drive-proxy.";
    console.error("[drive-proxy]", message);
    return jsonResponse({ error: message }, 500);
  }
});
