package com.example.data.auth

import android.content.Context
import android.util.Log
import com.example.data.local.LocalPreferencesStore
import com.example.data.remote.SupabaseConfig
import com.example.data.remote.SupabaseException
import com.example.data.remote.SupabaseHttpClient
import com.example.domain.model.isStrongEnoughPassword
import com.example.domain.model.isValidUsernameFormat
import com.example.domain.model.normalizeUsername
import com.example.domain.model.usernameToInternalAuthEmail
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.FirebaseTooManyRequestsException
import com.google.firebase.auth.EmailAuthProvider
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseAuthInvalidCredentialsException
import com.google.firebase.auth.FirebaseAuthInvalidUserException
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import com.google.firebase.auth.FirebaseAuthWeakPasswordException
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.auth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

private const val TAG = "AuthManager"
private const val PROVISIONER_APP_NAME = "matherram_staff_provisioner"

data class UnifiedAuthSession(
    val uid: String,
    val email: String,
    val username: String,
)

fun observeUnifiedAuthSession(
    context: Context,
    auth: FirebaseAuth = Firebase.auth,
): Flow<UnifiedAuthSession?> {
    if (SupabaseConfig.isConfigured) {
        val client = SupabaseHttpClient.getInstance(context)
        return callbackFlow {
            val job = launch {
                client.session.collect { sess ->
                    trySend(
                        sess?.let {
                            UnifiedAuthSession(
                                uid = it.userId,
                                email = it.email,
                                username = it.email.substringBefore("@").let(::normalizeUsername),
                            )
                        },
                    )
                }
            }
            awaitClose { job.cancel() }
        }
    }
    return callbackFlow {
        val listener = FirebaseAuth.AuthStateListener { firebaseAuth ->
            val u = firebaseAuth.currentUser
            trySend(
                u?.let {
                    UnifiedAuthSession(
                        uid = it.uid,
                        email = it.email.orEmpty(),
                        username = it.email?.substringBefore("@")?.let(::normalizeUsername).orEmpty(),
                    )
                },
            )
        }
        auth.addAuthStateListener(listener)
        awaitClose { auth.removeAuthStateListener(listener) }
    }
}

fun FirebaseAuth.authStateFlow(): Flow<FirebaseUser?> = callbackFlow {
    val listener = FirebaseAuth.AuthStateListener { firebaseAuth ->
        trySend(firebaseAuth.currentUser)
    }
    addAuthStateListener(listener)
    awaitClose { removeAuthStateListener(listener) }
}

sealed interface UsernameSignInResult {
    data object Success : UsernameSignInResult
    data class InvalidCredentials(val lockoutSeconds: Long) : UsernameSignInResult
    data class RateLimited(val remainingSeconds: Long) : UsernameSignInResult
    data class Error(val message: String) : UsernameSignInResult
}

/**
 * Autenticación exclusiva por Usuario + Contraseña respaldada por Firebase Authentication.
 * Nunca expone identificadores internos al usuario y nunca revela si un nombre de usuario existe.
 */
