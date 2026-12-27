package com.example.ui.screens

import com.example.ui.theme.MatherramIcons
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.local.ThemePreference
import com.example.data.remote.SupabaseConfig
import com.example.data.remote.formatFriendlyDriveFolderName
import com.example.data.sync.SUPABASE_FREE_DB_LIMIT_BYTES
import com.example.data.sync.StorageAlertThreshold
import com.example.domain.model.AccessRequest
import com.example.domain.model.CatalogSyncPhase
import com.example.domain.model.UserAccount
import com.example.domain.model.UserRole
import com.example.domain.model.UserStatus
import com.example.domain.model.isStrongEnoughPassword
import com.example.domain.model.isValidUsernameFormat
import com.example.domain.model.normalizeUsername
import com.example.security.FIRESTORE_SAFE_DAILY_READ_BUDGET
import com.example.security.FIRESTORE_SAFE_DAILY_WRITE_BUDGET
import com.example.security.sanitizeTechnicalErrorText
import com.example.ui.components.ConnectivityBanner
import com.example.ui.components.HairlineSection
import com.example.ui.components.MatherramConfirmDialog
import com.example.ui.components.MatherramDialogEntrance
import com.example.ui.components.MatherramIndeterminateProgressBar
import com.example.ui.components.MatherramPrimaryButton
import com.example.ui.components.MatherramSecondaryButton
import com.example.ui.components.MatherramSegmentedControl
import com.example.ui.components.MatherramTextField
import com.example.ui.components.MatherramTopBar
import com.example.ui.components.MatherramUnderlineTabs
import com.example.ui.components.SectionHeader
import com.example.ui.components.StatusTag
import com.example.ui.components.StatusTone
import com.example.ui.theme.LocalReducedMotion
import com.example.ui.theme.MatherramMotion
import com.example.ui.theme.MatherramSpacing
import com.example.ui.theme.MatherramTheme
import com.example.ui.viewmodel.CatalogAndSearchViewModel
import com.example.ui.viewmodel.MainViewModel

