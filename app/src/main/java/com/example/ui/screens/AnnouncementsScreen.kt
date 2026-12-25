package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.domain.model.AnnouncementAudience
import com.example.domain.model.AnnouncementItem
import com.example.domain.model.AnnouncementPriority
import com.example.domain.model.LocalSyncBadge
import com.example.domain.model.UserAccount
import com.example.ui.components.ConnectivityBanner
import com.example.ui.components.EmptyStateBlock
import com.example.ui.components.FilterChipBar
import com.example.ui.components.HairlineSection
import com.example.ui.components.MatherramDialogEntrance
import com.example.ui.components.MatherramIndeterminateProgressBar
import com.example.ui.components.MatherramOperationConfirmBanner
import com.example.ui.components.MatherramPrimaryButton
import com.example.ui.components.MatherramSecondaryButton
import com.example.ui.components.MatherramSegmentedControl
import com.example.ui.components.MatherramSkeletonList
import com.example.ui.components.MatherramTopBar
import com.example.ui.components.StatusTag
import com.example.ui.components.StatusTone
import com.example.ui.theme.LocalReducedMotion
import com.example.ui.theme.MatherramIcons
import com.example.ui.theme.MatherramMotion
import com.example.ui.theme.MatherramSpacing
import com.example.ui.theme.MatherramTheme
import com.example.ui.theme.matherramPressScale
import com.example.ui.viewmodel.TasksAnnouncementsViewModel
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun AnnouncementsScreen(
    account: UserAccount,
    staffMembers: List<UserAccount>,
    tasksViewModel: TasksAnnouncementsViewModel,
    isOnline: Boolean,
    onNavigateBack: () -> Unit,
) {
    BackHandler { onNavigateBack() }

    val ext = MatherramTheme.colors
    val isAdmin = account.roleEnum.canManageEmployees()
    val announcements by tasksViewModel.announcements.collectAsStateWithLifecycle()
    val isLoading by tasksViewModel.isLoadingAnnouncements.collectAsStateWithLifecycle()
    val hasMoreAnnouncements by tasksViewModel.hasMoreAnnouncements.collectAsStateWithLifecycle()
    val isLoadingMoreAnnouncements by tasksViewModel.isLoadingMoreAnnouncements.collectAsStateWithLifecycle()
    val isSaving by tasksViewModel.isSaving.collectAsStateWithLifecycle()
    val backendMigrationPending by tasksViewModel.backendMigrationPending.collectAsStateWithLifecycle()

    val reducedMotion = LocalReducedMotion.current
    val feedbackMessage by tasksViewModel.feedbackMessage.collectAsStateWithLifecycle()
    var inlineConfirmText by remember { mutableStateOf<String?>(null) }

    var filterTab by remember { mutableStateOf("ALL") }
    var selectedAnnouncement by remember { mutableStateOf<AnnouncementItem?>(null) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var editingAnnouncement by remember { mutableStateOf<AnnouncementItem?>(null) }
    var revisingAnnouncement by remember { mutableStateOf<AnnouncementItem?>(null) }
    var deletingAnnouncement by remember { mutableStateOf<AnnouncementItem?>(null) }

    val activeStaff = remember(staffMembers) {
        staffMembers.filter { it.isOperational }.sortedBy { it.displayName }
    }

    LaunchedEffect(account.uid) {
        tasksViewModel.refreshAnnouncements(account)
    }

    LaunchedEffect(feedbackMessage) {
        if (!feedbackMessage.isNullOrBlank()) {
            inlineConfirmText = feedbackMessage
        }
    }

    LaunchedEffect(inlineConfirmText) {
        if (!inlineConfirmText.isNullOrBlank()) {
            delay(2600L)
            inlineConfirmText = null
        }
    }

    LaunchedEffect(announcements) {
        val current = selectedAnnouncement
        if (current != null) {
            selectedAnnouncement = announcements.firstOrNull { it.id == current.id }
        }
    }

    val unreadOnlyCount = remember(announcements) {
        announcements.count { !it.isReadByCurrentUser }
    }
    val pendingConfirmCount = remember(announcements) {
        announcements.count { it.isConfirmationPending }
    }
    val actionRequiredCount = remember(announcements) {
        announcements.count { it.needsUserAction }
    }

    val filteredList = remember(announcements, filterTab) {
        when (filterTab) {
            "UNREAD" -> announcements.filter { it.needsUserAction }
            "READ" -> announcements.filter { !it.needsUserAction }
            else -> announcements
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("announcements_screen"),
    ) {
        MatherramTopBar(
            title = "Comunicados",
            subtitle = if (isAdmin) "Avisos internos y confirmaciones de lectura" else "Bandeja de avisos internos",
            onNavigateBack = onNavigateBack,
            actions = {
                IconButton(
                    onClick = {
                        tasksViewModel.refreshAnnouncements(account, forceProbe = true)
                        inlineConfirmText = "Sincronizando comunicados…"
                    },
                    modifier = Modifier.testTag("announcements_refresh_button"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "Actualizar comunicados",
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
                if (isAdmin) {
                    IconButton(
                        onClick = { showCreateDialog = true },
                        modifier = Modifier.testTag("announcements_create_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = "Nuevo comunicado",
                            tint = ext.brandRed,
                        )
                    }
                }
            },
        )
        ConnectivityBanner(isOnline = isOnline)
        AnimatedVisibility(
            visible = isSaving || (isLoading && announcements.isEmpty()),
            enter = expandVertically(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)) +
                fadeIn(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
            exit = shrinkVertically(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)) +
                fadeOut(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
        ) {
            MatherramIndeterminateProgressBar()
        }
        val confirmIsError = inlineConfirmText?.let { msg ->
            msg.contains("Error", ignoreCase = true) ||
                msg.contains("No se pudo", ignoreCase = true) ||
                msg.contains("falta", ignoreCase = true)
        } == true
        MatherramOperationConfirmBanner(
            message = inlineConfirmText,
            isError = confirmIsError,
            onDismiss = { inlineConfirmText = null },
            testTag = "announcements_confirm_banner",
        )
        AnimatedVisibility(
            visible = backendMigrationPending,
            enter = expandVertically(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion)) +
                fadeIn(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
            exit = shrinkVertically(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)) +
                fadeOut(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ext.statusReviewSurface)
                    .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.xs)
                    .testTag("announcements_migration_pending_banner"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
            ) {
                Text(
                    text = "Trabajando con la información guardada en este equipo. Se sincronizará cuando el servicio en la nube esté disponible.",
                    style = MaterialTheme.typography.bodySmall,
                    color = ext.statusReview,
                )
            }
        }

        AnimatedVisibility(
            visible = !isAdmin && actionRequiredCount > 0,
            enter = expandVertically(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion)) +
                fadeIn(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
            exit = shrinkVertically(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)) +
                fadeOut(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
        ) {
            val bannerText = when {
                unreadOnlyCount > 0 && pendingConfirmCount > 0 ->
                    "Tienes $unreadOnlyCount comunicado(s) sin leer y $pendingConfirmCount por confirmar."
                unreadOnlyCount > 0 ->
                    "Tienes $unreadOnlyCount comunicado(s) sin leer."
                else ->
                    "Tienes $pendingConfirmCount comunicado(s) pendiente(s) de confirmar lectura."
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ext.statusReviewSurface)
                    .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
            ) {
                Icon(
                    imageVector = MatherramIcons.Campaign,
                    contentDescription = null,
                    tint = ext.brandRed,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = bannerText,
                    style = MaterialTheme.typography.labelLarge,
                    color = ext.statusReview,
                )
            }
        }

        Box(modifier = Modifier.padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.xs)) {
            MatherramSegmentedControl(
                options = listOf(
                    "ALL" to "Todos (${announcements.size})",
                    "UNREAD" to "Pendientes ($actionRequiredCount)",
                    "READ" to "Completados",
                ),
                selectedKey = filterTab,
                onSelect = { filterTab = it },
            )
        }

        if (isLoading && announcements.isEmpty()) {
            MatherramSkeletonList(
                count = 4,
                modifier = Modifier.weight(1f),
                testTag = "announcements_skeleton_list",
            )
        } else if (filteredList.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(MatherramSpacing.md), contentAlignment = Alignment.Center) {
                HairlineSection {
                    EmptyStateBlock(
                        title = "Sin comunicados en esta vista",
                        description = if (isAdmin) {
                            "Publica un comunicado con el botón +."
                        } else {
                            "Estás al día con todos los comunicados de MATHERRAM."
                        },
                        icon = MatherramIcons.Campaign,
                        actionLabel = if (isAdmin) "Publicar comunicado" else "Actualizar",
                        onAction = {
                            if (isAdmin) showCreateDialog = true else tasksViewModel.refreshAnnouncements(account)
                        },
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(MatherramSpacing.md),
                verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
            ) {
                items(filteredList, key = { it.id }) { ann ->
                    AnnouncementCard(
                        announcement = ann,
                        isAdmin = isAdmin,
                        onClick = {
                            selectedAnnouncement = ann
                            if (!ann.isReadByCurrentUser && !isAdmin) {
                                tasksViewModel.markAnnouncementRead(ann, confirm = false)
                            }
                        },
                        onDeleteClick = if (isAdmin) {
                            { deletingAnnouncement = ann }
                        } else null,
                    )
                }
                if (hasMoreAnnouncements || isLoadingMoreAnnouncements) {
                    item(key = "announcements_load_more_footer") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = MatherramSpacing.xs),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (isLoadingMoreAnnouncements) {
                                MatherramIndeterminateProgressBar()
                            } else {
                                MatherramSecondaryButton(
                                    text = "Cargar más comunicados",
                                    enabled = isOnline,
                                    onClick = { tasksViewModel.loadMoreAnnouncements(account) },
                                    modifier = Modifier.fillMaxWidth(),
                                    testTag = "announcements_load_more_button",
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    selectedAnnouncement?.let { ann ->
        AlertDialog(
            onDismissRequest = { selectedAnnouncement = null },
            title = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(ann.title, style = MaterialTheme.typography.titleLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                        StatusTag(
                            label = ann.priority.labelEs,
                            tone = if (ann.priority == AnnouncementPriority.IMPORTANT) StatusTone.INCIDENT else StatusTone.NEUTRAL,
                        )
                        StatusTag(label = ann.audienceType.labelEs, tone = StatusTone.PENDING)
                    }
                }
            },
            text = {
                MatherramDialogEntrance {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                    ) {
                    Text(ann.message, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = "Publicado por ${ann.createdByName} · ${formatAnnDate(ann.createdAtIso)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = ext.textTertiary,
                    )

                    if (ann.requiresReadConfirmation) {
                        StatusTag(
                            label = if (ann.isConfirmedByCurrentUser) "Lectura confirmada" else "Confirmación pendiente",
                            tone = if (ann.isConfirmedByCurrentUser) StatusTone.CORRECT else StatusTone.REVIEW,
                            icon = if (ann.isConfirmedByCurrentUser) MatherramIcons.MarkEmailRead else MatherramIcons.NotificationsActive,
                        )
                    }

                    if (!isAdmin && (!ann.isReadByCurrentUser || ann.isConfirmationPending)) {
                        MatherramPrimaryButton(
                            text = if (ann.requiresReadConfirmation) "Confirmar lectura" else "Marcar leído",
                            onClick = { tasksViewModel.markAnnouncementRead(ann, confirm = true) },
                            icon = Icons.Default.Check,
                            modifier = Modifier.fillMaxWidth(),
                            testTag = "announcement_confirm_read_button",
                        )
                    }

                    if (isAdmin) {
                        HorizontalDivider(color = ext.divider)
                        if (ann.canAdminEdit) {
                            OutlinedButton(
                                onClick = {
                                    selectedAnnouncement = null
                                    editingAnnouncement = ann
                                },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("announcement_edit_button"),
                            ) {
                                Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Editar comunicado (sin lecturas aún)")
                            }
                        } else {
                            Text(
                                text = "Edición bloqueada: ya fue leído por ${ann.readCount} persona(s) para evitar cambios silenciosos.",
                                style = MaterialTheme.typography.labelSmall,
                                color = ext.statusReview,
                            )
                            OutlinedButton(
                                enabled = isOnline && !isSaving,
                                onClick = {
                                    selectedAnnouncement = null
                                    revisingAnnouncement = ann
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("announcement_publish_revision_button"),
                            ) {
                                Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(16.dp), tint = ext.brandRedText)
                                Spacer(Modifier.width(4.dp))
                                Text("Publicar corrección", color = ext.brandRedText)
                            }
                        }
                        OutlinedButton(
                            onClick = {
                                selectedAnnouncement = null
                                deletingAnnouncement = ann
                            },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("announcement_detail_delete_button"),
                        ) {
                            Icon(MatherramIcons.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp), tint = ext.statusIncident)
                            Spacer(Modifier.width(4.dp))
                            Text("Eliminar comunicado", color = ext.statusIncident)
                        }

                        Text(
                            text = "Lecturas registradas (${ann.reads.size})",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        if (ann.reads.isEmpty()) {
                            Text(
                                text = "Ningún empleado lo ha abierto todavía.",
                                style = MaterialTheme.typography.bodySmall,
                                color = ext.textSecondary,
                            )
                        } else {
                            ann.reads.forEach { rec ->
                                val confText = rec.confirmedAtIso?.let { " · Confirmó ${formatAnnDate(it)}" } ?: ""
                                Text(
                                    text = "• ${rec.userName}: leído ${formatAnnDate(rec.readAtIso)}$confText",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ext.textSecondary,
                                )
                            }
                        }
                    }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { selectedAnnouncement = null }) { Text("Cerrar") }
            },
        )
    }

    if (showCreateDialog) {
        AnnouncementEditorDialog(
            dialogTitle = "Nuevo comunicado",
            initial = null,
            staffMembers = activeStaff,
            isSaving = isSaving,
            onDismiss = { showCreateDialog = false },
            onConfirm = { t, m, prio, aud, reqConf, targets ->
                tasksViewModel.createAnnouncement(
                    title = t,
                    message = m,
                    priority = prio,
                    audienceType = aud,
                    requiresReadConfirmation = reqConf,
                    targetUids = targets,
                ) { showCreateDialog = false }
            },
        )
    }

    editingAnnouncement?.let { target ->
        AnnouncementEditorDialog(
            dialogTitle = "Editar comunicado",
            initial = target,
            staffMembers = activeStaff,
            isSaving = isSaving,
            onDismiss = { editingAnnouncement = null },
            onConfirm = { t, m, prio, _, reqConf, _ ->
                tasksViewModel.updateAnnouncement(
                    announcement = target,
                    title = t,
                    message = m,
                    priority = prio,
                    requiresReadConfirmation = reqConf,
                ) { editingAnnouncement = null }
            },
        )
    }

    revisingAnnouncement?.let { parent ->
        AnnouncementEditorDialog(
            dialogTitle = "Publicar corrección",
            initial = parent.copy(
                title = if (parent.title.startsWith("Corrección:", ignoreCase = true)) parent.title else "Corrección: ${parent.title}",
            ),
            staffMembers = activeStaff,
            isSaving = isSaving,
            onDismiss = { revisingAnnouncement = null },
            onConfirm = { t, m, prio, aud, reqConf, targets ->
                tasksViewModel.createAnnouncementRevision(
                    parentAnnouncement = parent,
                    title = t,
                    message = m,
                    priority = prio,
                    audienceType = aud,
                    requiresReadConfirmation = reqConf,
                    targetUids = targets,
                ) { revisingAnnouncement = null }
            },
        )
    }

    deletingAnnouncement?.let { annToDelete ->
        var deleteReason by remember(annToDelete.id) { mutableStateOf("") }
        val cleanReason = deleteReason.trim()
        val validReason = cleanReason.isEmpty() || cleanReason.length >= 4
        AlertDialog(
            onDismissRequest = { if (!isSaving) deletingAnnouncement = null },
            properties = DialogProperties(usePlatformDefaultWidth = false),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp).widthIn(max = 480.dp),
            title = { Text("Eliminar comunicado") },
            text = {
                MatherramDialogEntrance {
                    Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm)) {
                        Text(
                            text = "Se eliminará el comunicado \"${annToDelete.title}\" y desaparecerá de las bandejas del personal, conservando el historial de auditoría.",
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.textSecondary,
                        )
                        if (!isOnline) {
                            Text(
                                text = "Se requiere conexión con el servidor para eliminar comunicados.",
                                style = MaterialTheme.typography.labelSmall,
                                color = ext.statusIncident,
                            )
                        }
                        OutlinedTextField(
                            value = deleteReason,
                            onValueChange = { deleteReason = it },
                            label = { Text("Motivo (opcional)") },
                            placeholder = { Text("Ej. Aviso corregido o vencido") },
                            singleLine = false,
                            minLines = 2,
                            enabled = !isSaving,
                            modifier = Modifier.fillMaxWidth().testTag("announcement_delete_reason_input"),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = isOnline && !isSaving && validReason,
                    onClick = {
                        tasksViewModel.deleteAnnouncement(annToDelete, deleteReason) {
                            deletingAnnouncement = null
                        }
                    },
                    modifier = Modifier.testTag("announcement_delete_confirm_button"),
                ) {
                    Text(
                        text = if (isSaving) "Eliminando…" else "Eliminar comunicado",
                        color = if (isOnline && !isSaving && validReason) ext.statusIncident else ext.textTertiary,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !isSaving,
                    onClick = { deletingAnnouncement = null },
                ) { Text("Cancelar") }
            },
        )
    }
}

@Composable
private fun AnnouncementCard(
    announcement: AnnouncementItem,
    isAdmin: Boolean,
    onClick: () -> Unit,
    onDeleteClick: (() -> Unit)? = null,
) {
    val ext = MatherramTheme.colors
    val isUnread = !announcement.isReadByCurrentUser && !isAdmin
    val needsConfirm = announcement.isConfirmationPending && !isAdmin
    val highlight = isUnread || needsConfirm
    val reducedMotion = LocalReducedMotion.current
    val interactionSource = remember { MutableInteractionSource() }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .matherramPressScale(interactionSource)
            .animateContentSize(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion))
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surface)
            .border(
                width = if (highlight || announcement.priority == AnnouncementPriority.IMPORTANT) 1.5.dp else 1.dp,
                color = when {
                    announcement.priority == AnnouncementPriority.IMPORTANT && highlight -> ext.brandRed
                    highlight -> ext.statusReview
                    else -> ext.divider
                },
                shape = MaterialTheme.shapes.medium,
            )
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                onClick = onClick,
            )
            .padding(MatherramSpacing.md)
            .testTag("announcement_card_${announcement.id}"),
        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusTag(
                    label = announcement.priority.labelEs,
                    tone = if (announcement.priority == AnnouncementPriority.IMPORTANT) StatusTone.INCIDENT else StatusTone.NEUTRAL,
                )
                if (isUnread) {
                    StatusTag(label = "Nuevo", tone = StatusTone.REVIEW, icon = MatherramIcons.NotificationsActive)
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (isAdmin) {
                    StatusTag(
                        label = "${announcement.readCount} lectura(s)",
                        tone = if (announcement.readCount > 0) StatusTone.CORRECT else StatusTone.PENDING,
                    )
                    if (onDeleteClick != null) {
                        IconButton(
                            onClick = onDeleteClick,
                            modifier = Modifier.testTag("announcement_delete_button_${announcement.id}"),
                        ) {
                            Icon(
                                imageVector = MatherramIcons.DeleteOutline,
                                contentDescription = "Eliminar comunicado ${announcement.title}",
                                tint = ext.statusIncident,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                } else if (announcement.requiresReadConfirmation) {
                    StatusTag(
                        label = if (announcement.isConfirmedByCurrentUser) "Confirmado" else "Confirmación pendiente",
                        tone = if (announcement.isConfirmedByCurrentUser) StatusTone.CORRECT else StatusTone.REVIEW,
                        icon = if (announcement.isConfirmedByCurrentUser) MatherramIcons.MarkEmailRead else MatherramIcons.Schedule,
                    )
                }
            }
        }

        Text(
            text = announcement.title,
            style = MaterialTheme.typography.titleMedium.copy(
                fontWeight = if (isUnread) FontWeight.Bold else FontWeight.SemiBold,
            ),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = announcement.message,
            style = MaterialTheme.typography.bodySmall,
            color = ext.textSecondary,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "${announcement.createdByName} · ${announcement.audienceType.labelEs}",
                style = MaterialTheme.typography.labelSmall,
                color = ext.textTertiary,
            )
            Text(
                text = formatAnnDate(announcement.createdAtIso),
                style = MaterialTheme.typography.labelSmall,
                color = ext.textTertiary,
            )
        }
        if (announcement.localSyncBadge != LocalSyncBadge.SYNCED) {
            StatusTag(
                label = announcement.localSyncBadge.labelEs,
                tone = StatusTone.REVIEW,
                icon = MatherramIcons.CloudUpload,
            )
        }
    }
}

@Composable
private fun AnnouncementEditorDialog(
    dialogTitle: String,
    initial: AnnouncementItem?,
    staffMembers: List<UserAccount>,
    isSaving: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (
        title: String,
        message: String,
        priority: AnnouncementPriority,
        audience: AnnouncementAudience,
        requiresConfirmation: Boolean,
        targetUids: List<String>,
    ) -> Unit,
) {
    var title by remember { mutableStateOf(initial?.title.orEmpty()) }
    var message by remember { mutableStateOf(initial?.message.orEmpty()) }
    var priority by remember { mutableStateOf(initial?.priority ?: AnnouncementPriority.NORMAL) }
    var audience by remember { mutableStateOf(initial?.audienceType ?: AnnouncementAudience.ALL) }
    var requiresConfirmation by remember { mutableStateOf(initial?.requiresReadConfirmation ?: false) }
    var selectedUids by remember { mutableStateOf(initial?.targetUids?.toSet() ?: emptySet()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).widthIn(max = 520.dp),
        title = { Text(dialogTitle) },
        text = {
            val reducedMotion = LocalReducedMotion.current
            MatherramDialogEntrance {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .animateContentSize(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion))
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Título") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("announcement_editor_title_input"),
                )
                OutlinedTextField(
                    value = message,
                    onValueChange = { message = it },
                    label = { Text("Mensaje") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth().testTag("announcement_editor_message_input"),
                )
                Text("Prioridad", style = MaterialTheme.typography.labelMedium)
                FilterChipBar(
                    options = AnnouncementPriority.entries.map { it.name to it.labelEs },
                    selectedKey = priority.name,
                    onSelect = { priority = AnnouncementPriority.fromRaw(it) },
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("Solicitar confirmación de lectura", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = requiresConfirmation,
                        onCheckedChange = { requiresConfirmation = it },
                        modifier = Modifier.minimumInteractiveComponentSize(),
                    )
                }

                if (initial == null) {
                    Text("Destinatarios", style = MaterialTheme.typography.labelMedium)
                    FilterChipBar(
                        options = AnnouncementAudience.entries.map { it.name to it.labelEs },
                        selectedKey = audience.name,
                        onSelect = { audience = AnnouncementAudience.fromRaw(it) },
                    )
                    if (audience == AnnouncementAudience.SELECTED) {
                        staffMembers.forEach { member ->
                            val checked = member.uid in selectedUids
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clickable {
                                        selectedUids = if (checked) selectedUids - member.uid else selectedUids + member.uid
                                    },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = { isChecked ->
                                        selectedUids = if (isChecked) selectedUids + member.uid else selectedUids - member.uid
                                    },
                                    modifier = Modifier.minimumInteractiveComponentSize(),
                                )
                                Text(member.displayName, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
            }
        },
        confirmButton = {
            val valid = title.trim().length >= 3 &&
                message.trim().length >= 3 &&
                (audience == AnnouncementAudience.ALL || selectedUids.isNotEmpty()) &&
                !isSaving
            TextButton(
                enabled = valid,
                onClick = {
                    onConfirm(
                        title,
                        message,
                        priority,
                        audience,
                        requiresConfirmation,
                        selectedUids.toList(),
                    )
                },
                modifier = Modifier.testTag("announcement_editor_save_button"),
            ) {
                Text(if (initial == null) "Publicar" else "Guardar")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        },
    )
}

private fun formatAnnDate(iso: String): String {
    if (iso.isBlank()) return ""
    val patterns = listOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
    )
    for (p in patterns) {
        val ms = runCatching { SimpleDateFormat(p, Locale.US).parse(iso)?.time }.getOrNull()
        if (ms != null) {
            return SimpleDateFormat("dd/MM/yy HH:mm", Locale.getDefault()).format(Date(ms))
        }
    }
    return iso.take(16).replace('T', ' ')
}
