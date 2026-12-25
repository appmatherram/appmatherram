# MATHERRAM — Corrective Audit & Verification Walkthrough

## 1. Executive Summary
A full corrective audit and hardening pass was completed across the native Android client (`Kotlin + Jetpack Compose + SQLite`), PostgreSQL/Supabase incremental migrations (`202612230004` syntax fix + forward-only `202612240001`), and Supabase Edge Functions (`backup-export`, `drive-proxy`, `admin-users`) without deploying to remote Supabase, touching production Google Drive files, or modifying/truncating the existing `public.products` (~16,074 items) catalog.

# Security Summary

- **Privilege Boundaries & Helper Revocation (`202612240001`)**:
  - Revoked `EXECUTE` from `PUBLIC`, `anon`, and `authenticated` on internal trigger/total helpers (`fn_recompute_invoice_totals(TEXT)`, `fn_guard_users_protected_columns()`, `fn_enforce_last_active_admin_guard()`), restricting execution strictly to `service_role`.
  - Added a global schema sweep revoking `EXECUTE` from `PUBLIC` and `anon` across all non-extension functions in `public`.
- **Session Locks & Evidence Enforcement**:
  - Eliminated the `p_session_id := NULL` session-lock bypass and empty evidence array bypass (`[]`) in `fn_record_reception_movement_v2`, `fn_approve_correction_v2`, and `fn_close_reception`.
  - `fn_close_reception` now verifies real confirmed rows in `evidence_photos` rather than trusting client flags alone.
- **Idempotency & Payload Tamper Detection**:
  - Hardened `operation_ids` with `organization_id`, `item_id`, and `payload_sha256`.
  - Replaying an existing `operation_id` with identical organization, actor, target, and SHA-256 returns the stored result idempotently; reusing the ID with altered parameters raises `IDEMPOTENCY_CONFLICT`.
- **Invoice Intake, Duplicates & Document Ownership**:
  - Blocked overrides on `CONFIRMED_DUPLICATE` invoices unconditionally across `fn_check_invoice_duplicate` and `fn_create_invoice_with_items`.
  - Hardened `fn_attach_invoice_document` to validate `drive_files` organization ownership and block duplicate SHA-256 uploads.
  - Enforced server-side catalog validation, `INCOMPATIBLE_BLOCKED` guardrails, and post-movement immutability on `fn_update_invoice_item_association` and `fn_toggle_item_non_inventory`.
- **Catalog Integrity & Multi-Chunk Import Sessions**:
  - Dropped the ambiguous 12-argument overload of `fn_upsert_products_batch_v2`, leaving a single hardened 13-argument signature (`p_import_session_id`).
  - Acquired `pg_advisory_xact_lock` prior to idempotency checks, added `content_sha256` tamper rejection, enforced strict leading-zero preservation (`TEXT`), and tracked chunked imports via `inventory_import_batches.import_session_id` (`uq_import_batches_org_session`).
- **Last-Active-Admin Protection**:
  - Hardened `fn_admin_update_employee` and added trigger `trg_users_last_active_admin_guard` so the last active `ADMIN` in an organization cannot be deleted, demoted, or deactivated even under concurrent administrative actions.
- **SQL Three-Valued Logic (`NULL`) Fix for Drive Folder/Orphan Classification**:
  - Fixed a vulnerability discovered during live PostgreSQL PoC verification in both `fn_classify_empty_drive_folders` and `fn_classify_and_recover_orphans`: when `v_app_tag IS NULL` and `v_cache_org_id IS NULL`, `v_has_verifiable_ownership` evaluated to `NULL`, causing `IF NOT v_has_verifiable_ownership` to be skipped instead of routing unknown items to `MANUAL_REVIEW`. Resolved with `COALESCE(..., FALSE)`, per-iteration reset `v_cache_org_id := NULL`, and `IS DISTINCT FROM TRUE`.
