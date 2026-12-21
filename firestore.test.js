const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ORG_ID = "matherram";

const ADMIN_UID = "admin_001";
const SUP_UID = "sup_maria_002";
const EMP1_UID = "emp_juan_003";
const EMP2_UID = "emp_pedro_004";
const INACTIVE_UID = "emp_baja_005";
const PENDING_UID = "pending_new_006";
const OUTSIDER_UID = "outsider_999";

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

function pastDate(msAgo = 2000) {
  return new Date(Date.now() - msAgo);
}

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

async function seedCoreStaff() {
  const created = pastDate(20000);
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const db = ctx.firestore();
    await db.collection("config").doc("bootstrapLock").set({
      adminUid: ADMIN_UID,
      organizationId: ORG_ID,
      initializedAt: created,
    });
    await db.collection("users").doc(ADMIN_UID).set({
      userId: ADMIN_UID,
      username: "admin.almacen",
      displayName: "Carlos Mendoza",
      role: "ADMIN",
      active: true,
      status: "ACTIVE",
      mustChangePassword: false,
      organizationId: ORG_ID,
      createdAt: created,
      updatedAt: created,
    });
    await db.collection("users").doc(SUP_UID).set({
      userId: SUP_UID,
      username: "maria.sup",
      displayName: "María Supervisor",
      role: "SUPERVISOR",
      active: true,
      status: "ACTIVE",
      mustChangePassword: false,
      organizationId: ORG_ID,
      createdAt: created,
      updatedAt: created,
    });
    await db.collection("users").doc(EMP1_UID).set({
      userId: EMP1_UID,
      username: "juan.almacen",
      displayName: "Juan Almacén",
      role: "EMPLOYEE",
      active: true,
      status: "ACTIVE",
      mustChangePassword: false,
      organizationId: ORG_ID,
      createdAt: created,
      updatedAt: created,
    });
    await db.collection("users").doc(EMP2_UID).set({
      userId: EMP2_UID,
      username: "pedro.almacen",
      displayName: "Pedro Almacén",
      role: "EMPLOYEE",
      active: true,
      status: "ACTIVE",
      mustChangePassword: false,
      organizationId: ORG_ID,
      createdAt: created,
      updatedAt: created,
    });
    await db.collection("users").doc(INACTIVE_UID).set({
      userId: INACTIVE_UID,
      username: "baja.emp",
      displayName: "Ex Empleado",
      role: "EMPLOYEE",
      active: false,
      status: "SUSPENDED",
      mustChangePassword: false,
      organizationId: ORG_ID,
      createdAt: created,
      updatedAt: created,
    });
  });
}

function makeInvoicePayload(overrides = {}) {
  const ts = pastDate(5000);
  return {
    organizationId: ORG_ID,
    folio: "FAC-2026-001",
    supplierName: "Truper Herramientas SA de CV",
    invoiceDate: "2026-12-09",
    sourceType: "PDF",
    fileSha256: "a".repeat(64),
    pdfFileName: "fac_001.pdf",
    pageCount: 2,
    status: "PENDING_RECEPTION",
    totalCodes: 2,
    totalExpectedPieces: 30,
    reviewedCodes: 0,
    partialCodes: 0,
    correctCodes: 0,
    shortageCodes: 0,
    overageCodes: 0,
    discrepancyCodes: 0,
    pendingCodes: 2,
    totalReceivedPieces: 0,
    totalShortagePieces: 0,
    totalOveragePieces: 0,
    totalShelfPieces: 0,
    totalWarehousePieces: 0,
    movementCount: 0,
    participantUids: [],
    participantNames: [],
    reopenCount: 0,
    createdByUid: SUP_UID,
    createdByName: "María Supervisor",
    createdAt: ts,
    updatedAt: ts,
    ...overrides,
  };
}

function makeItemPayload(invoiceId, overrides = {}) {
  const ts = pastDate(5000);
  return {
    invoiceId,
    organizationId: ORG_ID,
    lineNumber: 1,
    sourcePage: 1,
    productCode: "00145",
    description: "Martillo de uña 16 oz mango fibra",
    unitOfMeasure: "PZA",
    expectedQuantity: 10,
    doubtfulData: false,
    consolidatedCount: 1,
    movementCount: 0,
    status: "PENDING",
    zeroConfirmed: false,
    version: 1,
    createdAt: ts,
    updatedAt: ts,
    ...overrides,
  };
}

// 1. UNAUTHENTICATED, NON-STAFF & DEACTIVATED BLOCKING
test("Unauthenticated, non-staff, and deactivated users cannot read or write operational collections", async () => {
  await seedCoreStaff();
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  const outsiderDb = testEnv.authenticatedContext(OUTSIDER_UID).firestore();
  const inactiveDb = testEnv.authenticatedContext(INACTIVE_UID).firestore();

  await assertFails(unauthDb.collection("invoices").where("organizationId", "==", ORG_ID).get());
  await assertFails(outsiderDb.collection("invoices").where("organizationId", "==", ORG_ID).get());
  await assertFails(inactiveDb.collection("invoices").where("organizationId", "==", ORG_ID).get());
  await assertFails(inactiveDb.collection("products").where("organizationId", "==", ORG_ID).get());
  await assertFails(inactiveDb.collection("receptionMovements").where("organizationId", "==", ORG_ID).get());
  await assertFails(outsiderDb.collection("users").doc(EMP1_UID).get());
});

