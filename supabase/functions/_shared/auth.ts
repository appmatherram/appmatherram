import { createClient, SupabaseClient } from "https://esm.sh/@supabase/supabase-js@2.49.1";

export interface AuthenticatedStaff {
  userId: string;
  username: string;
  displayName: string;
  role: "ADMIN" | "SUPERVISOR" | "EMPLOYEE";
  organizationId: string;
}

export function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
    },
  });
}

export function createServiceAdminClient(): SupabaseClient {
  const url = Deno.env.get("SUPABASE_URL") ?? "";
  const serviceKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") ?? "";
  if (!url || !serviceKey) {
    throw new Error("Missing SUPABASE_URL or SUPABASE_SERVICE_ROLE_KEY in Edge runtime.");
  }
  return createClient(url, serviceKey, {
    auth: { persistSession: false, autoRefreshToken: false },
  });
}

export async function requireStaffUser(
  req: Request,
  allowedRoles: Array<"ADMIN" | "SUPERVISOR" | "EMPLOYEE"> = ["ADMIN", "SUPERVISOR", "EMPLOYEE"],
): Promise<{ staff: AuthenticatedStaff; adminClient: SupabaseClient } | Response> {
  const authHeader = req.headers.get("Authorization") ?? "";
  if (!authHeader.startsWith("Bearer ")) {
    return jsonResponse({ error: "Autenticación requerida." }, 401);
  }
  const jwt = authHeader.slice(7).trim();
  if (!jwt) {
    return jsonResponse({ error: "Token de sesión vacío." }, 401);
  }

  const adminClient = createServiceAdminClient();
  const { data: authData, error: authError } = await adminClient.auth.getUser(jwt);
  if (authError || !authData?.user) {
    return jsonResponse({ error: "Sesión inválida o expirada." }, 401);
  }

  const { data: profile, error: profileError } = await adminClient
    .from("users")
    .select("id, username, display_name, role, active, status, organization_id")
    .eq("id", authData.user.id)
    .maybeSingle();

  if (profileError || !profile) {
    return jsonResponse({ error: "Perfil operativo no registrado." }, 403);
  }
  if (!profile.active || profile.status !== "ACTIVE") {
    return jsonResponse({ error: "Cuenta suspendida o pendiente de autorización." }, 403);
  }
  const role = profile.role as "ADMIN" | "SUPERVISOR" | "EMPLOYEE";
  if (!allowedRoles.includes(role)) {
    return jsonResponse({ error: "Permisos insuficientes para esta operación." }, 403);
  }

  return {
    staff: {
      userId: profile.id,
      username: profile.username,
      displayName: profile.display_name,
      role,
      organizationId: profile.organization_id || "matherram",
    },
    adminClient,
  };
}