suspend fun signInWithUsernameAndPassword(
    rawUsername: String,
    password: String,
    preferencesStore: LocalPreferencesStore,
    auth: FirebaseAuth = Firebase.auth,
    context: Context? = null,
): UsernameSignInResult {
    val throttle = preferencesStore.getLoginThrottle()
    val remaining = throttle.remainingLockoutSeconds()
    if (remaining > 0L) {
        return UsernameSignInResult.RateLimited(remaining)
    }

    val cleanUser = normalizeUsername(rawUsername)
    if (cleanUser.isBlank() || password.isBlank()) {
        return UsernameSignInResult.Error("Ingresa tu usuario y contraseña.")
    }

    if (!isValidUsernameFormat(cleanUser)) {
        val lock = preferencesStore.recordFailedLoginAttempt()
        return UsernameSignInResult.InvalidCredentials(lock)
    }

    if (SupabaseConfig.isConfigured && context != null) {
        val internalId = usernameToInternalAuthEmail(cleanUser)
        val res = SupabaseHttpClient.getInstance(context).signInWithPassword(internalId, password)
        return res.fold(
            onSuccess = {
                preferencesStore.clearLoginThrottle()
                UsernameSignInResult.Success
            },
            onFailure = { err ->
                val se = err as? SupabaseException
                when {
                    se?.isServerPaused == true -> UsernameSignInResult.Error(se.message)
                    se?.isRateLimited == true -> UsernameSignInResult.RateLimited(60L)
                    se?.httpStatus == 400 || se?.httpStatus == 401 -> {
                        val lock = preferencesStore.recordFailedLoginAttempt()
                        UsernameSignInResult.InvalidCredentials(lock)
                    }
                    else -> UsernameSignInResult.Error(se?.message ?: "Sin conexión con el servidor MATHERRAM.")
                }
            },
        )
    }

    return try {
        val internalId = usernameToInternalAuthEmail(cleanUser)
        auth.signInWithEmailAndPassword(internalId, password).await()
        preferencesStore.clearLoginThrottle()
        UsernameSignInResult.Success
    } catch (e: CancellationException) {
        throw e
    } catch (e: FirebaseAuthInvalidUserException) {
        Log.w(TAG, "Login failed: invalid user")
        val lock = preferencesStore.recordFailedLoginAttempt()
        UsernameSignInResult.InvalidCredentials(lock)
    } catch (e: FirebaseAuthInvalidCredentialsException) {
        Log.w(TAG, "Login failed: invalid credentials")
        val lock = preferencesStore.recordFailedLoginAttempt()
        UsernameSignInResult.InvalidCredentials(lock)
    } catch (e: FirebaseTooManyRequestsException) {
        Log.w(TAG, "Login rate-limited by Firebase", e)
        UsernameSignInResult.RateLimited(60L)
    } catch (e: FirebaseNetworkException) {
        Log.w(TAG, "Network error during login", e)
        UsernameSignInResult.Error("Sin conexión al servidor. Verifica tu acceso a internet e intenta nuevamente.")
    } catch (e: FirebaseAuthException) {
        Log.e(TAG, "FirebaseAuth error code=${e.errorCode}", e)
        if (e.errorCode == "ERROR_OPERATION_NOT_ALLOWED") {
            UsernameSignInResult.Error("El acceso por usuario y contraseña no está habilitado en Firebase Authentication.")
        } else {
            val lock = preferencesStore.recordFailedLoginAttempt()
            UsernameSignInResult.InvalidCredentials(lock)
        }
    } catch (e: Exception) {
        Log.e(TAG, "Unexpected sign-in error", e)
        UsernameSignInResult.Error("No fue posible validar tus credenciales. Intenta nuevamente.")
    }
}

/**
 * Crea una cuenta de empleado en Firebase Authentication usando una instancia secundaria de FirebaseApp
 * para no cerrar la sesión activa del Administrador que realiza el alta.
 */
suspend fun provisionEmployeeAuthAccount(
    context: Context,
    rawUsername: String,
    temporaryPassword: String,
): Result<String> {
    val cleanUser = normalizeUsername(rawUsername)
    if (!isValidUsernameFormat(cleanUser)) {
        return Result.failure(
            IllegalArgumentException("El usuario debe tener entre 3 y 32 caracteres (letras minúsculas, números, punto, guion o guion bajo)."),
        )
    }
    if (!isStrongEnoughPassword(temporaryPassword)) {
        return Result.failure(
            IllegalArgumentException("La contraseña debe tener al menos 8 caracteres combinando letras y números."),
        )
    }

    return try {
        val defaultApp = FirebaseApp.getInstance()
        val secondaryApp = FirebaseApp.getApps(context)
            .firstOrNull { it.name == PROVISIONER_APP_NAME }
            ?: FirebaseApp.initializeApp(context, defaultApp.options, PROVISIONER_APP_NAME)
        val secondaryAuth = FirebaseAuth.getInstance(secondaryApp)

        val internalId = usernameToInternalAuthEmail(cleanUser)
        val res = secondaryAuth.createUserWithEmailAndPassword(internalId, temporaryPassword).await()
        val newUid = res.user?.uid
            ?: throw IllegalStateException("No se obtuvo el identificador del usuario creado.")
        secondaryAuth.signOut()
        Result.success(newUid)
    } catch (e: CancellationException) {
        throw e
    } catch (_: FirebaseAuthUserCollisionException) {
        Result.failure(IllegalStateException("Ya existe una cuenta registrada con ese nombre de usuario."))
    } catch (_: FirebaseAuthWeakPasswordException) {
        Result.failure(IllegalArgumentException("La contraseña no cumple con la seguridad mínima requerida."))
    } catch (e: FirebaseTooManyRequestsException) {
        Result.failure(IllegalStateException("Demasiados intentos en el servidor. Espera unos minutos antes de reintentar."))
    } catch (e: FirebaseNetworkException) {
        Result.failure(IllegalStateException("Se requiere conexión a internet para crear la cuenta del empleado."))
    } catch (e: FirebaseAuthException) {
        Log.e(TAG, "Failed provisioning employee account: code=${e.errorCode}", e)
        val message = if (e.errorCode == "ERROR_OPERATION_NOT_ALLOWED") {
            "El proveedor Correo electrónico/Contraseña está deshabilitado en Firebase Authentication. Actívalo en la Consola de Firebase (Authentication > Sign-in method)."
        } else {
            "No se pudo registrar la cuenta de acceso del empleado (${e.errorCode})."
        }
        Result.failure(IllegalStateException(message))
    } catch (e: Exception) {
        Log.e(TAG, "Failed provisioning employee account", e)
        Result.failure(IllegalStateException("No se pudo registrar la cuenta de acceso del empleado."))
    }
}