- **Backup & Client Data Sanitization**:
  - Added `product_code_index`, `catalog_batch_idempotency`, `drive_folder_write_leases`, `invoice_duplicate_audit_notes`, and `operation_ids` to `supabase/functions/backup-export/index.ts`, with deterministic primary-key keyset pagination, safe handling when `orgInvoiceIds.size === 0`, and exclusion of `fcm_token`.
  - Updated Android repositories, sync workers, and Compose screens (`ReceptionRepository.kt`, `OfflineSyncWorker.kt`, `ProductCatalogRepository.kt`, `ReceptionsScreen.kt`, `CatalogScreen.kt`, `AccountTeamScreen.kt`, `TasksScreen.kt`, `AnnouncementsScreen.kt`, `BulkImportWizardDialog.kt`, `PdfImportScreen.kt`, `InvoiceMappingDialogs.kt`, `CountCaptureScreen.kt`) to always send persistent device session IDs, propagate non-schema errors, classify permanent server conflicts, sanitize technical error messages and internal product IDs in UI, and guarantee `48.dp` accessible touch targets.

## PoC Verification

All checks below ran after the final edits to SQL migrations, Edge Functions, Android source, and tests:

1. **PostgreSQL 15.20 Live Migration & Proof-of-Concept Suite (Isolated Local Instance)**:
   - **Fresh Install**: Executed all 19 migrations (`202612190001` through `202612240001`) cleanly -> **PASSED**.
   - **Incremental Upgrade**: Applied `202612220003`..`202612240001` over baseline `202612190001`..`202612220002` -> **PASSED**.
   - **Live SQL PoCs 1–12**:
     - *PoC 1*: Global privilege sweep (`0` non-extension `public` functions executable by `anon` or `PUBLIC`) -> **PASSED**.
     - *PoC 2*: Cross-organization RLS isolation across tenants -> **PASSED**.
     - *PoC 3*: Session lock `NULL` bypass and cross-device conflict enforcement -> **PASSED**.
     - *PoC 4*: Empty evidence-photo bypass block and inline confirmed evidence linkage -> **PASSED**.
     - *PoC 5*: `operation_ids` idempotency replay and SHA-256 tamper `IDEMPOTENCY_CONFLICT` rejection -> **PASSED**.
     - *PoC 6*: Invoice duplicate detection (`UUID` + `SHA-256`), `CONFIRMED_DUPLICATE` override block, and `SUPERVISOR`/`ADMIN` rules -> **PASSED**.
     - *PoC 7*: `fn_attach_invoice_document` Drive ownership verification & duplicate SHA-256 rejection -> **PASSED**.
     - *PoC 8*: Item association catalog checks, `INCOMPATIBLE_BLOCKED`, and post-movement immutability -> **PASSED**.
     - *PoC 9*: Correction request, `fn_approve_correction_v2`, and confirmed-evidence closure via `fn_close_reception` -> **PASSED**.
     - *PoC 10*: Multi-chunk catalog batch import, `content_sha256` conflict check, leading-zero preservation (`'00045'`), and single 13-arg overload verification -> **PASSED**.
     - *PoC 11*: Last-active-admin protection in `fn_admin_update_employee` and `trg_users_last_active_admin_guard` -> **PASSED**.
     - *PoC 12*: `fn_recover_drive_folder_ownership`, `fn_classify_empty_drive_folders`, and `fn_classify_and_recover_orphans` including `NULL`-ownership unknown folders/files strictly classified as `MANUAL_REVIEW` -> **PASSED**.
2. **Backend Contract & Regression Test Suite**:
   - Command: `node --test scripts/backend_verification.test.mjs`
   - Result: **31/31 PASSED** (`tests 31`, `pass 31`, `fail 0`).
3. **Android Unit & Robolectric Test Suite**:
   - Command: `./gradlew :app:testDebugUnitTest`
   - Result: **93/93 PASSED** across 21 XML test suites (`failures=0`, `errors=0`, `skipped=0`), including `CorrectiveAuditHardeningRobolectricTest`.
4. **Android Build Compilation**:
   - Command: `compile_applet`
   - Result: **BUILD SUCCEEDED** (`Build succeeded - the applet is compiled`).
