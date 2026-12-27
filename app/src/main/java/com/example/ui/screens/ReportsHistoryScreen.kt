package com.example.ui.screens

import com.example.ui.theme.MatherramIcons
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.domain.model.AuditLog
import com.example.domain.model.BarcodeMapping
import com.example.domain.model.CountRecord
import com.example.domain.model.Incident
import com.example.domain.model.IncidentStatus
import com.example.domain.model.IncidentType
import com.example.domain.model.Invoice
import com.example.domain.model.ReceptionMovement
import com.example.domain.model.UserAccount
import com.example.ui.components.ConnectivityBanner
import com.example.ui.components.EmptyStateBlock
import com.example.ui.components.FilterChipBar
import com.example.ui.components.HairlineSection
import com.example.ui.components.MatherramPrimaryButton
import com.example.ui.components.MatherramSecondaryButton
import com.example.ui.components.MatherramTextField
import com.example.ui.components.MatherramTopBar
import com.example.ui.components.MatherramUnderlineTabs
import com.example.ui.components.SectionHeader
import com.example.ui.components.StatusTag
import com.example.ui.components.StatusTone
import com.example.data.repository.ReportAnalyticsSummary
import com.example.domain.catalog.WarehouseCatalog
import com.example.domain.model.WarehouseStorageAllocation
import com.example.ui.theme.MatherramSpacing
import com.example.ui.theme.MatherramTheme
import com.example.ui.viewmodel.MainViewModel
import com.example.ui.viewmodel.UiState
import java.text.SimpleDateFormat
import java.util.Locale

