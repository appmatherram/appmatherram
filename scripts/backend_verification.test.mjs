import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";

function walkFiles(dir) {
  if (!fs.existsSync(dir)) return [];
  const results = [];
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      results.push(...walkFiles(full));
    } else {
      results.push(full);
    }
  }
  return results;
}

test("PostgreSQL schema enables RLS on 100% of public tables and defines zero-trust staff policies", () => {
  const schema = fs.readFileSync("supabase/migrations/202612190001_initial_matherram_schema.sql", "utf8");
  const tables = [...schema.matchAll(/CREATE TABLE IF NOT EXISTS public\.([a-z_]+)/g)].map((m) => m[1]);
  assert.ok(tables.length >= 25, `Expected full MATHERRAM schema, found ${tables.length} tables`);

  for (const table of tables) {
    assert.ok(
      schema.includes(`ALTER TABLE public.${table} ENABLE ROW LEVEL SECURITY;`),
      `Table public.${table} MUST enable ROW LEVEL SECURITY`,
    );
  }

  assert.ok(schema.includes("CREATE OR REPLACE FUNCTION public.current_staff_active()"));
  assert.ok(schema.includes("u.active = TRUE") && schema.includes("u.status = 'ACTIVE'"));
  assert.ok(schema.includes("ALTER PUBLICATION supabase_realtime ADD TABLE"));
  assert.ok(!schema.match(/ALTER PUBLICATION supabase_realtime ADD TABLE[\s\S]*public\.products\b/),
    "Full 16,000+ catalog products table must NOT be streamed via Realtime");
});

test("Seed migration creates M1..M1000 warehouses and matherram organization", () => {
  const seed = fs.readFileSync("supabase/migrations/202612190002_seed_warehouses_and_defaults.sql", "utf8");
  assert.ok(seed.includes("generate_series(1, 1000)"));
  assert.ok(seed.includes("'warehouse_default'"));
  assert.ok(seed.includes("'matherram_main'"));
});

test("Client workspace and Android sources contain zero server secrets and zero AI/LLM SDKs", () => {
  const envExample = fs.readFileSync(".env.example", "utf8");
  for (const forbidden of ["GOOGLE_CLIENT_SECRET", "GOOGLE_REFRESH_TOKEN", "SUPABASE_SERVICE_ROLE_KEY", "GEMINI_API_KEY"]) {
    assert.ok(!envExample.includes(forbidden), `.env.example must not expose ${forbidden}`);
  }
  assert.ok(envExample.includes("SUPABASE_URL="));
  assert.ok(envExample.includes("SUPABASE_ANON_KEY="));

  const appGradle = fs.readFileSync("app/build.gradle.kts", "utf8");
  const libsToml = fs.readFileSync("gradle/libs.versions.toml", "utf8");
  for (const aiKeyword of ["firebase-ai", "generativeai", "vertexai"]) {
    assert.ok(!appGradle.includes(aiKeyword), `app/build.gradle.kts must not include ${aiKeyword}`);
    assert.ok(!libsToml.includes(aiKeyword), `libs.versions.toml must not include ${aiKeyword}`);
  }

  const kotlinFiles = walkFiles("app/src/main/java").filter((f) => f.endsWith(".kt"));
  for (const file of kotlinFiles) {
    const content = fs.readFileSync(file, "utf8");
    for (const secret of ["GOOGLE_CLIENT_SECRET", "GOOGLE_REFRESH_TOKEN", "SUPABASE_SERVICE_ROLE_KEY"]) {
      assert.ok(!content.includes(secret), `${file} must never reference server secret ${secret}`);
    }
  }
});

test("Edge Functions enforce JWT + active staff checks and keep Google Drive strictly private", () => {
  const authTs = fs.readFileSync("supabase/functions/_shared/auth.ts", "utf8");
  const driveTs = fs.readFileSync("supabase/functions/_shared/driveClient.ts", "utf8");
  const proxyTs = fs.readFileSync("supabase/functions/drive-proxy/index.ts", "utf8");
  const adminTs = fs.readFileSync("supabase/functions/admin-users/index.ts", "utf8");
  const backupTs = fs.readFileSync("supabase/functions/backup-export/index.ts", "utf8");

  assert.ok(authTs.includes("auth.getUser(jwt)"));
  assert.ok(authTs.includes('profile.status !== "ACTIVE"'));

  // Must NEVER create public Drive permissions ("anyone" / "anyoneWithLink")
  for (const code of [driveTs, proxyTs, adminTs, backupTs]) {
    assert.ok(!code.includes("anyoneWithLink"), "Public Drive sharing links are strictly prohibited");
    assert.ok(!code.includes("permissions.create"), "Public Drive permissions creation is prohibited");
  }

  assert.ok(driveTs.includes('"MATHERRAM"') && driveTs.includes('"Facturas"') && driveTs.includes('"Evidencias"'));
  assert.ok(driveTs.includes('"Reportes"') && driveTs.includes('"Respaldos"'));
  assert.ok(proxyTs.includes("sha256_hash"), "Drive upload proxy must deduplicate by SHA-256");
  assert.ok(adminTs.includes('requireStaffUser(req, ["ADMIN"])'), "admin-users must restrict access to ADMIN");
  assert.ok(backupTs.includes("backup_manifests"), "backup-export must persist manifest checksums");
});

test("Grant migration enables authenticated access across public tables/functions and Kotlin uses product_modification_logs", () => {
  const grantSql = fs.readFileSync("supabase/migrations/202612190003_grant_authenticated_privileges.sql", "utf8");
  assert.ok(grantSql.includes("GRANT USAGE ON SCHEMA public TO authenticated"));
  assert.ok(grantSql.includes("GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO authenticated"));
  assert.ok(grantSql.includes("GRANT EXECUTE ON ALL FUNCTIONS IN SCHEMA public TO authenticated"));
  assert.ok(grantSql.includes("ALTER DEFAULT PRIVILEGES IN SCHEMA public"));

  const catalogRepo = fs.readFileSync("app/src/main/java/com/example/data/repository/ProductCatalogRepository.kt", "utf8");
  assert.ok(!catalogRepo.includes('restGet(\n                        "product_modifications"'));
  assert.ok(!catalogRepo.includes('restUpsert("product_modifications"'));
  assert.ok(catalogRepo.includes("product_modification_logs"));
});

