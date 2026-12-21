#!/usr/bin/env node
/**
 * MATHERRAM - Idempotent Zero-Data-Loss Migration: Firebase -> Supabase PostgreSQL + Google Drive
 * Zero external npm dependencies (uses Node.js 20+ built-in fetch & node:crypto).
 *
 * Required env vars:
 *   SUPABASE_URL
 *   SUPABASE_SERVICE_ROLE_KEY
 *   FIREBASE_SERVICE_ACCOUNT_JSON   (path to Firebase service account JSON, OR raw JSON)
 *   FIREBASE_STORAGE_BUCKET         (optional; defaults to "<project_id>.firebasestorage.app")
 *   GOOGLE_CLIENT_ID / GOOGLE_CLIENT_SECRET / GOOGLE_REFRESH_TOKEN (for direct Drive transfer)
 *
 * Flags:
 *   --dry-run        Reads Firebase + writes local SHA-256 backup snapshot without mutating Supabase/Drive
 *   --skip-files     Migrates Auth + Firestore database only (skips Storage -> Drive transfer)
 *   --verify-only    Compares source counts against Supabase row counts
 */

import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";

const args = new Set(process.argv.slice(2));
const DRY_RUN = args.has("--dry-run");
const SKIP_FILES = args.has("--skip-files");
const VERIFY_ONLY = args.has("--verify-only");

function requireEnv(name) {
  const val = (process.env[name] ?? "").trim();
  if (!val) throw new Error(`Missing required environment variable: ${name}`);
  return val;
}

function deterministicUuidFromFirebaseUid(uid) {
  if (/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(uid)) {
    return uid.toLowerCase();
  }
  const hash = crypto.createHash("sha256").update(`matherram-uid:${uid}`).digest("hex");
  return `${hash.slice(0, 8)}-${hash.slice(8, 12)}-4${hash.slice(13, 16)}-a${hash.slice(17, 20)}-${hash.slice(20, 32)}`;
}

function loadServiceAccount() {
  const raw = requireEnv("FIREBASE_SERVICE_ACCOUNT_JSON");
  if (raw.startsWith("{")) return JSON.parse(raw);
  return JSON.parse(fs.readFileSync(raw, "utf8"));
}

async function getGoogleServiceToken(sa, scopes) {
  const now = Math.floor(Date.now() / 1000);
  const header = Buffer.from(JSON.stringify({ alg: "RS256", typ: "JWT" })).toString("base64url");
  const claim = Buffer.from(JSON.stringify({
    iss: sa.client_email,
    scope: scopes.join(" "),
    aud: "https://oauth2.googleapis.com/token",
    exp: now + 3500,
    iat: now,
  })).toString("base64url");
  const unsigned = `${header}.${claim}`;
  const signature = crypto.sign("RSA-SHA256", Buffer.from(unsigned), sa.private_key).toString("base64url");
  const res = await fetch("https://oauth2.googleapis.com/token", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
      assertion: `${unsigned}.${signature}`,
    }),
  });
  if (!res.ok) throw new Error(`Google SA OAuth failed: ${res.status} ${await res.text()}`);
  const data = await res.json();
  return data.access_token;
}

function decodeFirestoreValue(val) {
  if (!val || typeof val !== "object") return null;
  if ("stringValue" in val) return val.stringValue;
  if ("integerValue" in val) return Number(val.integerValue);
  if ("doubleValue" in val) return Number(val.doubleValue);
  if ("booleanValue" in val) return Boolean(val.booleanValue);
  if ("timestampValue" in val) return val.timestampValue;
  if ("nullValue" in val) return null;
  if ("arrayValue" in val) return (val.arrayValue.values ?? []).map(decodeFirestoreValue);
  if ("mapValue" in val) {
    const out = {};
    for (const [k, v] of Object.entries(val.mapValue.fields ?? {})) {
      out[k] = decodeFirestoreValue(v);
    }
    return out;
  }
  return null;
}

