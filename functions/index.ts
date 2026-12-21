/**
 * MATHERRAM — Recepción de mercancía
 * Cloud Functions (Node.js / TypeScript - Gen 2) para control operativo, movimientos parciales,
 * notificaciones y seguridad de cuentas.
 */

import { onSchedule } from "firebase-functions/v2/scheduler";
import { onDocumentCreated, onDocumentUpdated } from "firebase-functions/v2/firestore";
import { onRequest } from "firebase-functions/v2/https";
import { initializeApp } from "firebase-admin/app";
import { getAuth } from "firebase-admin/auth";
import { getFirestore, FieldValue } from "firebase-admin/firestore";
import { getMessaging } from "firebase-admin/messaging";

initializeApp();

const DATABASE_ID = "ai-studio-android-matherra-4805bdc0-827b-450f-8789-658ef91718ee";
const db = getFirestore(DATABASE_ID);

export const cleanupExpiredCountLocks = onSchedule("every 5 minutes", async () => {
  const now = Date.now();
  const expiredLocksSnap = await db
    .collectionGroup("locks")
    .where("active", "==", true)
    .where("expiresAtEpochMs", "<=", now)
    .limit(200)
    .get();

  if (expiredLocksSnap.empty) return;

  const batch = db.batch();
  for (const lockDoc of expiredLocksSnap.docs) {
    const data = lockDoc.data();
    const invoiceId = data.invoiceId as string | undefined;
    const itemId = data.itemId as string | undefined;

    batch.update(lockDoc.ref, {
      active: false,
      updatedAt: FieldValue.serverTimestamp(),
    });

    if (invoiceId && itemId) {
      const itemRef = db.collection("invoices").doc(invoiceId).collection("items").doc(itemId);
      batch.update(itemRef, {
        status: "PENDING",
        lockedByUid: null,
        lockedByName: null,
        lockSessionId: null,
        lockExpiresAtEpochMs: null,
        updatedAt: FieldValue.serverTimestamp(),
      });
    }
  }

  await batch.commit();
});

/**
 * Recalcula de forma determinista los totales de una factura al cerrarse,
 * agregando movimientos parciales activos con respaldo hacia partidas heredadas.
 */
export const verifyInvoiceClosureTotals = onDocumentUpdated(
  {
    document: "invoices/{invoiceId}",
    database: DATABASE_ID,
  },
  async (event) => {
    const before = event.data?.before.data();
    const after = event.data?.after.data();
    if (!before || !after) return;

    const terminalStatuses = new Set(["CLOSED_CLEAN", "CLOSED_WITH_INCIDENTS"]);
    if (before.status === after.status || !terminalStatuses.has(after.status)) {
      return;
    }

    const invoiceId = event.params.invoiceId;
    const [itemsSnap, movementsSnap] = await Promise.all([
      db.collection("invoices").doc(invoiceId).collection("items").get(),
      db.collection("invoices").doc(invoiceId).collection("movements").get(),
    ]);

    const movementsByItem = new Map<string, Array<FirebaseFirestore.DocumentData>>();
    for (const mvDoc of movementsSnap.docs) {
      const mv = mvDoc.data();
      if (mv.status === "SUPERSEDED") continue;
      const itemId = String(mv.itemId || "");
      if (!itemId) continue;
      const arr = movementsByItem.get(itemId) || [];
      arr.push(mv);
      movementsByItem.set(itemId, arr);
    }

    let totalCodes = 0;
    let totalExpectedPieces = 0;
    let reviewedCodes = 0;
    let correctCodes = 0;
    let shortageCodes = 0;
    let overageCodes = 0;
    let totalReceivedPieces = 0;
    let totalShortagePieces = 0;
    let totalOveragePieces = 0;
    let totalShelfPieces = 0;
    let totalWarehousePieces = 0;
    let movementCount = 0;

    for (const doc of itemsSnap.docs) {
      const item = doc.data();
      if (item.excludedNonInventory === true) continue;

      totalCodes++;
      const expected = Number(item.expectedQuantity ?? 0);
      totalExpectedPieces += expected;

      const itemMovements = movementsByItem.get(doc.id) || [];
      if (itemMovements.length > 0) {
        movementCount += itemMovements.length;
        reviewedCodes++;
        const received = itemMovements.reduce((sum, mv) => sum + Number(mv.receivedQuantity ?? 0), 0);
        const shelf = itemMovements.reduce((sum, mv) => sum + Number(mv.shelfQuantity ?? 0), 0);
        const warehouse = itemMovements.reduce((sum, mv) => sum + Number(mv.warehouseQuantity ?? 0), 0);
        const diff = received - expected;

        totalReceivedPieces += received;
        totalShelfPieces += shelf;
        totalWarehousePieces += warehouse;

        if (diff === 0) {
          correctCodes++;
        } else if (diff < 0) {
          shortageCodes++;
          totalShortagePieces += Math.abs(diff);
        } else {
          overageCodes++;
          totalOveragePieces += diff;
        }
      } else if (item.status === "EXACT" || item.status === "DISCREPANCY" || item.status === "PARTIAL") {
        reviewedCodes++;
        const received = Number(item.receivedQuantity ?? 0);
        const shelf = Number(item.shelfQuantity ?? 0);
        const warehouse = Math.max(0, received - shelf);
        const diff = received - expected;

        totalReceivedPieces += received;
        totalShelfPieces += shelf;
        totalWarehousePieces += warehouse;

        if (diff === 0) {
          correctCodes++;
        } else if (diff < 0) {
          shortageCodes++;
          totalShortagePieces += Math.abs(diff);
        } else {
          overageCodes++;
          totalOveragePieces += diff;
        }
      }
    }

    const discrepancyCodes = shortageCodes + overageCodes;
    const pendingCodes = Math.max(0, totalCodes - reviewedCodes);
    const canonicalStatus = discrepancyCodes === 0 ? "CLOSED_CLEAN" : "CLOSED_WITH_INCIDENTS";

    if (
      after.totalShortagePieces !== totalShortagePieces ||
      after.totalOveragePieces !== totalOveragePieces ||
      after.status !== canonicalStatus ||
      after.totalReceivedPieces !== totalReceivedPieces
    ) {
      await event.data!.after.ref.update({
        status: canonicalStatus,
        totalCodes,
        totalExpectedPieces,
        reviewedCodes,
        partialCodes: 0,
        correctCodes,
        shortageCodes,
        overageCodes,
        discrepancyCodes,
        pendingCodes,
        totalReceivedPieces,
        totalShortagePieces,
        totalOveragePieces,
        totalShelfPieces,
        totalWarehousePieces,
        movementCount,
        updatedAt: FieldValue.serverTimestamp(),
      });
    }
  }
);