@Composable
fun ReportsHistoryScreen(
    account: UserAccount,
    viewModel: MainViewModel,
    onOpenInvoice: (String) -> Unit,
    hasMoreInvoices: Boolean = false,
    isLoadingMoreInvoices: Boolean = false,
    onLoadMoreInvoices: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val ext = MatherramTheme.colors
    val role = account.roleEnum
    val isOnline by viewModel.isOnline.collectAsStateWithLifecycle()
    val invoicesState by viewModel.invoicesState.collectAsStateWithLifecycle()
    val incidents by viewModel.incidents.collectAsStateWithLifecycle()
    val countRecords by viewModel.countRecords.collectAsStateWithLifecycle()
    val employeeMovements by viewModel.employeeMovementsHistory.collectAsStateWithLifecycle()
    val barcodeMappings by viewModel.barcodeMappings.collectAsStateWithLifecycle()
    val auditLogs by viewModel.auditLogs.collectAsStateWithLifecycle()
    val reportAnalytics by viewModel.reportAnalytics.collectAsStateWithLifecycle()
    val isLoadingReportAnalytics by viewModel.isLoadingReportAnalytics.collectAsStateWithLifecycle()
    val reportDateFrom by viewModel.reportDateFrom.collectAsStateWithLifecycle()
    val reportDateTo by viewModel.reportDateTo.collectAsStateWithLifecycle()
    val reportSupplierFilter by viewModel.reportSupplierFilter.collectAsStateWithLifecycle()
    val reportStatusFilter by viewModel.reportStatusFilter.collectAsStateWithLifecycle()
    val allMovementsReport by viewModel.allMovementsReport.collectAsStateWithLifecycle()
    val allMovementsHasMore by viewModel.allMovementsHasMore.collectAsStateWithLifecycle()
    val isLoadingAllMovements by viewModel.isLoadingAllMovements.collectAsStateWithLifecycle()

    val incidentsHasMore by viewModel.incidentsHasMore.collectAsStateWithLifecycle()
    val isLoadingIncidents by viewModel.isLoadingIncidents.collectAsStateWithLifecycle()
    val countRecordsHasMore by viewModel.countRecordsHasMore.collectAsStateWithLifecycle()
    val isLoadingCountRecords by viewModel.isLoadingCountRecords.collectAsStateWithLifecycle()
    val employeeMovementsHasMore by viewModel.employeeMovementsHasMore.collectAsStateWithLifecycle()
    val isLoadingEmployeeMovements by viewModel.isLoadingEmployeeMovements.collectAsStateWithLifecycle()
    val barcodeMappingsHasMore by viewModel.barcodeMappingsHasMore.collectAsStateWithLifecycle()
    val isLoadingBarcodeMappings by viewModel.isLoadingBarcodeMappings.collectAsStateWithLifecycle()
    val auditLogsHasMore by viewModel.auditLogsHasMore.collectAsStateWithLifecycle()
    val isLoadingAuditLogs by viewModel.isLoadingAuditLogs.collectAsStateWithLifecycle()

    val invoices = remember(invoicesState) { (invoicesState as? UiState.Success)?.data.orEmpty() }

    val tabOptions = remember(role) {
        buildList {
            if (role.canViewReports()) {
                add("REPORTS" to "Resumen")
                add("MY_MOVEMENTS" to "Mis mov.")
                add("INCIDENTS" to "Incidencias")
                add("BARCODES" to "Códigos")
                add("AUDIT" to "Auditoría")
            } else {
                add("MY_MOVEMENTS" to "Movimientos")
                add("MY_COUNTS" to "Conteos")
                add("INCIDENTS" to "Incidencias")
                add("BARCODES" to "Códigos")
            }
        }
    }
    var selectedTab by remember(role) { mutableStateOf(tabOptions.first().first) }
    var resolvingIncident by remember { mutableStateOf<Pair<Incident, String>?>(null) }
    var showAddBarcodeDialog by remember { mutableStateOf(false) }
    var editingBarcodeMapping by remember { mutableStateOf<BarcodeMapping?>(null) }

    LaunchedEffect(selectedTab) {
        viewModel.loadReportsTabIfNeeded(selectedTab)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        MatherramTopBar(
            title = if (role.canViewReports()) "Reportes" else "Historial",
            subtitle = if (role.canViewReports()) "Resumen, incidencias y auditoría" else "Tus movimientos recientes",
            actions = {
                IconButton(
                    onClick = { viewModel.refreshReportsTab(selectedTab) },
                    enabled = isOnline,
                    modifier = Modifier.testTag("reports_refresh_tab_button"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "Actualizar",
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
                if (selectedTab == "REPORTS" && role.canViewReports() && invoices.isNotEmpty()) {
                    MatherramSecondaryButton(
                        text = "CSV",
                        icon = MatherramIcons.Download,
                        onClick = { viewModel.exportConsolidatedCsv(invoices) },
                        testTag = "export_consolidated_csv_button",
                    )
                } else if (selectedTab == "BARCODES" && role.canManageBarcodes()) {
                    MatherramPrimaryButton(
                        text = "Agregar",
                        icon = MatherramIcons.AddLink,
                        accentStyle = true,
                        enabled = isOnline,
                        onClick = { showAddBarcodeDialog = true },
                        testTag = "add_barcode_mapping_button",
                    )
                }
            },
        )
        ConnectivityBanner(isOnline = isOnline)

        MatherramUnderlineTabs(
            options = tabOptions,
            selectedKey = selectedTab,
            onSelect = { selectedTab = it },
        )

        when (selectedTab) {
            "REPORTS" -> ConsolidatedReportsTab(
                invoices = invoices,
                incidents = incidents,
                countRecords = countRecords,
                analytics = reportAnalytics,
                isLoadingAnalytics = isLoadingReportAnalytics,
                dateFrom = reportDateFrom,
                dateTo = reportDateTo,
                supplierFilter = reportSupplierFilter,
                statusFilter = reportStatusFilter,
                allMovements = allMovementsReport,
                allMovementsHasMore = allMovementsHasMore,
                isLoadingMovements = isLoadingAllMovements,
                isOnline = isOnline,
                onApplyFilters = { from, to, supplier, status ->
                    viewModel.updateReportFilters(
                        dateFrom = from,
                        dateTo = to,
                        supplier = supplier,
                        status = status,
                    )
                },
                onLoadMoreMovements = { viewModel.loadMoreReportsTab("REPORTS") },
                hasMoreInvoices = hasMoreInvoices,
                isLoadingMoreInvoices = isLoadingMoreInvoices,
                onLoadMoreInvoices = onLoadMoreInvoices,
                onOpenInvoice = onOpenInvoice,
            )
            "MY_MOVEMENTS" -> EmployeeMovementsTab(
                movements = employeeMovements,
                hasMore = employeeMovementsHasMore,
                isLoading = isLoadingEmployeeMovements,
                isOnline = isOnline,
                onLoadMore = { viewModel.loadMoreReportsTab("MY_MOVEMENTS") },
                onOpenInvoice = onOpenInvoice,
            )
            "MY_COUNTS" -> EmployeeHistoryTab(
                account = account,
                records = countRecords,
                hasMore = countRecordsHasMore,
                isLoading = isLoadingCountRecords,
                isOnline = isOnline,
                onLoadMore = { viewModel.loadMoreReportsTab("MY_COUNTS") },
                onOpenInvoice = onOpenInvoice,
            )
            "INCIDENTS" -> IncidentsTab(
                incidents = incidents,
                canApprove = role.canApproveCorrections(),
                isOnline = isOnline,
                hasMore = incidentsHasMore,
                isLoading = isLoadingIncidents,
                onLoadMore = { viewModel.loadMoreReportsTab("INCIDENTS") },
                onAction = { inc, action -> resolvingIncident = inc to action },
            )
            "BARCODES" -> BarcodeCatalogTab(
                mappings = barcodeMappings,
                canEdit = role.canManageBarcodes() && isOnline,
                hasMore = barcodeMappingsHasMore,
                isLoading = isLoadingBarcodeMappings,
                isOnline = isOnline,
                onLoadMore = { viewModel.loadMoreReportsTab("BARCODES") },
                onEditMapping = { mapping -> editingBarcodeMapping = mapping },
            )
            "AUDIT" -> AuditLogTab(
                logs = auditLogs,
                hasMore = auditLogsHasMore,
                isLoading = isLoadingAuditLogs,
                isOnline = isOnline,
                onLoadMore = { viewModel.loadMoreReportsTab("AUDIT") },
            )
        }
    }

    val actionTarget = resolvingIncident
    if (actionTarget != null) {
        val (incident, actionType) = actionTarget
        var note by remember(incident.id) { mutableStateOf("") }
        var warehouseIdInput by remember(incident.id) { mutableStateOf("") }
        var warehouseQtyInput by remember(incident.id) {
            mutableStateOf(
                ((incident.proposedReceivedQuantity ?: 0L) - (incident.proposedShelfQuantity ?: 0L))
                    .coerceAtLeast(0L)
                    .takeIf { it > 0L }
                    ?.toString()
                    .orEmpty(),
            )
        }
        val proposedWarehousePieces = ((incident.proposedReceivedQuantity ?: 0L) - (incident.proposedShelfQuantity ?: 0L))
            .coerceAtLeast(0L)
            .toInt()
        val parsedWarehouse = WarehouseCatalog.findById(warehouseIdInput.trim().uppercase(Locale.ROOT))
        val parsedWarehouseQty = warehouseQtyInput.toIntOrNull() ?: 0
        val title = when (actionType) {
            "APPROVE_CORRECTION" -> "Autorizar corrección"
            "REJECT" -> "Rechazar solicitud"
            else -> "Marcar como atendida"
        }
        AlertDialog(
            onDismissRequest = { resolvingIncident = null },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text(title, style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    Text(
                        text = "${incident.invoiceFolio} · ${incident.productCode}",
                        style = MatherramTheme.opTypography.productCode,
                    )
                    if (actionType == "APPROVE_CORRECTION") {
                        Text(
                            text = "Nuevo conteo: ${incident.proposedReceivedQuantity ?: 0} recibidas · " +
                                "${incident.proposedShelfQuantity ?: 0} anaquel · $proposedWarehousePieces bodega.",
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.textSecondary,
                        )
                        if (proposedWarehousePieces > 0) {
                            Row(horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                                MatherramTextField(
                                    value = warehouseIdInput,
                                    onValueChange = { warehouseIdInput = it.uppercase(Locale.ROOT) },
                                    label = "Bodega (opc. M1–M1000)",
                                    placeholder = "Ej. M14",
                                    modifier = Modifier.weight(1f),
                                )
                                MatherramTextField(
                                    value = warehouseQtyInput,
                                    onValueChange = { warehouseQtyInput = it.filter(Char::isDigit) },
                                    label = "Piezas",
                                    modifier = Modifier.weight(0.75f),
                                )
                            }
                            if (warehouseIdInput.isNotBlank() && parsedWarehouse == null) {
                                Text(
                                    text = "Clave de bodega inválida (usa M1 a M1000).",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ext.statusIncident,
                                )
                            }
                        }
                    }
                    MatherramTextField(
                        value = note,
                        onValueChange = { note = it },
                        label = "Nota",
                        placeholder = "Comentario breve",
                        singleLine = false,
                    )
                }
            },
            confirmButton = {
                val invalidWarehouseEntry = actionType == "APPROVE_CORRECTION" &&
                    proposedWarehousePieces > 0 &&
                    warehouseIdInput.isNotBlank() &&
                    (parsedWarehouse == null || parsedWarehouseQty <= 0 || parsedWarehouseQty > proposedWarehousePieces)
                TextButton(
                    enabled = !invalidWarehouseEntry,
                    onClick = {
                        when (actionType) {
                            "APPROVE_CORRECTION" -> {
                                val allocs = if (parsedWarehouse != null && parsedWarehouseQty > 0) {
                                    listOf(
                                        WarehouseStorageAllocation(
                                            warehouseId = parsedWarehouse.id,
                                            warehouseName = parsedWarehouse.displayName,
                                            quantity = parsedWarehouseQty.toLong(),
                                        ),
                                    )
                                } else {
                                    emptyList()
                                }
                                viewModel.approveCorrection(incident, note.trim(), allocs)
                            }
                            "REJECT" -> viewModel.resolveIncident(incident.id, IncidentStatus.REJECTED, note.trim())
                            else -> viewModel.resolveIncident(incident.id, IncidentStatus.RESOLVED, note.trim())
                        }
                        resolvingIncident = null
                    },
                ) { Text("Confirmar", color = ext.brandRedText) }
            },
            dismissButton = {
                TextButton(onClick = { resolvingIncident = null }) { Text("Cancelar") }
            },
        )
    }

    if (showAddBarcodeDialog || editingBarcodeMapping != null) {
        val existingMap = editingBarcodeMapping
        var barcode by remember(existingMap) { mutableStateOf(existingMap?.barcode.orEmpty()) }
        var internalCode by remember(existingMap) { mutableStateOf(existingMap?.internalCode.orEmpty()) }
        var description by remember(existingMap) { mutableStateOf(existingMap?.productDescription.orEmpty()) }
        var supplier by remember(existingMap) { mutableStateOf(existingMap?.supplierName.orEmpty()) }
        var unit by remember(existingMap) { mutableStateOf(existingMap?.unitOfMeasure ?: "PZA") }
        var presentation by remember(existingMap) { mutableStateOf(existingMap?.presentation.orEmpty()) }

        AlertDialog(
            onDismissRequest = {
                showAddBarcodeDialog = false
                editingBarcodeMapping = null
            },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = {
                Text(
                    text = if (existingMap != null) "Editar código" else "Vincular código de barras",
                    style = MaterialTheme.typography.titleLarge,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    MatherramTextField(
                        value = barcode,
                        onValueChange = { barcode = it },
                        label = "Código de barras",
                        enabled = existingMap == null,
                    )
                    MatherramTextField(value = internalCode, onValueChange = { internalCode = it }, label = "Código de factura")
                    MatherramTextField(value = description, onValueChange = { description = it }, label = "Descripción")
                    MatherramTextField(value = supplier, onValueChange = { supplier = it }, label = "Proveedor (opcional)")
                    Row(horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                        MatherramTextField(value = unit, onValueChange = { unit = it }, label = "Unidad", modifier = Modifier.weight(1f))
                        MatherramTextField(value = presentation, onValueChange = { presentation = it }, label = "Presentación", modifier = Modifier.weight(1f))
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = barcode.isNotBlank() && internalCode.isNotBlank() && description.isNotBlank(),
                    onClick = {
                        viewModel.saveBarcodeEquivalence(
                            barcode = barcode.trim(),
                            barcodeFormat = existingMap?.barcodeFormat ?: "MANUAL",
                            internalCode = internalCode.trim(),
                            productDescription = description.trim(),
                            supplierName = supplier.trim().ifBlank { null },
                            unitOfMeasure = unit.trim().ifBlank { null },
                            presentation = presentation.trim().ifBlank { null },
                            onSaved = {
                                showAddBarcodeDialog = false
                                editingBarcodeMapping = null
                            },
                        )
                    },
                ) { Text("Guardar", color = ext.brandRed) }
            },
            dismissButton = {
                TextButton(onClick = {
                    showAddBarcodeDialog = false
                    editingBarcodeMapping = null
                }) { Text("Cancelar") }
            },
        )
    }
}

@Composable
private fun ConsolidatedReportsTab(
    invoices: List<Invoice>,
    incidents: List<Incident>,
    countRecords: List<CountRecord>,
    analytics: ReportAnalyticsSummary,
    isLoadingAnalytics: Boolean,
    dateFrom: String,
    dateTo: String,
    supplierFilter: String,
    statusFilter: String?,
    allMovements: List<ReceptionMovement>,
    allMovementsHasMore: Boolean,
    isLoadingMovements: Boolean,
    isOnline: Boolean,
    onApplyFilters: (dateFrom: String, dateTo: String, supplier: String, status: String?) -> Unit,
    onLoadMoreMovements: () -> Unit,
    hasMoreInvoices: Boolean = false,
    isLoadingMoreInvoices: Boolean = false,
    onLoadMoreInvoices: () -> Unit = {},
    onOpenInvoice: (String) -> Unit,
) {
    val ext = MatherramTheme.colors
    var draftFrom by remember(dateFrom) { mutableStateOf(dateFrom) }
    var draftTo by remember(dateTo) { mutableStateOf(dateTo) }
    var draftSupplier by remember(supplierFilter) { mutableStateOf(supplierFilter) }
    var showDateFilters by remember { mutableStateOf(dateFrom.isNotBlank() || dateTo.isNotBlank() || supplierFilter.isNotBlank()) }

    val hasAnyFilter = dateFrom.isNotBlank() || dateTo.isNotBlank() || supplierFilter.isNotBlank() || !statusFilter.isNullOrBlank()
    val useServerMetrics = analytics.invoicesCount > 0L || analytics.movementsCount > 0L || hasAnyFilter

    val invoicesCountDisplay = if (useServerMetrics) analytics.invoicesCount else invoices.size.toLong()
    val totalShortage = if (useServerMetrics) analytics.totalShortagePieces else remember(invoices) { invoices.sumOf { it.totalShortagePieces } }
    val totalOverage = if (useServerMetrics) analytics.totalOveragePieces else remember(invoices) { invoices.sumOf { it.totalOveragePieces } }
    val totalShelf = if (useServerMetrics) analytics.totalShelfPieces else remember(invoices) { invoices.sumOf { it.totalShelfPieces } }
    val totalWarehouse = if (useServerMetrics) analytics.totalWarehousePieces else remember(invoices) { invoices.sumOf { it.totalWarehousePieces } }
    val unbilledCount = remember(incidents) { incidents.count { it.typeEnum == IncidentType.UNBILLED_MERCHANDISE } }

    val employeeStats = remember(countRecords) {
        countRecords
            .groupBy { it.employeeUid }
            .map { (_, recs) ->
                val name = recs.firstOrNull()?.employeeName.orEmpty()
                Triple(name, recs.size, recs.sumOf { it.receivedQuantity })
            }
            .sortedByDescending { it.second }
    }
    val fmt = remember { SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.forLanguageTag("es-MX")) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("reports_general_lazy_column"),
        contentPadding = PaddingValues(top = MatherramSpacing.xs, bottom = MatherramSpacing.xl),
        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
    ) {
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                ) {
                    FilterChipBar(
                        options = listOf(
                            "ALL" to "Todas",
                            "IN_PROGRESS" to "En curso",
                            "CLOSED_CLEAN" to "Cerradas",
                            "CLOSED_WITH_INCIDENTS" to "Con incidencias",
                        ),
                        selectedKey = statusFilter ?: "ALL",
                        onSelect = { key ->
                            onApplyFilters(draftFrom, draftTo, draftSupplier, key.takeIf { it != "ALL" })
                        },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = { showDateFilters = !showDateFilters },
                        modifier = Modifier.testTag("reports_toggle_filters_button"),
                    ) {
                        Text(
                            text = if (showDateFilters) "Ocultar filtros por fecha/proveedor" else "Filtrar por fecha o proveedor",
                            color = ext.brandRedText,
                        )
                    }
                    if (hasAnyFilter) {
                        TextButton(
                            onClick = {
                                draftFrom = ""
                                draftTo = ""
                                draftSupplier = ""
                                onApplyFilters("", "", "", null)
                            },
                            modifier = Modifier.testTag("reports_clear_filters_button"),
                        ) {
                            Text("Limpiar", color = ext.textSecondary)
                        }
                    }
                }
                if (showDateFilters) {
                    Row(horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                        MatherramTextField(
                            value = draftFrom,
                            onValueChange = { draftFrom = it },
                            label = "Desde (YYYY-MM-DD)",
                            placeholder = "2026-12-01",
                            modifier = Modifier.weight(1f),
                        )
                        MatherramTextField(
                            value = draftTo,
                            onValueChange = { draftTo = it },
                            label = "Hasta (YYYY-MM-DD)",
                            placeholder = "2026-12-31",
                            modifier = Modifier.weight(1f),
                        )
                    }
                    MatherramTextField(
                        value = draftSupplier,
                        onValueChange = { draftSupplier = it },
                        label = "Proveedor (opcional)",
                        placeholder = "Nombre o razón social",
                    )
                    MatherramPrimaryButton(
                        text = "Aplicar filtros",
                        enabled = isOnline && !isLoadingAnalytics,
                        onClick = { onApplyFilters(draftFrom, draftTo, draftSupplier, statusFilter) },
                        modifier = Modifier.fillMaxWidth(),
                        testTag = "reports_apply_filters_button",
                    )
                }
            }
            HorizontalDivider(color = ext.divider)
        }

        item {
            SectionHeader(
                title = "Resumen general",
                trailingText = if (isLoadingAnalytics) "Actualizando…" else if (useServerMetrics) "${analytics.movementsCount} mov." else null,
            )
            HairlineSection {
                Column(
                    modifier = Modifier.padding(MatherramSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.md)) {
                        CompactStat("Facturas", invoicesCountDisplay.toString(), Modifier.weight(1f))
                        CompactStat("Faltantes", "$totalShortage pzas", Modifier.weight(1f), highlightError = totalShortage > 0L)
                        CompactStat("Sobrantes", "$totalOverage pzas", Modifier.weight(1f), highlightError = totalOverage > 0L)
                    }
                    HorizontalDivider(color = ext.divider)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.md)) {
                        CompactStat("Anaquel", "$totalShelf pzas", Modifier.weight(1f))
                        CompactStat("Bodega", "$totalWarehouse pzas", Modifier.weight(1f))
                        CompactStat(
                            label = if (useServerMetrics) "Incid. abiertas" else "No facturada",
                            value = (if (useServerMetrics) analytics.openIncidentsCount else unbilledCount.toLong()).toString(),
                            modifier = Modifier.weight(1f),
                            highlightError = (if (useServerMetrics) analytics.openIncidentsCount else unbilledCount.toLong()) > 0L,
                        )
                    }
                }
            }
        }

        if (employeeStats.isNotEmpty()) {
            item {
                SectionHeader(title = "Actividad del equipo")
                HairlineSection {
                    employeeStats.forEachIndexed { idx, (name, counts, pieces) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.sm),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(name.ifBlank { "Personal" }, style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = "$counts reg. · $pieces pzas",
                                style = MatherramTheme.opTypography.tableNumber,
                                color = ext.textSecondary,
                            )
                        }
                        if (idx < employeeStats.lastIndex) HorizontalDivider(color = ext.divider)
                    }
                }
            }
        }

        if (allMovements.isNotEmpty() || isLoadingMovements) {
            item {
                SectionHeader(title = "Movimientos recientes", trailingText = "${allMovements.size}")
            }
            items(allMovements, key = { "rep_mv_${it.id.ifBlank { it.operationId }}" }) { mv ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = MatherramSpacing.md)
                        .clip(MaterialTheme.shapes.medium)
                        .background(MaterialTheme.colorScheme.surface)
                        .border(1.dp, ext.divider, MaterialTheme.shapes.medium)
                        .padding(MatherramSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("${mv.invoiceFolio} · ${mv.providerCode}", style = MatherramTheme.opTypography.productCode)
                        StatusTag(label = "${mv.receivedQuantity} pzas", tone = StatusTone.CORRECT)
                    }
                    Text(mv.invoiceDescription, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${mv.employeeName} · ${mv.createdAt?.toDate()?.let { fmt.format(it) } ?: "Reciente"}",
                            style = MaterialTheme.typography.labelSmall,
                            color = ext.textTertiary,
                        )
                        TextButton(onClick = { onOpenInvoice(mv.invoiceId) }) {
                            Text("Abrir", color = ext.brandRedText)
                        }
                    }
                }
            }
            if (allMovementsHasMore || isLoadingMovements) {
                item(key = "reports_movements_load_more") {
                    PaginationFooterRow(
                        hasMore = allMovementsHasMore,
                        isLoading = isLoadingMovements,
                        isOnline = isOnline,
                        onLoadMore = onLoadMoreMovements,
                        testTag = "reports_movements_load_more_button",
                    )
                }
            }
        }

        item {
            SectionHeader(title = "Recepciones", trailingText = "${invoices.size}")
        }
        if (invoices.isEmpty()) {
            item {
                EmptyStateBlock(
                    title = "Sin recepciones aún",
                    description = "Las facturas cargadas aparecerán aquí.",
                )
            }
        } else {
            items(invoices, key = { it.id }) { inv ->
                OperationalInvoiceRow(
                    invoice = inv,
                    onClick = { onOpenInvoice(inv.id) },
                )
            }
            if (hasMoreInvoices || isLoadingMoreInvoices) {
                item(key = "reports_invoices_load_more") {
                    PaginationFooterRow(
                        hasMore = hasMoreInvoices,
                        isLoading = isLoadingMoreInvoices,
                        isOnline = isOnline,
                        onLoadMore = onLoadMoreInvoices,
                        testTag = "reports_invoices_load_more_button",
                    )
                }
            }
        }
    }
}

