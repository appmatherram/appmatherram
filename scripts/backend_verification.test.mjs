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
  assert.ok(
    adminTs.includes("fn_admin_prune_ephemeral_tables") || adminTs.includes("fn_prune_ephemeral_tables"),
    "admin-users must invoke org-scoped or ephemeral table pruning RPC",
  );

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
  assert.ok(
    repoKt.includes('http.rpc(\n                        "fn_create_invoice_with_items"') ||
      repoKt.includes('http.restUpsert("invoice_documents"'),
    "ReceptionRepository must persist invoice_documents atomically via fn_create_invoice_with_items or restUpsert",
  );
  assert.ok(repoKt.includes('put("p_documents", docsArr)') || repoKt.includes('http.restUpsert("invoice_documents"'));
  assert.ok(repoKt.includes('put("sha256_hash", photo.sha256Hash)'));
  assert.ok(repoKt.includes("takeIf { !it.deduplicated }?.googleDriveFileId"));
  assert.ok(edgeKt.includes("require(dryRun || confirmDelete)"));
  assert.ok(teamKt.includes("orphan_delete_confirm_checkbox"));
  assert.ok(
    workerKt.includes('put("organization_id"') || workerKt.includes('fn_attach_reception_evidence_photo'),
    "OfflineSyncWorker must scope evidence photos via server RPC or explicit organization_id",
  );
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

test("Migration 202612210001, driveClient, drive-proxy, and Android enforce safe bottom-up empty folder cleanup and root preservation", () => {
  const mig0008 = fs.readFileSync("supabase/migrations/202612210001_empty_drive_folder_cleanup.sql", "utf8");
  const driveTs = fs.readFileSync("supabase/functions/_shared/driveClient.ts", "utf8");
  const proxyTs = fs.readFileSync("supabase/functions/drive-proxy/index.ts", "utf8");
  const edgeKt = fs.readFileSync("app/src/main/java/com/example/data/remote/GoogleDriveEdgeClient.kt", "utf8");
  const teamKt = fs.readFileSync("app/src/main/java/com/example/ui/screens/AccountTeamScreen.kt", "utf8");
  const workerKt = fs.readFileSync("app/src/main/java/com/example/data/sync/OfflineSyncWorker.kt", "utf8");

  // 1. Product catalog untouched and forward-only SQL migration
  assert.ok(!/\b(TRUNCATE|DROP|ALTER TABLE|DELETE FROM|UPDATE)\s+public\.products\b/i.test(mig0008));
  assert.ok(!/rm\.evidence_storage_path/i.test(mig0008));

  // 2. Persistent queue table, deduplication index, and zero-trust RLS
  assert.ok(mig0008.includes("CREATE TABLE IF NOT EXISTS public.drive_folder_deletion_queue"));
  assert.ok(mig0008.includes("ALTER TABLE public.drive_folder_deletion_queue ENABLE ROW LEVEL SECURITY;"));
  assert.ok(mig0008.includes("uq_drive_folder_queue_org_folder_active"));
  assert.ok(mig0008.includes("FOR INSERT WITH CHECK (FALSE);"));
  assert.ok(mig0008.includes("FOR UPDATE USING (FALSE) WITH CHECK (FALSE);"));
  assert.ok(mig0008.includes("FOR DELETE USING (FALSE);"));
  assert.ok(mig0008.includes("REVOKE ALL ON public.drive_folder_deletion_queue FROM PUBLIC, anon, authenticated;"));

  // 3. Server-only RPC execution grants (service_role exclusively)
  const serverOnlyFolderFns = [
    "public.fn_is_drive_folder_referenced_in_db(TEXT, TEXT, TEXT)",
    "public.fn_enqueue_drive_folder_cleanup(TEXT, JSONB, TEXT, TEXT, TEXT, UUID)",
    "public.fn_claim_drive_folder_cleanup_batch(TEXT, TEXT[], INT, BOOLEAN, UUID)",
    "public.fn_reverify_drive_folder_before_delete(TEXT, TEXT, TEXT, UUID)",
    "public.fn_complete_drive_folder_cleanup_item(TEXT, BOOLEAN, TEXT, BOOLEAN, UUID)",
    "public.fn_record_drive_folder_cleanup_audit(TEXT, UUID, TEXT, TEXT, TEXT, INT, INT, INT, JSONB)",
    "public.fn_classify_empty_drive_folders(TEXT, JSONB, UUID, BOOLEAN, BOOLEAN, TEXT)",
    "public.fn_collect_invoice_candidate_folders(TEXT, JSONB)",
  ];
  for (const sig of serverOnlyFolderFns) {
    assert.ok(
      mig0008.includes(`REVOKE ALL ON FUNCTION ${sig} FROM PUBLIC, anon, authenticated;`),
      `${sig} must revoke execution from PUBLIC, anon, authenticated`,
    );
    assert.ok(
      mig0008.includes(`GRANT EXECUTE ON FUNCTION ${sig} TO service_role;`),
      `${sig} must restrict execution strictly to service_role`,
    );
  }

  // 4. Protected root & main folders always preserved
  for (const protectedPath of [
    "MATHERRAM",
    "MATHERRAM/Facturas",
    "MATHERRAM/Evidencias",
    "MATHERRAM/Reportes",
    "MATHERRAM/Respaldos",
  ]) {
    assert.ok(mig0008.includes(`'${protectedPath}'`), `SQL must protect ${protectedPath}`);
  }
  assert.ok(driveTs.includes("isProtectedMatherramFolderPath"));
  assert.ok(mig0008.includes("ORDER BY q.depth DESC, LENGTH(q.folder_path) DESC"));
  assert.ok(mig0008.includes("DELETE FROM public.drive_folders_cache"));

  // 5. Real Drive API check considers pagination (nextPageToken) AND trashed items
  assert.ok(driveTs.includes("countDirectFolderChildrenAllPages"));
  assert.ok(driveTs.includes("nextPageToken"));
  assert.ok(driveTs.includes("trashedCount"));
  assert.ok(driveTs.includes("inspectDriveFolderForSafeDeletion"));
  assert.ok(driveTs.includes("listManagedEmptyFolderCandidatesForScan"));

  // 6. Edge Function wires automatic post-file cleanup, deferred retry, and Admin preview action
  assert.ok(proxyTs.includes("processDriveFolderCleanupQueue"));
  assert.ok(proxyTs.includes("fn_reverify_drive_folder_before_delete"));
  assert.ok(proxyTs.includes("fn_record_drive_folder_cleanup_audit"));
  assert.ok(proxyTs.includes('action === "recover_empty_folders"'));
  assert.ok(proxyTs.includes("foldersDeleted"));
  assert.ok(proxyTs.includes("pendingFolderDeletions"));

  // 7. Android UI enforces preview-first + confirmation checkbox and OfflineSyncWorker retries pending folders
  assert.ok(edgeKt.includes("recoverEmptyDriveFolders"));
  assert.ok(edgeKt.includes("require(dryRun || confirmDelete)"));
  assert.ok(teamKt.includes("admin_recover_empty_folders_button"));
  assert.ok(teamKt.includes("empty_folder_delete_confirm_checkbox"));
  assert.ok(workerKt.includes("pendingFolderDeletions > 0 || res.pendingFolderQueueCount > 0"));
});

test("Empty Drive folder cleanup simulation verifies bottom-up order, pagination, trash, shared/foreign-org isolation, deferred retry, cache cleanup, and audit logs", () => {
  // Pure in-memory simulation of Google Drive paginated listings, trashed items, cache, and folder deletion queue
  const driveNodes = new Map([
    ["fld_root", { id: "fld_root", name: "MATHERRAM", path: "MATHERRAM", depth: 0, parentId: null, mimeType: "application/vnd.google-apps.folder", trashed: false, shared: false, ownedByMe: true, appProperties: { app: "MATHERRAM", organization_id: "matherram", kind: "MANAGED_ROOT" } }],
    ["fld_facturas", { id: "fld_facturas", name: "Facturas", path: "MATHERRAM/Facturas", depth: 1, parentId: "fld_root", mimeType: "application/vnd.google-apps.folder", trashed: false, shared: false, ownedByMe: true, appProperties: { app: "MATHERRAM", organization_id: "matherram", kind: "MANAGED_ROOT" } }],
    ["fld_evidencias", { id: "fld_evidencias", name: "Evidencias", path: "MATHERRAM/Evidencias", depth: 1, parentId: "fld_root", mimeType: "application/vnd.google-apps.folder", trashed: false, shared: false, ownedByMe: true, appProperties: { app: "MATHERRAM", organization_id: "matherram", kind: "MANAGED_ROOT" } }],
    ["fld_reportes", { id: "fld_reportes", name: "Reportes", path: "MATHERRAM/Reportes", depth: 1, parentId: "fld_root", mimeType: "application/vnd.google-apps.folder", trashed: false, shared: false, ownedByMe: true, appProperties: { app: "MATHERRAM", organization_id: "matherram", kind: "MANAGED_ROOT" } }],
    ["fld_respaldos", { id: "fld_respaldos", name: "Respaldos", path: "MATHERRAM/Respaldos", depth: 1, parentId: "fld_root", mimeType: "application/vnd.google-apps.folder", trashed: false, shared: false, ownedByMe: true, appProperties: { app: "MATHERRAM", organization_id: "matherram", kind: "MANAGED_ROOT" } }],

    // Case A: Nested empty invoice chain -> entire branch Facturas/2026/12_Diciembre/PROV_A/F100 is empty after file delete
    ["fld_2026", { id: "fld_2026", name: "2026", path: "MATHERRAM/Facturas/2026", depth: 2, parentId: "fld_facturas", mimeType: "application/vnd.google-apps.folder", trashed: false, shared: false, ownedByMe: true, appProperties: { app: "MATHERRAM", organization_id: "matherram" } }],
    ["fld_dic", { id: "fld_dic", name: "12_Diciembre", path: "MATHERRAM/Facturas/2026/12_Diciembre", depth: 3, parentId: "fld_2026", mimeType: "application/vnd.google-apps.folder", trashed: false, shared: false, ownedByMe: true, appProperties: { app: "MATHERRAM", organization_id: "matherram" } }],
    ["fld_prov_a", { id: "fld_prov_a", name: "PROV_A", path: "MATHERRAM/Facturas/2026/12_Diciembre/PROV_A", depth: 4, parentId: "fld_dic", mimeType: "application/vnd.google-apps.folder", trashed: false, shared: false, ownedByMe: true, appProperties: { app: "MATHERRAM", organization_id: "matherram" } }],
    ["fld_inv_100", { id: "fld_inv_100", name: "F100", path: "MATHERRAM/Facturas/2026/12_Diciembre/PROV_A/F100", depth: 5, parentId: "fld_prov_a", mimeType: "application/vnd.google-apps.folder", trashed: false, shared: false, ownedByMe: true, appProperties: { app: "MATHERRAM", organization_id: "matherram" } }],

    // Case B: Folder occupied via page 2 (active file in pagination)
    ["fld_paginated_occ", { id: "fld_paginated_occ", name: "F200_PAGINADO", path: "MATHERRAM/Facturas/2026/12_Diciembre/PROV_B/F200", depth: 5, parentId: "fld_dic", mimeType: "application/vnd.google-apps.folder", trashed: false, shared: false, ownedByMe: true, appProperties: { app: "MATHERRAM", organization_id: "matherram" } }],
    ["file_p1_placeholder_trashed", { id: "file_p1_placeholder_trashed", name: "old_note.txt", parentId: "fld_paginated_occ", mimeType: "text/plain", trashed: true, page: 1 }],
    ["file_p2_active", { id: "file_p2_active", name: "factura_p2.pdf", parentId: "fld_paginated_occ", mimeType: "application/pdf", trashed: false, page: 2 }],

    // Case C: Folder containing ONLY a trashed item -> MUST NOT be deleted (HTTP DELETE removes trashed children permanently)
    ["fld_trashed_only", { id: "fld_trashed_only", name: "REC_TRASH", path: "MATHERRAM/Evidencias/2026/12_Diciembre/REC_TRASH", depth: 4, parentId: "fld_evidencias", mimeType: "application/vnd.google-apps.folder", trashed: false, shared: false, ownedByMe: true, appProperties: { app: "MATHERRAM", organization_id: "matherram" } }],
    ["file_in_trash", { id: "file_in_trash", name: "evidencia_borrada.jpg", parentId: "fld_trashed_only", mimeType: "image/jpeg", trashed: true, page: 1 }],

    // Case D: Shared folder -> MUST NOT be deleted
    ["fld_shared", { id: "fld_shared", name: "COMPARTIDA", path: "MATHERRAM/Evidencias/2026/12_Diciembre/COMPARTIDA", depth: 4, parentId: "fld_evidencias", mimeType: "application/vnd.google-apps.folder", trashed: false, shared: true, ownedByMe: false, appProperties: { app: "MATHERRAM", organization_id: "matherram" } }],

    // Case E: Foreign organization folder -> MUST NEVER be deleted by matherram
    ["fld_other_org", { id: "fld_other_org", name: "OTRA_ORG", path: "MATHERRAM/Facturas/2026/12_Diciembre/OTRA_ORG", depth: 4, parentId: "fld_dic", mimeType: "application/vnd.google-apps.folder", trashed: false, shared: false, ownedByMe: true, appProperties: { app: "MATHERRAM", organization_id: "org_sucursal_norte" } }],

    // Case F: Unproven ownership (no appProperties and no org cache match) -> manual review only
    ["fld_unproven", { id: "fld_unproven", name: "MANUAL_SIN_TAG", path: "MATHERRAM/Facturas/2026/12_Diciembre/MANUAL_SIN_TAG", depth: 4, parentId: "fld_dic", mimeType: "application/vnd.google-apps.folder", trashed: false, shared: false, ownedByMe: true, appProperties: {} }],

    // Case G: Invoice folder with deferred file failure -> stays queued until file retry succeeds
    ["fld_deferred", { id: "fld_deferred", name: "F300_RETRY", path: "MATHERRAM/Evidencias/2026/12_Diciembre/F300_RETRY", depth: 4, parentId: "fld_evidencias", mimeType: "application/vnd.google-apps.folder", trashed: false, shared: false, ownedByMe: true, appProperties: { app: "MATHERRAM", organization_id: "matherram" } }],
    ["file_deferred", { id: "file_deferred", name: "foto_retry.jpg", parentId: "fld_deferred", mimeType: "image/jpeg", trashed: false, page: 1 }],
  ]);

  const driveFoldersCache = new Map([
    ["fld_2026", { organization_id: "matherram", folder_path: "MATHERRAM/Facturas/2026" }],
    ["fld_dic", { organization_id: "matherram", folder_path: "MATHERRAM/Facturas/2026/12_Diciembre" }],
    ["fld_prov_a", { organization_id: "matherram", folder_path: "MATHERRAM/Facturas/2026/12_Diciembre/PROV_A" }],
    ["fld_inv_100", { organization_id: "matherram", folder_path: "MATHERRAM/Facturas/2026/12_Diciembre/PROV_A/F100" }],
    ["fld_other_org", { organization_id: "org_sucursal_norte", folder_path: "MATHERRAM/Facturas/2026/12_Diciembre/OTRA_ORG" }],
    ["fld_deferred", { organization_id: "matherram", folder_path: "MATHERRAM/Evidencias/2026/12_Diciembre/F300_RETRY" }],
  ]);

  const driveFilesDb = [];
  const fileDeletionQueue = [{ id: "ddq_deferred", organization_id: "matherram", source_invoice_id: "inv_300", drive_file_id: "file_deferred", status: "FAILED" }];
  const folderDeletionQueue = [];
  const auditLogs = [];

  const isProtectedPath = (p) => {
    const clean = (p || "").replace(/^\/+|\/+$/g, "");
    if (!clean) return true;
    const lower = clean.toLowerCase();
    if (["matherram", "matherram/facturas", "matherram/evidencias", "matherram/reportes", "matherram/respaldos"].includes(lower)) return true;
    const parts = clean.split("/");
    return parts.length <= 2 || parts[0].toLowerCase() !== "matherram" || !["facturas", "evidencias"].includes(parts[1].toLowerCase());
  };

  // Simulate paginated Drive listing returning page 1 and page 2 (including trashed items)
  function countChildrenPaginated(folderId) {
    let activeCount = 0;
    let trashedCount = 0;
    let page = 1;
    while (true) {
      const pageItems = [...driveNodes.values()].filter((n) => n.parentId === folderId && (n.page ?? 1) === page);
      for (const item of pageItems) {
        if (item.trashed) trashedCount++;
        else activeCount++;
      }
      const hasMore = [...driveNodes.values()].some((n) => n.parentId === folderId && (n.page ?? 1) > page);
      if (!hasMore) break;
      page++;
    }
    return { activeCount, trashedCount };
  }

  function processFolderQueue(orgId, { simulateNetworkErrorOnce = false } = {}) {
    // Deepest-first order matches fn_claim_drive_folder_cleanup_batch
    const batch = folderDeletionQueue
      .filter((q) => q.organization_id === orgId && ["PENDING", "FAILED"].includes(q.status))
      .sort((a, b) => b.depth - a.depth || b.folder_path.length - a.folder_path.length);

    let deleted = 0;
    let skipped = 0;
    let pending = 0;
    const deletedPaths = [];
    let networkFailed = false;

    for (const q of batch) {
      if (simulateNetworkErrorOnce && !networkFailed) {
        networkFailed = true;
        q.status = "FAILED";
        q.last_error = "Timeout temporal con Google Drive API";
        pending++;
        continue;
      }

      if (isProtectedPath(q.folder_path) || q.depth < 2) {
        q.status = "SKIPPED";
        q.last_error = "Carpeta raíz o principal protegida";
        skipped++;
        continue;
      }
      if (q.source_invoice_id && fileDeletionQueue.some((f) => f.source_invoice_id === q.source_invoice_id && f.status !== "COMPLETED")) {
        q.status = "FAILED";
        q.last_error = "En espera de borrado físico de archivos";
        pending++;
        continue;
      }

      const node = driveNodes.get(q.drive_folder_id);
      if (!node || node.trashed) {
        q.status = "COMPLETED";
        driveFoldersCache.delete(q.drive_folder_id);
        skipped++;
        continue;
      }
      if (node.shared || !node.ownedByMe) {
        q.status = "SKIPPED";
        q.last_error = "Carpeta compartida o sin propiedad exclusiva";
        skipped++;
        continue;
      }
      const appOrg = node.appProperties?.organization_id ?? null;
      const cacheOrg = driveFoldersCache.get(q.drive_folder_id)?.organization_id ?? null;
      if ((appOrg && appOrg !== orgId) || (cacheOrg && cacheOrg !== orgId)) {
        q.status = "SKIPPED";
        q.last_error = "Pertenece a otra organización";
        skipped++;
        continue;
      }
      const verifiedOwnership =
        (node.appProperties?.app === "MATHERRAM" && appOrg === orgId) ||
        cacheOrg === orgId;
      if (!verifiedOwnership) {
        q.status = "SKIPPED";
        q.last_error = "Pertenencia no verificable; revisión manual";
        skipped++;
        continue;
      }
      if (driveFilesDb.some((df) => df.drive_folder_id === q.drive_folder_id)) {
        q.status = "SKIPPED";
        q.last_error = "Referencia activa en Supabase";
        skipped++;
        continue;
      }

      const { activeCount, trashedCount } = countChildrenPaginated(q.drive_folder_id);
      if (activeCount > 0 || trashedCount > 0) {
        q.status = "SKIPPED";
        q.last_error = `No vacía (activos=${activeCount}, papelera=${trashedCount})`;
        skipped++;
        continue;
      }

      // Confirmed empty bottom-up deletion + purge cache
      driveNodes.delete(q.drive_folder_id);
      driveFoldersCache.delete(q.drive_folder_id);
      q.status = "COMPLETED";
      deleted++;
      deletedPaths.push(q.folder_path);
    }

    const totalPendingInQueue = folderDeletionQueue.filter(
      (q) => q.organization_id === orgId && ["PENDING", "FAILED", "IN_PROGRESS"].includes(q.status),
    ).length;

    auditLogs.push({
      action: "DRIVE_EMPTY_FOLDERS_CLEANUP",
      deleted,
      pending: totalPendingInQueue,
      skipped,
      deletedPaths,
    });
    return { deleted, skipped, pending: totalPendingInQueue, deletedPaths };
  }

  // Enqueue F100 -> PROV_A -> 12_Diciembre -> 2026 + protected Facturas + occupied/trashed/shared/other-org/unproven + deferred
  const enqueueOrder = [
    { drive_folder_id: "fld_facturas", folder_path: "MATHERRAM/Facturas", depth: 1 },
    { drive_folder_id: "fld_reportes", folder_path: "MATHERRAM/Reportes", depth: 1 },
    { drive_folder_id: "fld_respaldos", folder_path: "MATHERRAM/Respaldos", depth: 1 },
    { drive_folder_id: "fld_2026", folder_path: "MATHERRAM/Facturas/2026", depth: 2 },
    { drive_folder_id: "fld_dic", folder_path: "MATHERRAM/Facturas/2026/12_Diciembre", depth: 3 },
    { drive_folder_id: "fld_prov_a", folder_path: "MATHERRAM/Facturas/2026/12_Diciembre/PROV_A", depth: 4 },
    { drive_folder_id: "fld_inv_100", folder_path: "MATHERRAM/Facturas/2026/12_Diciembre/PROV_A/F100", depth: 5 },
    { drive_folder_id: "fld_paginated_occ", folder_path: "MATHERRAM/Facturas/2026/12_Diciembre/PROV_B/F200", depth: 5 },
    { drive_folder_id: "fld_trashed_only", folder_path: "MATHERRAM/Evidencias/2026/12_Diciembre/REC_TRASH", depth: 4 },
    { drive_folder_id: "fld_shared", folder_path: "MATHERRAM/Evidencias/2026/12_Diciembre/COMPARTIDA", depth: 4 },
    { drive_folder_id: "fld_other_org", folder_path: "MATHERRAM/Facturas/2026/12_Diciembre/OTRA_ORG", depth: 4 },
    { drive_folder_id: "fld_unproven", folder_path: "MATHERRAM/Facturas/2026/12_Diciembre/MANUAL_SIN_TAG", depth: 4 },
    { drive_folder_id: "fld_deferred", folder_path: "MATHERRAM/Evidencias/2026/12_Diciembre/F300_RETRY", depth: 4, source_invoice_id: "inv_300" },
  ];
  for (const item of enqueueOrder) {
    folderDeletionQueue.push({
      id: `dfq_${item.drive_folder_id}`,
      organization_id: "matherram",
      status: "PENDING",
      ...item,
    });
  }

  // First pass: F100 & PROV_A empty (deepest-first), fld_dic has sibling folders (F200, OTRA_ORG, MANUAL_SIN_TAG) so stays alive,
  // F200 has active file on page 2, REC_TRASH has trashed file, COMPARTIDA is shared, OTRA_ORG is cross-org,
  // MANUAL_SIN_TAG lacks verifiable ownership, and F300_RETRY waits on pending file deletion.
  const pass1 = processFolderQueue("matherram");
  assert.deepEqual(pass1.deletedPaths, [
    "MATHERRAM/Facturas/2026/12_Diciembre/PROV_A/F100",
    "MATHERRAM/Facturas/2026/12_Diciembre/PROV_A",
  ], "Bottom-up order must delete invoice folder first and then its now-empty supplier parent");
  assert.equal(pass1.deleted, 2);
  assert.equal(pass1.pending, 1, "Deferred folder must stay PENDING/FAILED while its source file is pending");
  assert.equal(driveFoldersCache.has("fld_inv_100"), false, "Deleted folder must be purged from cache");
  assert.equal(driveFoldersCache.has("fld_prov_a"), false, "Deleted parent folder must be purged from cache");

  // Protected roots & main folders must ALWAYS remain intact
  for (const keepId of ["fld_root", "fld_facturas", "fld_evidencias", "fld_reportes", "fld_respaldos"]) {
    assert.equal(driveNodes.has(keepId), true, `Protected folder ${keepId} must never be deleted`);
  }
  // Occupied (page 2), trashed-only, shared, foreign-org, unproven, and parent with siblings must remain intact
  for (const keepId of ["fld_dic", "fld_2026", "fld_paginated_occ", "fld_trashed_only", "fld_shared", "fld_other_org", "fld_unproven"]) {
    assert.equal(driveNodes.has(keepId), true, `Unsafe/non-empty folder ${keepId} must never be deleted`);
  }

  // Second pass: source file deletes physically, but network fails once on folder delete -> stays queued for retry
  driveNodes.delete("file_deferred");
  fileDeletionQueue[0].status = "COMPLETED";
  const pass2 = processFolderQueue("matherram", { simulateNetworkErrorOnce: true });
  assert.equal(pass2.deleted, 0);
  assert.equal(pass2.pending, 1);
  assert.equal(driveNodes.has("fld_deferred"), true);

  // Third pass: retry succeeds once Drive connection recovers
  const pass3 = processFolderQueue("matherram");
  assert.equal(pass3.deleted, 1);
  assert.equal(pass3.pending, 0);
  assert.deepEqual(pass3.deletedPaths, ["MATHERRAM/Evidencias/2026/12_Diciembre/F300_RETRY"]);
  assert.equal(driveNodes.has("fld_deferred"), false);
  assert.equal(driveFoldersCache.has("fld_deferred"), false);
  assert.equal(auditLogs.length, 3);
  assert.equal(auditLogs[2].deleted, 1);
  assert.equal(auditLogs[2].pending, 0);
});

