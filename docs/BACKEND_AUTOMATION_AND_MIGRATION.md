# MATHERRAM — Automatización de Backend, Migración desde Firebase y Operación Free Tier

Este documento describe cómo desplegar y mantener la arquitectura **costo operativo cero ($0 MXN/mes)** de **MATHERRAM** sobre **Supabase Free + Google Drive privado + SQLite local**.

---

## 1. Arquitectura de costo cero

| Componente | Plan / Límite gratuito | Función en MATHERRAM |
|---|---|---|
| **Supabase PostgreSQL** | 500 MB BD · 5 GB/mes egreso | Usuarios, roles, catálogo maestro (16,000+ SKU con delta sync), facturas, partidas, movimientos, reservas e incidencias |
| **Supabase Auth** | 50,000 MAU | Inicio de sesión interno (`usuario@staff.matherram.internal`) + JWT verificado por RLS y Edge Functions |
| **Supabase Realtime** | 200 conexiones concurrentes | Suscripción **únicamente** dentro de `INVOICE_DETAIL`, `COUNT_CAPTURE`, `RECEPTION_CLOSURE` y `SCANNER` |
| **Supabase Edge Functions** | 500,000 inv./mes | `drive-proxy` (subida/descarga privada con SHA-256), `admin-users` (altas/resets), `backup-export` |
| **Google Drive (1 cuenta dueña)** | 15 GB gratis estándar | Almacenamiento **privado** de PDFs, XMLs, fotos comprimidas (100–200 KB), reportes y respaldos JSON |
| **Android On-Device** | $0 | SQLite v3 + FTS4 + cola offline `pending_sync_ops` + WorkManager + PDFBox + ML Kit texto/barras |

---

## 2. Prevención de expiración de Google Drive OAuth (7 días)

Si tu pantalla de consentimiento en Google Cloud Console queda en estado **"Testing"**, Google caduca el `refresh_token` cada **7 días**.  
Para que sea permanente:

1. Entra a **Google Cloud Console → APIs & Services → Google Auth Platform / OAuth consent screen**.
2. Habilita la API **Google Drive API**.
3. Configura el cliente OAuth tipo **Web Application** o **Desktop** usando el alcance mínimo `https://www.googleapis.com/auth/drive.file`.
4. Cambia el estado de publicación a:
   - **In Production** (para cuenta `@gmail.com` estándar de MATHERRAM — no requiere verificación pública si solo lo usa la misma cuenta propietaria en el flujo OAuth del administrador, solo acepta la advertencia "Continuar (no verificado)" una única vez al generar el `refresh_token`), o
   - **Internal** (si usas Google Workspace corporativo).
5. Guarda `GOOGLE_CLIENT_ID`, `GOOGLE_CLIENT_SECRET` y `GOOGLE_REFRESH_TOKEN` **únicamente** como secretos de Edge Functions (`supabase secrets set ...`), nunca dentro del APK.

---

## 3. Regla crítica de Supabase Free: pausa tras 7 días de inactividad

Supabase Free pausa automáticamente el proyecto si no hay tráfico durante **7 días seguidos** (por ejemplo, vacaciones de la ferretería).

- **Desde el celular:** MATHERRAM detecta errores HTTP `540` / `503` y muestra el aviso claro en español *"El servidor está en pausa temporal por inactividad o mantenimiento"*, manteniendo lectura del catálogo en SQLite y encolando capturas en `pending_sync_ops`.
- **Keep-alive opcional gratuito:** puedes programar un cron gratuito (GitHub Actions cada 4 días) haciendo `GET $SUPABASE_URL/rest/v1/` con `apikey: $SUPABASE_ANON_KEY`, o simplemente reactivar el proyecto con un clic en el panel de Supabase cuando regresen de vacaciones.

---

## 4. Despliegue automatizado del backend

```bash
export SUPABASE_PROJECT_REF="<tu_project_ref>"
export SUPABASE_ACCESS_TOKEN="<tu_personal_access_token>"
export GOOGLE_CLIENT_ID="<oauth_client_id>"
export GOOGLE_CLIENT_SECRET="<oauth_client_secret>"
export GOOGLE_REFRESH_TOKEN="<refresh_token_permanente>"
export BACKUP_CRON_SECRET="$(openssl rand -hex 24)"

chmod +x scripts/deploy_backend.sh
./scripts/deploy_backend.sh
```

Luego coloca **únicamente las llaves públicas** en `.env` en la raíz del proyecto Android antes de compilar el APK:

```env
SUPABASE_URL=https://<tu_project_ref>.supabase.co
SUPABASE_ANON_KEY=<tu_anon_key_publica>
```

---

## 5. Migración sin pérdida de datos desde Firebase

El proyecto actual de Firebase (`recepciondemercancia-45977`) permanece intacto como respaldo hasta que autorices su retiro.

1. Descarga una **llave privada JSON de cuenta de servicio** de Firebase (`Configuración del proyecto → Cuentas de servicio`).
2. Ejecuta primero en modo lectura (`--dry-run`) para generar respaldo local con checksum SHA-256:
   ```bash
   export FIREBASE_SERVICE_ACCOUNT_JSON="./firebase-sa.json"
   export SUPABASE_URL="https://<tu_project_ref>.supabase.co"
   export SUPABASE_SERVICE_ROLE_KEY="<service_role_solo_en_tu_terminal>"

   node scripts/migrate_firebase_to_supabase.mjs --dry-run
   ```
3. Ejecuta la migración idempotente (conserva códigos exactos en texto con ceros a la izquierda):
   ```bash
   node scripts/migrate_firebase_to_supabase.mjs
   ```
4. **Contraseñas:** Firebase no exporta contraseñas en texto plano en APIs estándar, por lo que la migración marca `must_change_password = true` y el Administrador puede asignar contraseñas temporales desde **Cuenta y equipo → Restablecer contraseña**.

---

## 6. Actualización de cambios futuros

- **Cambios de base de datos:** crea un nuevo archivo `supabase/migrations/<YYYYMMDDHHMM>_descripcion.sql` (nunca modifiques migraciones ya aplicadas) y corre `./scripts/deploy_backend.sh`.
- **Verificación local automatizada:**
  ```bash
  node --test scripts/backend_verification.test.mjs
  ./gradlew :app:testDebugUnitTest :app:assembleDebug
  ```