@Composable
private fun EmployeeHistoryTab(
    account: UserAccount,
    records: List<CountRecord>,
    hasMore: Boolean,
    isLoading: Boolean,
    isOnline: Boolean,
    onLoadMore: () -> Unit,
    onOpenInvoice: (String) -> Unit,
) {
    val ext = MatherramTheme.colors
    val myRecords = remember(records, account.userId) {
        records.filter { it.employeeUid == account.userId }
    }
    if (myRecords.isEmpty() && !isLoading) {
        EmptyStateBlock(
            title = "Sin conteos aún",
            description = "Los productos que cuentes aparecerán aquí.",
            icon = MatherramIcons.History,
        )
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = MatherramSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
    ) {
        items(myRecords, key = { it.id }) { rec ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MatherramSpacing.md)
                    .clip(MaterialTheme.shapes.medium)
                    .background(MaterialTheme.colorScheme.surface)
                    .border(1.dp, ext.divider, MaterialTheme.shapes.medium)
                    .padding(MatherramSpacing.md),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("${rec.invoiceFolio} · ${rec.productCode}", style = MatherramTheme.opTypography.productCode)
                    StatusTag(
                        label = if (rec.difference == 0L) "Correcto" else "Dif ${rec.difference}",
                        tone = if (rec.difference == 0L) StatusTone.CORRECT else StatusTone.INCIDENT,
                    )
                }
                Text(rec.productDescription, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Rec ${rec.receivedQuantity} (Esp ${rec.expectedQuantity}) · Anaq ${rec.shelfQuantity} · Bod ${rec.warehouseQuantity}",
                        style = MatherramTheme.opTypography.tableNumber,
                        color = ext.textSecondary,
                    )
                    TextButton(onClick = { onOpenInvoice(rec.invoiceId) }) {
                        Text("Abrir", color = ext.brandRed)
                    }
                }
            }
        }
        if (hasMore || isLoading) {
            item {
                PaginationFooterRow(
                    hasMore = hasMore,
                    isLoading = isLoading,
                    isOnline = isOnline,
                    onLoadMore = onLoadMore,
                    testTag = "counts_load_more_button",
                )
            }
        }
    }
}

