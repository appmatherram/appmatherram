package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.rememberAsyncImagePainter
import com.example.data.media.EvidencePhotoManager
import com.example.domain.model.LocalSyncBadge
import com.example.domain.model.TaskAssignment
import com.example.domain.model.TaskAssignmentStatus
import com.example.domain.model.TaskDueFilter
import com.example.domain.model.TaskEvidence
import com.example.domain.model.TaskFilterStatus
import com.example.domain.model.TaskItem
import com.example.domain.model.TaskPriority
import com.example.domain.model.TaskStatus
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
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

@Composable
fun TasksScreen(
    account: UserAccount,
    staffMembers: List<UserAccount>,
    tasksViewModel: TasksAnnouncementsViewModel,
    isOnline: Boolean,
    onNavigateBack: () -> Unit,
) {
    BackHandler { onNavigateBack() }

    val context = LocalContext.current
    val ext = MatherramTheme.colors
    val isAdmin = account.roleEnum.canManageEmployees()
    val tasks by tasksViewModel.tasks.collectAsStateWithLifecycle()
    val isLoading by tasksViewModel.isLoadingTasks.collectAsStateWithLifecycle()
    val hasMoreTasks by tasksViewModel.hasMoreTasks.collectAsStateWithLifecycle()
    val isLoadingMoreTasks by tasksViewModel.isLoadingMoreTasks.collectAsStateWithLifecycle()
    val isSaving by tasksViewModel.isSaving.collectAsStateWithLifecycle()
    val statusFilter by tasksViewModel.statusFilter.collectAsStateWithLifecycle()
    val dueFilter by tasksViewModel.dueFilter.collectAsStateWithLifecycle()
    val assigneeFilterUid by tasksViewModel.assigneeFilterUid.collectAsStateWithLifecycle()
    val backendMigrationPending by tasksViewModel.backendMigrationPending.collectAsStateWithLifecycle()

    val reducedMotion = LocalReducedMotion.current
    val feedbackMessage by tasksViewModel.feedbackMessage.collectAsStateWithLifecycle()
    var inlineConfirmText by remember { mutableStateOf<String?>(null) }

    var selectedTask by remember { mutableStateOf<TaskItem?>(null) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var editingTask by remember { mutableStateOf<TaskItem?>(null) }
    var cancellingTask by remember { mutableStateOf<TaskItem?>(null) }
    var deletingTask by remember { mutableStateOf<TaskItem?>(null) }
    var photoTarget by remember { mutableStateOf<Pair<TaskItem, TaskAssignment>?>(null) }
    var tempCameraUri by remember { mutableStateOf<Uri?>(null) }
    var allowLegibilityException by remember { mutableStateOf(false) }

    val activeStaff = remember(staffMembers) {
        staffMembers.filter { it.isOperational }.sortedBy { it.displayName }
    }

    LaunchedEffect(account.uid) {
        tasksViewModel.refreshTasks(account)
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

    // Mantiene la tarea seleccionada sincronizada tras refrescos
    LaunchedEffect(tasks) {
        val current = selectedTask
        if (current != null) {
            selectedTask = tasks.firstOrNull { it.id == current.id }
        }
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        val target = photoTarget
        if (uri != null && target != null) {
            tasksViewModel.attachTaskPhoto(
                task = target.first,
                assignmentId = target.second.id,
                sourceUri = uri,
                allowLegibilityException = allowLegibilityException,
            )
            photoTarget = null
        }
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture(),
    ) { captured ->
        val target = photoTarget
        val uri = tempCameraUri
        if (captured && uri != null && target != null) {
            tasksViewModel.attachTaskPhoto(
                task = target.first,
                assignmentId = target.second.id,
                sourceUri = uri,
                allowLegibilityException = allowLegibilityException,
            )
            photoTarget = null
        }
    }

    val cameraPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            val (uri, _) = EvidencePhotoManager.createTempCameraCaptureUri(context)
            tempCameraUri = uri
            cameraLauncher.launch(uri)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("tasks_screen"),
    ) {
        MatherramTopBar(
            title = "Tareas",
            subtitle = if (isAdmin) "Seguimiento por empleado y evidencias" else "Mis tareas asignadas",
            onNavigateBack = onNavigateBack,
            actions = {
                IconButton(
                    onClick = {
                        tasksViewModel.refreshTasks(account, forceProbe = true)
                        inlineConfirmText = "Sincronizando tareas…"
                    },
                    modifier = Modifier.testTag("tasks_refresh_button"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "Actualizar tareas",
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
                if (isAdmin) {
                    IconButton(
                        onClick = { showCreateDialog = true },
                        modifier = Modifier.testTag("tasks_create_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = "Nueva tarea",
                            tint = ext.brandRed,
                        )
                    }
                }
            },
        )
        ConnectivityBanner(isOnline = isOnline)
        AnimatedVisibility(
            visible = isSaving || (isLoading && tasks.isNotEmpty()),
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
            testTag = "tasks_confirm_banner",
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
                    .testTag("tasks_migration_pending_banner"),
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

        // Barra de filtros por estado
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.xs),
            horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
        ) {
            val statusOptions = remember {
                TaskFilterStatus.entries.map { it.apiValue to it.labelEs }
            }
            FilterChipBar(
                options = statusOptions,
                selectedKey = statusFilter.apiValue,
                onSelect = { key ->
                    val chosen = TaskFilterStatus.entries.firstOrNull { it.apiValue == key } ?: TaskFilterStatus.ALL
                    tasksViewModel.setTaskFilters(status = chosen)
                },
            )
        }

        if (isAdmin) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = MatherramSpacing.md),
                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChipBar(
                    options = TaskDueFilter.entries.map { "due_${it.apiValue}" to it.labelEs },
                    selectedKey = "due_${dueFilter.apiValue}",
                    onSelect = { key ->
                        val clean = key.removePrefix("due_")
                        val chosen = TaskDueFilter.entries.firstOrNull { it.apiValue == clean } ?: TaskDueFilter.ALL
                        tasksViewModel.setTaskFilters(due = chosen)
                    },
                )
            }
            if (activeStaff.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.xxs),
                    horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                ) {
                    val staffOptions = listOf("staff_ALL" to "Todos") +
                        activeStaff.map { "staff_${it.uid}" to it.displayName.substringBefore(" ") }
                    FilterChipBar(
                        options = staffOptions,
                        selectedKey = "staff_${assigneeFilterUid ?: "ALL"}",
                        onSelect = { key ->
                            val clean = key.removePrefix("staff_")
                            tasksViewModel.setTaskFilters(assigneeUid = clean.takeIf { it != "ALL" })
                        },
                    )
                }
            }
        }

        if (isLoading && tasks.isEmpty()) {
            MatherramSkeletonList(
                count = 4,
                modifier = Modifier.weight(1f),
                testTag = "tasks_skeleton_list",
            )
        } else {
            val visibleTasks = remember(tasks, isAdmin, account.uid) {
                if (isAdmin) tasks else tasks.filter { it.assignmentForUser(account.uid) != null }
            }

            if (visibleTasks.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(MatherramSpacing.md), contentAlignment = Alignment.Center) {
                    HairlineSection {
                        EmptyStateBlock(
                            title = "Sin tareas con este filtro",
                            description = if (isAdmin) {
                                "Crea una nueva tarea con el botón + o ajusta los filtros."
                            } else {
                                "Cuando el administrador te asigne una tarea aparecerá aquí."
                            },
                            icon = MatherramIcons.Assignment,
                            actionLabel = if (isAdmin) "Crear tarea" else "Actualizar",
                            onAction = {
                                if (isAdmin) showCreateDialog = true else tasksViewModel.refreshTasks(account)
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
                    items(visibleTasks, key = { it.id }) { task ->
                        TaskSummaryCard(
                            task = task,
                            currentUser = account,
                            isAdmin = isAdmin,
                            onClick = { selectedTask = task },
                            onDeleteClick = if (isAdmin) {
                                { deletingTask = task }
                            } else null,
                        )
                    }
                    if (hasMoreTasks || isLoadingMoreTasks) {
                        item(key = "tasks_load_more_footer") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = MatherramSpacing.xs),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (isLoadingMoreTasks) {
                                    MatherramIndeterminateProgressBar()
                                } else {
                                    MatherramSecondaryButton(
                                        text = "Cargar más tareas",
                                        enabled = isOnline,
                                        onClick = { tasksViewModel.loadMoreTasks(account) },
                                        modifier = Modifier.fillMaxWidth(),
                                        testTag = "tasks_load_more_button",
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    selectedTask?.let { task ->
        TaskDetailDialog(
            task = task,
            currentUser = account,
            isAdmin = isAdmin,
            isSaving = isSaving,
            allowLegibilityException = allowLegibilityException,
            onToggleLegibilityException = { allowLegibilityException = it },
            loadThumbnail = { path, localPath, sha ->
                tasksViewModel.loadEvidenceThumbnail(path, localPath, sha)
            },
            onDismiss = { selectedTask = null },
            onEditTask = {
                selectedTask = null
                editingTask = task
            },
            onCancelTask = {
                selectedTask = null
                cancellingTask = task
            },
            onDeleteTask = {
                selectedTask = null
                deletingTask = task
            },
            onStartAssignment = { asg ->
                tasksViewModel.startAssignment(task, asg.id, asg.version)
            },
            onPickGalleryPhoto = { asg ->
                photoTarget = task to asg
                photoPickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            },
            onCaptureCameraPhoto = { asg ->
                photoTarget = task to asg
                val hasCam = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED
                if (hasCam) {
                    val (uri, _) = EvidencePhotoManager.createTempCameraCaptureUri(context)
                    tempCameraUri = uri
                    cameraLauncher.launch(uri)
                } else {
                    cameraPermLauncher.launch(Manifest.permission.CAMERA)
                }
            },
            onSubmitAssignment = { asg, comment ->
                tasksViewModel.submitAssignment(task, asg.id, comment, asg.version)
            },
            onReviewAssignment = { asg, approve, comment ->
                tasksViewModel.reviewAssignment(
                    assignmentId = asg.id,
                    assigneeUid = asg.assigneeUid,
                    approve = approve,
                    comment = comment,
                    expectedVersion = asg.version,
                )
            },
        )
    }

    if (showCreateDialog) {
        TaskEditorDialog(
            title = "Nueva tarea",
            initialTask = null,
            staffMembers = activeStaff,
            isSaving = isSaving,
            onDismiss = { showCreateDialog = false },
            onConfirm = { t, desc, prio, reqPhoto, dueIso, assignees, _ ->
                tasksViewModel.createTask(
                    title = t,
                    description = desc,
                    priority = prio,
                    requiresPhotoEvidence = reqPhoto,
                    dueAtIso = dueIso,
                    assigneeUids = assignees,
                ) { showCreateDialog = false }
            },
        )
    }

    editingTask?.let { taskToEdit ->
        TaskEditorDialog(
            title = "Editar tarea",
            initialTask = taskToEdit,
            staffMembers = activeStaff,
            isSaving = isSaving,
            onDismiss = { editingTask = null },
            onConfirm = { t, desc, prio, reqPhoto, dueIso, assignees, reason ->
                tasksViewModel.updateTask(
                    task = taskToEdit,
                    title = t,
                    description = desc,
                    priority = prio,
                    requiresPhotoEvidence = reqPhoto,
                    dueAtIso = dueIso,
                    assigneeUids = assignees,
                    auditReason = reason,
                ) { editingTask = null }
            },
        )
    }

    cancellingTask?.let { taskToCancel ->
        var reason by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { cancellingTask = null },
            properties = DialogProperties(usePlatformDefaultWidth = false),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp).widthIn(max = 480.dp),
            title = { Text("Cancelar tarea") },
            text = {
                MatherramDialogEntrance {
                    Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm)) {
                        Text(
                            text = "Esta acción quedará registrada en auditoría para \"${taskToCancel.title}\".",
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.textSecondary,
                        )
                        OutlinedTextField(
                            value = reason,
                            onValueChange = { reason = it },
                            label = { Text("Motivo de cancelación") },
                            singleLine = false,
                            minLines = 2,
                            modifier = Modifier.fillMaxWidth().testTag("task_cancel_reason_input"),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = reason.trim().length >= 4 && !isSaving,
                    onClick = {
                        tasksViewModel.cancelTask(taskToCancel, reason) { cancellingTask = null }
                    },
                    modifier = Modifier.testTag("task_cancel_confirm_button"),
                ) {
                    Text("Confirmar cancelación", color = ext.statusIncident)
                }
            },
            dismissButton = {
                TextButton(onClick = { cancellingTask = null }) {
                    Text("Cerrar")
                }
            },
        )
    }

    deletingTask?.let { taskToDelete ->
        var reason by remember(taskToDelete.id) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { if (!isSaving) deletingTask = null },
            properties = DialogProperties(usePlatformDefaultWidth = false),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp).widthIn(max = 480.dp),
            title = { Text("Eliminar tarea") },
            text = {
                MatherramDialogEntrance {
                    Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm)) {
                        Text(
                            text = "Se eliminará permanentemente la tarea \"${taskToDelete.title}\", sus entregas y evidencias fotográficas no compartidas en Drive, conservando el historial de auditoría.",
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.textSecondary,
                        )
                        if (!isOnline) {
                            Text(
                                text = "Se requiere conexión con el servidor para eliminar tareas.",
                                style = MaterialTheme.typography.labelSmall,
                                color = ext.statusIncident,
                            )
                        }
                        OutlinedTextField(
                            value = reason,
                            onValueChange = { reason = it },
                            label = { Text("Motivo de eliminación (mín. 4 caracteres)") },
                            placeholder = { Text("Ej. Tarea creada por error") },
                            singleLine = false,
                            minLines = 2,
                            enabled = !isSaving,
                            modifier = Modifier.fillMaxWidth().testTag("task_delete_reason_input"),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = isOnline && reason.trim().length >= 4 && !isSaving,
                    onClick = {
                        tasksViewModel.deleteTask(taskToDelete, reason) { deletingTask = null }
                    },
                    modifier = Modifier.testTag("task_delete_confirm_button"),
                ) {
                    Text(
                        text = if (isSaving) "Eliminando…" else "Eliminar tarea",
                        color = if (isOnline && reason.trim().length >= 4 && !isSaving) ext.statusIncident else ext.textTertiary,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !isSaving,
                    onClick = { deletingTask = null },
                ) {
                    Text("Cancelar")
                }
            },
        )
    }
}

@Composable
private fun TaskSummaryCard(
    task: TaskItem,
    currentUser: UserAccount,
    isAdmin: Boolean,
    onClick: () -> Unit,
    onDeleteClick: (() -> Unit)? = null,
) {
    val ext = MatherramTheme.colors
    val myAssignment = task.assignmentForUser(currentUser.uid)
    val overdue = isDuePast(task.dueAtIso) &&
        task.status == TaskStatus.ACTIVE &&
        (if (isAdmin) task.pendingCount > 0 else myAssignment?.status?.isEditableByEmployee == true)

    val reducedMotion = LocalReducedMotion.current
    val interactionSource = remember { MutableInteractionSource() }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .matherramPressScale(interactionSource)
            .animateContentSize(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion))
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, if (overdue) ext.statusIncident else ext.divider, MaterialTheme.shapes.medium)
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                onClick = onClick,
            )
            .padding(MatherramSpacing.md)
            .testTag("task_card_${task.id}"),
        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f),
            ) {
                StatusTag(
                    label = task.priority.labelEs,
                    tone = when (task.priority) {
                        TaskPriority.URGENT -> StatusTone.INCIDENT
                        TaskPriority.HIGH -> StatusTone.REVIEW
                        TaskPriority.NORMAL -> StatusTone.NEUTRAL
                        TaskPriority.LOW -> StatusTone.PENDING
                    },
                )
                if (task.status == TaskStatus.CANCELLED) {
                    StatusTag(label = "Cancelada", tone = StatusTone.INCIDENT)
                } else if (overdue) {
                    StatusTag(label = "Vencida", tone = StatusTone.INCIDENT, icon = MatherramIcons.Schedule)
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                val rightStatus = if (!isAdmin && myAssignment != null) myAssignment.status else null
                if (rightStatus != null) {
                    val (tone, icon) = assignmentStatusStyle(rightStatus)
                    StatusTag(label = rightStatus.labelEs, tone = tone, icon = icon)
                } else {
                    StatusTag(
                        label = "${task.completedCount}/${task.assignments.size} listo(s)",
                        tone = if (task.pendingCount == 0 && task.assignments.isNotEmpty()) StatusTone.CORRECT else StatusTone.PENDING,
                    )
                }
                if (isAdmin && onDeleteClick != null) {
                    IconButton(
                        onClick = onDeleteClick,
                        modifier = Modifier.testTag("task_delete_button_${task.id}"),
                    ) {
                        Icon(
                            imageVector = MatherramIcons.DeleteOutline,
                            contentDescription = "Eliminar tarea ${task.title}",
                            tint = ext.statusIncident,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }

        Text(
            text = task.title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (task.description.isNotBlank()) {
            Text(
                text = task.description,
                style = MaterialTheme.typography.bodySmall,
                color = ext.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (!task.dueAtIso.isNullOrBlank()) "Vence: ${formatShortIso(task.dueAtIso)}" else "Sin fecha límite",
                style = MaterialTheme.typography.labelSmall,
                color = if (overdue) ext.statusIncident else ext.textTertiary,
            )
            Text(
                text = if (task.requiresPhotoEvidence) "Requiere foto" else "Sin foto obligatoria",
                style = MaterialTheme.typography.labelSmall,
                color = ext.textSecondary,
            )
        }

        if (isAdmin && task.assignments.size > 1) {
            val doneNames = task.assignments.filter { it.status.isCompletedByEmployee }.joinToString(", ") { it.assigneeName.substringBefore(" ") }
            val pendNames = task.assignments.filter { it.status.isEditableByEmployee }.joinToString(", ") { it.assigneeName.substringBefore(" ") }
            Text(
                text = buildString {
                    if (doneNames.isNotBlank()) append("Listo: $doneNames")
                    if (doneNames.isNotBlank() && pendNames.isNotBlank()) append(" · ")
                    if (pendNames.isNotBlank()) append("Pendiente: $pendNames")
                },
                style = MaterialTheme.typography.labelSmall,
                color = ext.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        val syncBadge = myAssignment?.localSyncBadge ?: task.assignments.firstOrNull { it.localSyncBadge != LocalSyncBadge.SYNCED }?.localSyncBadge
        if (syncBadge != null && syncBadge != LocalSyncBadge.SYNCED) {
            StatusTag(
                label = syncBadge.labelEs,
                tone = if (syncBadge == LocalSyncBadge.ERROR) StatusTone.INCIDENT else StatusTone.REVIEW,
                icon = if (syncBadge == LocalSyncBadge.ERROR) MatherramIcons.ErrorOutline else MatherramIcons.CloudUpload,
            )
        }
    }
}

@Composable
private fun TaskDetailDialog(
    task: TaskItem,
    currentUser: UserAccount,
    isAdmin: Boolean,
    isSaving: Boolean,
    allowLegibilityException: Boolean,
    onToggleLegibilityException: (Boolean) -> Unit,
    loadThumbnail: suspend (String, String?, String) -> File?,
    onDismiss: () -> Unit,
    onEditTask: () -> Unit,
    onCancelTask: () -> Unit,
    onDeleteTask: () -> Unit,
    onStartAssignment: (TaskAssignment) -> Unit,
    onPickGalleryPhoto: (TaskAssignment) -> Unit,
    onCaptureCameraPhoto: (TaskAssignment) -> Unit,
    onSubmitAssignment: (TaskAssignment, String) -> Unit,
    onReviewAssignment: (TaskAssignment, Boolean, String) -> Unit,
) {
    val ext = MatherramTheme.colors
    var reviewTarget by remember { mutableStateOf<Pair<TaskAssignment, Boolean>?>(null) }

    val reducedMotion = LocalReducedMotion.current
    var historyExpanded by remember(task.id) { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).widthIn(max = 520.dp),
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(task.title, style = MaterialTheme.typography.titleLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    StatusTag(label = task.priority.labelEs, tone = StatusTone.NEUTRAL)
                    if (task.requiresPhotoEvidence) {
                        StatusTag(label = "Evidencia requerida", tone = StatusTone.REVIEW)
                    }
                }
            }
        },
        text = {
            MatherramDialogEntrance {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 460.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                ) {
                if (task.description.isNotBlank()) {
                    Text(task.description, style = MaterialTheme.typography.bodyMedium)
                }
                if (!task.dueAtIso.isNullOrBlank()) {
                    Text(
                        text = "Vencimiento: ${formatShortIso(task.dueAtIso)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = ext.textSecondary,
                    )
                }
                if (task.status == TaskStatus.CANCELLED && !task.cancellationReason.isNullOrBlank()) {
                    Text(
                        text = "Cancelada: ${task.cancellationReason}",
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.statusIncident,
                    )
                }

                if (isAdmin) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                    ) {
                        if (task.status == TaskStatus.ACTIVE) {
                            OutlinedButton(
                                onClick = onEditTask,
                                modifier = Modifier.heightIn(min = 48.dp).testTag("task_edit_button"),
                            ) {
                                Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Editar")
                            }
                            OutlinedButton(
                                onClick = onCancelTask,
                                modifier = Modifier.heightIn(min = 48.dp).testTag("task_cancel_button"),
                            ) {
                                Icon(MatherramIcons.Cancel, contentDescription = null, modifier = Modifier.size(16.dp), tint = ext.statusReview)
                                Spacer(Modifier.width(4.dp))
                                Text("Cancelar", color = ext.statusReview)
                            }
                        }
                        OutlinedButton(
                            onClick = onDeleteTask,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("task_detail_delete_button"),
                        ) {
                            Icon(MatherramIcons.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp), tint = ext.statusIncident)
                            Spacer(Modifier.width(4.dp))
                            Text("Eliminar", color = ext.statusIncident)
                        }
                    }
                }

                HorizontalDivider(color = ext.divider)
                Text(
                    text = "Asignaciones (${task.completedCount}/${task.assignments.size} completadas)",
                    style = MaterialTheme.typography.titleSmall,
                )

                task.assignments.forEach { asg ->
                    val isMine = asg.assigneeUid == currentUser.uid
                    var employeeNote by remember(asg.id, asg.employeeComment) {
                        mutableStateOf(asg.employeeComment.orEmpty())
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateContentSize(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion))
                            .clip(MaterialTheme.shapes.small)
                            .background(ext.surfaceSubtle)
                            .border(1.dp, ext.divider, MaterialTheme.shapes.small)
                            .padding(MatherramSpacing.sm),
                        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = if (isMine) "${asg.assigneeName} (Tú)" else asg.assigneeName,
                                style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.weight(1f),
                            )
                            val (tone, icon) = assignmentStatusStyle(asg.status)
                            StatusTag(label = asg.status.labelEs, tone = tone, icon = icon)
                        }

                        if (!asg.reviewComment.isNullOrBlank()) {
                            Text(
                                text = "Revisión (${asg.reviewedByName ?: "Admin"}): ${asg.reviewComment}",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (asg.status == TaskAssignmentStatus.CORRECTION_REQUESTED) ext.statusIncident else ext.statusCorrect,
                            )
                        }
                        if (!asg.employeeComment.isNullOrBlank()) {
                            Text(
                                text = "Comentario empleado: ${asg.employeeComment}",
                                style = MaterialTheme.typography.bodySmall,
                                color = ext.textSecondary,
                            )
                        }
                        if (asg.localSyncBadge != LocalSyncBadge.SYNCED) {
                            Text(
                                text = "${asg.localSyncBadge.labelEs}${asg.localSyncError?.let { ": $it" } ?: ""}",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (asg.localSyncBadge == LocalSyncBadge.ERROR) ext.statusIncident else ext.statusReview,
                            )
                        }

                        if (asg.evidences.isNotEmpty()) {
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                            ) {
                                asg.evidences.forEach { ev ->
                                    TaskEvidenceThumb(ev = ev, loadThumbnail = loadThumbnail)
                                }
                            }
                        }

                        if (isMine && task.status == TaskStatus.ACTIVE && asg.status.isEditableByEmployee) {
                            if (asg.status == TaskAssignmentStatus.PENDING) {
                                MatherramPrimaryButton(
                                    text = "Marcar inicio",
                                    onClick = { onStartAssignment(asg) },
                                    loading = isSaving,
                                    accentStyle = false,
                                    modifier = Modifier.fillMaxWidth(),
                                    testTag = "task_start_button_${asg.id}",
                                )
                            }

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "Priorizar nitidez de etiquetas (hasta 600 KB)",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ext.textSecondary,
                                    modifier = Modifier.weight(1f),
                                )
                                Switch(
                                    checked = allowLegibilityException,
                                    onCheckedChange = onToggleLegibilityException,
                                    modifier = Modifier.minimumInteractiveComponentSize(),
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                            ) {
                                OutlinedButton(
                                    onClick = { onCaptureCameraPhoto(asg) },
                                    enabled = !isSaving,
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("task_camera_button"),
                                ) {
                                    Icon(MatherramIcons.CameraAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Cámara", maxLines = 1)
                                }
                                OutlinedButton(
                                    onClick = { onPickGalleryPhoto(asg) },
                                    enabled = !isSaving,
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("task_gallery_button"),
                                ) {
                                    Icon(MatherramIcons.PhotoLibrary, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Galería", maxLines = 1)
                                }
                            }

                            OutlinedTextField(
                                value = employeeNote,
                                onValueChange = { employeeNote = it },
                                label = { Text("Comentario de entrega") },
                                singleLine = false,
                                minLines = 2,
                                modifier = Modifier.fillMaxWidth().testTag("task_employee_comment_input"),
                            )

                            MatherramPrimaryButton(
                                text = "Enviar a revisión",
                                onClick = { onSubmitAssignment(asg, employeeNote) },
                                loading = isSaving,
                                icon = MatherramIcons.TaskAlt,
                                modifier = Modifier.fillMaxWidth(),
                                testTag = "task_submit_button_${asg.id}",
                            )
                        }

                        if (isAdmin && !isMine && task.status == TaskStatus.ACTIVE && asg.status == TaskAssignmentStatus.SUBMITTED) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                            ) {
                                MatherramPrimaryButton(
                                    text = "Aprobar",
                                    onClick = { reviewTarget = asg to true },
                                    loading = isSaving,
                                    icon = Icons.Default.Check,
                                    accentStyle = false,
                                    modifier = Modifier.weight(1f),
                                    testTag = "task_approve_button_${asg.id}",
                                )
                                OutlinedButton(
                                    onClick = { reviewTarget = asg to false },
                                    enabled = !isSaving,
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("task_reject_button_${asg.id}"),
                                ) {
                                    Text("Pedir corrección", color = ext.statusIncident, maxLines = 1)
                                }
                            }
                        } else if (isAdmin && isMine && asg.status == TaskAssignmentStatus.SUBMITTED) {
                            Text(
                                text = "No puedes aprobar tu propia entrega.",
                                style = MaterialTheme.typography.labelSmall,
                                color = ext.statusIncident,
                            )
                        }
                    }
                }

                if (task.events.isNotEmpty()) {
                    HorizontalDivider(color = ext.divider)
                    val chevronRotation by animateFloatAsState(
                        targetValue = if (historyExpanded) 180f else 0f,
                        animationSpec = MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion),
                        label = "history_chevron_rotation",
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(MaterialTheme.shapes.small)
                            .clickable { historyExpanded = !historyExpanded }
                            .padding(horizontal = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Historial (${task.events.size})", style = MaterialTheme.typography.titleSmall)
                        Icon(
                            imageVector = Icons.Default.KeyboardArrowDown,
                            contentDescription = if (historyExpanded) "Ocultar historial" else "Mostrar historial",
                            tint = ext.textSecondary,
                            modifier = Modifier.graphicsLayer { rotationZ = chevronRotation },
                        )
                    }
                    AnimatedVisibility(
                        visible = historyExpanded,
                        enter = expandVertically(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion)) +
                            fadeIn(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
                        exit = shrinkVertically(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)) +
                            fadeOut(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            task.events.take(10).forEach { ev ->
                                Text(
                                    text = "• ${ev.actorName}: ${ev.comment ?: ev.eventType} (${formatShortIso(ev.createdAtIso)})",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ext.textSecondary,
                                )
                            }
                        }
                    }
                }
            }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Cerrar") }
        },
    )

    reviewTarget?.let { (asg, approve) ->
        var reviewComment by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { reviewTarget = null },
            properties = DialogProperties(usePlatformDefaultWidth = false),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp).widthIn(max = 480.dp),
            title = { Text(if (approve) "Aprobar entrega" else "Solicitar corrección") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    Text(
                        text = "Empleado: ${asg.assigneeName}",
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.textSecondary,
                    )
                    OutlinedTextField(
                        value = reviewComment,
                        onValueChange = { reviewComment = it },
                        label = {
                            Text(if (approve) "Observación (opcional)" else "Motivo de corrección (obligatorio)")
                        },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth().testTag("task_review_comment_input"),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !isSaving && (approve || reviewComment.trim().length >= 4),
                    onClick = {
                        onReviewAssignment(asg, approve, reviewComment)
                        reviewTarget = null
                    },
                    modifier = Modifier.testTag("task_review_confirm_button"),
                ) {
                    Text(if (approve) "Aprobar" else "Enviar corrección")
                }
            },
            dismissButton = {
                TextButton(onClick = { reviewTarget = null }) { Text("Cancelar") }
            },
        )
    }
}

