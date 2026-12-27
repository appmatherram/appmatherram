package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.domain.model.Incident
import com.example.domain.model.IncidentStatus
import com.example.domain.model.InternalInboxBadges
import com.example.domain.model.Invoice
import com.example.domain.model.InvoiceStatus
import com.example.domain.model.LocalCountDraft
import com.example.domain.model.NotificationItem
import com.example.domain.model.ReceptionCalculator
import com.example.domain.model.UserAccount
import com.example.ui.components.ConnectivityBanner
import com.example.ui.components.EmptyStateBlock
import com.example.ui.components.ErrorStateBlock
import com.example.ui.components.HairlineSection
import com.example.ui.components.MatherramDialogEntrance
import com.example.ui.components.MatherramHeaderBanner
import com.example.ui.components.MatherramOperationConfirmBanner
import com.example.ui.components.MatherramPrimaryButton
import com.example.ui.components.MatherramSkeletonList
import com.example.ui.components.OperationalProgressBar
import com.example.ui.components.SectionHeader
import com.example.ui.components.StatusTag
import com.example.ui.components.StatusTone
import com.example.ui.theme.LocalReducedMotion
import com.example.ui.theme.MatherramIcons
import com.example.ui.theme.MatherramMotion
import com.example.ui.theme.MatherramSpacing
import com.example.ui.theme.MatherramTheme
import com.example.ui.theme.matherramPressScale
import com.example.ui.viewmodel.UiState
import kotlinx.coroutines.delay

/**
 * Inicio operativo MATHERRAM:
 * Enfocado en métricas claras, accesos directos únicos (sin duplicar la barra inferior)
 * y facturas que requieren atención inmediata.
 */