@Composable
fun AccountTeamScreen(
    account: UserAccount,
    viewModel: MainViewModel,
    onSignOutRequested: () -> Unit,
    modifier: Modifier = Modifier,
    catalogViewModel: CatalogAndSearchViewModel? = null,
) {
    val context = LocalContext.current
    val ext = MatherramTheme.colors
    val isAdmin = account.roleEnum.canManageEmployees()
    val isOnline by viewModel.isOnline.collectAsStateWithLifecycle()
    val prefs by viewModel.localPreferences.collectAsStateWithLifecycle()
    val settings by viewModel.operationalSettings.collectAsStateWithLifecycle()
    val allUsers by viewModel.allUsers.collectAsStateWithLifecycle()
    val accessRequests by viewModel.accessRequests.collectAsStateWithLifecycle()
    val firestoreUsage by viewModel.firestoreUsageSnapshot.collectAsStateWithLifecycle()
    val systemHealth by viewModel.systemHealthState.collectAsStateWithLifecycle()
    val isBackingUpToDrive by viewModel.isBackingUpToDrive.collectAsStateWithLifecycle()
    val lastBackupResult by viewModel.lastBackupResult.collectAsStateWithLifecycle()
    val isPruningStorage by viewModel.isPruningStorage.collectAsStateWithLifecycle()
    val pendingSyncOpsCount by viewModel.pendingSyncOpsCount.collectAsStateWithLifecycle()
    val pendingDrafts by viewModel.pendingDrafts.collectAsStateWithLifecycle()
    val conflictSyncOps by viewModel.conflictSyncOps.collectAsStateWithLifecycle()
    val legacyUnownedSyncOps by viewModel.legacyUnownedSyncOps.collectAsStateWithLifecycle()
    val backendCapabilities by viewModel.backendCapabilities.collectAsStateWithLifecycle()
    val pendingDeletionOps by viewModel.pendingDeletionOps.collectAsStateWithLifecycle()
    val serverPendingDriveDeletions by viewModel.serverPendingDriveDeletions.collectAsStateWithLifecycle()
    val isRetryingDeletions by viewModel.isRetryingDeletions.collectAsStateWithLifecycle()
    val lastDeletionError by viewModel.lastDeletionError.collectAsStateWithLifecycle()
    val isRecoveringOrphans by viewModel.isRecoveringOrphans.collectAsStateWithLifecycle()
    val orphanScanPreview by viewModel.orphanScanPreview.collectAsStateWithLifecycle()
    val lastOrphanRecoveryResult by viewModel.lastOrphanRecoveryResult.collectAsStateWithLifecycle()
    val isCleaningEmptyFolders by viewModel.isCleaningEmptyFolders.collectAsStateWithLifecycle()
    val emptyFolderScanPreview by viewModel.emptyFolderScanPreview.collectAsStateWithLifecycle()
    val lastEmptyFolderCleanupResult by viewModel.lastEmptyFolderCleanupResult.collectAsStateWithLifecycle()
    val syncStatus by catalogViewModel?.catalogSyncStatus?.collectAsStateWithLifecycle()
        ?: remember { mutableStateOf(com.example.domain.model.CatalogSyncStatus()) }
    val migrationInspection by catalogViewModel?.migrationInspection?.collectAsStateWithLifecycle()
        ?: remember { mutableStateOf(null) }
    val migrationProgress by catalogViewModel?.migrationProgress?.collectAsStateWithLifecycle()
        ?: remember { mutableStateOf(null) }
    val isMigratingCatalog by catalogViewModel?.isMigratingCatalog?.collectAsStateWithLifecycle()
        ?: remember { mutableStateOf(false) }

    LaunchedEffect(isAdmin, isOnline) {
        if (isAdmin) {
            viewModel.loadTeamManagementData()
            viewModel.loadSystemHealthMetrics()
            if (isOnline && !SupabaseConfig.isConfigured) {
                catalogViewModel?.inspectCatalogMigration()
            }
        }
    }

    var showEditOwnName by remember { mutableStateOf(false) }
    var showChangePassword by remember { mutableStateOf(false) }
    var showCreateEmployeeDialog by remember { mutableStateOf(false) }
    var editingEmployee by remember { mutableStateOf<UserAccount?>(null) }
    var deletingEmployee by remember { mutableStateOf<UserAccount?>(null) }
    var resetPasswordEmployee by remember { mutableStateOf<UserAccount?>(null) }
    var approvingRequest by remember { mutableStateOf<AccessRequest?>(null) }
    var rejectingRequest by remember { mutableStateOf<AccessRequest?>(null) }
    var adminSectionTab by remember { mutableStateOf("ACCOUNT") }
    var teamTab by remember { mutableStateOf("SOLICITUDES") }
    var showSignOutConfirm by remember { mutableStateOf(false) }
    var backupScope by remember { mutableStateOf("OPERATIONAL") }

    val pendingRequests = remember(accessRequests) {
        accessRequests.filter { it.statusEnum == UserStatus.PENDING_AUTHORIZATION }
    }
    val activeUsers = remember(allUsers) {
        allUsers.filter { it.statusEnum == UserStatus.ACTIVE && it.active }
    }
    val inactiveUsers = remember(allUsers) {
        allUsers.filter { !(it.statusEnum == UserStatus.ACTIVE && it.active) }
    }

    var lockSecondsText by remember(settings.lockDurationSeconds) {
        mutableStateOf(settings.lockDurationSeconds.toString())
    }
    var requirePhoto by remember(settings.requirePhotoOnIncident) {
        mutableStateOf(settings.requirePhotoOnIncident)
    }
    var allowDupOverride by remember(settings.allowAdminDuplicateOverride) {
        mutableStateOf(settings.allowAdminDuplicateOverride)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        MatherramTopBar(
            title = if (isAdmin) "Cuenta y equipo" else "Mi cuenta",
            subtitle = "@${account.username} · ${account.roleEnum.labelEs}",
        )
        ConnectivityBanner(isOnline = isOnline)
        val reducedMotion = LocalReducedMotion.current
        val hasActiveSystemJob = isBackingUpToDrive || isPruningStorage || isRetryingDeletions ||
            isRecoveringOrphans || isCleaningEmptyFolders || isMigratingCatalog ||
            syncStatus.phase == CatalogSyncPhase.UPDATING
        AnimatedVisibility(
            visible = hasActiveSystemJob,
            enter = expandVertically(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)) +
                fadeIn(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
            exit = shrinkVertically(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)) +
                fadeOut(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
        ) {
            MatherramIndeterminateProgressBar()
        }

        if (isAdmin) {
            MatherramUnderlineTabs(
                options = listOf(
                    "ACCOUNT" to "Mi cuenta",
                    "TEAM" to if (pendingRequests.isNotEmpty()) "Equipo (${pendingRequests.size})" else "Equipo",
                    "SYSTEM" to "Sistema",
                ),
                selectedKey = adminSectionTab,
                onSelect = { adminSectionTab = it },
            )
        }

        val activeSection = if (isAdmin) adminSectionTab else "ACCOUNT"

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = MatherramSpacing.sm, bottom = MatherramSpacing.xl),
            verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
        ) {
            if (account.mustChangePassword) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = MatherramSpacing.md)
                            .clip(MaterialTheme.shapes.medium)
                            .background(ext.statusReviewSurface)
                            .padding(MatherramSpacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                    ) {
                        Icon(
                            imageVector = MatherramIcons.WarningAmber,
                            contentDescription = null,
                            tint = ext.statusReview,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Contraseña temporal",
                                style = MaterialTheme.typography.titleSmall,
                                color = ext.statusReview,
                            )
                            Text(
                                text = "Cambia tu contraseña para proteger tu cuenta.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        TextButton(onClick = { showChangePassword = true }) {
                            Text("Cambiar", color = ext.brandRed)
                        }
                    }
                }
            }

            if (activeSection == "ACCOUNT") {
                item {
                    HairlineSection {
                        Column(
                            modifier = Modifier.padding(MatherramSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                            ) {
                                val initials = account.displayName
                                    .split(" ")
                                    .filter { it.isNotBlank() }
                                    .take(2)
                                    .joinToString("") { it.first().uppercase() }
                                    .ifBlank { account.username.take(2).uppercase() }

                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(ext.brandRedTint)
                                        .border(1.dp, ext.brandRed.copy(alpha = 0.25f), RoundedCornerShape(14.dp)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = initials,
                                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                        color = ext.brandRed,
                                    )
                                }

                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = account.displayName,
                                        style = MaterialTheme.typography.titleLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = "@${account.username}",
                                        style = MatherramTheme.opTypography.productCode,
                                        color = ext.textSecondary,
                                    )
                                }

                                IconButton(
                                    onClick = { showEditOwnName = true },
                                    modifier = Modifier.minimumInteractiveComponentSize(),
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Edit,
                                        contentDescription = "Editar nombre",
                                        tint = ext.textSecondary,
                                    )
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                            ) {
                                StatusTag(
                                    label = account.roleEnum.labelEs,
                                    tone = StatusTone.NEUTRAL,
                                    icon = if (isAdmin) MatherramIcons.AdminPanelSettings else MatherramIcons.VerifiedUser,
                                )
                                StatusTag(
                                    label = if (account.active) "Activa" else "Inactiva",
                                    tone = if (account.active) StatusTone.CORRECT else StatusTone.INCIDENT,
                                )
                            }

                            MatherramSecondaryButton(
                                text = "Cambiar contraseña",
                                icon = MatherramIcons.Key,
                                enabled = isOnline,
                                onClick = { showChangePassword = true },
                                modifier = Modifier.fillMaxWidth(),
                                testTag = "change_own_password_button",
                            )
                        }
                    }
                }

                item {
                    SectionHeader(title = "Apariencia y escáner")
                    HairlineSection {
                        Column(
                            modifier = Modifier.padding(MatherramSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                        ) {
                            MatherramSegmentedControl(
                                options = listOf(
                                    ThemePreference.SYSTEM.name to "Sistema",
                                    ThemePreference.LIGHT.name to "Claro",
                                    ThemePreference.DARK.name to "Oscuro",
                                ),
                                selectedKey = prefs.themePreference.name,
                                onSelect = { key -> viewModel.setThemePreference(ThemePreference.fromRaw(key)) },
                            )
                            HorizontalDivider(color = ext.divider)
                            PreferenceSwitchRow(
                                title = "Sonido al escanear",
                                subtitle = "Tono corto al leer un código.",
                                checked = prefs.scannerBeepEnabled,
                                onCheckedChange = { viewModel.setScannerBeep(it) },
                            )
                            HorizontalDivider(color = ext.divider)
                            PreferenceSwitchRow(
                                title = "Vibración",
                                subtitle = "Confirmación táctil al escanear.",
                                checked = prefs.scannerHapticsEnabled,
                                onCheckedChange = { viewModel.setScannerHaptics(it) },
                            )
                        }
                    }
                }

                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.xs),
                    ) {
                        MatherramSecondaryButton(
                            text = "Cerrar sesión",
                            icon = MatherramIcons.Logout,
                            destructive = true,
                            onClick = { showSignOutConfirm = true },
                            modifier = Modifier.fillMaxWidth(),
                            testTag = "sign_out_button",
                        )
                    }
                }
            }

            if (isAdmin && activeSection == "TEAM") {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = MatherramSpacing.md)
                            .clip(MaterialTheme.shapes.medium)
                            .background(ext.brandRedTint.copy(alpha = 0.65f))
                            .border(1.dp, ext.brandRed.copy(alpha = 0.25f), MaterialTheme.shapes.medium)
                            .padding(MatherramSpacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                    ) {
                        Icon(
                            imageVector = MatherramIcons.Group,
                            contentDescription = null,
                            tint = ext.brandRed,
                            modifier = Modifier.size(22.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Gestión de personal",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "Autoriza accesos, ajusta roles o suspende y elimina cuentas sin perder auditoría.",
                                style = MaterialTheme.typography.labelSmall,
                                color = ext.textSecondary,
                            )
                        }
                    }
                }
                item {
                    SectionHeader(title = "Equipo (${allUsers.size})")
                    HairlineSection {
                        Column {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.sm),
                            ) {
                                MatherramPrimaryButton(
                                    text = "Nuevo empleado",
                                    icon = MatherramIcons.PersonAdd,
                                    enabled = isOnline,
                                    accentStyle = true,
                                    onClick = { showCreateEmployeeDialog = true },
                                    modifier = Modifier.fillMaxWidth(),
                                    testTag = "admin_create_employee_button",
                                )
                            }

                            MatherramUnderlineTabs(
                                options = listOf(
                                    "SOLICITUDES" to "Solicitudes (${pendingRequests.size})",
                                    "ACTIVOS" to "Activos (${activeUsers.size})",
                                    "INACTIVOS" to "Inactivos (${inactiveUsers.size})",
                                ),
                                selectedKey = teamTab,
                                onSelect = { teamTab = it },
                            )

                            when (teamTab) {
                                "SOLICITUDES" -> {
                                    if (pendingRequests.isEmpty()) {
                                        Text(
                                            text = "No hay solicitudes pendientes.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = ext.textSecondary,
                                            modifier = Modifier.padding(MatherramSpacing.md),
                                        )
                                    } else {
                                        pendingRequests.forEachIndexed { idx, req ->
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.sm),
                                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    Column(modifier = Modifier.weight(1f)) {
                                                        Text(
                                                            text = req.displayName,
                                                            style = MaterialTheme.typography.titleSmall,
                                                            color = MaterialTheme.colorScheme.onSurface,
                                                        )
                                                        Text(
                                                            text = "@${req.username}",
                                                            style = MatherramTheme.opTypography.productCode,
                                                            color = ext.textSecondary,
                                                        )
                                                    }
                                                    StatusTag(label = "Pendiente", tone = StatusTone.REVIEW)
                                                }
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                                                ) {
                                                    MatherramPrimaryButton(
                                                        text = "Autorizar",
                                                        enabled = isOnline,
                                                        accentStyle = true,
                                                        onClick = { approvingRequest = req },
                                                        modifier = Modifier.weight(1f),
                                                        testTag = "approve_request_${req.username}",
                                                    )
                                                    MatherramSecondaryButton(
                                                        text = "Rechazar",
                                                        destructive = true,
                                                        enabled = isOnline,
                                                        onClick = { rejectingRequest = req },
                                                        modifier = Modifier.weight(1f),
                                                        testTag = "reject_request_${req.username}",
                                                    )
                                                }
                                            }
                                            if (idx < pendingRequests.lastIndex) {
                                                HorizontalDivider(color = ext.divider)
                                            }
                                        }
                                    }
                                }
                                else -> {
                                    val displayList = if (teamTab == "ACTIVOS") activeUsers else inactiveUsers
                                    if (displayList.isEmpty()) {
                                        Text(
                                            text = if (teamTab == "ACTIVOS") "Sin cuentas activas." else "Sin cuentas inactivas.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = ext.textSecondary,
                                            modifier = Modifier.padding(MatherramSpacing.md),
                                        )
                                    } else {
                                        displayList.forEachIndexed { idx, emp ->
                                            val isSelf = emp.userId == account.userId
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.sm),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                                            ) {
                                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                    Text(
                                                        text = emp.displayName + if (isSelf) " (Tú)" else "",
                                                        style = MaterialTheme.typography.titleSmall,
                                                        color = MaterialTheme.colorScheme.onSurface,
                                                    )
                                                    Text(
                                                        text = "@${emp.username}",
                                                        style = MatherramTheme.opTypography.productCode,
                                                        color = ext.textSecondary,
                                                    )
                                                    Row(horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                                                        StatusTag(label = emp.roleEnum.labelEs, tone = StatusTone.NEUTRAL)
                                                        val (stLabel, stTone) = when {
                                                            emp.statusEnum == UserStatus.REJECTED -> "Rechazado" to StatusTone.INCIDENT
                                                            emp.statusEnum == UserStatus.SUSPENDED -> "Suspendido" to StatusTone.INCIDENT
                                                            emp.statusEnum == UserStatus.PENDING_AUTHORIZATION -> "Pendiente" to StatusTone.REVIEW
                                                            emp.active -> "Activo" to StatusTone.CORRECT
                                                            else -> "Desactivado" to StatusTone.INCIDENT
                                                        }
                                                        StatusTag(label = stLabel, tone = stTone)
                                                        if (emp.mustChangePassword) {
                                                            StatusTag(label = "Clave temp.", tone = StatusTone.REVIEW)
                                                        }
                                                    }
                                                }
                                                if (!isSelf) {
                                                    IconButton(
                                                        onClick = { editingEmployee = emp },
                                                        modifier = Modifier
                                                            .minimumInteractiveComponentSize()
                                                            .testTag("edit_employee_${emp.username}"),
                                                    ) {
                                                        Icon(
                                                            imageVector = Icons.Default.Edit,
                                                            contentDescription = "Editar a ${emp.displayName}",
                                                            tint = ext.brandRed,
                                                        )
                                                    }
                                                }
                                            }
                                            if (idx < displayList.lastIndex) {
                                                HorizontalDivider(color = ext.divider)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (isAdmin && activeSection == "SYSTEM") {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = MatherramSpacing.md)
                            .clip(MaterialTheme.shapes.medium)
                            .background(ext.surfaceSubtle)
                            .border(1.dp, ext.borderStrong, MaterialTheme.shapes.medium)
                            .padding(MatherramSpacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                    ) {
                        Icon(
                            imageVector = MatherramIcons.AdminPanelSettings,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(22.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Control del sistema y respaldos",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "Reglas de almacén, salud del servidor, catálogo y limpieza segura de Drive.",
                                style = MaterialTheme.typography.labelSmall,
                                color = ext.textSecondary,
                            )
                        }
                    }
                }
                item {
                    SectionHeader(title = "Reglas de almacén")
                    HairlineSection {
                        Column(
                            modifier = Modifier.padding(MatherramSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                        ) {
                            MatherramTextField(
                                value = lockSecondsText,
                                onValueChange = { s -> lockSecondsText = s.filter(Char::isDigit) },
                                label = "Tiempo de reserva (seg., 60–1800)",
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            )
                            PreferenceSwitchRow(
                                title = "Pedir foto en diferencias",
                                subtitle = "Solicita evidencia cuando falten o sobren piezas.",
                                checked = requirePhoto,
                                onCheckedChange = { requirePhoto = it },
                            )
                            HorizontalDivider(color = ext.divider)
                            PreferenceSwitchRow(
                                title = "Permitir facturas repetidas",
                                subtitle = "Deja registrar una factura duplicada anotando motivo.",
                                checked = allowDupOverride,
                                onCheckedChange = { allowDupOverride = it },
                            )
                            MatherramPrimaryButton(
                                text = "Guardar reglas",
                                icon = MatherramIcons.Save,
                                accentStyle = false,
                                enabled = isOnline,
                                onClick = {
                                    val secs = (lockSecondsText.toLongOrNull() ?: 300L).coerceIn(60L, 1800L)
                                    viewModel.updateWarehouseSettings(secs, requirePhoto, allowDupOverride)
                                },
                                modifier = Modifier.fillMaxWidth(),
                                testTag = "save_warehouse_settings_button",
                            )
                        }
                    }
                }

                item {
                    SectionHeader(
                        title = "Almacenamiento y respaldos",
                        actionLabel = if (!systemHealth.isLoading) "Refrescar" else null,
                        onActionClick = { viewModel.loadSystemHealthMetrics(force = true) },
                    )
                    HairlineSection {
                        Column(
                            modifier = Modifier
                                .padding(MatherramSpacing.md)
                                .animateContentSize(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion)),
                            verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "Estado del servidor",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                                StatusTag(
                                    label = when {
                                        systemHealth.isServerPaused -> "Pausado"
                                        systemHealth.isSupabaseConfigured -> "Activo"
                                        else -> "Local"
                                    },
                                    tone = when {
                                        systemHealth.isServerPaused -> StatusTone.REVIEW
                                        systemHealth.isSupabaseConfigured -> StatusTone.CORRECT
                                        else -> StatusTone.NEUTRAL
                                    },
                                    icon = MatherramIcons.CloudDone,
                                )
                            }

                            if (systemHealth.isServerPaused) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(MaterialTheme.shapes.small)
                                        .background(ext.statusReviewSurface)
                                        .padding(MatherramSpacing.sm),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                                ) {
                                    Icon(
                                        imageVector = MatherramIcons.WarningAmber,
                                        contentDescription = null,
                                        tint = ext.statusReview,
                                    )
                                    Text(
                                        text = "El servicio estuvo en reposo temporal. Intenta actualizar en unos momentos.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }

                            HorizontalDivider(color = ext.divider)

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "Base de datos (${formatBytesAdmin(SUPABASE_FREE_DB_LIMIT_BYTES)})",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                val thresholdTone = when (systemHealth.dbThreshold) {
                                    StorageAlertThreshold.CRITICAL_95 -> StatusTone.INCIDENT
                                    StorageAlertThreshold.HIGH_85,
                                    StorageAlertThreshold.WARNING_70,
                                    -> StatusTone.REVIEW
                                    StorageAlertThreshold.NORMAL -> StatusTone.CORRECT
                                }
                                StatusTag(
                                    label = systemHealth.dbThreshold.labelEs,
                                    tone = thresholdTone,
                                )
                            }
                            if (systemHealth.dbUsedBytes != null) {
                                val pctInt = (systemHealth.dbUsagePercent * 100f).toInt()
                                LinearProgressIndicator(
                                    progress = { systemHealth.dbUsagePercent },
                                    modifier = Modifier.fillMaxWidth(),
                                    color = when (systemHealth.dbThreshold) {
                                        StorageAlertThreshold.CRITICAL_95 -> ext.statusIncident
                                        StorageAlertThreshold.HIGH_85,
                                        StorageAlertThreshold.WARNING_70,
                                        -> ext.statusReview
                                        StorageAlertThreshold.NORMAL -> ext.brandRed
                                    },
                                )
                                Text(
                                    text = "${formatBytesAdmin(systemHealth.dbUsedBytes!!)} de ${formatBytesAdmin(systemHealth.dbLimitBytes)} usados ($pctInt%)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = ext.textSecondary,
                                )
                            } else {
                                Text(
                                    text = systemHealth.errorMessage ?: "Sin datos de uso por ahora.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = ext.textSecondary,
                                )
                            }

                            HorizontalDivider(color = ext.divider)

                            Text(
                                text = "Google Drive",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            if (systemHealth.isDriveConfigured && systemHealth.driveUsedBytes != null && systemHealth.driveLimitBytes != null) {
                                LinearProgressIndicator(
                                    progress = { systemHealth.driveUsagePercent },
                                    modifier = Modifier.fillMaxWidth(),
                                    color = ext.brandRed,
                                )
                                Text(
                                    text = "Usado: ${formatBytesAdmin(systemHealth.driveUsedBytes!!)} de ${formatBytesAdmin(systemHealth.driveLimitBytes!!)} · Libre: ${formatBytesAdmin(systemHealth.driveAvailableBytes ?: 0L)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = ext.textSecondary,
                                )
                            } else {
                                Text(
                                    text = "Conecta Google Drive para ver el espacio disponible.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = ext.textSecondary,
                                )
                            }

                            HorizontalDivider(color = ext.divider)

                            Text(
                                text = "En este teléfono: ${formatBytesAdmin(systemHealth.sqliteDbBytes)} de catálogo · ${formatBytesAdmin(systemHealth.driveLocalCacheBytes)} en caché",
                                style = MaterialTheme.typography.bodySmall,
                                color = ext.textSecondary,
                            )
                            Text(
                                text = "Pendientes por subir: $pendingSyncOpsCount",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (pendingSyncOpsCount > 0) ext.statusReview else ext.textSecondary,
                            )
                            if (backendCapabilities != null && backendCapabilities?.isAudit20261225Ready == false) {
                                Text(
                                    text = "Compatibilidad del servicio: el servidor requiere una actualización de mantenimiento.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = ext.statusIncident,
                                    modifier = Modifier.testTag("admin_backend_capability_warning"),
                                )
                            }
                            if (conflictSyncOps.isNotEmpty()) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(MaterialTheme.shapes.small)
                                        .background(ext.statusIncidentSurface)
                                        .border(1.dp, ext.statusIncident, MaterialTheme.shapes.small)
                                        .padding(MatherramSpacing.sm),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = "Operaciones offline en conflicto (${conflictSyncOps.size})",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = ext.statusIncident,
                                        modifier = Modifier.testTag("admin_conflict_ops_header"),
                                    )
                                    conflictSyncOps.forEach { op ->
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(MaterialTheme.shapes.extraSmall)
                                                .background(MaterialTheme.colorScheme.surface)
                                                .padding(8.dp),
                                            verticalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            Text(
                                                text = "${op.opType.name} · Folio/ID ${op.invoiceId.ifBlank { op.operationId }}",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurface,
                                            )
                                            if (!op.lastError.isNullOrBlank()) {
                                                Text(
                                                    text = sanitizeTechnicalErrorText(op.lastError, "Conflicto detectado en el servidor."),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = ext.textSecondary,
                                                )
                                            }
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                TextButton(
                                                    onClick = { viewModel.requeueConflictOp(op.operationId) },
                                                    modifier = Modifier
                                                        .heightIn(min = 48.dp)
                                                        .testTag("requeue_conflict_${op.operationId}"),
                                                ) {
                                                    Text("Reencolar", color = ext.brandRedText)
                                                }
                                                TextButton(
                                                    onClick = { viewModel.discardConflictOp(op.operationId) },
                                                    modifier = Modifier
                                                        .heightIn(min = 48.dp)
                                                        .testTag("discard_conflict_${op.operationId}"),
                                                ) {
                                                    Text("Descartar", color = ext.statusIncident)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            if (legacyUnownedSyncOps.isNotEmpty()) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(MaterialTheme.shapes.small)
                                        .background(ext.statusReviewSurface)
                                        .border(1.dp, ext.statusReview, MaterialTheme.shapes.small)
                                        .padding(MatherramSpacing.sm),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = "Registros locales sin usuario asignado (${legacyUnownedSyncOps.size})",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = ext.statusReview,
                                        modifier = Modifier.testTag("admin_legacy_unowned_ops_header"),
                                    )
                                    Text(
                                        text = "Estos registros quedaron sin cuenta propietaria tras una versión anterior. Revísalos antes de asignarlos o descartarlos.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = ext.textSecondary,
                                    )
                                    legacyUnownedSyncOps.take(5).forEach { op ->
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(MaterialTheme.shapes.extraSmall)
                                                .background(MaterialTheme.colorScheme.surface)
                                                .padding(8.dp),
                                            verticalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            Text(
                                                text = "${op.opType.name} · Folio/ID ${op.invoiceId.ifBlank { op.operationId }}",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurface,
                                            )
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                TextButton(
                                                    onClick = { viewModel.claimLegacySyncOpToSelf(op.operationId) },
                                                    modifier = Modifier
                                                        .heightIn(min = 48.dp)
                                                        .testTag("claim_legacy_op_${op.operationId}"),
                                                ) {
                                                    Text("Asignar a mi cuenta", color = ext.brandRedText)
                                                }
                                                TextButton(
                                                    onClick = { viewModel.discardLegacySyncOp(op.operationId) },
                                                    modifier = Modifier
                                                        .heightIn(min = 48.dp)
                                                        .testTag("discard_legacy_op_${op.operationId}"),
                                                ) {
                                                    Text("Descartar", color = ext.statusIncident)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            val totalPendingDeletions = pendingDeletionOps.size + serverPendingDriveDeletions.size
                            if (totalPendingDeletions > 0 || !lastDeletionError.isNullOrBlank()) {
                                Text(
                                    text = "Eliminaciones pendientes: ${pendingDeletionOps.size} en teléfono · ${serverPendingDriveDeletions.size} en Drive",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = ext.statusIncident,
                                )
                                val errDetail = pendingDeletionOps.firstNotNullOfOrNull { it.lastError?.takeIf { e -> e.isNotBlank() } }
                                    ?: serverPendingDriveDeletions.firstNotNullOfOrNull { it.lastError?.takeIf { e -> e.isNotBlank() } }
                                    ?: lastDeletionError
                                if (!errDetail.isNullOrBlank()) {
                                    Text(
                                        text = "Último aviso de eliminación: ${sanitizeTechnicalErrorText(errDetail, "Pendiente por completar en la nube.")}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = ext.textSecondary,
                                    )
                                }
                            }
                            val backupSummary = if (!systemHealth.lastBackupFileName.isNullOrBlank()) {
                                "Último respaldo: ${systemHealth.lastBackupFileName} (${systemHealth.lastBackupCreatedAt.orEmpty().take(16).replace('T', ' ')})"
                            } else {
                                "Aún no hay respaldos en Drive."
                            }
                            Text(
                                text = backupSummary,
                                style = MaterialTheme.typography.labelSmall,
                                color = ext.textSecondary,
                            )
                            lastBackupResult?.let { bkp ->
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(MaterialTheme.shapes.small)
                                        .background(if (bkp.verifiedRestoreReady) ext.statusCorrectSurface else ext.statusReviewSurface)
                                        .padding(MatherramSpacing.xs),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = if (bkp.verifiedRestoreReady) {
                                            "Respaldo ${if (bkp.backupScope == "FULL") "completo" else "operativo"} verificado"
                                        } else {
                                            "Respaldo guardado (verifica integridad antes de restaurar)"
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (bkp.verifiedRestoreReady) ext.statusCorrect else ext.statusReview,
                                    )
                                    Text(
                                        text = buildString {
                                            if (bkp.byteSize > 0L) append("${formatBytesAdmin(bkp.byteSize)} · ")
                                            if (bkp.sha256.isNotBlank()) append("SHA-256 ${bkp.sha256.take(12)}…")
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = ext.textSecondary,
                                    )
                                    if (bkp.warnings.isNotEmpty()) {
                                        Text(
                                            text = bkp.warnings.joinToString(" · "),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = ext.statusReview,
                                        )
                                    }
                                }
                            }

                            MatherramSegmentedControl(
                                options = listOf(
                                    "OPERATIONAL" to "Operativo",
                                    "FULL" to "Completo",
                                ),
                                selectedKey = backupScope,
                                onSelect = { backupScope = it },
                            )
                            Text(
                                text = if (backupScope == "FULL") {
                                    "Incluye catálogo, recepciones, usuarios y manifiesto completo de archivos."
                                } else {
                                    "Incluye catálogo, recepciones, conteos, incidencias y tareas."
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = ext.textSecondary,
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                            ) {
                                MatherramPrimaryButton(
                                    text = if (isBackingUpToDrive) "Respaldando…" else "Respaldar",
                                    icon = MatherramIcons.CloudUpload,
                                    accentStyle = true,
                                    loading = isBackingUpToDrive,
                                    enabled = isOnline && !isBackingUpToDrive && SupabaseConfig.isConfigured,
                                    onClick = { viewModel.createBackupInDrive(backupScope) },
                                    modifier = Modifier.weight(1f),
                                    testTag = "admin_backup_drive_button",
                                )
                                MatherramSecondaryButton(
                                    text = if (pendingSyncOpsCount > 0) "Enviar pendientes ($pendingSyncOpsCount)" else "Al día",
                                    icon = MatherramIcons.Sync,
                                    enabled = isOnline,
                                    onClick = { viewModel.triggerManualSyncNow() },
                                    modifier = Modifier.weight(1f),
                                    testTag = "admin_sync_queue_button",
                                )
                            }
                            if (totalPendingDeletions > 0) {
                                MatherramSecondaryButton(
                                    text = if (isRetryingDeletions) "Reintentando…" else "Reintentar eliminaciones ($totalPendingDeletions)",
                                    icon = MatherramIcons.Sync,
                                    enabled = !isRetryingDeletions,
                                    onClick = { viewModel.retryPendingDeletionsNow(context) },
                                    modifier = Modifier.fillMaxWidth(),
                                    testTag = "admin_retry_deletions_button",
                                )
                            }
                            if (SupabaseConfig.isConfigured) {
                                MatherramSecondaryButton(
                                    text = if (isPruningStorage) "Limpiando…" else "Limpiar temporales",
                                    icon = MatherramIcons.DeleteSweep,
                                    enabled = isOnline && !isPruningStorage,
                                    onClick = { viewModel.pruneDatabaseStorage() },
                                    modifier = Modifier.fillMaxWidth(),
                                    testTag = "admin_prune_storage_button",
                                )
                                MatherramSecondaryButton(
                                    text = if (isRecoveringOrphans) "Revisando archivos…" else "Revisar archivos sin factura",
                                    icon = MatherramIcons.DeleteSweep,
                                    enabled = isOnline && !isRecoveringOrphans,
                                    onClick = { viewModel.scanDriveOrphans() },
                                    modifier = Modifier.fillMaxWidth(),
                                    testTag = "admin_recover_orphans_button",
                                )
                                val orphanRes = lastOrphanRecoveryResult
                                if (orphanRes != null) {
                                    val statusParts = buildList {
                                        if (orphanRes.dryRun) {
                                            if (orphanRes.orphansFound > 0) {
                                                add("${orphanRes.orphansFound} archivo(s) sin factura encontrado(s)")
                                            } else {
                                                add("Sin archivos sin factura")
                                            }
                                        } else {
                                            add("${orphanRes.driveFilesDeleted} archivo(s) eliminado(s)")
                                            if (orphanRes.pendingQueueCount > 0) {
                                                add("${orphanRes.pendingQueueCount} pendiente(s)")
                                            }
                                        }
                                        if (orphanRes.manualReviewCount > 0) {
                                            add("${orphanRes.manualReviewCount} en revisión")
                                        }
                                    }
                                    Text(
                                        text = "Revisión de archivos · ${statusParts.joinToString(" · ")}.",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (orphanRes.pendingQueueCount > 0 || orphanRes.manualReviewCount > 0 || orphanRes.driveErrors.isNotEmpty()) ext.statusReview else ext.statusCorrect,
                                        modifier = Modifier.testTag("admin_orphan_recovery_status"),
                                    )
                                }
                                MatherramSecondaryButton(
                                    text = if (isCleaningEmptyFolders) "Analizando carpetas…" else "Revisar carpetas vacías",
                                    icon = MatherramIcons.DeleteSweep,
                                    enabled = isOnline && !isCleaningEmptyFolders,
                                    onClick = { viewModel.scanEmptyDriveFolders() },
                                    modifier = Modifier.fillMaxWidth(),
                                    testTag = "admin_recover_empty_folders_button",
                                )
                                val folderRes = lastEmptyFolderCleanupResult
                                if (folderRes != null) {
                                    val folderParts = buildList {
                                        if (folderRes.dryRun) {
                                            if (folderRes.emptyFoldersFound > 0) {
                                                add("${folderRes.emptyFoldersFound} vacía(s) para eliminar")
                                            } else {
                                                add("Sin carpetas vacías para eliminar")
                                            }
                                        } else {
                                            add("${folderRes.foldersDeleted} carpeta(s) eliminada(s)")
                                            if (folderRes.pendingFolderCount > 0) {
                                                add("${folderRes.pendingFolderCount} pendiente(s)")
                                            }
                                        }
                                        if (folderRes.manualReviewCount > 0) {
                                            add("${folderRes.manualReviewCount} en revisión")
                                        }
                                    }
                                    Text(
                                        text = "Limpieza de carpetas · ${folderParts.joinToString(" · ")}.",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (folderRes.pendingFolderCount > 0 || folderRes.manualReviewCount > 0 || folderRes.folderErrors.isNotEmpty()) ext.statusReview else ext.statusCorrect,
                                        modifier = Modifier.testTag("admin_empty_folder_cleanup_status"),
                                    )
                                }
                            }
                        }
                    }
                }

                item {
                    if (SupabaseConfig.isConfigured) {
                        SectionHeader(title = "Catálogo en este equipo")
                        HairlineSection {
                            Column(
                                modifier = Modifier
                                    .padding(MatherramSpacing.md)
                                    .animateContentSize(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion)),
                                verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                            ) {
                                val versionLabel = when {
                                    systemHealth.catalogVersion > 0L -> "v${systemHealth.catalogVersion}"
                                    syncStatus.manifestVersion > 0L -> "v${syncStatus.manifestVersion}"
                                    else -> "Inicial"
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "${syncStatus.localProductCount} productos ($versionLabel)",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    StatusTag(
                                        label = when (syncStatus.phase) {
                                            CatalogSyncPhase.UPDATING -> "Actualizando…"
                                            CatalogSyncPhase.ERROR -> "Con aviso"
                                            CatalogSyncPhase.UP_TO_DATE -> "Al día"
                                            CatalogSyncPhase.OFFLINE_LOCAL -> "Sin red"
                                            CatalogSyncPhase.IDLE -> if (syncStatus.localProductCount > 0) "Listo" else "Pendiente"
                                        },
                                        tone = when (syncStatus.phase) {
                                            CatalogSyncPhase.ERROR,
                                            CatalogSyncPhase.OFFLINE_LOCAL,
                                            -> StatusTone.REVIEW
                                            CatalogSyncPhase.UPDATING -> StatusTone.NEUTRAL
                                            CatalogSyncPhase.UP_TO_DATE -> StatusTone.CORRECT
                                            CatalogSyncPhase.IDLE -> if (syncStatus.localProductCount > 0) StatusTone.CORRECT else StatusTone.NEUTRAL
                                        },
                                        icon = MatherramIcons.CloudDone,
                                    )
                                }
                                Text(
                                    text = "Las búsquedas y el escáner funcionan rápido desde este equipo.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = ext.textSecondary,
                                )
                                if (catalogViewModel != null) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                                    ) {
                                        MatherramPrimaryButton(
                                            text = if (syncStatus.phase == CatalogSyncPhase.UPDATING) "Sincronizando…" else "Sincronizar cambios",
                                            icon = MatherramIcons.Sync,
                                            accentStyle = false,
                                            enabled = isOnline && syncStatus.phase != CatalogSyncPhase.UPDATING,
                                            onClick = { catalogViewModel.syncCatalogIncrementalNow(forceFull = false) },
                                            modifier = Modifier.weight(1f),
                                            testTag = "admin_sync_chunks_now_button",
                                        )
                                        MatherramSecondaryButton(
                                            text = "Recarga total",
                                            icon = Icons.Default.Refresh,
                                            enabled = isOnline && syncStatus.phase != CatalogSyncPhase.UPDATING,
                                            onClick = { catalogViewModel.syncCatalogIncrementalNow(forceFull = true) },
                                            modifier = Modifier.weight(1f),
                                            testTag = "admin_resync_full_catalog_button",
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        SectionHeader(
                            title = "Espacio y catálogo en la nube",
                            actionLabel = if (isOnline) "Refrescar" else null,
                            onActionClick = { catalogViewModel?.inspectCatalogMigration() },
                        )
                        HairlineSection {
                            Column(
                                modifier = Modifier.padding(MatherramSpacing.md),
                                verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                            ) {
                                val inspection = migrationInspection
                                val versionLabel = when {
                                    inspection != null && inspection.manifestExists -> "v${inspection.publishedVersion}"
                                    syncStatus.manifestVersion > 0L -> "v${syncStatus.manifestVersion}"
                                    else -> "Pendiente"
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "Catálogo: $versionLabel",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    StatusTag(
                                        label = when {
                                            isMigratingCatalog -> "Actualizando…"
                                            inspection?.migrationStatus == "PAUSED_QUOTA" -> "Pausado"
                                            inspection?.manifestExists == true -> "Activo (${inspection.remoteManifestChunks})"
                                            syncStatus.manifestVersion > 0L -> "Activo (${syncStatus.totalChunksCount})"
                                            else -> "Sin descargar"
                                        },
                                        tone = when {
                                            inspection?.migrationStatus == "PAUSED_QUOTA" -> StatusTone.REVIEW
                                            inspection?.manifestExists == true || syncStatus.manifestVersion > 0L -> StatusTone.CORRECT
                                            else -> StatusTone.NEUTRAL
                                        },
                                        icon = MatherramIcons.CloudDone,
                                    )
                                }

                                Text(
                                    text = "En este equipo: ${syncStatus.localProductCount} · En la nube: ${inspection?.remoteManifestProducts ?: syncStatus.localProductCount}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = ext.textSecondary,
                                )

                                val progressState = migrationProgress
                                if (isMigratingCatalog || progressState != null) {
                                    val pct = if (progressState != null && progressState.estimatedTotalProducts > 0) {
                                        (progressState.processedProducts.toFloat() / progressState.estimatedTotalProducts.toFloat()).coerceIn(0f, 1f)
                                    } else 0f
                                    LinearProgressIndicator(
                                        progress = { pct },
                                        modifier = Modifier.fillMaxWidth(),
                                        color = ext.brandRed,
                                    )
                                    if (progressState != null) {
                                        Text(
                                            text = progressState.phaseLabel,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = ext.textSecondary,
                                        )
                                    }
                                }

                                if (catalogViewModel != null) {
                                    val needsResume = inspection?.migrationStatus in listOf("IN_PROGRESS", "PAUSED_QUOTA")
                                    val needsInitial = inspection == null || !inspection.manifestExists || needsResume
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                                    ) {
                                        if (needsInitial) {
                                            MatherramPrimaryButton(
                                                text = if (needsResume) "Reanudar" else "Preparar catálogo",
                                                icon = MatherramIcons.Sync,
                                                accentStyle = true,
                                                enabled = isOnline && !isMigratingCatalog,
                                                onClick = { catalogViewModel.startOrResumeCatalogMigration() },
                                                modifier = Modifier.weight(1f),
                                                testTag = "admin_migrate_catalog_chunks_button",
                                            )
                                        } else {
                                            MatherramPrimaryButton(
                                                text = if (syncStatus.phase == CatalogSyncPhase.UPDATING) "Sincronizando…" else "Descargar catálogo",
                                                icon = Icons.Default.Refresh,
                                                accentStyle = false,
                                                enabled = isOnline && !isMigratingCatalog,
                                                onClick = { catalogViewModel.syncCatalogIncrementalNow(forceFull = true) },
                                                modifier = Modifier.weight(1f),
                                                testTag = "admin_sync_chunks_now_button",
                                            )
                                        }
                                    }
                                }

                                HorizontalDivider(color = ext.divider)

                                Text(
                                    text = "Sincronización de respaldo disponible desde este panel.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = ext.textSecondary,
                                )

                                MatherramSecondaryButton(
                                    text = "Reiniciar estado",
                                    icon = MatherramIcons.RestartAlt,
                                    onClick = { viewModel.resetFirestoreSessionDiagnostics() },
                                    modifier = Modifier.fillMaxWidth(),
                                    testTag = "reset_firestore_diagnostics_button",
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showEditOwnName) {
        var name by remember { mutableStateOf(account.displayName) }
        AlertDialog(
            onDismissRequest = { showEditOwnName = false },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Editar nombre", style = MaterialTheme.typography.titleLarge) },
            text = {
                MatherramTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = "Nombre completo",
                )
            },
            confirmButton = {
                TextButton(
                    enabled = name.trim().length >= 2,
                    onClick = {
                        viewModel.updateOwnName(name.trim())
                        showEditOwnName = false
                    },
                ) { Text("Guardar", color = ext.brandRed) }
            },
            dismissButton = {
                TextButton(onClick = { showEditOwnName = false }) { Text("Cancelar") }
            },
        )
    }

    if (showChangePassword) {
        var currentPwd by remember { mutableStateOf("") }
        var newPwd by remember { mutableStateOf("") }
        var confirmNewPwd by remember { mutableStateOf("") }
        val matches = newPwd == confirmNewPwd && confirmNewPwd.isNotBlank()
        val canSubmit = currentPwd.isNotBlank() && isStrongEnoughPassword(newPwd) && matches

        AlertDialog(
            onDismissRequest = { showChangePassword = false },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Cambiar contraseña", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    Text(
                        text = "Usa mínimo 8 caracteres con letras y números.",
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.textSecondary,
                    )
                    MatherramTextField(
                        value = currentPwd,
                        onValueChange = { currentPwd = it },
                        label = "Contraseña actual",
                        isPassword = true,
                        testTag = "own_current_password_input",
                    )
                    MatherramTextField(
                        value = newPwd,
                        onValueChange = { newPwd = it },
                        label = "Nueva contraseña",
                        isPassword = true,
                        testTag = "own_new_password_input",
                    )
                    MatherramTextField(
                        value = confirmNewPwd,
                        onValueChange = { confirmNewPwd = it },
                        label = "Repetir contraseña",
                        isPassword = true,
                        isError = confirmNewPwd.isNotEmpty() && !matches,
                        testTag = "own_confirm_password_input",
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = canSubmit && isOnline,
                    onClick = {
                        viewModel.changeOwnPassword(
                            currentPassword = currentPwd,
                            newPassword = newPwd,
                            onSuccess = { showChangePassword = false },
                        )
                    },
                    modifier = Modifier.testTag("own_password_save_button"),
                ) { Text("Actualizar", color = ext.brandRed) }
            },
            dismissButton = {
                TextButton(onClick = { showChangePassword = false }) { Text("Cancelar") }
            },
        )
    }

    if (showCreateEmployeeDialog) {
        var displayName by remember { mutableStateOf("") }
        var username by remember { mutableStateOf("") }
        var tempPassword by remember { mutableStateOf("") }
        var selectedRole by remember { mutableStateOf(UserRole.EMPLOYEE) }
        var isCreating by remember { mutableStateOf(false) }
        var createError by remember { mutableStateOf<String?>(null) }

        val cleanUser = normalizeUsername(username)
        val validCreate = displayName.trim().length >= 2 &&
            isValidUsernameFormat(cleanUser) &&
            isStrongEnoughPassword(tempPassword)

        AlertDialog(
            onDismissRequest = { if (!isCreating) showCreateEmployeeDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Nuevo empleado", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    Text(
                        text = "Entrará con este usuario y contraseña temporal.",
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.textSecondary,
                    )
                    if (!createError.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.errorContainer)
                                .padding(horizontal = MatherramSpacing.sm, vertical = MatherramSpacing.xs),
                        ) {
                            Text(
                                text = createError.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                    MatherramTextField(
                        value = displayName,
                        onValueChange = { displayName = it; createError = null },
                        label = "Nombre completo *",
                        enabled = !isCreating,
                        testTag = "create_emp_name_input",
                    )
                    MatherramTextField(
                        value = username,
                        onValueChange = { username = it.replace(" ", "").lowercase(); createError = null },
                        label = "Usuario *",
                        prefixText = "@",
                        placeholder = "ej. m.garcia",
                        enabled = !isCreating,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Ascii,
                        ),
                        testTag = "create_emp_username_input",
                    )
                    MatherramTextField(
                        value = tempPassword,
                        onValueChange = { tempPassword = it; createError = null },
                        label = "Contraseña temporal (mín. 8) *",
                        isPassword = true,
                        enabled = !isCreating,
                        testTag = "create_emp_password_input",
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "Rol",
                        style = MaterialTheme.typography.labelMedium,
                        color = ext.textSecondary,
                    )
                    MatherramSegmentedControl(
                        options = UserRole.entries.map { it.name to it.labelEs },
                        selectedKey = selectedRole.name,
                        onSelect = { selectedRole = UserRole.fromRaw(it) },
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = validCreate && isOnline && !isCreating,
                    onClick = {
                        isCreating = true
                        createError = null
                        viewModel.createEmployee(
                            context = context,
                            username = cleanUser,
                            displayName = displayName.trim(),
                            role = selectedRole,
                            temporaryPassword = tempPassword,
                            onResult = { ok, errMsg ->
                                isCreating = false
                                if (ok) {
                                    showCreateEmployeeDialog = false
                                } else {
                                    createError = errMsg ?: "No se pudo crear la cuenta."
                                }
                            },
                        )
                    },
                    modifier = Modifier.testTag("create_emp_submit_button"),
                ) { Text(if (isCreating) "Creando…" else "Crear", color = ext.brandRed) }
            },
            dismissButton = {
                TextButton(
                    enabled = !isCreating,
                    onClick = { showCreateEmployeeDialog = false },
                ) { Text("Cancelar") }
            },
        )
    }

    val empToEdit = editingEmployee
    if (empToEdit != null) {
        var name by remember(empToEdit.userId) { mutableStateOf(empToEdit.displayName) }
        var role by remember(empToEdit.userId) { mutableStateOf(empToEdit.roleEnum) }
        var active by remember(empToEdit.userId) { mutableStateOf(empToEdit.active) }
        var isSaving by remember(empToEdit.userId) { mutableStateOf(false) }
        var editError by remember(empToEdit.userId) { mutableStateOf<String?>(null) }

        AlertDialog(
            onDismissRequest = { if (!isSaving) editingEmployee = null },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Editar empleado", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    Text(
                        text = "@${empToEdit.username}",
                        style = MatherramTheme.opTypography.productCode,
                        color = ext.textSecondary,
                    )
                    if (!editError.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.errorContainer)
                                .padding(horizontal = MatherramSpacing.sm, vertical = MatherramSpacing.xs),
                        ) {
                            Text(
                                text = editError.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                    MatherramTextField(
                        value = name,
                        onValueChange = { name = it; editError = null },
                        label = "Nombre completo",
                        enabled = !isSaving,
                    )
                    Text(
                        text = "Rol",
                        style = MaterialTheme.typography.labelMedium,
                        color = ext.textSecondary,
                    )
                    MatherramSegmentedControl(
                        options = UserRole.entries.map { it.name to it.labelEs },
                        selectedKey = role.name,
                        onSelect = { if (!isSaving) { role = UserRole.fromRaw(it); editError = null } },
                    )
                    PreferenceSwitchRow(
                        title = "Cuenta activa",
                        subtitle = "Desactívala para suspender su acceso.",
                        checked = active,
                        onCheckedChange = { if (!isSaving) { active = it; editError = null } },
                    )
                    HorizontalDivider(color = ext.divider)
                    MatherramSecondaryButton(
                        text = "Nueva contraseña temporal",
                        icon = MatherramIcons.LockReset,
                        enabled = isOnline && !isSaving,
                        onClick = {
                            editingEmployee = null
                            resetPasswordEmployee = empToEdit
                        },
                        modifier = Modifier.fillMaxWidth(),
                        testTag = "admin_open_reset_pwd_button",
                    )
                    if (empToEdit.userId != account.userId) {
                        MatherramSecondaryButton(
                            text = "Eliminar usuario",
                            icon = MatherramIcons.DeleteForever,
                            destructive = true,
                            enabled = isOnline && !isSaving,
                            onClick = {
                                editingEmployee = null
                                deletingEmployee = empToEdit
                            },
                            modifier = Modifier.fillMaxWidth(),
                            testTag = "admin_open_delete_user_button",
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = name.trim().length >= 2 && isOnline && !isSaving,
                    onClick = {
                        isSaving = true
                        editError = null
                        viewModel.updateEmployee(
                            targetUid = empToEdit.userId,
                            displayName = name.trim(),
                            role = role,
                            active = active,
                        ) { ok, errMsg ->
                            isSaving = false
                            if (ok) {
                                editingEmployee = null
                            } else {
                                editError = errMsg ?: "No se pudo actualizar."
                            }
                        }
                    },
                ) { Text(if (isSaving) "Guardando…" else "Guardar", color = ext.brandRed) }
            },
            dismissButton = {
                TextButton(
                    enabled = !isSaving,
                    onClick = { editingEmployee = null },
                ) { Text("Cancelar") }
            },
        )
    }

    val empToDelete = deletingEmployee
    if (empToDelete != null) {
        var deleteReason by remember(empToDelete.userId) { mutableStateOf("") }
        var isDeletingUser by remember(empToDelete.userId) { mutableStateOf(false) }
        var deleteError by remember(empToDelete.userId) { mutableStateOf<String?>(null) }

        AlertDialog(
            onDismissRequest = { if (!isDeletingUser) deletingEmployee = null },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Eliminar cuenta de usuario", style = MaterialTheme.typography.titleLarge) },
            text = {
                MatherramDialogEntrance {
                    Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                        Text(
                            text = "${empToDelete.displayName} (@${empToDelete.username})",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "Esta acción revoca inmediatamente el acceso y sesiones de esta cuenta en la app y autenticación. Las recepciones, tareas e historial ya registrados se conservarán intactos.",
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.textSecondary,
                        )
                        if (!deleteError.isNullOrBlank()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.errorContainer)
                                    .padding(horizontal = MatherramSpacing.sm, vertical = MatherramSpacing.xs),
                            ) {
                                Text(
                                    text = deleteError.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            }
                        }
                        MatherramTextField(
                            value = deleteReason,
                            onValueChange = { deleteReason = it; deleteError = null },
                            label = "Motivo (opcional)",
                            placeholder = "Ej. Baja de personal",
                            enabled = !isDeletingUser,
                            testTag = "admin_delete_user_reason_input",
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = isOnline && !isDeletingUser,
                    onClick = {
                        isDeletingUser = true
                        deleteError = null
                        viewModel.deleteEmployee(
                            targetUid = empToDelete.userId,
                            reason = deleteReason,
                        ) { ok, errMsg ->
                            isDeletingUser = false
                            if (ok) {
                                deletingEmployee = null
                            } else {
                                deleteError = errMsg ?: "No se pudo eliminar la cuenta."
                            }
                        }
                    },
                    modifier = Modifier.testTag("admin_delete_user_confirm_button"),
                ) {
                    Text(
                        text = if (isDeletingUser) "Eliminando…" else "Eliminar usuario",
                        color = if (isOnline && !isDeletingUser) ext.statusIncident else ext.textTertiary,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !isDeletingUser,
                    onClick = { deletingEmployee = null },
                ) { Text("Cancelar") }
            },
        )
    }

    val empToReset = resetPasswordEmployee
    if (empToReset != null) {
        var newTempPwd by remember(empToReset.userId) { mutableStateOf("") }
        var resetting by remember(empToReset.userId) { mutableStateOf(false) }
        var resetError by remember(empToReset.userId) { mutableStateOf<String?>(null) }

        AlertDialog(
            onDismissRequest = { if (!resetting) resetPasswordEmployee = null },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Restablecer clave", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    Text(
                        text = "Asigna una clave temporal para @${empToReset.username}.",
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.textSecondary,
                    )
                    if (!resetError.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.errorContainer)
                                .padding(horizontal = MatherramSpacing.sm, vertical = MatherramSpacing.xs),
                        ) {
                            Text(
                                text = resetError.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                    MatherramTextField(
                        value = newTempPwd,
                        onValueChange = { newTempPwd = it; resetError = null },
                        label = "Clave temporal (mín. 8 caract.)",
                        isPassword = true,
                        enabled = !resetting,
                        testTag = "admin_reset_pwd_input",
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = isStrongEnoughPassword(newTempPwd) && isOnline && !resetting,
                    onClick = {
                        resetting = true
                        resetError = null
                        viewModel.adminResetEmployeePassword(
                            targetUid = empToReset.userId,
                            newTemporaryPassword = newTempPwd,
                            onDone = { success, errMsg ->
                                resetting = false
                                if (success) {
                                    resetPasswordEmployee = null
                                } else {
                                    resetError = errMsg ?: "No se pudo restablecer."
                                }
                            },
                        )
                    },
                    modifier = Modifier.testTag("admin_reset_pwd_confirm"),
                ) { Text(if (resetting) "Aplicando…" else "Restablecer", color = ext.brandRed) }
            },
            dismissButton = {
                TextButton(
                    enabled = !resetting,
                    onClick = { resetPasswordEmployee = null },
                ) { Text("Cancelar") }
            },
        )
    }

    if (showSignOutConfirm) {
        val pendingCount = pendingSyncOpsCount + pendingDrafts.size
        val signOutBody = if (pendingCount > 0) {
            "Tienes $pendingCount registro(s) pendiente(s) por enviar en este teléfono. No se borrarán: quedarán resguardados en este dispositivo para subirse automáticamente cuando vuelvas a iniciar sesión con tu cuenta."
        } else {
            "¿Seguro que quieres salir de tu cuenta?"
        }
        MatherramConfirmDialog(
            title = "Cerrar sesión",
            body = signOutBody,
            confirmLabel = "Salir",
            destructive = true,
            onDismiss = { showSignOutConfirm = false },
            onConfirm = {
                showSignOutConfirm = false
                onSignOutRequested()
            },
        )
    }

    val approveTarget = approvingRequest
    if (approveTarget != null) {
        var assignedRole by remember(approveTarget.id) { mutableStateOf(UserRole.EMPLOYEE) }
        var note by remember(approveTarget.id) { mutableStateOf("") }
        var isApproving by remember(approveTarget.id) { mutableStateOf(false) }
        var approveError by remember(approveTarget.id) { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { if (!isApproving) approvingRequest = null },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Autorizar acceso", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    Text(
                        text = "${approveTarget.displayName} (@${approveTarget.username})",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    if (!approveError.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.errorContainer)
                                .padding(horizontal = MatherramSpacing.sm, vertical = MatherramSpacing.xs),
                        ) {
                            Text(
                                text = approveError.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                    Text(
                        text = "Elige el rol:",
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.textSecondary,
                    )
                    MatherramSegmentedControl(
                        options = UserRole.entries.map { it.name to it.labelEs },
                        selectedKey = assignedRole.name,
                        onSelect = { if (!isApproving) { assignedRole = UserRole.fromRaw(it); approveError = null } },
                    )
                    MatherramTextField(
                        value = note,
                        onValueChange = { note = it; approveError = null },
                        label = "Nota (opcional)",
                        enabled = !isApproving,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = isOnline && !isApproving,
                    onClick = {
                        isApproving = true
                        approveError = null
                        viewModel.approveAccessRequest(approveTarget, assignedRole, note.trim()) { ok, errMsg ->
                            isApproving = false
                            if (ok) {
                                approvingRequest = null
                            } else {
                                approveError = errMsg ?: "No se pudo autorizar."
                            }
                        }
                    },
                    modifier = Modifier.testTag("confirm_approve_request_button"),
                ) { Text(if (isApproving) "Autorizando…" else "Autorizar", color = ext.brandRed) }
            },
            dismissButton = {
                TextButton(
                    enabled = !isApproving,
                    onClick = { approvingRequest = null },
                ) { Text("Cancelar") }
            },
        )
    }

    val rejectTarget = rejectingRequest
    if (rejectTarget != null) {
        var reason by remember(rejectTarget.id) { mutableStateOf("") }
        var isRejecting by remember(rejectTarget.id) { mutableStateOf(false) }
        var rejectError by remember(rejectTarget.id) { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { if (!isRejecting) rejectingRequest = null },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Rechazar solicitud", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    Text(
                        text = "${rejectTarget.displayName} (@${rejectTarget.username})",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    if (!rejectError.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.errorContainer)
                                .padding(horizontal = MatherramSpacing.sm, vertical = MatherramSpacing.xs),
                        ) {
                            Text(
                                text = rejectError.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                    MatherramTextField(
                        value = reason,
                        onValueChange = { reason = it; rejectError = null },
                        label = "Motivo *",
                        placeholder = "Ej. No pertenece al equipo",
                        singleLine = false,
                        enabled = !isRejecting,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = reason.trim().length >= 4 && isOnline && !isRejecting,
                    onClick = {
                        isRejecting = true
                        rejectError = null
                        viewModel.rejectAccessRequest(rejectTarget, reason.trim()) { ok, errMsg ->
                            isRejecting = false
                            if (ok) {
                                rejectingRequest = null
                            } else {
                                rejectError = errMsg ?: "No se pudo rechazar."
                            }
                        }
                    },
                    modifier = Modifier.testTag("confirm_reject_request_button"),
                ) { Text(if (isRejecting) "Rechazando…" else "Rechazar", color = ext.statusIncident) }
            },
            dismissButton = {
                TextButton(
                    enabled = !isRejecting,
                    onClick = { rejectingRequest = null },
                ) { Text("Cancelar") }
            },
        )
    }

    val orphanPreview = orphanScanPreview
    if (orphanPreview != null) {
        var confirmOrphanDelete by remember(orphanPreview) { mutableStateOf(false) }
        var showOrphanList by remember(orphanPreview) { mutableStateOf(false) }
        val cleanOrphanNames = remember(orphanPreview.orphanNames) {
            orphanPreview.orphanNames
                .map { formatFriendlyDriveFolderName(it) }
                .filter { it.isNotBlank() }
        }
        val cleanManualNames = remember(orphanPreview.manualReviewNames) {
            orphanPreview.manualReviewNames
                .map { formatFriendlyDriveFolderName(it) }
                .filter { it.isNotBlank() }
        }
        AlertDialog(
            onDismissRequest = { if (!isRecoveringOrphans) viewModel.dismissOrphanScanPreview() },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Archivos sin factura", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                ) {
                        Text(
                            text = if (orphanPreview.orphansFound > 0) {
                                "${orphanPreview.orphansFound} archivo(s) listo(s) para eliminar"
                            } else {
                                "No hay archivos sin factura listos para eliminar."
                            },
                            style = MaterialTheme.typography.titleSmall,
                            color = if (orphanPreview.orphansFound > 0) ext.brandRed else MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "Los archivos ligados a facturas o recepciones activas se conservarán intactos.",
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.textSecondary,
                        )
                        if (cleanOrphanNames.isNotEmpty()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .minimumInteractiveComponentSize()
                                    .clip(MaterialTheme.shapes.small)
                                    .clickable { showOrphanList = !showOrphanList }
                                    .padding(vertical = MatherramSpacing.xs),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "Ver archivos (${cleanOrphanNames.size})",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Icon(
                                    imageVector = if (showOrphanList) MatherramIcons.ExpandLess else MatherramIcons.ExpandMore,
                                    contentDescription = if (showOrphanList) "Ocultar archivos" else "Mostrar archivos",
                                    tint = ext.textSecondary,
                                )
                            }
                            AnimatedVisibility(visible = showOrphanList) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(MaterialTheme.shapes.small)
                                        .background(ext.surfaceSubtle)
                                        .padding(MatherramSpacing.sm),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    cleanOrphanNames.take(12).forEach { fileName ->
                                        Text(
                                            text = "• $fileName",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                    }
                                    if (cleanOrphanNames.size > 12) {
                                        Text(
                                            text = "… y ${cleanOrphanNames.size - 12} más",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = ext.textSecondary,
                                        )
                                    }
                                }
                            }
                        }
                        if (orphanPreview.manualReviewCount > 0) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.small)
                                    .background(ext.statusReviewSurface)
                                    .padding(MatherramSpacing.sm),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = "${orphanPreview.manualReviewCount} archivo(s) requieren revisión",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = ext.statusReview,
                                )
                                Text(
                                    text = "No se pudo confirmar si pertenecen a MATHERRAM, por lo que no se eliminarán automáticamente.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ext.textSecondary,
                                )
                                cleanManualNames.take(6).forEach { itemName ->
                                    Text(
                                        text = "• $itemName",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }
                        if (orphanPreview.orphansFound > 0) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clickable(enabled = !isRecoveringOrphans) {
                                        confirmOrphanDelete = !confirmOrphanDelete
                                    }
                                    .padding(vertical = MatherramSpacing.xs),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(
                                    checked = confirmOrphanDelete,
                                    onCheckedChange = if (!isRecoveringOrphans) {
                                        { confirmOrphanDelete = it }
                                    } else null,
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("orphan_delete_confirm_checkbox"),
                                )
                                Text(
                                    text = "Confirmo eliminar ${orphanPreview.orphansFound} archivo(s) sin factura",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    }
            },
            confirmButton = {
                TextButton(
                    enabled = isOnline && !isRecoveringOrphans && orphanPreview.orphansFound > 0 && confirmOrphanDelete,
                    onClick = { viewModel.executeOrphanRecovery(confirmedByAdmin = confirmOrphanDelete) },
                    modifier = Modifier.testTag("confirm_recover_orphans_button"),
                ) {
                    Text(
                        text = when {
                            isRecoveringOrphans -> "Eliminando…"
                            orphanPreview.orphansFound > 0 -> "Eliminar ${orphanPreview.orphansFound} archivo(s)"
                            else -> "Eliminar"
                        },
                        color = if (isOnline && !isRecoveringOrphans && orphanPreview.orphansFound > 0 && confirmOrphanDelete) ext.statusIncident else ext.textTertiary,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !isRecoveringOrphans,
                    onClick = { viewModel.dismissOrphanScanPreview() },
                ) { Text("Cancelar") }
            },
        )
    }

    val folderPreview = emptyFolderScanPreview
    if (folderPreview != null) {
        EmptyDriveFoldersPreviewDialog(
            folderPreview = folderPreview,
            isOnline = isOnline,
            isCleaningEmptyFolders = isCleaningEmptyFolders,
            onConfirmDelete = { confirmed ->
                viewModel.executeEmptyFolderCleanup(confirmedByAdmin = confirmed)
            },
            onDismiss = { viewModel.dismissEmptyFolderScanPreview() },
        )
    }
}