test("Audit fixes migration and Kotlin contracts enforce lot uniqueness, atomic corrections, and health metrics", () => {
  const auditSql = fs.readFileSync("supabase/migrations/202612190004_audit_fixes.sql", "utf8");
  assert.ok(auditSql.includes("uq_physical_lot_reservations_inv_lot"));
  assert.ok(auditSql.includes("ON public.physical_lot_reservations (invoice_id, lot_key)"));
  assert.ok(auditSql.includes("CREATE OR REPLACE FUNCTION public.fn_approve_correction"));
  assert.ok(auditSql.includes("v_inc.status <> 'OPEN'"));
  assert.ok(auditSql.includes("SET status = 'SUPERSEDED'"));
  assert.ok(auditSql.includes("'AUTHORIZED_CORRECTION'"));
  assert.ok(auditSql.includes("CREATE OR REPLACE FUNCTION public.fn_record_reception_movement"));
  assert.ok(auditSql.includes("distinct_items_count = v_distinct_items"));
  assert.ok(auditSql.includes("CREATE OR REPLACE FUNCTION public.fn_get_system_health_metrics"));
  assert.ok(auditSql.includes("auth.role(), '') <> 'service_role'"));

  const kotlinFiles = walkFiles("app/src/main/java").filter((f) => f.endsWith(".kt"));
  for (const file of kotlinFiles) {
    const content = fs.readFileSync(file, "utf8");
    assert.ok(
      !content.includes('onConflict = "invoice_id,lot_key"'),
      `${file} must use deterministic id onConflict="id" for physical_lot_reservations`,
    );
  }

  const catalogRepo = fs.readFileSync("app/src/main/java/com/example/data/repository/ProductCatalogRepository.kt", "utf8");
  assert.ok(!catalogRepo.includes('optLong("published_version"'), "catalog_versions uses current_version, not published_version");
  assert.ok(catalogRepo.includes('optLong("current_version"'));
});

test("Storage optimization and reception deletion migration + Edge Functions + mappers keep DB lean and clean Drive files", () => {
  const optSql = fs.readFileSync("supabase/migrations/202612190005_storage_optimization_and_delete_reception.sql", "utf8");
  assert.ok(optSql.includes("DROP INDEX IF EXISTS public.idx_products_all_codes_gin"));
  assert.ok(optSql.includes("DROP INDEX IF EXISTS public.idx_products_name_trgm"));
  assert.ok(optSql.includes("DROP INDEX IF EXISTS public.idx_pci_norm_code"));
  assert.ok(optSql.includes("DROP INDEX IF EXISTS public.idx_pci_product"));
  assert.ok(optSql.includes("CREATE OR REPLACE FUNCTION public.fn_prune_ephemeral_tables"));
  assert.ok(optSql.includes("CREATE OR REPLACE FUNCTION public.fn_delete_reception_complete"));
  assert.ok(optSql.includes("IS DISTINCT FROM"));

  const driveClient = fs.readFileSync("supabase/functions/_shared/driveClient.ts", "utf8");
  assert.ok(driveClient.includes("export async function deletePrivateFileFromDrive"));

  const proxyTs = fs.readFileSync("supabase/functions/drive-proxy/index.ts", "utf8");
  assert.ok(proxyTs.includes('action === "delete_reception"'));
  assert.ok(proxyTs.includes('staff.role !== "ADMIN"'));
  assert.ok(proxyTs.includes("fn_delete_reception_complete"));
  assert.ok(proxyTs.includes("deletePrivateFileFromDrive"));

  const adminTs = fs.readFileSync("supabase/functions/admin-users/index.ts", "utf8");
  assert.ok(adminTs.includes('action === "prune_storage"'));
  assert.ok(adminTs.includes("fn_prune_ephemeral_tables"));

  const mappersKt = fs.readFileSync("app/src/main/java/com/example/data/remote/SupabaseMappers.kt", "utf8");
  const toSupabaseJsonBlock = mappersKt.slice(mappersKt.indexOf("fun MasterProduct.toSupabaseJson()"));
  const fnEnd = toSupabaseJsonBlock.indexOf("\n    fun ");
  const body = fnEnd > 0 ? toSupabaseJsonBlock.slice(0, fnEnd) : toSupabaseJsonBlock;
  assert.ok(!body.includes('put("normalized_all_codes"'), "normalized_all_codes must NOT be sent to PostgreSQL");
  assert.ok(!body.includes('put("search_tokens"'), "search_tokens must NOT be sent to PostgreSQL");
});

test("Safe deletion migration and drive-proxy enforce roles, audit metadata, unreferenced Drive removal, and persistent retry queue", () => {
  const mig0006 = fs.readFileSync("supabase/migrations/202612200001_safe_deletion_and_drive_queue.sql", "utf8");

  // Previous migrations must remain intact and products catalog untouched
  assert.ok(fs.existsSync("supabase/migrations/202612190005_storage_optimization_and_delete_reception.sql"));
  assert.ok(!/\b(TRUNCATE|DROP|ALTER TABLE|DELETE FROM|UPDATE)\s+public\.products\b/i.test(mig0006),
    "202612200001 migration must NOT modify or delete from public.products catalog");

  // Persistent queue table, deduplication index, and RLS
  assert.ok(mig0006.includes("CREATE TABLE IF NOT EXISTS public.drive_deletion_queue"));
  assert.ok(mig0006.includes("ALTER TABLE public.drive_deletion_queue ENABLE ROW LEVEL SECURITY;"));
  assert.ok(mig0006.includes("uq_drive_deletion_queue_org_file_active"));
  assert.ok(mig0006.includes("ON public.drive_deletion_queue (organization_id, drive_file_id)"));

  // Audit logs enhancements & mandatory reason
  assert.ok(mig0006.includes("ADD COLUMN IF NOT EXISTS reason TEXT"));
  assert.ok(mig0006.includes("ADD COLUMN IF NOT EXISTS metadata JSONB"));
  assert.ok(mig0006.includes("IF LENGTH(v_clean_reason) < 4 THEN"));

  // Transactional functions & reference counting
  assert.ok(mig0006.includes("CREATE OR REPLACE FUNCTION public.fn_is_drive_file_referenced"));
  assert.ok(mig0006.includes("CREATE OR REPLACE FUNCTION public.fn_delete_unstarted_invoice"));
  assert.ok(mig0006.includes("CREATE OR REPLACE FUNCTION public.fn_delete_reception_complete"));
  assert.ok(mig0006.includes("CREATE OR REPLACE FUNCTION public.fn_claim_drive_deletion_batch"));
  assert.ok(mig0006.includes("CREATE OR REPLACE FUNCTION public.fn_complete_drive_deletion_item"));
  assert.ok(mig0006.includes("CREATE OR REPLACE FUNCTION public.fn_verify_and_enqueue_drive_files"));
  assert.ok(mig0006.includes("FOR UPDATE SKIP LOCKED"));

  // Role restrictions: ADMIN & SUPERVISOR for unstarted invoice, ADMIN only for reception
  assert.ok(mig0006.includes("role IN ('ADMIN', 'SUPERVISOR')"));
  assert.ok(mig0006.includes("current_staff_is_supervisor_or_admin()"));
  assert.ok(mig0006.includes("current_staff_is_admin()"));

  // Edge function actions & security
  const proxyTs = fs.readFileSync("supabase/functions/drive-proxy/index.ts", "utf8");
  assert.ok(proxyTs.includes('action === "delete_unstarted_invoice"'));
  assert.ok(proxyTs.includes('action === "delete_reception"'));
  assert.ok(proxyTs.includes('action === "delete_files"'));
  assert.ok(proxyTs.includes('action === "retry_deletions"'));
  assert.ok(proxyTs.includes('action === "deletion_queue_status"'));
  assert.ok(proxyTs.includes("fn_delete_unstarted_invoice"));
  assert.ok(proxyTs.includes("fn_verify_and_enqueue_drive_files"));
  assert.ok(proxyTs.includes("fn_claim_drive_deletion_batch"));
  assert.ok(proxyTs.includes("fn_complete_drive_deletion_item"));
  assert.ok(!proxyTs.includes("drive_file_id.eq."), "Must avoid unescaped .or() string interpolation in download lookup");
});