@Composable
fun HomeScreen(
    account: UserAccount,
    invoicesState: UiState<List<Invoice>>,
    incidents: List<Incident>,
    notifications: List<NotificationItem>,
    unreadNotificationCount: Int,
    pendingDrafts: List<LocalCountDraft>,
    activeInvoiceId: String?,
    isOnline: Boolean,
    isQuotaExhausted: Boolean = false,
    onOpenInvoice: (String) -> Unit,
    @Suppress("UNUSED_PARAMETER") onOpenScanner: () -> Unit,
    onOpenPdfImport: () -> Unit,
    onOpenCatalog: () -> Unit,
    onOpenLocateMerchandise: () -> Unit,
    onOpenReports: () -> Unit,
    onOpenReceptions: () -> Unit,
    @Suppress("UNUSED_PARAMETER") onOpenTeam: () -> Unit,
    onMarkNotificationRead: (String) -> Unit,
    onSyncPendingDraft: (LocalCountDraft) -> Unit,
    onRetryInvoices: () -> Unit,
    inboxBadges: InternalInboxBadges = InternalInboxBadges(),
    onOpenTasks: () -> Unit = {},
    onOpenAnnouncements: () -> Unit = {},
    onRefreshInbox: (() -> Unit)? = null,
    pendingSyncOpsCount: Int = 0,
    onTriggerSyncNow: () -> Unit = {},
) {
    val ext = MatherramTheme.colors
    val reducedMotion = LocalReducedMotion.current
    val role = account.roleEnum
    var showNotificationsDialog by remember { mutableStateOf(false) }
    var syncConfirmBanner by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(syncConfirmBanner) {
        if (syncConfirmBanner != null) {
            delay(2500L)
            syncConfirmBanner = null
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        MatherramHeaderBanner(
            subtitle = "${account.displayName.ifBlank { "@${account.username}" }} · ${role.labelEs}",
            actions = {
                if (onRefreshInbox != null) {
                    IconButton(
                        onClick = {
                            onRefreshInbox()
                            syncConfirmBanner = "Sincronización solicitada"
                        },
                        modifier = Modifier.testTag("home_sync_inbox_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Sincronizar pendientes",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
                IconButton(
                    onClick = { showNotificationsDialog = true },
                    modifier = Modifier.testTag("home_notifications_button"),
                ) {
                    BadgedBox(
                        badge = {
                            if (unreadNotificationCount > 0) {
                                Badge(containerColor = ext.brandRed, contentColor = Color.White) {
                                    Text(
                                        text = if (unreadNotificationCount > 9) "9+" else "$unreadNotificationCount",
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                            }
                        },
                    ) {
                        Icon(
                            imageVector = if (unreadNotificationCount > 0) MatherramIcons.NotificationsActive else Icons.Default.Notifications,
                            contentDescription = "Avisos",
                            tint = if (unreadNotificationCount > 0) ext.brandRed else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            },
        )
        ConnectivityBanner(isOnline = isOnline)
        MatherramOperationConfirmBanner(
            message = syncConfirmBanner,
            onDismiss = { syncConfirmBanner = null },
            testTag = "home_sync_confirm_banner",
        )

        AnimatedVisibility(
            visible = isOnline && isQuotaExhausted,
            enter = expandVertically(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion, MatherramMotion.EaseEnter)) +
                fadeIn(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
            exit = shrinkVertically(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion, MatherramMotion.EaseExit)) +
                fadeOut(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ext.statusReviewSurface)
                    .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
            ) {
                Icon(
                    imageVector = MatherramIcons.WarningAmber,
                    contentDescription = null,
                    tint = ext.statusReview,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = "Límite diario de servidor alcanzado. Tus conteos se guardan localmente.",
                    style = MaterialTheme.typography.bodySmall,
                    color = ext.statusReview,
                )
            }
        }

        val totalPendingUploads = pendingSyncOpsCount + pendingDrafts.size
        AnimatedVisibility(
            visible = totalPendingUploads > 0,
            enter = expandVertically(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion, MatherramMotion.EaseEnter)) +
                fadeIn(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
            exit = shrinkVertically(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion, MatherramMotion.EaseExit)) +
                fadeOut(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
        ) {
            val firstDraft = pendingDrafts.firstOrNull()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ext.statusReviewSurface)
                    .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
            ) {
                Icon(
                    imageVector = MatherramIcons.CloudUpload,
                    contentDescription = null,
                    tint = ext.statusReview,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = "$totalPendingUploads registro(s) pendiente(s) de sincronizar",
                    style = MaterialTheme.typography.labelLarge,
                    color = ext.statusReview,
                    modifier = Modifier.weight(1f),
                )
                if (isOnline) {
                    TextButton(onClick = {
                        if (firstDraft != null) {
                            onSyncPendingDraft(firstDraft)
                        } else {
                            onTriggerSyncNow()
                        }
                        syncConfirmBanner = "Sincronizando pendientes…"
                    }) {
                        Text("Subir ahora", color = ext.brandRedText)
                    }
                }
            }
        }

        val inboxBannerParts = remember(inboxBadges, role) {
            buildList {
                if (role.canManageEmployees() && inboxBadges.reviewTasks > 0) {
                    add("${inboxBadges.reviewTasks} entrega(s) por revisar")
                }
                if (inboxBadges.pendingTasks > 0) {
                    add("${inboxBadges.pendingTasks} tarea(s) pendiente(s)")
                }
                if (inboxBadges.unreadAnnouncements > 0) {
                    add("${inboxBadges.unreadAnnouncements} comunicado(s) nuevo(s)")
                } else if (inboxBadges.pendingConfirmAnnouncements > 0) {
                    add("${inboxBadges.pendingConfirmAnnouncements} comunicado(s) por confirmar")
                }
            }
        }
        val showAnnouncementBannerCta = inboxBadges.unreadAnnouncements > 0 || inboxBadges.pendingConfirmAnnouncements > 0
        AnimatedVisibility(
            visible = inboxBannerParts.isNotEmpty(),
            enter = expandVertically(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion, MatherramMotion.EaseEnter)) +
                fadeIn(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
            exit = shrinkVertically(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion, MatherramMotion.EaseExit)) +
                fadeOut(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ext.brandRedTint.copy(alpha = 0.65f))
                    .clickable {
                        if (showAnnouncementBannerCta && inboxBadges.pendingTasks == 0 && inboxBadges.reviewTasks == 0) {
                            onOpenAnnouncements()
                        } else {
                            onOpenTasks()
                        }
                    }
                    .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.xs)
                    .testTag("home_inbox_banner"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
            ) {
                Icon(
                    imageVector = MatherramIcons.Assignment,
                    contentDescription = null,
                    tint = ext.brandRed,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = inboxBannerParts.joinToString(" · "),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (showAnnouncementBannerCta) {
                    TextButton(onClick = onOpenAnnouncements) {
                        Text("Comunicados", color = ext.brandRedText)
                    }
                } else {
                    TextButton(onClick = onOpenTasks) {
                        Text("Ver", color = ext.brandRedText)
                    }
                }
            }
        }

        when (invoicesState) {
            UiState.Loading -> {
                MatherramSkeletonList(
                    count = 4,
                    modifier = Modifier.fillMaxSize(),
                    testTag = "home_skeleton_list",
                )
            }
            is UiState.Error -> {
                ErrorStateBlock(message = invoicesState.message, onRetry = onRetryInvoices)
            }
            is UiState.Success -> {
                val invoices = invoicesState.data
                val pendingValidation = invoices.filter { it.statusEnum == InvoiceStatus.PENDING_VALIDATION }
                val pendingReception = invoices.filter { it.statusEnum == InvoiceStatus.PENDING_RECEPTION }
                val inProgress = invoices.filter { it.statusEnum == InvoiceStatus.IN_PROGRESS }
                val pendingClosure = invoices.filter { it.statusEnum == InvoiceStatus.PENDING_CLOSURE }
                val openIncidents = incidents.filter { it.statusEnum == IncidentStatus.OPEN }

                val resumableInvoice = invoices.firstOrNull { it.id == activeInvoiceId && it.statusEnum.isOpenForCounting() }
                    ?: inProgress.firstOrNull()
                    ?: pendingReception.firstOrNull()

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = MatherramSpacing.md, bottom = MatherramSpacing.xl),
                    verticalArrangement = Arrangement.spacedBy(MatherramSpacing.md),
                ) {
                    // 1. Resumen operativo en tarjeta limpia
                    item {
                        HairlineSection {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = MatherramSpacing.sm),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                HomeMetricTile(
                                    label = "Pendientes",
                                    value = "${pendingReception.size}",
                                    onClick = onOpenReceptions,
                                    modifier = Modifier.weight(1f),
                                )
                                HomeVerticalDivider()
                                HomeMetricTile(
                                    label = "En curso",
                                    value = "${inProgress.size}",
                                    warningHighlight = inProgress.isNotEmpty(),
                                    onClick = onOpenReceptions,
                                    modifier = Modifier.weight(1f),
                                )
                                HomeVerticalDivider()
                                HomeMetricTile(
                                    label = "Por cerrar",
                                    value = "${pendingClosure.size}",
                                    onClick = onOpenReceptions,
                                    modifier = Modifier.weight(1f),
                                )
                                HomeVerticalDivider()
                                HomeMetricTile(
                                    label = "Incidencias",
                                    value = "${openIncidents.size}",
                                    alertHighlight = openIncidents.isNotEmpty(),
                                    onClick = onOpenReports,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }

                    // 2. Acciones rápidas únicas (no repetidas de la barra inferior)
                    item {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = MatherramSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                        ) {
                            if (role.canImportInvoices()) {
                                MatherramPrimaryButton(
                                    text = "Cargar factura",
                                    onClick = onOpenPdfImport,
                                    icon = MatherramIcons.UploadFile,
                                    accentStyle = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    testTag = "home_import_pdf_button",
                                )
                            } else if (resumableInvoice != null) {
                                MatherramPrimaryButton(
                                    text = "Continuar folio ${resumableInvoice.folio}",
                                    onClick = { onOpenInvoice(resumableInvoice.id) },
                                    icon = Icons.AutoMirrored.Filled.ArrowForward,
                                    accentStyle = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    testTag = "home_continue_reception_button",
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                            ) {
                                QuickActionTile(
                                    title = "Catálogo",
                                    subtitle = "Códigos y productos",
                                    icon = MatherramIcons.Inventory2,
                                    onClick = onOpenCatalog,
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("home_catalog_button"),
                                )
                                QuickActionTile(
                                    title = "Localizar",
                                    subtitle = "Bodegas M1–M1000",
                                    icon = Icons.Default.Place,
                                    onClick = onOpenLocateMerchandise,
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("home_locate_button"),
                                )
                            }

                            val tasksBadge = if (role.canManageEmployees()) {
                                inboxBadges.reviewTasks + inboxBadges.pendingTasks
                            } else {
                                inboxBadges.pendingTasks
                            }
                            val tasksSubtitle = when {
                                role.canManageEmployees() && inboxBadges.reviewTasks > 0 ->
                                    "${inboxBadges.reviewTasks} entrega(s) por revisar"
                                inboxBadges.pendingTasks > 0 ->
                                    "${inboxBadges.pendingTasks} pendiente(s)"
                                else -> "Asignaciones y evidencias"
                            }
                            val announcementsBadge = if (inboxBadges.unreadAnnouncements > 0) {
                                inboxBadges.unreadAnnouncements
                            } else {
                                inboxBadges.pendingConfirmAnnouncements
                            }
                            val announcementsSubtitle = when {
                                inboxBadges.unreadAnnouncements > 0 ->
                                    "${inboxBadges.unreadAnnouncements} sin leer"
                                inboxBadges.pendingConfirmAnnouncements > 0 ->
                                    "${inboxBadges.pendingConfirmAnnouncements} por confirmar"
                                else -> "Avisos internos"
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                            ) {
                                QuickActionTile(
                                    title = "Tareas",
                                    subtitle = tasksSubtitle,
                                    icon = MatherramIcons.Assignment,
                                    badgeCount = tasksBadge,
                                    onClick = onOpenTasks,
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("home_tasks_button"),
                                )
                                QuickActionTile(
                                    title = "Comunicados",
                                    subtitle = announcementsSubtitle,
                                    icon = MatherramIcons.Campaign,
                                    badgeCount = announcementsBadge,
                                    onClick = onOpenAnnouncements,
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("home_announcements_button"),
                                )
                            }
                        }
                    }

                    // 3. Cola prioritaria para Supervisor / Administrador
                    if (role.canValidateInvoices() && (pendingValidation.isNotEmpty() || pendingClosure.isNotEmpty())) {
                        val attnList = pendingValidation + pendingClosure
                        item {
                            SectionHeader(
                                title = "Requieren autorización",
                                trailingText = "${attnList.size}",
                            )
                        }
                        items(attnList, key = { "attn_${it.id}" }) { inv ->
                            OperationalInvoiceRow(
                                invoice = inv,
                                onClick = { onOpenInvoice(inv.id) },
                            )
                        }
                    }

                    // 4. Recepciones en curso o por recibir
                    val activeList = (inProgress + pendingReception).take(8)
                    item {
                        SectionHeader(
                            title = "Recepciones abiertas",
                            trailingText = if (activeList.isNotEmpty()) "${activeList.size}" else null,
                        )
                    }

                    if (activeList.isEmpty()) {
                        item {
                            HairlineSection {
                                EmptyStateBlock(
                                    title = "Todo al día",
                                    description = if (role.canImportInvoices()) {
                                        "Usa \"Cargar factura\" para iniciar una nueva recepción."
                                    } else {
                                        "No hay facturas pendientes asignadas por ahora."
                                    },
                                )
                            }
                        }
                    } else {
                        items(activeList, key = { "act_${it.id}" }) { inv ->
                            OperationalInvoiceRow(
                                invoice = inv,
                                onClick = { onOpenInvoice(inv.id) },
                            )
                        }
                    }

                    // 5. Incidencias abiertas (resumen directo)
                    if (openIncidents.isNotEmpty()) {
                        item {
                            SectionHeader(
                                title = "Incidencias abiertas",
                                trailingText = "${openIncidents.size}",
                            )
                        }
                        items(openIncidents.take(4), key = { "inc_${it.id}" }) { inc ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = MatherramSpacing.md)
                                    .clip(MaterialTheme.shapes.medium)
                                    .background(MaterialTheme.colorScheme.surface)
                                    .border(1.dp, ext.divider, MaterialTheme.shapes.medium)
                                    .clickable { onOpenReports() }
                                    .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.sm),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                            ) {
                                Icon(
                                    imageVector = MatherramIcons.WarningAmber,
                                    contentDescription = null,
                                    tint = ext.statusIncident,
                                    modifier = Modifier.size(18.dp),
                                )
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = inc.invoiceFolio,
                                            style = MatherramTheme.opTypography.folio,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        StatusTag(
                                            label = inc.typeEnum.labelEs,
                                            tone = StatusTone.INCIDENT,
                                        )
                                    }
                                    Text(
                                        text = "${inc.productCode} · ${inc.reason}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = ext.textSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                    contentDescription = null,
                                    tint = ext.textTertiary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showNotificationsDialog) {
        AlertDialog(
            onDismissRequest = { showNotificationsDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = {
                Text(
                    text = "Avisos",
                    style = MaterialTheme.typography.titleLarge,
                )
            },
            text = {
                MatherramDialogEntrance {
                    if (notifications.isEmpty()) {
                        Text(
                            text = "Sin avisos recientes.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = ext.textSecondary,
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(320.dp),
                            verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                        ) {
                            items(notifications, key = { it.id }) { notif ->
                                val unread = account.userId !in notif.readByUids
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(MaterialTheme.shapes.small)
                                        .background(if (unread) ext.brandRedTint.copy(alpha = 0.6f) else ext.surfaceSubtle)
                                        .clickable { if (unread) onMarkNotificationRead(notif.id) }
                                        .padding(MatherramSpacing.sm)
                                        .testTag("notification_row_${notif.id}"),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = notif.title.ifBlank { notif.typeEnum.labelEs },
                                            style = MaterialTheme.typography.titleSmall,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (unread) {
                                            StatusTag(label = "Nuevo", tone = StatusTone.INCIDENT)
                                        }
                                    }
                                    Text(
                                        text = notif.body,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = ext.textSecondary,
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                if (notifications.any { account.userId !in it.readByUids }) {
                    TextButton(
                        onClick = {
                            notifications
                                .filter { account.userId !in it.readByUids }
                                .forEach { onMarkNotificationRead(it.id) }
                            showNotificationsDialog = false
                        },
                    ) {
                        Text("Marcar leídos", color = ext.brandRed)
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { showNotificationsDialog = false }) {
                    Text("Cerrar")
                }
            },
        )
    }
}

@Composable
private fun QuickActionTile(
    title: String,
    subtitle: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    badgeCount: Int = 0,
) {
    val ext = MatherramTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .matherramPressScale(interactionSource)
            .heightIn(min = 56.dp)
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, ext.divider, MaterialTheme.shapes.medium)
            .clickable(interactionSource = interactionSource, indication = androidx.compose.foundation.LocalIndication.current, onClick = onClick)
            .padding(horizontal = MatherramSpacing.sm, vertical = MatherramSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
    ) {
        BadgedBox(
            badge = {
                if (badgeCount > 0) {
                    Badge(containerColor = ext.brandRed, contentColor = Color.White) {
                        Text(
                            text = if (badgeCount > 99) "99+" else "$badgeCount",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            },
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(ext.brandRedTint),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = ext.brandRed,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = if (badgeCount > 0) ext.brandRed else ext.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun HomeMetricTile(
    label: String,
    value: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    warningHighlight: Boolean = false,
    alertHighlight: Boolean = false,
) {
    val ext = MatherramTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val valueColor = when {
        alertHighlight -> ext.statusIncident
        warningHighlight -> ext.statusReview
        else -> MaterialTheme.colorScheme.onSurface
    }
    Column(
        modifier = modifier
            .matherramPressScale(interactionSource)
            .clickable(interactionSource = interactionSource, indication = androidx.compose.foundation.LocalIndication.current, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = value,
            style = MatherramTheme.opTypography.metricValue,
            color = valueColor,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = ext.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun HomeVerticalDivider() {
    Box(
        modifier = Modifier
            .size(width = 1.dp, height = 28.dp)
            .background(MatherramTheme.colors.divider),
    )
}

@Composable
fun OperationalInvoiceRow(
    invoice: Invoice,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onDeleteClick: (() -> Unit)? = null,
    isDeleting: Boolean = false,
    deletionStatusLabel: String? = null,
) {
    val ext = MatherramTheme.colors
    val (tone, statusIcon) = invoiceStatusStyle(invoice.statusEnum)
    val progressFraction = if (invoice.totalCodes > 0L) {
        invoice.reviewedCodes.toFloat() / invoice.totalCodes.toFloat()
    } else 0f

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = MatherramSpacing.md)
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, ext.divider, MaterialTheme.shapes.medium)
            .clickable(onClick = onClick)
            .padding(MatherramSpacing.md)
            .testTag("invoice_row_${invoice.id}"),
        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = invoice.folio,
                    style = MatherramTheme.opTypography.folio,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "· ${invoice.invoiceDate}",
                    style = MaterialTheme.typography.bodySmall,
                    color = ext.textSecondary,
                    maxLines = 1,
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                StatusTag(
                    label = invoice.statusEnum.labelEs,
                    tone = tone,
                    icon = statusIcon,
                )
                if (isDeleting || !deletionStatusLabel.isNullOrBlank()) {
                    StatusTag(
                        label = deletionStatusLabel ?: "Eliminando…",
                        tone = StatusTone.INCIDENT,
                    )
                } else if (onDeleteClick != null) {
                    IconButton(
                        onClick = onDeleteClick,
                        modifier = Modifier.testTag("delete_invoice_button_${invoice.id}"),
                    ) {
                        Icon(
                            imageVector = MatherramIcons.DeleteOutline,
                            contentDescription = "Eliminar recepción",
                            tint = ext.statusIncident,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }

        Text(
            text = invoice.supplierName,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )

        OperationalProgressBar(
            progress = progressFraction,
            barColor = when {
                invoice.discrepancyCodes > 0L && invoice.pendingCodes == 0L -> ext.statusIncident
                invoice.pendingCodes == 0L && invoice.totalCodes > 0L -> ext.statusCorrect
                else -> ext.brandRed
            },
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "${ReceptionCalculator.formatPercent(invoice.reviewProgressPercent)} · ${invoice.reviewedCodes}/${invoice.totalCodes} cód. (${invoice.totalExpectedPieces} pzas)",
                style = MaterialTheme.typography.bodySmall,
                color = ext.textSecondary,
            )
            if (invoice.discrepancyCodes > 0L) {
                Text(
                    text = "${invoice.discrepancyCodes} dif.",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = ext.statusIncident,
                )
            } else if (invoice.reviewedCodes > 0L) {
                Text(
                    text = "Exact. ${ReceptionCalculator.formatPercent(invoice.accuracyPercent)}",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = ext.statusCorrect,
                )
            }
        }

        if (invoice.participantNames.isNotEmpty()) {
            Text(
                text = invoice.participantNames.joinToString(", "),
                style = MaterialTheme.typography.labelSmall,
                color = ext.textTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

fun invoiceStatusStyle(status: InvoiceStatus) = when (status) {
    InvoiceStatus.PENDING_VALIDATION -> StatusTone.REVIEW to MatherramIcons.WarningAmber
    InvoiceStatus.PENDING_RECEPTION -> StatusTone.PENDING to null
    InvoiceStatus.IN_PROGRESS -> StatusTone.REVIEW to null
    InvoiceStatus.PENDING_CLOSURE -> StatusTone.CORRECT to Icons.Default.CheckCircle
    InvoiceStatus.CLOSED_CLEAN -> StatusTone.CORRECT to Icons.Default.CheckCircle
    InvoiceStatus.CLOSED_WITH_INCIDENTS -> StatusTone.INCIDENT to MatherramIcons.WarningAmber
    InvoiceStatus.CANCELLED -> StatusTone.NEUTRAL to null
}