// 2. NO PUBLIC FIRST-ADMIN HIJACK; ONLY EXISTING ACTIVE ADMIN CAN PROVISION STAFF/ADMINS
test("First/public users cannot self-bootstrap as ADMIN or write bootstrapLock; existing active Admin keeps full privileges", async () => {
  const ts = pastDate(2000);
  const attackerDb = testEnv.authenticatedContext(OUTSIDER_UID).firestore();

  // Even on a completely empty database, a public user cannot claim config/bootstrapLock
  await assertFails(
    attackerDb.collection("config").doc("bootstrapLock").set({
      adminUid: OUTSIDER_UID,
      organizationId: ORG_ID,
      initializedAt: ts,
    })
  );

  // Even via atomic batch, a public user cannot self-create an ADMIN/ACTIVE profile
  const attackBatch = attackerDb.batch();
  attackBatch.set(attackerDb.collection("config").doc("bootstrapLock"), {
    adminUid: OUTSIDER_UID,
    organizationId: ORG_ID,
    initializedAt: ts,
  });
  attackBatch.set(attackerDb.collection("users").doc(OUTSIDER_UID), {
    userId: OUTSIDER_UID,
    username: "atacante",
    displayName: "Atacante",
    role: "ADMIN",
    active: true,
    status: "ACTIVE",
    mustChangePassword: false,
    organizationId: ORG_ID,
    createdAt: ts,
    updatedAt: ts,
  });
  await assertFails(attackBatch.commit());

  await assertFails(
    attackerDb.collection("users").doc(OUTSIDER_UID).set({
      userId: OUTSIDER_UID,
      username: "atacante",
      displayName: "Atacante",
      role: "ADMIN",
      active: true,
      status: "ACTIVE",
      mustChangePassword: false,
      organizationId: ORG_ID,
      createdAt: ts,
      updatedAt: ts,
    })
  );

  // An existing Admin provisioned out-of-band retains full administrative privileges
  await seedCoreStaff();
  const existingAdminDb = testEnv.authenticatedContext(ADMIN_UID).firestore();

  await assertSucceeds(
    existingAdminDb.collection("users").doc("emp_new_010").set({
      userId: "emp_new_010",
      username: "nuevo.emp",
      displayName: "Nuevo Empleado",
      role: "EMPLOYEE",
      active: true,
      status: "ACTIVE",
      mustChangePassword: true,
      organizationId: ORG_ID,
      createdAt: ts,
      updatedAt: ts,
    })
  );

  const newEmpDb = testEnv.authenticatedContext("emp_new_010").firestore();
  await assertFails(
    newEmpDb.collection("users").doc("emp_extra").set({
      userId: "emp_extra",
      username: "extra.emp",
      displayName: "Extra",
      role: "EMPLOYEE",
      active: true,
      status: "ACTIVE",
      mustChangePassword: true,
      organizationId: ORG_ID,
      createdAt: ts,
      updatedAt: ts,
    })
  );
});