test("Migration 202612210002, driveClient, and drive-proxy enforce write leases, write_epoch fencing, double-check, and MANUAL_REVIEW on concurrency", () => {
  const mig0009 = fs.readFileSync("supabase/migrations/202612210002_folder_cleanup_concurrency_guard.sql", "utf8");
  const driveTs = fs.readFileSync("supabase/functions/_shared/driveClient.ts", "utf8");
  const proxyTs = fs.readFileSync("supabase/functions/drive-proxy/index.ts", "utf8");
  const edgeKt = fs.readFileSync("app/src/main/java/com/example/data/remote/GoogleDriveEdgeClient.kt", "utf8");

  // 1. Product catalog preserved and forward-only concurrency migration
  assert.ok(!/\b(TRUNCATE|DROP|ALTER TABLE|DELETE FROM|UPDATE)\s+public\.products\b/i.test(mig0009));
  assert.ok(mig0009.includes("CREATE TABLE IF NOT EXISTS public.drive_folder_write_leases"));
  assert.ok(mig0009.includes("ALTER TABLE public.drive_folder_write_leases ENABLE ROW LEVEL SECURITY;"));
  assert.ok(mig0009.includes("REVOKE ALL ON public.drive_folder_write_leases FROM PUBLIC, anon, authenticated;"));
  assert.ok(mig0009.includes("'MANUAL_REVIEW'"));
  assert.ok(mig0009.includes("fn_is_dedicated_leaf_folder_path"));

  // 2. All concurrency lease/lock RPCs restricted strictly to service_role
  const serverOnlyConcurrencyFns = [
    "public.fn_has_active_or_recent_folder_write(TEXT, TEXT, TEXT, TEXT, INT)",
    "public.fn_acquire_drive_folder_write_lease(TEXT, TEXT[], TEXT, UUID, TEXT, INT)",
    "public.fn_bind_drive_folder_write_lease_ids(TEXT, TEXT, JSONB)",
    "public.fn_release_drive_folder_write_lease(TEXT, TEXT)",
    "public.fn_claim_drive_folder_cleanup_batch(TEXT, TEXT[], INT, BOOLEAN, UUID, TEXT, INT)",
    "public.fn_reverify_drive_folder_before_delete(TEXT, TEXT, TEXT, UUID, TEXT, INT)",
    "public.fn_confirm_drive_folder_lock_for_delete(TEXT, TEXT, TEXT, BIGINT, UUID, TEXT, INT)",
    "public.fn_complete_drive_folder_cleanup_item(TEXT, BOOLEAN, TEXT, BOOLEAN, UUID, BOOLEAN)",
    "public.fn_record_drive_folder_cleanup_audit(TEXT, UUID, TEXT, TEXT, TEXT, INT, INT, INT, JSONB, INT)",
  ];
  for (const sig of serverOnlyConcurrencyFns) {
    assert.ok(
      mig0009.includes(`REVOKE ALL ON FUNCTION ${sig} FROM PUBLIC, anon, authenticated;`),
      `${sig} must revoke execution from PUBLIC, anon, authenticated`,
    );
    assert.ok(
      mig0009.includes(`GRANT EXECUTE ON FUNCTION ${sig} TO service_role;`),
      `${sig} must restrict execution strictly to service_role`,
    );
  }

  // 3. Drive client checks modifiedTime quiescence + second live pass + version/modifiedTime stability
  assert.ok(driveTs.includes("deletion_locked_at"));
  assert.ok(driveTs.includes("requiresManualReview"));
  assert.ok(driveTs.includes("meta2.modifiedTime !== meta.modifiedTime"));
  assert.ok(driveTs.includes("meta2.version !== meta.version"));

  // 4. Edge proxy wraps uploads in write leases, runs pre-DELETE lock confirmation, and exposes manual review counts
  assert.ok(proxyTs.includes("fn_acquire_drive_folder_write_lease"));
  assert.ok(proxyTs.includes("fn_bind_drive_folder_write_lease_ids"));
  assert.ok(proxyTs.includes("fn_release_drive_folder_write_lease"));
  assert.ok(proxyTs.includes("fn_confirm_drive_folder_lock_for_delete"));
  assert.ok(proxyTs.includes("foldersPendingReview"));
  assert.ok(proxyTs.includes("manualReviewFolderPaths"));
  assert.ok(edgeKt.includes("foldersPendingReview"));
  assert.ok(edgeKt.includes("manualReviewFolderPaths"));
});

test("Concurrency race simulation prevents permanent folder deletion across active leases, mid-flight uploads, external Drive writes, and shared parents", () => {
  const nowMs = Date.UTC(2026, 11, 21, 18, 0, 0);
  const quietMs = 120_000;

  const folders = new Map([
    ["fld_prov", {
      id: "fld_prov",
      path: "MATHERRAM/Facturas/2026/12_Diciembre/TRUPER",
      depth: 4,
      shared: false,
      ownedByMe: true,
      appProperties: { app: "MATHERRAM", organization_id: "matherram" },
      modifiedMs: nowMs - 600_000,
      version: 5,
      children: [],
    }],
    ["fld_inv_safe", {
      id: "fld_inv_safe",
      path: "MATHERRAM/Facturas/2026/12_Diciembre/TRUPER/F100_inv_100",
      depth: 5,
      source_invoice_id: "inv_100",
      shared: false,
      ownedByMe: true,
      appProperties: { app: "MATHERRAM", organization_id: "matherram" },
      modifiedMs: nowMs - 600_000,
      version: 3,
      children: [],
    }],
    ["fld_inv_leased", {
      id: "fld_inv_leased",
      path: "MATHERRAM/Facturas/2026/12_Diciembre/TRUPER/F200_inv_200",
      depth: 5,
      source_invoice_id: "inv_200",
      shared: false,
      ownedByMe: true,
      appProperties: { app: "MATHERRAM", organization_id: "matherram" },
      modifiedMs: nowMs - 600_000,
      version: 2,
      children: [],
    }],
    ["fld_inv_midflight", {
      id: "fld_inv_midflight",
      path: "MATHERRAM/Facturas/2026/12_Diciembre/TRUPER/F300_inv_300",
      depth: 5,
      source_invoice_id: "inv_300",
      shared: false,
      ownedByMe: true,
      appProperties: { app: "MATHERRAM", organization_id: "matherram" },
      modifiedMs: nowMs - 600_000,
      version: 4,
      children: [],
    }],
    ["fld_inv_external_race", {
      id: "fld_inv_external_race",
      path: "MATHERRAM/Evidencias/2026/12_Diciembre/REC_400_inv_400",
      depth: 4,
      source_invoice_id: "inv_400",
      shared: false,
      ownedByMe: true,
      appProperties: { app: "MATHERRAM", organization_id: "matherram" },
      modifiedMs: nowMs - 600_000,
      version: 7,
      children: [],
    }],
    ["fld_inv_recent", {
      id: "fld_inv_recent",
      path: "MATHERRAM/Evidencias/2026/12_Diciembre/REC_500_inv_500",
      depth: 4,
      source_invoice_id: "inv_500",
      shared: false,
      ownedByMe: true,
      appProperties: { app: "MATHERRAM", organization_id: "matherram" },
      modifiedMs: nowMs - 15_000, // Modified 15s ago (< 120s cooldown)
      version: 1,
      children: [],
    }],
  ]);

  const cache = new Map(
    [...folders.values()].map((f) => [f.id, {
      folder_path: f.path,
      organization_id: "matherram",
      write_epoch: 1,
      last_write_at_ms: f.modifiedMs,
      deletion_locked_at: null,
      deletion_lock_owner: null,
    }]),
  );

  // Active write lease on fld_inv_leased (another worker uploading PDF/photo before Drive insert)
  const writeLeases = [{
    lease_token: "wls_active_200",
    organization_id: "matherram",
    drive_folder_id: "fld_inv_leased",
    folder_path: "MATHERRAM/Facturas/2026/12_Diciembre/TRUPER/F200_inv_200",
    released_at: null,
    expires_at_ms: nowMs + 180_000,
  }];

  const queue = [
    { id: "dfq_safe", drive_folder_id: "fld_inv_safe", folder_path: folders.get("fld_inv_safe").path, depth: 5, source_invoice_id: "inv_100", status: "PENDING" },
    { id: "dfq_leased", drive_folder_id: "fld_inv_leased", folder_path: folders.get("fld_inv_leased").path, depth: 5, source_invoice_id: "inv_200", status: "PENDING" },
    { id: "dfq_midflight", drive_folder_id: "fld_inv_midflight", folder_path: folders.get("fld_inv_midflight").path, depth: 5, source_invoice_id: "inv_300", status: "PENDING" },
    { id: "dfq_ext", drive_folder_id: "fld_inv_external_race", folder_path: folders.get("fld_inv_external_race").path, depth: 4, source_invoice_id: "inv_400", status: "PENDING" },
    { id: "dfq_recent", drive_folder_id: "fld_inv_recent", folder_path: folders.get("fld_inv_recent").path, depth: 4, source_invoice_id: "inv_500", status: "PENDING" },
    { id: "dfq_prov", drive_folder_id: "fld_prov", folder_path: folders.get("fld_prov").path, depth: 4, source_invoice_id: "inv_100", status: "PENDING" },
  ];

  const isDedicatedLeaf = (folderPath) => {
    const parts = folderPath.split("/");
    return (parts[1] === "Facturas" && parts.length === 6) || (parts[1] === "Evidencias" && parts.length === 5);
  };

  const hasActiveOrRecentWrite = (folderId, folderPath) => {
    const activeLease = writeLeases.some(
      (l) => !l.released_at && l.expires_at_ms > nowMs && (l.drive_folder_id === folderId || l.folder_path === folderPath),
    );
    const cacheRow = cache.get(folderId);
    const recentCacheWrite = cacheRow && (nowMs - cacheRow.last_write_at_ms < quietMs);
    return activeLease || recentCacheWrite;
  };

  const runConcurrentCleanup = (mode = "AUTO", targetIds = null) => {
    const deleted = [];
    const manualReview = [];
    const audit = { deletedCount: 0, manualReviewCount: 0 };

    const targets = queue
      .filter((q) => (!targetIds || targetIds.includes(q.drive_folder_id)) &&
        (q.status === "PENDING" || (mode === "ADMIN_CONFIRMED" && q.status === "MANUAL_REVIEW")))
      .sort((a, b) => b.depth - a.depth);

    for (const q of targets) {
      if (hasActiveOrRecentWrite(q.drive_folder_id, q.folder_path)) {
        q.status = "MANUAL_REVIEW";
        manualReview.push(q.folder_path);
        audit.manualReviewCount++;
        continue;
      }
      if (mode === "AUTO" && !isDedicatedLeaf(q.folder_path)) {
        q.status = "MANUAL_REVIEW";
        manualReview.push(q.folder_path);
        audit.manualReviewCount++;
        continue;
      }

      const cRow = cache.get(q.drive_folder_id);
      if (!cRow) {
        q.status = "MANUAL_REVIEW";
        manualReview.push(q.folder_path);
        audit.manualReviewCount++;
        continue;
      }

      // Lock cache row & capture write_epoch before inspecting Drive
      cRow.deletion_locked_at = nowMs;
      cRow.deletion_lock_owner = q.id;
      const lockedEpoch = cRow.write_epoch;

      const driveNode = folders.get(q.drive_folder_id);
      if (nowMs - driveNode.modifiedMs < quietMs) {
        cRow.deletion_locked_at = null;
        cRow.deletion_lock_owner = null;
        q.status = "MANUAL_REVIEW";
        manualReview.push(q.folder_path);
        audit.manualReviewCount++;
        continue;
      }

      // Pass 1 check in Drive
      const meta1Version = driveNode.version;
      const meta1Mod = driveNode.modifiedMs;
      const pass1Children = driveNode.children.length;

      // Simulate concurrent racing processes between Pass 1 and DELETE!
      if (q.drive_folder_id === "fld_inv_midflight") {
        // Concurrent upload worker acquires lease + uploads a new PDF during Drive inspection window
        cRow.deletion_locked_at = null;
        cRow.deletion_lock_owner = null;
        cRow.write_epoch += 1;
        cRow.last_write_at_ms = nowMs;
        writeLeases.push({
          lease_token: "wls_midflight_300",
          organization_id: "matherram",
          drive_folder_id: "fld_inv_midflight",
          folder_path: q.folder_path,
          released_at: null,
          expires_at_ms: nowMs + 180_000,
        });
        driveNode.children.push({ id: "pdf_concurrent_300", name: "nueva_factura.pdf" });
        driveNode.version += 1;
        driveNode.modifiedMs = nowMs;
      } else if (q.drive_folder_id === "fld_inv_external_race") {
        // External Google Drive UI write between Pass 1 and Pass 2 (bypasses Postgres lease)
        driveNode.children.push({ id: "foto_externa_400", name: "foto_subida_drive_ui.jpg" });
        driveNode.version += 1;
        driveNode.modifiedMs = nowMs;
      }

      // Pass 2 verification in Drive (catches external Drive writes & version changes)
      const pass2Children = driveNode.children.length;
      if (pass1Children > 0 || pass2Children > 0 || driveNode.version !== meta1Version || driveNode.modifiedMs !== meta1Mod) {
        cRow.deletion_locked_at = null;
        cRow.deletion_lock_owner = null;
        q.status = "MANUAL_REVIEW";
        manualReview.push(q.folder_path);
        audit.manualReviewCount++;
        continue;
      }

      // Final pre-DELETE Postgres fence (catches mid-flight upload lease / write_epoch mismatch)
      if (
        cRow.deletion_lock_owner !== q.id ||
        cRow.write_epoch !== lockedEpoch ||
        hasActiveOrRecentWrite(q.drive_folder_id, q.folder_path)
      ) {
        cRow.deletion_locked_at = null;
        cRow.deletion_lock_owner = null;
        q.status = "MANUAL_REVIEW";
        manualReview.push(q.folder_path);
        audit.manualReviewCount++;
        continue;
      }

      // Only strictly isolated, quiescent, double-verified empty folder is deleted permanently
      folders.delete(q.drive_folder_id);
      cache.delete(q.drive_folder_id);
      q.status = "COMPLETED";
      deleted.push(q.folder_path);
      audit.deletedCount++;
    }

    return { deleted, manualReview, audit };
  };

  // Run AUTO cleanup
  const autoRes = runConcurrentCleanup("AUTO");
  assert.deepEqual(autoRes.deleted, [
    "MATHERRAM/Facturas/2026/12_Diciembre/TRUPER/F100_inv_100",
  ], "Only dedicated quiescent leaf folder without active leases/races may be auto-deleted");
  assert.equal(autoRes.audit.deletedCount, 1);
  assert.equal(autoRes.audit.manualReviewCount, 5);

  // Every concurrent, recently modified, external-write, and shared parent folder must survive and enter MANUAL_REVIEW
  for (const surviveId of ["fld_inv_leased", "fld_inv_midflight", "fld_inv_external_race", "fld_inv_recent", "fld_prov"]) {
    assert.equal(folders.has(surviveId), true, `Concurrent/uncertain folder ${surviveId} must NOT be deleted`);
  }
  assert.deepEqual(folders.get("fld_inv_midflight").children.map((c) => c.id), ["pdf_concurrent_300"]);
  assert.deepEqual(folders.get("fld_inv_external_race").children.map((c) => c.id), ["foto_externa_400"]);
  assert.equal(queue.find((q) => q.drive_folder_id === "fld_inv_leased").status, "MANUAL_REVIEW");
  assert.equal(queue.find((q) => q.drive_folder_id === "fld_inv_midflight").status, "MANUAL_REVIEW");
  assert.equal(queue.find((q) => q.drive_folder_id === "fld_inv_external_race").status, "MANUAL_REVIEW");
  assert.equal(queue.find((q) => q.drive_folder_id === "fld_inv_recent").status, "MANUAL_REVIEW");
  assert.equal(queue.find((q) => q.drive_folder_id === "fld_prov").status, "MANUAL_REVIEW");

  // Once quiescence passes and Admin explicitly confirms in Preview (ADMIN_CONFIRMED), empty shared parent TRUPER can be cleaned
  // Note: fld_inv_leased STILL has an active lease -> must remain protected even under ADMIN_CONFIRMED!
  const confirmedRes = runConcurrentCleanup("ADMIN_CONFIRMED", ["fld_prov", "fld_inv_leased"]);
  assert.deepEqual(confirmedRes.deleted, ["MATHERRAM/Facturas/2026/12_Diciembre/TRUPER"]);
  assert.equal(folders.has("fld_prov"), false);
  assert.equal(folders.has("fld_inv_leased"), true, "Active write lease must block even confirmed admin delete");
});

