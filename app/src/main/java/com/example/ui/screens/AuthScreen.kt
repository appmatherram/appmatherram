package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.data.auth.UsernameSignInResult
import com.example.data.auth.signInWithUsernameAndPassword
import com.example.data.local.LocalPreferencesStore
import com.example.data.remote.SupabaseConfig
import com.example.data.repository.UserRepository
import com.example.domain.model.MATHERRAM_ORG_ID
import com.example.domain.model.UserRole
import com.example.domain.model.isStrongEnoughPassword
import com.example.domain.model.isValidUsernameFormat
import com.example.domain.model.normalizeUsername
import com.example.ui.components.MatherramEmblem
import com.example.ui.components.MatherramPrimaryButton
import com.example.ui.components.MatherramSecondaryButton
import com.example.ui.components.MatherramSegmentedControl
import com.example.ui.components.MatherramTextField
import com.example.ui.theme.MatherramSpacing
import com.example.ui.theme.MatherramTheme
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

/**
 * Pantalla de acceso MATHERRAM limpia, directa y actual.
 */
@Composable
fun AuthScreen(
    firestore: FirebaseFirestore,
    auth: FirebaseAuth,
    preferencesStore: LocalPreferencesStore,
    onAuthSuccess: () -> Unit,
    onBootstrappingChanged: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val ext = MatherramTheme.colors
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var username by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var isLoading by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var lockoutRemaining by remember { mutableLongStateOf(0L) }

    var authMode by rememberSaveable { mutableStateOf("LOGIN") } // LOGIN | REQUEST
    var requestDisplayName by rememberSaveable { mutableStateOf("") }
    var requestConfirmPassword by rememberSaveable { mutableStateOf("") }
    var requestSuccessBanner by remember { mutableStateOf<String?>(null) }

    var showRecoveryDialog by remember { mutableStateOf(false) }
    var showBootstrapDialog by remember { mutableStateOf(false) }
    var adminExists by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        val current = preferencesStore.getLoginThrottle().remainingLockoutSeconds()
        if (current > 0L) lockoutRemaining = current
        if (SupabaseConfig.isConfigured) {
            adminExists = true
        } else {
            try {
                val snap = firestore.collection("users")
                    .whereEqualTo("organizationId", MATHERRAM_ORG_ID)
                    .whereEqualTo("role", UserRole.ADMIN.name)
                    .limit(1)
                    .get()
                    .await()
                adminExists = !snap.isEmpty
            } catch (_: Exception) {
                adminExists = true
            }
        }
    }

    LaunchedEffect(lockoutRemaining) {
        if (lockoutRemaining > 0L) {
            delay(1000L)
            lockoutRemaining = (lockoutRemaining - 1L).coerceAtLeast(0L)
        }
    }

    fun submitLogin() {
        if (isLoading || lockoutRemaining > 0L) return
        errorMessage = null
        requestSuccessBanner = null
        isLoading = true
        scope.launch {
            when (
                val result = signInWithUsernameAndPassword(
                    rawUsername = username,
                    password = password,
                    preferencesStore = preferencesStore,
                    auth = auth,
                    context = context,
                )
            ) {
                UsernameSignInResult.Success -> {
                    isLoading = false
                    onAuthSuccess()
                }
                is UsernameSignInResult.InvalidCredentials -> {
                    isLoading = false
                    if (result.lockoutSeconds > 0L) {
                        lockoutRemaining = result.lockoutSeconds
                    }
                    errorMessage = "Usuario o contraseña incorrectos."
                }
                is UsernameSignInResult.RateLimited -> {
                    isLoading = false
                    lockoutRemaining = result.remainingSeconds
                    errorMessage = "Espera ${result.remainingSeconds} s antes de intentar de nuevo."
                }
                is UsernameSignInResult.Error -> {
                    isLoading = false
                    errorMessage = result.message
                }
            }
        }
    }

    fun submitAccessRequest() {
        if (isLoading) return
        errorMessage = null
        requestSuccessBanner = null
        val cleanName = requestDisplayName.trim()
        val cleanUser = normalizeUsername(username)
        when {
            cleanName.length < 2 -> {
                errorMessage = "Ingresa tu nombre completo (mínimo 2 caracteres)."
                return
            }
            !isValidUsernameFormat(cleanUser) -> {
                errorMessage = "El usuario debe tener entre 3 y 32 caracteres (minúsculas, números, ., _, -)."
                return
            }
            !isStrongEnoughPassword(password) -> {
                errorMessage = "La contraseña debe tener al menos 8 caracteres combinando letras y números."
                return
            }
            password != requestConfirmPassword -> {
                errorMessage = "Las contraseñas no coinciden."
                return
            }
        }
        isLoading = true
        onBootstrappingChanged(true)
        scope.launch {
            try {
                val repo = UserRepository(firestore, auth, context.applicationContext)
                repo.submitPublicAccessRequest(
                    displayName = cleanName,
                    rawUsername = cleanUser,
                    password = password,
                    confirmPassword = requestConfirmPassword,
                ).fold(
                    onSuccess = { created ->
                        isLoading = false
                        requestSuccessBanner = "Solicitud enviada para @${created.username}. Un administrador la aprobará pronto."
                        onAuthSuccess()
                    },
                    onFailure = { err ->
                        isLoading = false
                        errorMessage = err.message ?: "No se pudo enviar la solicitud."
                    },
                )
            } finally {
                onBootstrappingChanged(false)
            }
        }
    }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = MatherramSpacing.lg, vertical = MatherramSpacing.xl),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 440.dp),
                verticalArrangement = Arrangement.spacedBy(MatherramSpacing.lg),
            ) {
                // Encabezado limpio con emblema y tipografía actual
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                    ) {
                        MatherramEmblem(size = 44.dp)
                        Text(
                            text = "MATHERRAM",
                            style = MatherramTheme.opTypography.brandWordmark,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = if (authMode == "LOGIN") "Inicia sesión" else "Solicita acceso",
                            style = MaterialTheme.typography.displaySmall,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        Text(
                            text = if (authMode == "LOGIN") {
                                "Control de recepciones y conteo en bodega"
                            } else {
                                "Crea tu usuario para que un administrador lo autorice"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = ext.textSecondary,
                        )
                    }
                }

                // Tarjeta principal del formulario
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.large)
                        .background(MaterialTheme.colorScheme.surface)
                        .border(1.dp, ext.divider, MaterialTheme.shapes.large)
                        .padding(MatherramSpacing.lg),
                    verticalArrangement = Arrangement.spacedBy(MatherramSpacing.md),
                ) {
                    MatherramSegmentedControl(
                        options = listOf("LOGIN" to "Entrar", "REQUEST" to "Solicitar usuario"),
                        selectedKey = authMode,
                        onSelect = {
                            authMode = it
                            errorMessage = null
                            requestSuccessBanner = null
                        },
                    )

                    if (!requestSuccessBanner.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.small)
                                .background(ext.statusCorrectSurface)
                                .padding(MatherramSpacing.sm)
                                .testTag("auth_request_success_banner"),
                        ) {
                            Text(
                                text = requestSuccessBanner.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = ext.statusCorrect,
                            )
                        }
                    }

                    if (authMode == "LOGIN" && lockoutRemaining > 0L) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.small)
                                .background(ext.statusReviewSurface)
                                .padding(MatherramSpacing.sm)
                                .testTag("auth_lockout_banner"),
                        ) {
                            Text(
                                text = "Demasiados intentos. Podrás reintentar en ${lockoutRemaining} s.",
                                style = MaterialTheme.typography.bodySmall,
                                color = ext.statusReview,
                            )
                        }
                    } else if (!errorMessage.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.small)
                                .background(ext.statusIncidentSurface)
                                .padding(MatherramSpacing.sm)
                                .testTag("auth_error_banner"),
                        ) {
                            Text(
                                text = errorMessage.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = ext.statusIncident,
                            )
                        }
                    }

                    if (authMode == "REQUEST") {
                        MatherramTextField(
                            value = requestDisplayName,
                            onValueChange = { requestDisplayName = it },
                            label = "Nombre completo",
                            placeholder = "Ana López",
                            leadingIcon = Icons.Default.Person,
                            enabled = !isLoading,
                            testTag = "request_fullname_input",
                        )
                    }

                    MatherramTextField(
                        value = username,
                        onValueChange = { raw ->
                            username = raw.replace(" ", "").lowercase()
                        },
                        label = "Usuario",
                        placeholder = "j.perez",
                        prefixText = "@",
                        leadingIcon = Icons.Default.Person,
                        enabled = !isLoading,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Ascii,
                            imeAction = ImeAction.Next,
                        ),
                        testTag = "auth_username_input",
                    )

                    MatherramTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = if (authMode == "REQUEST") "Contraseña (mín. 8 caract., letras y números)" else "Contraseña",
                        placeholder = "••••••••",
                        leadingIcon = Icons.Default.Lock,
                        isPassword = true,
                        enabled = !isLoading,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Password,
                            imeAction = if (authMode == "REQUEST") ImeAction.Next else ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(
                            onDone = { if (authMode == "LOGIN") submitLogin() },
                        ),
                        testTag = "auth_password_input",
                    )

                    if (authMode == "REQUEST") {
                        val matches = password == requestConfirmPassword && requestConfirmPassword.isNotBlank()
                        MatherramTextField(
                            value = requestConfirmPassword,
                            onValueChange = { requestConfirmPassword = it },
                            label = "Confirmar contraseña",
                            placeholder = "Repite tu contraseña",
                            leadingIcon = Icons.Default.Lock,
                            isPassword = true,
                            isError = requestConfirmPassword.isNotEmpty() && !matches,
                            enabled = !isLoading,
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                                keyboardType = KeyboardType.Password,
                                imeAction = ImeAction.Done,
                            ),
                            keyboardActions = KeyboardActions(onDone = { submitAccessRequest() }),
                            testTag = "request_confirm_password_input",
                        )
                    }

                    if (authMode == "LOGIN") {
                        MatherramPrimaryButton(
                            text = if (isLoading) "Entrando…" else "Entrar",
                            onClick = { submitLogin() },
                            enabled = !isLoading && lockoutRemaining == 0L,
                            loading = isLoading,
                            accentStyle = true,
                            modifier = Modifier.fillMaxWidth(),
                            testTag = "login_submit_button",
                        )
                    } else {
                        MatherramPrimaryButton(
                            text = if (isLoading) "Enviando…" else "Enviar solicitud",
                            onClick = { submitAccessRequest() },
                            enabled = !isLoading,
                            loading = isLoading,
                            accentStyle = true,
                            modifier = Modifier.fillMaxWidth(),
                            testTag = "request_access_submit_button",
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(
                            onClick = { showRecoveryDialog = true },
                            modifier = Modifier.testTag("auth_recovery_help_button"),
                        ) {
                            Text(
                                text = "¿Olvidaste tu contraseña?",
                                style = MaterialTheme.typography.labelLarge,
                                color = ext.brandRed,
                            )
                        }
                        if (!adminExists) {
                            TextButton(
                                onClick = { showBootstrapDialog = true },
                                modifier = Modifier.testTag("auth_bootstrap_admin_button"),
                            ) {
                                Text(
                                    text = "Primer administrador",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = ext.brandRed,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showRecoveryDialog) {
        AlertDialog(
            onDismissRequest = { showRecoveryDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Recuperar acceso", style = MaterialTheme.typography.titleLarge) },
            text = {
                Text(
                    text = "Pide al administrador en turno que te asigne una contraseña temporal desde Cuenta y equipo.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = ext.textSecondary,
                )
            },
            confirmButton = {
                TextButton(onClick = { showRecoveryDialog = false }) {
                    Text("Entendido", color = ext.brandRed)
                }
            },
        )
    }

    if (showBootstrapDialog) {
        BootstrapAdminDialog(
            onDismiss = { showBootstrapDialog = false },
        )
    }
}

@Composable
private fun BootstrapAdminDialog(
    onDismiss: () -> Unit,
) {
    val ext = MatherramTheme.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        icon = {
            Icon(
                imageVector = Icons.Default.AdminPanelSettings,
                contentDescription = null,
                tint = ext.brandRed,
            )
        },
        title = { Text("Administrador inicial", style = MaterialTheme.typography.titleLarge) },
        text = {
            Text(
                text = "Registra tu cuenta desde \"Solicitar usuario\" y pide al propietario habilitar tu perfil como Administrador.",
                style = MaterialTheme.typography.bodySmall,
                color = ext.textSecondary,
            )
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("bootstrap_notice_ok_button"),
            ) {
                Text("Entendido", color = ext.brandRed)
            }
        },
    )
}

@Composable
fun AccessRestrictedScreen(
    title: String,
    body: String,
    username: String,
    accountUid: String,
    onRetryCheck: () -> Unit,
    onSignOut: () -> Unit,
    canClaimInitialBootstrap: Boolean = false,
    onClaimInitialBootstrap: ((displayName: String, onError: (String) -> Unit) -> Unit)? = null,
) {
    val ext = MatherramTheme.colors
    var showClaimDialog by remember { mutableStateOf(false) }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(MatherramSpacing.lg),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 440.dp)
                    .clip(MaterialTheme.shapes.large)
                    .background(MaterialTheme.colorScheme.surface)
                    .border(1.dp, ext.divider, MaterialTheme.shapes.large)
                    .padding(MatherramSpacing.lg),
                verticalArrangement = Arrangement.spacedBy(MatherramSpacing.md),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                ) {
                    MatherramEmblem(size = 36.dp)
                    Icon(
                        imageVector = Icons.Default.Shield,
                        contentDescription = null,
                        tint = ext.statusIncident,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }

                Text(
                    text = body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = ext.textSecondary,
                )

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(ext.surfaceSubtle)
                        .padding(MatherramSpacing.sm),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "Usuario",
                        style = MaterialTheme.typography.labelSmall,
                        color = ext.textSecondary,
                    )
                    Text(
                        text = if (username.isNotBlank()) "@$username" else "No asignado",
                        style = MatherramTheme.opTypography.productCode,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "ID de cuenta",
                        style = MaterialTheme.typography.labelSmall,
                        color = ext.textSecondary,
                    )
                    Text(
                        text = accountUid,
                        style = MatherramTheme.opTypography.productCode,
                        color = ext.textSecondary,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                ) {
                    MatherramSecondaryButton(
                        text = "Cambiar cuenta",
                        onClick = onSignOut,
                        modifier = Modifier.weight(1f),
                        testTag = "restricted_sign_out_button",
                    )
                    MatherramPrimaryButton(
                        text = "Reintentar",
                        onClick = onRetryCheck,
                        modifier = Modifier.weight(1f),
                        testTag = "restricted_retry_button",
                    )
                }
            }
        }
    }

    if (showClaimDialog && onClaimInitialBootstrap != null) {
        var displayName by remember { mutableStateOf("") }
        var submitting by remember { mutableStateOf(false) }
        var errorMsg by remember { mutableStateOf<String?>(null) }

        AlertDialog(
            onDismissRequest = { if (!submitting) showClaimDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            icon = {
                Icon(
                    imageVector = Icons.Default.AdminPanelSettings,
                    contentDescription = null,
                    tint = ext.brandRed,
                )
            },
            title = { Text("Completar primer administrador", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    Text(
                        text = "Asigna tu nombre para activar @${username.ifBlank { "admin" }}.",
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.textSecondary,
                    )
                    if (!errorMsg.isNullOrBlank()) {
                        Text(
                            text = errorMsg.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.statusIncident,
                        )
                    }
                    MatherramTextField(
                        value = displayName,
                        onValueChange = { displayName = it },
                        label = "Nombre completo",
                        enabled = !submitting,
                        testTag = "claim_bootstrap_name_input",
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = displayName.trim().length >= 2 && !submitting,
                    onClick = {
                        errorMsg = null
                        submitting = true
                        onClaimInitialBootstrap(displayName) { err ->
                            submitting = false
                            errorMsg = err
                        }
                    },
                    modifier = Modifier.testTag("claim_bootstrap_confirm_button"),
                ) {
                    Text(if (submitting) "Activando…" else "Activar", color = ext.brandRed)
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !submitting,
                    onClick = { showClaimDialog = false },
                ) { Text("Cancelar") }
            },
        )
    }
}
