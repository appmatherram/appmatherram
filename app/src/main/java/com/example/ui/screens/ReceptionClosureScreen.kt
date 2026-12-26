package com.example.ui.screens

import com.example.ui.theme.MatherramIcons
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.domain.model.BlockingDeviceHeartbeat
import com.example.domain.model.InvoiceItem
import com.example.domain.model.InvoiceStatus
import com.example.domain.model.ItemCountStatus
import com.example.domain.model.ReceptionCalculator
import com.example.domain.model.ReceptionMovement
import com.example.domain.model.UserAccount
import com.example.domain.model.UserRole
import com.example.security.sanitizeTechnicalErrorText
import com.example.ui.components.ConnectivityBanner
import com.example.ui.components.EmptyStateBlock
import com.example.ui.components.HairlineSection
import com.example.ui.components.MatherramIndeterminateProgressBar
import com.example.ui.components.MatherramPrimaryButton
import com.example.ui.components.MatherramSecondaryButton
import com.example.ui.components.MatherramTextField
import com.example.ui.components.MatherramTopBar
import com.example.ui.components.MatherramWordmark
import com.example.ui.components.OperationalProgressBar
import com.example.ui.components.SectionHeader
import com.example.ui.components.StatusTag
import com.example.ui.components.StatusTone
import com.example.ui.theme.LocalReducedMotion
import com.example.ui.theme.MatherramMotion
import com.example.ui.theme.MatherramSpacing
import com.example.ui.theme.MatherramTheme
import com.example.ui.viewmodel.MainViewModel
import com.example.ui.viewmodel.UiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ReceptionClosureScreen(
    invoiceId: String,
    account: UserAccount,
    viewModel: MainViewModel,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ext = MatherramTheme.colors
    val isOnline by viewModel.isOnline.collectAsStateWithLifecycle()
    val invoice by viewModel.activeInvoice.collectAsStateWithLifecycle()
    val itemsState by viewModel.activeInvoiceItems.collectAsStateWithLifecycle()
    val movements by viewModel.activeInvoiceMovements.collectAsStateWithLifecycle()
    val participants by viewModel.activeInvoiceParticipants.collectAsStateWithLifecycle()
    val locks by viewModel.activeInvoiceLocks.collectAsStateWithLifecycle()
    val lots by viewModel.activeInvoiceLots.collectAsStateWithLifecycle()
    val incidents by viewModel.incidents.collectAsStateWithLifecycle()
    val pendingDrafts by viewModel.pendingDrafts.collectAsStateWithLifecycle()
    val pendingOfflineSyncCount by viewModel.pendingSyncOpsForActiveInvoice.collectAsStateWithLifecycle()
    val conflictOfflineSyncCount by viewModel.conflictSyncOpsForActiveInvoice.collectAsStateWithLifecycle()
    val backendCapabilities by viewModel.backendCapabilities.collectAsStateWithLifecycle()
    val pendingDeletionOps by viewModel.pendingDeletionOps.collectAsStateWithLifecycle()
    val serverPendingDriveDeletions by viewModel.serverPendingDriveDeletions.collectAsStateWithLifecycle()
    val deletingInvoiceIds by viewModel.deletingInvoiceIds.collectAsStateWithLifecycle()
    val isRetryingDeletions by viewModel.isRetryingDeletions.collectAsStateWithLifecycle()
    val lastDeletionError by viewModel.lastDeletionError.collectAsStateWithLifecycle()
    val blockingDeviceHeartbeats by viewModel.blockingDeviceHeartbeats.collectAsStateWithLifecycle()

    LaunchedEffect(invoiceId) {
        viewModel.selectActiveInvoice(invoiceId)
        viewModel.loadOpenIncidentsSummaryIfNeeded()
        viewModel.refreshPendingServerDriveDeletions()
        viewModel.refreshBlockingDeviceHeartbeats(invoiceId)
    }

    val currentInvoice = invoice
    val isClosed = currentInvoice?.statusEnum == InvoiceStatus.CLOSED_CLEAN ||
        currentInvoice?.statusEnum == InvoiceStatus.CLOSED_WITH_INCIDENTS

    val items = remember(itemsState) { (itemsState as? UiState.Success)?.data.orEmpty() }
    val totals = remember(items, movements, isClosed) {
        ReceptionCalculator.computeInvoiceTotals(items, movements, invoiceIsClosed = isClosed)
    }
    val contributions = remember(items, movements) {
        ReceptionCalculator.computeEmployeeContributions(items, movements)
    }
    val warehouseTotals = remember(movements) {
        val map = sortedMapOf<String, Long>(compareBy { it.removePrefix("M").toIntOrNull() ?: Int.MAX_VALUE })
        movements.filter { it.status != "SUPERSEDED" }.forEach { mv ->
            mv.allocations.forEach { alloc ->
                if (alloc.warehouseId.isNotBlank() && alloc.quantity > 0L) {
                    map[alloc.warehouseId] = (map[alloc.warehouseId] ?: 0L) + alloc.quantity
                }
            }
        }
        map.toMap()
    }
    val activeLocksCount = remember(locks) { locks.count { it.isEffectivelyActive() } }
    val activeLotsCount = remember(lots) { lots.count { it.status == "IN_PROCESS" } }
    val draftsForInvoice = remember(pendingDrafts, invoiceId) { pendingDrafts.filter { it.invoiceId == invoiceId } }
    val pendingUploadsForInvoice = remember(draftsForInvoice) { draftsForInvoice.count { it.pendingUpload } }
    val openCorrectionRequestsCount = remember(incidents, invoiceId) {
        incidents.count {
            it.invoiceId == invoiceId &&
                it.typeEnum == com.example.domain.model.IncidentType.CORRECTION_REQUEST &&
                it.statusEnum == com.example.domain.model.IncidentStatus.OPEN
        }
    }
    val movementsMissingEvidenceCount = remember(movements) {
        movements.count { mv ->
            mv.status != "SUPERSEDED" &&
                mv.recordType != "AUTHORIZED_CORRECTION" &&
                mv.warehouseQuantity > 0L &&
                (
                    mv.allocations.isEmpty() ||
                        mv.allocations.any { alloc -> alloc.quantity > 0L && alloc.evidenceStoragePath.isNullOrBlank() }
                    )
        }
    }

    val readiness = remember(
        items,
        movements,
        participants,
        pendingUploadsForInvoice,
        draftsForInvoice.size,
        activeLocksCount,
        activeLotsCount,
        openCorrectionRequestsCount,
        movementsMissingEvidenceCount,
        pendingOfflineSyncCount,
    ) {
        ReceptionCalculator.evaluateClosureReadiness(
            items = items,
            movements = movements,
            participants = participants,
            pendingUploadCount = pendingUploadsForInvoice,
            localDraftCountForInvoice = draftsForInvoice.size,
            activeLocksCount = activeLocksCount,
            activeLotsCount = activeLotsCount,
            openCorrectionRequestsCount = openCorrectionRequestsCount,
            movementsMissingEvidenceCount = movementsMissingEvidenceCount,
            pendingOfflineSyncCountForInvoice = pendingOfflineSyncCount,
        )
    }

    var closureNotes by remember { mutableStateOf("") }
    var showReopenDialog by remember { mutableStateOf(false) }
    var showCancelDialog by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var isDeletingReception by remember { mutableStateOf(false) }
    var showPdfExportChoiceDialog by remember { mutableStateOf(false) }
    var resolvingDeviceHeartbeat by remember { mutableStateOf<BlockingDeviceHeartbeat?>(null) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        MatherramTopBar(
            title = "Reporte y cierre",
            subtitle = invoice?.folio?.let { "Folio $it" },
            onNavigateBack = onNavigateBack,
        )
        ConnectivityBanner(isOnline = isOnline)

        if (currentInvoice == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                EmptyStateBlock(
                    title = "Cargando recepción",
                    description = "Obteniendo los datos del folio.",
                )
            }
            return
        }

        val backendAuditReady = backendCapabilities == null || backendCapabilities?.isAudit20261225Ready == true
        val canClose = account.roleEnum.canCloseReceptions() &&
            !currentInvoice.statusEnum.isTerminal() &&
            readiness.canClose &&
            conflictOfflineSyncCount == 0 &&
            backendAuditReady &&
            isOnline

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = MatherramSpacing.sm, bottom = MatherramSpacing.xl),
            verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
        ) {
            item {
                HairlineSection {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .background(ext.brandRed),
                    )
                    Column(
                        modifier = Modifier.padding(MatherramSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            MatherramWordmark(showSubtitle = true)
                            val (statusTone, statusIcon) = invoiceStatusStyle(currentInvoice.statusEnum)
                            StatusTag(
                                label = currentInvoice.statusEnum.labelEs,
                                tone = statusTone,
                                icon = statusIcon,
                            )
                        }
                        HorizontalDivider(color = ext.divider)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Folio", style = MaterialTheme.typography.labelSmall, color = ext.textSecondary)
                                Text(currentInvoice.folio, style = MatherramTheme.opTypography.folio)
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text("Fecha", style = MaterialTheme.typography.labelSmall, color = ext.textSecondary)
                                Text(currentInvoice.invoiceDate, style = MatherramTheme.opTypography.tableNumber)
                            }
                        }
                        Text(
                            text = currentInvoice.supplierName,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "Inicio: ${formatReportDateTime(currentInvoice.startedAt?.toDate())}",
                                style = MaterialTheme.typography.bodySmall,
                                color = ext.textSecondary,
                            )
                            Text(
                                text = "Cierre: ${formatReportDateTime(currentInvoice.closedAt?.toDate())}",
                                style = MaterialTheme.typography.bodySmall,
                                color = ext.textSecondary,
                            )
                        }
                        val duration = formatDuration(currentInvoice.startedAt?.toDate(), currentInvoice.closedAt?.toDate())
                        Text(
                            text = "Duración: $duration" +
                                (currentInvoice.closedByName?.let { " · Cerró: $it" } ?: ""),
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.textSecondary,
                        )
                    }
                }
            }

            item {
                SectionHeader(title = "Resumen")
                HairlineSection {
                    Column(
                        modifier = Modifier.padding(MatherramSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.md),
                        ) {
                            ReportMetricCell(
                                label = "Avance",
                                value = ReceptionCalculator.formatPercent(totals.reviewProgressPercent),
                                detail = "${totals.reviewedCodes} de ${totals.totalCodes} cód.",
                                modifier = Modifier.weight(1f),
                            )
                            ReportMetricCell(
                                label = "Exactitud",
                                value = ReceptionCalculator.formatPercent(totals.accuracyPercent),
                                detail = "${totals.correctCodes} sin diferencias",
                                valueColor = if (totals.discrepancyCodes == 0L && totals.reviewedCodes > 0L) ext.statusCorrect else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        OperationalProgressBar(
                            progress = (totals.reviewProgressPercent / 100.0).toFloat(),
                            barColor = when {
                                totals.discrepancyCodes > 0L && totals.pendingCodes == 0L -> ext.statusIncident
                                totals.pendingCodes == 0L && totals.totalCodes > 0L -> ext.statusCorrect
                                else -> ext.brandRed
                            },
                        )
                        HorizontalDivider(color = ext.divider)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                        ) {
                            ReportMetricCell("Facturadas", totals.totalExpectedPieces.toString(), "pzas", Modifier.weight(1f))
                            ReportMetricCell("Recibidas", totals.totalReceivedPieces.toString(), "pzas", Modifier.weight(1f))
                            ReportMetricCell(
                                "Faltantes",
                                totals.totalShortagePieces.toString(),
                                "${totals.definitiveShortageCodes} def. · ${totals.partialCodes} parc.",
                                Modifier.weight(1f),
                                valueColor = if (totals.totalShortagePieces > 0L) ext.statusIncident else ext.textSecondary,
                            )
                            ReportMetricCell(
                                "Sobrantes",
                                totals.totalOveragePieces.toString(),
                                "${totals.overageCodes} cód.",
                                Modifier.weight(1f),
                                valueColor = if (totals.totalOveragePieces > 0L) ext.statusIncident else ext.textSecondary,
                            )
                        }
                        HorizontalDivider(color = ext.divider)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.md),
                        ) {
                            ReportMetricCell("Anaquel", totals.totalShelfPieces.toString(), "exhibición", Modifier.weight(1f))
                            ReportMetricCell("Bodega", totals.totalWarehousePieces.toString(), "M1–M1000", Modifier.weight(1f))
                        }

                        if (warehouseTotals.isNotEmpty()) {
                            HorizontalDivider(color = ext.divider)
                            Text("Por bodega", style = MaterialTheme.typography.labelLarge, color = ext.textSecondary)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                warehouseTotals.forEach { (whId, qty) ->
                                    StatusTag(label = "$whId: $qty pzas", tone = StatusTone.NEUTRAL)
                                }
                            }
                        }
                    }
                }
            }

            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = MatherramSpacing.md),
                    horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                ) {
                    MatherramPrimaryButton(
                        text = "Exportar PDF",
                        icon = MatherramIcons.PictureAsPdf,
                        accentStyle = false,
                        onClick = { showPdfExportChoiceDialog = true },
                        modifier = Modifier.weight(1f),
                        testTag = "closure_export_pdf_button",
                    )
                    MatherramSecondaryButton(
                        text = "Exportar CSV",
                        icon = MatherramIcons.TableChart,
                        onClick = { viewModel.exportReceptionCsv(currentInvoice, items) },
                        modifier = Modifier.weight(1f),
                        testTag = "closure_export_csv_button",
                    )
                }
            }

            if (!currentInvoice.statusEnum.isTerminal() && account.roleEnum.canCloseReceptions()) {
                item {
                    val reducedMotion = LocalReducedMotion.current
                    SectionHeader(title = "Cierre de recepción")
                    HairlineSection {
                        Column(
                            modifier = Modifier
                                .padding(MatherramSpacing.md)
                                .animateContentSize(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion)),
                            verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                        ) {
                            if (backendCapabilities != null && backendCapabilities?.isAudit20261225Ready == false) {
                                ChecklistRow(
                                    label = "El sistema central requiere mantenimiento para habilitar el cierre seguro",
                                    passed = false,
                                )
                            }
                            if (conflictOfflineSyncCount > 0) {
                                ChecklistRow(
                                    label = "Hay conflictos de sincronización por revisar en Cuenta y equipo antes de cerrar",
                                    passed = false,
                                )
                            }
                            if (blockingDeviceHeartbeats.isNotEmpty()) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(MaterialTheme.shapes.small)
                                        .background(ext.statusReviewSurface)
                                        .border(1.dp, ext.statusReview, MaterialTheme.shapes.small)
                                        .padding(MatherramSpacing.sm)
                                        .testTag("closure_blocking_devices_card"),
                                    verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                                ) {
                                    Text(
                                        text = "No se puede cerrar todavía: hay dispositivos con mercancía pendiente de sincronizar",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = ext.statusReview,
                                    )
                                    blockingDeviceHeartbeats.forEach { hb ->
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(MaterialTheme.shapes.extraSmall)
                                                .background(MaterialTheme.colorScheme.surface)
                                                .padding(MatherramSpacing.sm),
                                            verticalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            Text(
                                                text = "${hb.displayName} · ${hb.pendingOpsCount} pendientes" +
                                                    if (hb.conflictOpsCount > 0) " · ${hb.conflictOpsCount} conflictos" else "",
                                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                                color = MaterialTheme.colorScheme.onSurface,
                                            )
                                            if (account.roleEnum == UserRole.ADMIN) {
                                                MatherramSecondaryButton(
                                                    text = "Confirmar dispositivo irrecuperable",
                                                    destructive = true,
                                                    enabled = isOnline,
                                                    onClick = { resolvingDeviceHeartbeat = hb },
                                                    modifier = Modifier.fillMaxWidth(),
                                                    testTag = "closure_resolve_unrecoverable_device_button_${hb.sessionId}",
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            if (readiness.blockingReasons.isEmpty() && conflictOfflineSyncCount == 0 && backendAuditReady) {
                                ChecklistRow(
                                    label = "Todo listo para cerrar esta recepción",
                                    passed = true,
                                )
                            } else {
                                readiness.blockingReasons.forEach { blocker ->
                                    ChecklistRow(
                                        label = blocker,
                                        passed = false,
                                    )
                                }
                            }
                            ChecklistRow(
                                label = if (!readiness.hasShortagesOrOverages) {
                                    "Sin diferencias: cerrará sin incidencias"
                                } else {
                                    "Con diferencias: cerrará con incidencias"
                                },
                                passed = true,
                                warning = readiness.hasShortagesOrOverages,
                            )
                            MatherramTextField(
                                value = closureNotes,
                                onValueChange = { closureNotes = it },
                                label = "Notas de cierre (opcional)",
                                placeholder = "Comentarios generales",
                                singleLine = false,
                                testTag = "closure_notes_input",
                            )
                            MatherramPrimaryButton(
                                text = "Cerrar recepción",
                                icon = MatherramIcons.Verified,
                                enabled = canClose,
                                accentStyle = true,
                                onClick = {
                                    viewModel.closeReception(currentInvoice.id, closureNotes.trim())
                                },
                                modifier = Modifier.fillMaxWidth(),
                                testTag = "authorize_closure_button",
                            )
                            MatherramSecondaryButton(
                                text = "Cancelar factura",
                                icon = MatherramIcons.Cancel,
                                destructive = true,
                                enabled = isOnline,
                                onClick = { showCancelDialog = true },
                                modifier = Modifier.fillMaxWidth(),
                                testTag = "cancel_invoice_button",
                            )
                        }
                    }
                }
            }

            if (isClosed && account.roleEnum.canCloseReceptions()) {
                item {
                    SectionHeader(title = "Recepción cerrada")
                    HairlineSection {
                        Column(
                            modifier = Modifier.padding(MatherramSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                        ) {
                            if (!currentInvoice.closureNotes.isNullOrBlank()) {
                                Text(
                                    text = "Notas: ${currentInvoice.closureNotes}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                            MatherramSecondaryButton(
                                text = "Reabrir recepción",
                                icon = MatherramIcons.LockOpen,
                                enabled = isOnline,
                                onClick = { showReopenDialog = true },
                                modifier = Modifier.fillMaxWidth(),
                                testTag = "reopen_reception_button",
                            )
                        }
                    }
                }
            }

            if (account.roleEnum.canDeleteStartedOrClosedReceptions()) {
                val queuedOpForInvoice = pendingDeletionOps.firstOrNull { it.invoiceId == currentInvoice.id }
                val isDeletingThis = isDeletingReception || currentInvoice.id in deletingInvoiceIds
                val hasPendingRetries = pendingDeletionOps.isNotEmpty() || serverPendingDriveDeletions.isNotEmpty()
                item {
                    val reducedMotion = LocalReducedMotion.current
                    SectionHeader(title = "Administrar folio")
                    HairlineSection {
                        Column(
                            modifier = Modifier
                                .padding(MatherramSpacing.md)
                                .animateContentSize(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion)),
                            verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                        ) {
                            AnimatedVisibility(
                                visible = isDeletingThis || isRetryingDeletions,
                                enter = expandVertically(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)) +
                                    fadeIn(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
                                exit = shrinkVertically(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)) +
                                    fadeOut(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
                            ) {
                                MatherramIndeterminateProgressBar()
                            }
                            Text(
                                text = "Elimina este folio y sus archivos propios en Google Drive, conservando el historial de auditoría.",
                                style = MaterialTheme.typography.bodySmall,
                                color = ext.textSecondary,
                            )
                            if (queuedOpForInvoice != null) {
                                val cleanQueuedError = queuedOpForInvoice.lastError
                                    ?.takeIf { it.isNotBlank() }
                                    ?.let { " · ${sanitizeTechnicalErrorText(it, "Pendiente por enviar.")}" }
                                    .orEmpty()
                                Text(
                                    text = "Pendiente por enviar (intentos: ${queuedOpForInvoice.retryCount})$cleanQueuedError",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ext.statusReview,
                                )
                            } else if (hasPendingRetries && !lastDeletionError.isNullOrBlank()) {
                                Text(
                                    text = "Pendiente en Drive: ${sanitizeTechnicalErrorText(lastDeletionError, "Algunos archivos o carpetas quedaron pendientes.")}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ext.statusIncident,
                                )
                            }
                            MatherramSecondaryButton(
                                text = when {
                                    isDeletingThis -> "Eliminando…"
                                    queuedOpForInvoice != null -> "En cola para eliminar"
                                    else -> "Eliminar recepción"
                                },
                                icon = MatherramIcons.DeleteForever,
                                destructive = true,
                                enabled = !isDeletingThis && queuedOpForInvoice == null,
                                onClick = { showDeleteDialog = true },
                                modifier = Modifier.fillMaxWidth(),
                                testTag = "closure_delete_reception_button",
                            )
                            if (hasPendingRetries) {
                                MatherramSecondaryButton(
                                    text = if (isRetryingDeletions) "Reintentando…" else "Reintentar eliminaciones pendientes",
                                    enabled = !isRetryingDeletions,
                                    onClick = { viewModel.retryPendingDeletionsNow() },
                                    modifier = Modifier.fillMaxWidth(),
                                    testTag = "closure_retry_deletions_button",
                                )
                            }
                        }
                    }
                }
            }

            if (contributions.isNotEmpty()) {
                item {
                    SectionHeader(
                        title = "Equipo participante",
                        trailingText = "${contributions.size}",
                    )
                    HairlineSection {
                        contributions.forEachIndexed { index, emp ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.sm),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = emp.employeeName,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    val whNote = if (emp.warehouseIds.isNotEmpty()) " · ${emp.warehouseIds.joinToString(",")}" else ""
                                    Text(
                                        text = "${emp.movementCount} mov · ${emp.distinctItemsCount} cód.$whNote",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = ext.textSecondary,
                                    )
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Text(
                                        text = "${emp.totalReceivedPieces} pzas",
                                        style = MatherramTheme.opTypography.tableNumber,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = "Anaq ${emp.totalShelfPieces} · Bod ${emp.totalWarehousePieces}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = ext.textSecondary,
                                    )
                                }
                            }
                            if (index < contributions.lastIndex) {
                                HorizontalDivider(color = ext.divider)
                            }
                        }
                    }
                }
            }

            item {
                SectionHeader(
                    title = "Partidas",
                    trailingText = "${items.size}",
                )
            }
            items(items, key = { it.id }) { item ->
                val itemMoves = remember(movements, item.id) {
                    movements.filter { it.itemId == item.id && it.status != "SUPERSEDED" }
                }
                ClosureItemSummaryRow(
                    item = item,
                    itemMovements = itemMoves,
                    invoiceIsClosed = isClosed,
                )
            }
        }
    }

    if (showPdfExportChoiceDialog && currentInvoice != null) {
        AlertDialog(
            onDismissRequest = { showPdfExportChoiceDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Exportar PDF", style = MaterialTheme.typography.titleLarge) },
            text = {
                Text(
                    text = "¿Quieres incluir las miniaturas de las fotos de bodega?",
                    style = MaterialTheme.typography.bodySmall,
                    color = ext.textSecondary,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showPdfExportChoiceDialog = false
                        viewModel.exportReceptionPdf(currentInvoice, items, includeThumbnails = true)
                    },
                ) { Text("Con fotos", color = ext.brandRed) }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { showPdfExportChoiceDialog = false }) { Text("Cancelar") }
                    TextButton(
                        onClick = {
                            showPdfExportChoiceDialog = false
                            viewModel.exportReceptionPdf(currentInvoice, items, includeThumbnails = false)
                        },
                    ) { Text("Solo texto") }
                }
            },
        )
    }

    if (showReopenDialog && currentInvoice != null) {
        var reason by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showReopenDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Reabrir recepción", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    Text(
                        text = "Quedará registro de esta reapertura.",
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.textSecondary,
                    )
                    MatherramTextField(
                        value = reason,
                        onValueChange = { reason = it },
                        label = "Motivo",
                        singleLine = false,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = reason.trim().length >= 8,
                    onClick = {
                        viewModel.reopenReception(currentInvoice, reason.trim())
                        showReopenDialog = false
                    },
                ) { Text("Reabrir", color = ext.brandRed) }
            },
            dismissButton = {
                TextButton(onClick = { showReopenDialog = false }) { Text("Cancelar") }
            },
        )
    }

    if (showCancelDialog && currentInvoice != null) {
        var reason by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showCancelDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Cancelar factura", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    Text(
                        text = "La factura se marcará como cancelada y ya no podrá contarse.",
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.textSecondary,
                    )
                    MatherramTextField(
                        value = reason,
                        onValueChange = { reason = it },
                        label = "Motivo",
                        singleLine = false,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = reason.trim().length >= 5,
                    onClick = {
                        viewModel.cancelInvoice(currentInvoice.id, reason.trim())
                        showCancelDialog = false
                    },
                ) { Text("Confirmar", color = ext.statusIncident) }
            },
            dismissButton = {
                TextButton(onClick = { showCancelDialog = false }) { Text("Volver") }
            },
        )
    }

    if (showDeleteDialog && currentInvoice != null) {
        var reason by remember { mutableStateOf("") }
        val reasonTrimmed = reason.trim()
        val isDeletingThis = isDeletingReception || currentInvoice.id in deletingInvoiceIds
        AlertDialog(
            onDismissRequest = { if (!isDeletingThis) showDeleteDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Eliminar ${currentInvoice.folio}", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    Text(
                        text = "Se borrará permanentemente la recepción (${currentInvoice.statusEnum.labelEs.lowercase()}), sus conteos, incidencias y archivos de Drive si ningún otro registro los utiliza.",
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.textSecondary,
                    )
                    if (!isOnline) {
                        Text(
                            text = "Sin conexión: se guardará en este equipo para enviarse automáticamente al volver internet.",
                            style = MaterialTheme.typography.labelSmall,
                            color = ext.statusReview,
                        )
                    }
                    MatherramTextField(
                        value = reason,
                        onValueChange = { reason = it },
                        label = "Motivo obligatorio (mín. 4 caracteres)",
                        singleLine = false,
                        testTag = "closure_delete_reason_input",
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !isDeletingThis && reasonTrimmed.length >= 4,
                    onClick = {
                        isDeletingReception = true
                        showDeleteDialog = false
                        viewModel.deleteReceptionWithFiles(currentInvoice, reasonTrimmed) { ok ->
                            isDeletingReception = false
                            if (ok) onNavigateBack()
                        }
                    },
                    modifier = Modifier.testTag("closure_confirm_delete_reception_button"),
                ) {
                    Text(
                        text = if (isOnline) "Eliminar" else "Poner en cola",
                        color = if (!isDeletingThis && reasonTrimmed.length >= 4) ext.statusIncident else ext.textTertiary,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !isDeletingThis,
                    onClick = { showDeleteDialog = false },
                ) { Text("Volver") }
            },
        )
    }

    resolvingDeviceHeartbeat?.let { hb ->
        var overrideReason by remember(hb.sessionId) { mutableStateOf("") }
        val trimmedReason = overrideReason.trim()
        AlertDialog(
            onDismissRequest = { resolvingDeviceHeartbeat = null },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Confirmar dispositivo irrecuperable", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    Text(
                        text = "Solo utiliza esta opción si el equipo de ${hb.displayName} se dañó, extravió o no podrá sincronizar sus ${hb.pendingOpsCount} movimientos pendientes. Esta autorización quedará registrada en auditoría.",
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.textSecondary,
                    )
                    MatherramTextField(
                        value = overrideReason,
                        onValueChange = { overrideReason = it },
                        label = "Motivo obligatorio (mín. 10 caracteres)",
                        placeholder = "Ej. Teléfono dañado físicamente, conteo verificado en piso",
                        singleLine = false,
                        testTag = "closure_unrecoverable_device_reason_input",
                    )
                }
            },
            confirmButton = {
                MatherramPrimaryButton(
                    text = "Confirmar dispositivo irrecuperable",
                    enabled = isOnline && trimmedReason.length >= 10,
                    accentStyle = true,
                    onClick = {
                        viewModel.adminResolveUnrecoverableDevice(
                            sessionId = hb.sessionId,
                            invoiceId = invoiceId,
                            reason = trimmedReason,
                            onResolved = { resolvingDeviceHeartbeat = null },
                        )
                    },
                    testTag = "closure_confirm_unrecoverable_device_button",
                )
            },
            dismissButton = {
                MatherramSecondaryButton(
                    text = "Cancelar",
                    onClick = { resolvingDeviceHeartbeat = null },
                )
            },
        )
    }
}