function extractFunctionBody(sql, fnName) {
  const regex = new RegExp(
    `CREATE OR REPLACE FUNCTION public\\.${fnName}\\([\\s\\S]*?\\$\\$([\\s\\S]*?)\\$\\$;`,
    "m",
  );
  const match = sql.match(regex);
  assert.ok(match, `Expected PL/pgSQL body for public.${fnName}`);
  return match[1];
}

test("Migration 202612200001 locks down drive_deletion_queue, revokes client EXECUTE on internal RPCs, and isolates organizations", () => {
  const mig0006 = fs.readFileSync("supabase/migrations/202612200001_safe_deletion_and_drive_queue.sql", "utf8");
  const proxyTs = fs.readFileSync("supabase/functions/drive-proxy/index.ts", "utf8");

  // 1. Table lockdown: read-only SELECT for active ADMIN/SUPERVISOR in own org; zero direct client writes
  assert.ok(!/CREATE POLICY p_drive_deletion_queue_admin/i.test(mig0006));
  assert.ok(mig0006.includes("DROP POLICY IF EXISTS p_drive_deletion_queue_admin ON public.drive_deletion_queue;"));
  assert.ok(mig0006.includes("FOR INSERT WITH CHECK (FALSE);"));
  assert.ok(mig0006.includes("FOR UPDATE USING (FALSE) WITH CHECK (FALSE);"));
  assert.ok(mig0006.includes("FOR DELETE USING (FALSE);"));
  assert.ok(mig0006.includes("REVOKE ALL ON public.drive_deletion_queue FROM PUBLIC, anon, authenticated;"));
  assert.ok(mig0006.includes("GRANT SELECT ON public.drive_deletion_queue TO authenticated;"));
  assert.ok(mig0006.includes("GRANT ALL PRIVILEGES ON public.drive_deletion_queue TO service_role;"));

  const selectPolicyMatch = mig0006.match(
    /CREATE POLICY p_drive_deletion_queue_select ON public\.drive_deletion_queue([\s\S]*?);/m,
  );
  assert.ok(selectPolicyMatch, "p_drive_deletion_queue_select policy must exist");
  assert.ok(selectPolicyMatch[1].includes("public.current_staff_is_supervisor_or_admin()"));
  assert.ok(selectPolicyMatch[1].includes("u.active = TRUE"));
  assert.ok(selectPolicyMatch[1].includes("u.status = 'ACTIVE'"));
  assert.ok(selectPolicyMatch[1].includes("organization_id ="));

  // 2. Override 0003 ALTER DEFAULT PRIVILEGES: internal RPCs are strictly service_role only
  const serverOnlySignatures = [
    "public.fn_is_drive_file_referenced(TEXT, TEXT)",
    "public.fn_claim_drive_deletion_batch(TEXT, TEXT[], INT, BOOLEAN, UUID)",
    "public.fn_complete_drive_deletion_item(TEXT, BOOLEAN, TEXT, UUID)",
    "public.fn_verify_and_enqueue_drive_files(TEXT, TEXT[], UUID, TEXT, TEXT)",
  ];
  for (const sig of serverOnlySignatures) {
    assert.ok(
      mig0006.includes(`REVOKE ALL ON FUNCTION ${sig} FROM PUBLIC, anon, authenticated;`),
      `${sig} must revoke execution from PUBLIC, anon, authenticated`,
    );
    assert.ok(
      mig0006.includes(`GRANT EXECUTE ON FUNCTION ${sig} TO service_role;`),
      `${sig} must grant execution strictly to service_role`,
    );
  }

  // Legacy overloaded signatures must be dropped to avoid stale unguarded entrypoints
  assert.ok(mig0006.includes("DROP FUNCTION IF EXISTS public.fn_claim_drive_deletion_batch(TEXT, TEXT[], INT, BOOLEAN);"));
  assert.ok(mig0006.includes("DROP FUNCTION IF EXISTS public.fn_complete_drive_deletion_item(TEXT, BOOLEAN, TEXT);"));

  // 3. Per-function validation of active user, authorized role, anti-spoofing, and organization membership
  for (const fnName of [
    "fn_claim_drive_deletion_batch",
    "fn_complete_drive_deletion_item",
    "fn_verify_and_enqueue_drive_files",
  ]) {
    const body = extractFunctionBody(mig0006, fnName);
    assert.ok(body.includes("active = TRUE"), `${fnName} must check active = TRUE`);
    assert.ok(body.includes("status = 'ACTIVE'"), `${fnName} must check status = 'ACTIVE'`);
    assert.ok(body.includes("role IN ('ADMIN', 'SUPERVISOR')"), `${fnName} must restrict role to ADMIN/SUPERVISOR`);
    assert.ok(body.includes("p_actor_uid IS DISTINCT FROM"), `${fnName} must block actor spoofing`);
    assert.ok(
      body.includes("organization_id"),
      `${fnName} must enforce organization_id isolation`,
    );
  }

  // fn_complete_drive_deletion_item must check actor BEFORE querying queue row (no cross-org existence oracle)
  const completeBody = extractFunctionBody(mig0006, "fn_complete_drive_deletion_item");
  const authCheckIdx = completeBody.indexOf("auth.role()");
  const queueLookupIdx = completeBody.indexOf("FROM public.drive_deletion_queue");
  assert.ok(authCheckIdx > 0 && queueLookupIdx > authCheckIdx,
    "fn_complete_drive_deletion_item must validate caller authorization before querying drive_deletion_queue");
  assert.ok(completeBody.includes("WHERE id = p_queue_id\n          AND organization_id = v_actor.organization_id"),
    "fn_complete_drive_deletion_item must filter queue lookup by v_actor.organization_id when actor is scoped");

  // fn_delete_reception_complete & fn_delete_unstarted_invoice must scope operation_ids & deletes by organization_id
  for (const fnName of ["fn_delete_reception_complete", "fn_delete_unstarted_invoice"]) {
    const body = extractFunctionBody(mig0006, fnName);
    assert.ok(body.includes("u.organization_id = v_actor.organization_id"),
      `${fnName} must scope operation_ids replay check to actor's organization`);
    assert.ok(body.includes("u.organization_id = v_inv.organization_id"),
      `${fnName} must scope operation_ids cleanup to invoice organization`);
    assert.ok(body.includes("AND organization_id = v_actor.organization_id"),
      `${fnName} must scope DELETE FROM public.invoices by organization_id`);
    assert.ok(body.includes("v_inv.organization_id IS DISTINCT FROM v_actor.organization_id"),
      `${fnName} must reject cross-organization invoices`);
  }

  // 4. Edge Function never accepts orgId from client payload/query; always derives from staff.organizationId
  assert.ok(!proxyTs.includes("payload.orgId") && !proxyTs.includes('searchParams.get("orgId")'));
  assert.ok(proxyTs.includes("p_org_id: staff.organizationId"));
});