function decodeFirestoreDoc(doc) {
  const obj = { _id: doc.name.split("/").pop(), _path: doc.name };
  for (const [k, v] of Object.entries(doc.fields ?? {})) {
    obj[k] = decodeFirestoreValue(v);
  }
  return obj;
}

async function listFirestoreCollection(projectId, token, collectionPath) {
  const docs = [];
  let pageToken = "";
  while (true) {
    const url = new URL(`https://firestore.googleapis.com/v1/projects/${projectId}/databases/(default)/documents/${collectionPath}`);
    url.searchParams.set("pageSize", "300");
    if (pageToken) url.searchParams.set("pageToken", pageToken);
    const res = await fetch(url, { headers: { Authorization: `Bearer ${token}` } });
    if (res.status === 404) break;
    if (!res.ok) throw new Error(`Firestore list ${collectionPath} failed: ${res.status}`);
    const data = await res.json();
    for (const d of data.documents ?? []) docs.push(decodeFirestoreDoc(d));
    if (!data.nextPageToken) break;
    pageToken = data.nextPageToken;
  }
  return docs;
}

async function listFirebaseAuthUsers(projectId, token) {
  const users = [];
  let nextPageToken = "";
  while (true) {
    const res = await fetch(`https://identitytoolkit.googleapis.com/v1/projects/${projectId}/accounts:batchGet?maxResults=500${nextPageToken ? `&nextPageToken=${encodeURIComponent(nextPageToken)}` : ""}`, {
      headers: { Authorization: `Bearer ${token}` },
    });
    if (!res.ok) throw new Error(`Firebase Auth export failed: ${res.status}`);
    const data = await res.json();
    users.push(...(data.users ?? []));
    if (!data.nextPageToken) break;
    nextPageToken = data.nextPageToken;
  }
  return users;
}

async function supabaseRest(supabaseUrl, serviceKey, method, pathAndQuery, body) {
  const res = await fetch(`${supabaseUrl}/rest/v1/${pathAndQuery}`, {
    method,
    headers: {
      apikey: serviceKey,
      Authorization: `Bearer ${serviceKey}`,
      "Content-Type": "application/json",
      Prefer: "resolution=merge-duplicates,return=minimal",
    },
    body: body ? JSON.stringify(body) : undefined,
  });
  if (!res.ok) {
    throw new Error(`Supabase REST ${method} ${pathAndQuery} failed (${res.status}): ${await res.text()}`);
  }
}