@Composable
private fun ReportMetricCell(
    label: String,
    value: String,
    detail: String,
    modifier: Modifier = Modifier,
    valueColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    val ext = MatherramTheme.colors
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = ext.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(value, style = MatherramTheme.opTypography.metricValue, color = valueColor)
        Text(detail, style = MaterialTheme.typography.labelSmall, color = ext.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ChecklistRow(
    label: String,
    passed: Boolean,
    warning: Boolean = false,
) {
    val ext = MatherramTheme.colors
    val tint = when {
        !passed -> ext.statusIncident
        warning -> ext.statusReview
        else -> ext.statusCorrect
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
    ) {
        Icon(
            imageVector = if (passed && !warning) Icons.Default.CheckCircle else MatherramIcons.WarningAmber,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun ClosureItemSummaryRow(
    item: InvoiceItem,
    itemMovements: List<ReceptionMovement> = emptyList(),
    invoiceIsClosed: Boolean = false,
) {
    val ext = MatherramTheme.colors
    val agg = remember(item, itemMovements, invoiceIsClosed) {
        ReceptionCalculator.aggregateItemMovements(item, itemMovements, invoiceIsClosed = invoiceIsClosed)
    }
    val tone = when {
        item.excludedNonInventory -> StatusTone.NEUTRAL
        item.statusEnum == ItemCountStatus.EXACT -> StatusTone.CORRECT
        item.statusEnum == ItemCountStatus.DISCREPANCY -> StatusTone.INCIDENT
        item.statusEnum == ItemCountStatus.PARTIAL || item.statusEnum == ItemCountStatus.IN_REVIEW -> StatusTone.REVIEW
        else -> StatusTone.PENDING
    }
    val statusBadgeLabel = when {
        item.excludedNonInventory -> "No inventariable"
        item.statusEnum == ItemCountStatus.PARTIAL -> "Recepción parcial"
        item.statusEnum == ItemCountStatus.DISCREPANCY && (item.difference ?: agg.difference) < 0L -> "Faltante definitivo"
        item.statusEnum == ItemCountStatus.DISCREPANCY && (item.difference ?: agg.difference) > 0L -> "Sobrante"
        else -> item.statusEnum.labelEs
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MatherramSpacing.md)
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, ext.divider, MaterialTheme.shapes.medium)
            .padding(MatherramSpacing.md),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(item.productCode, style = MatherramTheme.opTypography.productCode)
            StatusTag(
                label = statusBadgeLabel,
                tone = tone,
            )
        }
        Text(
            text = item.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Esp ${item.expectedQuantity} · Rec ${item.receivedQuantity ?: "—"} · Dif ${item.difference ?: "—"}",
                style = MatherramTheme.opTypography.tableNumber,
                color = if (item.statusEnum == ItemCountStatus.DISCREPANCY) ext.statusIncident else ext.textSecondary,
            )
            Text(
                text = "Anaq ${item.shelfQuantity ?: "—"} · Bod ${item.warehouseQuantity ?: "—"}",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                color = ext.textSecondary,
            )
        }
        if (!item.warehouseSummary.isNullOrBlank()) {
            Text(
                text = "Bodegas: ${item.warehouseSummary}",
                style = MaterialTheme.typography.labelSmall,
                color = ext.textSecondary,
            )
        }
        if (!item.countedByName.isNullOrBlank()) {
            Text(
                text = "Contó: ${item.countedByName}" +
                    (item.observations?.takeIf { it.isNotBlank() }?.let { " · Obs: $it" } ?: ""),
                style = MaterialTheme.typography.labelSmall,
                color = ext.textTertiary,
            )
        }
    }
}

private fun formatReportDateTime(date: Date?): String {
    if (date == null) return "Pendiente"
    return SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.forLanguageTag("es-MX")).format(date)
}

private fun formatDuration(start: Date?, end: Date?): String {
    if (start == null) return "Sin iniciar"
    val finish = end ?: Date()
    val totalMinutes = ((finish.time - start.time).coerceAtLeast(0L)) / 60000L
    val hours = totalMinutes / 60L
    val minutes = totalMinutes % 60L
    return if (hours > 0L) "${hours}h ${minutes}m" else "${minutes} min"
}