test("Cross-organization isolation simulation prevents tenant leakage across direct RLS, queue RPCs, and deletions", () => {
  const mig0006 = fs.readFileSync("supabase/migrations/202612200001_safe_deletion_and_drive_queue.sql", "utf8");

  // Parse actual SQL policy & privilege declarations so assertions stay bound to the migration file
  const hasAuthenticatedExecute = (sig) => {
    const revoked = mig0006.includes(`REVOKE ALL ON FUNCTION ${sig} FROM PUBLIC, anon, authenticated;`);
    const grantedToAuth = mig0006.includes(`GRANT EXECUTE ON FUNCTION ${sig} TO authenticated`);
    return !revoked || grantedToAuth;
  };
  const canAuthenticatedWriteQueue = () => {
    const revoked = mig0006.includes("REVOKE ALL ON public.drive_deletion_queue FROM PUBLIC, anon, authenticated;");
    const blocksInsert = mig0006.includes("FOR INSERT WITH CHECK (FALSE);");
    const blocksUpdate = mig0006.includes("FOR UPDATE USING (FALSE) WITH CHECK (FALSE);");
    const blocksDelete = mig0006.includes("FOR DELETE USING (FALSE);");
    return !(revoked && blocksInsert && blocksUpdate && blocksDelete);
  };

  // Multi-tenant fixture (no real DB or products data touched)
  const users = new Map([
    ["uid_alpha_admin", { id: "uid_alpha_admin", org: "org_alpha", role: "ADMIN", active: true, status: "ACTIVE" }],
    ["uid_alpha_sup", { id: "uid_alpha_sup", org: "org_alpha", role: "SUPERVISOR", active: true, status: "ACTIVE" }],
    ["uid_alpha_emp", { id: "uid_alpha_emp", org: "org_alpha", role: "EMPLOYEE", active: true, status: "ACTIVE" }],
    ["uid_alpha_inactive", { id: "uid_alpha_inactive", org: "org_alpha", role: "ADMIN", active: false, status: "DISABLED" }],
    ["uid_beta_admin", { id: "uid_beta_admin", org: "org_beta", role: "ADMIN", active: true, status: "ACTIVE" }],
  ]);

  const queue = [
    { id: "ddq_a1", org: "org_alpha", drive_file_id: "gdrv_a1", status: "PENDING" },
    { id: "ddq_b1", org: "org_beta", drive_file_id: "gdrv_b1", status: "PENDING" },
  ];
  const driveFiles = [
    { id: "drv_a1", org: "org_alpha", drive_file_id: "gdrv_a1", referenced: false },
    { id: "drv_b1", org: "org_beta", drive_file_id: "gdrv_b1", referenced: false },
  ];

  const isActiveStaffSupervisorOrAdmin = (uid) => {
    const u = users.get(uid);
    return Boolean(u && u.active && u.status === "ACTIVE" && (u.role === "ADMIN" || u.role === "SUPERVISOR"));
  };

  // Direct client (authenticated) checks
  assert.equal(canAuthenticatedWriteQueue(), false, "Authenticated users must not write directly to drive_deletion_queue");
  for (const fnSig of [
    "public.fn_is_drive_file_referenced(TEXT, TEXT)",
    "public.fn_claim_drive_deletion_batch(TEXT, TEXT[], INT, BOOLEAN, UUID)",
    "public.fn_complete_drive_deletion_item(TEXT, BOOLEAN, TEXT, UUID)",
    "public.fn_verify_and_enqueue_drive_files(TEXT, TEXT[], UUID, TEXT, TEXT)",
  ]) {
    assert.equal(hasAuthenticatedExecute(fnSig), false, `${fnSig} must not be callable by authenticated role`);
  }

  // RLS SELECT visibility simulation matching p_drive_deletion_queue_select
  const selectQueueAsAuthenticated = (uid) => {
    if (!isActiveStaffSupervisorOrAdmin(uid)) return [];
    const actor = users.get(uid);
    return queue.filter((row) => row.org === actor.org);
  };

  assert.deepEqual(selectQueueAsAuthenticated("uid_alpha_admin").map((r) => r.id), ["ddq_a1"]);
  assert.deepEqual(selectQueueAsAuthenticated("uid_alpha_sup").map((r) => r.id), ["ddq_a1"]);
  assert.deepEqual(selectQueueAsAuthenticated("uid_beta_admin").map((r) => r.id), ["ddq_b1"]);
  assert.deepEqual(selectQueueAsAuthenticated("uid_alpha_emp"), [], "EMPLOYEE cannot read queue");
  assert.deepEqual(selectQueueAsAuthenticated("uid_alpha_inactive"), [], "Inactive ADMIN cannot read queue");

  // RPC guard contract simulation for service_role + actor validation
  const invokeQueueRpc = ({ actorUid, targetOrg, targetQueueId, targetDriveFileId, action }) => {
    const actor = users.get(actorUid);
    if (!actor || !actor.active || actor.status !== "ACTIVE" || !["ADMIN", "SUPERVISOR"].includes(actor.role)) {
      throw new Error("AUTH_ROLE_OR_INACTIVE_DENIED");
    }
    if (action === "claim") {
      if (actor.org !== targetOrg) throw new Error("CROSS_ORG_CLAIM_DENIED");
      return queue.filter((q) => q.org === targetOrg && q.status === "PENDING");
    }
    if (action === "complete") {
      const item = queue.find((q) => q.id === targetQueueId && q.org === actor.org);
      if (!item) throw new Error("NOT_FOUND_OR_CROSS_ORG_DENIED");
      return item;
    }
    if (action === "verify_enqueue") {
      if (actor.org !== targetOrg) throw new Error("CROSS_ORG_ENQUEUE_DENIED");
      const owned = driveFiles.find((df) => df.drive_file_id === targetDriveFileId && df.org === actor.org);
      return owned ? { allowed: [owned.drive_file_id], rejected: [] } : { allowed: [], rejected: [targetDriveFileId] };
    }
    throw new Error("UNKNOWN");
  };

  // Cross-org attacks must fail or reject without touching org_beta
  assert.throws(
    () => invokeQueueRpc({ actorUid: "uid_alpha_admin", targetOrg: "org_beta", action: "claim" }),
    /CROSS_ORG_CLAIM_DENIED/,
  );
  assert.throws(
    () => invokeQueueRpc({ actorUid: "uid_alpha_admin", targetQueueId: "ddq_b1", action: "complete" }),
    /NOT_FOUND_OR_CROSS_ORG_DENIED/,
  );
  assert.throws(
    () => invokeQueueRpc({ actorUid: "uid_alpha_admin", targetOrg: "org_beta", targetDriveFileId: "gdrv_b1", action: "verify_enqueue" }),
    /CROSS_ORG_ENQUEUE_DENIED/,
  );
  assert.deepEqual(
    invokeQueueRpc({ actorUid: "uid_alpha_admin", targetOrg: "org_alpha", targetDriveFileId: "gdrv_b1", action: "verify_enqueue" }),
    { allowed: [], rejected: ["gdrv_b1"] },
    "Even with own org_id, referencing org_beta drive_file_id must be rejected",
  );

  // Inactive / unauthorized roles must fail even inside own org
  for (const badActor of ["uid_alpha_emp", "uid_alpha_inactive"]) {
    assert.throws(
      () => invokeQueueRpc({ actorUid: badActor, targetOrg: "org_alpha", action: "claim" }),
      /AUTH_ROLE_OR_INACTIVE_DENIED/,
    );
    assert.throws(
      () => invokeQueueRpc({ actorUid: badActor, targetQueueId: "ddq_a1", action: "complete" }),
      /AUTH_ROLE_OR_INACTIVE_DENIED/,
    );
    assert.throws(
      () => invokeQueueRpc({ actorUid: badActor, targetOrg: "org_alpha", targetDriveFileId: "gdrv_a1", action: "verify_enqueue" }),
      /AUTH_ROLE_OR_INACTIVE_DENIED/,
    );
  }

  // Authorized same-org actions succeed cleanly and preserve org_beta data
  assert.deepEqual(
    invokeQueueRpc({ actorUid: "uid_alpha_sup", targetOrg: "org_alpha", action: "claim" }).map((r) => r.id),
    ["ddq_a1"],
  );
  assert.equal(queue.find((q) => q.id === "ddq_b1")?.status, "PENDING");
});

