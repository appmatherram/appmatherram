package com.example.ui.screens

import com.example.ui.theme.MatherramIcons
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.domain.model.CountLock
import com.example.domain.model.Invoice
import com.example.domain.model.InvoiceItem
import com.example.domain.model.InvoiceSourceType
import com.example.domain.model.InvoiceStatus
import com.example.domain.model.ItemCountStatus
import com.example.domain.model.MasterProduct
import com.example.domain.model.ParticipantStatus
import com.example.domain.model.ReceptionCalculator
import com.example.domain.model.ReceptionMovement
import com.example.domain.model.ReceptionParticipant
import com.example.domain.model.UserAccount
import com.example.ui.components.ConnectivityBanner
import com.example.ui.components.EmptyStateBlock
import com.example.ui.components.ErrorStateBlock
import com.example.ui.components.HairlineSection
import com.example.ui.components.MatherramPrimaryButton
import com.example.ui.components.MatherramSecondaryButton
import com.example.ui.components.MatherramSkeletonList
import com.example.ui.components.MatherramTextField
import com.example.ui.components.MatherramTopBar
import com.example.ui.components.MatherramUnderlineTabs
import com.example.ui.components.OperationalProgressBar
import com.example.ui.components.StatusTag
import com.example.ui.components.StatusTone
import com.example.ui.theme.LocalReducedMotion
import com.example.ui.theme.MatherramMotion
import com.example.ui.theme.MatherramSpacing
import com.example.ui.theme.MatherramTheme
import com.example.ui.viewmodel.CatalogAndSearchViewModel
import com.example.ui.viewmodel.UiState
import java.text.SimpleDateFormat
import java.util.Locale

