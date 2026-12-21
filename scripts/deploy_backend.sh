#!/usr/bin/env bash
set -euo pipefail

# MATHERRAM - Automated Supabase Backend Deployment Script (Free Tier)
# Usage:
#   export SUPABASE_PROJECT_REF="your_project_ref"
#   export SUPABASE_ACCESS_TOKEN="sbp_..."   # optional if already logged into supabase CLI
#   export GOOGLE_CLIENT_ID="..."
#   export GOOGLE_CLIENT_SECRET="..."
#   export GOOGLE_REFRESH_TOKEN="..."
#   ./scripts/deploy_backend.sh

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

echo "==> [1/5] Checking Supabase CLI and environment..."
if ! command -v supabase >/dev/null 2>&1; then
  echo "ERROR: 'supabase' CLI is not installed. Install with: npm install -g supabase (or brew install supabase/tap/supabase)" >&2
  exit 1
fi

if [[ -z "${SUPABASE_PROJECT_REF:-}" ]]; then
  echo "ERROR: SUPABASE_PROJECT_REF environment variable is required." >&2
  exit 1
fi

echo "==> [2/5] Linking Supabase project ($SUPABASE_PROJECT_REF)..."
supabase link --project-ref "$SUPABASE_PROJECT_REF"

echo "==> [3/5] Applying forward-only PostgreSQL migrations (schema, RLS, RPCs, M1..M1000 seeds)..."
supabase db push

echo "==> [4/5] Syncing Edge Function server secrets (values are never printed)..."
SECRET_ARGS=()
[[ -n "${GOOGLE_CLIENT_ID:-}" ]] && SECRET_ARGS+=("GOOGLE_CLIENT_ID=${GOOGLE_CLIENT_ID}")
[[ -n "${GOOGLE_CLIENT_SECRET:-}" ]] && SECRET_ARGS+=("GOOGLE_CLIENT_SECRET=${GOOGLE_CLIENT_SECRET}")
[[ -n "${GOOGLE_REFRESH_TOKEN:-}" ]] && SECRET_ARGS+=("GOOGLE_REFRESH_TOKEN=${GOOGLE_REFRESH_TOKEN}")
[[ -n "${DRIVE_ROOT_FOLDER_ID:-}" ]] && SECRET_ARGS+=("DRIVE_ROOT_FOLDER_ID=${DRIVE_ROOT_FOLDER_ID}")
[[ -n "${BACKUP_CRON_SECRET:-}" ]] && SECRET_ARGS+=("BACKUP_CRON_SECRET=${BACKUP_CRON_SECRET}")

if [[ ${#SECRET_ARGS[@]} -gt 0 ]]; then
  supabase secrets set --project-ref "$SUPABASE_PROJECT_REF" "${SECRET_ARGS[@]}"
else
  echo "INFO: No GOOGLE_* secret env vars passed in shell; skipping secret overwrite."
fi

echo "==> [5/5] Deploying Edge Functions (drive-proxy, admin-users, backup-export)..."
supabase functions deploy drive-proxy --project-ref "$SUPABASE_PROJECT_REF" --no-verify-jwt
supabase functions deploy admin-users --project-ref "$SUPABASE_PROJECT_REF" --no-verify-jwt
supabase functions deploy backup-export --project-ref "$SUPABASE_PROJECT_REF" --no-verify-jwt

echo "SUCCESS: Supabase migrations and Edge Functions deployed cleanly."
if [[ -n "${SUPABASE_URL:-}" && -n "${SUPABASE_ANON_KEY:-}" ]]; then
  echo "==> Running post-deploy endpoint check..."
  node scripts/verify_backend.mjs
fi