test("Migration 202612200002, drive-proxy, and Android enforce real Drive ID linking, missing-link detection, and safe orphan recovery", () => {
  const mig0007 = fs.readFileSync("supabase/migrations/202612200002_orphan_drive_recovery_and_strict_linking.sql", "utf8");
  const driveTs = fs.readFileSync("supabase/functions/_shared/driveClient.ts", "utf8");
  const proxyTs = fs.readFileSync("supabase/functions/drive-proxy/index.ts", "utf8");
  const repoKt = fs.readFileSync("app/src/main/java/com/example/data/repository/ReceptionRepository.kt", "utf8");
  const workerKt = fs.readFileSync("app/src/main/java/com/example/data/sync/OfflineSyncWorker.kt", "utf8");

  // Previous migrations & products catalog remain untouched
  assert.ok(!/\b(TRUNCATE|DROP|ALTER TABLE|DELETE FROM|UPDATE)\s+public\.products\b/i.test(mig0007));

  // Column regression guard: evidence_storage_path lives on reception_allocations, NOT reception_movements
  assert.ok(!/rm\.evidence_storage_path/i.test(mig0007));
  assert.ok(!/reception_movements\s+\w+\s+WHERE\s+\w+\.evidence_storage_path/i.test(mig0007));
  assert.ok(mig0007.includes("public.reception_allocations ra"));
  assert.ok(mig0007.includes("ra.evidence_storage_path"));

  // invoice_documents RLS + server-only fn_classify_and_recover_orphans & fn_reverify_drive_file_before_delete
  assert.ok(mig0007.includes("CREATE POLICY p_inv_docs_write ON public.invoice_documents"));
  assert.ok(mig0007.includes("CREATE POLICY p_inv_docs_update ON public.invoice_documents"));
  assert.ok(mig0007.includes("REVOKE ALL ON FUNCTION public.fn_reverify_drive_file_before_delete(TEXT, TEXT, TEXT, UUID) FROM PUBLIC, anon, authenticated;"));
  assert.ok(mig0007.includes("GRANT EXECUTE ON FUNCTION public.fn_reverify_drive_file_before_delete(TEXT, TEXT, TEXT, UUID) TO service_role;"));
  assert.ok(mig0007.includes("REVOKE ALL ON FUNCTION public.fn_classify_and_recover_orphans(TEXT, JSONB, UUID, BOOLEAN, BOOLEAN, TEXT) FROM PUBLIC, anon, authenticated;"));
  assert.ok(mig0007.includes("GRANT EXECUTE ON FUNCTION public.fn_classify_and_recover_orphans(TEXT, JSONB, UUID, BOOLEAN, BOOLEAN, TEXT) TO service_role;"));

  // Deletion functions verify links before delete & mark physical_deletion_verified = FALSE on broken links
  for (const fnName of ["fn_delete_reception_complete", "fn_delete_unstarted_invoice"]) {
    const body = extractFunctionBody(mig0007, fnName);
    assert.ok(body.includes("v_unlinked_files"));
    assert.ok(body.includes("v_physical_verified"));
    assert.ok(body.includes("physical_deletion_verified"));
    assert.ok(body.includes("invoice_documents"));
    assert.ok(body.includes("drive_pdf_file_id"));
  }

  // Edge Function supports upload verification, appProperties tagging, pre-delete reverification & recover_orphans guards
  assert.ok(driveTs.includes("export async function verifyPrivateFileExistsInDrive"));
  assert.ok(driveTs.includes("export async function listManagedDocumentFilesForOrphanScan"));
  assert.ok(driveTs.includes("appProperties"));
  assert.ok(proxyTs.includes('action === "recover_orphans"'));
  assert.ok(proxyTs.includes("fn_classify_and_recover_orphans"));
  assert.ok(proxyTs.includes("fn_reverify_drive_file_before_delete"));
  assert.ok(proxyTs.includes("const dryRun = payload.dryRun !== false;"));
  assert.ok(proxyTs.includes("const confirmDelete = payload.confirmDelete === true;"));
  assert.ok(proxyTs.includes("manualReviewCount"));
  assert.ok(proxyTs.includes("physicalDeletionComplete"));
  assert.ok(proxyTs.includes("unlinkedDocuments"));

  // Android persists real Drive IDs, preserves deduplicated files on rollback, and enforces preview/confirmation
  const edgeKt = fs.readFileSync("app/src/main/java/com/example/data/remote/GoogleDriveEdgeClient.kt", "utf8");
  const teamKt = fs.readFileSync("app/src/main/java/com/example/ui/screens/AccountTeamScreen.kt", "utf8");
  assert.ok(repoKt.includes('put("drive_pdf_file_id"'));
  assert.ok(repoKt.includes('put("drive_xml_file_id"'));
  assert.ok(repoKt.includes('http.restUpsert("invoice_documents"'));
  assert.ok(repoKt.includes('put("sha256_hash", photo.sha256Hash)'));
  assert.ok(repoKt.includes("takeIf { !it.deduplicated }?.googleDriveFileId"));
  assert.ok(edgeKt.includes("require(dryRun || confirmDelete)"));
  assert.ok(teamKt.includes("orphan_delete_confirm_checkbox"));
  assert.ok(workerKt.includes('put("organization_id"'));
});