@Composable
fun InvoiceDetailScreen(
    account: UserAccount,
    invoice: Invoice?,
    itemsState: UiState<List<InvoiceItem>>,
    movements: List<ReceptionMovement>,
    participants: List<ReceptionParticipant>,
    locks: List<CountLock>,
    catalogViewModel: CatalogAndSearchViewModel,
    isOnline: Boolean,
    onNavigateBack: () -> Unit,
    onOpenScanner: () -> Unit,
    onOpenClosureReport: () -> Unit,
    onApprovePendingValidation: () -> Unit,
    onSelectPendingItem: (InvoiceItem) -> Unit,
    onForceReleaseLock: (InvoiceItem) -> Unit,
    onAttachComplementaryPdf: (android.net.Uri) -> Unit,
    onFinishMyParticipation: () -> Unit,
    onReactivateMyParticipation: () -> Unit,
    onCloseParticipantBySupervisor: (targetUid: String, note: String) -> Unit,
    onAssociateItemCatalog: (item: InvoiceItem, product: MasterProduct, overrideReason: String?) -> Unit,
    onToggleItemNonInventory: (itemId: String, excluded: Boolean, reason: String) -> Unit,
    onRequestCorrection: (item: InvoiceItem, proposedReceived: Int, proposedShelf: Int, reason: String) -> Unit,
    onConfirmDefinitiveShortage: (item: InvoiceItem, reason: String) -> Unit = { _, _ -> },
) {
    val ext = MatherramTheme.colors
    var searchQuery by remember { mutableStateOf("") }
    var selectedFilter by remember { mutableStateOf("ALL") }
    var inspectedCountedItem by remember { mutableStateOf<InvoiceItem?>(null) }
    var shortageTargetItem by remember { mutableStateOf<InvoiceItem?>(null) }
    var lockedNoticeItem by remember { mutableStateOf<InvoiceItem?>(null) }
    var showMovementsDialog by remember { mutableStateOf(false) }
    var showParticipantsDialog by remember { mutableStateOf(false) }
    var associateCatalogTarget by remember { mutableStateOf<InvoiceItem?>(null) }

    val attachPdfLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) onAttachComplementaryPdf(uri) }

    val filterOptions = remember {
        listOf(
            "ALL" to "Todos",
            ItemCountStatus.PENDING.name to "Pendientes",
            ItemCountStatus.PARTIAL.name to "Parciales",
            ItemCountStatus.IN_REVIEW.name to "En revisión",
            ItemCountStatus.EXACT.name to "Correctos",
            ItemCountStatus.DISCREPANCY.name to "Diferencias",
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        MatherramTopBar(
            title = invoice?.folio ?: "Recepción",
            subtitle = invoice?.let { "${it.supplierName} · ${it.invoiceDate}" },
            onNavigateBack = onNavigateBack,
            actions = {
                if (invoice != null) {
                    IconButton(onClick = { showMovementsDialog = true }) {
                        Icon(
                            imageVector = MatherramIcons.History,
                            contentDescription = "Ver movimientos",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    IconButton(onClick = { showParticipantsDialog = true }) {
                        Icon(
                            imageVector = MatherramIcons.Group,
                            contentDescription = "Ver equipo participante",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    IconButton(
                        onClick = onOpenClosureReport,
                        modifier = Modifier.testTag("invoice_detail_report_button"),
                    ) {
                        Icon(
                            imageVector = MatherramIcons.Assessment,
                            contentDescription = "Reporte y cierre",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            },
        )
        ConnectivityBanner(isOnline = isOnline)

        if (invoice == null) {
            if (itemsState is UiState.Error) {
                ErrorStateBlock(
                    message = itemsState.message,
                    onRetry = onNavigateBack,
                )
            } else {
                MatherramSkeletonList(
                    count = 4,
                    modifier = Modifier.weight(1f),
                    testTag = "invoice_detail_skeleton_list",
                )
            }
            return
        }

        val myParticipant = participants.firstOrNull { it.userId == account.userId }
        val activeParticipantsCount = participants.count { it.statusEnum.isOpen() }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(top = MatherramSpacing.sm, bottom = MatherramSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
        ) {
            val reducedMotion = LocalReducedMotion.current
            HairlineSection(backgroundColor = ext.surfaceSubtle.copy(alpha = 0.55f)) {
                Column(
                    modifier = Modifier
                        .padding(MatherramSpacing.md)
                        .animateContentSize(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion)),
                    verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val (tone, icon) = invoiceStatusStyle(invoice.statusEnum)
                        StatusTag(label = invoice.statusEnum.labelEs, tone = tone, icon = icon)
                        Text(
                            text = "${ReceptionCalculator.formatPercent(invoice.reviewProgressPercent)} revisado · ${ReceptionCalculator.formatPercent(invoice.accuracyPercent)} exactitud",
                            style = MatherramTheme.opTypography.tableNumber,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }

                    val progress = if (invoice.totalCodes > 0L) {
                        invoice.reviewedCodes.toFloat() / invoice.totalCodes.toFloat()
                    } else 0f
                    OperationalProgressBar(
                        progress = progress,
                        barColor = when {
                            invoice.discrepancyCodes > 0L && invoice.pendingCodes == 0L && invoice.partialCodes == 0L -> ext.statusIncident
                            invoice.pendingCodes == 0L && invoice.partialCodes == 0L && invoice.totalCodes > 0L -> ext.statusCorrect
                            else -> ext.brandRed
                        },
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "${invoice.reviewedCodes}/${invoice.totalCodes} cód. · ${invoice.correctCodes} OK · ${invoice.partialCodes} parc. · ${invoice.discrepancyCodes} dif.",
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.textSecondary,
                        )
                        Text(
                            text = "${movements.size} movs · $activeParticipantsCount act.",
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.textSecondary,
                        )
                    }

                    if (invoice.sourceTypeEnum == InvoiceSourceType.XML_CFDI && account.roleEnum.canImportInvoices()) {
                        TextButton(
                            enabled = isOnline,
                            onClick = { attachPdfLauncher.launch(arrayOf("application/pdf")) },
                        ) {
                            Icon(MatherramIcons.PictureAsPdf, contentDescription = null, tint = ext.brandRedText)
                            Text(" Adjuntar PDF visual", color = ext.brandRedText)
                        }
                    }

                    if (invoice.statusEnum.isOpenForCounting() && myParticipant != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            StatusTag(
                                label = if (myParticipant.statusEnum.isOpen()) {
                                    "Activo (${myParticipant.movementCount} movs)"
                                } else {
                                    "Tu parte finalizada"
                                },
                                tone = if (myParticipant.statusEnum.isOpen()) StatusTone.REVIEW else StatusTone.CORRECT,
                            )
                            if (myParticipant.statusEnum.isOpen()) {
                                TextButton(
                                    enabled = isOnline,
                                    onClick = onFinishMyParticipation,
                                    modifier = Modifier.testTag("finish_my_participation_button"),
                                ) {
                                    Text("Terminar mi parte", color = ext.brandRedText)
                                }
                            } else {
                                TextButton(
                                    enabled = isOnline,
                                    onClick = onReactivateMyParticipation,
                                ) {
                                    Text("Reincorporarme", color = ext.brandRedText)
                                }
                            }
                        }
                    }
                }
            }

            MatherramTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                label = "Buscar código o descripción",
                leadingIcon = Icons.Default.Search,
                modifier = Modifier.padding(horizontal = MatherramSpacing.md),
                trailingContent = if (searchQuery.isNotBlank()) {
                    {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(Icons.Default.Clear, contentDescription = "Limpiar")
                        }
                    }
                } else null,
                testTag = "invoice_items_search",
            )
        }

        MatherramUnderlineTabs(
            options = filterOptions,
            selectedKey = selectedFilter,
            onSelect = { selectedFilter = it },
        )

        Box(modifier = Modifier.weight(1f)) {
            when (itemsState) {
                UiState.Loading -> {
                    MatherramSkeletonList(
                        count = 4,
                        modifier = Modifier.fillMaxSize(),
                        testTag = "invoice_detail_skeleton_list",
                    )
                }
                is UiState.Error -> {
                    ErrorStateBlock(message = itemsState.message)
                }
                is UiState.Success -> {
                    val query = searchQuery.trim().lowercase()
                    val nowMs = System.currentTimeMillis()
                    val filteredItems = remember(itemsState.data, query, selectedFilter) {
                        itemsState.data.filter { item ->
                            val effectiveStatus = if (item.statusEnum == ItemCountStatus.IN_REVIEW && !item.hasActiveLock(nowMs)) {
                                if ((item.movementCount > 0L) || (item.receivedQuantity ?: 0L) > 0L) ItemCountStatus.PARTIAL
                                else ItemCountStatus.PENDING
                            } else item.statusEnum

                            val matchesFilter = selectedFilter == "ALL" || effectiveStatus.name == selectedFilter
                            val matchesQuery = query.isBlank() ||
                                item.productCode.lowercase().contains(query) ||
                                item.description.lowercase().contains(query) ||
                                (item.catalogCode1?.lowercase()?.contains(query) == true) ||
                                (item.catalogCode2?.lowercase()?.contains(query) == true)
                            matchesFilter && matchesQuery
                        }
                    }

                    if (filteredItems.isEmpty()) {
                        EmptyStateBlock(
                            title = "Sin partidas aquí",
                            description = "Prueba otro filtro o limpia la búsqueda.",
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("invoice_items_list"),
                            contentPadding = PaddingValues(vertical = MatherramSpacing.sm),
                            verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                        ) {
                            items(filteredItems, key = { it.id }) { item ->
                                val activeOtherLock = locks.firstOrNull {
                                    it.isEffectivelyActive(nowMs) &&
                                        it.lockedByUid != account.userId &&
                                        (it.itemId == item.id || it.itemId.startsWith("${item.id}__"))
                                }
                                val lockedByOther = item.isLockedByAnother(account.userId, nowMs) || activeOtherLock != null
                                val itemMoves = remember(movements, item.id) {
                                    movements.filter { it.itemId == item.id && it.status != "SUPERSEDED" }
                                }
                                InvoiceItemOperationalRow(
                                    item = item,
                                    itemMovements = itemMoves,
                                    currentUid = account.userId,
                                    lockedByOtherName = activeOtherLock?.lockedByName ?: item.lockedByName,
                                    lockedByOther = lockedByOther,
                                    canFinalizeShortage = invoice.statusEnum.isOpenForCounting() && !lockedByOther,
                                    invoiceIsClosed = invoice.statusEnum.isTerminal(),
                                    onConfirmDefinitiveShortageClick = { shortageTargetItem = item },
                                    onClick = {
                                        when {
                                            item.excludedNonInventory -> inspectedCountedItem = item
                                            lockedByOther -> lockedNoticeItem = item
                                            invoice.statusEnum.isOpenForCounting() &&
                                                (item.statusEnum == ItemCountStatus.PENDING || item.statusEnum == ItemCountStatus.PARTIAL) ->
                                                onSelectPendingItem(item)
                                            item.statusEnum.isCounted() -> inspectedCountedItem = item
                                            invoice.statusEnum.isOpenForCounting() -> onSelectPendingItem(item)
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        Surface(
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.navigationBarsPadding()) {
                HorizontalDivider(color = ext.divider)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.sm),
                    horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                ) {
                    when {
                        invoice.statusEnum == InvoiceStatus.PENDING_VALIDATION && account.roleEnum.canValidateInvoices() -> {
                            MatherramPrimaryButton(
                                text = "Autorizar recepción",
                                onClick = onApprovePendingValidation,
                                enabled = isOnline,
                                icon = MatherramIcons.TaskAlt,
                                accentStyle = true,
                                modifier = Modifier.fillMaxWidth(),
                                testTag = "invoice_validate_release_button",
                            )
                        }
                        invoice.statusEnum == InvoiceStatus.PENDING_VALIDATION -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                StatusTag(
                                    label = "Esperando autorización del supervisor",
                                    tone = StatusTone.REVIEW,
                                    icon = MatherramIcons.HourglassTop,
                                )
                            }
                        }
                        invoice.statusEnum.isOpenForCounting() -> {
                            MatherramPrimaryButton(
                                text = "Escanear producto",
                                onClick = onOpenScanner,
                                icon = MatherramIcons.QrCodeScanner,
                                accentStyle = true,
                                modifier = Modifier.weight(1f),
                                testTag = "invoice_detail_scan_button",
                            )
                            if (account.roleEnum.canCloseReceptions()) {
                                MatherramSecondaryButton(
                                    text = if (invoice.pendingCodes == 0L && invoice.partialCodes == 0L) "Cerrar" else "Reporte",
                                    onClick = onOpenClosureReport,
                                    icon = MatherramIcons.Assessment,
                                    testTag = "invoice_detail_close_button",
                                )
                            }
                        }
                        else -> {
                            MatherramSecondaryButton(
                                text = "Ver reporte y exportar",
                                onClick = onOpenClosureReport,
                                icon = MatherramIcons.Assessment,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }

    lockedNoticeItem?.let { item ->
        val locker = item.lockedByName ?: "otro compañero"
        AlertDialog(
            onDismissRequest = { lockedNoticeItem = null },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Producto ocupado", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    Text("$locker está revisando este producto ahora mismo.", style = MaterialTheme.typography.bodyMedium)
                    Text("${item.productCode} · ${item.description}", style = MaterialTheme.typography.bodySmall, color = ext.textSecondary)
                }
            },
            confirmButton = {
                if (account.roleEnum.canApproveCorrections()) {
                    TextButton(onClick = {
                        onForceReleaseLock(item)
                        lockedNoticeItem = null
                    }) { Text("Liberar", color = ext.statusIncident) }
                } else {
                    TextButton(onClick = { lockedNoticeItem = null }) { Text("Entendido", color = ext.brandRedText) }
                }
            },
            dismissButton = {
                if (account.roleEnum.canApproveCorrections()) {
                    TextButton(onClick = { lockedNoticeItem = null }) { Text("Cerrar") }
                }
            },
        )
    }

    inspectedCountedItem?.let { item ->
        var showCorrectionForm by remember(item.id) { mutableStateOf(false) }
        var propReceived by remember(item.id) { mutableStateOf((item.receivedQuantity ?: 0L).toString()) }
        var propShelf by remember(item.id) { mutableStateOf((item.shelfQuantity ?: 0L).toString()) }
        var reason by remember(item.id) { mutableStateOf("") }

        AlertDialog(
            onDismissRequest = { inspectedCountedItem = null },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text(item.productCode, style = MatherramTheme.opTypography.folio) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    Text(text = item.description, style = MaterialTheme.typography.titleSmall)
                    HorizontalDivider(color = ext.divider)
                    if (item.excludedNonInventory) {
                        StatusTag(label = "Excluido del conteo", tone = StatusTone.NEUTRAL)
                    } else {
                        Text(
                            text = "Facturado: ${item.expectedQuantity} · Recibido: ${item.receivedQuantity ?: 0} · Dif: ${formatSignedDiff(item.difference ?: 0L)}",
                            style = MatherramTheme.opTypography.tableNumber,
                        )
                        Text(
                            text = "Anaquel: ${item.shelfQuantity ?: 0} · Bodega: ${item.warehouseQuantity ?: 0}" +
                                (item.warehouseSummary?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""),
                            style = MatherramTheme.opTypography.tableNumber,
                            color = ext.textSecondary,
                        )
                        Text(
                            text = "${item.movementCount} movs · Último: ${item.countedByName ?: "—"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.textSecondary,
                        )
                    }

                    if (!showCorrectionForm && invoice?.statusEnum?.isOpenForCounting() == true && !item.excludedNonInventory) {
                        MatherramPrimaryButton(
                            text = "Agregar otro ingreso",
                            icon = Icons.Default.Add,
                            accentStyle = true,
                            onClick = {
                                inspectedCountedItem = null
                                onSelectPendingItem(item)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        val recQty = item.receivedQuantity ?: 0L
                        if (item.statusEnum == ItemCountStatus.PARTIAL && recQty in 1L until item.expectedQuantity) {
                            MatherramSecondaryButton(
                                text = "Confirmar faltante definitivo (${item.expectedQuantity - recQty} pzas)",
                                icon = MatherramIcons.WarningAmber,
                                destructive = true,
                                onClick = {
                                    inspectedCountedItem = null
                                    shortageTargetItem = item
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    if (account.roleEnum.canManageCatalog() && invoice?.statusEnum?.isOpenForCounting() == true) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            TextButton(onClick = {
                                val target = item
                                inspectedCountedItem = null
                                associateCatalogTarget = target
                            }) {
                                Icon(MatherramIcons.Link, contentDescription = null, tint = ext.brandRedText)
                                Text(" Vincular catálogo", color = ext.brandRedText)
                            }
                            TextButton(onClick = {
                                onToggleItemNonInventory(item.id, !item.excludedNonInventory, "Ajuste administrativo")
                                inspectedCountedItem = null
                            }) {
                                Text(if (item.excludedNonInventory) "Reactivar" else "No inventariable", color = ext.textSecondary)
                            }
                        }
                    }

                    if (invoice?.statusEnum?.isTerminal() == false && !item.excludedNonInventory) {
                        if (!showCorrectionForm) {
                            MatherramSecondaryButton(
                                text = "Solicitar corrección",
                                onClick = { showCorrectionForm = true },
                                icon = MatherramIcons.EditNote,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            Row(horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                                MatherramTextField(
                                    value = propReceived,
                                    onValueChange = { propReceived = it.filter(Char::isDigit) },
                                    label = "Recibido real",
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.weight(1f),
                                )
                                MatherramTextField(
                                    value = propShelf,
                                    onValueChange = { propShelf = it.filter(Char::isDigit) },
                                    label = "Anaquel real",
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            MatherramTextField(
                                value = reason,
                                onValueChange = { reason = it },
                                label = "Motivo *",
                                placeholder = "Ej. Caja adicional en tarima",
                                singleLine = false,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                if (showCorrectionForm) {
                    val rec = propReceived.toIntOrNull()
                    val sh = propShelf.toIntOrNull()
                    val valid = rec != null && sh != null && rec >= 0 && sh in 0..rec && reason.trim().length >= 5
                    TextButton(
                        enabled = valid && isOnline,
                        onClick = {
                            onRequestCorrection(item, rec!!, sh!!, reason.trim())
                            inspectedCountedItem = null
                        },
                    ) { Text("Enviar", color = ext.brandRedText) }
                } else {
                    TextButton(onClick = { inspectedCountedItem = null }) { Text("Cerrar") }
                }
            },
            dismissButton = {
                if (showCorrectionForm) {
                    TextButton(onClick = { showCorrectionForm = false }) { Text("Cancelar") }
                }
            },
        )
    }

    associateCatalogTarget?.let { target ->
        CatalogPickerDialog(
            title = "Vincular catálogo · ${target.productCode}",
            invoiceDescription = target.description,
            invoiceProviderCode = target.productCode,
            canOverrideIncompatible = false,
            catalogViewModel = catalogViewModel,
            onDismiss = { associateCatalogTarget = null },
            onSelectProduct = { prod, reason ->
                onAssociateItemCatalog(target, prod, reason)
                associateCatalogTarget = null
            },
        )
    }

    shortageTargetItem?.let { target ->
        val rec = target.receivedQuantity ?: 0L
        val missing = (target.expectedQuantity - rec).coerceAtLeast(0L)
        var shortageReason by remember(target.id) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { shortageTargetItem = null },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Confirmar faltante definitivo", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    Text(
                        text = "${target.productCode} · Recibido $rec de ${target.expectedQuantity} (faltante definitivo: $missing pzas).",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = "Las piezas ya recibidas se conservan y la partida pasa de recepción parcial a faltante definitivo.",
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.textSecondary,
                    )
                    MatherramTextField(
                        value = shortageReason,
                        onValueChange = { shortageReason = it },
                        label = "Motivo *",
                        placeholder = "Ej. Faltante confirmado por proveedor",
                        singleLine = false,
                        testTag = "detail_shortage_reason_input",
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = shortageReason.trim().length >= 4,
                    onClick = {
                        onConfirmDefinitiveShortage(target, shortageReason.trim())
                        shortageTargetItem = null
                    },
                    modifier = Modifier.testTag("detail_shortage_confirm_button"),
                ) { Text("Confirmar faltante", color = ext.brandRedText) }
            },
            dismissButton = {
                TextButton(onClick = { shortageTargetItem = null }) { Text("Cancelar") }
            },
        )
    }

    if (showMovementsDialog) {
        val fmt = remember { SimpleDateFormat("dd/MM HH:mm", Locale.forLanguageTag("es-MX")) }
        AlertDialog(
            onDismissRequest = { showMovementsDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Movimientos (${movements.size})") },
            text = {
                if (movements.isEmpty()) {
                    Text("Aún no hay conteos en esta recepción.", style = MaterialTheme.typography.bodySmall, color = ext.textSecondary)
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 340.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(movements, key = { it.id }) { mv ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.small)
                                    .background(ext.surfaceSubtle)
                                    .padding(10.dp),
                            ) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("${mv.providerCode} · ${mv.employeeName}", style = MaterialTheme.typography.labelLarge)
                                    Text(mv.createdAt?.toDate()?.let { fmt.format(it) } ?: "—", style = MaterialTheme.typography.labelSmall, color = ext.textSecondary)
                                }
                                Text(
                                    text = "Rec: ${mv.receivedQuantity} · Anaq: ${mv.shelfQuantity} · Bod: ${mv.warehouseQuantity} " +
                                        mv.allocations.joinToString(", ") { "${it.warehouseId}:${it.quantity}" },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = ext.textSecondary,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showMovementsDialog = false }) { Text("Cerrar", color = ext.brandRedText) } },
        )
    }

    if (showParticipantsDialog) {
        var closingParticipant by remember { mutableStateOf<ReceptionParticipant?>(null) }
        AlertDialog(
            onDismissRequest = { showParticipantsDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Participantes") },
            text = {
                if (participants.isEmpty()) {
                    Text("Nadie ha contado mercancía todavía.", style = MaterialTheme.typography.bodySmall, color = ext.textSecondary)
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        participants.forEach { p ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(p.displayName, style = MaterialTheme.typography.titleSmall)
                                    Text("${p.movementCount} movs · ${p.totalReceivedPieces} pzas", style = MaterialTheme.typography.labelSmall, color = ext.textSecondary)
                                }
                                StatusTag(
                                    label = p.statusEnum.labelEs,
                                    tone = if (p.statusEnum.isOpen()) StatusTone.REVIEW else StatusTone.CORRECT,
                                )
                                if (p.statusEnum.isOpen() && account.roleEnum.canApproveCorrections() && p.userId != account.userId) {
                                    TextButton(onClick = { closingParticipant = p }) {
                                        Text("Cerrar", color = ext.statusIncident)
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showParticipantsDialog = false }) { Text("Cerrar", color = ext.brandRedText) } },
        )

        closingParticipant?.let { targetP ->
            var note by remember(targetP.userId) { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = { closingParticipant = null },
                containerColor = MaterialTheme.colorScheme.surface,
                shape = MaterialTheme.shapes.large,
                title = { Text("Cerrar a ${targetP.displayName}") },
                text = {
                    MatherramTextField(
                        value = note,
                        onValueChange = { note = it },
                        label = "Motivo",
                        placeholder = "Ej. Cambio de turno",
                    )
                },
                confirmButton = {
                    TextButton(enabled = note.trim().length >= 4 && isOnline, onClick = {
                        onCloseParticipantBySupervisor(targetP.userId, note.trim())
                        closingParticipant = null
                    }) { Text("Confirmar", color = ext.brandRedText) }
                },
                dismissButton = {
                    TextButton(onClick = { closingParticipant = null }) { Text("Cancelar") }
                },
            )
        }
    }
}

@Composable
private fun InvoiceItemOperationalRow(
    item: InvoiceItem,
    itemMovements: List<ReceptionMovement>,
    currentUid: String,
    lockedByOtherName: String?,
    lockedByOther: Boolean,
    canFinalizeShortage: Boolean = false,
    invoiceIsClosed: Boolean = false,
    onConfirmDefinitiveShortageClick: () -> Unit = {},
    onClick: () -> Unit,
) {
    val ext = MatherramTheme.colors
    val hasActiveLock = item.hasActiveLock() || lockedByOther
    val agg = remember(item, itemMovements, invoiceIsClosed) {
        ReceptionCalculator.aggregateItemMovements(item, itemMovements, invoiceIsClosed = invoiceIsClosed)
    }
    val effectiveStatus = if (item.statusEnum == ItemCountStatus.IN_REVIEW && !hasActiveLock) {
        if (item.movementCount > 0L || (item.receivedQuantity ?: 0L) > 0L) ItemCountStatus.PARTIAL
        else ItemCountStatus.PENDING
    } else {
        item.statusEnum
    }

    val (tone, icon, statusLabel) = when {
        item.excludedNonInventory -> Triple(StatusTone.NEUTRAL, Icons.Default.CheckCircle, "No inv.")
        effectiveStatus == ItemCountStatus.PENDING -> Triple(StatusTone.PENDING, MatherramIcons.HourglassTop, "Pendiente")
        effectiveStatus == ItemCountStatus.PARTIAL -> Triple(
            StatusTone.REVIEW,
            MatherramIcons.HourglassTop,
            "Recepción parcial · ${item.receivedQuantity ?: 0}/${item.expectedQuantity}",
        )
        effectiveStatus == ItemCountStatus.IN_REVIEW -> Triple(
            StatusTone.REVIEW,
            if (!lockedByOther) MatherramIcons.LockOpen else Icons.Default.Lock,
            if (!lockedByOther) "Tu reserva" else "En revisión",
        )
        effectiveStatus == ItemCountStatus.EXACT -> Triple(StatusTone.CORRECT, Icons.Default.CheckCircle, "Correcto")
        else -> {
            val d = item.difference ?: agg.difference
            val label = when {
                d < 0L -> "Faltante definitivo (-${-d})"
                else -> "Sobrante (+$d)"
            }
            Triple(StatusTone.INCIDENT, MatherramIcons.ErrorOutline, label)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MatherramSpacing.md)
            .clip(MaterialTheme.shapes.medium)
            .background(if (item.excludedNonInventory) ext.surfaceSubtle else MaterialTheme.colorScheme.surface)
            .border(1.dp, ext.divider, MaterialTheme.shapes.medium)
            .clickable(onClick = onClick)
            .padding(MatherramSpacing.md)
            .testTag("invoice_item_row_${item.id}"),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = item.productCode,
                style = MatherramTheme.opTypography.productCode,
                color = MaterialTheme.colorScheme.onSurface,
            )
            StatusTag(label = statusLabel, tone = tone, icon = icon)
        }

        Text(
            text = item.description,
            style = MaterialTheme.typography.bodyMedium,
            color = if (item.excludedNonInventory) ext.textSecondary else MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )

        if (!item.matchedProductName.isNullOrBlank()) {
            Text(
                text = "Catálogo: ${item.matchedProductName}",
                style = MaterialTheme.typography.labelSmall,
                color = ext.statusCorrect,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (item.excludedNonInventory) {
                    "Excluido del conteo"
                } else if (effectiveStatus.isCounted() || effectiveStatus == ItemCountStatus.PARTIAL) {
                    "Fact. ${item.expectedQuantity} · Rec. ${item.receivedQuantity ?: 0} · Anaq. ${item.shelfQuantity ?: 0} / Bod. ${item.warehouseQuantity ?: 0}"
                } else {
                    "Facturado: ${item.expectedQuantity} ${item.unitOfMeasure ?: "PZA"}"
                },
                style = MatherramTheme.opTypography.tableNumber,
                color = if (effectiveStatus == ItemCountStatus.DISCREPANCY) ext.statusIncident else ext.textSecondary,
            )

            val metaRight = when {
                lockedByOther && !lockedByOtherName.isNullOrBlank() -> lockedByOtherName
                itemMovements.isNotEmpty() -> "${itemMovements.size} movs"
                effectiveStatus.isCounted() && !item.countedByName.isNullOrBlank() -> item.countedByName
                else -> "Pág. ${item.sourcePage}"
            }
            Text(
                text = metaRight,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontWeight = if (lockedByOther) FontWeight.SemiBold else FontWeight.Normal,
                ),
                color = if (lockedByOther) ext.statusReview else ext.textTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (canFinalizeShortage && !item.excludedNonInventory &&
            effectiveStatus == ItemCountStatus.PARTIAL &&
            (item.receivedQuantity ?: 0L) in 1L until item.expectedQuantity
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(
                    onClick = onConfirmDefinitiveShortageClick,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("item_finalize_shortage_${item.id}"),
                ) {
                    Icon(
                        imageVector = MatherramIcons.WarningAmber,
                        contentDescription = "Confirmar faltante definitivo",
                        tint = ext.statusIncident,
                    )
                    Text(" Confirmar faltante definitivo", color = ext.statusIncident)
                }
            }
        }
    }
}

private fun formatSignedDiff(diff: Long): String = when {
    diff > 0L -> "+$diff"
    else -> "$diff"
}