@Composable
internal fun EmptyDriveFoldersPreviewDialog(
    folderPreview: com.example.data.remote.EmptyFolderCleanupResult,
    isOnline: Boolean,
    isCleaningEmptyFolders: Boolean,
    onConfirmDelete: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val ext = MatherramTheme.colors
    var confirmEmptyFolderDelete by remember(folderPreview) { mutableStateOf(false) }
    var showCleanableFolders by remember(folderPreview) { mutableStateOf(false) }
    val cleanableFolderNames = remember(folderPreview.emptyFolderItems, folderPreview.emptyFolderPaths) {
        val fromItems = folderPreview.emptyFolderItems
            .map { formatFriendlyDriveFolderName(it.name.ifBlank { it.path }) }
            .filter { it.isNotBlank() }
        if (fromItems.isNotEmpty()) {
            fromItems
        } else {
            folderPreview.emptyFolderPaths
                .map { formatFriendlyDriveFolderName(it) }
                .filter { it.isNotBlank() }
        }
    }
    val manualReviewDisplayItems = remember(folderPreview.manualReviewItems, folderPreview.manualReviewPaths) {
        if (folderPreview.manualReviewItems.isNotEmpty()) {
            folderPreview.manualReviewItems.map { item ->
                formatFriendlyDriveFolderName(item.name.ifBlank { item.path }) to
                    sanitizeTechnicalErrorText(
                        item.reason.ifBlank { "No se pudo comprobar que esta carpeta pertenece a MATHERRAM." },
                        "No se pudo comprobar que esta carpeta pertenece a MATHERRAM.",
                    )
            }
        } else {
            folderPreview.manualReviewPaths.map { rawPath ->
                formatFriendlyDriveFolderName(rawPath) to
                    "No se pudo comprobar que esta carpeta pertenece a MATHERRAM."
            }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!isCleaningEmptyFolders) onDismiss() },
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        title = { Text("Carpetas vacías", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
            ) {
                    Text(
                        text = if (folderPreview.emptyFoldersFound > 0) {
                            "${folderPreview.emptyFoldersFound} carpeta(s) lista(s) para eliminar"
                        } else {
                            "No hay carpetas vacías listas para eliminar."
                        },
                        style = MaterialTheme.typography.titleSmall,
                        color = if (folderPreview.emptyFoldersFound > 0) ext.brandRedText else MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = if (folderPreview.emptyFoldersFound > 0) {
                            "Se conservarán las carpetas que contienen archivos."
                        } else {
                            "Las carpetas principales y las que tienen archivos se conservarán."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.textSecondary,
                    )
                    if (folderPreview.recoveredOwnershipCount > 0) {
                        Text(
                            text = "Se identificaron ${folderPreview.recoveredOwnershipCount} carpeta(s) de MATHERRAM automáticamente.",
                            style = MaterialTheme.typography.labelSmall,
                            color = ext.statusCorrect,
                        )
                    }
                    if (cleanableFolderNames.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .minimumInteractiveComponentSize()
                                .clip(MaterialTheme.shapes.small)
                                .clickable { showCleanableFolders = !showCleanableFolders }
                                .testTag("empty_folders_toggle_list")
                                .padding(vertical = MatherramSpacing.xs),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "Ver carpetas (${cleanableFolderNames.size})",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Icon(
                                imageVector = if (showCleanableFolders) MatherramIcons.ExpandLess else MatherramIcons.ExpandMore,
                                contentDescription = if (showCleanableFolders) "Ocultar carpetas" else "Mostrar carpetas",
                                tint = ext.textSecondary,
                            )
                        }
                        AnimatedVisibility(visible = showCleanableFolders) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.small)
                                    .background(ext.surfaceSubtle)
                                    .padding(MatherramSpacing.sm),
                                verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                            ) {
                                cleanableFolderNames.forEach { folderName ->
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                                    ) {
                                        Icon(
                                            imageVector = MatherramIcons.FolderOpen,
                                            contentDescription = null,
                                            tint = ext.textSecondary,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Text(
                                            text = folderName,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (folderPreview.manualReviewCount > 0) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.small)
                                .background(ext.statusReviewSurface)
                                .padding(MatherramSpacing.sm)
                                .testTag("empty_folders_manual_review_card"),
                            verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                        ) {
                            Text(
                                text = "${folderPreview.manualReviewCount} carpeta(s) requieren revisión",
                                style = MaterialTheme.typography.labelMedium,
                                color = ext.statusReview,
                            )
                            manualReviewDisplayItems.forEach { (folderName, reason) ->
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = "• $folderName",
                                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = reason,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = ext.textSecondary,
                                    )
                                }
                            }
                        }
                    }
                    if (folderPreview.emptyFoldersFound > 0) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable(enabled = !isCleaningEmptyFolders) {
                                    confirmEmptyFolderDelete = !confirmEmptyFolderDelete
                                }
                                .padding(vertical = MatherramSpacing.xs),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = confirmEmptyFolderDelete,
                                onCheckedChange = if (!isCleaningEmptyFolders) {
                                    { confirmEmptyFolderDelete = it }
                                } else null,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("empty_folder_delete_confirm_checkbox"),
                            )
                            Text(
                                text = "Confirmo eliminar ${folderPreview.emptyFoldersFound} carpeta(s) vacía(s)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
            }
        },
        confirmButton = {
            TextButton(
                enabled = isOnline && !isCleaningEmptyFolders && folderPreview.emptyFoldersFound > 0 && confirmEmptyFolderDelete,
                onClick = { onConfirmDelete(confirmEmptyFolderDelete) },
                modifier = Modifier.testTag("confirm_recover_empty_folders_button"),
            ) {
                Text(
                    text = when {
                        isCleaningEmptyFolders -> "Eliminando…"
                        folderPreview.emptyFoldersFound > 0 -> "Eliminar ${folderPreview.emptyFoldersFound} carpeta(s)"
                        else -> "Eliminar"
                    },
                    color = if (isOnline && !isCleaningEmptyFolders && folderPreview.emptyFoldersFound > 0 && confirmEmptyFolderDelete) ext.statusIncident else ext.textTertiary,
                )
            }
        },
        dismissButton = {
            TextButton(
                enabled = !isCleaningEmptyFolders,
                onClick = onDismiss,
            ) { Text("Cancelar") }
        },
    )
}

@Composable
private fun PreferenceSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val ext = MatherramTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = MatherramSpacing.sm),
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = ext.textSecondary)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.minimumInteractiveComponentSize(),
        )
    }
}

private fun formatBytesAdmin(bytes: Long): String {
    if (bytes <= 0L) return "0 KB"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(java.util.Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(java.util.Locale.US, "%.2f MB", mb)
    val gb = mb / 1024.0
    return String.format(java.util.Locale.US, "%.2f GB", gb)
}
