package com.example.data.repository

import android.content.Context
import android.util.Log
import com.example.R
import com.example.data.auth.createInitialAdminAuth
import com.example.data.auth.provisionEmployeeAuthAccount
import com.example.data.auth.registerPublicUserAuth
import com.example.data.auth.rollbackUnclaimedAuthUser
import com.example.data.local.CatalogLocalCache
import com.example.data.remote.BackupExportResult
import com.example.data.remote.GoogleDriveEdgeClient
import com.example.data.remote.UserDeleteResult
import com.example.data.remote.SupabaseConfig
import com.example.data.remote.SupabaseException
import com.example.data.remote.SupabaseHttpClient
import com.example.data.remote.SupabaseMappers.toAccessRequest
import com.example.data.remote.SupabaseMappers.toJsonArray
import com.example.data.remote.SupabaseMappers.toNotificationItem
import com.example.data.remote.SupabaseMappers.toOperationalSettings
import com.example.data.remote.SupabaseMappers.toUserAccount
import com.example.data.sync.SUPABASE_FREE_DB_LIMIT_BYTES
import com.example.data.sync.SystemHealthUiState
import com.example.data.sync.evaluateStorageThreshold
import com.example.domain.model.AccessRequest
import com.example.domain.model.MATHERRAM_ORG_ID
import com.example.domain.model.NotificationItem
import com.example.domain.model.NotificationType
import com.example.domain.model.OperationalSettings
import com.example.domain.model.UserAccount
import com.example.domain.model.UserRole
import com.example.domain.model.UserStatus
import com.example.domain.model.isStrongEnoughPassword
import com.example.domain.model.isValidUsernameFormat
import com.example.domain.model.normalizeUsername
import com.example.domain.model.usernameToInternalAuthEmail
import com.example.security.FirestoreDiagnostics
import com.example.security.FirestoreQuotaGuard
import com.example.security.OperationType
import com.example.security.handleFirestoreError
import com.example.security.toUserFacingErrorMessage
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.Source
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

private const val TAG = "UserRepository"
private const val FUNCTIONS_REGION = "us-central1"

sealed interface StaffAccessResult {
    data class Authorized(val account: UserAccount) : StaffAccessResult
    data class PendingAuthorization(val account: UserAccount) : StaffAccessResult
    data class Rejected(val account: UserAccount) : StaffAccessResult
    data class Suspended(val account: UserAccount) : StaffAccessResult
    data class Deactivated(val account: UserAccount) : StaffAccessResult
    data class NotAuthorized(
        val username: String,
        val uid: String,
        val canClaimInitialBootstrap: Boolean = false,
    ) : StaffAccessResult
    data class Error(val message: String) : StaffAccessResult
}

class UserRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth,
    private val appContext: Context? = null,
) {
    constructor(context: Context) : this(
        db = FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id),
        ),
        auth = Firebase.auth,
        appContext = context.applicationContext,
    )

    private val useSupabase: Boolean
        get() = SupabaseConfig.isConfigured && appContext != null

    private val supabaseHttp: SupabaseHttpClient
        get() = SupabaseHttpClient.getInstance(requireNotNull(appContext))

    private val edgeClient: GoogleDriveEdgeClient
        get() = GoogleDriveEdgeClient(supabaseHttp)

    private fun requireUserId(): String =
        if (useSupabase) {
            supabaseHttp.currentUserId
                ?: throw IllegalStateException("Debes iniciar sesión antes de acceder a la información.")
        } else {
            auth.currentUser?.uid
                ?: throw IllegalStateException("Debes iniciar sesión antes de acceder a la información.")
        }

    fun mapAccountToAccessResult(account: UserAccount): StaffAccessResult =
        when {
            account.isOperational -> StaffAccessResult.Authorized(account)
            account.statusEnum == UserStatus.PENDING_AUTHORIZATION -> StaffAccessResult.PendingAuthorization(account)
            account.statusEnum == UserStatus.REJECTED -> StaffAccessResult.Rejected(account)
            account.statusEnum == UserStatus.SUSPENDED -> StaffAccessResult.Suspended(account)
            else -> StaffAccessResult.Deactivated(account)
        }

    /**
     * Valida en /users/{uid} que el empleado autenticado exista en MATHERRAM y su estado sea ACTIVE.
     */
    suspend fun resolveCurrentStaffAccess(): StaffAccessResult {
        if (useSupabase) {
            val sess = supabaseHttp.session.value
                ?: return StaffAccessResult.Error("No hay una sesión activa.")
            val derivedUsername = sess.email.substringBefore("@").let(::normalizeUsername)
            return try {
                val arr = supabaseHttp.restGet(
                    "users",
                    mapOf("id" to "eq.${sess.userId}", "select" to "*"),
                )
                if (arr.length() > 0) {
                    mapAccountToAccessResult(arr.getJSONObject(0).toUserAccount())
                } else {
                    StaffAccessResult.NotAuthorized(
                        username = derivedUsername,
                        uid = sess.userId,
                        canClaimInitialBootstrap = false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                StaffAccessResult.Error(toUserFacingErrorMessage(e, "No fue posible verificar tus permisos de acceso."))
            }
        }

        val currentUser = auth.currentUser
            ?: return StaffAccessResult.Error("No hay una sesión activa.")
        val uid = currentUser.uid
        val derivedUsername = currentUser.email
            ?.substringBefore("@")
            ?.let(::normalizeUsername)
            .orEmpty()

        return try {
            val userDocRef = db.collection("users").document(uid)
            val snapshot = try {
                userDocRef.get(Source.SERVER).await()
            } catch (serverErr: FirebaseFirestoreException) {
                if (serverErr.code == FirebaseFirestoreException.Code.UNAVAILABLE) {
                    userDocRef.get().await()
                } else {
                    throw serverErr
                }
            }
            FirestoreDiagnostics.recordSingleGet("user_profile_get", snapshot.exists())
            if (snapshot.exists()) {
                val existing = snapshot.toObject(
                    UserAccount::class.java,
                    DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
                )
                if (existing != null) {
                    return mapAccountToAccessResult(existing)
                }
            }
            StaffAccessResult.NotAuthorized(
                username = derivedUsername,
                uid = uid,
                canClaimInitialBootstrap = false,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.GET, "users/$uid")
            StaffAccessResult.Error("No fue posible verificar tus permisos de acceso. Verifica tu conexión.")
        }
    }

    /**
     * Registro público controlado (§3):
     * Cualquier usuario nuevo queda en PENDING_AUTHORIZATION + accessRequests/{uid}
     * sin acceso a módulos operativos hasta aprobación expresa de un Administrador activo.
     */
    suspend fun submitPublicAccessRequest(
        displayName: String,
        rawUsername: String,
        password: String,
        confirmPassword: String,
    ): Result<UserAccount> {
        val cleanName = displayName.trim()
        val cleanUser = normalizeUsername(rawUsername)
        if (cleanName.length !in 2..120) {
            return Result.failure(IllegalArgumentException("Ingresa tu nombre completo (2 a 120 caracteres)."))
        }
        if (!isValidUsernameFormat(cleanUser)) {
            return Result.failure(IllegalArgumentException("Usuario inválido. Usa 3–32 caracteres (minúsculas, números, ., _, -)."))
        }
        if (!isStrongEnoughPassword(password)) {
            return Result.failure(IllegalArgumentException("La contraseña debe tener al menos 8 caracteres combinando letras y números."))
        }
        if (password != confirmPassword) {
            return Result.failure(IllegalArgumentException("Las contraseñas no coinciden."))
        }

        if (useSupabase) {
            return try {
                val email = usernameToInternalAuthEmail(cleanUser)
                val signUpResult = supabaseHttp.signUp(email, password)
                if (signUpResult.isFailure) {
                    val err = signUpResult.exceptionOrNull()
                    val msg = err?.message.orEmpty()
                    val looksAlreadyRegistered = msg.contains("ya está registrado", ignoreCase = true) ||
                        msg.contains("already registered", ignoreCase = true) ||
                        msg.contains("already exists", ignoreCase = true)
                    if (looksAlreadyRegistered) {
                        supabaseHttp.signInWithPassword(email, password).getOrElse {
                            throw (err ?: it)
                        }
                    } else {
                        throw (err ?: IllegalStateException("No se pudo registrar tu solicitud."))
                    }
                }
                val raw = supabaseHttp.rpc(
                    "fn_register_access_request",
                    JSONObject().apply {
                        put("p_username", cleanUser)
                        put("p_display_name", cleanName)
                    },
                )
                Result.success(JSONObject(raw).toUserAccount())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(IllegalStateException(toUserFacingErrorMessage(e, "No se pudo registrar tu solicitud.")))
            }
        }

        val uid = registerPublicUserAuth(cleanUser, password, auth).getOrElse {
            return Result.failure(it)
        }

        return withContext(NonCancellable) {
            try {
                val userRef = db.collection("users").document(uid)
                val reqRef = db.collection("accessRequests").document(uid)
                val notifRef = db.collection("notifications").document(
                    "not_req_${UUID.randomUUID().toString().replace("-", "").take(14)}",
                )

                val batch = db.batch()
                batch.set(
                    userRef,
                    mapOf(
                        "userId" to uid,
                        "username" to cleanUser,
                        "displayName" to cleanName,
                        "role" to UserRole.EMPLOYEE.name,
                        "active" to false,
                        "status" to UserStatus.PENDING_AUTHORIZATION.name,
                        "mustChangePassword" to false,
                        "organizationId" to MATHERRAM_ORG_ID,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                )
                batch.set(
                    reqRef,
                    mapOf(
                        "userId" to uid,
                        "username" to cleanUser,
                        "displayName" to cleanName,
                        "status" to UserStatus.PENDING_AUTHORIZATION.name,
                        "organizationId" to MATHERRAM_ORG_ID,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                )
                batch.set(
                    notifRef,
                    mapOf(
                        "targetRole" to UserRole.ADMIN.name,
                        "type" to NotificationType.ACCESS_REQUEST.name,
                        "title" to "Nueva solicitud de acceso",
                        "body" to "$cleanName (@$cleanUser) solicitó autorización para ingresar al sistema.",
                        "referenceCollection" to "accessRequests",
                        "referenceId" to uid,
                        "readByUids" to emptyList<String>(),
                        "createdByUid" to uid,
                        "organizationId" to MATHERRAM_ORG_ID,
                        "createdAt" to FieldValue.serverTimestamp(),
                    ),
                )
                batch.commit().await()

                val created = UserAccount(
                    id = uid,
                    userId = uid,
                    username = cleanUser,
                    displayName = cleanName,
                    role = UserRole.EMPLOYEE.name,
                    active = false,
                    status = UserStatus.PENDING_AUTHORIZATION.name,
                    mustChangePassword = false,
                )
                Result.success(created)
            } catch (e: Exception) {
                handleFirestoreError(e, OperationType.WRITE, "accessRequests/$uid")
                rollbackUnclaimedAuthUser(auth)
                Result.failure(
                    IllegalStateException("No fue posible registrar tu solicitud de acceso. Verifica tu conexión e intenta nuevamente."),
                )
            }
        }
    }

    suspend fun claimInitialAdminBootstrap(
        rawUsername: String,
        displayName: String,
        password: String,
    ): Result<UserAccount> {
        return Result.failure(
            SecurityException(
                "Por seguridad del almacén, ningún usuario puede autoadjudicarse permisos de Administrador desde la app. " +
                    "El Administrador inicial debe habilitarse fuera de banda en Firebase Console.",
            ),
        )
    }

    suspend fun claimBootstrapForExistingUser(
        rawUsername: String,
        displayName: String,
    ): Result<UserAccount> {
        return Result.failure(
            SecurityException(
                "Por seguridad del almacén, la promoción automática a Administrador está deshabilitada. " +
                    "Solicita a un Administrador activo o habilita el perfil desde Firebase Console.",
            ),
        )
    }

    private suspend fun claimBootstrapBatchForUid(
        uid: String,
        cleanUser: String,
        cleanName: String,
    ): Result<UserAccount> {
        val lockRef = db.collection("config").document("bootstrapLock")
        val existingLock = lockRef.get().await()
        if (existingLock.exists()) {
            if (auth.currentUser?.uid == uid) {
                rollbackUnclaimedAuthUser(auth)
            }
            return Result.failure(
                IllegalStateException("Ya existe un administrador configurado. Solicita tu cuenta al encargado del sistema."),
            )
        }

        val userRef = db.collection("users").document(uid)
        val batch = db.batch()
        batch.set(
            lockRef,
            mapOf(
                "adminUid" to uid,
                "organizationId" to MATHERRAM_ORG_ID,
                "initializedAt" to FieldValue.serverTimestamp(),
            ),
        )
        batch.set(
            userRef,
            mapOf(
                "userId" to uid,
                "username" to cleanUser,
                "displayName" to cleanName,
                "role" to UserRole.ADMIN.name,
                "active" to true,
                "status" to UserStatus.ACTIVE.name,
                "mustChangePassword" to false,
                "organizationId" to MATHERRAM_ORG_ID,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp(),
            ),
        )
        batch.commit().await()

        val readSnap = try {
            userRef.get(Source.SERVER).await()
        } catch (serverErr: FirebaseFirestoreException) {
            if (serverErr.code == FirebaseFirestoreException.Code.UNAVAILABLE) {
                userRef.get().await()
            } else {
                throw serverErr
            }
        }
        val created = readSnap.toObject(
            UserAccount::class.java,
            DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
        ) ?: UserAccount(
            id = uid,
            userId = uid,
            username = cleanUser,
            displayName = cleanName,
            role = UserRole.ADMIN.name,
            active = true,
            status = UserStatus.ACTIVE.name,
            mustChangePassword = false,
        )
        return Result.success(created)
    }

    fun observeCurrentUser(userId: String): Flow<UserAccount?> = flow {
        if (userId.isBlank()) {
            emit(null)
            return@flow
        }
        if (useSupabase) {
            profileRefreshTrigger.collectLatest {
                val fetched = runCatching {
                    val arr = supabaseHttp.restGet("users", mapOf("id" to "eq.$userId", "select" to "*"))
                    if (arr.length() > 0) arr.getJSONObject(0).toUserAccount() else null
                }
                fetched.onSuccess { emit(it) }
            }
            return@flow
        }
        val path = "users/$userId"
        val listenerToken = FirestoreDiagnostics.registerListener("currentUser")
        emitAll(
            db.collection("users").document(userId)
                .snapshots()
                .map { snap ->
                    if (!snap.metadata.isFromCache) {
                        FirestoreDiagnostics.recordListenerEmission("currentUser", if (snap.exists()) 1 else 0)
                    }
                    when {
                        !snap.exists() -> null
                        snap.metadata.hasPendingWrites() -> null
                        else -> snap.toObject(
                            UserAccount::class.java,
                            DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
                        )
                    }
                }
                .onCompletion { FirestoreDiagnostics.unregisterListener(listenerToken) }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    if (auth.currentUser?.uid == userId) {
                        handleFirestoreError(firestoreError ?: error, OperationType.GET, path)
                    }
                    throw error
                },
        )
    }

    suspend fun fetchAllUsersOnce(limitCount: Long = 100L): Result<List<UserAccount>> {
        if (useSupabase) {
            return runCatching {
                requireUserId()
                val arr = supabaseHttp.restGet(
                    "users",
                    mapOf(
                        "organization_id" to "eq.$MATHERRAM_ORG_ID",
                        "order" to "display_name.asc",
                        "limit" to limitCount.toString(),
                    ),
                )
                List(arr.length()) { arr.getJSONObject(it).toUserAccount() }
                    .filter { it.statusEnum != UserStatus.DELETED }
            }
        }
        return try {
            requireUserId()
            val snap = db.collection("users")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .limit(limitCount)
                .get()
                .await()
            FirestoreDiagnostics.recordQueryRead("users_team_list", snap.size())
            Result.success(
                snap.toObjects(UserAccount::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                    .filter { it.statusEnum != UserStatus.DELETED }
                    .sortedBy { it.displayName.lowercase() },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, "users")
            Result.failure(e)
        }
    }

    suspend fun fetchAccessRequestsOnce(limitCount: Long = 60L): Result<List<AccessRequest>> {
        if (useSupabase) {
            return runCatching {
                requireUserId()
                val arr = supabaseHttp.restGet(
                    "access_requests",
                    mapOf(
                        "organization_id" to "eq.$MATHERRAM_ORG_ID",
                        "order" to "created_at.desc",
                        "limit" to limitCount.toString(),
                    ),
                )
                List(arr.length()) { arr.getJSONObject(it).toAccessRequest() }
            }
        }
        return try {
            requireUserId()
            val snap = db.collection("accessRequests")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .limit(limitCount)
                .get()
                .await()
            FirestoreDiagnostics.recordQueryRead("access_requests_list", snap.size())
            Result.success(
                snap.toObjects(AccessRequest::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, "accessRequests")
            Result.failure(e)
        }
    }

    fun observeAllUsers(): Flow<List<UserAccount>> = flow {
        val uid = requireUserId()
        val listenerToken = FirestoreDiagnostics.registerListener("allUsers")
        emitAll(
            db.collection("users")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .limit(100)
                .snapshots()
                .map { snap ->
                    if (!snap.metadata.isFromCache) {
                        FirestoreDiagnostics.recordListenerEmission("allUsers", snap.size())
                    }
                    snap.toObjects(UserAccount::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .filter { it.statusEnum != UserStatus.DELETED }
                        .sortedBy { it.displayName.lowercase() }
                }
                .onCompletion { FirestoreDiagnostics.unregisterListener(listenerToken) }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    if (auth.currentUser?.uid == uid) {
                        handleFirestoreError(firestoreError ?: error, OperationType.LIST, "users")
                    }
                    throw error
                },
        )
    }

    fun observeAccessRequests(): Flow<List<AccessRequest>> = flow {
        val uid = requireUserId()
        val listenerToken = FirestoreDiagnostics.registerListener("accessRequests")
        emitAll(
            db.collection("accessRequests")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .limit(60)
                .snapshots()
                .map { snap ->
                    if (!snap.metadata.isFromCache) {
                        FirestoreDiagnostics.recordListenerEmission("accessRequests", snap.size())
                    }
                    snap.toObjects(AccessRequest::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .sortedByDescending { it.createdAt ?: Timestamp(0, 0) }
                }
                .onCompletion { FirestoreDiagnostics.unregisterListener(listenerToken) }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    if (auth.currentUser?.uid == uid) {
                        handleFirestoreError(firestoreError ?: error, OperationType.LIST, "accessRequests")
                    }
                    throw error
                },
        )
    }

    fun observeNotifications(): Flow<List<NotificationItem>> = flow {
        if (useSupabase) {
            requireUserId()
            notificationsRefreshTrigger.collectLatest {
                val list = runCatching {
                    val arr = supabaseHttp.restGet(
                        "notifications",
                        mapOf(
                            "organization_id" to "eq.$MATHERRAM_ORG_ID",
                            "order" to "created_at.desc",
                            "limit" to "30",
                        ),
                    )
                    List(arr.length()) { arr.getJSONObject(it).toNotificationItem() }
                }.getOrDefault(emptyList())
                emit(list)
            }
            return@flow
        }
        val uid = requireUserId()
        val listenerToken = FirestoreDiagnostics.registerListener("notifications")
        emitAll(
            db.collection("notifications")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .limit(30)
                .snapshots()
                .map { snap ->
                    if (!snap.metadata.isFromCache) {
                        FirestoreDiagnostics.recordListenerEmission("notifications", snap.size())
                    }
                    snap.toObjects(NotificationItem::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .sortedByDescending { it.createdAt ?: Timestamp(0, 0) }
                }
                .onCompletion { FirestoreDiagnostics.unregisterListener(listenerToken) }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    if (auth.currentUser?.uid == uid) {
                        handleFirestoreError(firestoreError ?: error, OperationType.LIST, "notifications")
                    }
                    emit(emptyList())
                },
        )
    }

    suspend fun markNotificationRead(notificationId: String): Result<Unit> {
        if (useSupabase) {
            return runCatching {
                val uid = requireUserId()
                try {
                    supabaseHttp.rpc(
                        "fn_mark_notification_read",
                        JSONObject().put("p_notification_id", notificationId),
                        suppressMissingSchemaErrorLog = true,
                    )
                } catch (e: SupabaseException) {
                    if (!e.isSchemaMissing) throw e
                    val arr = supabaseHttp.restGet(
                        "notifications",
                        mapOf("id" to "eq.$notificationId", "select" to "id,read_by_uids", "limit" to "1"),
                    )
                    if (arr.length() > 0) {
                        val existing = arr.getJSONObject(0).optJSONArray("read_by_uids")
                        val nextUids = JSONArray()
                        var already = false
                        if (existing != null) {
                            for (i in 0 until existing.length()) {
                                val entry = existing.optString(i, "")
                                if (entry.isNotBlank()) {
                                    nextUids.put(entry)
                                    if (entry == uid) already = true
                                }
                            }
                        }
                        if (!already) {
                            nextUids.put(uid)
                            supabaseHttp.restPatch(
                                "notifications",
                                mapOf("id" to "eq.$notificationId"),
                                JSONObject().put("read_by_uids", nextUids).toString(),
                            )
                        }
                    }
                }
                notificationsRefreshTrigger.value += 1L
            }
        }
        return try {
            val uid = requireUserId()
            db.collection("notifications").document(notificationId)
                .update("readByUids", FieldValue.arrayUnion(uid))
                .await()
            FirestoreDiagnostics.recordWrite("notification_mark_read", 1)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, "notifications/$notificationId")
            Result.failure(e)
        }
    }

    /**
     * Aprueba una solicitud de acceso pendiente asignando el rol (por defecto Empleado),
     * activando la cuenta y notificando al usuario.
     */
    suspend fun approveAccessRequest(
        actor: UserAccount,
        targetUserId: String,
        targetUsername: String,
        targetDisplayName: String,
        assignedRole: UserRole = UserRole.EMPLOYEE,
        note: String = "",
    ): Result<Unit> {
        if (useSupabase) {
            return runCatching {
                val uid = requireUserId()
                require(actor.isOperational && actor.roleEnum.canManageEmployees()) {
                    "Solo un administrador activo puede autorizar cuentas."
                }
                require(targetUserId != uid) { "No puedes autorizar tu propia solicitud." }
                supabaseHttp.rpc(
                    "fn_approve_access_request",
                    JSONObject().apply {
                        put("p_target_user_id", targetUserId)
                        put("p_role", assignedRole.name)
                        put("p_note", note.trim().take(300))
                    },
                )
                Unit
            }
        }
        return try {
            val uid = requireUserId()
            require(actor.isOperational && actor.roleEnum.canManageEmployees()) {
                "Solo un administrador activo puede autorizar cuentas."
            }
            require(targetUserId != uid) { "No puedes autorizar tu propia solicitud." }

            val userRef = db.collection("users").document(targetUserId)
            val reqRef = db.collection("accessRequests").document(targetUserId)
            val notifRef = db.collection("notifications").document(
                "not_app_${UUID.randomUUID().toString().replace("-", "").take(14)}",
            )

            val batch = db.batch()
            batch.update(
                userRef,
                mapOf(
                    "role" to assignedRole.name,
                    "active" to true,
                    "status" to UserStatus.ACTIVE.name,
                    "statusReason" to note.trim().take(300).ifBlank { null },
                    "approvedByUid" to uid,
                    "approvedByName" to actor.displayName.take(120),
                    "approvedAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            )
            val reqExists = runCatching { reqRef.get().await().exists() }.getOrDefault(false)
            if (reqExists) {
                batch.update(
                    reqRef,
                    mapOf(
                        "status" to UserStatus.ACTIVE.name,
                        "assignedRole" to assignedRole.name,
                        "decisionReason" to note.trim().take(300).ifBlank { "Autorizado por administración." },
                        "reviewedByUid" to uid,
                        "reviewedByName" to actor.displayName.take(120),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                )
            }
            batch.set(
                notifRef,
                mapOf(
                    "targetRole" to "USER",
                    "targetUid" to targetUserId,
                    "type" to NotificationType.ACCOUNT_APPROVED.name,
                    "title" to "Cuenta autorizada",
                    "body" to "Tu acceso a MATHERRAM fue autorizado con rol ${assignedRole.labelEs}.",
                    "referenceCollection" to "users",
                    "referenceId" to targetUserId,
                    "readByUids" to emptyList<String>(),
                    "createdByUid" to uid,
                    "organizationId" to MATHERRAM_ORG_ID,
                    "createdAt" to FieldValue.serverTimestamp(),
                ),
            )
            batch.commit().await()

            writeAudit(
                actor = actor,
                action = "ACCESS_REQUEST_APPROVED",
                targetCollection = "users",
                targetId = targetUserId,
                summary = "Acceso aprobado para $targetDisplayName (@$targetUsername) con rol ${assignedRole.labelEs}.",
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, "users/$targetUserId")
            Result.failure(e)
        }
    }

    suspend fun rejectAccessRequest(
        actor: UserAccount,
        targetUserId: String,
        targetUsername: String,
        targetDisplayName: String,
        reason: String,
    ): Result<Unit> {
        if (useSupabase) {
            return runCatching {
                val uid = requireUserId()
                require(actor.isOperational && actor.roleEnum.canManageEmployees()) {
                    "Solo un administrador activo puede rechazar solicitudes."
                }
                require(targetUserId != uid) { "No puedes rechazar tu propia cuenta." }
                supabaseHttp.rpc(
                    "fn_reject_access_request",
                    JSONObject().apply {
                        put("p_target_user_id", targetUserId)
                        put("p_reason", reason.trim().ifBlank { "Solicitud no autorizada por administración." }.take(300))
                    },
                )
                Unit
            }
        }
        return try {
            val uid = requireUserId()
            require(actor.isOperational && actor.roleEnum.canManageEmployees()) {
                "Solo un administrador activo puede rechazar solicitudes."
            }
            require(targetUserId != uid) { "No puedes rechazar tu propia cuenta." }
            val cleanReason = reason.trim().ifBlank { "Solicitud no autorizada por administración." }.take(300)

            val userRef = db.collection("users").document(targetUserId)
            val reqRef = db.collection("accessRequests").document(targetUserId)
            val batch = db.batch()
            batch.update(
                userRef,
                mapOf(
                    "active" to false,
                    "status" to UserStatus.REJECTED.name,
                    "statusReason" to cleanReason,
                    "rejectedByUid" to uid,
                    "rejectedByName" to actor.displayName.take(120),
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            )
            val reqExists = runCatching { reqRef.get().await().exists() }.getOrDefault(false)
            if (reqExists) {
                batch.update(
                    reqRef,
                    mapOf(
                        "status" to UserStatus.REJECTED.name,
                        "decisionReason" to cleanReason,
                        "reviewedByUid" to uid,
                        "reviewedByName" to actor.displayName.take(120),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                )
            }
            batch.commit().await()

            writeAudit(
                actor = actor,
                action = "ACCESS_REQUEST_REJECTED",
                targetCollection = "users",
                targetId = targetUserId,
                summary = "Acceso rechazado para $targetDisplayName (@$targetUsername): $cleanReason",
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, "users/$targetUserId")
            Result.failure(e)
        }
    }

    private suspend fun countActiveAdmins(): Int {
        val snap = db.collection("users")
            .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
            .whereEqualTo("role", UserRole.ADMIN.name)
            .whereEqualTo("active", true)
            .get()
            .await()
        FirestoreDiagnostics.recordQueryRead("count_active_admins", snap.size())
        return snap.toObjects(UserAccount::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            .count { it.isOperational }
    }

    suspend fun fetchOperationalSettingsOnce(): OperationalSettings {
        if (useSupabase) {
            return runCatching {
                requireUserId()
                val arr = supabaseHttp.restGet("operational_settings", mapOf("id" to "eq.warehouse_default"))
                if (arr.length() > 0) arr.getJSONObject(0).toOperationalSettings() else OperationalSettings()
            }.getOrDefault(OperationalSettings())
        }
        val path = "settings/warehouse_default"
        return try {
            requireUserId()
            val snap = db.collection("settings").document("warehouse_default").get().await()
            FirestoreDiagnostics.recordSingleGet("settings_get", snap.exists())
            if (snap.exists()) {
                snap.toObject(OperationalSettings::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                    ?: OperationalSettings()
            } else {
                OperationalSettings()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.GET, path)
            OperationalSettings()
        }
    }

    fun observeOperationalSettings(): Flow<OperationalSettings> = flow {
        if (useSupabase) {
            emit(fetchOperationalSettingsOnce())
            return@flow
        }
        val uid = requireUserId()
        val path = "settings/warehouse_default"
        val listenerToken = FirestoreDiagnostics.registerListener("operationalSettings")
        emitAll(
            db.collection("settings").document("warehouse_default")
                .snapshots()
                .map { snap ->
                    if (!snap.metadata.isFromCache) {
                        FirestoreDiagnostics.recordListenerEmission("operationalSettings", if (snap.exists()) 1 else 0)
                    }
                    if (snap.exists()) {
                        snap.toObject(OperationalSettings::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                            ?: OperationalSettings()
                    } else {
                        OperationalSettings()
                    }
                }
                .onCompletion { FirestoreDiagnostics.unregisterListener(listenerToken) }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    if (auth.currentUser?.uid == uid) {
                        handleFirestoreError(firestoreError ?: error, OperationType.GET, path)
                    }
                    emit(OperationalSettings())
                },
        )
    }

    suspend fun createEmployeeAccount(
        context: Context,
        actor: UserAccount,
        username: String,
        displayName: String,
        role: UserRole,
        temporaryPassword: String,
    ): Result<UserAccount> {
        val cleanUser = normalizeUsername(username)
        val cleanName = displayName.trim()
        if (useSupabase) {
            return runCatching {
                requireUserId()
                require(actor.isOperational && actor.roleEnum.canManageEmployees()) {
                    "Solo un administrador activo puede crear cuentas."
                }
                require(isValidUsernameFormat(cleanUser)) {
                    "El usuario debe tener entre 3 y 32 caracteres (minúsculas, números, ., _, -)."
                }
                require(cleanName.length in 2..120) { "El nombre completo debe tener entre 2 y 120 caracteres." }
                require(isStrongEnoughPassword(temporaryPassword)) {
                    "La contraseña temporal debe tener al menos 8 caracteres combinando letras y números."
                }
                val resJson = edgeClient.adminCreateEmployee(
                    username = cleanUser,
                    displayName = cleanName,
                    role = role.name,
                    temporaryPassword = temporaryPassword,
                ).getOrThrow()
                resJson.getJSONObject("user").toUserAccount()
            }
        }
        return try {
            val uid = requireUserId()
            require(actor.isOperational && actor.roleEnum.canManageEmployees()) {
                "Solo un administrador activo puede crear cuentas."
            }
            require(isValidUsernameFormat(cleanUser)) {
                "El usuario debe tener entre 3 y 32 caracteres (minúsculas, números, ., _, -)."
            }
            require(cleanName.length in 2..120) { "El nombre completo debe tener entre 2 y 120 caracteres." }
            require(isStrongEnoughPassword(temporaryPassword)) {
                "La contraseña temporal debe tener al menos 8 caracteres combinando letras y números."
            }

            val existingSnap = db.collection("users")
                .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                .whereEqualTo("username", cleanUser)
                .limit(1)
                .get()
                .await()
            if (!existingSnap.isEmpty) {
                return Result.failure(IllegalStateException("Ya existe un empleado con el usuario @$cleanUser."))
            }

            val newUid = provisionEmployeeAuthAccount(context, cleanUser, temporaryPassword).getOrElse {
                return Result.failure(it)
            }

            val userDocRef = db.collection("users").document(newUid)
            userDocRef.set(
                mapOf(
                    "userId" to newUid,
                    "username" to cleanUser,
                    "displayName" to cleanName,
                    "role" to role.name,
                    "active" to true,
                    "status" to UserStatus.ACTIVE.name,
                    "mustChangePassword" to true,
                    "approvedByUid" to uid,
                    "approvedByName" to actor.displayName.take(120),
                    "approvedAt" to FieldValue.serverTimestamp(),
                    "organizationId" to MATHERRAM_ORG_ID,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            ).await()

            writeAudit(
                actor = actor,
                action = "EMPLOYEE_CREATED",
                targetCollection = "users",
                targetId = newUid,
                summary = "Cuenta creada para $cleanName (@$cleanUser) con rol ${role.labelEs}.",
            )

            val created = userDocRef.get().await().toObject(
                UserAccount::class.java,
                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
            ) ?: UserAccount(
                id = newUid,
                userId = newUid,
                username = cleanUser,
                displayName = cleanName,
                role = role.name,
                active = true,
                status = UserStatus.ACTIVE.name,
                mustChangePassword = true,
            )
            Result.success(created)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, "users")
            Result.failure(e)
        }
    }

    suspend fun updateEmployeeAccount(
        actor: UserAccount,
        targetUserId: String,
        displayName: String,
        role: UserRole,
        active: Boolean,
        statusReason: String? = null,
    ): Result<Unit> {
        if (useSupabase) {
            return runCatching {
                val uid = requireUserId()
                require(actor.isOperational && actor.roleEnum.canManageEmployees()) {
                    "Solo un administrador activo puede modificar cuentas."
                }
                require(targetUserId != uid) { "No puedes modificar tu propio rol ni suspender tu propia cuenta." }
                edgeClient.adminUpdateEmployee(
                    targetUserId = targetUserId,
                    displayName = displayName.trim(),
                    role = role.name,
                    active = active,
                    statusReason = statusReason,
                ).getOrThrow()
                Unit
            }
        }
        val path = "users/$targetUserId"
        return try {
            val uid = requireUserId()
            require(actor.isOperational && actor.roleEnum.canManageEmployees()) {
                "Solo un administrador activo puede modificar cuentas."
            }
            require(targetUserId != uid) { "No puedes modificar tu propio rol ni suspender tu propia cuenta." }
            require(displayName.trim().length in 2..120) { "El nombre debe tener entre 2 y 120 caracteres." }

            val targetSnap = db.collection("users").document(targetUserId).get().await()
            val targetCurrent = targetSnap.toObject(UserAccount::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                ?: return Result.failure(IllegalStateException("Usuario no encontrado."))

            // Protege al último administrador activo contra eliminación/suspensión/degradación (§6)
            if (targetCurrent.roleEnum == UserRole.ADMIN && targetCurrent.isOperational && (!active || role != UserRole.ADMIN)) {
                val activeAdmins = countActiveAdmins()
                require(activeAdmins > 1) {
                    "No se puede suspender o cambiar el rol del último Administrador activo."
                }
            }

            val nextStatus = if (active) UserStatus.ACTIVE else UserStatus.SUSPENDED
            val updates = mutableMapOf<String, Any?>(
                "displayName" to displayName.trim(),
                "role" to role.name,
                "active" to active,
                "status" to nextStatus.name,
                "statusReason" to statusReason?.trim()?.take(300)?.ifBlank { null },
                "updatedAt" to FieldValue.serverTimestamp(),
            )
            if (!active) {
                updates["suspendedByUid"] = uid
                updates["suspendedByName"] = actor.displayName.take(120)
            } else {
                updates["approvedByUid"] = uid
                updates["approvedByName"] = actor.displayName.take(120)
            }

            db.collection("users").document(targetUserId).update(updates).await()

            writeAudit(
                actor = actor,
                action = if (active) "EMPLOYEE_UPDATED" else "EMPLOYEE_SUSPENDED",
                targetCollection = "users",
                targetId = targetUserId,
                summary = "Actualizado ${displayName.trim()}: rol=${role.labelEs}, estado=${nextStatus.labelEs}.",
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun deleteEmployeeAccount(
        actor: UserAccount,
        targetUserId: String,
        reason: String,
    ): Result<UserDeleteResult> {
        if (!useSupabase) {
            return Result.failure(
                UnsupportedOperationException("La eliminación definitiva de cuentas requiere conexión con Supabase."),
            )
        }
        return runCatching {
            val uid = requireUserId()
            require(actor.isOperational && actor.roleEnum.canManageEmployees()) {
                "Solo un administrador activo puede eliminar cuentas."
            }
            require(targetUserId != uid) { "No puedes eliminar tu propia cuenta." }
            val cleanReason = reason.trim().ifBlank { "Cuenta eliminada por administración." }.take(300)
            edgeClient.adminDeleteEmployee(
                targetUserId = targetUserId,
                reason = cleanReason,
            ).getOrThrow()
        }
    }

    suspend fun adminResetEmployeePassword(
        actor: UserAccount,
        targetUserId: String,
        newTemporaryPassword: String,
    ): Result<Unit> {
        if (useSupabase) {
            return runCatching {
                requireUserId()
                require(actor.isOperational && actor.roleEnum.canManageEmployees()) {
                    "Solo un administrador activo puede restablecer contraseñas."
                }
                require(isStrongEnoughPassword(newTemporaryPassword)) {
                    "La nueva contraseña debe tener al menos 8 caracteres combinando letras y números."
                }
                edgeClient.adminResetEmployeePassword(targetUserId, newTemporaryPassword).getOrThrow()
            }
        }
        return try {
            val currentUser = auth.currentUser
                ?: return Result.failure(IllegalStateException("Sesión no iniciada."))
            require(actor.isOperational && actor.roleEnum.canManageEmployees()) {
                "Solo un administrador activo puede restablecer contraseñas."
            }
            require(isStrongEnoughPassword(newTemporaryPassword)) {
                "La nueva contraseña debe tener al menos 8 caracteres combinando letras y números."
            }

            val idToken = currentUser.getIdToken(true).await().token
                ?: return Result.failure(IllegalStateException("No se pudo validar el token de administrador."))
            val projectId = FirebaseApp.getInstance().options.projectId
                ?: return Result.failure(IllegalStateException("Proyecto Firebase no configurado."))
            val endpoint = "https://$FUNCTIONS_REGION-$projectId.cloudfunctions.net/adminResetEmployeePassword"

            withContext(Dispatchers.IO) {
                val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 12_000
                    readTimeout = 15_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    setRequestProperty("Authorization", "Bearer $idToken")
                }
                val body = JSONObject().apply {
                    put("targetUid", targetUserId)
                    put("newPassword", newTemporaryPassword)
                }.toString()
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }

                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val rawResponse = stream?.let { s ->
                    BufferedReader(InputStreamReader(s, Charsets.UTF_8)).use { it.readText() }
                }.orEmpty()
                conn.disconnect()

                if (code !in 200..299) {
                    val serverMsg = runCatching { JSONObject(rawResponse).optString("error") }.getOrNull()
                    val msg = when {
                        code == 404 -> "Servicio adminResetEmployeePassword no desplegado en Firebase Functions (requiere plan Blaze)."
                        !serverMsg.isNullOrBlank() -> serverMsg
                        else -> "El servidor rechazó el restablecimiento (código $code)."
                    }
                    throw IllegalStateException(msg)
                }
            }

            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "adminResetEmployeePassword failed", e)
            Result.failure(e)
        }
    }

    suspend fun updateOwnDisplayName(displayName: String): Result<Unit> {
        if (useSupabase) {
            return runCatching {
                val uid = requireUserId()
                val trimmed = displayName.trim()
                require(trimmed.length in 2..120) { "El nombre debe tener entre 2 y 120 caracteres." }
                try {
                    supabaseHttp.rpc(
                        "fn_update_own_profile",
                        JSONObject().put("p_display_name", trimmed),
                        suppressMissingSchemaErrorLog = true,
                    )
                } catch (e: SupabaseException) {
                    if (!e.isSchemaMissing) throw e
                    supabaseHttp.restPatch(
                        "users",
                        mapOf("id" to "eq.$uid"),
                        JSONObject().put("display_name", trimmed).toString(),
                    )
                }
                profileRefreshTrigger.value += 1L
                Unit
            }
        }
        val uid = auth.currentUser?.uid ?: return Result.failure(IllegalStateException("Sesión no iniciada."))
        val path = "users/$uid"
        return try {
            val trimmed = displayName.trim()
            require(trimmed.length in 2..120) { "El nombre debe tener entre 2 y 120 caracteres." }
            db.collection("users").document(uid).update(
                mapOf(
                    "displayName" to trimmed,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun clearOwnMustChangePassword(): Result<Unit> {
        if (useSupabase) {
            return runCatching {
                val uid = requireUserId()
                try {
                    supabaseHttp.rpc(
                        "fn_complete_password_change",
                        JSONObject(),
                        suppressMissingSchemaErrorLog = true,
                    )
                } catch (e: SupabaseException) {
                    if (!e.isSchemaMissing) throw e
                    supabaseHttp.restPatch(
                        "users",
                        mapOf("id" to "eq.$uid"),
                        JSONObject().put("must_change_password", false).toString(),
                    )
                }
                profileRefreshTrigger.value += 1L
                Unit
            }
        }
        val uid = auth.currentUser?.uid ?: return Result.failure(IllegalStateException("Sesión no iniciada."))
        return try {
            db.collection("users").document(uid).update(
                mapOf(
                    "mustChangePassword" to false,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, "users/$uid")
            Result.failure(e)
        }
    }

    suspend fun updateOperationalSettings(
        actor: UserAccount,
        lockDurationSeconds: Long,
        requirePhotoOnIncident: Boolean,
        allowAdminDuplicateOverride: Boolean,
    ): Result<Unit> {
        if (useSupabase) {
            return runCatching {
                val uid = requireUserId()
                require(actor.isOperational && actor.roleEnum.canManageSettings()) {
                    "Solo un administrador activo puede modificar la configuración."
                }
                require(lockDurationSeconds in 60L..1800L) { "La vigencia de reserva debe estar entre 60 y 1800 segundos." }
                try {
                    supabaseHttp.rpc(
                        "fn_update_operational_settings",
                        JSONObject().apply {
                            put("p_lock_duration_seconds", lockDurationSeconds)
                            put("p_require_photo_on_incident", requirePhotoOnIncident)
                            put("p_allow_admin_duplicate_override", allowAdminDuplicateOverride)
                        },
                        suppressMissingSchemaErrorLog = true,
                    )
                } catch (e: SupabaseException) {
                    if (!e.isSchemaMissing) throw e
                    supabaseHttp.restUpsert(
                        "operational_settings",
                        JSONObject().apply {
                            put("id", "warehouse_default")
                            put("lock_duration_seconds", lockDurationSeconds)
                            put("require_photo_on_incident", requirePhotoOnIncident)
                            put("allow_admin_duplicate_override", allowAdminDuplicateOverride)
                            put("organization_id", MATHERRAM_ORG_ID)
                            put("updated_by_uid", uid)
                        }.toString(),
                        onConflict = "id",
                    )
                }
                Unit
            }
        }
        val path = "settings/warehouse_default"
        return try {
            val uid = requireUserId()
            require(actor.isOperational && actor.roleEnum.canManageSettings()) {
                "Solo un administrador activo puede modificar la configuración."
            }
            require(lockDurationSeconds in 60L..1800L) { "La vigencia de reserva debe estar entre 60 y 1800 segundos." }

            db.collection("settings").document("warehouse_default").set(
                mapOf(
                    "lockDurationSeconds" to lockDurationSeconds,
                    "requirePhotoOnIncident" to requirePhotoOnIncident,
                    "allowAdminDuplicateOverride" to allowAdminDuplicateOverride,
                    "organizationId" to MATHERRAM_ORG_ID,
                    "updatedByUid" to uid,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
            FirestoreDiagnostics.recordWrite("settings_update", 1)

            writeAudit(
                actor = actor,
                action = "SETTINGS_UPDATED",
                targetCollection = "settings",
                targetId = "warehouse_default",
                summary = "Vigencia de reserva=${lockDurationSeconds}s, foto obligatoria=$requirePhotoOnIncident.",
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    suspend fun fetchSystemHealthMetrics(activeRealtimeConnections: Int = 0): SystemHealthUiState {
        val ctx = appContext
        val (localStats, transfer, paused) = withContext(Dispatchers.IO) {
            val stats = ctx?.let { CatalogLocalCache.getInstance(it).getLocalStorageDiagnostics() }
            val net = ctx?.let { SupabaseHttpClient.getInstance(it).transferMetrics.value }
            val srvPaused = ctx?.let { SupabaseHttpClient.getInstance(it).isServerPaused.value } ?: false
            Triple(stats, net, srvPaused)
        }

        if (!useSupabase) {
            return SystemHealthUiState(
                isLoading = false,
                backendModeLabel = "Firebase legado (Supabase pendiente de configurar)",
                isSupabaseConfigured = false,
                isDriveConfigured = false,
                isServerPaused = false,
                sqliteDbBytes = localStats?.sqliteDbBytes ?: 0L,
                driveLocalCacheBytes = localStats?.driveCacheBytes ?: 0L,
                pendingSyncCount = localStats?.pendingSyncOpsCount ?: 0,
                activeRealtimeConnections = activeRealtimeConnections,
                localProductCount = localStats?.localProductCount ?: 0,
                catalogVersion = localStats?.catalogVersion ?: 0L,
                lastCatalogSyncMs = localStats?.lastCatalogSyncMs ?: 0L,
                lastCheckedAtMs = System.currentTimeMillis(),
            )
        }

        val remoteResult = edgeClient.fetchAdminSystemMetrics()
        val nowMs = System.currentTimeMillis()
        return remoteResult.fold(
            onSuccess = { json ->
                val dbObj = json.optJSONObject("database")
                val drvObj = json.optJSONObject("drive")
                val dbUsed = dbObj?.optLong("db_size_bytes", -1L)?.takeIf { it >= 0L }
                val dbLimit = dbObj?.optLong("db_free_limit_bytes", SUPABASE_FREE_DB_LIMIT_BYTES) ?: SUPABASE_FREE_DB_LIMIT_BYTES
                val driveConfigured = drvObj?.optBoolean("configured", false) == true
                val driveUsed = if (driveConfigured) drvObj?.optLong("usageBytes", 0L) else null
                val driveLimit = if (driveConfigured) drvObj?.optLong("limitBytes", 0L) else null
                val driveAvail = if (driveConfigured) drvObj?.optLong("availableBytes", 0L) else null
                val lastBkp = dbObj?.optJSONObject("last_backup")
                SystemHealthUiState(
                    isLoading = false,
                    backendModeLabel = "Supabase Free + Google Drive privado",
                    isSupabaseConfigured = true,
                    isDriveConfigured = driveConfigured,
                    isServerPaused = supabaseHttp.isServerPaused.value,
                    dbUsedBytes = dbUsed,
                    dbLimitBytes = dbLimit,
                    dbThreshold = evaluateStorageThreshold(dbUsed ?: 0L, dbLimit),
                    driveUsedBytes = driveUsed,
                    driveLimitBytes = driveLimit,
                    driveAvailableBytes = driveAvail,
                    sqliteDbBytes = localStats?.sqliteDbBytes ?: 0L,
                    driveLocalCacheBytes = localStats?.driveCacheBytes ?: 0L,
                    pendingSyncCount = localStats?.pendingSyncOpsCount ?: 0,
                    activeRealtimeConnections = activeRealtimeConnections,
                    sessionUploadedBytes = transfer?.bytesUploaded ?: 0L,
                    sessionDownloadedBytes = transfer?.bytesDownloaded ?: 0L,
                    localProductCount = localStats?.localProductCount ?: 0,
                    catalogVersion = dbObj?.optLong("catalog_version", localStats?.catalogVersion ?: 0L) ?: 0L,
                    lastCatalogSyncMs = localStats?.lastCatalogSyncMs ?: 0L,
                    lastBackupFileName = lastBkp?.optString("file_name")?.takeIf { it.isNotBlank() },
                    lastBackupCreatedAt = lastBkp?.optString("created_at")?.takeIf { it.isNotBlank() },
                    lastBackupSha256 = lastBkp?.optString("sha256_hash")?.takeIf { it.isNotBlank() },
                    lastCheckedAtMs = nowMs,
                    errorMessage = if (!driveConfigured) drvObj?.optString("error")?.takeIf { it.isNotBlank() } else null,
                )
            },
            onFailure = { err ->
                SystemHealthUiState(
                    isLoading = false,
                    backendModeLabel = "Supabase Free + Google Drive privado",
                    isSupabaseConfigured = true,
                    isDriveConfigured = false,
                    isServerPaused = paused,
                    sqliteDbBytes = localStats?.sqliteDbBytes ?: 0L,
                    driveLocalCacheBytes = localStats?.driveCacheBytes ?: 0L,
                    pendingSyncCount = localStats?.pendingSyncOpsCount ?: 0,
                    activeRealtimeConnections = activeRealtimeConnections,
                    sessionUploadedBytes = transfer?.bytesUploaded ?: 0L,
                    sessionDownloadedBytes = transfer?.bytesDownloaded ?: 0L,
                    localProductCount = localStats?.localProductCount ?: 0,
                    catalogVersion = localStats?.catalogVersion ?: 0L,
                    lastCatalogSyncMs = localStats?.lastCatalogSyncMs ?: 0L,
                    lastCheckedAtMs = nowMs,
                    errorMessage = toUserFacingErrorMessage(err, "No se pudieron consultar métricas del servidor."),
                )
            },
        )
    }

    suspend fun triggerBackupToDrive(): Result<BackupExportResult> {
        if (!useSupabase) {
            return Result.failure(IllegalStateException("Configura Supabase y Google Drive para crear respaldos automáticos."))
        }
        return edgeClient.triggerBackupToDrive()
    }

    suspend fun pruneDatabaseStorage(): Result<String> {
        if (!useSupabase) {
            return Result.failure(IllegalStateException("Disponible solo en modo Supabase PostgreSQL."))
        }
        return edgeClient.pruneDatabaseStorage(retentionDays = 14).map { json ->
            val pruned = json.optJSONObject("pruned")
            val opIds = pruned?.optInt("operation_ids_deleted", 0) ?: 0
            val locks = pruned?.optInt("count_locks_deleted", 0) ?: 0
            val notifs = pruned?.optInt("notifications_deleted", 0) ?: 0
            val driveMeta = pruned?.optInt("orphan_drive_files_deleted", 0) ?: 0
            val driveQueued = pruned?.optInt("orphan_drive_files_queued", 0) ?: 0
            val total = opIds + locks + notifs + driveMeta
            if (total == 0 && driveQueued == 0) {
                "Base optimizada: sin registros temporales caducados por depurar."
            } else {
                buildString {
                    append("Depurados $total registros temporales ($opIds operaciones, $locks candados, $notifs notif., $driveMeta refs Drive)")
                    if (driveQueued > 0) {
                        append(" · $driveQueued archivo(s) huérfano(s) de Drive en cola segura")
                    }
                    append(".")
                }
            }
        }
    }

    private suspend fun writeAudit(
        actor: UserAccount,
        action: String,
        targetCollection: String,
        targetId: String,
        summary: String,
    ) {
        val logId = "aud_${UUID.randomUUID().toString().replace("-", "").take(20)}"
        val safeTargetId = targetId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(120).ifBlank { "target" }
        db.collection("auditLogs").document(logId).set(
            mapOf(
                "action" to action,
                "actorUid" to actor.userId,
                "actorName" to actor.displayName.take(120),
                "actorRole" to actor.role,
                "targetCollection" to targetCollection,
                "targetId" to safeTargetId,
                "summary" to summary.take(600),
                "organizationId" to MATHERRAM_ORG_ID,
                "createdAt" to FieldValue.serverTimestamp(),
            ),
        ).await()
        FirestoreDiagnostics.recordWrite("audit_log_write", 1)
    }

    private val profileRefreshTrigger = MutableStateFlow(0L)
    private val notificationsRefreshTrigger = MutableStateFlow(0L)

    fun refreshObservedUserAndNotifications() {
        profileRefreshTrigger.value += 1L
        notificationsRefreshTrigger.value += 1L
    }
}
