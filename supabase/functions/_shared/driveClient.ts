import { SupabaseClient } from "https://esm.sh/@supabase/supabase-js@2.49.1";

const GOOGLE_OAUTH_TOKEN_URL = "https://oauth2.googleapis.com/token";
const DRIVE_API_BASE = "https://www.googleapis.com/drive/v3";
const DRIVE_UPLOAD_BASE = "https://www.googleapis.com/upload/drive/v3";

const PROTECTED_ROOT_FOLDER_SEGMENTS = new Set([
  "matherram",
  "facturas",
  "evidencias",
  "tareas",
  "reportes",
  "respaldos",
]);

export function isProtectedMatherramFolderPath(folderPath: string): boolean {
  const clean = folderPath.trim().replace(/^\/+|\/+$/g, "");
  if (!clean) return true;
  const lower = clean.toLowerCase();
  if (
    lower === "matherram" ||
    lower === "matherram/facturas" ||
    lower === "matherram/evidencias" ||
    lower === "matherram/tareas" ||
    lower === "matherram/reportes" ||
    lower === "matherram/respaldos"
  ) {
    return true;
  }
  const parts = clean.split("/").filter(Boolean);
  if (parts.length <= 2) return true;
  const root = parts[0]?.toLowerCase() ?? "";
  const section = parts[1]?.toLowerCase() ?? "";
  if (root !== "matherram") return true;
  return section !== "facturas" && section !== "evidencias" && section !== "tareas";
}

export function isDedicatedLeafFolderPath(folderPath: string, sourceInvoiceId?: string | null): boolean {
  const clean = folderPath.trim().replace(/^\/+|\/+$/g, "");
  if (!clean || isProtectedMatherramFolderPath(clean)) return false;
  const parts = clean.split("/").filter(Boolean);
  if (parts.length < 5) return false;
  const section = (parts[1] ?? "").toLowerCase();
  const leaf = parts[parts.length - 1] ?? "";
  const cleanInvoice = (sourceInvoiceId ?? "").trim();
  const matchesId = !cleanInvoice || leaf === cleanInvoice || leaf.endsWith(`_${cleanInvoice}`);
  if (section === "facturas" && parts.length === 6) return matchesId;
  if ((section === "evidencias" || section === "tareas") && parts.length === 5) return matchesId;
  return false;
}

export function formatFriendlyFolderName(folderName?: string | null, folderPath?: string | null): string {
  const cleanPath = (folderPath ?? "").trim().replace(/^\/+|\/+$/g, "");
  const fallbackSeg = cleanPath.split("/").filter(Boolean).pop() ?? "";
  const raw = (folderName ?? "").trim() || fallbackSeg;
  if (!raw) return "Carpeta";
  const stripped = raw
    .replace(/_(inv|tsk|rec)_[0-9a-zA-Z-]+$/i, "")
    .replace(/[\s_-]+$/g, "")
    .trim();
  return stripped || raw;
}

let cachedAccessToken = "";
let cachedTokenExpiresAtMs = 0;

export async function getDriveAccessToken(): Promise<string> {
  const now = Date.now();
  if (cachedAccessToken && now < cachedTokenExpiresAtMs - 60_000) {
    return cachedAccessToken;
  }

  const clientId = Deno.env.get("GOOGLE_CLIENT_ID") ?? "";
  const clientSecret = Deno.env.get("GOOGLE_CLIENT_SECRET") ?? "";
  const refreshToken = Deno.env.get("GOOGLE_REFRESH_TOKEN") ?? "";
  if (!clientId || !clientSecret || !refreshToken) {
    throw new Error("Falta configuración OAuth de Google Drive en secretos del servidor.");
  }

  const body = new URLSearchParams({
    client_id: clientId,
    client_secret: clientSecret,
    refresh_token: refreshToken,
    grant_type: "refresh_token",
  });

  const res = await fetch(GOOGLE_OAUTH_TOKEN_URL, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: body.toString(),
  });
  if (!res.ok) {
    const errText = await res.text();
    throw new Error(`No se pudo renovar token OAuth de Google Drive (${res.status}): ${errText.slice(0, 200)}`);
  }
  const payload = await res.json();
  cachedAccessToken = payload.access_token;
  const expiresInSec = Number(payload.expires_in ?? 3500);
  cachedTokenExpiresAtMs = now + expiresInSec * 1000;
  return cachedAccessToken;
}