/**
 * Revoca tokens de actualización de Firebase Auth inmediatamente cuando un usuario
 * es desactivado, suspendido o rechazado.
 */
export const syncUserDeactivationRevoke = onDocumentUpdated(
  {
    document: "users/{userId}",
    database: DATABASE_ID,
  },
  async (event) => {
    const before = event.data?.before.data();
    const after = event.data?.after.data();
    if (!before || !after) return;

    const wasActive = before.active === true;
    const becameBlocked =
      after.active === false ||
      after.status === "SUSPENDED" ||
      after.status === "REJECTED";

    if (wasActive && becameBlocked) {
      await getAuth().revokeRefreshTokens(event.params.userId);
    }
  }
);

/**
 * Envía notificación push FCM (privada para pantalla bloqueada) a Administradores
 * cuando se crea una nueva solicitud pública de acceso.
 */
export const onAccessRequestCreated = onDocumentCreated(
  {
    document: "accessRequests/{userId}",
    database: DATABASE_ID,
  },
  async (event) => {
    const req = event.data?.data();
    if (!req) return;

    const adminsSnap = await db
      .collection("users")
      .where("organizationId", "==", "matherram")
      .where("role", "==", "ADMIN")
      .where("active", "==", true)
      .get();

    const tokens = adminsSnap.docs
      .map((d) => String(d.data().fcmToken || "").trim())
      .filter((t) => t.length > 0);

    if (tokens.length === 0) return;

    await getMessaging().sendEachForMulticast({
      tokens,
      data: {
        type: "ACCESS_REQUEST",
        title: "Nueva solicitud de acceso en MATHERRAM",
        body: "Un usuario solicitó autorización para ingresar al sistema.",
        referenceId: event.params.userId,
      },
      android: {
        priority: "high",
      },
    });
  }
);

export const adminResetEmployeePassword = onRequest(async (req, res) => {
  if (req.method !== "POST") {
    res.status(405).json({ error: "Método no permitido." });
    return;
  }

  const authHeader = req.headers.authorization || "";
  if (!authHeader.startsWith("Bearer ")) {
    res.status(401).json({ error: "Falta token de autenticación." });
    return;
  }

  try {
    const idToken = authHeader.slice(7).trim();
    const decoded = await getAuth().verifyIdToken(idToken, true);
    const callerSnap = await db.collection("users").doc(decoded.uid).get();
    const caller = callerSnap.data();

    if (!caller || caller.active !== true || caller.role !== "ADMIN") {
      res.status(403).json({ error: "Solo un administrador activo puede restablecer contraseñas." });
      return;
    }

    const { targetUid, newPassword } = req.body || {};
    if (typeof targetUid !== "string" || !targetUid.trim()) {
      res.status(400).json({ error: "Identificador de empleado inválido." });
      return;
    }
    if (
      typeof newPassword !== "string" ||
      newPassword.length < 8 ||
      !/[a-zA-Z]/.test(newPassword) ||
      !/[0-9]/.test(newPassword)
    ) {
      res.status(400).json({ error: "La contraseña debe tener al menos 8 caracteres combinando letras y números." });
      return;
    }

    const targetRef = db.collection("users").doc(targetUid);
    const targetSnap = await targetRef.get();
    if (!targetSnap.exists) {
      res.status(404).json({ error: "Cuenta de empleado no encontrada." });
      return;
    }

    await getAuth().updateUser(targetUid, { password: newPassword });
    await getAuth().revokeRefreshTokens(targetUid);
    await targetRef.update({
      mustChangePassword: true,
      updatedAt: FieldValue.serverTimestamp(),
    });

    const targetData = targetSnap.data();
    await db.collection("auditLogs").add({
      action: "EMPLOYEE_PASSWORD_RESET",
      actorUid: decoded.uid,
      actorName: String(caller.displayName || "Administrador"),
      actorRole: "ADMIN",
      targetCollection: "users",
      targetId: targetUid,
      summary: `Contraseña restablecida para @${String(targetData?.username || targetUid)}.`,
      organizationId: "matherram",
      createdAt: FieldValue.serverTimestamp(),
    });

    res.status(200).json({ ok: true });
  } catch (err) {
    console.error("adminResetEmployeePassword error", err);
    res.status(500).json({ error: "No fue posible completar el restablecimiento de contraseña." });
  }
});