@Composable
private fun TaskEvidenceThumb(
    ev: TaskEvidence,
    loadThumbnail: suspend (String, String?, String) -> File?,
) {
    val thumbFile by produceState<File?>(initialValue = null, ev.storagePath, ev.localPendingPath) {
        value = loadThumbnail(ev.storagePath, ev.localPendingPath, ev.sha256Hash)
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .width(84.dp)
            .clip(RoundedCornerShape(8.dp))
            .border(1.dp, MatherramTheme.colors.divider, RoundedCornerShape(8.dp))
            .padding(4.dp),
    ) {
        val file = thumbFile
        if (file != null && file.exists()) {
            Image(
                painter = rememberAsyncImagePainter(file),
                contentDescription = ev.caption ?: "Evidencia fotográfica",
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(68.dp).clip(RoundedCornerShape(6.dp)),
            )
        } else {
            Box(Modifier.size(68.dp), contentAlignment = Alignment.Center) {
                Icon(MatherramIcons.Image, contentDescription = "Cargando miniatura", tint = MatherramTheme.colors.textTertiary)
            }
        }
        Text(
            text = "${(ev.compressedBytes / 1024L).coerceAtLeast(1L)} KB",
            style = MaterialTheme.typography.labelSmall,
            color = MatherramTheme.colors.textTertiary,
            maxLines = 1,
        )
    }
}

