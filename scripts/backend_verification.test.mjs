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