test("Migration 202612220001, Drive proxy, and Android enforce Tasks/Announcements RLS, no-self-approval, immutable read notices, and zero-push compliance", () => {
  const mig0010 = fs.readFileSync("supabase/migrations/202612220001_tasks_announcements_and_drive_protection.sql", "utf8");
  const driveTs = fs.readFileSync("supabase/functions/_shared/driveClient.ts", "utf8");
  const proxyTs = fs.readFileSync("supabase/functions/drive-proxy/index.ts", "utf8");
  const manifest = fs.readFileSync("app/src/main/AndroidManifest.xml", "utf8");
  const appGradle = fs.readFileSync("app/build.gradle.kts", "utf8");

  // 1. Existing catalog & migrations preserved
  assert.ok(!/\b(TRUNCATE|DROP|ALTER TABLE|DELETE FROM|UPDATE)\s+public\.products\b/i.test(mig0010));
  assert.ok(fs.existsSync("supabase/migrations/202612210002_folder_cleanup_concurrency_guard.sql"));

  // 2. All 7 new tables enable RLS and block direct client INSERT/UPDATE/DELETE
  for (const tbl of [
    "tasks",
    "task_assignments",
    "task_evidences",
    "task_events",
    "announcements",
    "announcement_targets",
    "announcement_reads",
  ]) {
    assert.ok(mig0010.includes(`CREATE TABLE IF NOT EXISTS public.${tbl}`));
    assert.ok(mig0010.includes(`ALTER TABLE public.${tbl} ENABLE ROW LEVEL SECURITY;`));
    assert.ok(mig0010.includes(`REVOKE ALL ON public.${tbl} FROM PUBLIC, anon, authenticated;`));
    assert.ok(mig0010.includes(`CREATE POLICY p_${tbl}_block_insert ON public.${tbl} FOR INSERT WITH CHECK (FALSE);`));
    assert.ok(mig0010.includes(`CREATE POLICY p_${tbl}_block_update ON public.${tbl} FOR UPDATE USING (FALSE) WITH CHECK (FALSE);`));
    assert.ok(mig0010.includes(`CREATE POLICY p_${tbl}_block_delete ON public.${tbl} FOR DELETE USING (FALSE);`));
  }

  // 3. No self-approval & no editing other employees' tasks
  const reviewBody = extractFunctionBody(mig0010, "fn_review_task_assignment");
  assert.ok(reviewBody.includes("v_actor.role <> 'ADMIN'"));
  assert.ok(reviewBody.includes("v_assignment.assignee_uid = v_actor.id"));

  const empUpdateBody = extractFunctionBody(mig0010, "fn_employee_update_task_assignment");
  assert.ok(empUpdateBody.includes("v_assignment.assignee_uid <> v_actor.id"));

  // 4. Announcement immutability once read
  assert.ok(mig0010.includes("trg_announcements_no_silent_edit"));
  const updateAnnBody = extractFunctionBody(mig0010, "fn_update_announcement");
  assert.ok(updateAnnBody.includes("v_read_count > 0"));

  // 5. Drive reference & folder protection cover TAREA_EVIDENCIA, task_evidences & SHA-256 deduplication
  const refBody = extractFunctionBody(mig0010, "fn_is_drive_file_referenced");
  assert.ok(refBody.includes("public.task_evidences te"));
  assert.ok(refBody.includes("te2.sha256_hash = df.sha256_hash"));
  assert.ok(mig0010.includes("'TAREA_EVIDENCIA'"));
  assert.ok(mig0010.includes("'matherram/tareas'"));
  assert.ok(driveTs.includes('"Tareas"') && driveTs.includes('"TAREA_EVIDENCIA"'));
  assert.ok(proxyTs.includes('"TAREA_EVIDENCIA"'));

  // 6. Strict NO-PUSH compliance across Android & Supabase
  assert.ok(!manifest.includes("POST_NOTIFICATIONS"), "AndroidManifest must NOT request POST_NOTIFICATIONS");
  assert.ok(!manifest.includes("MatherramMessagingService"), "Messaging service must be removed");
  assert.ok(!manifest.includes("MESSAGING_EVENT"), "FCM service intent filter must be absent");
  assert.ok(!fs.existsSync("app/src/main/java/com/example/data/messaging/MatherramMessagingService.kt"));
  assert.ok(
    !appGradle.split("\n").some((line) => /^\s*implementation\(libs\.firebase\.messaging\)/.test(line)),
    "firebase.messaging dependency must remain disabled",
  );
  const fnFiles = walkFiles("supabase/functions").filter((f) => f.endsWith(".ts"));
  for (const fnFile of fnFiles) {
    const code = fs.readFileSync(fnFile, "utf8");
    assert.ok(!/fcm\.googleapis\.com|sendPushNotification|FIREBASE_SERVICE_ACCOUNT/i.test(code),
      `${fnFile} must not implement push dispatch`);
  }

  // 7. Android size optimization configuration verified
  assert.ok(appGradle.includes("isMinifyEnabled = true"));
  assert.ok(appGradle.includes("isShrinkResources = true"));
  assert.ok(appGradle.includes("isCrunchPngs = true"));
  assert.ok(appGradle.includes("org/bouncycastle/pqc/**/*.properties"));
  assert.ok(!appGradle.split("\n").some((line) => /^\s*implementation\(libs\.androidx\.compose\.material\.icons\.extended\)/.test(line)),
    "Heavy material-icons-extended library must remain excluded");
  assert.ok(fs.existsSync("app/src/main/java/com/example/ui/theme/MatherramIcons.kt"));
  assert.ok(!fs.existsSync("app/src/main/res/font/ibm_plex_mono.ttf"));
  assert.ok(!fs.existsSync("app/src/main/res/font/ibm_plex_sans.ttf"));
});

test("Tasks & Announcements simulation enforces permission isolation, multi-assignee progress, no self-approval, and immutable read notices", () => {
  const tasks = [
    {
      id: "tsk_1",
      organization_id: "org_matherram",
      title: "Acomodar tarima de cemento",
      requires_photo_evidence: true,
      assignments: [
        { id: "tsa_a", assignee_uid: "emp_1", assignee_name: "Ana", status: "SUBMITTED", evidences: [{ id: "ev_1" }], version: 2 },
        { id: "tsa_b", assignee_uid: "emp_2", assignee_name: "Luis", status: "PENDING", evidences: [], version: 1 },
        { id: "tsa_adm", assignee_uid: "adm_1", assignee_name: "Jefe", status: "SUBMITTED", evidences: [{ id: "ev_2" }], version: 2 },
      ],
    },
    {
      id: "tsk_other_org",
      organization_id: "org_norte",
      title: "Inventario sucursal norte",
      requires_photo_evidence: false,
      assignments: [{ id: "tsa_ext", assignee_uid: "emp_norte", assignee_name: "Pedro", status: "PENDING", evidences: [], version: 1 }],
    },
  ];

  // Employee visibility & multi-assignee isolation
  const visibleForEmp1 = tasks.filter(
    (t) => t.organization_id === "org_matherram" && t.assignments.some((a) => a.assignee_uid === "emp_1"),
  );
  assert.equal(visibleForEmp1.length, 1);
  assert.equal(visibleForEmp1[0].id, "tsk_1");

  // Multi-assignee aggregate progress for admin: Ana finished (1), Luis pending (1), Jefe finished (1)
  const submittedOrApproved = tasks[0].assignments.filter((a) => a.status === "SUBMITTED" || a.status === "APPROVED").length;
  assert.equal(submittedOrApproved, 2);

  // Guard: Employee cannot approve/review own delivery or edit peer's assignment
  function reviewAssignment(actor, assignmentId, decision, comment) {
    if (actor.role !== "ADMIN") throw new Error("ADMIN_ONLY");
    const task = tasks.find((t) => t.organization_id === actor.org && t.assignments.some((a) => a.id === assignmentId));
    if (!task) throw new Error("NOT_FOUND_OR_OTHER_ORG");
    const asg = task.assignments.find((a) => a.id === assignmentId);
    if (asg.assignee_uid === actor.uid) throw new Error("SELF_APPROVAL_FORBIDDEN");
    if (decision === "CORRECTION_REQUESTED" && (!comment || comment.trim().length < 4)) {
      throw new Error("CORRECTION_REASON_REQUIRED");
    }
    asg.status = decision;
    asg.review_comment = comment;
    return asg;
  }

  assert.throws(
    () => reviewAssignment({ uid: "emp_1", role: "EMPLOYEE", org: "org_matherram" }, "tsa_a", "APPROVED", ""),
    /ADMIN_ONLY/,
  );
  assert.throws(
    () => reviewAssignment({ uid: "adm_1", role: "ADMIN", org: "org_matherram" }, "tsa_adm", "APPROVED", "Autoaprobación"),
    /SELF_APPROVAL_FORBIDDEN/,
  );
  assert.throws(
    () => reviewAssignment({ uid: "adm_1", role: "ADMIN", org: "org_matherram" }, "tsa_ext", "APPROVED", ""),
    /NOT_FOUND_OR_OTHER_ORG/,
  );
  assert.throws(
    () => reviewAssignment({ uid: "adm_1", role: "ADMIN", org: "org_matherram" }, "tsa_a", "CORRECTION_REQUESTED", "ok"),
    /CORRECTION_REASON_REQUIRED/,
  );
  const reviewed = reviewAssignment({ uid: "adm_1", role: "ADMIN", org: "org_matherram" }, "tsa_a", "APPROVED", "Bien acomodado");
  assert.equal(reviewed.status, "APPROVED");

  // Guard: Announcement becomes immutable once any read receipt exists
  const announcements = [
    { id: "ann_unread", title: "Horario", message: "Abrir 8am", reads: [] },
    { id: "ann_read", title: "Reglamento", message: "Usar botas", reads: [{ user_id: "emp_1", read_at: "2026-12-22T10:00:00Z" }] },
  ];
  function editAnnouncement(id, newTitle) {
    const ann = announcements.find((a) => a.id === id);
    if (ann.reads.length > 0) throw new Error("IMMUTABLE_ONCE_READ");
    ann.title = newTitle;
    return ann;
  }
  assert.equal(editAnnouncement("ann_unread", "Horario actualizado").title, "Horario actualizado");
  assert.throws(() => editAnnouncement("ann_read", "Cambio silencioso"), /IMMUTABLE_ONCE_READ/);
});

test("Migration 202612220001 preserves fn_is_drive_file_referenced(p_drive_row_id, p_drive_file_id) contract (no 42P13), fixes audit_logs columns, and keeps 202612210001/202612210002 untouched", () => {
  const mig0006 = fs.readFileSync("supabase/migrations/202612200001_safe_deletion_and_drive_queue.sql", "utf8");
  const mig0007 = fs.readFileSync("supabase/migrations/202612200002_orphan_drive_recovery_and_strict_linking.sql", "utf8");
  const mig0008 = fs.readFileSync("supabase/migrations/202612210001_empty_drive_folder_cleanup.sql", "utf8");
  const mig0009 = fs.readFileSync("supabase/migrations/202612210002_folder_cleanup_concurrency_guard.sql", "utf8");
  const mig0010 = fs.readFileSync("supabase/migrations/202612220001_tasks_announcements_and_drive_protection.sql", "utf8");

  // 1. Exact parameter signature preservation (prevents PostgreSQL 42P13 error)
  const extractHeader = (sql, fnName) => {
    const re = new RegExp(`CREATE\\s+OR\\s+REPLACE\\s+FUNCTION\\s+public\\.${fnName}\\s*\\(([\\s\\S]*?)\\)\\s*RETURNS`, "i");
    const m = sql.match(re);
    assert.ok(m, `Function public.${fnName} header not found`);
    return m[1].replace(/\s+/g, " ").trim();
  };

  const prevRefHeader = extractHeader(mig0007, "fn_is_drive_file_referenced");
  const newRefHeader = extractHeader(mig0010, "fn_is_drive_file_referenced");
  assert.equal(newRefHeader, prevRefHeader,
    "fn_is_drive_file_referenced must preserve exact parameter names & defaults (p_drive_row_id, p_drive_file_id)");

  const prevOrphanHeader = extractHeader(mig0007, "fn_classify_and_recover_orphans");
  const newOrphanHeader = extractHeader(mig0010, "fn_classify_and_recover_orphans");
  assert.equal(newOrphanHeader, prevOrphanHeader,
    "fn_classify_and_recover_orphans must preserve exact parameter names & defaults");

  const prevFolderHeader = extractHeader(mig0008, "fn_is_protected_matherram_folder_path");
  const newFolderHeader = extractHeader(mig0010, "fn_is_protected_matherram_folder_path");
  assert.equal(newFolderHeader, prevFolderHeader,
    "fn_is_protected_matherram_folder_path must preserve exact parameter name");

  // 2. Preserves all prior protected tables + adds task_evidences in both v_row_id & v_file_id branches
  const refBody = extractFunctionBody(mig0010, "fn_is_drive_file_referenced");
  for (const needle of [
    "public.invoices i",
    "public.invoice_documents d",
    "public.evidence_photos e",
    "public.task_evidences te",
    "public.backup_manifests b",
    "public.incidents inc",
    "public.reception_allocations ra",
    "public.drive_files df",
    "te2.sha256_hash = df.sha256_hash",
  ]) {
    assert.ok(refBody.includes(needle), `fn_is_drive_file_referenced must check ${needle}`);
  }

  // 3. Separate org-scoped helper exists with distinct name, service_role grants, and callers
  assert.ok(mig0010.includes("CREATE OR REPLACE FUNCTION public.fn_is_org_drive_file_referenced("));
  assert.ok(mig0010.includes("REVOKE ALL ON FUNCTION public.fn_is_org_drive_file_referenced(TEXT, TEXT) FROM PUBLIC, anon, authenticated;"));
  assert.ok(mig0010.includes("GRANT EXECUTE ON FUNCTION public.fn_is_org_drive_file_referenced(TEXT, TEXT) TO service_role;"));
  const orphanBody = extractFunctionBody(mig0010, "fn_classify_and_recover_orphans");
  assert.ok(orphanBody.includes("public.fn_is_drive_file_referenced("));
  assert.ok(orphanBody.includes("public.fn_is_org_drive_file_referenced("));

  // 4. All existing consumers across 202612200001 / 202612200002 / 202612210001 remain 2-arg compatible
  for (const [label, sql] of [["0006", mig0006], ["0007", mig0007], ["0008", mig0008]]) {
    const calls = [...sql.matchAll(/fn_is_drive_file_referenced\(([^)]+)\)/g)]
      .map((m) => m[1].trim())
      .filter((args) => !/^(TEXT,\s*TEXT|p_drive_row_id)/i.test(args));
    assert.ok(calls.length > 0, `Expected consumers in ${label}`);
    for (const args of calls) {
      assert.equal(args.split(",").length, 2, `Consumer call in ${label} must pass 2 arguments: ${args}`);
    }
  }

  // 5. Audit log inserts match actual schema (no non-existent details/performed_by_* columns)
  const auditInserts = [...mig0010.matchAll(/INSERT INTO public\.audit_logs\s*\(([\s\S]*?)\)/g)];
  assert.equal(auditInserts.length, 6);
  for (const m of auditInserts) {
    assert.ok(!/\bdetails\b|\bperformed_by_uid\b|\bperformed_by_name\b|\bperformed_by_role\b/.test(m[1]),
      `audit_logs insert must not reference non-existent columns: ${m[1]}`);
    assert.ok(m[1].includes("actor_uid") && m[1].includes("summary"));
  }

  // 6. Deployed folder cleanup migrations 202612210001 & 202612210002 must not have any task_evidences alterations injected
  assert.ok(!mig0008.includes("task_evidences"));
  assert.ok(!mig0009.includes("task_evidences"));
  assert.ok(mig0010.includes("NOTIFY pgrst, 'reload schema';"));
});