// 2b. PUBLIC SELF-REGISTRATION -> PENDING_AUTHORIZATION / REJECTED / SUSPENDED BLOCKING
test("Pending, rejected, and suspended users cannot access protected collections; Admin approval grants access", async () => {
  await seedCoreStaff();
  const ts = pastDate(2000);
  const pendingDb = testEnv.authenticatedContext(PENDING_UID).firestore();
  const adminDb = testEnv.authenticatedContext(ADMIN_UID).firestore();

  // Cannot self-register directly as active or ADMIN
  await assertFails(
    pendingDb.collection("users").doc(PENDING_UID).set({
      userId: PENDING_UID,
      username: "luis.nuevo",
      displayName: "Luis Nuevo",
      role: "EMPLOYEE",
      active: true,
      status: "ACTIVE",
      mustChangePassword: false,
      organizationId: ORG_ID,
      createdAt: ts,
      updatedAt: ts,
    })
  );

  // Valid public registration creates PENDING_AUTHORIZATION user + accessRequest + notification
  await assertSucceeds(
    pendingDb.collection("users").doc(PENDING_UID).set({
      userId: PENDING_UID,
      username: "luis.nuevo",
      displayName: "Luis Nuevo",
      role: "EMPLOYEE",
      active: false,
      status: "PENDING_AUTHORIZATION",
      mustChangePassword: false,
      organizationId: ORG_ID,
      createdAt: ts,
      updatedAt: ts,
    })
  );
  await assertSucceeds(
    pendingDb.collection("accessRequests").doc(PENDING_UID).set({
      userId: PENDING_UID,
      username: "luis.nuevo",
      displayName: "Luis Nuevo",
      status: "PENDING_AUTHORIZATION",
      organizationId: ORG_ID,
      createdAt: ts,
      updatedAt: ts,
    })
  );
  await assertSucceeds(
    pendingDb.collection("notifications").doc("not_access_006").set({
      targetRole: "ADMIN",
      type: "ACCESS_REQUEST",
      title: "Nueva solicitud de acceso",
      body: "Luis Nuevo (@luis.nuevo) solicita autorización de ingreso.",
      referenceCollection: "accessRequests",
      referenceId: PENDING_UID,
      readByUids: [],
      createdByUid: PENDING_UID,
      organizationId: ORG_ID,
      createdAt: ts,
    })
  );

  // Pending user CAN read own profile/request to check status, CANNOT access operational collections or escalate self
  await assertSucceeds(pendingDb.collection("users").doc(PENDING_UID).get());
  await assertSucceeds(pendingDb.collection("accessRequests").doc(PENDING_UID).get());
  await assertFails(pendingDb.collection("invoices").where("organizationId", "==", ORG_ID).get());
  await assertFails(pendingDb.collection("products").where("organizationId", "==", ORG_ID).get());
  await assertFails(pendingDb.collection("receptionMovements").where("organizationId", "==", ORG_ID).get());
  await assertFails(pendingDb.collection("evidencePhotos").where("organizationId", "==", ORG_ID).get());
  await assertFails(pendingDb.collection("incidents").where("organizationId", "==", ORG_ID).get());
  await assertFails(pendingDb.collection("settings").doc("warehouse_default").get());
  await assertFails(pendingDb.collection("notifications").where("organizationId", "==", ORG_ID).get());
  await assertFails(
    pendingDb.collection("users").doc(PENDING_UID).update({
      active: true,
      status: "ACTIVE",
      updatedAt: pastDate(500),
    })
  );

  // Admin rejects another public request -> REJECTED user remains strictly blocked from protected data
  const rejectedUid = "rejected_007";
  const rejectedDb = testEnv.authenticatedContext(rejectedUid).firestore();
  await assertSucceeds(
    rejectedDb.collection("users").doc(rejectedUid).set({
      userId: rejectedUid,
      username: "rechazado.emp",
      displayName: "Usuario Rechazado",
      role: "EMPLOYEE",
      active: false,
      status: "PENDING_AUTHORIZATION",
      mustChangePassword: false,
      organizationId: ORG_ID,
      createdAt: ts,
      updatedAt: ts,
    })
  );
  await assertSucceeds(
    adminDb.collection("users").doc(rejectedUid).update({
      active: false,
      status: "REJECTED",
      statusReason: "No pertenece a almacén",
      rejectedByUid: ADMIN_UID,
      rejectedByName: "Carlos Mendoza",
      updatedAt: pastDate(400),
    })
  );
  await assertFails(rejectedDb.collection("invoices").where("organizationId", "==", ORG_ID).get());
  await assertFails(rejectedDb.collection("products").where("organizationId", "==", ORG_ID).get());
  await assertFails(rejectedDb.collection("evidencePhotos").where("organizationId", "==", ORG_ID).get());
  await assertFails(rejectedDb.collection("incidents").where("organizationId", "==", ORG_ID).get());
  await assertFails(rejectedDb.collection("settings").doc("warehouse_default").get());

  // Admin approves pending user -> user can now read invoices & products
  await assertSucceeds(
    adminDb.collection("users").doc(PENDING_UID).update({
      role: "EMPLOYEE",
      active: true,
      status: "ACTIVE",
      approvedByUid: ADMIN_UID,
      approvedByName: "Carlos Mendoza",
      approvedAt: pastDate(500),
      updatedAt: pastDate(500),
    })
  );
  await assertSucceeds(
    adminDb.collection("accessRequests").doc(PENDING_UID).update({
      status: "ACTIVE",
      assignedRole: "EMPLOYEE",
      reviewedByUid: ADMIN_UID,
      reviewedByName: "Carlos Mendoza",
      updatedAt: pastDate(500),
    })
  );
  await assertSucceeds(pendingDb.collection("invoices").where("organizationId", "==", ORG_ID).get());
  await assertSucceeds(pendingDb.collection("products").where("organizationId", "==", ORG_ID).get());

  // Admin suspends user -> access is immediately revoked across all protected collections
  await assertSucceeds(
    adminDb.collection("users").doc(PENDING_UID).update({
      active: false,
      status: "SUSPENDED",
      statusReason: "Baja temporal",
      suspendedByUid: ADMIN_UID,
      suspendedByName: "Carlos Mendoza",
      updatedAt: pastDate(200),
    })
  );
  await assertFails(pendingDb.collection("invoices").where("organizationId", "==", ORG_ID).get());
  await assertFails(pendingDb.collection("products").where("organizationId", "==", ORG_ID).get());
  await assertFails(pendingDb.collection("evidencePhotos").where("organizationId", "==", ORG_ID).get());
  await assertFails(pendingDb.collection("incidents").where("organizationId", "==", ORG_ID).get());
  await assertFails(pendingDb.collection("settings").doc("warehouse_default").get());
});

