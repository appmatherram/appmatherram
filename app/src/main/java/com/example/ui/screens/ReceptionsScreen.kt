package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.remote.ServerDriveDeletionItem
import com.example.data.sync.PendingSyncOp
import com.example.domain.model.Invoice
import com.example.domain.model.InvoiceStatus
import com.example.domain.model.UserAccount
import com.example.ui.components.ConnectivityBanner
import com.example.ui.components.EmptyStateBlock
import com.example.ui.components.ErrorStateBlock
import com.example.ui.components.FilterChipBar
import com.example.ui.components.MatherramPrimaryButton
import com.example.ui.components.MatherramTextField
import com.example.ui.components.MatherramTopBar
import com.example.ui.theme.MatherramSpacing
import com.example.ui.theme.MatherramTheme
import com.example.ui.viewmodel.DeletionFeedbackSummary
import com.example.ui.viewmodel.UiState

/**
 * Listado de recepciones con búsqueda unificada, filtros pill y tarjetas espaciadas.
 */
@Composable
fun ReceptionsScreen(
    account: UserAccount,
    invoicesState: UiState<List<Invoice>>,
    isOnline: Boolean,
    onOpenInvoice: (String) -> Unit,
    onOpenPdfImport: () -> Unit,
    onRetry: () -> Unit,
    onDeleteInvoice: ((Invoice, String) -> Unit)? = null,
    pendingDeletionOps: List<PendingSyncOp> = emptyList(),
    serverPendingDriveDeletions: List<ServerDriveDeletionItem> = emptyList(),
    deletingInvoiceIds: Set<String> = emptySet(),
    isRetryingDeletions: Boolean = false,
    onRetryPendingDeletions: (() -> Unit)? = null,
    lastDeletionSummary: DeletionFeedbackSummary? = null,
    onDismissDeletionSummary: (() -> Unit)? = null,
) {
    val ext = MatherramTheme.colors
    var searchQuery by remember { mutableStateOf("") }
    var selectedFilter by remember { mutableStateOf("ALL") }
    var deleteTarget by remember { mutableStateOf<Invoice?>(null) }
    var deleteReason by remember { mutableStateOf("") }
    val queuedDeletionByInvoiceId = remember(pendingDeletionOps) {
        pendingDeletionOps
            .filter { it.invoiceId.isNotBlank() }
            .associateBy { it.invoiceId }
    }

    val filterOptions = remember {
        listOf(
            "ALL" to "Todas",
            "OPEN" to "Activas",
            InvoiceStatus.PENDING_VALIDATION.name to "Por validar",
            InvoiceStatus.PENDING_RECEPTION.name to "Pendientes",
            InvoiceStatus.IN_PROGRESS.name to "En curso",
            InvoiceStatus.PENDING_CLOSURE.name to "Por cerrar",
            "CLOSED" to "Finalizadas",
            InvoiceStatus.CANCELLED.name to "Canceladas",
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        MatherramTopBar(
            title = "Recepciones",
            subtitle = "Facturas y avance de conteo",
            actions = {
                if (account.roleEnum.canImportInvoices()) {
                    MatherramPrimaryButton(
                        text = "Cargar",
                        onClick = onOpenPdfImport,
                        icon = Icons.Default.UploadFile,
                        accentStyle = true,
                        testTag = "receptions_import_pdf_button",
                    )
                }
            },
        )
        ConnectivityBanner(isOnline = isOnline)

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
        ) {
            MatherramTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                label = "Buscar folio, proveedor o empleado",
                leadingIcon = Icons.Default.Search,
                trailingContent = if (searchQuery.isNotBlank()) {
                    {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(Icons.Default.Clear, contentDescription = "Limpiar búsqueda")
                        }
                    }
                } else null,
                testTag = "receptions_search_input",
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
            ) {
                FilterChipBar(
                    options = filterOptions,
                    selectedKey = selectedFilter,
                    onSelect = { selectedFilter = it },
                )
            }
        }
        HorizontalDivider(color = ext.divider)

        val totalQueuedDeletions = pendingDeletionOps.size + serverPendingDriveDeletions.size
        if (account.roleEnum.canDeleteUnstartedInvoices() && totalQueuedDeletions > 0) {
            val latestDeletionError = pendingDeletionOps.firstNotNullOfOrNull { it.lastError?.takeIf { e -> e.isNotBlank() } }
                ?: serverPendingDriveDeletions.firstNotNullOfOrNull { it.lastError?.takeIf { e -> e.isNotBlank() } }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.xs)
                    .clip(MaterialTheme.shapes.small)
                    .background(ext.statusReviewSurface)
                    .border(1.dp, ext.statusReview.copy(alpha = 0.35f), MaterialTheme.shapes.small)
                    .padding(horizontal = MatherramSpacing.sm, vertical = MatherramSpacing.xs)
                    .testTag("receptions_deletion_queue_banner"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = buildString {
                            append("Eliminaciones pendientes: ")
                            if (pendingDeletionOps.isNotEmpty()) append("${pendingDeletionOps.size} en teléfono")
                            if (pendingDeletionOps.isNotEmpty() && serverPendingDriveDeletions.isNotEmpty()) append(" · ")
                            if (serverPendingDriveDeletions.isNotEmpty()) append("${serverPendingDriveDeletions.size} en Drive")
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!latestDeletionError.isNullOrBlank()) {
                        Text(
                            text = latestDeletionError,
                            style = MaterialTheme.typography.labelSmall,
                            color = ext.statusIncident,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (onRetryPendingDeletions != null) {
                    TextButton(
                        enabled = !isRetryingDeletions,
                        onClick = onRetryPendingDeletions,
                        modifier = Modifier.testTag("receptions_retry_deletions_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Sync,
                            contentDescription = "Reintentar eliminaciones pendientes",
                            tint = ext.brandRed,
                        )
                        Text(
                            text = if (isRetryingDeletions) "Reintentando…" else "Reintentar",
                            color = ext.brandRed,
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                }
            }
        }

        if (lastDeletionSummary != null && account.roleEnum.canDeleteUnstartedInvoices()) {
            val hasProblem = lastDeletionSummary.unlinkedDocuments.isNotEmpty() ||
                !lastDeletionSummary.physicalDeletionComplete ||
                lastDeletionSummary.pendingQueueCount > 0 ||
                lastDeletionSummary.pendingFolderQueueCount > 0 ||
                lastDeletionSummary.queuedOffline
            val bgColor = if (hasProblem) ext.statusReviewSurface else ext.statusCorrectSurface
            val borderColor = if (hasProblem) ext.statusReview.copy(alpha = 0.45f) else ext.statusCorrect.copy(alpha = 0.4f)
            val titleColor = if (hasProblem) ext.statusIncident else ext.statusCorrect
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.xs)
                    .clip(MaterialTheme.shapes.small)
                    .background(bgColor)
                    .border(1.dp, borderColor, MaterialTheme.shapes.small)
                    .padding(horizontal = MatherramSpacing.sm, vertical = MatherramSpacing.xs)
                    .testTag("receptions_deletion_result_banner"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = buildString {
                            append(lastDeletionSummary.folio)
                            append(" · ")
                            append(
                                when {
                                    lastDeletionSummary.queuedOffline -> "En cola offline"
                                    lastDeletionSummary.physicalDeletionComplete -> "Borrado físico verificado"
                                    else -> "Borrado físico incompleto o con advertencia"
                                },
                            )
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = titleColor,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = buildString {
                            append("Eliminados de Drive: ${lastDeletionSummary.driveFilesDeleted} · Pendientes: ${lastDeletionSummary.pendingQueueCount}")
                            if (lastDeletionSummary.foldersDeleted > 0 ||
                                lastDeletionSummary.pendingFolderQueueCount > 0 ||
                                lastDeletionSummary.foldersPendingReview > 0
                            ) {
                                append(" · Carpetas: ${lastDeletionSummary.foldersDeleted} eliminadas, ${lastDeletionSummary.pendingFolderQueueCount} pendientes")
                                if (lastDeletionSummary.foldersPendingReview > 0) {
                                    append(", ${lastDeletionSummary.foldersPendingReview} en revisión")
                                }
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (lastDeletionSummary.unlinkedDocuments.isNotEmpty()) {
                        Text(
                            text = "Vínculos faltantes (${lastDeletionSummary.unlinkedDocuments.size}): ${lastDeletionSummary.unlinkedDocuments.joinToString("; ")}",
                            style = MaterialTheme.typography.labelSmall,
                            color = ext.statusIncident,
                        )
                    } else if (!lastDeletionSummary.warningMessage.isNullOrBlank()) {
                        Text(
                            text = lastDeletionSummary.warningMessage,
                            style = MaterialTheme.typography.labelSmall,
                            color = ext.statusIncident,
                        )
                    }
                }
                if (onDismissDeletionSummary != null) {
                    IconButton(
                        onClick = onDismissDeletionSummary,
                        modifier = Modifier.testTag("dismiss_deletion_result_banner_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Cerrar resumen de eliminación",
                            tint = ext.textSecondary,
                        )
                    }
                }
            }
        }

        when (invoicesState) {
            UiState.Loading -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(strokeWidth = 2.5.dp, color = ext.brandRed)
                }
            }
            is UiState.Error -> {
                ErrorStateBlock(message = invoicesState.message, onRetry = onRetry)
            }
            is UiState.Success -> {
                val query = searchQuery.trim().lowercase()
                val filtered = remember(invoicesState.data, query, selectedFilter) {
                    invoicesState.data.filter { inv ->
                        val matchesStatus = when (selectedFilter) {
                            "ALL" -> true
                            "OPEN" -> inv.statusEnum.isOpenForCounting() || inv.statusEnum == InvoiceStatus.PENDING_VALIDATION
                            "CLOSED" -> inv.statusEnum == InvoiceStatus.CLOSED_CLEAN || inv.statusEnum == InvoiceStatus.CLOSED_WITH_INCIDENTS
                            else -> inv.status == selectedFilter
                        }
                        val matchesQuery = query.isBlank() ||
                            inv.folio.lowercase().contains(query) ||
                            inv.supplierName.lowercase().contains(query) ||
                            inv.invoiceDate.lowercase().contains(query) ||
                            inv.participantNames.any { it.lowercase().contains(query) }
                        matchesStatus && matchesQuery
                    }
                }

                if (filtered.isEmpty()) {
                    EmptyStateBlock(
                        title = "Sin facturas aquí",
                        description = if (searchQuery.isNotBlank()) {
                            "No hay resultados para \"$searchQuery\"."
                        } else {
                            "No hay facturas en esta categoría."
                        },
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("receptions_list"),
                        contentPadding = PaddingValues(top = MatherramSpacing.sm, bottom = MatherramSpacing.xl),
                        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                    ) {
                        item {
                            Text(
                                text = "${filtered.size} factura(s)",
                                style = MatherramTheme.opTypography.tableNumber,
                                color = ext.textSecondary,
                                modifier = Modifier.padding(horizontal = MatherramSpacing.md),
                            )
                        }
                        items(filtered, key = { it.id }) { invoice ->
                            val isDeletingRow = invoice.id in deletingInvoiceIds
                            val queuedOp = queuedDeletionByInvoiceId[invoice.id]
                            OperationalInvoiceRow(
                                invoice = invoice,
                                onClick = { onOpenInvoice(invoice.id) },
                                isDeleting = isDeletingRow,
                                deletionStatusLabel = when {
                                    isDeletingRow -> "Eliminando…"
                                    queuedOp != null -> "En cola"
                                    else -> null
                                },
                                onDeleteClick = if (onDeleteInvoice != null &&
                                    invoice.canBeDeletedBy(account.roleEnum) &&
                                    !isDeletingRow &&
                                    queuedOp == null
                                ) {
                                    {
                                        deleteReason = ""
                                        deleteTarget = invoice
                                    }
                                } else {
                                    null
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    val targetToDelete = deleteTarget
    if (targetToDelete != null && onDeleteInvoice != null) {
        val reasonTrimmed = deleteReason.trim()
        val isDeletingTarget = targetToDelete.id in deletingInvoiceIds
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = {
                Text(
                    text = if (targetToDelete.isUnstarted) {
                        "Eliminar factura ${targetToDelete.folio}"
                    } else {
                        "Eliminar recepción ${targetToDelete.folio}"
                    },
                    style = MaterialTheme.typography.titleLarge,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    Text(
                        text = if (targetToDelete.isUnstarted) {
                            "Esta factura aún no inicia recepción. Se eliminará junto con su PDF/XML si ningún otro registro los usa, conservando auditoría."
                        } else {
                            "Recepción ${targetToDelete.statusEnum.labelEs.lowercase()}. Se eliminarán conteos, incidencias y archivos de Drive no referenciados, conservando auditoría."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.textSecondary,
                    )
                    if (!isOnline) {
                        Text(
                            text = "Sin conexión: la eliminación se guardará en cola persistente para ejecutarse automáticamente al volver la red.",
                            style = MaterialTheme.typography.labelSmall,
                            color = ext.statusReview,
                        )
                    }
                    MatherramTextField(
                        value = deleteReason,
                        onValueChange = { deleteReason = it },
                        label = "Motivo obligatorio (mín. 4 caracteres)",
                        placeholder = "Ej. Factura duplicada",
                        singleLine = false,
                        testTag = "delete_reception_reason_input",
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !isDeletingTarget && reasonTrimmed.length >= 4,
                    onClick = {
                        val inv = targetToDelete
                        deleteTarget = null
                        onDeleteInvoice(inv, reasonTrimmed)
                    },
                    modifier = Modifier.testTag("confirm_delete_reception_button"),
                ) {
                    Text(
                        text = if (isOnline) "Eliminar" else "Poner en cola",
                        color = if (!isDeletingTarget && reasonTrimmed.length >= 4) ext.statusIncident else ext.textTertiary,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text("Cancelar")
                }
            },
        )
    }
}