/**
 * Crea la credencial del primer administrador en Firebase Auth durante el alta inicial única.
 */
suspend fun createInitialAdminAuth(
    rawUsername: String,
    password: String,
    auth: FirebaseAuth = Firebase.auth,
): Result<String> {
    val cleanUser = normalizeUsername(rawUsername)
    if (!isValidUsernameFormat(cleanUser)) {
        return Result.failure(
            IllegalArgumentException("El usuario debe tener entre 3 y 32 caracteres (minúsculas, números, ., _, -)."),
        )
    }
    if (!isStrongEnoughPassword(password)) {
        return Result.failure(
            IllegalArgumentException("La contraseña debe tener al menos 8 caracteres combinando letras y números."),
        )
    }
    return try {
        val internalId = usernameToInternalAuthEmail(cleanUser)
        val res = auth.createUserWithEmailAndPassword(internalId, password).await()
        val uid = res.user?.uid ?: throw IllegalStateException("No se pudo inicializar el usuario.")
        Result.success(uid)
    } catch (e: CancellationException) {
        throw e
    } catch (_: FirebaseAuthUserCollisionException) {
        Result.failure(
            IllegalStateException("Ese usuario ya está registrado en autenticación. Cierra este cuadro e inicia sesión con ese usuario y su contraseña para completar tu perfil."),
        )
    } catch (_: FirebaseAuthWeakPasswordException) {
        Result.failure(IllegalArgumentException("La contraseña no cumple con la seguridad mínima requerida."))
    } catch (e: FirebaseTooManyRequestsException) {
        Result.failure(IllegalStateException("Demasiados intentos en el servidor. Espera unos minutos antes de reintentar."))
    } catch (e: FirebaseNetworkException) {
        Result.failure(IllegalStateException("Se requiere conexión a internet para inicializar el administrador."))
    } catch (e: FirebaseAuthException) {
        Log.e(TAG, "Initial admin auth creation failed: code=${e.errorCode}", e)
        val message = if (e.errorCode == "ERROR_OPERATION_NOT_ALLOWED") {
            "El proveedor Correo electrónico/Contraseña está deshabilitado en Firebase Authentication. Actívalo en la Consola de Firebase (Authentication > Sign-in method)."
        } else {
            "No se pudo crear la credencial del administrador inicial (${e.errorCode})."
        }
        Result.failure(IllegalStateException(message))
    } catch (e: Exception) {
        Log.e(TAG, "Initial admin auth creation failed", e)
        Result.failure(IllegalStateException("No se pudo crear la credencial del administrador inicial."))
    }
}

suspend fun registerPublicUserAuth(
    rawUsername: String,
    password: String,
    auth: FirebaseAuth = Firebase.auth,
): Result<String> {
    val cleanUser = normalizeUsername(rawUsername)
    if (!isValidUsernameFormat(cleanUser)) {
        return Result.failure(
            IllegalArgumentException("El usuario debe tener entre 3 y 32 caracteres (minúsculas, números, ., _, -)."),
        )
    }
    if (!isStrongEnoughPassword(password)) {
        return Result.failure(
            IllegalArgumentException("La contraseña debe tener al menos 8 caracteres combinando letras y números."),
        )
    }
    return try {
        val internalId = usernameToInternalAuthEmail(cleanUser)
        val res = auth.createUserWithEmailAndPassword(internalId, password).await()
        val uid = res.user?.uid ?: throw IllegalStateException("No se pudo crear la cuenta solicitada.")
        Result.success(uid)
    } catch (e: CancellationException) {
        throw e
    } catch (_: FirebaseAuthUserCollisionException) {
        Result.failure(
            IllegalStateException("Ese nombre de usuario ya está registrado. Si ya enviaste solicitud, inicia sesión para verificar tu estado."),
        )
    } catch (_: FirebaseAuthWeakPasswordException) {
        Result.failure(IllegalArgumentException("La contraseña no cumple con la seguridad mínima requerida."))
    } catch (e: FirebaseTooManyRequestsException) {
        Result.failure(IllegalStateException("Demasiados intentos en el servidor. Espera unos minutos antes de reintentar."))
    } catch (e: FirebaseNetworkException) {
        Result.failure(IllegalStateException("Se requiere conexión a internet para crear tu cuenta."))
    } catch (e: FirebaseAuthException) {
        Log.e(TAG, "Public registration failed: code=${e.errorCode}", e)
        val message = if (e.errorCode == "ERROR_OPERATION_NOT_ALLOWED") {
            "El proveedor Correo electrónico/Contraseña no está habilitado en Firebase Authentication."
        } else {
            "No se pudo completar el registro de usuario (${e.errorCode})."
        }
        Result.failure(IllegalStateException(message))
    } catch (e: Exception) {
        Log.e(TAG, "Public registration failed", e)
        Result.failure(IllegalStateException("No se pudo completar el registro de usuario."))
    }
}