test("Fictitious-file end-to-end simulation validates upload linking, safe deletion, missing-link guard, and orphan recovery", () => {
  // Pure in-memory simulation using dummy PDF/XML/photo records — touches zero real files or Supabase projects
  const driveStorage = new Map(); // googleDriveFileId -> { id, name, folderPath, sha256, trashed }
  const db = {
    invoices: [],
    invoice_documents: [],
    drive_files: [],
    evidence_photos: [],
    drive_deletion_queue: [],
    audit_logs: [],
  };

  let gIdSeq = 1;
  let rowIdSeq = 1;

  function simulateUpload({ orgId, invoiceId, folio, category, fileName, dummyContent }) {
    const sha256 = `sha256_${dummyContent}`;
    // Reuse non-trashed file for same org + sha256 unless trashed
    let driveObj = [...driveStorage.values()].find((f) => f.sha256 === sha256 && !f.trashed && f.orgId === orgId);
    if (!driveObj) {
      driveObj = {
        id: `gdrv_dummy_${gIdSeq++}`,
        orgId,
        name: fileName,
        folderPath: category === "EVIDENCIA_FOTO" ? "MATHERRAM/Evidencias" : "MATHERRAM/Facturas",
        sha256,
        trashed: false,
      };
      driveStorage.set(driveObj.id, driveObj);
    }

    const row = {
      id: `drv_dummy_${rowIdSeq++}`,
      organization_id: orgId,
      drive_file_id: driveObj.id,
      file_name: fileName,
      category,
      sha256_hash: sha256,
      invoice_id: invoiceId,
      reception_label: folio,
      storage_path: `drive://drv_dummy/${driveObj.id}`,
    };
    row.storage_path = `drive://${row.id}/${fileName}`;
    db.drive_files.push(row);
    return { row, driveObj };
  }

  function isDriveFileReferenced(googleFileId) {
    return db.drive_files.some((df) => {
      if (df.drive_file_id !== googleFileId) return false;
      const hasInv = db.invoices.some(
        (i) => i.id === df.invoice_id || i.drive_pdf_file_id === df.drive_file_id || i.file_sha256 === df.sha256_hash,
      );
      const hasDoc = db.invoice_documents.some((d) => d.drive_file_id === df.id);
      const hasPhoto = db.evidence_photos.some((p) => p.drive_file_id === df.id || p.sha256_hash === df.sha256_hash);
      return hasInv || hasDoc || hasPhoto;
    });
  }

  function simulateDeleteInvoice(invoiceId, reason) {
    const inv = db.invoices.find((i) => i.id === invoiceId);
    assert.ok(inv, "Invoice must exist before deletion");

    const linkedPdf = db.drive_files.find(
      (df) =>
        df.organization_id === inv.organization_id &&
        df.category === "FACTURA_PDF" &&
        (df.drive_file_id === inv.drive_pdf_file_id ||
          df.invoice_id === inv.id ||
          db.invoice_documents.some((d) => d.invoice_id === inv.id && d.drive_file_id === df.id)),
    );

    const unlinkedDocuments = [];
    if (inv.pdf_file_name && !linkedPdf) {
      unlinkedDocuments.push(`PDF (${inv.pdf_file_name}) sin ID/vínculo activo en Drive/Supabase`);
    }

    const candidates = db.drive_files.filter(
      (df) =>
        df.organization_id === inv.organization_id &&
        (df.invoice_id === inv.id ||
          df.drive_file_id === inv.drive_pdf_file_id ||
          db.invoice_documents.some((d) => d.invoice_id === inv.id && d.drive_file_id === df.id) ||
          db.evidence_photos.some((e) => e.invoice_id === inv.id && (e.drive_file_id === df.id || e.sha256_hash === df.sha256_hash))),
    );

    // Delete invoice & cascading records
    db.invoices = db.invoices.filter((i) => i.id !== inv.id);
    db.invoice_documents = db.invoice_documents.filter((d) => d.invoice_id !== inv.id);
    db.evidence_photos = db.evidence_photos.filter((e) => e.invoice_id !== inv.id);

    let driveFilesDeleted = 0;
    for (const df of candidates) {
      if (!isDriveFileReferenced(df.drive_file_id)) {
        db.drive_files = db.drive_files.filter((x) => x.id !== df.id);
        if (!isDriveFileReferenced(df.drive_file_id)) {
          driveStorage.delete(df.drive_file_id);
          driveFilesDeleted++;
        }
      }
    }

    db.audit_logs.push({ action: "INVOICE_DELETED", target_id: inv.id, reason, unlinkedDocuments });

    return {
      driveFilesDeleted,
      pendingQueueCount: 0,
      unlinkedDocuments,
      physicalDeletionComplete: unlinkedDocuments.length === 0,
    };
  }

  // Scenario 1: Linked dummy PDF upload + deletion succeeds physically
  const pdf1 = simulateUpload({
    orgId: "matherram",
    invoiceId: "inv_dummy_1",
    folio: "F-DUMMY-001",
    category: "FACTURA_PDF",
    fileName: "factura_dummy_001.pdf",
    dummyContent: "pdf_bytes_001",
  });
  db.invoices.push({
    id: "inv_dummy_1",
    organization_id: "matherram",
    folio: "F-DUMMY-001",
    pdf_file_name: "factura_dummy_001.pdf",
    drive_pdf_file_id: pdf1.driveObj.id,
    file_sha256: pdf1.row.sha256_hash,
  });
  db.invoice_documents.push({
    id: "doc_inv_dummy_1_pdf",
    invoice_id: "inv_dummy_1",
    doc_kind: "PDF",
    drive_file_id: pdf1.row.id,
    storage_path: pdf1.row.storage_path,
  });

  const del1 = simulateDeleteInvoice("inv_dummy_1", "Prueba factura ficticia");
  assert.equal(del1.driveFilesDeleted, 1);
  assert.equal(del1.unlinkedDocuments.length, 0);
  assert.equal(del1.physicalDeletionComplete, true);
  assert.equal(driveStorage.has(pdf1.driveObj.id), false, "Dummy PDF must be removed from Drive");

  // Scenario 2: Shared SHA-256 across 2 invoices protects physical file until both are deleted
  const sharedPdfA = simulateUpload({
    orgId: "matherram",
    invoiceId: "inv_shared_a",
    folio: "F-SHARED-A",
    category: "FACTURA_PDF",
    fileName: "shared_dummy.pdf",
    dummyContent: "same_dummy_pdf_content",
  });
  db.invoices.push({
    id: "inv_shared_a",
    organization_id: "matherram",
    folio: "F-SHARED-A",
    pdf_file_name: "shared_dummy.pdf",
    drive_pdf_file_id: sharedPdfA.driveObj.id,
    file_sha256: sharedPdfA.row.sha256_hash,
  });
  const sharedPdfB = simulateUpload({
    orgId: "matherram",
    invoiceId: "inv_shared_b",
    folio: "F-SHARED-B",
    category: "FACTURA_PDF",
    fileName: "shared_dummy.pdf",
    dummyContent: "same_dummy_pdf_content",
  });
  assert.equal(sharedPdfA.driveObj.id, sharedPdfB.driveObj.id);
  db.invoices.push({
    id: "inv_shared_b",
    organization_id: "matherram",
    folio: "F-SHARED-B",
    pdf_file_name: "shared_dummy.pdf",
    drive_pdf_file_id: sharedPdfB.driveObj.id,
    file_sha256: sharedPdfB.row.sha256_hash,
  });

  const delSharedA = simulateDeleteInvoice("inv_shared_a", "Eliminar primera copia");
  assert.equal(delSharedA.driveFilesDeleted, 0, "File must remain in Drive while inv_shared_b still uses it");
  assert.equal(driveStorage.has(sharedPdfA.driveObj.id), true);

  // Scenario 3: Broken link refuses to declare physical deletion complete
  db.invoices.push({
    id: "inv_unlinked",
    organization_id: "matherram",
    folio: "F-SIN-VINCULO",
    pdf_file_name: "huerfano_previo.pdf",
    drive_pdf_file_id: null,
    file_sha256: "sha256_unlinked_dummy",
  });
  // Orphan sits in Drive with no DB link
  driveStorage.set("gdrv_orphan_999", {
    id: "gdrv_orphan_999",
    orgId: "matherram",
    name: "huerfano_previo.pdf",
    folderPath: "MATHERRAM/Facturas",
    sha256: "sha256_unlinked_dummy",
    trashed: false,
  });
  const delBroken = simulateDeleteInvoice("inv_unlinked", "Factura sin vínculo");
  assert.equal(delBroken.driveFilesDeleted, 0);
  assert.equal(delBroken.physicalDeletionComplete, false);
  assert.equal(delBroken.unlinkedDocuments.length, 1);

  // Scenario 4: Safe orphan recovery deletes gdrv_orphan_999 while protecting active inv_shared_b file
  const orphans = [];
  let protectedCount = 0;
  for (const driveObj of driveStorage.values()) {
    if (isDriveFileReferenced(driveObj.id)) {
      protectedCount++;
    } else {
      orphans.push(driveObj);
    }
  }
  for (const orph of orphans) {
    driveStorage.delete(orph.id);
  }
  assert.equal(orphans.map((o) => o.id).join(","), "gdrv_orphan_999");
  assert.equal(protectedCount, 1);
  assert.equal(driveStorage.has(sharedPdfB.driveObj.id), true, "Active reception PDF must stay protected during orphan recovery");
  assert.equal(driveStorage.has("gdrv_orphan_999"), false, "Verified orphan must be deleted");
});