// 3. USER SELF-UPDATE & ADMIN ROLE MANAGEMENT BOUNDS
test("Users can update own displayName/mustChangePassword/fcmToken only; cannot escalate role; admin cannot alter own role or username", async () => {
  await seedCoreStaff();
  const emp1Db = testEnv.authenticatedContext(EMP1_UID).firestore();
  const adminDb = testEnv.authenticatedContext(ADMIN_UID).firestore();

  await assertSucceeds(
    emp1Db.collection("users").doc(EMP1_UID).update({
      displayName: "Juan Pérez Almacén",
      mustChangePassword: false,
      fcmToken: "fcm_tok_abc123",
      updatedAt: pastDate(1000),
    })
  );

  await assertFails(
    emp1Db.collection("users").doc(EMP1_UID).update({
      role: "ADMIN",
      updatedAt: pastDate(1000),
    })
  );

  await assertFails(
    adminDb.collection("users").doc(ADMIN_UID).update({
      role: "EMPLOYEE",
      active: false,
      updatedAt: pastDate(1000),
    })
  );

  await assertFails(
    adminDb.collection("users").doc(EMP1_UID).update({
      username: "otro.usuario",
      updatedAt: pastDate(1000),
    })
  );

  await assertSucceeds(
    adminDb.collection("users").doc(EMP1_UID).update({
      displayName: "Juan Supervisor",
      role: "SUPERVISOR",
      active: true,
      status: "ACTIVE",
      updatedAt: pastDate(1000),
    })
  );
});

// 4. MASTER PRODUCT CATALOG RBAC (SUPERVISOR/ADMIN WRITE; EMPLOYEE READ-ONLY)
test("Supervisor/Admin can import and update MasterProducts and ProductCodes; Employee can search/read only", async () => {
  await seedCoreStaff();
  const supDb = testEnv.authenticatedContext(SUP_UID).firestore();
  const emp1Db = testEnv.authenticatedContext(EMP1_UID).firestore();
  const ts = pastDate(1500);

  const productPayload = {
    internalProductId: "prod_00145",
    productName: "Llave combinada de 19 mm.",
    originalCode1: "00145",
    originalCode2: "7501206600145",
    normalizedCode1: "00145",
    normalizedCode2: "7501206600145",
    identifiedProviderCode: "00145",
    identifiedBarcode: "7501206600145",
    identifiedBarcodeFormat: "EAN_13",
    additionalEquivalences: [],
    normalizedAllCodes: ["00145", "7501206600145"],
    searchTokens: ["llave", "combinada", "19", "mm", "00145"],
    unitOfMeasure: "PZA",
    active: true,
    hasCorruptedCode: false,
    modificationCount: 0,
    organizationId: ORG_ID,
    createdAt: ts,
    updatedAt: ts,
  };

  await assertFails(emp1Db.collection("products").doc("prod_00145").set(productPayload));
  await assertSucceeds(supDb.collection("products").doc("prod_00145").set(productPayload));
  await assertSucceeds(
    supDb.collection("productCodes").doc("code_00145").set({
      normalizedCode: "00145",
      rawCode: "00145",
      internalProductId: "prod_00145",
      codeKind: "PROVIDER_CODE",
      active: true,
      organizationId: ORG_ID,
      createdAt: ts,
      updatedAt: ts,
    })
  );
  await assertSucceeds(
    emp1Db.collection("products")
      .where("organizationId", "==", ORG_ID)
      .where("searchTokens", "array-contains", "llave")
      .get()
  );
  await assertFails(supDb.collection("products").doc("prod_00145").delete());
});

// 5. INVOICE IMPORT, QUERY ALIGNMENT & EMPLOYEE IMPORT BLOCKING
test("Supervisor creates invoice & items; employee cannot import invoices; unfiltered list fails", async () => {
  await seedCoreStaff();
  const supDb = testEnv.authenticatedContext(SUP_UID).firestore();
  const emp1Db = testEnv.authenticatedContext(EMP1_UID).firestore();

  await assertFails(
    emp1Db.collection("invoices").doc("inv_blocked").set(makeInvoicePayload({ createdByUid: EMP1_UID }))
  );

  await assertSucceeds(
    supDb.collection("invoices").doc("inv_001").set(makeInvoicePayload())
  );
  await assertSucceeds(
    supDb.collection("invoices").doc("inv_001").collection("items").doc("itm_1").set(makeItemPayload("inv_001"))
  );

  await assertSucceeds(
    emp1Db.collection("invoices").where("organizationId", "==", ORG_ID).get()
  );
  await assertFails(emp1Db.collection("invoices").get());
});

