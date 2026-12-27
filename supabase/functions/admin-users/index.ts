import { requireStaffUser, jsonResponse } from "../_shared/auth.ts";
import { getDriveStorageQuota } from "../_shared/driveClient.ts";

const USERNAME_REGEX = /^[a-z0-9._-]{3,32}$/;
const INTERNAL_AUTH_DOMAIN = "staff.matherram.internal";

function normalizeUsername(raw: string): string {
  return (raw ?? "").trim().toLowerCase().replace(/\s+/g, "");
}

function isStrongPassword(pwd: string): boolean {
  return pwd.length >= 8 && /[a-zA-Z]/.test(pwd) && /[0-9]/.test(pwd);
}

function sanitizeAdminError(raw: unknown, fallback: string): string {
  const msg = String(raw ?? "").trim();
  if (!msg) return fallback;
  const lower = msg.toLowerCase();
  if (lower.includes("al menos un administrador") || lower.includes("propia cuenta") || lower.includes("no encontrado")) {
    return msg;
  }
  if (
    lower.includes("sqlstate") ||
    lower.includes("pgrst") ||
    lower.includes("relation \"") ||
    lower.includes("column \"") ||
    lower.includes("constraint \"") ||
    lower.includes("fn_")
  ) {
    return fallback;
  }
  return msg.length > 240 ? `${msg.slice(0, 237)}...` : msg;
}

