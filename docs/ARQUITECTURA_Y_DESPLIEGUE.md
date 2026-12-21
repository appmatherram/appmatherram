# MATHERRAM — Recepción de mercancía
## Arquitectura, Seguridad y Guía de Despliegue

### 1. Arquitectura general
- **Identidad visual oficial MATHERRAM**: Paleta institucional basada en rojo `#C90E11` (`#A30B0D` presionado, `#79090B` acento oscuro, `#FDF0F0` tinte suave) y neutros de precisión (`#171717`, `#202020`, `#646464`, `#757575`, `#E2E2E2`, `#F1F2F3`, `#F7F8F9`, `#FFFFFF`), con modo oscuro nativo de alto contraste y semántica diferenciada (`#18794E` correcto, `#B42318` diferencia/incidencia, `#925600` revisión). Sin Dynamic Color.
- **Tipografía**: Sistema local `Inter` (títulos y cuerpo), `IBM Plex Sans` (etiquetas operativas) e `IBM Plex Mono` con cifras tabulares (`tnum`) para códigos de barras, folios, piezas y métricas.
- **Arquitectura de capas**:
  - `domain/model`: Modelos inmutables de Firestore, validadores de usuario/contraseña (`normalizeUsername`, `isValidUsernameFormat`, `isStrongEnoughPassword`, `usernameToInternalAuthEmail`) y motor determinista `ReceptionCalculator`.
  - `data/auth`: Autenticación exclusiva mediante **Usuario + Contraseña** respaldada por Firebase Authentication (proveedor Correo/Contraseña mapeado internamente a `${usuario}@staff.matherram.internal` sin exponerse nunca en la interfaz ni almacenar contraseñas en Firestore), limitación progresiva contra fuerza bruta y cierre de sesión con liberación de bloqueos.
  - `data/repository`: Repositorios de Firestore sobre la base nombrada `ai-studio-android-matherra-4805bdc0-827b-450f-8789-658ef91718ee` con transacciones atómicas para inicialización única (`config/bootstrapLock`), creación de empleados por Administrador, bloqueos de concurrencia (`countLocks`), confirmación idempotente de conteos (`countRecords/{operationId}`), correcciones autorizadas y cierre de recepción.
  - `data/import`: Motor local sin consumo de IA para interpretación tabular por coordenadas (`StructuredDocumentParser`), PDF digitales (`pdfbox-android`), PDF escaneados y cámara (`PdfRenderer` + ML Kit Text Recognition offline), comprobantes fiscales CFDI XML (`CfdiXmlParser`), plantillas versionadas por RFC, huella `SHA-256` y validación humana obligatoria.
  - `data/local/CatalogLocalCache.kt`: Caché SQLite local con sincronización incremental por `updatedAt` para catálogo, códigos alternos, equivalencias por proveedor y plantillas RFC, junto con comparador determinista de compatibilidad técnica (`LocalProductComparator`).
  - `data/export`: Generación nativa de reportes **PDF multipágina** (`android.graphics.pdf.PdfDocument`) con identidad `#C90E11` + `#171717` y **CSV compatible con Excel** (UTF-8 con BOM) compartidos vía `FileProvider`.
  - `ui/components` y `ui/screens`: Sistema de diseño unificado (`HairlineSection`, `StructuredPanel`, `MatherramBottomNavBar`, `MatherramUnderlineTabs`, `MatherramSegmentedControl`, `FilterChipBar`), layouts adaptativos (`MatherramBottomNavBar` en compacto, `NavigationRail` en pantallas amplias), escáner CameraX + ML Kit Barcode Scanning y selector de fotos sin permisos amplios (`PickVisualMedia`).

### 2. Autenticación, inicialización y control de acceso (RBAC)
El acceso corporativo está restringido exclusivamente a cuentas internas en `users/{uid}`, reforzado por `firestore.rules`:
- **Sin registro público ni cuentas Google/corporativas externas**: Toda cuenta de empleado es creada por un Administrador activo desde *Cuenta y equipo*.
- **Inicialización única (`config/bootstrapLock`)**: Si `config/bootstrapLock` aún no existe, el primer Administrador puede inicializar su usuario y contraseña mediante un lote atómico que crea simultáneamente `config/bootstrapLock` y `users/{uid}` con rol `ADMIN`. En cuanto existe el bloqueo, la opción desaparece permanentemente.
- **Administrador (`ADMIN`)**: gestión de empleados (alta, activación/desactivación, cambio de rol, restablecimiento temporal de contraseña mediante Cloud Function `adminResetEmployeePassword`), configuración operativa del almacén y todos los permisos de Supervisor y Empleado.
- **Supervisor (`SUPERVISOR`)**: carga y validación de facturas PDF, liberación forzada auditada de bloqueos, catálogo de equivalencias de códigos de barras, autorización/rechazo de correcciones, cierre/reapertura auditada de recepciones, reportes y auditoría.
- **Empleado (`EMPLOYEE`)**: consulta de facturas abiertas, escaneo de códigos, conteo físico y distribución anaquel/bodega con bloqueo anti-duplicados, reporte de mercancía no facturada, solicitud de correcciones e historial propio.

### 3. Reglas críticas de integridad y trazabilidad
1. **Concurrencia real**: al abrir o escanear un producto se adquiere un bloqueo transaccional (`countLocks/{itemId}`) con vigencia configurable (`lockDurationSeconds`, por defecto 300 s) y renovación automática en segundo plano.
2. **Sin conteos repetidos**: una vez contado (`EXACT` o `DISCREPANCY`), el producto no se vuelve a capturar libremente; solo se corrige mediante flujo de `CORRECTION_REQUEST` autorizado por Supervisor/Admin, conservando el `CountRecord` previo inmutable.
3. **Métricas separadas y sin compensación**:
   - `Avance de revisión = códigos revisados / códigos facturados * 100`
   - `Exactitud de recepción = códigos exactos / códigos revisados * 100` (`No disponible` si 0 revisados)
   - `Faltantes` y `Sobrantes` se acumulan por producto sin compensarse entre sí.
   - `Bodega = Piezas contadas - Piezas en anaquel` (validado `0 <= anaquel <= contadas`).

### 4. Requisitos de Firebase Console y despliegue
1. **Habilitar proveedor Email/Password en Firebase Authentication**: Necesario para el inicio de sesión con `Usuario + Contraseña` (la app convierte el nombre de usuario en el identificador interno `${usuario}@staff.matherram.internal`).
2. **Desplegar Cloud Functions (`functions/index.ts`)**:
   - `adminResetEmployeePassword`: Callable segura que permite al Administrador asignar una contraseña temporal y revocar tokens de actualización (`revokeRefreshTokens`) del empleado afectado.
   - `syncUserDeactivationRevoke`: Trigger en `users/{uid}` que revoca tokens activos cuando un empleado es desactivado (`active: false`).
   - `releaseExpiredLocks` y `verifyInvoiceClosureIntegrity`: Limpieza programada de bloqueos expirados y verificación en servidor al cerrar recepciones.
3. **Pruebas de reglas Firestore**:
   ```bash
   FIRESTORE_EMULATOR_HOST="127.0.0.1:8085" node --test firestore.test.js
   ```
4. **Pruebas unitarias Android (JVM)**:
   ```bash
   ./gradlew :app:testDebugUnitTest --tests "com.example.AuthValidationTest" --tests "com.example.ReceptionCalculatorTest"
   ```