// 6. CONCURRENT MULTI-EMPLOYEE PARTIAL MOVEMENTS + ANTI-OVERWRITE + WAREHOUSE/EVIDENCE/LOT PROTECTION
test("Two employees submit partial movements concurrently on same product without overwriting; cannot shrink prior counts or delete evidence", async () => {
  await seedCoreStaff();
  const supDb = testEnv.authenticatedContext(SUP_UID).firestore();
  const emp1Db = testEnv.authenticatedContext(EMP1_UID).firestore();
  const emp2Db = testEnv.authenticatedContext(EMP2_UID).firestore();
  const ts = pastDate(1000);

  await supDb.collection("invoices").doc("inv_002").set(
    makeInvoicePayload({ totalCodes: 1, pendingCodes: 1, totalExpectedPieces: 100 })
  );
  await supDb.collection("invoices").doc("inv_002").collection("items").doc("itm_1").set(
    makeItemPayload("inv_002", { expectedQuantity: 100 })
  );

  // Emp1 counts first partial arrival: 40 total (10 shelf + 30 in Bodega M2 with mandatory evidencePhotoId)
  await assertSucceeds(
    emp1Db.collection("invoices").doc("inv_002").collection("movements").doc("mv_emp1_1").set({
      operationId: "op_mv_emp1_1",
      invoiceId: "inv_002",
      invoiceFolio: "FAC-2026-001",
      itemId: "itm_1",
      providerCode: "00145",
      invoiceDescription: "Martillo de uña 16 oz",
      expectedInvoiceQuantity: 100,
      receivedQuantity: 40,
      shelfQuantity: 10,
      warehouseQuantity: 30,
      allocations: [
        {
          warehouseId: "M2",
          warehouseName: "Bodega M2",
          quantity: 30,
          boxOrLotId: "CAJA-A",
          evidencePhotoId: "ph_001",
          evidenceStoragePath: "matherram/evidence/inv_002/ph_001.jpg",
        },
      ],
      warehouseIds: ["M2"],
      evidencePhotoIds: ["ph_001"],
      boxOrLotId: "CAJA-A",
      employeeUid: EMP1_UID,
      employeeName: "Juan Almacén",
      receivedAtDeviceMs: Date.now() - 2000,
      accommodatedAtDeviceMs: Date.now() - 1000,
      recordType: "PARTIAL_RECEPTION",
      status: "CONFIRMED",
      organizationId: ORG_ID,
      createdAt: ts,
      updatedAt: ts,
    })
  );
  await assertSucceeds(
    emp1Db.collection("evidencePhotos").doc("ph_001").set({
      photoId: "ph_001",
      invoiceId: "inv_002",
      itemId: "itm_1",
      movementId: "mv_emp1_1",
      productCode: "00145",
      warehouseId: "M2",
      boxOrLotId: "CAJA-A",
      storedQuantity: 30,
      employeeUid: EMP1_UID,
      employeeName: "Juan Almacén",
      storagePath: "matherram/evidence/inv_002/ph_001.jpg",
      compressedBytes: 145000,
      widthPx: 1024,
      heightPx: 768,
      legibilityExceptionUsed: false,
      status: "CONFIRMED",
      organizationId: ORG_ID,
      createdAt: ts,
    })
  );
  await assertSucceeds(
    emp1Db.collection("invoices").doc("inv_002").collection("physicalLots").doc("itm_1__caja_a").set({
      invoiceId: "inv_002",
      itemId: "itm_1",
      lotKey: "itm_1__caja_a",
      rawLotLabel: "CAJA-A",
      status: "CONFIRMED",
      reservedByUid: EMP1_UID,
      reservedByName: "Juan Almacén",
      operationId: "op_mv_emp1_1",
      quantity: 30,
      organizationId: ORG_ID,
      createdAt: ts,
      updatedAt: ts,
    })
  );
  await assertSucceeds(
    emp1Db.collection("invoices").doc("inv_002").collection("items").doc("itm_1").update({
      status: "PARTIAL",
      receivedQuantity: 40,
      shelfQuantity: 10,
      warehouseQuantity: 30,
      difference: -60,
      movementCount: 1,
      zeroConfirmed: false,
      countedByUid: EMP1_UID,
      countedByName: "Juan Almacén",
      countedAt: ts,
      warehouseSummary: "Bodega M2 (30)",
      lastOperationId: "op_mv_emp1_1",
      version: 2,
      updatedAt: ts,
    })
  );

  // Emp2 simultaneously counts 60 more (all on shelf -> 0 allocations needed): accumulated 40+60=100 EXACT!
  await assertSucceeds(
    emp2Db.collection("invoices").doc("inv_002").collection("movements").doc("mv_emp2_1").set({
      operationId: "op_mv_emp2_1",
      invoiceId: "inv_002",
      invoiceFolio: "FAC-2026-001",
      itemId: "itm_1",
      providerCode: "00145",
      invoiceDescription: "Martillo de uña 16 oz",
      expectedInvoiceQuantity: 100,
      receivedQuantity: 60,
      shelfQuantity: 60,
      warehouseQuantity: 0,
      allocations: [],
      warehouseIds: [],
      evidencePhotoIds: [],
      employeeUid: EMP2_UID,
      employeeName: "Pedro Almacén",
      receivedAtDeviceMs: Date.now() - 1000,
      accommodatedAtDeviceMs: Date.now() - 500,
      recordType: "PARTIAL_RECEPTION",
      status: "CONFIRMED",
      organizationId: ORG_ID,
      createdAt: ts,
      updatedAt: ts,
    })
  );
  await assertSucceeds(
    emp2Db.collection("invoices").doc("inv_002").collection("items").doc("itm_1").update({
      status: "EXACT",
      receivedQuantity: 100,
      shelfQuantity: 70,
      warehouseQuantity: 30,
      difference: 0,
      movementCount: 2,
      zeroConfirmed: false,
      countedByUid: EMP2_UID,
      countedByName: "Pedro Almacén",
      countedAt: ts,
      warehouseSummary: "Bodega M2 (30)",
      lastOperationId: "op_mv_emp2_1",
      version: 3,
      updatedAt: ts,
    })
  );

  // Duplicate physical lot CAJA-A cannot be recounted/overwritten
  await assertFails(
    emp2Db.collection("invoices").doc("inv_002").collection("physicalLots").doc("itm_1__caja_a").set({
      invoiceId: "inv_002",
      itemId: "itm_1",
      lotKey: "itm_1__caja_a",
      rawLotLabel: "CAJA-A",
      status: "CONFIRMED",
      reservedByUid: EMP2_UID,
      reservedByName: "Pedro Almacén",
      operationId: "op_dup_lot",
      quantity: 30,
      organizationId: ORG_ID,
      createdAt: ts,
      updatedAt: ts,
    })
  );

  // Movement with warehouseQuantity > 0 and empty allocations MUST fail
  await assertFails(
    emp2Db.collection("invoices").doc("inv_002").collection("movements").doc("mv_bad_alloc").set({
      operationId: "op_bad_alloc",
      invoiceId: "inv_002",
      invoiceFolio: "FAC-2026-001",
      itemId: "itm_1",
      providerCode: "00145",
      invoiceDescription: "Martillo",
      expectedInvoiceQuantity: 100,
      receivedQuantity: 20,
      shelfQuantity: 5,
      warehouseQuantity: 15,
      allocations: [],
      warehouseIds: [],
      evidencePhotoIds: [],
      employeeUid: EMP2_UID,
      employeeName: "Pedro Almacén",
      receivedAtDeviceMs: Date.now() - 500,
      accommodatedAtDeviceMs: Date.now() - 500,
      recordType: "PARTIAL_RECEPTION",
      status: "CONFIRMED",
      organizationId: ORG_ID,
      createdAt: ts,
      updatedAt: ts,
    })
  );

  // Employee cannot shrink another employee's confirmed quantity or delete movements/evidence
  await assertFails(
    emp2Db.collection("invoices").doc("inv_002").collection("items").doc("itm_1").update({
      status: "DISCREPANCY",
      receivedQuantity: 80,
      shelfQuantity: 50,
      warehouseQuantity: 30,
      difference: -20,
      movementCount: 3,
      zeroConfirmed: false,
      countedByUid: EMP2_UID,
      countedByName: "Pedro Almacén",
      countedAt: ts,
      lastOperationId: "op_shrink",
      version: 4,
      updatedAt: ts,
    })
  );
  await assertFails(emp1Db.collection("evidencePhotos").doc("ph_001").delete());
  await assertFails(emp1Db.collection("invoices").doc("inv_002").collection("movements").doc("mv_emp1_1").delete());
  await assertFails(emp2Db.collection("invoices").doc("inv_002").collection("movements").doc("mv_emp1_1").update({ receivedQuantity: 1 }));
});