Deno.serve(async (req: Request) => {
  try {
    const authResult = await requireStaffUser(req, ["ADMIN"]);
    if (authResult instanceof Response) return authResult;
    const { staff, adminClient } = authResult;

    const body = req.method === "GET" ? {} : await req.json().catch(() => ({}));
    const url = new URL(req.url);
    const action = String(body.action ?? url.searchParams.get("action") ?? "");

    if (action === "create_employee") {
      const username = normalizeUsername(String(body.username ?? ""));
      const displayName = String(body.displayName ?? "").trim();
      const role = String(body.role ?? "EMPLOYEE");
      const tempPassword = String(body.temporaryPassword ?? "");

      if (!USERNAME_REGEX.test(username)) {
        return jsonResponse({ error: "Formato de usuario inválido (3-32 caracteres a-z, 0-9, ., _, -)." }, 400);
      }
      if (displayName.length < 2) {
        return jsonResponse({ error: "El nombre completo es obligatorio." }, 400);
      }
      if (!["ADMIN", "SUPERVISOR", "EMPLOYEE"].includes(role)) {
        return jsonResponse({ error: "Rol inválido." }, 400);
      }
      if (!isStrongPassword(tempPassword)) {
        return jsonResponse({ error: "La contraseña temporal debe tener mínimo 8 caracteres con letras y números." }, 400);
      }

      const { data: existingUser } = await adminClient
        .from("users")
        .select("id")
        .eq("username", username)
        .maybeSingle();
      if (existingUser) {
        return jsonResponse({ error: `El usuario @${username} ya existe en MATHERRAM.` }, 409);
      }

      const authEmail = `${username}@${INTERNAL_AUTH_DOMAIN}`;
      const { data: createdAuth, error: authErr } = await adminClient.auth.admin.createUser({
        email: authEmail,
        password: tempPassword,
        email_confirm: true,
        user_metadata: { username, display_name: displayName },
      });
      if (authErr || !createdAuth?.user) {
        const rawAuthErr = authErr?.message ?? "No se pudo crear la cuenta en Auth.";
        const friendlyAuthErr = rawAuthErr.toLowerCase().includes("already")
          ? `Ya existe una cuenta de autenticación para @${username}. Verifica Authentication -> Users o usa otro usuario.`
          : rawAuthErr;
        return jsonResponse({ error: friendlyAuthErr }, 400);
      }

      const userId = createdAuth.user.id;
      const { data: insertedProfile, error: profErr } = await adminClient
        .from("users")
        .insert({
          id: userId,
          username,
          display_name: displayName,
          role,
          active: true,
          status: "ACTIVE",
          must_change_password: true,
          approved_by_uid: staff.userId,
          approved_by_name: staff.displayName,
          approved_at: new Date().toISOString(),
          organization_id: staff.organizationId,
        })
        .select("*")
        .single();

      if (profErr) {
        await adminClient.auth.admin.deleteUser(userId);
        return jsonResponse({ error: sanitizeAdminError(profErr.message, "No se pudo registrar el perfil del empleado.") }, 500);
      }

      const { error: auditErr } = await adminClient.from("audit_logs").insert({
        id: `aud_${crypto.randomUUID().replace(/-/g, "")}`,
        action: "EMPLOYEE_CREATED",
        actor_uid: staff.userId,
        actor_name: staff.displayName,
        actor_role: staff.role,
        target_collection: "users",
        target_id: userId,
        summary: `Creó empleado @${username} con rol ${role}`,
        organization_id: staff.organizationId,
      });
      if (auditErr) {
        console.warn("[admin-users] audit_logs insert warning:", auditErr.message);
      }

      return jsonResponse({ user: insertedProfile }, 201);
    }

    if (action === "reset_password") {
      const targetUserId = String(body.targetUserId ?? "").trim();
      const newTemporaryPassword = String(body.newTemporaryPassword ?? "");
      if (!targetUserId || !isStrongPassword(newTemporaryPassword)) {
        return jsonResponse({ error: "Usuario o contraseña temporal inválida (mín. 8 caract. alfanuméricos)." }, 400);
      }

      const { data: targetProfile, error: targetErr } = await adminClient
        .from("users")
        .select("id, username, status")
        .eq("id", targetUserId)
        .eq("organization_id", staff.organizationId)
        .maybeSingle();
      if (targetErr) {
        return jsonResponse({ error: sanitizeAdminError(targetErr.message, "No se pudo consultar la cuenta.") }, 500);
      }
      if (!targetProfile || targetProfile.status === "DELETED") {
        return jsonResponse({ error: "Empleado no encontrado en esta organización." }, 404);
      }

      const { error: updAuthErr } = await adminClient.auth.admin.updateUserById(targetUserId, {
        password: newTemporaryPassword,
      });
      if (updAuthErr) {
        return jsonResponse({ error: sanitizeAdminError(updAuthErr.message, "No se pudo actualizar la contraseña.") }, 400);
      }

      const { error: updProfileErr } = await adminClient
        .from("users")
        .update({ must_change_password: true, updated_at: new Date().toISOString() })
        .eq("id", targetUserId)
        .eq("organization_id", staff.organizationId);
      if (updProfileErr) {
        return jsonResponse({ error: sanitizeAdminError(updProfileErr.message, "No se pudo actualizar el estado de contraseña.") }, 500);
      }

      const { error: signOutErr } = await adminClient.auth.admin.signOut(targetUserId, "global");
      if (signOutErr) {
        console.warn("[admin-users] reset_password signOut warning:", signOutErr.message);
      }

      const { error: auditErr } = await adminClient.from("audit_logs").insert({
        id: `aud_${crypto.randomUUID().replace(/-/g, "")}`,
        action: "ADMIN_RESET_PASSWORD",
        actor_uid: staff.userId,
        actor_name: staff.displayName,
        actor_role: staff.role,
        target_collection: "users",
        target_id: targetUserId,
        summary: `Restableció contraseña temporal de @${targetProfile.username}`,
        organization_id: staff.organizationId,
      });
      if (auditErr) {
        console.warn("[admin-users] audit_logs reset_password warning:", auditErr.message);
      }

      return jsonResponse({ updated: true, targetUserId, sessionsRevoked: !signOutErr }, 200);
    }

    if (action === "update_employee") {
      const targetUserId = String(body.targetUserId ?? "").trim();
      const displayName = String(body.displayName ?? "").trim();
      const role = String(body.role ?? "EMPLOYEE");
      const active = Boolean(body.active);
      const statusReason = body.statusReason ? String(body.statusReason).trim() : null;

      if (!targetUserId || displayName.length < 2 || !["ADMIN", "SUPERVISOR", "EMPLOYEE"].includes(role)) {
        return jsonResponse({ error: "Datos inválidos para actualizar cuenta." }, 400);
      }

      const { data: updatedUser, error: updErr } = await adminClient.rpc("fn_admin_update_employee", {
        p_org_id: staff.organizationId,
        p_actor_uid: staff.userId,
        p_target_uid: targetUserId,
        p_display_name: displayName,
        p_role: role,
        p_active: active,
        p_status_reason: statusReason,
      });

      if (updErr) {
        const msg = sanitizeAdminError(updErr.message, "No se pudo actualizar la cuenta.");
        const status = msg.includes("no encontrado")
          ? 404
          : msg.includes("al menos un Administrador")
            ? 409
            : 400;
        return jsonResponse({ error: msg }, status);
      }

      if (!active) {
        try {
          await adminClient.auth.admin.signOut(targetUserId, "global");
        } catch {
          // Best-effort session revocation
        }
      }

      return jsonResponse({ user: updatedUser }, 200);
    }

    if (action === "delete_user" || action === "delete_employee") {
      const targetUserId = String(body.targetUserId ?? "").trim();
      const reason = String(body.reason ?? "Baja definitiva de usuario desde Panel Administrativo").trim();
      if (!targetUserId) {
        return jsonResponse({ error: "Se requiere targetUserId." }, 400);
      }
      if (targetUserId === staff.userId) {
        return jsonResponse({ error: "No puedes eliminar tu propia cuenta de Administrador." }, 409);
      }

      const { data: deleteRes, error: delErr } = await adminClient.rpc("fn_admin_delete_user", {
        p_org_id: staff.organizationId,
        p_actor_uid: staff.userId,
        p_target_uid: targetUserId,
        p_reason: reason || "Baja definitiva de usuario desde Panel Administrativo",
      });
      if (delErr) {
        const msg = sanitizeAdminError(delErr.message, "No se pudo eliminar al usuario.");
        const status = msg.includes("no encontrado")
          ? 404
          : (msg.includes("al menos un Administrador") || msg.includes("propia cuenta"))
            ? 409
            : 400;
        return jsonResponse({ error: msg }, status);
      }

      try {
        await adminClient.auth.admin.signOut(targetUserId, "global");
      } catch {
        // Best-effort global session revocation
      }

      let authDeleted = true;
      let authDeleteWarning: string | null = null;
      const { error: authDelErr } = await adminClient.auth.admin.deleteUser(targetUserId);
      if (authDelErr) {
        const lowerMsg = (authDelErr.message ?? "").toLowerCase();
        if (!lowerMsg.includes("not found") && !lowerMsg.includes("no user")) {
          authDeleted = false;
          authDeleteWarning = authDelErr.message;
          return jsonResponse({
            error: `Se revocó el perfil operativo, pero falló eliminar la cuenta de autenticación: ${authDelErr.message}`,
          }, 500);
        }
      }

      return jsonResponse({
        deleted: true,
        targetUserId,
        deletionMode: String((deleteRes as Record<string, unknown> | null)?.deletion_mode ?? "TOMBSTONE"),
        idempotentReplay: Boolean((deleteRes as Record<string, unknown> | null)?.idempotent_replay ?? false),
        authDeleted,
        authDeleteWarning,
      }, 200);
    }

    if (action === "system_metrics") {
      const { data: dbMetrics, error: rpcErr } = await adminClient.rpc("fn_get_org_system_health_metrics", {
        p_org_id: staff.organizationId,
      });
      if (rpcErr) {
        return jsonResponse({ error: sanitizeAdminError(rpcErr.message, "No se pudieron consultar las métricas del sistema.") }, 500);
      }
      let driveQuota: Record<string, unknown>;
      try {
        driveQuota = await getDriveStorageQuota();
      } catch (err) {
        driveQuota = {
          configured: false,
          error: err instanceof Error ? err.message : "No disponible",
          limitBytes: 0,
          usageBytes: 0,
          usageInDriveBytes: 0,
          availableBytes: 0,
        };
      }
      return jsonResponse({ database: dbMetrics, drive: driveQuota }, 200);
    }

    if (action === "prune_storage") {
      const retentionDays = Number(body.retentionDays ?? 14);
      const { data: pruneData, error: pruneErr } = await adminClient.rpc("fn_admin_prune_ephemeral_tables", {
        p_retention_days: Number.isFinite(retentionDays) ? retentionDays : 14,
        p_org_id: staff.organizationId,
        p_actor_uid: staff.userId,
      });
      if (pruneErr) {
        return jsonResponse({ error: sanitizeAdminError(pruneErr.message, "No se pudo ejecutar la depuración de registros.") }, 500);
      }
      const { data: dbMetrics } = await adminClient.rpc("fn_get_org_system_health_metrics", {
        p_org_id: staff.organizationId,
      });
      return jsonResponse({ pruned: pruneData, database: dbMetrics ?? null }, 200);
    }

    return jsonResponse({ error: "Acción administrativa no reconocida." }, 400);
  } catch (err) {
    const raw = err instanceof Error ? err.message : "Error interno en admin-users.";
    console.error("[admin-users]", raw);
    return jsonResponse({ error: sanitizeAdminError(raw, "No se pudo completar la acción administrativa.") }, 500);
  }
});