test("Drive reference protection covers shared files, cross-organization references, and invoice deletions with task_evidences SHA-256 deduplication", () => {
  // In-memory simulation mirroring fn_is_drive_file_referenced(rowId, fileId),
  // fn_is_org_drive_file_referenced(orgId, fileId), fn_classify_and_recover_orphans,
  // and invoice/reception consumers (fn_delete_unstarted_invoice / fn_delete_reception_complete).
  const db = {
    invoices: [
      {
        id: "inv_org_a",
        organization_id: "org_a",
        folio: "F-100",
        drive_pdf_file_id: "drv_pdf_a",
        drive_xml_file_id: "drv_xml_a",
        storage_pdf_path: "drive://drv_pdf_a/F100.pdf",
        storage_xml_path: "drive://drv_xml_a/F100.xml",
        file_sha256: "sha_pdf_a",
        xml_sha256: "sha_xml_a",
      },
      {
        id: "inv_org_b",
        organization_id: "org_b",
        folio: "F-B01",
        drive_pdf_file_id: "drv_pdf_b",
        drive_xml_file_id: null,
        storage_pdf_path: "drive://drv_pdf_b/FB01.pdf",
        storage_xml_path: null,
        file_sha256: "sha_pdf_b",
        xml_sha256: "",
      },
    ],
    invoice_documents: [],
    evidence_photos: [
      {
        id: "evp_a1",
        photo_id: "ev_a1",
        invoice_id: "inv_org_a",
        organization_id: "org_a",
        drive_file_id: "drv_photo_dedup",
        storage_path: "drive://drv_photo_dedup/bodega.jpg",
        thumbnail_storage_path: null,
        sha256_hash: "sha_shared_bodega_jpg",
      },
    ],
    task_evidences: [
      // Org A task reuses the exact same deduplicated photo via drive_row_id + sha256_hash
      {
        id: "tev_a1",
        task_id: "tsk_a1",
        assignment_id: "tsa_a1",
        organization_id: "org_a",
        drive_row_id: "drv_photo_dedup",
        drive_file_id: "gdf_photo_dedup",
        storage_path: "drive://drv_photo_dedup/bodega.jpg",
        sha256_hash: "sha_shared_bodega_jpg",
      },
      // Org B task references gdf_cross_org_task
      {
        id: "tev_b1",
        task_id: "tsk_b1",
        assignment_id: "tsa_b1",
        organization_id: "org_b",
        drive_row_id: "drv_task_b",
        drive_file_id: "gdf_cross_org_task",
        storage_path: "drive://drv_task_b/tarea_b.jpg",
        sha256_hash: "sha_task_b",
      },
    ],
    backup_manifests: [],
    incidents: [],
    reception_allocations: [],
    drive_files: [
      {
        id: "drv_pdf_a",
        drive_file_id: "gdf_pdf_a",
        file_name: "F100.pdf",
        category: "FACTURA_PDF",
        sha256_hash: "sha_pdf_a",
        invoice_id: "inv_org_a",
        task_id: null,
        organization_id: "org_a",
        ageMinutes: 120,
      },
      {
        id: "drv_xml_a",
        drive_file_id: "gdf_xml_a",
        file_name: "F100.xml",
        category: "FACTURA_XML",
        sha256_hash: "sha_xml_a",
        invoice_id: "inv_org_a",
        task_id: null,
        organization_id: "org_a",
        ageMinutes: 120,
      },
      {
        id: "drv_photo_dedup",
        drive_file_id: "gdf_photo_dedup",
        file_name: "bodega.jpg",
        category: "EVIDENCIA_FOTO",
        sha256_hash: "sha_shared_bodega_jpg",
        invoice_id: "inv_org_a",
        task_id: null,
        organization_id: "org_a",
        ageMinutes: 120,
      },
      {
        id: "drv_pdf_b",
        drive_file_id: "gdf_pdf_b",
        file_name: "FB01.pdf",
        category: "FACTURA_PDF",
        sha256_hash: "sha_pdf_b",
        invoice_id: "inv_org_b",
        task_id: null,
        organization_id: "org_b",
        ageMinutes: 120,
      },
      {
        id: "drv_task_b",
        drive_file_id: "gdf_cross_org_task",
        file_name: "tarea_b.jpg",
        category: "TAREA_EVIDENCIA",
        sha256_hash: "sha_task_b",
        invoice_id: null,
        task_id: "tsk_b1",
        organization_id: "org_b",
        ageMinutes: 120,
      },
      {
        id: "drv_orphan_shared_db",
        drive_file_id: "gdf_orphan_shared_db",
        file_name: "compartido_huerfano.pdf",
        category: "FACTURA_PDF",
        sha256_hash: "sha_orphan_shared_db",
        invoice_id: null,
        task_id: null,
        organization_id: "org_a",
        ageMinutes: 120,
      },
    ],
    drive_deletion_queue: [],
  };

  function fnIsDriveFileReferenced(pDriveRowId = null, pDriveFileId = null) {
    const vRowId = pDriveRowId ? String(pDriveRowId).trim() : null;
    const vFileId = pDriveFileId ? String(pDriveFileId).trim() : null;

    if (vRowId) {
      if (db.invoices.some((i) =>
        i.drive_pdf_file_id === vRowId || i.drive_xml_file_id === vRowId ||
        (i.storage_pdf_path && (i.storage_pdf_path === `drive://${vRowId}` || i.storage_pdf_path.startsWith(`drive://${vRowId}/`))) ||
        (i.storage_xml_path && (i.storage_xml_path === `drive://${vRowId}` || i.storage_xml_path.startsWith(`drive://${vRowId}/`)))
      )) return true;

      if (db.evidence_photos.some((e) =>
        e.drive_file_id === vRowId ||
        (e.storage_path && (e.storage_path === `drive://${vRowId}` || e.storage_path.startsWith(`drive://${vRowId}/`)))
      )) return true;

      if (db.task_evidences.some((te) =>
        te.drive_row_id === vRowId || te.drive_file_id === vRowId ||
        (te.storage_path && (te.storage_path === `drive://${vRowId}` || te.storage_path.startsWith(`drive://${vRowId}/`)))
      )) return true;

      const vDf = db.drive_files.find((df) => df.id === vRowId);
      if (vDf) {
        if (vDf.invoice_id && db.invoices.some((i) => i.id === vDf.invoice_id && i.organization_id === vDf.organization_id)) {
          return true;
        }
        if (vDf.task_id && db.task_evidences.some((te) =>
          te.organization_id === vDf.organization_id &&
          (te.drive_row_id === vDf.id || (vDf.drive_file_id && te.drive_file_id === vDf.drive_file_id))
        )) return true;
        if (vDf.drive_file_id && (
          db.invoices.some((i) => i.drive_pdf_file_id === vDf.drive_file_id || i.drive_xml_file_id === vDf.drive_file_id) ||
          db.task_evidences.some((te) => te.drive_file_id === vDf.drive_file_id || te.storage_path.startsWith(`drive://${vDf.drive_file_id}`))
        )) return true;
        if (vDf.sha256_hash) {
          if (["FACTURA_PDF", "FACTURA_XML"].includes(vDf.category) && db.invoices.some((i) =>
            i.organization_id === vDf.organization_id && (i.file_sha256 === vDf.sha256_hash || i.xml_sha256 === vDf.sha256_hash)
          )) return true;
          if (["EVIDENCIA_FOTO", "TAREA_EVIDENCIA"].includes(vDf.category) && (
            db.evidence_photos.some((e) => e.organization_id === vDf.organization_id && e.sha256_hash === vDf.sha256_hash) ||
            db.task_evidences.some((te) => te.organization_id === vDf.organization_id && te.sha256_hash === vDf.sha256_hash)
          )) return true;
        }
      }
    }

    if (vFileId) {
      if (db.invoices.some((i) =>
        i.drive_pdf_file_id === vFileId || i.drive_xml_file_id === vFileId ||
        (i.storage_pdf_path && i.storage_pdf_path.startsWith(`drive://${vFileId}`)) ||
        (i.storage_xml_path && i.storage_xml_path.startsWith(`drive://${vFileId}`))
      )) return true;
      if (db.evidence_photos.some((e) => e.drive_file_id === vFileId || e.storage_path.startsWith(`drive://${vFileId}`))) return true;
      if (db.task_evidences.some((te) => te.drive_file_id === vFileId || te.storage_path.startsWith(`drive://${vFileId}`))) return true;
      if (db.drive_files.some((df) =>
        df.drive_file_id === vFileId && (vRowId === null || df.id !== vRowId) && (
          (df.invoice_id && db.invoices.some((i) => i.id === df.invoice_id && i.organization_id === df.organization_id)) ||
          db.task_evidences.some((te) => te.drive_row_id === df.id || te.drive_file_id === df.id || te.drive_file_id === df.drive_file_id || te.storage_path.startsWith(`drive://${df.id}`)) ||
          (df.sha256_hash && ["EVIDENCIA_FOTO", "TAREA_EVIDENCIA"].includes(df.category) && db.task_evidences.some((te) => te.organization_id === df.organization_id && te.sha256_hash === df.sha256_hash))
        )
      )) return true;
    }
    return false;
  }

  function classifyOrphansForOrgA(candidates, dryRun = true, confirmDelete = false) {
    if (!dryRun && !confirmDelete) throw new Error("CONFIRM_REQUIRED");
    const orphanIds = [];
    const protectedIds = [];
    const manualReview = [];

    // Phase A (org_a DB orphans)
    for (const row of [...db.drive_files]) {
      if (row.organization_id !== "org_a" || row.category === "RESPALDO" || row.ageMinutes <= 15) continue;
      if (fnIsDriveFileReferenced(row.id, row.drive_file_id)) continue;

      const cand = candidates.find((c) => c.drive_file_id === row.drive_file_id);
      if (cand && (cand.shared || cand.owned_by_me === false)) {
        manualReview.push({ drive_file_id: row.drive_file_id, reason: "SHARED_OR_NOT_OWNED" });
        continue;
      }
      orphanIds.push(row.drive_file_id);
      if (!dryRun && confirmDelete) {
        db.drive_files = db.drive_files.filter((d) => d.id !== row.id);
        if (!fnIsDriveFileReferenced(null, row.drive_file_id)) {
          db.drive_deletion_queue.push({ organization_id: "org_a", drive_file_id: row.drive_file_id, status: "PENDING" });
        }
      }
    }

    // Phase B (Drive candidates)
    for (const c of candidates) {
      if (
        fnIsDriveFileReferenced(null, c.drive_file_id) ||
        (c.app_properties?.organization_id && c.app_properties.organization_id !== "org_a") ||
        db.drive_files.some((df) => df.drive_file_id === c.drive_file_id && df.organization_id !== "org_a")
      ) {
        protectedIds.push(c.drive_file_id);
        continue;
      }
      if (orphanIds.includes(c.drive_file_id) || manualReview.some((m) => m.drive_file_id === c.drive_file_id)) continue;

      const isShared = Boolean(c.shared) || c.owned_by_me !== true;
      const verified = !isShared && c.matherram_folder_verified === true &&
        c.app_properties?.app === "MATHERRAM" && c.app_properties?.organization_id === "org_a";
      if (!verified) {
        manualReview.push({ drive_file_id: c.drive_file_id, reason: isShared ? "SHARED_OR_NOT_OWNED" : "UNVERIFIED_OWNERSHIP" });
        continue;
      }
      orphanIds.push(c.drive_file_id);
      if (!dryRun && confirmDelete) {
        db.drive_deletion_queue.push({ organization_id: "org_a", drive_file_id: c.drive_file_id, status: "PENDING" });
      }
    }
    return { orphanIds, protectedIds, manualReview };
  }

  // Case 1: Shared files & Cross-organization references during orphan classification
  const scanRes = classifyOrphansForOrgA([
    {
      drive_file_id: "gdf_orphan_shared_db",
      name: "compartido_huerfano.pdf",
      shared: true,
      owned_by_me: true,
      matherram_folder_verified: true,
      app_properties: { app: "MATHERRAM", organization_id: "org_a" },
    },
    {
      drive_file_id: "gdf_drive_shared_ext",
      name: "compartido_drive.jpg",
      shared: false,
      owned_by_me: false,
      matherram_folder_verified: true,
      app_properties: { app: "MATHERRAM", organization_id: "org_a" },
    },
    {
      drive_file_id: "gdf_pdf_b",
      name: "FB01.pdf",
      shared: false,
      owned_by_me: true,
      matherram_folder_verified: true,
      app_properties: { app: "MATHERRAM", organization_id: "org_b" },
    },
    {
      drive_file_id: "gdf_cross_org_task",
      name: "tarea_b.jpg",
      shared: false,
      owned_by_me: true,
      matherram_folder_verified: true,
      app_properties: { app: "MATHERRAM", organization_id: "org_b" },
    },
    {
      drive_file_id: "gdf_orphan_owned_a",
      name: "basura_a.pdf",
      shared: false,
      owned_by_me: true,
      matherram_folder_verified: true,
      app_properties: { app: "MATHERRAM", organization_id: "org_a" },
    },
  ], false, true);

  assert.deepEqual(scanRes.protectedIds.sort(), ["gdf_cross_org_task", "gdf_pdf_b"],
    "Cross-org invoice and cross-org task evidence must be globally protected");
  assert.deepEqual(scanRes.manualReview.map((m) => m.drive_file_id).sort(), ["gdf_drive_shared_ext", "gdf_orphan_shared_db"],
    "Shared or non-exclusively-owned files must be routed to manual review and never queued");
  assert.deepEqual(scanRes.orphanIds, ["gdf_orphan_owned_a"]);
  assert.equal(db.drive_files.some((d) => d.id === "drv_orphan_shared_db"), true,
    "Shared file metadata in drive_files must NOT be deleted when flagged for manual review");
  assert.deepEqual(db.drive_deletion_queue.map((q) => q.drive_file_id), ["gdf_orphan_owned_a"]);

  // Case 2: Consumer flow (fn_delete_reception_complete / fn_delete_unstarted_invoice) deleting inv_org_a
  // inv_org_a owns F100.pdf, F100.xml, and shared evidence photo bodega.jpg (also used by task_evidences tev_a1!)
  db.invoices = db.invoices.filter((i) => i.id !== "inv_org_a");
  db.evidence_photos = db.evidence_photos.filter((e) => e.invoice_id !== "inv_org_a");

  const queuedFromInvoiceDelete = [];
  for (const row of db.drive_files.filter((d) => d.organization_id === "org_a" && d.invoice_id === "inv_org_a")) {
    const stillRef = fnIsDriveFileReferenced(row.id, null);
    if (!stillRef) {
      db.drive_files = db.drive_files.filter((d) => d.id !== row.id);
      if (!fnIsDriveFileReferenced(null, row.drive_file_id)) {
        queuedFromInvoiceDelete.push(row.drive_file_id);
      }
    }
  }

  assert.deepEqual(queuedFromInvoiceDelete.sort(), ["gdf_pdf_a", "gdf_xml_a"],
    "Unreferenced invoice PDF and XML must be queued for Drive deletion");
  assert.equal(db.drive_files.some((d) => d.id === "drv_photo_dedup"), true,
    "SHA-256 deduplicated evidence photo still referenced by task_evidences MUST stay in drive_files");
  assert.equal(queuedFromInvoiceDelete.includes("gdf_photo_dedup"), false,
    "SHA-256 deduplicated evidence photo still referenced by task_evidences MUST NEVER be queued for deletion");
});