// 7. IMMUTABLE LEDGER, CLOSURE LOCKDOWN & AUDIT LOG PERMISSIONS
test("CountRecords & AuditLogs are immutable; closed invoices block further item edits and movements", async () => {
  await seedCoreStaff();
  const supDb = testEnv.authenticatedContext(SUP_UID).firestore();
  const emp1Db = testEnv.authenticatedContext(EMP1_UID).firestore();

  const ts = pastDate(1000);
  await assertSucceeds(
    emp1Db.collection("countRecords").doc("op_rec_001").set({
      operationId: "op_rec_001",
      invoiceId: "inv_003",
      invoiceFolio: "FAC-003",
      itemId: "itm_1",
      productCode: "00145",
      productDescription: "Martillo",
      employeeUid: EMP1_UID,
      employeeName: "Juan Almacén",
      expectedQuantity: 10,
      receivedQuantity: 10,
      shelfQuantity: 4,
      warehouseQuantity: 6,
      difference: 0,
      recordType: "PARTIAL_RECEPTION",
      organizationId: ORG_ID,
      createdAt: ts,
    })
  );

  await assertFails(emp1Db.collection("countRecords").doc("op_rec_001").update({ receivedQuantity: 9 }));
  await assertFails(supDb.collection("countRecords").doc("op_rec_001").delete());

  await assertSucceeds(
    emp1Db.collection("auditLogs").doc("aud_001").set({
      action: "COUNT_CONFIRMED",
      actorUid: EMP1_UID,
      actorName: "Juan Almacén",
      actorRole: "EMPLOYEE",
      targetCollection: "invoices",
      targetId: "inv_003",
      summary: "Conteo confirmado",
      organizationId: ORG_ID,
      createdAt: ts,
    })
  );
  await assertFails(emp1Db.collection("auditLogs").where("organizationId", "==", ORG_ID).get());
  await assertSucceeds(supDb.collection("auditLogs").where("organizationId", "==", ORG_ID).get());
  await assertFails(supDb.collection("auditLogs").doc("aud_001").delete());

  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const db = ctx.firestore();
    await db.collection("invoices").doc("inv_003").set(
      makeInvoicePayload({
        status: "PENDING_CLOSURE",
        totalCodes: 1,
        reviewedCodes: 1,
        correctCodes: 1,
        pendingCodes: 0,
        totalReceivedPieces: 10,
        totalShelfPieces: 4,
        totalWarehousePieces: 6,
      })
    );
    await db.collection("invoices").doc("inv_003").collection("items").doc("itm_1").set(
      makeItemPayload("inv_003", {
        status: "EXACT",
        receivedQuantity: 10,
        shelfQuantity: 4,
        warehouseQuantity: 6,
        difference: 0,
        countedByUid: EMP1_UID,
        countedByName: "Juan Almacén",
        countedAt: ts,
      })
    );
  });

  await assertFails(
    emp1Db.collection("invoices").doc("inv_003").update({
      status: "CLOSED_CLEAN",
      closedAt: pastDate(500),
      closedByUid: EMP1_UID,
      closedByName: "Juan Almacén",
      closureNotes: "Intento no autorizado",
      updatedAt: pastDate(500),
    })
  );

  await assertSucceeds(
    supDb.collection("invoices").doc("inv_003").update({
      status: "CLOSED_CLEAN",
      closedAt: pastDate(500),
      closedByUid: SUP_UID,
      closedByName: "María Supervisor",
      closureNotes: "Cierre conforme",
      updatedAt: pastDate(500),
    })
  );

  await assertFails(
    supDb.collection("invoices").doc("inv_003").collection("items").doc("itm_1").update({
      status: "DISCREPANCY",
      receivedQuantity: 9,
      shelfQuantity: 4,
      warehouseQuantity: 5,
      difference: -1,
      zeroConfirmed: false,
      observations: "Edit tras cierre",
      lastOperationId: "op_post_close",
      version: 2,
      updatedAt: pastDate(200),
    })
  );
});