suspend fun rollbackUnclaimedAuthUser(auth: FirebaseAuth = Firebase.auth) {
    withContext(NonCancellable) {
        try {
            auth.currentUser?.delete()?.await()
        } catch (e: Exception) {
            Log.w(TAG, "Could not delete unclaimed auth user: ${e.message}")
        } finally {
            auth.signOut()
        }
    }
}

suspend fun changeOwnPassword(
    currentPassword: String,
    newPassword: String,
    auth: FirebaseAuth = Firebase.auth,
    context: Context? = null,
): Result<Unit> {
    if (SupabaseConfig.isConfigured && context != null) {
        if (!isStrongEnoughPassword(newPassword)) {
            return Result.failure(
                IllegalArgumentException("La nueva contraseña debe tener al menos 8 caracteres combinando letras y números."),
            )
        }
        val client = SupabaseHttpClient.getInstance(context)
        val email = client.session.value?.email
            ?: return Result.failure(IllegalStateException("No hay una sesión activa."))
        // Re-verifica contraseña actual en Supabase Auth antes de actualizar
        val reauth = client.signInWithPassword(email, currentPassword)
        if (reauth.isFailure) {
            return Result.failure(IllegalArgumentException("La contraseña actual es incorrecta."))
        }
        return client.updateOwnPassword(newPassword)
    }
    val user = auth.currentUser
        ?: return Result.failure(IllegalStateException("No hay una sesión activa."))
    val internalId = user.email
        ?: return Result.failure(IllegalStateException("No se pudo identificar la credencial actual."))
    if (!isStrongEnoughPassword(newPassword)) {
        return Result.failure(
            IllegalArgumentException("La nueva contraseña debe tener al menos 8 caracteres combinando letras y números."),
        )
    }

    return try {
        val credential = EmailAuthProvider.getCredential(internalId, currentPassword)
        user.reauthenticate(credential).await()
        user.updatePassword(newPassword).await()
        Result.success(Unit)
    } catch (e: CancellationException) {
        throw e
    } catch (_: FirebaseAuthInvalidCredentialsException) {
        Result.failure(IllegalArgumentException("La contraseña actual es incorrecta."))
    } catch (_: FirebaseAuthWeakPasswordException) {
        Result.failure(IllegalArgumentException("La nueva contraseña es demasiado débil."))
    } catch (e: FirebaseNetworkException) {
        Result.failure(IllegalStateException("Se requiere conexión con el servidor para cambiar la contraseña."))
    } catch (e: Exception) {
        Log.e(TAG, "Password update failed", e)
        Result.failure(IllegalStateException("No se pudo actualizar la contraseña."))
    }
}

/**
 * Cierre de sesión seguro con limpieza previa en NonCancellable antes de desautenticar FirebaseAuth.
 */
fun signOutUser(
    scope: CoroutineScope,
    context: Context? = null,
    onBeforeSignOut: suspend () -> Unit = {},
    onSignOutComplete: () -> Unit = {},
) {
    scope.launch {
        withContext(NonCancellable) {
            try {
                onBeforeSignOut()
            } catch (e: Exception) {
                Log.w(TAG, "Cleanup before sign out reported warning: ${e.message}")
            } finally {
                if (SupabaseConfig.isConfigured && context != null) {
                    SupabaseHttpClient.getInstance(context).signOut()
                } else {
                    Firebase.auth.signOut()
                }
                onSignOutComplete()
            }
        }
    }
}