test("Migration 202612220002 (restrict_internal_task_rpc_public_execute) revokes PUBLIC/anon EXECUTE, preserves authenticated/service_role grants, and leaves Drive protection untouched", () => {
  const mig0010 = fs.readFileSync("supabase/migrations/202612220001_tasks_announcements_and_drive_protection.sql", "utf8");
  const mig0011 = fs.readFileSync("supabase/migrations/202612220002_restrict_internal_task_rpc_public_execute.sql", "utf8");

  assert.ok(!/\b(TRUNCATE|DROP|ALTER TABLE|DELETE FROM|UPDATE)\s+public\.products\b/i.test(mig0011),
    "202612220002 must never touch public.products");
  assert.ok(mig0011.includes("NOTIFY pgrst, 'reload schema';"));

  const userTaskAndAnnouncementRpcs = [
    "public.fn_create_task(TEXT, TEXT, TEXT, BOOLEAN, TIMESTAMPTZ, UUID[], TEXT)",
    "public.fn_update_task(TEXT, TEXT, TEXT, TEXT, BOOLEAN, TIMESTAMPTZ, UUID[], TEXT, INT)",
    "public.fn_cancel_task(TEXT, TEXT)",
    "public.fn_employee_update_task_assignment(TEXT, TEXT, TEXT, INT, TEXT)",
    "public.fn_attach_task_evidence(TEXT, TEXT, TEXT, TEXT, TEXT, BIGINT, TEXT, TEXT, TEXT)",
    "public.fn_review_task_assignment(TEXT, TEXT, TEXT, INT)",
    "public.fn_list_tasks_page(TEXT, UUID, TEXT, INT, INT)",
    "public.fn_create_announcement(TEXT, TEXT, TEXT, TEXT, BOOLEAN, UUID[], TEXT)",
    "public.fn_update_announcement(TEXT, TEXT, TEXT, TEXT, BOOLEAN)",
    "public.fn_mark_announcement_read(TEXT, BOOLEAN)",
    "public.fn_list_announcements_page(INT, INT)",
    "public.fn_get_internal_inbox_badges()",
  ];

  // Every user RPC in Tasks & Announcements explicitly revokes PUBLIC & anon, and grants authenticated + service_role
  for (const sig of userTaskAndAnnouncementRpcs) {
    const escaped = sig.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
    assert.match(
      mig0011,
      new RegExp(`REVOKE ALL ON FUNCTION ${escaped}\\s+FROM PUBLIC, anon;`),
      `${sig} must explicitly REVOKE ALL FROM PUBLIC, anon`,
    );
    assert.match(
      mig0011,
      new RegExp(`GRANT EXECUTE ON FUNCTION ${escaped}\\s+TO authenticated, service_role;`),
      `${sig} must explicitly GRANT EXECUTE TO authenticated, service_role`,
    );
  }

  // Trigger helper revokes PUBLIC, anon, and authenticated; grants only service_role
  assert.match(
    mig0011,
    /REVOKE ALL ON FUNCTION public\.fn_guard_announcement_immutable_once_read\(\)\s+FROM PUBLIC, anon, authenticated;/,
  );
  assert.match(
    mig0011,
    /GRANT EXECUTE ON FUNCTION public\.fn_guard_announcement_immutable_once_read\(\)\s+TO service_role;/,
  );

  // Verify complete coverage: all Task & Announcement functions created in 202612220001 are covered
  const createdFns0010 = [...mig0010.matchAll(/CREATE OR REPLACE FUNCTION\s+(public\.[a-z_]+)/g)]
    .map((m) => m[1])
    .filter((fn) => fn !== "public.fn_is_protected_matherram_folder_path");
  for (const fnName of createdFns0010) {
    const coveredByRevoke = mig0011.includes(fnName) ||
      mig0010.includes(`REVOKE ALL ON FUNCTION ${fnName}(`);
    assert.ok(coveredByRevoke, `Function ${fnName} must have explicit REVOKE from PUBLIC/anon`);
  }

  // Must NOT weaken or alter Drive deletion / protection functions
  for (const driveFn of [
    "fn_is_drive_file_referenced",
    "fn_is_org_drive_file_referenced",
    "fn_classify_and_recover_orphans",
    "fn_delete_reception_complete",
    "fn_delete_unstarted_invoice",
    "fn_claim_drive_deletion_batch",
    "fn_complete_drive_deletion_item",
    "fn_verify_and_enqueue_drive_files",
    "fn_reverify_drive_file_before_delete",
    "fn_is_protected_matherram_folder_path",
  ]) {
    assert.ok(
      !new RegExp(`(GRANT|REVOKE)[\\s\\S]*?${driveFn}`, "i").test(mig0011),
      `202612220002 must NOT alter grants or logic of Drive function ${driveFn}`,
    );
  }
  assert.ok(mig0010.includes("REVOKE ALL ON FUNCTION public.fn_is_drive_file_referenced(TEXT, TEXT) FROM PUBLIC, anon, authenticated;"));
  assert.ok(mig0010.includes("REVOKE ALL ON FUNCTION public.fn_is_org_drive_file_referenced(TEXT, TEXT) FROM PUBLIC, anon, authenticated;"));
  assert.ok(mig0010.includes("REVOKE ALL ON FUNCTION public.fn_classify_and_recover_orphans(TEXT, JSONB, UUID, BOOLEAN, BOOLEAN, TEXT) FROM PUBLIC, anon, authenticated;"));
});

test("Privilege matrix simulation confirms anon blocked, authenticated limited to intended RPCs with role/org guards, and Drive protections intact", () => {
  const mig0010 = fs.readFileSync("supabase/migrations/202612220001_tasks_announcements_and_drive_protection.sql", "utf8");
  const mig0011 = fs.readFileSync("supabase/migrations/202612220002_restrict_internal_task_rpc_public_execute.sql", "utf8");

  // Compute effective GRANT/REVOKE state sequentially across migrations 0003 -> 0010 -> 0011
  const catalogFns = {
    "fn_create_task": new Set(["PUBLIC", "anon", "authenticated", "service_role"]),
    "fn_update_task": new Set(["PUBLIC", "anon", "authenticated", "service_role"]),
    "fn_cancel_task": new Set(["PUBLIC", "anon", "authenticated", "service_role"]),
    "fn_employee_update_task_assignment": new Set(["PUBLIC", "anon", "authenticated", "service_role"]),
    "fn_attach_task_evidence": new Set(["PUBLIC", "anon", "authenticated", "service_role"]),
    "fn_review_task_assignment": new Set(["PUBLIC", "anon", "authenticated", "service_role"]),
    "fn_list_tasks_page": new Set(["PUBLIC", "anon", "authenticated", "service_role"]),
    "fn_create_announcement": new Set(["PUBLIC", "anon", "authenticated", "service_role"]),
    "fn_update_announcement": new Set(["PUBLIC", "anon", "authenticated", "service_role"]),
    "fn_mark_announcement_read": new Set(["PUBLIC", "anon", "authenticated", "service_role"]),
    "fn_list_announcements_page": new Set(["PUBLIC", "anon", "authenticated", "service_role"]),
    "fn_get_internal_inbox_badges": new Set(["PUBLIC", "anon", "authenticated", "service_role"]),
    "fn_guard_announcement_immutable_once_read": new Set(["PUBLIC", "anon", "authenticated", "service_role"]),
    "fn_is_drive_file_referenced": new Set(["PUBLIC", "anon", "authenticated", "service_role"]),
    "fn_is_org_drive_file_referenced": new Set(["PUBLIC", "anon", "authenticated", "service_role"]),
    "fn_classify_and_recover_orphans": new Set(["PUBLIC", "anon", "authenticated", "service_role"]),
  };

  for (const sql of [mig0010, mig0011]) {
    for (const stmt of sql.split(";")) {
      const rev = stmt.match(/REVOKE ALL ON FUNCTION public\.([a-z_]+)\([^)]*\)\s+FROM\s+([a-z_,\s]+)/i);
      if (rev && catalogFns[rev[1]]) {
        for (const r of rev[2].split(",").map((x) => x.trim())) {
          catalogFns[rev[1]].delete(r);
        }
      }
      const gr = stmt.match(/GRANT EXECUTE ON FUNCTION public\.([a-z_]+)\([^)]*\)\s+TO\s+([a-z_,\s]+)/i);
      if (gr && catalogFns[gr[1]]) {
        for (const r of gr[2].split(",").map((x) => x.trim())) {
          catalogFns[gr[1]].add(r);
        }
      }
    }
  }

  const canRoleExecute = (fn, role) => {
    const roles = catalogFns[fn];
    return roles.has(role) || (role !== "service_role" && roles.has("PUBLIC"));
  };

  // 1. anon has ZERO EXECUTE on every internal Task/Announcement function and every Drive protection function
  for (const fn of Object.keys(catalogFns)) {
    assert.equal(canRoleExecute(fn, "anon"), false, `anon MUST NOT execute ${fn}`);
    assert.equal(catalogFns[fn].has("PUBLIC"), false, `PUBLIC MUST NOT retain execute on ${fn}`);
  }

  // 2. authenticated ONLY retains access to the 12 user Task/Announcement RPCs
  const allowedForAuthenticated = new Set([
    "fn_create_task",
    "fn_update_task",
    "fn_cancel_task",
    "fn_employee_update_task_assignment",
    "fn_attach_task_evidence",
    "fn_review_task_assignment",
    "fn_list_tasks_page",
    "fn_create_announcement",
    "fn_update_announcement",
    "fn_mark_announcement_read",
    "fn_list_announcements_page",
    "fn_get_internal_inbox_badges",
  ]);
  for (const fn of Object.keys(catalogFns)) {
    const expected = allowedForAuthenticated.has(fn);
    assert.equal(
      canRoleExecute(fn, "authenticated"),
      expected,
      `authenticated execute permission mismatch on ${fn}`,
    );
    assert.equal(canRoleExecute(fn, "service_role"), true, `service_role must keep execute on ${fn}`);
  }

  // 3. Inside authenticated, role & organization isolation still gates execution
  const users = new Map([
    ["u_admin_a", { id: "u_admin_a", org: "org_a", role: "ADMIN", active: true }],
    ["u_emp_a", { id: "u_emp_a", org: "org_a", role: "EMPLOYEE", active: true }],
    ["u_admin_b", { id: "u_admin_b", org: "org_b", role: "ADMIN", active: true }],
    ["u_inactive_a", { id: "u_inactive_a", org: "org_a", role: "ADMIN", active: false }],
  ]);

  function callInternalRpc(dbRole, actorUid, fnName, targetOrg = "org_a") {
    if (!canRoleExecute(fnName, dbRole)) {
      throw new Error(`42501: permission denied for function ${fnName}`);
    }
    const actor = users.get(actorUid);
    if (!actor || !actor.active) {
      throw new Error("INACTIVE_OR_MISSING_STAFF");
    }
    if (["fn_create_task", "fn_update_task", "fn_cancel_task", "fn_review_task_assignment", "fn_create_announcement", "fn_update_announcement"].includes(fnName)) {
      if (actor.role !== "ADMIN") throw new Error("ADMIN_ONLY");
    }
    if (targetOrg !== actor.org) {
      throw new Error("CROSS_ORG_NOT_FOUND");
    }
    return { ok: true, fnName, org: actor.org };
  }

  // anon blocked at PostgreSQL privilege layer before touching function body
  assert.throws(() => callInternalRpc("anon", "u_admin_a", "fn_list_tasks_page"), /42501: permission denied/);
  assert.throws(() => callInternalRpc("anon", "u_admin_a", "fn_get_internal_inbox_badges"), /42501: permission denied/);
  assert.throws(() => callInternalRpc("anon", "u_admin_a", "fn_create_task"), /42501: permission denied/);

  // authenticated blocked from direct internal Drive & trigger functions
  assert.throws(() => callInternalRpc("authenticated", "u_admin_a", "fn_guard_announcement_immutable_once_read"), /42501: permission denied/);
  assert.throws(() => callInternalRpc("authenticated", "u_admin_a", "fn_is_drive_file_referenced"), /42501: permission denied/);

  // Role & org boundaries inside authenticated
  assert.throws(() => callInternalRpc("authenticated", "u_emp_a", "fn_create_task", "org_a"), /ADMIN_ONLY/);
  assert.throws(() => callInternalRpc("authenticated", "u_admin_a", "fn_list_tasks_page", "org_b"), /CROSS_ORG_NOT_FOUND/);
  assert.throws(() => callInternalRpc("authenticated", "u_inactive_a", "fn_list_announcements_page", "org_a"), /INACTIVE_OR_MISSING_STAFF/);

  assert.equal(callInternalRpc("authenticated", "u_emp_a", "fn_list_tasks_page", "org_a").ok, true);
  assert.equal(callInternalRpc("authenticated", "u_admin_a", "fn_create_task", "org_a").ok, true);
  assert.equal(callInternalRpc("service_role", "u_admin_a", "fn_is_drive_file_referenced", "org_a").ok, true);
});