// 8. BARCODE MAPPINGS & OPERATIONAL SETTINGS RBAC
test("Barcode mappings writable only by Supervisor/Admin; settings writable only by Admin", async () => {
  await seedCoreStaff();
  const adminDb = testEnv.authenticatedContext(ADMIN_UID).firestore();
  const supDb = testEnv.authenticatedContext(SUP_UID).firestore();
  const emp1Db = testEnv.authenticatedContext(EMP1_UID).firestore();
  const ts = pastDate(1000);

  await assertFails(
    emp1Db.collection("barcodeMappings").doc("bc_750123").set({
      barcode: "7501234567890",
      internalCode: "00145",
      productDescription: "Martillo",
      verifiedByUid: EMP1_UID,
      verifiedByName: "Juan Almacén",
      organizationId: ORG_ID,
      createdAt: ts,
      updatedAt: ts,
    })
  );

  await assertSucceeds(
    supDb.collection("barcodeMappings").doc("bc_750123").set({
      barcode: "7501234567890",
      internalCode: "00145",
      productDescription: "Martillo",
      verifiedByUid: SUP_UID,
      verifiedByName: "María Supervisor",
      organizationId: ORG_ID,
      createdAt: ts,
      updatedAt: ts,
    })
  );

  await assertFails(
    supDb.collection("settings").doc("warehouse_default").set({
      lockDurationSeconds: 240,
      requirePhotoOnIncident: true,
      allowAdminDuplicateOverride: true,
      organizationId: ORG_ID,
      updatedByUid: SUP_UID,
      updatedAt: ts,
    })
  );

  await assertSucceeds(
    adminDb.collection("settings").doc("warehouse_default").set({
      lockDurationSeconds: 240,
      requirePhotoOnIncident: true,
      allowAdminDuplicateOverride: true,
      organizationId: ORG_ID,
      updatedByUid: ADMIN_UID,
      updatedAt: ts,
    })
  );
});

// 9. STORAGE INVOICE PATHS & MULTI-VERSION SUPPLIER TEMPLATES
test("Invoices allow storagePdfPath/storageXmlPath/importAuditSummary and Supervisors manage multi-version RFC templates", async () => {
  await seedCoreStaff();
  const supDb = testEnv.authenticatedContext(SUP_UID).firestore();
  const emp1Db = testEnv.authenticatedContext(EMP1_UID).firestore();
  const ts = pastDate(1000);

  await assertSucceeds(
    supDb.collection("invoices").doc("inv_storage_01").set(
      makeInvoicePayload({
        sourceType: "PDF_AND_XML",
        xmlFileName: "fac_001.xml",
        storagePdfPath: "matherram/invoices/inv_storage_01/fac_001.pdf",
        storageXmlPath: "matherram/invoices/inv_storage_01/fac_001.xml",
        importAuditSummary: "Plantilla: v1 | Partidas eliminadas (1): #3 SERVICIO FLETE",
      })
    )
  );

  await assertSucceeds(
    supDb.collection("supplierParsingRules").doc("rule_THE791105HP2_v2").set({
      supplierRfc: "THE791105HP2",
      supplierName: "Truper Herramientas",
      templateId: "v2",
      formatVersion: 2,
      codePlacement: "COLUMN",
      codeColumnIndex: 0,
      quantityColumnIndex: 1,
      unitColumnIndex: 2,
      descriptionColumnIndex: 3,
      headerMarkers: ["CLAVE", "CANTIDAD", "DESCRIPCION"],
      ignoredLineKeywords: ["SUBTOTAL", "IVA", "TOTAL"],
      active: true,
      prefersXmlNoIdentificacion: true,
      updatedByUid: SUP_UID,
      updatedByName: "María Supervisor",
      organizationId: ORG_ID,
      createdAt: ts,
      updatedAt: ts,
    })
  );

  await assertFails(
    emp1Db.collection("supplierParsingRules").doc("rule_emp_hack").set({
      supplierRfc: "THE791105HP2",
      supplierName: "Truper",
      templateId: "v9",
      formatVersion: 9,
      codePlacement: "COLUMN",
      updatedByUid: EMP1_UID,
      updatedByName: "Juan Almacén",
      organizationId: ORG_ID,
      createdAt: ts,
      updatedAt: ts,
    })
  );
});