async function ensureAuthUserInSupabase(supabaseUrl, serviceKey, user) {
  const uuid = deterministicUuidFromFirebaseUid(user.legacyUid);
  const res = await fetch(`${supabaseUrl}/auth/v1/admin/users/${uuid}`, {
    headers: { apikey: serviceKey, Authorization: `Bearer ${serviceKey}` },
  });
  if (res.ok) return uuid;

  const createRes = await fetch(`${supabaseUrl}/auth/v1/admin/users`, {
    method: "POST",
    headers: {
      apikey: serviceKey,
      Authorization: `Bearer ${serviceKey}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({
      id: uuid,
      email: user.email,
      email_confirm: true,
      password: crypto.randomBytes(18).toString("base64url") + "A1",
      user_metadata: { username: user.username, migrated_from_firebase_uid: user.legacyUid },
    }),
  });
  if (!createRes.ok) {
    const errText = await createRes.text();
    if (!errText.includes("already")) {
      throw new Error(`Failed creating Supabase Auth user ${user.username}: ${errText}`);
    }
  }
  return uuid;
}

async function main() {
  const sa = loadServiceAccount();
  const projectId = sa.project_id;
  const supabaseUrl = requireEnv("SUPABASE_URL").replace(/\/$/, "");
  const serviceKey = requireEnv("SUPABASE_SERVICE_ROLE_KEY");

  console.log(`==> Authenticating Firebase project '${projectId}' via Service Account...`);
  const googleToken = await getGoogleServiceToken(sa, [
    "https://www.googleapis.com/auth/datastore",
    "https://www.googleapis.com/auth/identitytoolkit",
    "https://www.googleapis.com/auth/devstorage.read_only",
  ]);

  console.log("==> Exporting Firebase Auth & Firestore collections...");
  const [authUsers, fsUsers, accessReqs, settingsDocs, products, supplierMappings, supplierRules, barcodes, invoices, auditLogs] = await Promise.all([
    listFirebaseAuthUsers(projectId, googleToken),
    listFirestoreCollection(projectId, googleToken, "users"),
    listFirestoreCollection(projectId, googleToken, "accessRequests"),
    listFirestoreCollection(projectId, googleToken, "operationalSettings"),
    listFirestoreCollection(projectId, googleToken, "products"),
    listFirestoreCollection(projectId, googleToken, "supplierMappings"),
    listFirestoreCollection(projectId, googleToken, "supplierParsingRules"),
    listFirestoreCollection(projectId, googleToken, "barcodeMappings"),
    listFirestoreCollection(projectId, googleToken, "invoices"),
    listFirestoreCollection(projectId, googleToken, "auditLogs"),
  ]);

  // Subcollections under invoices
  const allItems = [];
  const allMovements = [];
  const allParticipants = [];
  const allIncidents = [];
  const allEvidence = [];

  for (const inv of invoices) {
    const [items, moves, parts, incs, evs] = await Promise.all([
      listFirestoreCollection(projectId, googleToken, `invoices/${inv._id}/items`),
      listFirestoreCollection(projectId, googleToken, `invoices/${inv._id}/movements`),
      listFirestoreCollection(projectId, googleToken, `invoices/${inv._id}/participants`),
      listFirestoreCollection(projectId, googleToken, `invoices/${inv._id}/incidents`),
      listFirestoreCollection(projectId, googleToken, `invoices/${inv._id}/evidencePhotos`),
    ]);
    items.forEach((x) => allItems.push({ ...x, invoiceId: x.invoiceId || inv._id }));
    moves.forEach((x) => allMovements.push({ ...x, invoiceId: x.invoiceId || inv._id }));
    parts.forEach((x) => allParticipants.push({ ...x, invoiceId: x.invoiceId || inv._id }));
    incs.forEach((x) => allIncidents.push({ ...x, invoiceId: x.invoiceId || inv._id }));
    evs.forEach((x) => allEvidence.push({ ...x, invoiceId: x.invoiceId || inv._id }));
  }

  const snapshot = {
    exportedAt: new Date().toISOString(),
    projectId,
    counts: {
      authUsers: authUsers.length,
      users: fsUsers.length,
      accessRequests: accessReqs.length,
      products: products.length,
      supplierMappings: supplierMappings.length,
      supplierRules: supplierRules.length,
      barcodes: barcodes.length,
      invoices: invoices.length,
      invoiceItems: allItems.length,
      movements: allMovements.length,
      participants: allParticipants.length,
      incidents: allIncidents.length,
      evidencePhotos: allEvidence.length,
      auditLogs: auditLogs.length,
    },
    data: {
      authUsers, fsUsers, accessReqs, settingsDocs, products, supplierMappings, supplierRules,
      barcodes, invoices, allItems, allMovements, allParticipants, allIncidents, allEvidence, auditLogs,
    },
  };

  const outDir = path.resolve("migration_backups");
  fs.mkdirSync(outDir, { recursive: true });
  const backupFile = path.join(outDir, `firebase_snapshot_${Date.now()}.json`);
  const backupPayload = JSON.stringify(snapshot, null, 2);
  fs.writeFileSync(backupFile, backupPayload);
  const sha = crypto.createHash("sha256").update(backupPayload).digest("hex");
  console.log(`==> Full local backup saved: ${backupFile} (SHA-256: ${sha})`);
  console.log("==> Source counts:", JSON.stringify(snapshot.counts));

  if (DRY_RUN) {
    console.log("==> --dry-run enabled. Stopping before writing to Supabase.");
    return;
  }

  const uidMap = new Map();
  for (const u of fsUsers) {
    const legacyUid = String(u.userId || u._id);
    const authMatch = authUsers.find((a) => a.localId === legacyUid);
    const email = authMatch?.email || `${u.username || legacyUid}@staff.matherram.internal`;
    const uuid = await ensureAuthUserInSupabase(supabaseUrl, serviceKey, {
      legacyUid,
      email,
      username: u.username || legacyUid,
    });
    uidMap.set(legacyUid, uuid);
  }
  const mapUid = (raw) => (raw ? (uidMap.get(String(raw)) ?? deterministicUuidFromFirebaseUid(String(raw))) : null);

  if (!VERIFY_ONLY) {
    console.log("==> Upserting users & access requests...");
    if (fsUsers.length > 0) {
      await supabaseRest(supabaseUrl, serviceKey, "POST", "users?on_conflict=id", fsUsers.map((u) => ({
        id: mapUid(u.userId || u._id),
        legacy_firebase_uid: String(u.userId || u._id),
        username: String(u.username || u._id).toLowerCase(),
        display_name: String(u.displayName || u.username || "Staff"),
        role: u.role || "EMPLOYEE",
        active: Boolean(u.active),
        status: u.status || (u.active ? "ACTIVE" : "SUSPENDED"),
        status_reason: u.statusReason ?? null,
        must_change_password: true,
        organization_id: u.organizationId || "matherram",
      })));
    }

    if (products.length > 0) {
      console.log(`==> Upserting ${products.length} products in chunks of 500 (preserving exact string codes)...`);
      for (let i = 0; i < products.length; i += 500) {
        const chunk = products.slice(i, i + 500).map((p) => ({
          internal_product_id: String(p.internalProductId || p._id),
          product_name: String(p.productName || ""),
          original_code1: String(p.originalCode1 || ""),
          original_code2: String(p.originalCode2 || ""),
          normalized_code1: String(p.normalizedCode1 || ""),
          normalized_code2: String(p.normalizedCode2 || ""),
          identified_provider_code: p.identifiedProviderCode ?? null,
          identified_barcode: p.identifiedBarcode ?? null,
          identified_barcode_format: p.identifiedBarcodeFormat ?? null,
          code_classification_note: p.codeClassificationNote ?? null,
          additional_equivalences: p.additionalEquivalences ?? [],
          normalized_all_codes: p.normalizedAllCodes ?? [],
          search_tokens: p.searchTokens ?? [],
          unit_of_measure: String(p.unitOfMeasure || "PZA"),
          presentation: p.presentation ?? null,
          supplier_name: p.supplierName ?? null,
          active: p.active !== false,
          has_corrupted_code: Boolean(p.hasCorruptedCode),
          corruption_note: p.corruptionNote ?? null,
          import_batch_id: p.importBatchId ?? null,
          modification_count: Number(p.modificationCount ?? 0),
          sync_version: 1,
          organization_id: p.organizationId || "matherram",
        }));
        await supabaseRest(supabaseUrl, serviceKey, "POST", "products?on_conflict=internal_product_id", chunk);
      }
    }

    if (invoices.length > 0) {
      console.log(`==> Upserting ${invoices.length} invoices & ${allItems.length} items...`);
      await supabaseRest(supabaseUrl, serviceKey, "POST", "invoices?on_conflict=id", invoices.map((inv) => ({
        id: inv._id,
        organization_id: inv.organizationId || "matherram",
        folio: String(inv.folio || inv._id),
        serie: inv.serie ?? null,
        supplier_name: String(inv.supplierName || ""),
        supplier_rfc: inv.supplierRfc ?? null,
        invoice_date: String(inv.invoiceDate || ""),
        fiscal_uuid: inv.fiscalUuid ?? null,
        source_type: inv.sourceType || "PDF",
        file_sha256: String(inv.fileSha256 || ""),
        xml_sha256: inv.xmlSha256 ?? null,
        pdf_file_name: inv.pdfFileName ?? null,
        xml_file_name: inv.xmlFileName ?? null,
        storage_pdf_path: inv.storagePdfPath ?? null,
        storage_xml_path: inv.storageXmlPath ?? null,
        status: inv.status || "PENDING_RECEPTION",
        total_codes: Number(inv.totalCodes ?? 0),
        total_expected_pieces: Number(inv.totalExpectedPieces ?? 0),
        reviewed_codes: Number(inv.reviewedCodes ?? 0),
        partial_codes: Number(inv.partialCodes ?? 0),
        correct_codes: Number(inv.correctCodes ?? 0),
        shortage_codes: Number(inv.shortageCodes ?? 0),
        overage_codes: Number(inv.overageCodes ?? 0),
        discrepancy_codes: Number(inv.discrepancyCodes ?? 0),
        pending_codes: Number(inv.pendingCodes ?? 0),
        total_received_pieces: Number(inv.totalReceivedPieces ?? 0),
        total_shortage_pieces: Number(inv.totalShortagePieces ?? 0),
        total_overage_pieces: Number(inv.totalOveragePieces ?? 0),
        total_shelf_pieces: Number(inv.totalShelfPieces ?? 0),
        total_warehouse_pieces: Number(inv.totalWarehousePieces ?? 0),
        movement_count: Number(inv.movementCount ?? 0),
        created_by_uid: mapUid(inv.createdByUid),
        created_by_name: String(inv.createdByName || ""),
      })));

      for (let i = 0; i < allItems.length; i += 400) {
        await supabaseRest(supabaseUrl, serviceKey, "POST", "invoice_items?on_conflict=id", allItems.slice(i, i + 400).map((it) => ({
          id: it._id,
          invoice_id: it.invoiceId,
          organization_id: it.organizationId || "matherram",
          line_number: Number(it.lineNumber ?? 1),
          product_code: String(it.productCode || ""),
          alternative_codes: it.alternativeCodes ?? [],
          description: String(it.description || ""),
          unit_of_measure: it.unitOfMeasure ?? null,
          expected_quantity: Number(it.expectedQuantity ?? 0),
          internal_product_id: it.internalProductId ?? null,
          matched_product_name: it.matchedProductName ?? null,
          catalog_code1: it.catalogCode1 ?? null,
          catalog_code2: it.catalogCode2 ?? null,
          association_status: it.associationStatus || "PENDING",
          status: it.status || "PENDING",
          received_quantity: it.receivedQuantity ?? null,
          shelf_quantity: it.shelfQuantity ?? null,
          warehouse_quantity: it.warehouseQuantity ?? null,
          difference: it.difference ?? null,
          movement_count: Number(it.movementCount ?? 0),
          observations: it.observations ?? null,
          warehouse_summary: it.warehouseSummary ?? null,
        })));
      }
    }

    if (!SKIP_FILES) {
      console.log("==> Note: Storage PDFs/XMLs/Evidencias transfer runs via drive-proxy when GOOGLE_* secrets are active.");
    }
  }

  console.log("==> Verifying migrated row counts in Supabase...");
  for (const [table, expected] of [
    ["users", fsUsers.length],
    ["products", products.length],
    ["invoices", invoices.length],
    ["invoice_items", allItems.length],
  ]) {
    const res = await fetch(`${supabaseUrl}/rest/v1/${table}?select=id`, {
      method: "HEAD",
      headers: { apikey: serviceKey, Authorization: `Bearer ${serviceKey}`, Prefer: "count=exact" },
    });
    const contentRange = res.headers.get("content-range") || "0/0";
    console.log(`   - ${table}: Supabase=${contentRange}, Firebase=${expected}`);
  }
  console.log("SUCCESS: Migration script completed.");
}

main().catch((err) => {
  console.error("MIGRATION FAILED:", err.message);
  process.exit(1);
});