@Composable
private fun EmployeeMovementsTab(
    movements: List<ReceptionMovement>,
    hasMore: Boolean,
    isLoading: Boolean,
    isOnline: Boolean,
    onLoadMore: () -> Unit,
    onOpenInvoice: (String) -> Unit,
) {
    val ext = MatherramTheme.colors
    val fmt = remember { SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.forLanguageTag("es-MX")) }
    if (movements.isEmpty() && !isLoading) {
        EmptyStateBlock(
            title = "Sin movimientos aún",
            description = "Tus conteos y envíos a bodega aparecerán aquí.",
            icon = MatherramIcons.History,
        )
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = MatherramSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
    ) {
        items(movements, key = { it.id.ifBlank { it.operationId } }) { mv ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MatherramSpacing.md)
                    .clip(MaterialTheme.shapes.medium)
                    .background(MaterialTheme.colorScheme.surface)
                    .border(1.dp, ext.divider, MaterialTheme.shapes.medium)
                    .padding(MatherramSpacing.md),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("${mv.invoiceFolio} · ${mv.providerCode}", style = MatherramTheme.opTypography.productCode)
                    StatusTag(
                        label = "${mv.receivedQuantity} pzas",
                        tone = StatusTone.CORRECT,
                    )
                }
                Text(mv.invoiceDescription, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val whSummary = mv.allocations.joinToString(", ") { "${it.warehouseId}: ${it.quantity}" }
                Text(
                    text = "Anaquel ${mv.shelfQuantity} · Bodegas ${mv.warehouseQuantity}" +
                        (if (whSummary.isNotBlank()) " ($whSummary)" else ""),
                    style = MatherramTheme.opTypography.tableNumber,
                    color = ext.textSecondary,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = mv.createdAt?.toDate()?.let { fmt.format(it) } ?: "Reciente",
                        style = MaterialTheme.typography.labelSmall,
                        color = ext.textTertiary,
                    )
                    TextButton(onClick = { onOpenInvoice(mv.invoiceId) }) {
                        Text("Abrir", color = ext.brandRed)
                    }
                }
            }
        }
        if (hasMore || isLoading) {
            item {
                PaginationFooterRow(
                    hasMore = hasMore,
                    isLoading = isLoading,
                    isOnline = isOnline,
                    onLoadMore = onLoadMore,
                    testTag = "movements_load_more_button",
                )
            }
        }
    }
}