export function sanitizeFolderSegment(raw: string, fallback = "SIN_NOMBRE"): string {
  const cleaned = (raw || "")
    .normalize("NFD")
    .replace(/[\u0300-\u036f]/g, "")
    .replace(/[\\/:*?"<>|#]+/g, "_")
    .replace(/\s+/g, " ")
    .trim()
    .slice(0, 64);
  return cleaned || fallback;
}

export function monthNameEs(monthIndex1To12: number): string {
  const months = [
    "01_Enero", "02_Febrero", "03_Marzo", "04_Abril", "05_Mayo", "06_Junio",
    "07_Julio", "08_Agosto", "09_Septiembre", "10_Octubre", "11_Noviembre", "12_Diciembre",
  ];
  return months[(monthIndex1To12 - 1 + 12) % 12] ?? "01_Enero";
}

export function buildCanonicalFolderSegments(params: {
  category: "FACTURA_PDF" | "FACTURA_XML" | "EVIDENCIA_FOTO" | "TAREA_EVIDENCIA" | "REPORTE" | "RESPALDO";
  year?: number;
  month?: number;
  supplierName?: string;
  invoiceLabel?: string;
  receptionLabel?: string;
  taskLabel?: string;
}): string[] {
  const now = new Date();
  const yr = String(params.year ?? now.getUTCFullYear());
  const mo = monthNameEs(params.month ?? (now.getUTCMonth() + 1));
  switch (params.category) {
    case "FACTURA_PDF":
    case "FACTURA_XML":
      return [
        "MATHERRAM",
        "Facturas",
        yr,
        mo,
        sanitizeFolderSegment(params.supplierName ?? "", "PROVEEDOR"),
        sanitizeFolderSegment(params.invoiceLabel ?? "", "FACTURA"),
      ];
    case "EVIDENCIA_FOTO":
      return [
        "MATHERRAM",
        "Evidencias",
        yr,
        mo,
        sanitizeFolderSegment(params.receptionLabel ?? params.invoiceLabel ?? "", "RECEPCION"),
      ];
    case "TAREA_EVIDENCIA":
      return [
        "MATHERRAM",
        "Tareas",
        yr,
        mo,
        sanitizeFolderSegment(params.taskLabel ?? params.receptionLabel ?? "", "TAREA"),
      ];
    case "REPORTE":
      return ["MATHERRAM", "Reportes"];
    case "RESPALDO":
      return ["MATHERRAM", "Respaldos"];
  }
}

async function findDriveFolder(accessToken: string, name: string, parentId?: string): Promise<string | null> {
  const escaped = name.replace(/'/g, "\\'");
  const qParts = [
    "mimeType = 'application/vnd.google-apps.folder'",
    "trashed = false",
    `name = '${escaped}'`,
  ];
  if (parentId) {
    qParts.push(`'${parentId}' in parents`);
  }
  const url = `${DRIVE_API_BASE}/files?q=${encodeURIComponent(qParts.join(" and "))}&fields=files(id,name)&includeItemsFromAllDrives=false&supportsAllDrives=false&pageSize=5`;
  const res = await fetch(url, {
    headers: { Authorization: `Bearer ${accessToken}` },
  });
  if (!res.ok) {
    throw new Error(`Drive search error (${res.status})`);
  }
  const data = await res.json();
  return data.files?.[0]?.id ?? null;
}

async function createDriveFolder(
  accessToken: string,
  name: string,
  parentId?: string,
  appProperties?: Record<string, string>,
): Promise<string> {
  const metadata: Record<string, unknown> = {
    name,
    mimeType: "application/vnd.google-apps.folder",
  };
  if (parentId) {
    metadata.parents = [parentId];
  }
  if (appProperties && Object.keys(appProperties).length > 0) {
    metadata.appProperties = appProperties;
  }
  const res = await fetch(`${DRIVE_API_BASE}/files?fields=id`, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${accessToken}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify(metadata),
  });
  if (!res.ok) {
    const t = await res.text();
    throw new Error(`Drive folder creation error (${res.status}): ${t.slice(0, 180)}`);
  }
  const data = await res.json();
  return data.id;
}

export async function ensureDriveFolderHierarchy(
  adminClient: SupabaseClient,
  segments: string[],
  organizationId = "matherram",
): Promise<{
  folderId: string;
  folderPath: string;
  folderEntries: Array<{ folder_path: string; drive_folder_id: string }>;
}> {
  const fullPath = segments.join("/");
  const { data: cached } = await adminClient
    .from("drive_folders_cache")
    .select("drive_folder_id, deletion_locked_at")
    .eq("folder_path", fullPath)
    .eq("organization_id", organizationId)
    .maybeSingle();

  const hierarchyPaths: string[] = [];
  for (let i = 0; i < segments.length; i++) {
    hierarchyPaths.push(segments.slice(0, i + 1).join("/"));
  }

  const patchFolderEntriesIfNeeded = async (
    accessToken: string,
    entries: Array<{ folder_path: string; drive_folder_id: string }>,
  ) => {
    for (const entry of entries) {
      const segName = entry.folder_path.split("/").pop() ?? "";
      const kind = PROTECTED_ROOT_FOLDER_SEGMENTS.has(segName.toLowerCase()) ? "MANAGED_ROOT" : "MANAGED_FOLDER";
      try {
        await patchDriveFolderAppProperties(accessToken, entry.drive_folder_id, organizationId, kind);
      } catch {
        // Best-effort metadata tagging
      }
    }
  };

  if (cached?.drive_folder_id && !cached.deletion_locked_at) {
    const driveCheck = isDriveOAuthConfigured()
      ? await verifyPrivateFileExistsInDrive(cached.drive_folder_id)
      : { exists: true, trashed: false, verified: true };

    if (driveCheck.exists && !driveCheck.trashed) {
      const { error: touchErr } = await adminClient
        .from("drive_folders_cache")
        .update({ last_write_at: new Date().toISOString() })
        .eq("organization_id", organizationId)
        .in("folder_path", hierarchyPaths);
      if (touchErr) {
        console.warn("[driveClient] drive_folders_cache touch warning:", touchErr.message);
      }

      const { data: cachedEntries, error: cacheEntriesErr } = await adminClient
        .from("drive_folders_cache")
        .select("folder_path, drive_folder_id")
        .eq("organization_id", organizationId)
        .in("folder_path", hierarchyPaths);
      if (cacheEntriesErr) {
        console.warn("[driveClient] drive_folders_cache read warning:", cacheEntriesErr.message);
      }

      const resolvedEntries = Array.isArray(cachedEntries)
        ? cachedEntries.map((r: { folder_path: string; drive_folder_id: string }) => ({
          folder_path: r.folder_path,
          drive_folder_id: r.drive_folder_id,
        }))
        : [{ folder_path: fullPath, drive_folder_id: cached.drive_folder_id }];

      if (isDriveOAuthConfigured()) {
        try {
          const accessToken = await getDriveAccessToken();
          await patchFolderEntriesIfNeeded(accessToken, resolvedEntries);
        } catch (patchErr) {
          console.warn("[driveClient] patchFolderEntriesIfNeeded warning:", patchErr instanceof Error ? patchErr.message : String(patchErr));
        }
      }

      return {
        folderId: cached.drive_folder_id,
        folderPath: fullPath,
        folderEntries: resolvedEntries,
      };
    }
  }

  const accessToken = await getDriveAccessToken();
  const explicitRootId = (Deno.env.get("DRIVE_ROOT_FOLDER_ID") ?? "").trim();

  let currentParentId: string | undefined = undefined;
  let runningPath = "";
  const folderEntries: Array<{ folder_path: string; drive_folder_id: string }> = [];

  for (let i = 0; i < segments.length; i++) {
    const seg = segments[i];
    runningPath = runningPath ? `${runningPath}/${seg}` : seg;

    if (i === 0 && seg === "MATHERRAM" && explicitRootId) {
      currentParentId = explicitRootId;
      const { error: rootUpsertErr } = await adminClient.from("drive_folders_cache").upsert({
        folder_path: runningPath,
        drive_folder_id: explicitRootId,
        parent_drive_id: null,
        folder_name: seg,
        organization_id: organizationId,
        deletion_locked_at: null,
        deletion_lock_owner: null,
        last_write_at: new Date().toISOString(),
      });
      if (rootUpsertErr) {
        throw new Error(`No se pudo registrar carpeta raíz en drive_folders_cache: ${rootUpsertErr.message}`);
      }
      folderEntries.push({ folder_path: runningPath, drive_folder_id: explicitRootId });
      continue;
    }

    const { data: cachedStep } = await adminClient
      .from("drive_folders_cache")
      .select("drive_folder_id, deletion_locked_at")
      .eq("folder_path", runningPath)
      .eq("organization_id", organizationId)
      .maybeSingle();

    if (cachedStep?.drive_folder_id && !cachedStep.deletion_locked_at) {
      const stepExists = await verifyPrivateFileExistsInDrive(cachedStep.drive_folder_id);
      if (stepExists.exists && !stepExists.trashed) {
        currentParentId = cachedStep.drive_folder_id;
        const kind = PROTECTED_ROOT_FOLDER_SEGMENTS.has(seg.toLowerCase()) ? "MANAGED_ROOT" : "MANAGED_FOLDER";
        try {
          await patchDriveFolderAppProperties(accessToken, cachedStep.drive_folder_id, organizationId, kind);
        } catch (patchErr) {
          console.warn("[driveClient] patchDriveFolderAppProperties warning:", patchErr instanceof Error ? patchErr.message : String(patchErr));
        }
        const { error: stepTouchErr } = await adminClient
          .from("drive_folders_cache")
          .update({ last_write_at: new Date().toISOString() })
          .eq("organization_id", organizationId)
          .eq("folder_path", runningPath);
        if (stepTouchErr) {
          console.warn("[driveClient] drive_folders_cache step touch warning:", stepTouchErr.message);
        }
        folderEntries.push({ folder_path: runningPath, drive_folder_id: cachedStep.drive_folder_id });
        continue;
      }
    }

    let folderId = await findDriveFolder(accessToken, seg, currentParentId);
    const kind = PROTECTED_ROOT_FOLDER_SEGMENTS.has(seg.toLowerCase()) ? "MANAGED_ROOT" : "MANAGED_FOLDER";
    if (!folderId) {
      folderId = await createDriveFolder(accessToken, seg, currentParentId, {
        app: "MATHERRAM",
        organization_id: organizationId,
        kind,
      });
    } else {
      try {
        await patchDriveFolderAppProperties(accessToken, folderId, organizationId, kind);
      } catch (patchErr) {
        console.warn("[driveClient] patchDriveFolderAppProperties warning:", patchErr instanceof Error ? patchErr.message : String(patchErr));
      }
    }

    const { error: upsertErr } = await adminClient.from("drive_folders_cache").upsert({
      folder_path: runningPath,
      drive_folder_id: folderId,
      parent_drive_id: currentParentId ?? null,
      folder_name: seg,
      organization_id: organizationId,
      deletion_locked_at: null,
      deletion_lock_owner: null,
      last_write_at: new Date().toISOString(),
    });
    if (upsertErr) {
      throw new Error(`No se pudo guardar carpeta ${runningPath} en drive_folders_cache: ${upsertErr.message}`);
    }
    folderEntries.push({ folder_path: runningPath, drive_folder_id: folderId });
    currentParentId = folderId;
  }

  return { folderId: currentParentId!, folderPath: fullPath, folderEntries };
}

export async function uploadPrivateFileToDrive(params: {
  accessToken: string;
  folderId: string;
  fileName: string;
  mimeType: string;
  bytes: Uint8Array;
  appProperties?: Record<string, string>;
}): Promise<{ driveFileId: string; byteSize: number }> {
  const boundary = `matherram_${crypto.randomUUID().replace(/-/g, "")}`;
  const cleanAppProps: Record<string, string> = {};
  if (params.appProperties) {
    for (const [k, v] of Object.entries(params.appProperties)) {
      const key = k.trim().slice(0, 48);
      const val = String(v ?? "").trim().slice(0, 64);
      if (key && val) {
        cleanAppProps[key] = val;
      }
    }
  }
  const metadataPayload: Record<string, unknown> = {
    name: params.fileName,
    parents: [params.folderId],
  };
  if (Object.keys(cleanAppProps).length > 0) {
    metadataPayload.appProperties = cleanAppProps;
  }
  const metadataPart = JSON.stringify(metadataPayload);

  const encoder = new TextEncoder();
  const preamble = encoder.encode(
    `--${boundary}\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n${metadataPart}\r\n--${boundary}\r\nContent-Type: ${params.mimeType}\r\n\r\n`,
  );
  const closing = encoder.encode(`\r\n--${boundary}--`);

  const body = new Uint8Array(preamble.length + params.bytes.length + closing.length);
  body.set(preamble, 0);
  body.set(params.bytes, preamble.length);
  body.set(closing, preamble.length + params.bytes.length);

  // Files remain strictly private to the single MATHERRAM Drive account (no public sharing ACLs).
  const res = await fetch(`${DRIVE_UPLOAD_BASE}/files?uploadType=multipart&fields=id,size`, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${params.accessToken}`,
      "Content-Type": `multipart/related; boundary=${boundary}`,
    },
    body,
  });

  if (!res.ok) {
    const t = await res.text();
    throw new Error(`Drive upload failed (${res.status}): ${t.slice(0, 200)}`);
  }
  const json = await res.json();
  return {
    driveFileId: json.id,
    byteSize: Number(json.size ?? params.bytes.length),
  };
}

export function isDriveOAuthConfigured(): boolean {
  const clientId = (Deno.env.get("GOOGLE_CLIENT_ID") ?? "").trim();
  const clientSecret = (Deno.env.get("GOOGLE_CLIENT_SECRET") ?? "").trim();
  const refreshToken = (Deno.env.get("GOOGLE_REFRESH_TOKEN") ?? "").trim();
  return Boolean(clientId && clientSecret && refreshToken);
}

export async function downloadPrivateFileFromDrive(driveFileId: string): Promise<Response> {
  const accessToken = await getDriveAccessToken();
  const res = await fetch(`${DRIVE_API_BASE}/files/${encodeURIComponent(driveFileId)}?alt=media`, {
    headers: { Authorization: `Bearer ${accessToken}` },
  });
  if (!res.ok) {
    throw new Error(`Drive download failed (${res.status})`);
  }
  return res;
}

export async function deletePrivateFileFromDrive(driveFileId: string): Promise<{ deleted: boolean; notFound: boolean }> {
  const accessToken = await getDriveAccessToken();
  const res = await fetch(`${DRIVE_API_BASE}/files/${encodeURIComponent(driveFileId)}`, {
    method: "DELETE",
    headers: { Authorization: `Bearer ${accessToken}` },
  });
  if (res.status === 404 || res.status === 410) {
    return { deleted: false, notFound: true };
  }
  if (!res.ok) {
    const t = await res.text();
    throw new Error(`Drive delete failed (${res.status}): ${t.slice(0, 180)}`);
  }
  return { deleted: true, notFound: false };
}

export async function deletePrivateEmptyFolderFromDrive(
  driveFolderId: string,
): Promise<{ deleted: boolean; notFound: boolean }> {
  return await deletePrivateFileFromDrive(driveFolderId);
}

export async function verifyPrivateFileExistsInDrive(driveFileId: string): Promise<{
  exists: boolean;
  trashed: boolean;
  verified: boolean;
  name?: string;
}> {
  const accessToken = await getDriveAccessToken();
  const res = await fetch(
    `${DRIVE_API_BASE}/files/${encodeURIComponent(driveFileId)}?fields=id,name,trashed`,
    {
      headers: { Authorization: `Bearer ${accessToken}` },
    },
  );
  if (res.status === 404) {
    return { exists: false, trashed: true, verified: true };
  }
  if (!res.ok) {
    const t = await res.text();
    throw new Error(`Drive verify failed (${res.status}): ${t.slice(0, 180)}`);
  }
  const json = await res.json();
  const trashed = Boolean(json.trashed ?? false);
  return {
    exists: !trashed,
    trashed,
    verified: true,
    name: typeof json.name === "string" ? json.name : undefined,
  };
}

export async function getFileParentIdsFromDrive(driveFileId: string): Promise<string[]> {
  if (!isDriveOAuthConfigured()) return [];
  try {
    const accessToken = await getDriveAccessToken();
    const res = await fetch(
      `${DRIVE_API_BASE}/files/${encodeURIComponent(driveFileId)}?fields=parents&supportsAllDrives=false`,
      { headers: { Authorization: `Bearer ${accessToken}` } },
    );
    if (!res.ok) return [];
    const json = await res.json();
    return Array.isArray(json.parents)
      ? json.parents.map((p: unknown) => String(p ?? "").trim()).filter(Boolean)
      : [];
  } catch {
    return [];
  }
}

type DriveItemMetadata = {
  id: string;
  name: string;
  mimeType: string;
  trashed: boolean;
  shared: boolean;
  ownedByMe: boolean;
  modifiedTime: string;
  version: string;
  appProperties: Record<string, string>;
  parents: string[];
};

function sanitizeAppProps(raw: unknown): Record<string, string> {
  const out: Record<string, string> = {};
  if (!raw || typeof raw !== "object") return out;
  for (const [k, v] of Object.entries(raw as Record<string, unknown>)) {
    if (typeof v === "string" && v.trim()) {
      out[k.trim()] = v.trim();
    }
  }
  return out;
}

async function fetchDriveItemMetadata(
  accessToken: string,
  itemId: string,
): Promise<DriveItemMetadata | null> {
  const res = await fetch(
    `${DRIVE_API_BASE}/files/${encodeURIComponent(itemId)}?fields=id,name,mimeType,trashed,shared,ownedByMe,modifiedTime,version,appProperties,parents&supportsAllDrives=false`,
    { headers: { Authorization: `Bearer ${accessToken}` } },
  );
  if (res.status === 404) return null;
  if (!res.ok) {
    const t = await res.text();
    throw new Error(`Drive metadata failed (${res.status}): ${t.slice(0, 180)}`);
  }
  const json = await res.json();
  return {
    id: String(json.id ?? itemId),
    name: String(json.name ?? ""),
    mimeType: String(json.mimeType ?? ""),
    trashed: Boolean(json.trashed ?? false),
    shared: Boolean(json.shared ?? false),
    ownedByMe: json.ownedByMe === undefined ? true : Boolean(json.ownedByMe),
    modifiedTime: String(json.modifiedTime ?? ""),
    version: json.version !== undefined && json.version !== null ? String(json.version) : "",
    appProperties: sanitizeAppProps(json.appProperties),
    parents: Array.isArray(json.parents) ? json.parents.map((p: unknown) => String(p ?? "")).filter(Boolean) : [],
  };
}

export async function patchDriveFolderAppProperties(
  accessToken: string,
  folderId: string,
  expectedOrgId: string,
  kind: "MANAGED_ROOT" | "MANAGED_FOLDER" = "MANAGED_FOLDER",
): Promise<{ patched: boolean; blockedForeignOrg: boolean }> {
  const meta = await fetchDriveItemMetadata(accessToken, folderId);
  if (!meta || meta.trashed || meta.mimeType !== "application/vnd.google-apps.folder") {
    return { patched: false, blockedForeignOrg: false };
  }
  if (meta.shared || !meta.ownedByMe) {
    return { patched: false, blockedForeignOrg: false };
  }
  const currentApp = meta.appProperties.app ?? "";
  const currentOrg = meta.appProperties.organization_id ?? "";
  if ((currentApp && currentApp !== "MATHERRAM") || (currentOrg && currentOrg !== expectedOrgId)) {
    return { patched: false, blockedForeignOrg: true };
  }
  if (currentApp === "MATHERRAM" && currentOrg === expectedOrgId) {
    return { patched: false, blockedForeignOrg: false };
  }

  const nextProps: Record<string, string> = {
    ...meta.appProperties,
    app: "MATHERRAM",
    organization_id: expectedOrgId,
    kind: meta.appProperties.kind || kind,
  };
  const res = await fetch(
    `${DRIVE_API_BASE}/files/${encodeURIComponent(folderId)}?fields=id,appProperties&supportsAllDrives=false`,
    {
      method: "PATCH",
      headers: {
        Authorization: `Bearer ${accessToken}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify({ appProperties: nextProps }),
    },
  );
  if (!res.ok) {
    return { patched: false, blockedForeignOrg: false };
  }
  return { patched: true, blockedForeignOrg: false };
}

async function countDirectFolderChildrenAllPages(
  accessToken: string,
  folderId: string,
): Promise<{ activeCount: number; trashedCount: number; subfolderCount: number }> {
  let pageToken = "";
  let activeCount = 0;
  let trashedCount = 0;
  let subfolderCount = 0;

  do {
    const params = new URLSearchParams({
      q: `'${folderId}' in parents`,
      fields: "nextPageToken,files(id,mimeType,trashed)",
      includeItemsFromAllDrives: "false",
      supportsAllDrives: "false",
      pageSize: "100",
    });
    if (pageToken) {
      params.set("pageToken", pageToken);
    }
    const res = await fetch(`${DRIVE_API_BASE}/files?${params.toString()}`, {
      headers: { Authorization: `Bearer ${accessToken}` },
    });
    if (!res.ok) {
      const t = await res.text();
      throw new Error(`Drive folder children check failed (${res.status}): ${t.slice(0, 180)}`);
    }
    const json = await res.json();
    const files = Array.isArray(json.files) ? json.files : [];
    for (const child of files) {
      const isTrashed = Boolean(child.trashed ?? false);
      if (isTrashed) {
        trashedCount++;
      } else {
        activeCount++;
        if (child.mimeType === "application/vnd.google-apps.folder") {
          subfolderCount++;
        }
      }
    }
    pageToken = typeof json.nextPageToken === "string" ? json.nextPageToken : "";
  } while (pageToken);

  return { activeCount, trashedCount, subfolderCount };
}

export async function resolveDriveFolderAncestryInMatherram(
  accessToken: string,
  folderId: string,
): Promise<{
  verifiedInMatherram: boolean;
  resolvedPath: string;
  depth: number;
  parentIdsChain: string[];
}> {
  const explicitRootId = (Deno.env.get("DRIVE_ROOT_FOLDER_ID") ?? "").trim();
  const rootId = explicitRootId || (await findDriveFolder(accessToken, "MATHERRAM")) || "";
  const segments: string[] = [];
  const parentIdsChain: string[] = [];
  const visited = new Set<string>();
  let cursor: string | undefined = folderId;

  for (let step = 0; step < 10 && cursor; step++) {
    if (visited.has(cursor)) break;
    visited.add(cursor);
    const meta = await fetchDriveItemMetadata(accessToken, cursor);
    if (!meta || meta.mimeType !== "application/vnd.google-apps.folder" || meta.trashed) {
      return { verifiedInMatherram: false, resolvedPath: "", depth: 0, parentIdsChain };
    }
    segments.unshift(meta.name);
    if (cursor === rootId || (meta.name === "MATHERRAM" && !rootId)) {
      const resolvedPath = segments.join("/");
      const section = segments[1]?.toLowerCase() ?? "";
      const verified = segments[0] === "MATHERRAM" && (section === "facturas" || section === "evidencias" || section === "tareas");
      return {
        verifiedInMatherram: verified,
        resolvedPath,
        depth: Math.max(0, segments.length - 1),
        parentIdsChain,
      };
    }
    const nextParent = meta.parents[0];
    if (nextParent) parentIdsChain.push(nextParent);
    cursor = nextParent;
  }

  return { verifiedInMatherram: false, resolvedPath: segments.join("/"), depth: 0, parentIdsChain };
}

export async function inspectDriveFolderForSafeDeletion(params: {
  driveFolderId: string;
  expectedFolderPath?: string;
  expectedOrgId: string;
  hasTrustedDbCacheMatch?: boolean;
  minQuietAgeMs?: number;
  bypassRecentModifiedCheckForVerifiedLeaf?: boolean;
  bypassRecentModifiedCheckForEmptiedParent?: boolean;
  sourceInvoiceId?: string | null;
}): Promise<{
  alreadyGone: boolean;
  safeToDelete: boolean;
  requiresManualReview: boolean;
  reason?: string;
  resolvedPath?: string;
  parentId?: string | null;
  activeChildCount: number;
  trashedChildCount: number;
  snapshotModifiedTime?: string;
  snapshotVersion?: string;
}> {
  const quietMs = Math.max(30_000, params.minQuietAgeMs ?? 120_000);
  const accessToken = await getDriveAccessToken();
  const meta = await fetchDriveItemMetadata(accessToken, params.driveFolderId);
  if (!meta || meta.trashed) {
    return {
      alreadyGone: true,
      safeToDelete: false,
      requiresManualReview: false,
      reason: meta ? "La carpeta ya estaba en papelera" : "La carpeta ya no existe en Drive",
      parentId: meta?.parents?.[0] ?? null,
      activeChildCount: 0,
      trashedChildCount: 0,
    };
  }

  if (meta.mimeType !== "application/vnd.google-apps.folder") {
    return {
      alreadyGone: false,
      safeToDelete: false,
      requiresManualReview: false,
      reason: "El elemento no corresponde a una carpeta",
      activeChildCount: 0,
      trashedChildCount: 0,
    };
  }

  if (meta.shared || !meta.ownedByMe) {
    return {
      alreadyGone: false,
      safeToDelete: false,
      requiresManualReview: true,
      reason: "Carpeta compartida; se conserva para revisión",
      activeChildCount: 0,
      trashedChildCount: 0,
    };
  }

  const ancestry = await resolveDriveFolderAncestryInMatherram(accessToken, params.driveFolderId);
  const pathToCheck = ancestry.resolvedPath || params.expectedFolderPath || meta.name;

  if (!ancestry.verifiedInMatherram || isProtectedMatherramFolderPath(pathToCheck) || ancestry.depth < 2) {
    return {
      alreadyGone: false,
      safeToDelete: false,
      requiresManualReview: false,
      reason: "Carpeta principal de MATHERRAM protegida",
      resolvedPath: pathToCheck,
      activeChildCount: 0,
      trashedChildCount: 0,
    };
  }

  const appTag = meta.appProperties.app ?? "";
  const appOrgId = meta.appProperties.organization_id ?? "";
  if (appOrgId && appOrgId !== params.expectedOrgId) {
    return {
      alreadyGone: false,
      safeToDelete: false,
      requiresManualReview: false,
      reason: "Carpeta perteneciente a otra organización",
      resolvedPath: pathToCheck,
      activeChildCount: 0,
      trashedChildCount: 0,
    };
  }

  const ownershipVerified =
    (appTag === "MATHERRAM" && appOrgId === params.expectedOrgId) ||
    (ancestry.verifiedInMatherram && Boolean(params.hasTrustedDbCacheMatch) && (!appTag || appTag === "MATHERRAM"));

  if (!ownershipVerified) {
    return {
      alreadyGone: false,
      safeToDelete: false,
      requiresManualReview: true,
      reason: "No se pudo comprobar que esta carpeta pertenece a MATHERRAM",
      resolvedPath: pathToCheck,
      activeChildCount: 0,
      trashedChildCount: 0,
    };
  }

  // First check actual contents (active + trashed) so occupied folders are cleanly preserved (SKIPPED),
  // rather than wrongly entering MANUAL_REVIEW because of modifiedTime!
  const children1 = await countDirectFolderChildrenAllPages(accessToken, params.driveFolderId);
  if (children1.activeCount > 0 || children1.trashedCount > 0) {
    return {
      alreadyGone: false,
      safeToDelete: false,
      requiresManualReview: false,
      reason: "Conservada porque contiene archivos o subcarpetas",
      resolvedPath: pathToCheck,
      activeChildCount: children1.activeCount,
      trashedChildCount: children1.trashedCount,
    };
  }

  // Quiescence guard: bypass modifiedTime cooldown ONLY for:
  // (a) verified exclusive leaf self-cleanup immediately after deleting its files, or
  // (b) a verified MATHERRAM hierarchy parent folder just emptied in the same bottom-up run
  //     (because Google Drive updates parent.modifiedTime when its child folder is deleted).
  // Live 2-pass active+trashed child count + version/modifiedTime diff below still catches concurrent writes.
  const canBypassLeafCooldown = Boolean(
    params.bypassRecentModifiedCheckForVerifiedLeaf &&
    params.hasTrustedDbCacheMatch &&
    isDedicatedLeafFolderPath(pathToCheck, params.sourceInvoiceId),
  );
  const canBypassEmptiedParentCooldown = Boolean(
    params.bypassRecentModifiedCheckForEmptiedParent &&
    ownershipVerified &&
    (params.hasTrustedDbCacheMatch || ancestry.verifiedInMatherram) &&
    ancestry.depth >= 2 &&
    !isProtectedMatherramFolderPath(pathToCheck),
  );
  const canBypassCooldown = canBypassLeafCooldown || canBypassEmptiedParentCooldown;
  const modMs = meta.modifiedTime ? Date.parse(meta.modifiedTime) : NaN;
  if (!canBypassCooldown && !Number.isNaN(modMs) && Date.now() - modMs < quietMs) {
    return {
      alreadyGone: false,
      safeToDelete: false,
      requiresManualReview: true,
      reason: "Tuvo cambios recientes; conservada para revisión",
      resolvedPath: pathToCheck,
      activeChildCount: 0,
      trashedChildCount: 0,
    };
  }

  // Second immediate verification pass before physical DELETE (detects concurrent Drive writes between list & delete)
  const meta2 = await fetchDriveItemMetadata(accessToken, params.driveFolderId);
  if (!meta2 || meta2.trashed) {
    return {
      alreadyGone: true,
      safeToDelete: false,
      requiresManualReview: false,
      reason: meta2 ? "La carpeta pasó a papelera en Drive durante la verificación" : "La carpeta dejó de existir en Drive",
      resolvedPath: pathToCheck,
      parentId: meta.parents?.[0] ?? ancestry.parentIdsChain?.[0] ?? null,
      activeChildCount: 0,
      trashedChildCount: 0,
    };
  }
  const children2 = await countDirectFolderChildrenAllPages(accessToken, params.driveFolderId);
  if (children2.activeCount > 0 || children2.trashedCount > 0) {
    return {
      alreadyGone: false,
      safeToDelete: false,
      requiresManualReview: true,
      reason: `Se detectaron archivos agregados concurrentemente antes de eliminar (${children2.activeCount} activos, ${children2.trashedCount} en papelera); pendiente de revisión`,
      resolvedPath: pathToCheck,
      parentId: meta2.parents?.[0] ?? meta.parents?.[0] ?? ancestry.parentIdsChain?.[0] ?? null,
      activeChildCount: children2.activeCount,
      trashedChildCount: children2.trashedCount,
    };
  }

  if (
    (meta.modifiedTime && meta2.modifiedTime && meta2.modifiedTime !== meta.modifiedTime) ||
    (meta.version && meta2.version && meta2.version !== meta.version)
  ) {
    return {
      alreadyGone: false,
      safeToDelete: false,
      requiresManualReview: true,
      reason: "Cambio concurrente de versión/fecha detectado en Drive entre verificación y borrado; pendiente de revisión",
      resolvedPath: pathToCheck,
      parentId: meta2.parents?.[0] ?? meta.parents?.[0] ?? ancestry.parentIdsChain?.[0] ?? null,
      activeChildCount: 0,
      trashedChildCount: 0,
    };
  }

  return {
    alreadyGone: false,
    safeToDelete: true,
    requiresManualReview: false,
    resolvedPath: pathToCheck,
    parentId: meta2.parents?.[0] ?? meta.parents?.[0] ?? ancestry.parentIdsChain?.[0] ?? null,
    activeChildCount: 0,
    trashedChildCount: 0,
    snapshotModifiedTime: meta2.modifiedTime,
    snapshotVersion: meta2.version,
  };
}

export interface DriveListedCandidate {
  drive_file_id: string;
  name: string;
  parent_names: string[];
  created_time: string;
  mime_type: string;
  shared: boolean;
  owned_by_me: boolean;
  app_properties: Record<string, string>;
  matherram_folder_verified: boolean;
}

export interface DriveEmptyFolderCandidate {
  drive_folder_id: string;
  name: string;
  folder_path: string;
  parent_drive_id: string | null;
  depth: number;
  created_time: string;
  shared: boolean;
  owned_by_me: boolean;
  app_properties: Record<string, string>;
  active_child_count: number;
  trashed_child_count: number;
  matherram_folder_verified: boolean;
}

export async function inspectDriveFolderMetadataForScan(
  driveFolderId: string,
): Promise<DriveEmptyFolderCandidate | null> {
  if (!isDriveOAuthConfigured()) return null;
  const accessToken = await getDriveAccessToken();
  const meta = await fetchDriveItemMetadata(accessToken, driveFolderId);
  if (!meta || meta.trashed || meta.mimeType !== "application/vnd.google-apps.folder") {
    return null;
  }
  const ancestry = await resolveDriveFolderAncestryInMatherram(accessToken, driveFolderId);
  const children = await countDirectFolderChildrenAllPages(accessToken, driveFolderId);
  const folderPath = ancestry.resolvedPath || meta.name;
  return {
    drive_folder_id: meta.id,
    name: meta.name,
    folder_path: folderPath,
    parent_drive_id: meta.parents[0] ?? null,
    depth: ancestry.depth,
    created_time: meta.modifiedTime,
    shared: meta.shared,
    owned_by_me: meta.ownedByMe,
    app_properties: meta.appProperties,
    active_child_count: children.activeCount,
    trashed_child_count: children.trashedCount,
    matherram_folder_verified: ancestry.verifiedInMatherram,
  };
}

export async function listManagedEmptyFolderCandidatesDetailed(
  maxFolders = 500,
  minAgeMinutes = 15,
): Promise<{
  candidates: DriveEmptyFolderCandidate[];
  truncated: boolean;
  maxFolders: number;
}> {
  if (!isDriveOAuthConfigured()) {
    return { candidates: [], truncated: false, maxFolders };
  }
  const accessToken = await getDriveAccessToken();
  const explicitRootId = (Deno.env.get("DRIVE_ROOT_FOLDER_ID") ?? "").trim();
  const rootFolderId = explicitRootId || (await findDriveFolder(accessToken, "MATHERRAM"));
  if (!rootFolderId) {
    return { candidates: [], truncated: false, maxFolders };
  }

  const cutoffMs = Date.now() - Math.max(5, minAgeMinutes) * 60_000;
  const queue: Array<{
    id: string;
    name: string;
    parentId: string | null;
    path: string;
    depth: number;
    createdTime: string;
    shared: boolean;
    ownedByMe: boolean;
    appProperties: Record<string, string>;
  }> = [];

  for (const topName of ["Facturas", "Evidencias", "Tareas"]) {
    const topId = await findDriveFolder(accessToken, topName, rootFolderId);
    if (topId) {
      queue.push({
        id: topId,
        name: topName,
        parentId: rootFolderId,
        path: `MATHERRAM/${topName}`,
        depth: 1,
        createdTime: "",
        shared: false,
        ownedByMe: true,
        appProperties: {},
      });
    }
  }

  const visited = new Set<string>();
  const results: DriveEmptyFolderCandidate[] = [];

  while (queue.length > 0 && results.length < maxFolders) {
    const current = queue.shift()!;
    if (visited.has(current.id) || current.depth > 8) continue;
    visited.add(current.id);

    let activeCount = 0;
    let trashedCount = 0;
    let pageToken = "";

    do {
      const params = new URLSearchParams({
        q: `'${current.id}' in parents`,
        fields: "nextPageToken,files(id,name,mimeType,createdTime,modifiedTime,trashed,shared,ownedByMe,appProperties,parents)",
        includeItemsFromAllDrives: "false",
        supportsAllDrives: "false",
        pageSize: "100",
      });
      if (pageToken) params.set("pageToken", pageToken);

      const res = await fetch(`${DRIVE_API_BASE}/files?${params.toString()}`, {
        headers: { Authorization: `Bearer ${accessToken}` },
      });
      if (!res.ok) {
        const t = await res.text();
        throw new Error(`Drive folder scan failed (${res.status}): ${t.slice(0, 180)}`);
      }
      const json = await res.json();
      const files = Array.isArray(json.files) ? json.files : [];
      for (const f of files) {
        const fId = String(f.id ?? "").trim();
        if (!fId) continue;
        const isTrashed = Boolean(f.trashed ?? false);
        if (isTrashed) {
          trashedCount++;
          continue;
        }
        activeCount++;
        if (f.mimeType === "application/vnd.google-apps.folder" && current.depth < 8 && !visited.has(fId)) {
          const fName = String(f.name ?? "").trim();
          queue.push({
            id: fId,
            name: fName,
            parentId: current.id,
            path: `${current.path}/${fName}`,
            depth: current.depth + 1,
            createdTime: String(f.modifiedTime ?? f.createdTime ?? ""),
            shared: Boolean(f.shared ?? false),
            ownedByMe: f.ownedByMe === undefined ? true : Boolean(f.ownedByMe),
            appProperties: sanitizeAppProps(f.appProperties),
          });
        }
      }
      pageToken = typeof json.nextPageToken === "string" ? json.nextPageToken : "";
    } while (pageToken);

    if (current.depth >= 2 && !isProtectedMatherramFolderPath(current.path)) {
      const ts = current.createdTime ? Date.parse(current.createdTime) : NaN;
      const oldEnough = Number.isNaN(ts) || ts <= cutoffMs;
      if (oldEnough) {
        results.push({
          drive_folder_id: current.id,
          name: current.name,
          folder_path: current.path,
          parent_drive_id: current.parentId,
          depth: current.depth,
          created_time: current.createdTime,
          shared: current.shared,
          owned_by_me: current.ownedByMe,
          app_properties: current.appProperties,
          active_child_count: activeCount,
          trashed_child_count: trashedCount,
          matherram_folder_verified: true,
        });
      }
    }
  }

  const truncated = queue.length > 0 && results.length >= maxFolders;
  // Deepest folders first so nested empty parents can be rolled up cleanly
  const sorted = results.sort((a, b) => b.depth - a.depth || b.folder_path.length - a.folder_path.length);
  return { candidates: sorted, truncated, maxFolders };
}

export async function listManagedEmptyFolderCandidatesForScan(
  maxFolders = 500,
  minAgeMinutes = 15,
): Promise<DriveEmptyFolderCandidate[]> {
  const { candidates } = await listManagedEmptyFolderCandidatesDetailed(maxFolders, minAgeMinutes);
  return candidates;
}

export async function listManagedDocumentFilesForOrphanScan(
  maxFiles = 400,
): Promise<DriveListedCandidate[]> {
  if (!isDriveOAuthConfigured()) {
    return [];
  }
  const accessToken = await getDriveAccessToken();
  const explicitRootId = (Deno.env.get("DRIVE_ROOT_FOLDER_ID") ?? "").trim();
  const rootFolderId = explicitRootId || (await findDriveFolder(accessToken, "MATHERRAM"));
  if (!rootFolderId) {
    return [];
  }

  // Only inspect managed reception/task subfolders, never Respaldos/Reportes or external folders
  const queue: Array<{ id: string; name: string; ancestors: string[]; depth: number }> = [];
  for (const topName of ["Facturas", "Evidencias", "Tareas"]) {
    const topId = await findDriveFolder(accessToken, topName, rootFolderId);
    if (topId) {
      queue.push({ id: topId, name: topName, ancestors: ["MATHERRAM", topName], depth: 0 });
    }
  }

  const visitedFolders = new Set<string>();
  const results: DriveListedCandidate[] = [];

  while (queue.length > 0 && results.length < maxFiles) {
    const current = queue.shift()!;
    if (visitedFolders.has(current.id) || current.depth > 8) {
      continue;
    }
    visitedFolders.add(current.id);

    let pageToken = "";
    do {
      const q = `'${current.id}' in parents and trashed = false`;
      const params = new URLSearchParams({
        q,
        fields: "nextPageToken,files(id,name,mimeType,createdTime,shared,ownedByMe,appProperties,parents)",
        includeItemsFromAllDrives: "false",
        supportsAllDrives: "false",
        pageSize: "100",
      });
      if (pageToken) {
        params.set("pageToken", pageToken);
      }
      const res = await fetch(`${DRIVE_API_BASE}/files?${params.toString()}`, {
        headers: { Authorization: `Bearer ${accessToken}` },
      });
      if (!res.ok) {
        const t = await res.text();
        throw new Error(`Drive list failed (${res.status}): ${t.slice(0, 180)}`);
      }
      const json = await res.json();
      const files = Array.isArray(json.files) ? json.files : [];
      for (const f of files) {
        const fId = typeof f.id === "string" ? f.id : "";
        const fName = typeof f.name === "string" ? f.name : "";
        const fMime = typeof f.mimeType === "string" ? f.mimeType : "";
        const fCreated = typeof f.createdTime === "string" ? f.createdTime : "";
        if (!fId) continue;

        if (fMime === "application/vnd.google-apps.folder") {
          if (!visitedFolders.has(fId) && current.depth < 8) {
            queue.push({
              id: fId,
              name: fName,
              ancestors: [...current.ancestors, fName].filter(Boolean),
              depth: current.depth + 1,
            });
          }
        } else if (results.length < maxFiles) {
          const appProperties = sanitizeAppProps(f.appProperties);
          results.push({
            drive_file_id: fId,
            name: fName,
            parent_names: current.ancestors,
            created_time: fCreated,
            mime_type: fMime,
            shared: Boolean(f.shared ?? false),
            owned_by_me: f.ownedByMe === undefined ? true : Boolean(f.ownedByMe),
            app_properties: appProperties,
            matherram_folder_verified: true,
          });
        }
      }
      pageToken = typeof json.nextPageToken === "string" ? json.nextPageToken : "";
    } while (pageToken && results.length < maxFiles);
  }

  return results;
}

export async function getDriveStorageQuota(): Promise<{
  configured: boolean;
  limitBytes: number;
  usageBytes: number;
  usageInDriveBytes: number;
  availableBytes: number;
}> {
  const clientId = Deno.env.get("GOOGLE_CLIENT_ID") ?? "";
  const refreshToken = Deno.env.get("GOOGLE_REFRESH_TOKEN") ?? "";
  if (!clientId || !refreshToken) {
    return {
      configured: false,
      limitBytes: 0,
      usageBytes: 0,
      usageInDriveBytes: 0,
      availableBytes: 0,
    };
  }
  const accessToken = await getDriveAccessToken();
  const res = await fetch(`${DRIVE_API_BASE}/about?fields=storageQuota`, {
    headers: { Authorization: `Bearer ${accessToken}` },
  });
  if (!res.ok) {
    throw new Error(`Drive about quota failed (${res.status})`);
  }
  const json = await res.json();
  const q = json.storageQuota ?? {};
  const limitBytes = Number(q.limit ?? 0);
  const usageBytes = Number(q.usage ?? 0);
  const usageInDriveBytes = Number(q.usageInDrive ?? 0);
  return {
    configured: true,
    limitBytes,
    usageBytes,
    usageInDriveBytes,
    availableBytes: Math.max(0, limitBytes - usageBytes),
  };
}
