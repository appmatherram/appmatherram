#!/usr/bin/env node
/**
 * Live & static verification runner for MATHERRAM backend (Supabase + Drive Proxy).
 * Usage:
 *   node scripts/verify_backend.mjs
 */
import fs from "node:fs";

const url = (process.env.SUPABASE_URL ?? "").trim().replace(/\/$/, "");
const anonKey = (process.env.SUPABASE_ANON_KEY ?? "").trim();

async function main() {
  const schemaSql = fs.readFileSync("supabase/migrations/202612190001_initial_matherram_schema.sql", "utf8");
  const tableMatches = [...schemaSql.matchAll(/CREATE TABLE IF NOT EXISTS public\.([a-z_]+)/g)].map((m) => m[1]);
  const rlsMatches = new Set([...schemaSql.matchAll(/ALTER TABLE public\.([a-z_]+) ENABLE ROW LEVEL SECURITY/g)].map((m) => m[1]));
  const missingRls = tableMatches.filter((t) => !rlsMatches.has(t));
  if (missingRls.length > 0) {
    throw new Error(`Tables missing RLS: ${missingRls.join(", ")}`);
  }
  console.log(`OK: All ${tableMatches.length} tables enforce Row Level Security.`);

  if (!url || !anonKey) {
    console.log("INFO: SUPABASE_URL / SUPABASE_ANON_KEY not set in env; live HTTP check skipped.");
    return;
  }

  // Verify anon cannot read protected catalog/users without staff JWT
  const anonUsersRes = await fetch(`${url}/rest/v1/products?select=internal_product_id&limit=1`, {
    headers: { apikey: anonKey, Authorization: `Bearer ${anonKey}` },
  });
  const rows = await anonUsersRes.json().catch(() => []);
  if (Array.isArray(rows) && rows.length > 0) {
    throw new Error("SECURITY FAILURE: Anonymous client could read public.products without staff auth!");
  }
  console.log("OK: Anonymous REST request returns 0 rows / denied by RLS.");

  // Verify drive-proxy rejects unauthenticated upload
  const proxyRes = await fetch(`${url}/functions/v1/drive-proxy?action=quota`);
  if (proxyRes.status !== 401 && proxyRes.status !== 403) {
    throw new Error(`SECURITY FAILURE: drive-proxy returned HTTP ${proxyRes.status} without auth.`);
  }
  console.log(`OK: drive-proxy rejects unauthenticated requests (HTTP ${proxyRes.status}).`);
}

main().catch((err) => {
  console.error("VERIFY FAILED:", err.message);
  process.exit(1);
});