@Composable
private fun IncidentsTab(
    incidents: List<Incident>,
    canApprove: Boolean,
    isOnline: Boolean,
    hasMore: Boolean,
    isLoading: Boolean,
    onLoadMore: () -> Unit,
    onAction: (Incident, String) -> Unit,
) {
    val ext = MatherramTheme.colors
    var categoryFilter by remember { mutableStateOf("ALL") }
    val filteredIncidents = remember(incidents, categoryFilter) {
        if (categoryFilter == "ALL") incidents else incidents.filter { it.category == categoryFilter }
    }
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = MatherramSpacing.md, vertical = 2.dp),
        ) {
            FilterChipBar(
                options = listOf(
                    "ALL" to "Todas (${incidents.size})",
                    "SUPPLIER_VARIANCE" to "Proveedor",
                    "CAPTURE_ERROR" to "Correcciones",
                    "CATALOG_REVIEW" to "Catálogo",
                ),
                selectedKey = categoryFilter,
                onSelect = { categoryFilter = it },
            )
        }
        HorizontalDivider(color = ext.divider)
        if (filteredIncidents.isEmpty() && !isLoading) {
            EmptyStateBlock(
                title = "Sin incidencias",
                description = "Todo está al corriente en esta categoría.",
                icon = MatherramIcons.TaskAlt,
            )
            return
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(vertical = MatherramSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
        ) {
            items(filteredIncidents, key = { it.id }) { inc ->
                val tone = when (inc.statusEnum) {
                    IncidentStatus.OPEN -> StatusTone.INCIDENT
                    IncidentStatus.APPROVED, IncidentStatus.RESOLVED -> StatusTone.CORRECT
                    IncidentStatus.REJECTED -> StatusTone.PENDING
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = MatherramSpacing.md)
                        .clip(MaterialTheme.shapes.medium)
                        .background(MaterialTheme.colorScheme.surface)
                        .border(1.dp, ext.divider, MaterialTheme.shapes.medium)
                        .padding(MatherramSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("${inc.invoiceFolio} · ${inc.productCode}", style = MatherramTheme.opTypography.productCode)
                        StatusTag(label = inc.statusEnum.labelEs, tone = tone, icon = MatherramIcons.ReportProblem)
                    }
                    Text(
                        text = inc.typeEnum.labelEs + (inc.productDescription?.let { " · $it" } ?: ""),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(inc.reason, style = MaterialTheme.typography.bodySmall, color = ext.textSecondary)
                    if (inc.typeEnum == IncidentType.CORRECTION_REQUEST) {
                        Text(
                            text = "Propuesta: Rec ${inc.proposedReceivedQuantity ?: 0} · Anaq ${inc.proposedShelfQuantity ?: 0} · Bod ${inc.proposedWarehouseQuantity ?: 0}",
                            style = MatherramTheme.opTypography.tableNumber,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Text(
                        text = "Reportó: ${inc.reportedByName}" + (inc.resolvedByName?.let { " · Atendió: $it" } ?: ""),
                        style = MaterialTheme.typography.labelSmall,
                        color = ext.textTertiary,
                    )
                    if (!inc.evidencePhotoUri.isNullOrBlank()) {
                        StatusTag(
                            label = "Con foto adjunta",
                            tone = StatusTone.NEUTRAL,
                        )
                    }
                    if (canApprove && inc.statusEnum == IncidentStatus.OPEN) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                        ) {
                            if (inc.typeEnum == IncidentType.CORRECTION_REQUEST) {
                                MatherramPrimaryButton(
                                    text = "Autorizar",
                                    icon = Icons.Default.CheckCircle,
                                    accentStyle = true,
                                    enabled = isOnline,
                                    onClick = { onAction(inc, "APPROVE_CORRECTION") },
                                    modifier = Modifier.weight(1f),
                                )
                                MatherramSecondaryButton(
                                    text = "Rechazar",
                                    icon = Icons.Default.Close,
                                    destructive = true,
                                    enabled = isOnline,
                                    onClick = { onAction(inc, "REJECT") },
                                    modifier = Modifier.weight(1f),
                                )
                            } else {
                                MatherramSecondaryButton(
                                    text = "Marcar atendida",
                                    icon = MatherramIcons.TaskAlt,
                                    enabled = isOnline,
                                    onClick = { onAction(inc, "RESOLVE") },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }
            if (hasMore || isLoading) {
                item {
                    PaginationFooterRow(
                        hasMore = hasMore,
                        isLoading = isLoading,
                        isOnline = isOnline,
                        onLoadMore = onLoadMore,
                        testTag = "incidents_load_more_button",
                    )
                }
            }
        }
    }
}

@Composable
private fun BarcodeCatalogTab(
    mappings: List<BarcodeMapping>,
    canEdit: Boolean,
    hasMore: Boolean,
    isLoading: Boolean,
    isOnline: Boolean,
    onLoadMore: () -> Unit,
    onEditMapping: (BarcodeMapping) -> Unit,
) {
    val ext = MatherramTheme.colors
    if (mappings.isEmpty() && !isLoading) {
        EmptyStateBlock(
            title = "Sin códigos vinculados",
            description = "Los códigos de barras asociados a productos de factura aparecerán aquí.",
            icon = MatherramIcons.QrCode2,
        )
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = MatherramSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
    ) {
        items(mappings, key = { it.id }) { map ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MatherramSpacing.md)
                    .clip(MaterialTheme.shapes.medium)
                    .background(MaterialTheme.colorScheme.surface)
                    .border(1.dp, ext.divider, MaterialTheme.shapes.medium)
                    .then(
                        if (canEdit) Modifier.clickable { onEditMapping(map) }
                        else Modifier,
                    )
                    .padding(MatherramSpacing.md),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(map.barcode, style = MatherramTheme.opTypography.folio)
                    StatusTag(label = "→ ${map.internalCode}", tone = StatusTone.NEUTRAL)
                }
                Text(map.productDescription, style = MaterialTheme.typography.bodySmall)
                Text(
                    text = listOfNotNull(
                        map.supplierName,
                        map.unitOfMeasure,
                        map.presentation,
                        "Verificó: ${map.verifiedByName}",
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = ext.textTertiary,
                )
            }
        }
        if (hasMore || isLoading) {
            item {
                PaginationFooterRow(
                    hasMore = hasMore,
                    isLoading = isLoading,
                    isOnline = isOnline,
                    onLoadMore = onLoadMore,
                    testTag = "barcodes_load_more_button",
                )
            }
        }
    }
}

@Composable
private fun AuditLogTab(
    logs: List<AuditLog>,
    hasMore: Boolean,
    isLoading: Boolean,
    isOnline: Boolean,
    onLoadMore: () -> Unit,
) {
    val ext = MatherramTheme.colors
    if (logs.isEmpty() && !isLoading) {
        EmptyStateBlock(
            title = "Sin registros aún",
            description = "Los movimientos y cambios importantes quedarán anotados aquí.",
            icon = MatherramIcons.History,
        )
        return
    }
    val fmt = remember { SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.forLanguageTag("es-MX")) }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = MatherramSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
    ) {
        items(logs, key = { it.id }) { log ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MatherramSpacing.md)
                    .clip(MaterialTheme.shapes.medium)
                    .background(MaterialTheme.colorScheme.surface)
                    .border(1.dp, ext.divider, MaterialTheme.shapes.medium)
                    .padding(MatherramSpacing.md),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(log.action, style = MatherramTheme.opTypography.productCode)
                    Text(
                        text = log.createdAt?.toDate()?.let { fmt.format(it) } ?: "—",
                        style = MaterialTheme.typography.labelSmall,
                        color = ext.textSecondary,
                    )
                }
                Text(log.summary, style = MaterialTheme.typography.bodySmall)
                Text(
                    text = "${log.actorName} (${log.actorRole})",
                    style = MaterialTheme.typography.labelSmall,
                    color = ext.textTertiary,
                )
            }
        }
        if (hasMore || isLoading) {
            item {
                PaginationFooterRow(
                    hasMore = hasMore,
                    isLoading = isLoading,
                    isOnline = isOnline,
                    onLoadMore = onLoadMore,
                    testTag = "audit_load_more_button",
                )
            }
        }
    }
}

@Composable
private fun PaginationFooterRow(
    hasMore: Boolean,
    isLoading: Boolean,
    isOnline: Boolean,
    onLoadMore: () -> Unit,
    testTag: String,
) {
    val ext = MatherramTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.sm),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isLoading) {
            CircularProgressIndicator(color = ext.brandRed)
        } else if (hasMore) {
            MatherramSecondaryButton(
                text = "Cargar más",
                enabled = isOnline,
                onClick = onLoadMore,
                testTag = testTag,
            )
        }
    }
}

@Composable
private fun CompactStat(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    highlightError: Boolean = false,
) {
    val ext = MatherramTheme.colors
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = ext.textSecondary)
        Text(
            text = value,
            style = MatherramTheme.opTypography.tableNumber,
            color = if (highlightError) ext.statusIncident else MaterialTheme.colorScheme.onSurface,
        )
    }
}