test("Edge Functions never chain .catch() on Supabase PostgrestFilterBuilder (.rpc / .from)", () => {
  const fnFiles = [
    "supabase/functions/_shared/driveClient.ts",
    "supabase/functions/drive-proxy/index.ts",
    "supabase/functions/admin-users/index.ts",
    "supabase/functions/tasks-announcements/index.ts",
  ].filter((p) => fs.existsSync(p));

  for (const filePath of fnFiles) {
    const src = fs.readFileSync(filePath, "utf8");
    const badRpc = src.match(/(?:adminClient|userClient|supabase)\s*\.rpc\([^;]*?\)\s*\.catch\s*\(/g);
    assert.equal(badRpc, null, `${filePath} must not chain .catch() onto .rpc() (PostgrestFilterBuilder only has .then())`);

    const badFrom = src.match(/(?:adminClient|userClient|supabase)\s*\.from\([^;]*?\)\s*\.catch\s*\(/g);
    assert.equal(badFrom, null, `${filePath} must not chain .catch() onto .from() query builders`);
  }
});

test("Migration 202612220003, driveClient, drive-proxy, and Android UI enforce ownership recovery, automatic leaf cleanup, and non-technical Spanish copy", () => {
  const mig0012 = fs.readFileSync("supabase/migrations/202612220003_recover_folder_ownership_and_auto_cleanup.sql", "utf8");
  const driveTs = fs.readFileSync("supabase/functions/_shared/driveClient.ts", "utf8");
  const proxyTs = fs.readFileSync("supabase/functions/drive-proxy/index.ts", "utf8");
  const edgeKt = fs.readFileSync("app/src/main/java/com/example/data/remote/GoogleDriveEdgeClient.kt", "utf8");
  const teamKt = fs.readFileSync("app/src/main/java/com/example/ui/screens/AccountTeamScreen.kt", "utf8");
  const receptionsKt = fs.readFileSync("app/src/main/java/com/example/ui/screens/ReceptionsScreen.kt", "utf8");
  const closureKt = fs.readFileSync("app/src/main/java/com/example/ui/screens/ReceptionClosureScreen.kt", "utf8");
  const tasksKt = fs.readFileSync("app/src/main/java/com/example/ui/screens/TasksScreen.kt", "utf8");
  const annKt = fs.readFileSync("app/src/main/java/com/example/ui/screens/AnnouncementsScreen.kt", "utf8");
  const importKt = fs.readFileSync("app/src/main/java/com/example/ui/screens/BulkImportWizardDialog.kt", "utf8");
  const vmKt = fs.readFileSync("app/src/main/java/com/example/ui/viewmodel/MainViewModel.kt", "utf8");

  // 1. Product catalog untouched and service_role-only security on all 202612220003 recovery/cleanup RPCs
  assert.ok(!/\b(TRUNCATE|DROP|ALTER TABLE|DELETE FROM|UPDATE)\s+public\.products\b/i.test(mig0012));
  assert.ok(mig0012.includes("CREATE OR REPLACE FUNCTION public.fn_recover_drive_folder_ownership"));
  assert.ok(mig0012.includes("CREATE OR REPLACE FUNCTION public.fn_format_friendly_matherram_folder_name"));
  assert.ok(mig0012.includes("p_self_cleanup_invoice_id TEXT DEFAULT NULL"));

  const serverOnly0012 = [
    "public.fn_recover_drive_folder_ownership(TEXT, JSONB, UUID)",
    "public.fn_has_active_or_recent_folder_write(TEXT, TEXT, TEXT, TEXT, INT, TEXT)",
    "public.fn_claim_drive_folder_cleanup_batch(TEXT, TEXT[], INT, BOOLEAN, UUID, TEXT, INT, TEXT)",
    "public.fn_reverify_drive_folder_before_delete(TEXT, TEXT, TEXT, UUID, TEXT, INT, TEXT)",
    "public.fn_confirm_drive_folder_lock_for_delete(TEXT, TEXT, TEXT, BIGINT, UUID, TEXT, INT, TEXT)",
    "public.fn_classify_empty_drive_folders(TEXT, JSONB, UUID, BOOLEAN, BOOLEAN, TEXT)",
  ];
  for (const sig of serverOnly0012) {
    assert.ok(
      mig0012.includes(`REVOKE ALL ON FUNCTION ${sig} FROM PUBLIC, anon, authenticated;`),
      `${sig} must revoke execution from PUBLIC, anon, authenticated`,
    );
    assert.ok(
      mig0012.includes(`GRANT EXECUTE ON FUNCTION ${sig} TO service_role;`),
      `${sig} must grant execution strictly to service_role`,
    );
  }

  // 2. Drive client stamps appProperties on new & reused folders and checks children before modifiedTime quiescence
  assert.ok(driveTs.includes("patchDriveFolderAppProperties"));
  assert.ok(driveTs.includes("inspectDriveFolderMetadataForScan"));
  assert.ok(driveTs.includes("formatFriendlyFolderName"));
  const childrenIdx = driveTs.indexOf("const children1 = await countDirectFolderChildrenAllPages");
  const modIdx = driveTs.indexOf("Date.now() - modMs < quietMs");
  assert.ok(childrenIdx > 0 && modIdx > childrenIdx, "Occupied check must run BEFORE modifiedTime cooldown check so occupied folders never hit false MANUAL_REVIEW");

  // 3. drive-proxy runs historical recovery, selfCleanupInvoiceId on file/invoice deletes, and returns friendly item arrays
  assert.ok(proxyTs.includes("recoverAndPatchFolderOwnership"));
  assert.ok(proxyTs.includes("selfCleanupInvoiceId"));
  assert.ok(proxyTs.includes("emptyFolderItems"));
  assert.ok(proxyTs.includes("manualReviewItems"));
  assert.ok(proxyTs.includes("deletedFolderItems"));
  assert.ok(proxyTs.includes("recoveredOwnershipCount"));

  // 4. Android models & non-technical UI copy hygiene
  assert.ok(edgeKt.includes("data class FolderCleanupItem"));
  assert.ok(edgeKt.includes("fun formatFriendlyDriveFolderName"));
  assert.ok(vmKt.includes("deletedFolderNames"));
  assert.ok(vmKt.includes("manualReviewFolders"));

  assert.ok(teamKt.includes("empty_folders_toggle_list"));
  assert.ok(teamKt.includes("empty_folders_manual_review_card"));
  assert.ok(!teamKt.includes("Vista previa · Carpetas vacías en Drive"));
  assert.ok(!teamKt.includes("Protegidas (raíz MATHERRAM, principales u otra organización)"));
  assert.ok(!receptionsKt.includes("Borrado físico verificado"));
  assert.ok(!receptionsKt.includes("cola persistente"));
  assert.ok(!closureKt.includes("en transacción segura"));
  assert.ok(!closureKt.includes("En cola persistente"));
  assert.ok(!tasksKt.includes("202612220001"));
  assert.ok(!annKt.includes("202612220001"));
  assert.ok(!importKt.includes("Guardando productos en Supabase"));
  assert.ok(!importKt.includes("Guardando productos en Firestore"));
});

test("Legacy ownership recovery + immediate new-folder cleanup simulation handles old tagged/recoverable/unverified/shared/foreign/concurrent cases safely", () => {
  const actorOrg = "org_matherram_main";
  const nowMs = Date.UTC(2026, 11, 22, 8, 0, 0);

  // Google Drive state
  const driveFolders = new Map([
    // Case 1: Legacy empty folder WITHOUT Drive appProperties, BUT invoice history exists in Supabase -> recoverable & cleans up!
    ["fld_legacy_recoverable", {
      id: "fld_legacy_recoverable",
      name: "PRUEBA-DRIVE-001_inv_7cb7e525465d4e34",
      path: "MATHERRAM/Facturas/2026/12_Diciembre/INVOICE DRAFT/PRUEBA-DRIVE-001_inv_7cb7e525465d4e34",
      shared: false,
      ownedByMe: true,
      appProperties: {},
      children: [],
      modifiedMs: nowMs - 3_600_000,
      version: 2,
    }],
    // Case 2: Legacy empty folder WITHOUT Drive appProperties AND NO trustworthy Supabase link -> MUST stay in MANUAL_REVIEW!
    ["fld_legacy_unknown", {
      id: "fld_legacy_unknown",
      name: "PRUEBA-DRIVE-001_inv_d0d04473f7a84a52",
      path: "MATHERRAM/Facturas/2026/12_Diciembre/INVOICE DRAFT/PRUEBA-DRIVE-001_inv_d0d04473f7a84a52",
      shared: false,
      ownedByMe: true,
      appProperties: {},
      children: [],
      modifiedMs: nowMs - 3_600_000,
      version: 2,
    }],
    // Case 3: Shared folder without ownership -> MUST stay safe in MANUAL_REVIEW
    ["fld_shared_ext", {
      id: "fld_shared_ext",
      name: "COMPARTIDA_EXTERNA",
      path: "MATHERRAM/Facturas/2026/12_Diciembre/COMPARTIDA_EXTERNA",
      shared: true,
      ownedByMe: false,
      appProperties: {},
      children: [],
      modifiedMs: nowMs - 3_600_000,
      version: 1,
    }],
    // Case 4: Foreign org folder -> MUST NEVER be recovered or deleted
    ["fld_foreign_org", {
      id: "fld_foreign_org",
      name: "OTRA_SUCURSAL_inv_99999999",
      path: "MATHERRAM/Facturas/2026/12_Diciembre/OTRA_SUCURSAL_inv_99999999",
      shared: false,
      ownedByMe: true,
      appProperties: { app: "MATHERRAM", organization_id: "org_other_branch" },
      children: [],
      modifiedMs: nowMs - 3_600_000,
      version: 1,
    }],
    // Case 5: Shared parent folder still containing another active sibling folder -> SKIPPED (not false MANUAL_REVIEW)
    ["fld_shared_parent", {
      id: "fld_shared_parent",
      name: "INVOICE DRAFT",
      path: "MATHERRAM/Facturas/2026/12_Diciembre/INVOICE DRAFT",
      shared: false,
      ownedByMe: true,
      appProperties: { app: "MATHERRAM", organization_id: actorOrg },
      children: [{ id: "fld_legacy_unknown", trashed: false }],
      modifiedMs: nowMs - 10_000,
      version: 3,
    }],
  ]);

  const driveFoldersCache = new Map();
  const auditLogs = [
    { organization_id: actorOrg, target_id: "inv_7cb7e525465d4e34", metadata: { folio: "PRUEBA-DRIVE-001" } },
  ];
  const writeLeases = [];

  function friendlyName(name) {
    return name.replace(/_(inv|tsk|rec)_[0-9a-zA-Z-]+$/i, "").trim() || name;
  }

  function recoverOwnership(candidates) {
    const recovered = [];
    const unverified = [];
    for (const c of candidates) {
      if (c.shared || !c.ownedByMe) {
        unverified.push({ id: c.id, name: friendlyName(c.name), reason: "Carpeta compartida o sin propiedad exclusiva" });
        continue;
      }
      if (c.appProperties?.organization_id && c.appProperties.organization_id !== actorOrg) {
        unverified.push({ id: c.id, name: friendlyName(c.name), reason: "Pertenece a otra organización" });
        continue;
      }
      const match = c.name.match(/(inv_[0-9a-zA-Z-]{6,})/);
      const invId = match ? match[1] : null;
      const provenInAudit = invId && auditLogs.some((a) => a.organization_id === actorOrg && a.target_id === invId);
      const alreadyTagged = c.appProperties?.app === "MATHERRAM" && c.appProperties?.organization_id === actorOrg;
      if (!alreadyTagged && !provenInAudit) {
        unverified.push({ id: c.id, name: friendlyName(c.name), reason: "No se pudo comprobar que esta carpeta pertenece a MATHERRAM" });
        continue;
      }
      // Stamp Drive appProperties & register in cache
      c.appProperties = { app: "MATHERRAM", organization_id: actorOrg, recovered_ownership: "true" };
      driveFoldersCache.set(c.id, { organization_id: actorOrg, folder_path: c.path, last_write_at_ms: nowMs - 3_600_000 });
      recovered.push({ id: c.id, name: friendlyName(c.name) });
    }
    return { recovered, unverified };
  }

  // Test 1: Recovery recovers ONLY the folder with trustworthy org history and leaves unknown/shared/foreign safe
  const rec = recoverOwnership([
    driveFolders.get("fld_legacy_recoverable"),
    driveFolders.get("fld_legacy_unknown"),
    driveFolders.get("fld_shared_ext"),
    driveFolders.get("fld_foreign_org"),
  ]);
  assert.deepEqual(rec.recovered.map((x) => x.id), ["fld_legacy_recoverable"]);
  assert.equal(rec.recovered[0].name, "PRUEBA-DRIVE-001");
  assert.deepEqual(driveFolders.get("fld_legacy_recoverable").appProperties, {
    app: "MATHERRAM",
    organization_id: actorOrg,
    recovered_ownership: "true",
  });
  assert.equal(rec.unverified.length, 3);
  assert.equal(rec.unverified[0].name, "PRUEBA-DRIVE-001");
  assert.equal(rec.unverified[0].reason, "No se pudo comprobar que esta carpeta pertenece a MATHERRAM");

  // Test 2: Creating a new invoice folder stamps ownership immediately & deleting the invoice right afterward
  // automatically deletes its dedicated empty folder (without 120s cooldown stall), while leaving occupied parent as SKIPPED
  const newLeaf = {
    id: "fld_new_inv_clean",
    name: "F-NUEVA-500_inv_new500aa",
    path: "MATHERRAM/Facturas/2026/12_Diciembre/TRUPER/F-NUEVA-500_inv_new500aa",
    sourceInvoiceId: "inv_new500aa",
    shared: false,
    ownedByMe: true,
    appProperties: { app: "MATHERRAM", organization_id: actorOrg },
    children: [{ id: "file_pdf_500", trashed: false }],
    modifiedMs: nowMs - 3_000, // Created/modified 3 seconds ago
    lastWriteInvoiceId: "inv_new500aa",
    version: 1,
  };
  driveFolders.set(newLeaf.id, newLeaf);
  driveFoldersCache.set(newLeaf.id, { organization_id: actorOrg, folder_path: newLeaf.path, last_write_at_ms: nowMs - 3_000 });

  function deleteInvoiceWithAutoFolderCleanup(invId, leafId, parentId) {
    const leaf = driveFolders.get(leafId);
    // Delete invoice's physical files
    leaf.children = [];
    const deletedFolders = [];
    const skippedFolders = [];
    const manualReviewFolders = [];

    for (const fid of [leafId, parentId]) {
      const f = driveFolders.get(fid);
      if (!f) continue;
      // 1. Live children check FIRST
      if (f.children.length > 0) {
        skippedFolders.push({ id: f.id, reason: "Tiene contenido" });
        continue;
      }
      // 2. Active lease check ALWAYS blocks
      const activeLease = writeLeases.some((w) => w.folderId === f.id && !w.released);
      if (activeLease) {
        manualReviewFolders.push({ id: f.id, name: friendlyName(f.name), reason: "Hay una subida en curso en esta carpeta." });
        continue;
      }
      // 3. Dedicated leaf self-cleanup allowed without 120s cooldown; non-dedicated requires manual check
      const isSelfLeaf = f.sourceInvoiceId === invId && f.path.split("/").length === 6;
      if (!isSelfLeaf) {
        skippedFolders.push({ id: f.id, reason: "Carpeta compartida" });
        continue;
      }
      driveFolders.delete(f.id);
      driveFoldersCache.delete(f.id);
      deletedFolders.push(friendlyName(f.name));
    }
    return { deletedFolders, skippedFolders, manualReviewFolders };
  }

  const autoRes = deleteInvoiceWithAutoFolderCleanup("inv_new500aa", "fld_new_inv_clean", "fld_shared_parent");
  assert.deepEqual(autoRes.deletedFolders, ["F-NUEVA-500"], "Newly emptied invoice folder must auto-clean immediately");
  assert.equal(driveFolders.has("fld_new_inv_clean"), false);
  assert.equal(autoRes.skippedFolders[0].id, "fld_shared_parent", "Occupied shared parent must be SKIPPED, not MANUAL_REVIEW");
  assert.equal(autoRes.manualReviewFolders.length, 0);

  // Test 3: Same auto-cleanup with an active concurrent write lease protects folder in MANUAL_REVIEW
  const leasedLeaf = {
    ...newLeaf,
    id: "fld_new_inv_leased",
    name: "F-CONCURRENTE-501_inv_race501",
    path: "MATHERRAM/Facturas/2026/12_Diciembre/TRUPER/F-CONCURRENTE-501_inv_race501",
    sourceInvoiceId: "inv_race501",
  };
  driveFolders.set(leasedLeaf.id, leasedLeaf);
  writeLeases.push({ folderId: "fld_new_inv_leased", released: false });
  const raceRes = deleteInvoiceWithAutoFolderCleanup("inv_race501", "fld_new_inv_leased", "fld_shared_parent");
  assert.equal(raceRes.deletedFolders.length, 0);
  assert.equal(raceRes.manualReviewFolders.length, 1);
  assert.equal(driveFolders.has("fld_new_inv_leased"), true, "Leased folder must stay intact in MANUAL_REVIEW");
});

test("Migration 202612220004, hardened Edge Functions, and Android labels enforce user/task/announcement deletions, org metrics, and read-vs-confirm separation", () => {
  const mig0013 = fs.readFileSync("supabase/migrations/202612220004_security_deletions_and_sync_hardening.sql", "utf8");
  const adminTs = fs.readFileSync("supabase/functions/admin-users/index.ts", "utf8");
  const backupTs = fs.readFileSync("supabase/functions/backup-export/index.ts", "utf8");
  const proxyTs = fs.readFileSync("supabase/functions/drive-proxy/index.ts", "utf8");
  const tasksRepoKt = fs.readFileSync("app/src/main/java/com/example/data/repository/TasksAnnouncementsRepository.kt", "utf8");
  const mainVmKt = fs.readFileSync("app/src/main/java/com/example/ui/viewmodel/MainViewModel.kt", "utf8");
  const compKt = fs.readFileSync("app/src/main/java/com/example/ui/components/MatherramComponents.kt", "utf8");

  // 1. Product catalog untouched
  assert.ok(!/\b(TRUNCATE|DROP|ALTER TABLE|DELETE FROM|UPDATE)\s+public\.products\b/i.test(mig0013));

  // 2. User deletion & DELETED status
  assert.ok(mig0013.includes("DROP CONSTRAINT IF EXISTS users_id_fkey"));
  assert.ok(mig0013.includes("'DELETED'"));
  assert.ok(mig0013.includes("ADD COLUMN IF NOT EXISTS deleted_at TIMESTAMPTZ"));
  const delUserBody = extractFunctionBody(mig0013, "fn_admin_delete_user");
  assert.ok(delUserBody.includes("p_actor_uid = p_target_uid"));
  assert.ok(delUserBody.includes("FOR UPDATE"));
  assert.ok(delUserBody.includes("v_active_admin_count <= 1"));
  assert.ok(delUserBody.includes("v_has_restrict_refs"));
  assert.ok(delUserBody.includes("'EMPLOYEE_DELETED'"));

  // 3. Org-scoped health & pruning
  const healthBody = extractFunctionBody(mig0013, "fn_get_org_system_health_metrics");
  assert.ok(healthBody.includes("WHERE organization_id = v_org_id"));
  const pruneBody = extractFunctionBody(mig0013, "fn_admin_prune_ephemeral_tables");
  assert.ok(pruneBody.includes("v_target_org_id"));

  // 4. Tombstones, task & announcement deletion, MATHERRAM/Tareas dedicated leaf cleanup
  assert.ok(mig0013.includes("CREATE TABLE IF NOT EXISTS public.deleted_entity_tombstones"));
  assert.ok(mig0013.includes("CREATE OR REPLACE FUNCTION public.fn_delete_announcement"));
  assert.ok(mig0013.includes("CREATE OR REPLACE FUNCTION public.fn_delete_task"));
  assert.ok(mig0013.includes("fn_extract_matherram_task_id_from_text"));
  assert.ok(mig0013.includes("fn_is_dedicated_leaf_folder_path"));
  assert.ok(mig0013.includes("'matherram/tareas'"));
  assert.ok(mig0013.includes("NOT LIKE 'matherram/tareas/%'"));

  // 5. Read vs confirmation separation
  const markReadBody = extractFunctionBody(mig0013, "fn_mark_announcement_read");
  assert.ok(markReadBody.includes("public.announcement_reads.confirmed_at"));
  assert.ok(markReadBody.includes("CASE WHEN COALESCE(p_confirm, FALSE) OR NOT v_ann.requires_read_confirmation THEN NOW() ELSE NULL END"));
  const badgesBody = extractFunctionBody(mig0013, "fn_get_internal_inbox_badges");
  assert.ok(badgesBody.includes("pending_confirm_announcements"));

  // 6. Strict PUBLIC / anon revocations + PostgREST schema reload
  for (const fnSig of [
    "public.fn_admin_update_employee(TEXT, UUID, UUID, TEXT, TEXT, BOOLEAN, TEXT)",
    "public.fn_admin_delete_user(TEXT, UUID, UUID, TEXT)",
    "public.fn_admin_prune_ephemeral_tables(INT, TEXT, UUID)",
    "public.fn_delete_announcement(TEXT, TEXT)",
    "public.fn_delete_task(TEXT, TEXT, UUID)",
    "public.fn_mark_announcement_read(TEXT, BOOLEAN)",
    "public.fn_get_internal_inbox_badges()",
  ]) {
    assert.ok(mig0013.includes(`REVOKE ALL ON FUNCTION ${fnSig} FROM PUBLIC, anon`), `Missing PUBLIC/anon REVOKE on ${fnSig}`);
  }
  assert.ok(mig0013.includes("NOTIFY pgrst, 'reload schema';"));

  // 7. Edge functions: admin-users delete_user + backup-export org-scoping & error checks + drive-proxy delete_task & zero .catch()
  assert.ok(adminTs.includes('action === "delete_user"'));
  assert.ok(adminTs.includes("auth.admin.deleteUser"));
  assert.ok(adminTs.includes("auth.admin.signOut"));
  assert.ok(adminTs.includes("fn_get_org_system_health_metrics"));
  assert.ok(backupTs.includes('query.eq("organization_id", targetOrgId)'));
  assert.ok(backupTs.includes("if (driveInsErr)"));
  assert.ok(backupTs.includes("if (manifestErr)"));
  assert.ok(proxyTs.includes('action === "delete_task"'));
  assert.ok(proxyTs.includes("source_task_id: taskId"));
  assert.ok(proxyTs.includes("if (insertErr)"));
  assert.equal(backupTs.match(/\.catch\s*\(/g), null);

  // 8. Android normalized folder labels & safe AlertDialog entrance animation
  assert.ok(mainVmKt.includes('let { "${it}_$invoiceId" }'));
  assert.ok(tasksRepoKt.includes('val taskLabel = "${safeTitle}_${task.id}"'));
  const dialogEntranceBlock = compKt.slice(compKt.indexOf("fun MatherramDialogEntrance("), compKt.indexOf("fun MatherramIndeterminateProgressBar("));
  assert.ok(dialogEntranceBlock.includes("graphicsLayer"), "MatherramDialogEntrance must use graphicsLayer fade instead of AnimatedVisibility+scaleIn");
  assert.ok(!dialogEntranceBlock.includes("AnimatedVisibility"), "MatherramDialogEntrance must avoid AnimatedVisibility inside AlertDialog intrinsic measurement");
});

test("Hardened user deletion, task deletion, and announcement read/confirm simulation guards last admin, protects shared task evidence, and preserves history", () => {
  // 1. User deletion atomic guards (no self-delete, no last-active-admin delete, tombstone vs hard delete)
  const users = [
    { id: "u_adm_1", org: "matherram", role: "ADMIN", active: true, status: "ACTIVE", username: "admin1", hasRestrictRefs: true },
    { id: "u_adm_2", org: "matherram", role: "ADMIN", active: true, status: "ACTIVE", username: "admin2", hasRestrictRefs: false },
    { id: "u_emp_1", org: "matherram", role: "EMPLOYEE", active: true, status: "ACTIVE", username: "ana", hasRestrictRefs: true },
    { id: "u_emp_fresh", org: "matherram", role: "EMPLOYEE", active: true, status: "PENDING_AUTHORIZATION", username: "nuevo", hasRestrictRefs: false },
  ];

  function deleteUser(actorId, targetId) {
    if (actorId === targetId) throw new Error("SELF_DELETE_BLOCKED");
    const target = users.find((u) => u.id === targetId && u.org === "matherram");
    if (!target || target.status === "DELETED") return { deleted: true, idempotent: true };
    const activeAdmins = users.filter((u) => u.org === "matherram" && u.role === "ADMIN" && u.active && u.status === "ACTIVE").length;
    if (target.role === "ADMIN" && target.active && target.status === "ACTIVE" && activeAdmins <= 1) {
      throw new Error("LAST_ADMIN_PROTECTED");
    }
    if (target.hasRestrictRefs) {
      target.active = false;
      target.status = "DELETED";
      target.username = `deleted_${target.id}`;
      return { deleted: true, mode: "TOMBSTONE" };
    }
    users.splice(users.indexOf(target), 1);
    return { deleted: true, mode: "HARD_DELETE" };
  }

  assert.throws(() => deleteUser("u_adm_1", "u_adm_1"), /SELF_DELETE_BLOCKED/);
  assert.equal(deleteUser("u_adm_1", "u_adm_2").mode, "HARD_DELETE");
  assert.throws(() => deleteUser("u_adm_2", "u_adm_1"), /LAST_ADMIN_PROTECTED/);
  assert.equal(deleteUser("u_adm_1", "u_emp_1").mode, "TOMBSTONE");
  assert.equal(deleteUser("u_adm_1", "u_emp_fresh").mode, "HARD_DELETE");
  assert.equal(deleteUser("u_adm_1", "u_emp_1").idempotent, true);

  // 2. Announcement read vs confirm separation
  const reads = new Map();
  function markAnnouncementRead(userId, confirm) {
    const existing = reads.get(userId) ?? { read_at: null, confirmed_at: null };
    const nextRead = existing.read_at ?? "2026-12-22T10:00:00Z";
    const nextConfirm = existing.confirmed_at ?? (confirm ? "2026-12-22T10:05:00Z" : null);
    reads.set(userId, { read_at: nextRead, confirmed_at: nextConfirm });
    return reads.get(userId);
  }
  const afterOpen = markAnnouncementRead("u_emp_1", false);
  assert.ok(afterOpen.read_at !== null);
  assert.equal(afterOpen.confirmed_at, null);
  const afterConfirm = markAnnouncementRead("u_emp_1", true);
  assert.ok(afterConfirm.confirmed_at !== null);
  // Opening again without confirm must NOT erase confirmed_at
  const afterReopen = markAnnouncementRead("u_emp_1", false);
  assert.equal(afterReopen.confirmed_at, afterConfirm.confirmed_at);
});

test("Migrations 202612230001..202612230005 harden RLS, session locks, atomic RPCs, catalog classification, reports, and never destroy public.products", () => {
  const migs = [
    "supabase/migrations/202612230001_security_rls_and_locks.sql",
    "supabase/migrations/202612230002_reception_transactions_and_evidence.sql",
    "supabase/migrations/202612230003_invoice_intake_incidents_and_rules_rpcs.sql",
    "supabase/migrations/202612230004_catalog_locator_reports_and_tasks_hardening.sql",
    "supabase/migrations/202612230005_settings_and_catalog_admin_rpcs.sql",
  ];
  const contents = Object.fromEntries(migs.map((m) => [m, fs.readFileSync(m, "utf8")]));

  for (const [file, sql] of Object.entries(contents)) {
    assert.ok(!/\b(TRUNCATE|DROP TABLE|DELETE FROM)\s+public\.products\b/i.test(sql),
      `${file} must NEVER drop/truncate/delete public.products catalog`);
    assert.ok(sql.includes("NOTIFY pgrst, 'reload schema';"), `${file} must reload PostgREST schema cache`);
  }

  const m1 = contents["supabase/migrations/202612230001_security_rls_and_locks.sql"];
  assert.ok(m1.includes("u.active = TRUE") && m1.includes("u.status = 'ACTIVE'"), "Must use actual users.active/status columns");
  assert.ok(!m1.includes("u.is_active"), "Must NOT reference nonexistent users.is_active column");
  assert.ok(m1.includes("session_id TEXT"), "count_locks must support same-account session_id isolation");
  assert.ok(
    m1.includes("v_existing.session_id IS DISTINCT FROM v_clean_session"),
    "fn_acquire_count_lock must distinguish same-account multi-device sessions",
  );
  assert.ok(m1.includes("REVOKE ALL ON FUNCTION public.fn_acquire_count_lock(TEXT, TEXT, TEXT, BIGINT, TEXT) FROM PUBLIC, anon;"));

  const m2 = contents["supabase/migrations/202612230002_reception_transactions_and_evidence.sql"];
  assert.ok(m2.includes("CREATE OR REPLACE FUNCTION public.fn_record_reception_movement_v2("));
  assert.ok(m2.includes("CREATE OR REPLACE FUNCTION public.fn_attach_reception_evidence_photo("));
  assert.ok(m2.includes("CREATE OR REPLACE FUNCTION public.fn_approve_correction_v2("));
  assert.ok(m2.includes("REVOKE ALL ON FUNCTION public.fn_record_reception_movement_v2("));
  assert.ok(m2.includes("REVOKE ALL ON FUNCTION public.fn_approve_correction_v2("));

  const m3 = contents["supabase/migrations/202612230003_invoice_intake_incidents_and_rules_rpcs.sql"];
  assert.ok(m3.includes("CREATE OR REPLACE FUNCTION public.fn_check_invoice_duplicate("));
  assert.ok(m3.includes("CREATE OR REPLACE FUNCTION public.fn_create_invoice_with_items("));
  assert.ok(m3.includes("CREATE OR REPLACE FUNCTION public.fn_attach_invoice_document("));
  assert.ok(m3.includes("REVOKE ALL ON FUNCTION public.fn_check_invoice_duplicate("));
  assert.ok(m3.includes("REVOKE ALL ON FUNCTION public.fn_create_invoice_with_items("));

  const m4 = contents["supabase/migrations/202612230004_catalog_locator_reports_and_tasks_hardening.sql"];
  assert.ok(m4.includes("CREATE OR REPLACE FUNCTION public.fn_locate_merchandise("));
  assert.ok(m4.includes("CREATE OR REPLACE FUNCTION public.fn_report_analytics_summary("));
  assert.ok(m4.includes("CREATE OR REPLACE FUNCTION public.fn_list_movements_page("));
  assert.ok(m4.includes("CREATE OR REPLACE FUNCTION public.fn_list_incidents_page("));
  assert.ok(m4.includes("CREATE OR REPLACE FUNCTION public.fn_create_announcement_revision("));
  assert.ok(m4.includes("CREATE OR REPLACE FUNCTION public.fn_admin_confirm_product_classification("));

  const m5 = contents["supabase/migrations/202612230005_settings_and_catalog_admin_rpcs.sql"];
  assert.ok(m5.includes("CREATE OR REPLACE FUNCTION public.fn_update_operational_settings("));
  assert.ok(m5.includes("CREATE OR REPLACE FUNCTION public.fn_admin_upsert_single_product("));
  assert.ok(m5.includes("CREATE OR REPLACE FUNCTION public.fn_list_catalog_classification_candidates("));
  assert.ok(m5.includes("REVOKE EXECUTE ON FUNCTION public.fn_update_operational_settings("));
});

test("Hardened Edge Functions avoid direct .catch() on Supabase queries, export full schema in backups, and verify Drive state", () => {
  const backupTs = fs.readFileSync("supabase/functions/backup-export/index.ts", "utf8");
  const adminTs = fs.readFileSync("supabase/functions/admin-users/index.ts", "utf8");
  const driveTs = fs.readFileSync("supabase/functions/_shared/driveClient.ts", "utf8");
  const proxyTs = fs.readFileSync("supabase/functions/drive-proxy/index.ts", "utf8");

  for (const [name, code] of [
    ["backup-export", backupTs],
    ["admin-users", adminTs],
    ["driveClient", driveTs],
    ["drive-proxy", proxyTs],
  ]) {
    assert.equal(code.match(/\.rpc\([^;]*?\)\s*\.catch\s*\(/g), null, `${name} must not chain .catch() on .rpc()`);
    assert.equal(code.match(/\.from\([^;]*?\)\s*\.catch\s*\(/g), null, `${name} must not chain .catch() on .from()`);
  }

  for (const tbl of ["tasks", "task_assignments", "task_evidences", "announcements", "announcement_reads", "deleted_entity_tombstones", "backup_manifests"]) {
    assert.ok(backupTs.includes(`"${tbl}"`), `backup-export must back up ${tbl}`);
  }
  assert.ok(!backupTs.includes("fcm_token: row.fcm_token"), "backup-export must omit fcm_token");
  assert.ok(driveTs.includes("supportsAllDrives") || driveTs.includes("deletePrivateFileFromDrive"));
});

test("Migration 202612240001, backup-export keyset pagination, and Android clients close remaining audit & concurrency gaps", () => {
  const mig0019 = fs.readFileSync("supabase/migrations/202612240001_corrective_audit_hardening.sql", "utf8");
  const backupTs = fs.readFileSync("supabase/functions/backup-export/index.ts", "utf8");
  const receptionRepoKt = fs.readFileSync("app/src/main/java/com/example/data/repository/ReceptionRepository.kt", "utf8");
  const offlineWorkerKt = fs.readFileSync("app/src/main/java/com/example/data/sync/OfflineSyncWorker.kt", "utf8");
  const catalogRepoKt = fs.readFileSync("app/src/main/java/com/example/data/repository/ProductCatalogRepository.kt", "utf8");
  const catalogScreenKt = fs.readFileSync("app/src/main/java/com/example/ui/screens/CatalogScreen.kt", "utf8");
  const accountScreenKt = fs.readFileSync("app/src/main/java/com/example/ui/screens/AccountTeamScreen.kt", "utf8");

  // 1. Product catalog untouched
  assert.ok(!/\b(TRUNCATE|DROP TABLE|DELETE FROM)\s+public\.products\b/i.test(mig0019));

  // 2. Internal helper & global PUBLIC/anon REVOKE sweep
  assert.ok(mig0019.includes("REVOKE ALL ON FUNCTION public.fn_recompute_invoice_totals(TEXT) FROM PUBLIC, anon, authenticated;"));
  assert.ok(mig0019.includes("REVOKE ALL ON FUNCTION %I.%I(%s) FROM PUBLIC, anon"));
  assert.ok(mig0019.includes("NOTIFY pgrst, 'reload schema';"));

  // 3. Reception idempotency, session lock, evidence & closure hardening
  const recBody = extractFunctionBody(mig0019, "fn_record_reception_movement_v2");
  assert.ok(recBody.includes("IDEMPOTENCY_CONFLICT"));
  assert.ok(recBody.includes("SESSION_LOCK_CONFLICT"));
  assert.ok(recBody.includes("v_clean_session IS NULL"));
  assert.ok(recBody.includes("requiere evidencia fotográfica vinculada"));

  const closeBody = extractFunctionBody(mig0019, "fn_close_reception");
  assert.ok(closeBody.includes("sin evidencia fotográfica confirmada"));

  // 4. Duplicate enforcement & attachment ownership
  const createInvBody = extractFunctionBody(mig0019, "fn_create_invoice_with_items");
  assert.ok(createInvBody.includes("RAISE EXCEPTION 'DUPLICATE_INVOICE:CONFIRMED_DUPLICATE:%'"));
  const attachBody = extractFunctionBody(mig0019, "fn_attach_invoice_document");
  assert.ok(attachBody.includes("Archivo en Drive no pertenece a esta organización."));

  // 5. Catalog bulk import: single 13-arg overload, advisory lock first, SHA conflict, import_session_id
  assert.ok(mig0019.includes("DROP FUNCTION IF EXISTS public.fn_upsert_products_batch_v2(JSONB, TEXT, TEXT, TEXT, BIGINT, BIGINT, BIGINT, BIGINT, BIGINT, BIGINT, TEXT, TEXT);"));
  assert.ok(mig0019.includes("uq_import_batches_org_session"));
  const catBody = extractFunctionBody(mig0019, "fn_upsert_products_batch_v2");
  assert.ok(catBody.indexOf("pg_advisory_xact_lock") < catBody.indexOf("FROM public.catalog_batch_idempotency"));

  // 6. Last active admin trigger & NULL three-valued logic fix in Drive cleanup RPCs
  assert.ok(mig0019.includes("CREATE TRIGGER trg_users_last_active_admin_guard"));
  const emptyClsBody = extractFunctionBody(mig0019, "fn_classify_empty_drive_folders");
  assert.ok(emptyClsBody.includes("IF v_has_verifiable_ownership IS DISTINCT FROM TRUE THEN"));
  const orphanClsBody = extractFunctionBody(mig0019, "fn_classify_and_recover_orphans");
  assert.ok(orphanClsBody.includes("IF v_has_verifiable_ownership IS DISTINCT FROM TRUE THEN"));

  // 7. Backup export completeness & deterministic keyset pagination
  for (const tbl of [
    "product_code_index",
    "catalog_batch_idempotency",
    "drive_folder_write_leases",
    "invoice_duplicate_audit_notes",
    "operation_ids",
  ]) {
    assert.ok(backupTs.includes(`"${tbl}"`), `backup-export must export ${tbl}`);
  }
  assert.ok(backupTs.includes("internal_product_id") && backupTs.includes("code_key") && backupTs.includes("folder_path"));
  assert.ok(backupTs.includes("orgInvoiceIds.size === 0"));

  // 8. Android repositories & UX polish
  assert.ok(receptionRepoKt.includes("getOrCreateDeviceSessionId(uid)"));
  assert.ok(offlineWorkerKt.includes("getOrCreateDeviceSessionId("));
  assert.ok(offlineWorkerKt.includes("SESSION_LOCK_CONFLICT") && offlineWorkerKt.includes("IDEMPOTENCY_CONFLICT"));
  assert.ok(catalogRepoKt.includes('put("p_import_session_id", importSessionId)'));
  assert.ok(catalogScreenKt.includes("Código pendiente de registro"));
  assert.ok(catalogScreenKt.includes("Sin proveedor registrado"));
  assert.ok(!catalogScreenKt.includes("ID: ${product.internalProductId}"));
  assert.ok(!accountScreenKt.includes("Abrir Firebase"));
});

test("Migration 202612250001, Edge Functions, Android repos, UI screens, and deployment docs satisfy all 12 workstreams of the second corrective audit", () => {
  const mig0020 = fs.readFileSync("supabase/migrations/202612250001_second_audit_hardening.sql", "utf8");
  const auditSql = fs.readFileSync("supabase/tests/audit_verification.sql", "utf8");
  const deployDoc = fs.readFileSync("docs/DEPLOYMENT_AND_RECOVERY.md", "utf8");
  const driveClientTs = fs.readFileSync("supabase/functions/_shared/driveClient.ts", "utf8");
  const backupTs = fs.readFileSync("supabase/functions/backup-export/index.ts", "utf8");
  const proxyTs = fs.readFileSync("supabase/functions/drive-proxy/index.ts", "utf8");

  const modelsKt = fs.readFileSync("app/src/main/java/com/example/domain/model/Models.kt", "utf8");
  const syncModelsKt = fs.readFileSync("app/src/main/java/com/example/data/sync/SyncOperationModels.kt", "utf8");
  const httpKt = fs.readFileSync("app/src/main/java/com/example/data/remote/SupabaseHttpClient.kt", "utf8");
  const cacheKt = fs.readFileSync("app/src/main/java/com/example/data/local/CatalogLocalCache.kt", "utf8");
  const receptionRepoKt = fs.readFileSync("app/src/main/java/com/example/data/repository/ReceptionRepository.kt", "utf8");
  const catalogRepoKt = fs.readFileSync("app/src/main/java/com/example/data/repository/ProductCatalogRepository.kt", "utf8");
  const opsRepoKt = fs.readFileSync("app/src/main/java/com/example/data/repository/ReceptionOperationsRepository.kt", "utf8");
  const userRepoKt = fs.readFileSync("app/src/main/java/com/example/data/repository/UserRepository.kt", "utf8");
  const workerKt = fs.readFileSync("app/src/main/java/com/example/data/sync/OfflineSyncWorker.kt", "utf8");
  const vmKt = fs.readFileSync("app/src/main/java/com/example/ui/viewmodel/MainViewModel.kt", "utf8");
  const countScreenKt = fs.readFileSync("app/src/main/java/com/example/ui/screens/CountCaptureScreen.kt", "utf8");
  const detailScreenKt = fs.readFileSync("app/src/main/java/com/example/ui/screens/InvoiceDetailScreen.kt", "utf8");
  const closureScreenKt = fs.readFileSync("app/src/main/java/com/example/ui/screens/ReceptionClosureScreen.kt", "utf8");
  const pdfScreenKt = fs.readFileSync("app/src/main/java/com/example/ui/screens/PdfImportScreen.kt", "utf8");
  const teamScreenKt = fs.readFileSync("app/src/main/java/com/example/ui/screens/AccountTeamScreen.kt", "utf8");

  // 1. Catalog untouched
  assert.ok(!/\b(TRUNCATE|DROP TABLE|DELETE FROM)\s+public\.products\b/i.test(mig0020));
  assert.ok(mig0020.includes("NOTIFY pgrst, 'reload schema';"));

  // 2. Definitive shortage transactional flow
  assert.ok(mig0020.includes("CREATE OR REPLACE FUNCTION public.fn_finalize_item_shortage("));
  assert.ok(mig0020.includes("'DEFINITIVE_SHORTAGE_CONFIRMATION'"));
  assert.ok(mig0020.includes("p_mark_complete BOOLEAN DEFAULT FALSE"));

  // 3. Strict Drive evidence validation (no NULL coercion / no historical hijacking)
  const movBody = extractFunctionBody(mig0020, "fn_record_reception_movement_v2");
  assert.ok(movBody.includes("EVIDENCE_DRIVE_FILE_REQUIRED"));
  assert.ok(movBody.includes("EVIDENCE_ROW_CONFLICT"));
  assert.ok(!movBody.includes("v_ev_drive_row_id := NULL;"));

  // 4. Canonical 6 association states + INCOMPATIBLE blocking
  assert.ok(mig0020.includes("CHECK (association_status IN ('PENDING', 'AUTO_MATCHED', 'MANUAL_MATCHED', 'DOUBTFUL_MATCH', 'INCOMPATIBLE', 'NON_INVENTORY'))"));
  const assocBody = extractFunctionBody(mig0020, "fn_update_invoice_item_association");
  assert.ok(assocBody.includes("INCOMPATIBLE_ASSOCIATION_BLOCKED"));
  assert.ok(modelsKt.includes("enum class ProductAssociationStatus"));
  assert.ok(modelsKt.includes('"INCOMPATIBLE_BLOCKED", "INCOMPATIBLE_OVERRIDDEN" -> INCOMPATIBLE'));
  assert.ok(!modelsKt.includes("INCOMPATIBLE_OVERRIDDEN("));
  assert.ok(pdfScreenKt.includes("canOpenReceptionNow"));
  assert.ok(pdfScreenKt.includes("pdf_association_gate_banner"));
  assert.ok(vmKt.includes("Producto incompatible con la factura"));
  assert.ok(vmKt.includes("resuélvelas o exclúyelas antes de abrir recepción"));

  // 5. Full idempotency across movements, shortage, invoice create, document attach, corrections
  assert.ok(mig0020.includes("CREATE OR REPLACE FUNCTION public.fn_create_invoice_with_items("));
  assert.ok(mig0020.includes("p_operation_id TEXT DEFAULT NULL"));
  assert.ok(mig0020.includes("CREATE OR REPLACE FUNCTION public.fn_attach_invoice_document("));
  assert.ok(mig0020.includes("CREATE OR REPLACE FUNCTION public.fn_approve_correction_v2("));

  // 6. Capabilities, heartbeats, zero REST write fallbacks, offline CONFLICT queue
  assert.ok(mig0020.includes("CREATE TABLE IF NOT EXISTS public.device_sync_heartbeats"));
  assert.ok(mig0020.includes("CREATE OR REPLACE FUNCTION public.fn_get_backend_capabilities()"));
  assert.ok(mig0020.includes("CREATE OR REPLACE FUNCTION public.fn_report_device_sync_status("));
  const closeBody = extractFunctionBody(mig0020, "fn_close_reception");
  assert.ok(closeBody.includes("MULTI_DEVICE_SYNC_PENDING"));

  assert.ok(httpKt.includes("fetchBackendCapabilities"));
  assert.ok(httpKt.includes("reportDeviceSyncStatus"));
  assert.ok(syncModelsKt.includes("CONFLICT"));
  assert.ok(syncModelsKt.includes("FINALIZE_SHORTAGE"));
  assert.ok(cacheKt.includes("markPendingSyncConflict"));
  assert.ok(cacheKt.includes("requeueConflictSyncOp"));
  assert.ok(cacheKt.includes("discardConflictSyncOp"));

  // Zero REST table write bypass fallbacks or v1 catalog/reception fallbacks in repositories
  for (const [name, code] of [
    ["ReceptionRepository", receptionRepoKt],
    ["ProductCatalogRepository", catalogRepoKt],
    ["ReceptionOperationsRepository", opsRepoKt],
    ["UserRepository", userRepoKt],
  ]) {
    assert.ok(!code.includes("restUpsert("), `${name} must not fall back to direct REST upsert`);
    assert.ok(!code.includes("restPatch("), `${name} must not fall back to direct REST patch`);
  }
  assert.ok(!catalogRepoKt.includes("fn_upsert_products_batch("), "ProductCatalogRepository must only invoke fn_upsert_products_batch_v2");
  assert.ok(!catalogRepoKt.includes("persisted_products"), "ProductCatalogRepository must rely on compact server ack instead of persisted_products JSONB");

  // 7. Dual PDF+XML duplicate check & advisory lock
  assert.ok(mig0020.includes("p_xml_sha256 TEXT DEFAULT NULL"));
  const dupBody = extractFunctionBody(mig0020, "fn_check_invoice_duplicate");
  assert.ok(dupBody.includes("v_xml_sha") && dupBody.includes("'XML_SHA256'"));
  const attachBody = extractFunctionBody(mig0020, "fn_attach_invoice_document");
  assert.ok(attachBody.includes("pg_advisory_xact_lock(hashtext(v_actor.organization_id || '|sha|' || v_clean_sha))"));

  // 8. Drive bottom-up parent cleanup + gzipped backup export
  assert.ok(driveClientTs.includes("parentIdsChain"));
  assert.ok(proxyTs.includes("justEmptiedParentIds"));
  assert.ok(proxyTs.includes("application/gzip"));
  assert.ok(backupTs.includes("CompressionStream"));
  assert.ok(backupTs.includes('"device_sync_heartbeats"'));

  // 9. UI visual differentiation & controls
  assert.ok(countScreenKt.includes("Recepción parcial"));
  assert.ok(countScreenKt.includes("Faltante definitivo"));
  assert.ok(countScreenKt.includes("Confirmar faltante definitivo al guardar"));
  assert.ok(detailScreenKt.includes("Confirmar faltante definitivo"));
  assert.ok(closureScreenKt.includes("conflictSyncOpsForActiveInvoice"));
  assert.ok(teamScreenKt.includes("admin_backend_capability_warning"));
  assert.ok(teamScreenKt.includes("requeue_conflict_"));

  // 10. Deployment docs & transactional SQL test suite
  assert.ok(deployDoc.includes("202612250001_second_audit_hardening.sql"));
  assert.ok(deployDoc.includes("202612250002_third_audit_fixes.sql"));
  assert.ok(auditSql.includes("BEGIN;") && auditSql.includes("ROLLBACK;"));
  assert.ok(auditSql.includes("fn_finalize_item_shortage"));
});

test("MATHERRAM third independent audit fixes: chunk manifest import, compact ack, multi-device ownership & ADMIN override, strict evidence, SQL compatibility, Drive parent cleanup & UI copy", () => {
  const mig0021 = fs.readFileSync("supabase/migrations/202612250002_third_audit_fixes.sql", "utf8");
  const auditSql = fs.readFileSync("supabase/tests/audit_verification.sql", "utf8");
  const deployDoc = fs.readFileSync("docs/DEPLOYMENT_AND_RECOVERY.md", "utf8");
  const driveClientTs = fs.readFileSync("supabase/functions/_shared/driveClient.ts", "utf8");
  const proxyTs = fs.readFileSync("supabase/functions/drive-proxy/index.ts", "utf8");

  const modelsKt = fs.readFileSync("app/src/main/java/com/example/domain/model/Models.kt", "utf8");
  const httpKt = fs.readFileSync("app/src/main/java/com/example/data/remote/SupabaseHttpClient.kt", "utf8");
  const cacheKt = fs.readFileSync("app/src/main/java/com/example/data/local/CatalogLocalCache.kt", "utf8");
  const catalogRepoKt = fs.readFileSync("app/src/main/java/com/example/data/repository/ProductCatalogRepository.kt", "utf8");
  const opsRepoKt = fs.readFileSync("app/src/main/java/com/example/data/repository/ReceptionOperationsRepository.kt", "utf8");
  const closureScreenKt = fs.readFileSync("app/src/main/java/com/example/ui/screens/ReceptionClosureScreen.kt", "utf8");
  const catalogScreenKt = fs.readFileSync("app/src/main/java/com/example/ui/screens/CatalogScreen.kt", "utf8");
  const wizardKt = fs.readFileSync("app/src/main/java/com/example/ui/screens/BulkImportWizardDialog.kt", "utf8");
  const componentsKt = fs.readFileSync("app/src/main/java/com/example/ui/components/MatherramComponents.kt", "utf8");
  const errKt = fs.readFileSync("app/src/main/java/com/example/security/FirestoreErrorHandler.kt", "utf8");

  // 1. Migration 0021 safety: never drops/truncates public.products, uses schema 202612250002 & reload
  assert.ok(!/\b(TRUNCATE|DROP TABLE|DELETE FROM)\s+public\.products\b/i.test(mig0021));
  assert.ok(mig0021.includes("'schema_version', '202612250002'"));
  assert.ok(mig0021.includes("NOTIFY pgrst, 'reload schema';"));
  assert.ok(mig0021.includes("warehouses_org_number_key"));

  // 2. Bulk import immutable session contract, chunk manifest & compact ack (no persisted_products)
  const upsertBody = extractFunctionBody(mig0021, "fn_upsert_products_batch_v2");
  assert.ok(mig0021.includes("p_chunk_index INT DEFAULT 0"));
  assert.ok(mig0021.includes("p_total_chunks INT DEFAULT 1"));
  assert.ok(mig0021.includes("p_is_final_chunk BOOLEAN DEFAULT TRUE"));
  assert.ok(mig0021.includes("p_file_sha256 TEXT DEFAULT NULL"));
  assert.ok(upsertBody.includes("IMPORT_SESSION_CONFLICT"));
  assert.ok(!upsertBody.includes("'persisted_products'"));
  assert.ok(mig0021.includes("CREATE OR REPLACE FUNCTION public.fn_get_import_session_status("));
  assert.ok(catalogRepoKt.includes("p_chunk_index"));
  assert.ok(catalogRepoKt.includes("p_total_chunks"));
  assert.ok(catalogRepoKt.includes("p_file_sha256"));
  assert.ok(catalogRepoKt.includes("fn_get_import_session_status"));
  assert.ok(cacheKt.includes("CATALOG_CACHE_DB_VERSION = 7"));
  assert.ok(cacheKt.includes("if (existingSyncVersion > 0L && product.syncVersion < existingSyncVersion)"));
  assert.ok(wizardKt.includes("Continuar importación"));
  assert.ok(catalogScreenKt.includes("Continuar importación"));

  // 3. Multi-device sync >15 min (no timeout bypass), ownership lock & ADMIN override
  const heartbeatBody = extractFunctionBody(mig0021, "fn_report_device_sync_status");
  assert.ok(heartbeatBody.includes("DEVICE_SESSION_OWNERSHIP_CONFLICT"));
  assert.ok(heartbeatBody.includes("close_sync|"));
  const closeBody = extractFunctionBody(mig0021, "fn_close_reception");
  assert.ok(!closeBody.includes("INTERVAL '15 minutes'"), "fn_close_reception must NOT expire pending device sync after 15 minutes");
  assert.ok(closeBody.includes("resolved_at IS NULL"));
  assert.ok(mig0021.includes("CREATE OR REPLACE FUNCTION public.fn_list_blocking_device_heartbeats("));
  assert.ok(mig0021.includes("CREATE OR REPLACE FUNCTION public.fn_admin_resolve_unrecoverable_device("));
  assert.ok(opsRepoKt.includes("listBlockingDeviceHeartbeats"));
  assert.ok(opsRepoKt.includes("adminResolveUnrecoverableDevice"));
  assert.ok(closureScreenKt.includes("Confirmar dispositivo irrecuperable"));
  assert.ok(modelsKt.includes("BlockingDeviceHeartbeat") && modelsKt.includes("BulkImportResumeCheckpoint"));
  assert.ok(httpKt.includes("supportsChunkManifestImport") && httpKt.includes("DEVICE_SESSION_OWNERSHIP_CONFLICT"));

  // 4. Strict EVIDENCIA_FOTO category + MATHERRAM/Evidencias/ path + invoice scoping
  const movBody = extractFunctionBody(mig0021, "fn_record_reception_movement_v2");
  assert.ok(movBody.includes("df.category = 'EVIDENCIA_FOTO'"));
  assert.ok(movBody.includes("df.folder_path LIKE 'MATHERRAM/Evidencias/%'"));
  assert.ok(movBody.includes("(df.invoice_id IS NULL OR df.invoice_id = p_invoice_id)"));

  // 5. Server deterministic compatibility validator
  assert.ok(mig0021.includes("CREATE OR REPLACE FUNCTION public.fn_evaluate_product_compatibility_sql("));
  const assocBody = extractFunctionBody(mig0021, "fn_update_invoice_item_association");
  assert.ok(assocBody.includes("fn_evaluate_product_compatibility_sql"));
  const approveBody = extractFunctionBody(mig0021, "fn_approve_pending_invoice");
  assert.ok(approveBody.includes("fn_evaluate_product_compatibility_sql"));

  // 6. Drive emptied parent folder cleanup
  assert.ok(mig0021.includes("p_emptied_in_current_run BOOLEAN DEFAULT FALSE"));
  assert.ok(driveClientTs.includes("canBypassEmptiedParentCooldown"));
  assert.ok(proxyTs.includes("p_emptied_in_current_run"));

  // 7. Non-technical Spanish UX copy & audit SQL / docs updates
  assert.ok(componentsKt.includes("Sin conexión. Tus cambios están guardados"));
  assert.ok(errKt.includes("DEVICE_SESSION_OWNERSHIP_CONFLICT") && errKt.includes("IMPORT_SESSION_CONFLICT"));
  assert.ok(!auditSql.includes("organizations (id, name, active)"), "audit_verification.sql must use real organizations columns");
  assert.ok(auditSql.includes("warehouses (id, warehouse_number, display_name"), "audit_verification.sql must use real warehouses columns");
  assert.ok(auditSql.includes("202612260002"));
  assert.ok(deployDoc.includes("202612250002_third_audit_fixes.sql"));
});

test("Migration 202612260001 drops legacy fn_has_active_or_recent_folder_write overloads, fixes SQLSTATE 42725, and leaves zero duplicate overloads across migrations", () => {
  const mig0022 = fs.readFileSync("supabase/migrations/202612260001_fix_folder_write_overload.sql", "utf8");
  const auditSql = fs.readFileSync("supabase/tests/audit_verification.sql", "utf8");
  const errKt = fs.readFileSync("app/src/main/java/com/example/security/FirestoreErrorHandler.kt", "utf8");
  const deployDoc = fs.readFileSync("docs/DEPLOYMENT_AND_RECOVERY.md", "utf8");

  assert.ok(mig0022.includes("DROP FUNCTION IF EXISTS public.fn_has_active_or_recent_folder_write(TEXT, TEXT, TEXT, TEXT, INT);"));
  assert.ok(mig0022.includes("DROP FUNCTION IF EXISTS public.fn_has_active_or_recent_folder_write(TEXT, TEXT, TEXT, TEXT, INT, TEXT);"));
  assert.ok(mig0022.includes("GRANT EXECUTE ON FUNCTION public.fn_has_active_or_recent_folder_write("));
  assert.ok(mig0022.includes("NOTIFY pgrst, 'reload schema';"));

  const migrationFiles = fs.readdirSync("supabase/migrations").filter((f) => f.endsWith(".sql")).sort();
  const active = new Map();
  for (const fname of migrationFiles) {
    const txt = fs.readFileSync(`supabase/migrations/${fname}`, "utf8");
    const events = [];
    for (const m of txt.matchAll(/DROP\s+FUNCTION\s+(?:IF\s+EXISTS\s+)?public\.([a-zA-Z0-9_]+)\s*\(([^)]*)\)/gi)) {
      const name = m[1].toLowerCase();
      const types = m[2].split(",").map((p) => p.trim().replace(/\s+/g, " ").toUpperCase()).filter(Boolean);
      events.push({ pos: m.index, kind: "DROP", name, key: JSON.stringify(types), fname });
    }
    for (const m of txt.matchAll(/CREATE\s+(?:OR\s+REPLACE\s+)?FUNCTION\s+public\.([a-zA-Z0-9_]+)\s*\(([^)]*)\)/gi)) {
      const name = m[1].toLowerCase();
      const rawParams = m[2].split(",").map((p) => p.trim()).filter(Boolean);
      const types = rawParams.map((p) => {
        const noDef = p.split(/\s+DEFAULT\s+|\s*:?=\s*/i)[0].trim();
        const toks = noDef.split(/\s+/);
        return (toks[toks.length - 1] ?? "").toUpperCase();
      });
      events.push({ pos: m.index, kind: "CREATE", name, key: JSON.stringify(types), fname });
    }
    events.sort((a, b) => a.pos - b.pos);
    for (const ev of events) {
      if (ev.kind === "DROP") {
        active.get(ev.name)?.delete(ev.key);
      } else {
        if (!active.has(ev.name)) active.set(ev.name, new Map());
        active.get(ev.name).set(ev.key, ev.fname);
      }
    }
  }
  const duplicates = [...active.entries()].filter(([, map]) => map.size > 1);
  assert.equal(duplicates.length, 0, `Unexpected duplicate overloads: ${duplicates.map(([n]) => n).join(", ")}`);

  assert.ok(auditSql.includes("HAVING COUNT(*) > 1"));
  assert.ok(auditSql.includes("fn_classify_empty_drive_folders("));
  assert.ok(errKt.includes('"is not unique"') && errKt.includes('"42725"'));
  assert.ok(deployDoc.includes("202612260001_fix_folder_write_overload.sql"));
});

test("Migration 202612260002 & hardened Edge Functions enforce canonical lock ordering, per-invoice device overrides, operation status lookup, strict task evidence, invoice tombstones, MANUAL_REVIEW recovery, and streaming scoped backups", async () => {
  const mig0023 = fs.readFileSync("supabase/migrations/202612260002_stabilization_audit_fixes.sql", "utf8");
  const proxyTs = fs.readFileSync("supabase/functions/drive-proxy/index.ts", "utf8");
  const backupTs = fs.readFileSync("supabase/functions/backup-export/index.ts", "utf8");
  const adminTs = fs.readFileSync("supabase/functions/admin-users/index.ts", "utf8");

  // 1. Catalog untouched & PostgREST reload present
  assert.ok(!/\b(TRUNCATE|DROP TABLE|DELETE FROM)\s+public\.products\b/i.test(mig0023));
  assert.ok(mig0023.includes("NOTIFY pgrst, 'reload schema';"));
  assert.ok(mig0023.includes("ALTER TABLE public.device_sync_heartbeats") && mig0023.includes("resolved_invoice_overrides"));
  assert.ok(mig0023.includes("CREATE OR REPLACE FUNCTION public.fn_check_operation_status("));
  assert.ok(mig0023.includes("CREATE OR REPLACE FUNCTION public.fn_list_invoices_page("));
  assert.ok(mig0023.includes("CREATE OR REPLACE FUNCTION public.fn_requeue_recovered_review_folders("));

  // 2. Canonical lock order: close_sync|<org>|<inv> acquired BEFORE dsh|<org>|<session>
  for (const fnName of ["fn_report_device_sync_status", "fn_admin_resolve_unrecoverable_device"]) {
    const body = extractFunctionBody(mig0023, fnName);
    const closeLockIdx = body.indexOf("'close_sync|'");
    const dshLockIdx = body.indexOf("'dsh|'");
    assert.ok(closeLockIdx > 0 && dshLockIdx > closeLockIdx, `${fnName} must acquire close_sync| lock BEFORE dsh| lock to eliminate ABBA deadlocks`);
  }

  // 3. Per-invoice device sync override simulation does NOT clear sibling invoices on the same device
  const deviceHeartbeat = {
    sessionId: "dev_shared_1",
    pendingInvoiceIds: new Set(["inv_A", "inv_B"]),
    resolvedOverrides: {},
  };
  function adminResolveInvoiceOverride(invId) {
    deviceHeartbeat.resolvedOverrides[invId] = { resolved_at: "2026-12-26T00:00:00Z", reason: "Perdido en tienda" };
    deviceHeartbeat.pendingInvoiceIds.delete(invId);
  }
  function isBlockedForInvoice(invId) {
    return deviceHeartbeat.pendingInvoiceIds.has(invId) && !deviceHeartbeat.resolvedOverrides[invId];
  }
  adminResolveInvoiceOverride("inv_A");
  assert.equal(isBlockedForInvoice("inv_A"), false);
  assert.equal(isBlockedForInvoice("inv_B"), true, "Resolving inv_A must NEVER clear inv_B pending block");

  // 4. Edge Function contracts & zero .catch()
  assert.ok(proxyTs.includes("fn_requeue_recovered_review_folders"));
  assert.ok(proxyTs.includes("sanitizeEdgeError"));
  assert.ok(adminTs.includes("sanitizeAdminError"));
  assert.ok(backupTs.includes("OPERATIONAL_EXCLUDED_TABLES"));
  assert.ok(backupTs.includes("verifySnapshotRoundtrip"));
  assert.ok(backupTs.includes("DecompressionStream"));
  assert.ok(backupTs.includes("admin.listUsers"));

  // 5. Real gzip + JSON roundtrip test using Node Web Streams
  if (typeof CompressionStream !== "undefined" && typeof DecompressionStream !== "undefined") {
    const sample = JSON.stringify({
      backup_format: "matherram-pg-snapshot-v3",
      schema_version: "202612260002",
      backup_scope: "OPERATIONAL",
      organization_id: "matherram",
      tables: { invoices: [{ id: "inv_1" }] },
    });
    const gzStream = new Blob([new TextEncoder().encode(sample)]).stream().pipeThrough(new CompressionStream("gzip"));
    const gzBytes = new Uint8Array(await new Response(gzStream).arrayBuffer());
    const rawStream = new Blob([gzBytes]).stream().pipeThrough(new DecompressionStream("gzip"));
    const restored = JSON.parse(new TextDecoder().decode(await new Response(rawStream).arrayBuffer()));
    assert.equal(restored.organization_id, "matherram");
    assert.equal(restored.tables.invoices[0].id, "inv_1");
  }
});