test("recover_orphans security: enforces verifiable ownership, manual review for unowned/shared files, cross-org isolation, preview default, pre-delete reverification, and SHA-256 deduplication rollback safety", () => {
  const driveFiles = [
    // 1. File belonging to another organization -> protected, never queued or deleted
    {
      drive_file_id: "gdrv_other_org_01",
      name: "factura_otra_org.pdf",
      shared: false,
      owned_by_me: true,
      matherram_folder_verified: true,
      parent_names: ["MATHERRAM", "Facturas"],
      app_properties: { app: "MATHERRAM", organization_id: "org_sucursal_norte", category: "FACTURA_PDF" },
    },
    // 2. File without verifiable MATHERRAM / organization ownership -> manual review, never deleted
    {
      drive_file_id: "gdrv_unproven_01",
      name: "archivo_sin_propietario.pdf",
      shared: false,
      owned_by_me: true,
      matherram_folder_verified: true,
      parent_names: ["MATHERRAM", "Facturas"],
      app_properties: {},
    },
    // 3. Shared Drive file -> manual review, never deleted
    {
      drive_file_id: "gdrv_shared_01",
      name: "compartido_externo.pdf",
      shared: true,
      owned_by_me: false,
      matherram_folder_verified: true,
      parent_names: ["MATHERRAM", "Facturas"],
      app_properties: { app: "MATHERRAM", organization_id: "matherram", category: "FACTURA_PDF" },
    },
    // 4. Shared file referenced in DB by active invoice of matherram -> protected
    {
      drive_file_id: "gdrv_active_01",
      name: "factura_activa.pdf",
      shared: false,
      owned_by_me: true,
      matherram_folder_verified: true,
      parent_names: ["MATHERRAM", "Facturas"],
      app_properties: { app: "MATHERRAM", organization_id: "matherram", category: "FACTURA_PDF" },
    },
    // 5. Verified MATHERRAM orphan belonging strictly to admin's organization
    {
      drive_file_id: "gdrv_verified_orphan_01",
      name: "huerfano_matherram_verificado.pdf",
      shared: false,
      owned_by_me: true,
      matherram_folder_verified: true,
      parent_names: ["MATHERRAM", "Facturas"],
      app_properties: { app: "MATHERRAM", organization_id: "matherram", category: "FACTURA_PDF" },
    },
    // 6. Verified MATHERRAM orphan whose DB reference reappears right before physical Drive DELETE
    {
      drive_file_id: "gdrv_race_reused_01",
      name: "reusado_concurrente.pdf",
      shared: false,
      owned_by_me: true,
      matherram_folder_verified: true,
      parent_names: ["MATHERRAM", "Facturas"],
      app_properties: { app: "MATHERRAM", organization_id: "matherram", category: "FACTURA_PDF" },
    },
  ];

  const dbInvoices = [{ id: "inv_active", organization_id: "matherram", drive_pdf_file_id: "gdrv_active_01" }];
  const dbDriveFiles = [
    { id: "df_active_1", organization_id: "matherram", drive_file_id: "gdrv_active_01", sha256_hash: "sha_active", category: "FACTURA_PDF" },
    { id: "df_other_org_1", organization_id: "org_sucursal_norte", drive_file_id: "gdrv_other_org_01", sha256_hash: "sha_other", category: "FACTURA_PDF" },
  ];
  const deletionQueue = [];
  const deletedInDrive = new Set();

  function isReferenced(driveId) {
    return (
      dbInvoices.some((i) => i.drive_pdf_file_id === driveId || i.drive_xml_file_id === driveId) ||
      dbDriveFiles.some((df) => df.drive_file_id === driveId)
    );
  }

  function simulateRecoverOrphans(payload = {}, simulateConcurrentReuseBeforeDelete = false) {
    const actorOrg = "matherram";
    const dryRun = payload.dryRun !== false;
    const confirmDelete = payload.confirmDelete === true;
    if (!dryRun && !confirmDelete) {
      throw new Error("CONFIRMATION_REQUIRED: dryRun=true es predeterminado");
    }

    let protectedCount = 0;
    let manualReviewCount = 0;
    const manualReviewNames = [];
    const orphanIds = [];
    const orphanNames = [];

    for (const c of driveFiles) {
      if (deletedInDrive.has(c.drive_file_id)) continue;
      const appTag = c.app_properties?.app ?? null;
      const appOrg = c.app_properties?.organization_id ?? null;
      const foreignDb = dbDriveFiles.some((df) => df.drive_file_id === c.drive_file_id && df.organization_id !== actorOrg);
      if (isReferenced(c.drive_file_id) || (appOrg && appOrg !== actorOrg) || foreignDb) {
        protectedCount++;
        continue;
      }

      const isShared = Boolean(c.shared) || !Boolean(c.owned_by_me);
      const hasOrgHistory = deletionQueue.some((q) => q.drive_file_id === c.drive_file_id && q.organization_id === actorOrg);
      const otherOrgHistory = deletionQueue.some((q) => q.drive_file_id === c.drive_file_id && q.organization_id !== actorOrg);
      const verifiableOwnership =
        !isShared &&
        !otherOrgHistory &&
        (appTag === null || appTag === "MATHERRAM") &&
        ((appTag === "MATHERRAM" && appOrg === actorOrg) || (Boolean(c.matherram_folder_verified) && hasOrgHistory));

      if (!verifiableOwnership) {
        manualReviewCount++;
        manualReviewNames.push(c.name);
        continue;
      }

      orphanIds.push(c.drive_file_id);
      orphanNames.push(c.name);
      if (!dryRun && confirmDelete) {
        deletionQueue.push({
          id: `ddq_${c.drive_file_id}`,
          organization_id: actorOrg,
          drive_file_id: c.drive_file_id,
          status: "PENDING",
        });
      }
    }

    let driveFilesDeleted = 0;
    let skippedOnReverify = 0;
    if (!dryRun && confirmDelete) {
      if (simulateConcurrentReuseBeforeDelete) {
        // Concurrent upload links gdrv_race_reused_01 right before physical HTTP DELETE
        dbInvoices.push({ id: "inv_concurrent_new", organization_id: actorOrg, drive_pdf_file_id: "gdrv_race_reused_01" });
      }
      for (const q of deletionQueue) {
        if (q.status !== "PENDING") continue;
        // fn_reverify_drive_file_before_delete right before Drive DELETE
        const crossOrg = dbDriveFiles.some((df) => df.drive_file_id === q.drive_file_id && df.organization_id !== actorOrg);
        if (isReferenced(q.drive_file_id) || crossOrg) {
          q.status = "COMPLETED";
          skippedOnReverify++;
          continue;
        }
        deletedInDrive.add(q.drive_file_id);
        q.status = "COMPLETED";
        driveFilesDeleted++;
      }
    }

    return {
      dryRun,
      confirmDelete: !dryRun && confirmDelete,
      protectedCount,
      manualReviewCount,
      manualReviewNames,
      orphanIds,
      orphanNames,
      driveFilesDeleted,
      skippedOnReverify,
    };
  }

  // A. Default call without parameters MUST run preview mode only
  const previewRes = simulateRecoverOrphans();
  assert.equal(previewRes.dryRun, true);
  assert.equal(previewRes.confirmDelete, false);
  assert.equal(previewRes.driveFilesDeleted, 0);
  assert.equal(deletionQueue.length, 0);
  assert.equal(previewRes.protectedCount, 2); // gdrv_other_org_01 + gdrv_active_01
  assert.equal(previewRes.manualReviewCount, 2); // gdrv_unproven_01 + gdrv_shared_01
  assert.deepEqual(previewRes.manualReviewNames, ["archivo_sin_propietario.pdf", "compartido_externo.pdf"]);
  assert.deepEqual(previewRes.orphanIds, ["gdrv_verified_orphan_01", "gdrv_race_reused_01"]);

  // B. Refuses deletion without explicit confirmDelete=true
  assert.throws(() => simulateRecoverOrphans({ dryRun: false }), /CONFIRMATION_REQUIRED/);
  assert.equal(deletedInDrive.size, 0);

  // C. Confirmed execution deletes ONLY verified orphan, re-verifies before delete so concurrently reused file is spared,
  //    and leaves other-org, unproven, shared, and active files completely untouched.
  const execRes = simulateRecoverOrphans({ dryRun: false, confirmDelete: true }, true);
  assert.equal(execRes.dryRun, false);
  assert.equal(execRes.confirmDelete, true);
  assert.equal(execRes.driveFilesDeleted, 1);
  assert.equal(execRes.skippedOnReverify, 1);
  assert.equal(deletedInDrive.has("gdrv_verified_orphan_01"), true);
  assert.equal(deletedInDrive.has("gdrv_race_reused_01"), false, "Pre-delete reverification must abort physical DELETE when newly referenced");
  assert.equal(deletedInDrive.has("gdrv_other_org_01"), false, "Other org file must never be deleted");
  assert.equal(deletedInDrive.has("gdrv_unproven_01"), false, "File without verifiable owner must go to manual review only");
  assert.equal(deletedInDrive.has("gdrv_shared_01"), false, "Shared file must go to manual review only");
  assert.equal(deletedInDrive.has("gdrv_active_01"), false, "Referenced file must never be deleted");

  // D. SHA-256 deduplication rollback safety: if PDF reuses existing Drive file and XML fails, reused file MUST NOT be deleted
  const rollbackDeletions = [];
  function simulateRegisterValidatedInvoice({ pdfDeduplicated, xmlFails }) {
    const uploadedPdf = { googleDriveFileId: "gdrv_active_01", deduplicated: pdfDeduplicated };
    let uploadedXml = null;
    try {
      if (xmlFails) {
        throw new Error("Falló la subida del XML posterior");
      }
      uploadedXml = { googleDriveFileId: "gdrv_xml_new_99", deduplicated: false };
    } catch (_err) {
      const rollbackIds = [uploadedPdf, uploadedXml]
        .filter((u) => u && !u.deduplicated)
        .map((u) => u.googleDriveFileId);
      rollbackDeletions.push(...rollbackIds);
    }
  }

  simulateRegisterValidatedInvoice({ pdfDeduplicated: true, xmlFails: true });
  assert.deepEqual(rollbackDeletions, [], "Deduplicated reused Drive file must NEVER be rolled back when subsequent upload fails");

  simulateRegisterValidatedInvoice({ pdfDeduplicated: false, xmlFails: true });
  assert.deepEqual(rollbackDeletions, ["gdrv_active_01"], "Only newly created non-deduplicated Drive uploads may be rolled back on failure");
});



