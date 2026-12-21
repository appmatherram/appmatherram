import { SupabaseClient } from "https://esm.sh/@supabase/supabase-js@2.49.1";

const GOOGLE_OAUTH_TOKEN_URL = "https://oauth2.googleapis.com/token";
const DRIVE_API_BASE = "https://www.googleapis.com/drive/v3";
const DRIVE_UPLOAD_BASE = "https://www.googleapis.com/upload/drive/v3";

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
  category: "FACTURA_PDF" | "FACTURA_XML" | "EVIDENCIA_FOTO" | "REPORTE" | "RESPALDO";
  year?: number;
  month?: number;
  supplierName?: string;
  invoiceLabel?: string;
  receptionLabel?: string;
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
  const url = `${DRIVE_API_BASE}/files?q=${encodeURIComponent(qParts.join(" and "))}&fields=files(id,name)&pageSize=5`;
  const res = await fetch(url, {
    headers: { Authorization: `Bearer ${accessToken}` },
  });
  if (!res.ok) {
    throw new Error(`Drive search error (${res.status})`);
  }
  const data = await res.json();
  return data.files?.[0]?.id ?? null;
}

async function createDriveFolder(accessToken: string, name: string, parentId?: string): Promise<string> {
  const metadata: Record<string, unknown> = {
    name,
    mimeType: "application/vnd.google-apps.folder",
  };
  if (parentId) {
    metadata.parents = [parentId];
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
): Promise<{ folderId: string; folderPath: string }> {
  const fullPath = segments.join("/");
  const { data: cached } = await adminClient
    .from("drive_folders_cache")
    .select("drive_folder_id")
    .eq("folder_path", fullPath)
    .maybeSingle();

  if (cached?.drive_folder_id) {
    return { folderId: cached.drive_folder_id, folderPath: fullPath };
  }

  const accessToken = await getDriveAccessToken();
  const explicitRootId = (Deno.env.get("DRIVE_ROOT_FOLDER_ID") ?? "").trim();

  let currentParentId: string | undefined = undefined;
  let runningPath = "";

  for (let i = 0; i < segments.length; i++) {
    const seg = segments[i];
    runningPath = runningPath ? `${runningPath}/${seg}` : seg;

    if (i === 0 && seg === "MATHERRAM" && explicitRootId) {
      currentParentId = explicitRootId;
      await adminClient.from("drive_folders_cache").upsert({
        folder_path: runningPath,
        drive_folder_id: explicitRootId,
        parent_drive_id: null,
        folder_name: seg,
        organization_id: organizationId,
      });
      continue;
    }

    const { data: cachedStep } = await adminClient
      .from("drive_folders_cache")
      .select("drive_folder_id")
      .eq("folder_path", runningPath)
      .maybeSingle();

    if (cachedStep?.drive_folder_id) {
      currentParentId = cachedStep.drive_folder_id;
      continue;
    }

    let folderId = await findDriveFolder(accessToken, seg, currentParentId);
    if (!folderId) {
      folderId = await createDriveFolder(accessToken, seg, currentParentId);
    }

    await adminClient.from("drive_folders_cache").upsert({
      folder_path: runningPath,
      drive_folder_id: folderId,
      parent_drive_id: currentParentId ?? null,
      folder_name: seg,
      organization_id: organizationId,
    });
    currentParentId = folderId;
  }

  return { folderId: currentParentId!, folderPath: fullPath };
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
  if (res.status === 404) {
    return { deleted: false, notFound: true };
  }
  if (!res.ok) {
    const t = await res.text();
    throw new Error(`Drive delete failed (${res.status}): ${t.slice(0, 180)}`);
  }
  return { deleted: true, notFound: false };
}

export async function verifyPrivateFileExistsInDrive(driveFileId: string): Promise<{
  exists: boolean;
  trashed: boolean;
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
    return { exists: false, trashed: true };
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
    name: typeof json.name === "string" ? json.name : undefined,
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

  // Only inspect managed reception subfolders (Facturas & Evidencias), never Respaldos/Reportes or external folders
  const queue: Array<{ id: string; name: string; ancestors: string[]; depth: number }> = [];
  for (const topName of ["Facturas", "Evidencias"]) {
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
          const rawProps = f.appProperties && typeof f.appProperties === "object"
            ? (f.appProperties as Record<string, unknown>)
            : {};
          const appProperties: Record<string, string> = {};
          for (const [pk, pv] of Object.entries(rawProps)) {
            if (typeof pv === "string" && pv.trim()) {
              appProperties[pk] = pv.trim();
            }
          }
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