@Composable
private fun TaskEditorDialog(
    title: String,
    initialTask: TaskItem?,
    staffMembers: List<UserAccount>,
    isSaving: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (
        title: String,
        description: String,
        priority: TaskPriority,
        requiresPhoto: Boolean,
        dueIso: String?,
        assigneeUids: List<String>,
        auditReason: String,
    ) -> Unit,
) {
    var taskTitle by remember { mutableStateOf(initialTask?.title.orEmpty()) }
    var taskDesc by remember { mutableStateOf(initialTask?.description.orEmpty()) }
    var priority by remember { mutableStateOf(initialTask?.priority ?: TaskPriority.NORMAL) }
    var requiresPhoto by remember { mutableStateOf(initialTask?.requiresPhotoEvidence ?: true) }
    var duePreset by remember {
        mutableStateOf(
            if (initialTask?.dueAtIso.isNullOrBlank()) "NONE" else "KEEP",
        )
    }
    var selectedUids by remember {
        mutableStateOf(
            initialTask?.assignments?.map { it.assigneeUid }?.toSet() ?: emptySet(),
        )
    }
    var auditReason by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).widthIn(max = 520.dp),
        title = { Text(title) },
        text = {
            MatherramDialogEntrance {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 440.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                ) {
                    OutlinedTextField(
                        value = taskTitle,
                        onValueChange = { taskTitle = it },
                        label = { Text("Título de la tarea") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("task_editor_title_input"),
                    )
                    OutlinedTextField(
                        value = taskDesc,
                        onValueChange = { taskDesc = it },
                        label = { Text("Instrucciones / descripción") },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth().testTag("task_editor_desc_input"),
                    )
                    Text("Prioridad", style = MaterialTheme.typography.labelMedium)
                    Row(modifier = Modifier.horizontalScroll(rememberScrollState())) {
                        FilterChipBar(
                            options = TaskPriority.entries.map { it.name to it.labelEs },
                            selectedKey = priority.name,
                            onSelect = { key -> priority = TaskPriority.fromRaw(key) },
                        )
                    }
                    Text("Vencimiento", style = MaterialTheme.typography.labelMedium)
                    Row(modifier = Modifier.horizontalScroll(rememberScrollState())) {
                        val dueOpts = buildList {
                            if (initialTask?.dueAtIso != null) add("KEEP" to "Mantener actual")
                            add("NONE" to "Sin límite")
                            add("TODAY" to "Hoy 18:00")
                            add("TOMORROW" to "Mañana 18:00")
                            add("DAYS3" to "En 3 días")
                        }
                        FilterChipBar(
                            options = dueOpts,
                            selectedKey = duePreset,
                            onSelect = { duePreset = it },
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Requiere evidencia fotográfica", style = MaterialTheme.typography.bodyMedium)
                        Switch(
                            checked = requiresPhoto,
                            onCheckedChange = { requiresPhoto = it },
                            modifier = Modifier.minimumInteractiveComponentSize(),
                        )
                    }

                    Text("Asignar a empleados (${selectedUids.size})", style = MaterialTheme.typography.labelMedium)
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
                            Text(
                                text = "${member.displayName} (${member.roleEnum.labelEs})",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }

                    if (initialTask != null) {
                        OutlinedTextField(
                            value = auditReason,
                            onValueChange = { auditReason = it },
                            label = { Text("Motivo de modificación (auditoría)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("task_editor_reason_input"),
                        )
                    }
                }
            }
        },
        confirmButton = {
            val valid = taskTitle.trim().length >= 3 &&
                selectedUids.isNotEmpty() &&
                (initialTask == null || auditReason.trim().length >= 4) &&
                !isSaving
            TextButton(
                enabled = valid,
                onClick = {
                    val resolvedDue = when (duePreset) {
                        "KEEP" -> initialTask?.dueAtIso
                        "TODAY" -> buildDueIsoOffsetDays(0)
                        "TOMORROW" -> buildDueIsoOffsetDays(1)
                        "DAYS3" -> buildDueIsoOffsetDays(3)
                        else -> null
                    }
                    onConfirm(
                        taskTitle,
                        taskDesc,
                        priority,
                        requiresPhoto,
                        resolvedDue,
                        selectedUids.toList(),
                        auditReason,
                    )
                },
                modifier = Modifier.testTag("task_editor_save_button"),
            ) {
                Text(if (initialTask == null) "Crear tarea" else "Guardar cambios")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        },
    )
}

private fun assignmentStatusStyle(status: TaskAssignmentStatus): Pair<StatusTone, androidx.compose.ui.graphics.vector.ImageVector?> =
    when (status) {
        TaskAssignmentStatus.PENDING -> StatusTone.PENDING to MatherramIcons.HourglassTop
        TaskAssignmentStatus.IN_PROGRESS -> StatusTone.REVIEW to MatherramIcons.Schedule
        TaskAssignmentStatus.SUBMITTED -> StatusTone.REVIEW to MatherramIcons.CloudDone
        TaskAssignmentStatus.CORRECTION_REQUESTED -> StatusTone.INCIDENT to MatherramIcons.ErrorOutline
        TaskAssignmentStatus.APPROVED -> StatusTone.CORRECT to MatherramIcons.TaskAlt
        TaskAssignmentStatus.CANCELLED -> StatusTone.NEUTRAL to MatherramIcons.Cancel
    }

private fun buildDueIsoOffsetDays(days: Int): String {
    val cal = Calendar.getInstance().apply {
        add(Calendar.DAY_OF_YEAR, days)
        set(Calendar.HOUR_OF_DAY, 18)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
    }
    return SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(cal.time)
}

private fun isDuePast(dueAtIso: String?): Boolean {
    if (dueAtIso.isNullOrBlank()) return false
    val parsed = parseIsoTimestampMs(dueAtIso) ?: return false
    return parsed < System.currentTimeMillis()
}

private fun formatShortIso(iso: String): String {
    if (iso.isBlank()) return ""
    val ms = parseIsoTimestampMs(iso) ?: return iso.take(16).replace('T', ' ')
    return SimpleDateFormat("dd/MM/yy HH:mm", Locale.getDefault()).format(Date(ms))
}

private fun parseIsoTimestampMs(iso: String): Long? {
    val clean = iso.trim()
    val patterns = listOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
        "yyyy-MM-dd'T'HH:mm:ss",
    )
    for (p in patterns) {
        val parsed = runCatching {
            SimpleDateFormat(p, Locale.US).parse(clean)?.time
        }.getOrNull()
        if (parsed != null) return parsed
    }
    return null
}