// 10. CHUNKED CATALOG SYNC & MIGRATION SECURITY RULES
test("Catalog chunks & manifest allow direct staff reads, block full-collection list, and restrict writes by role", async () => {
  await seedCoreStaff();
  const adminDb = testEnv.authenticatedContext(ADMIN_UID).firestore();
  const supDb = testEnv.authenticatedContext(SUP_UID).firestore();
  const emp1Db = testEnv.authenticatedContext(EMP1_UID).firestore();
  const outsiderDb = testEnv.authenticatedContext(OUTSIDER_UID).firestore();
  const ts = pastDate(1000);

  const validChunk = {
    organizationId: ORG_ID,
    chunkId: "v1_b_001",
    bucketKey: "b_001",
    version: 1,
    schemaVersion: 1,
    contentHash: "a1b2c3d4e5f60718293a4b5c6d7e8f90",
    itemCount: 2,
    byteSize: 28,
    payloadJson: "[{\"id\":\"p1\"},{\"id\":\"p2\"}]",
    createdAt: ts,
  };

  // Employee cannot write chunks or manifest
  await assertFails(emp1Db.collection("catalogChunks").doc("v1_b_001").set(validChunk));
  await assertFails(
    emp1Db.collection("catalogSync").doc("manifest").set({
      organizationId: ORG_ID,
      schemaVersion: 1,
      publishedVersion: 1,
      totalProducts: 2,
      activeProducts: 2,
      totalChunks: 1,
      manifestHash: "0123456789abcdef0123456789abcdef",
      status: "READY",
      publishingOwnerUid: null,
      publishingStartedAtMs: 0,
      publishingExpiresAtMs: 0,
      supplierDataVersion: 1,
      barcodeMappingsVersion: 1,
      updatedAtMs: 1000,
      updatedByUid: EMP1_UID,
      updatedByName: "Juan Almacén",
      chunks: [],
      updatedAt: ts,
    })
  );

  // Supervisor can write valid chunks and publish manifest
  await assertSucceeds(supDb.collection("catalogChunks").doc("v1_b_001").set(validChunk));
  await assertSucceeds(
    supDb.collection("catalogSync").doc("manifest").set({
      organizationId: ORG_ID,
      schemaVersion: 1,
      publishedVersion: 1,
      totalProducts: 2,
      activeProducts: 2,
      totalChunks: 1,
      manifestHash: "0123456789abcdef0123456789abcdef",
      status: "READY",
      publishingOwnerUid: null,
      publishingStartedAtMs: 0,
      publishingExpiresAtMs: 0,
      supplierDataVersion: 1,
      barcodeMappingsVersion: 1,
      updatedAtMs: 1000,
      updatedByUid: SUP_UID,
      updatedByName: "María Supervisor",
      chunks: [{ chunkId: "v1_b_001", bucketKey: "b_001", version: 1, contentHash: validChunk.contentHash, itemCount: 2, byteSize: 28 }],
      updatedAt: ts,
    })
  );

  // Oversized chunk (> 800,000 bytes) must be rejected
  await assertFails(
    adminDb.collection("catalogChunks").doc("v1_b_999").set({
      ...validChunk,
      chunkId: "v1_b_999",
      bucketKey: "b_999",
      byteSize: 950000,
    })
  );

  // Active staff can direct-get manifest and individual chunks, but NEVER list collections
  await assertSucceeds(emp1Db.collection("catalogSync").doc("manifest").get());
  await assertSucceeds(emp1Db.collection("catalogChunks").doc("v1_b_001").get());
  await assertFails(emp1Db.collection("catalogChunks").get());
  await assertFails(emp1Db.collection("catalogSync").get());

  // Suspended / outsider cannot read chunks or manifest
  await assertFails(outsiderDb.collection("catalogSync").doc("manifest").get());
  await assertFails(outsiderDb.collection("catalogChunks").doc("v1_b_001").get());

  // Migration state is strictly Admin-only
  const validMigrationState = {
    organizationId: ORG_ID,
    status: "IN_PROGRESS",
    lastProcessedProductId: "prod_0500",
    processedProducts: 500,
    totalEstimatedProducts: 16000,
    targetVersion: 1,
    chunksWritten: 0,
    updatedByUid: ADMIN_UID,
    updatedByName: "Admin",
    updatedAtMs: 12345,
  };
  await assertFails(supDb.collection("catalogSync").doc("migrationState").set({ ...validMigrationState, updatedByUid: SUP_UID }));
  await assertSucceeds(adminDb.collection("catalogSync").doc("migrationState").set(validMigrationState));
  await assertFails(supDb.collection("catalogSync").doc("migrationState").get());
  await assertSucceeds(adminDb.collection("catalogSync").doc("migrationState").get());
});

