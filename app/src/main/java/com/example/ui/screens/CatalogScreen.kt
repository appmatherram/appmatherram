package com.example.ui.screens

import com.example.ui.theme.MatherramIcons
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.domain.model.CatalogSyncPhase
import com.example.domain.model.MasterProduct
import com.example.domain.model.UserAccount
import com.example.ui.components.ConnectivityBanner
import com.example.ui.components.EmptyStateBlock
import com.example.ui.components.ErrorStateBlock
import com.example.ui.components.MatherramIndeterminateProgressBar
import com.example.ui.components.MatherramOperationConfirmBanner
import com.example.ui.components.MatherramPrimaryButton
import com.example.ui.components.MatherramSecondaryButton
import com.example.ui.components.MatherramSegmentedControl
import com.example.ui.components.MatherramSkeletonList
import com.example.ui.components.MatherramTextField
import com.example.ui.components.MatherramTopBar
import com.example.ui.components.SectionHeader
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
fun CatalogScreen(
    account: UserAccount,
    catalogViewModel: CatalogAndSearchViewModel,
    isOnline: Boolean,
    onNavigateBack: () -> Unit,
    onAddCustomSynonym: (String, String) -> Unit = { _, _ -> },
    onRemoveCustomSynonym: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val ext = MatherramTheme.colors
    val canManage = account.roleEnum.canManageCatalog()

    val searchQuery by catalogViewModel.searchQuery.collectAsStateWithLifecycle()
    val searchResults by catalogViewModel.searchResults.collectAsStateWithLifecycle()
    val recentProducts by catalogViewModel.recentProducts.collectAsStateWithLifecycle()
    val totalCatalogCount by catalogViewModel.totalCatalogCount.collectAsStateWithLifecycle()
    val hasMoreCatalogPages by catalogViewModel.hasMoreCatalogPages.collectAsStateWithLifecycle()
    val isLoadingMore by catalogViewModel.isLoadingMore.collectAsStateWithLifecycle()
    val bulkImportState by catalogViewModel.bulkImportState.collectAsStateWithLifecycle()
    val pendingImportCheckpoint by catalogViewModel.pendingImportCheckpoint.collectAsStateWithLifecycle()
    val supplierRules by catalogViewModel.supplierParsingRules.collectAsStateWithLifecycle()
    val customSynonyms by catalogViewModel.customSynonyms.collectAsStateWithLifecycle()
    val statusMessage by catalogViewModel.statusMessage.collectAsStateWithLifecycle()
    val catalogSyncStatus by catalogViewModel.catalogSyncStatus.collectAsStateWithLifecycle()
    val classificationCandidates by catalogViewModel.classificationCandidates.collectAsStateWithLifecycle()
    val classificationTotal by catalogViewModel.classificationTotal.collectAsStateWithLifecycle()
    val classificationHasMore by catalogViewModel.classificationHasMore.collectAsStateWithLifecycle()
    val isLoadingClassification by catalogViewModel.isLoadingClassification.collectAsStateWithLifecycle()
    val classificationQuery by catalogViewModel.classificationQuery.collectAsStateWithLifecycle()
    val classificationOnlyPending by catalogViewModel.classificationOnlyPending.collectAsStateWithLifecycle()

    var editingProduct by remember { mutableStateOf<MasterProduct?>(null) }
    var showCreateProduct by remember { mutableStateOf(false) }
    var historyProduct by remember { mutableStateOf<MasterProduct?>(null) }
    var togglingActiveProduct by remember { mutableStateOf<MasterProduct?>(null) }
    var showSupplierRulesDialog by remember { mutableStateOf(false) }
    var showSynonymsDialog by remember { mutableStateOf(false) }
    var showClassificationDialog by remember { mutableStateOf(false) }
    var showMoreMenu by remember { mutableStateOf(false) }

    val spreadsheetPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            catalogViewModel.startSpreadsheetImport(context, uri)
        }
    }

    LaunchedEffect(Unit) {
        catalogViewModel.loadAuxiliaryCatalogData()
        if (searchQuery.isBlank() && (searchResults as? UiState.Success)?.data.isNullOrEmpty()) {
            catalogViewModel.searchCatalog("")
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        MatherramTopBar(
            title = "Catálogo",
            subtitle = if (totalCatalogCount > 0) "$totalCatalogCount productos" else "Productos y códigos",
            onNavigateBack = onNavigateBack,
            actions = {
                IconButton(
                    onClick = { catalogViewModel.syncCatalogIncrementalNow() },
                    enabled = isOnline,
                    modifier = Modifier.testTag("catalog_sync_cache_button"),
                ) {
                    Icon(
                        imageVector = MatherramIcons.Sync,
                        contentDescription = "Actualizar catálogo",
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Box {
                    IconButton(
                        onClick = { showMoreMenu = true },
                        modifier = Modifier.testTag("catalog_more_menu_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.MoreVert,
                            contentDescription = "Más opciones",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    DropdownMenu(
                        expanded = showMoreMenu,
                        onDismissRequest = { showMoreMenu = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text("Sinónimos ferreteros") },
                            leadingIcon = { Icon(MatherramIcons.Tune, contentDescription = null) },
                            onClick = {
                                showMoreMenu = false
                                showSynonymsDialog = true
                            },
                            modifier = Modifier.testTag("catalog_synonyms_button"),
                        )
                        if (canManage) {
                            DropdownMenuItem(
                                text = { Text("Revisar clasificación") },
                                leadingIcon = { Icon(MatherramIcons.TaskAlt, contentDescription = null) },
                                onClick = {
                                    showMoreMenu = false
                                    showClassificationDialog = true
                                    catalogViewModel.loadClassificationCandidates(reset = true)
                                },
                                modifier = Modifier.testTag("catalog_classification_menu_button"),
                            )
                            DropdownMenuItem(
                                text = { Text("Reglas por proveedor (RFC)") },
                                leadingIcon = { Icon(MatherramIcons.Rule, contentDescription = null) },
                                onClick = {
                                    showMoreMenu = false
                                    showSupplierRulesDialog = true
                                },
                                modifier = Modifier.testTag("catalog_supplier_rules_button"),
                            )
                        }
                    }
                }
            },
        )
        ConnectivityBanner(isOnline = isOnline)

        val reducedMotion = LocalReducedMotion.current
        AnimatedVisibility(
            visible = catalogSyncStatus.phase == CatalogSyncPhase.UPDATING,
            enter = expandVertically(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)) +
                fadeIn(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
            exit = shrinkVertically(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)) +
                fadeOut(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
        ) {
            MatherramIndeterminateProgressBar()
        }

        val bannerLabel = catalogSyncStatus.employeeBannerLabel
        val showSyncBanner = bannerLabel.isNotBlank() &&
            (catalogSyncStatus.phase == CatalogSyncPhase.UPDATING ||
                catalogSyncStatus.phase == CatalogSyncPhase.ERROR ||
                catalogSyncStatus.phase == CatalogSyncPhase.OFFLINE_LOCAL)
        AnimatedVisibility(
            visible = showSyncBanner,
            enter = expandVertically(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion)) +
                fadeIn(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
            exit = shrinkVertically(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)) +
                fadeOut(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
        ) {
            Column {
                val isError = catalogSyncStatus.phase == CatalogSyncPhase.ERROR
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(if (isError) ext.statusIncidentSurface else ext.surfaceSubtle)
                        .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = bannerLabel,
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                        color = if (isError) ext.statusIncident else ext.textSecondary,
                        modifier = Modifier.weight(1f),
                    )
                    if (isError && isOnline) {
                        TextButton(
                            onClick = { catalogViewModel.syncCatalogIncrementalNow(forceFull = true) },
                            modifier = Modifier.testTag("catalog_retry_sync_button"),
                        ) {
                            Text("Reintentar", color = ext.brandRed)
                        }
                    }
                }
                HorizontalDivider(color = ext.divider)
            }
        }

        MatherramOperationConfirmBanner(
            message = statusMessage,
            onDismiss = { catalogViewModel.clearStatusMessage() },
            testTag = "catalog_status_confirm_banner",
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(MatherramSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
        ) {
            MatherramTextField(
                value = searchQuery,
                onValueChange = { catalogViewModel.searchCatalog(it) },
                label = "Buscar por código o nombre",
                placeholder = "Ej. MOR-16 o martillo",
                leadingIcon = Icons.Default.Search,
                trailingContent = if (searchQuery.isNotBlank()) {
                    {
                        IconButton(onClick = { catalogViewModel.searchCatalog("") }) {
                            Icon(Icons.Default.Clear, contentDescription = "Limpiar búsqueda")
                        }
                    }
                } else null,
                testTag = "catalog_search_input",
            )

            if (canManage) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                ) {
                    MatherramPrimaryButton(
                        text = "Nuevo producto",
                        icon = Icons.Default.Add,
                        accentStyle = true,
                        enabled = isOnline,
                        onClick = { showCreateProduct = true },
                        modifier = Modifier.weight(1f),
                        testTag = "catalog_new_product_button",
                    )
                    MatherramSecondaryButton(
                        text = "Importar Excel/ODS",
                        icon = MatherramIcons.UploadFile,
                        enabled = isOnline,
                        onClick = {
                            spreadsheetPicker.launch(
                                arrayOf(
                                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                                    "application/vnd.ms-excel",
                                    "application/vnd.oasis.opendocument.spreadsheet",
                                    "application/x-vnd.oasis.opendocument.spreadsheet",
                                    "text/csv",
                                    "text/comma-separated-values",
                                    "application/csv",
                                ),
                            )
                        },
                        modifier = Modifier.weight(1f),
                        testTag = "catalog_import_excel_button",
                    )
                }
                MatherramSecondaryButton(
                    text = "Revisar clasificación y códigos",
                    icon = MatherramIcons.TaskAlt,
                    enabled = isOnline,
                    onClick = {
                        showClassificationDialog = true
                        catalogViewModel.loadClassificationCandidates(reset = true)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    testTag = "catalog_review_classification_button",
                )
                pendingImportCheckpoint?.let { ckpt ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.small)
                            .background(ext.statusReviewSurface)
                            .border(1.dp, ext.statusReview, MaterialTheme.shapes.small)
                            .padding(MatherramSpacing.sm),
                        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                    ) {
                        Text(
                            text = "Importación pendiente: ${ckpt.fileName}",
                            style = MaterialTheme.typography.titleSmall,
                            color = ext.statusReview,
                        )
                        Text(
                            text = "${ckpt.committedChunks} de ${ckpt.totalChunks} bloques guardados (${ckpt.totalRows} filas)",
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.textSecondary,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                        ) {
                            MatherramPrimaryButton(
                                text = "Continuar importación",
                                enabled = isOnline,
                                accentStyle = true,
                                onClick = {
                                    if (catalogViewModel.canResumeInMemory()) {
                                        catalogViewModel.resumeBulkImportInMemory()
                                    } else {
                                        spreadsheetPicker.launch(
                                            arrayOf(
                                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                                                "application/vnd.ms-excel",
                                                "application/vnd.oasis.opendocument.spreadsheet",
                                                "application/x-vnd.oasis.opendocument.spreadsheet",
                                                "text/csv",
                                                "text/comma-separated-values",
                                                "application/csv",
                                            ),
                                        )
                                    }
                                },
                                modifier = Modifier.weight(1f),
                                testTag = "catalog_continue_import_button",
                            )
                            MatherramSecondaryButton(
                                text = "Descartar",
                                onClick = { catalogViewModel.dismissPendingImportCheckpoint() },
                                testTag = "catalog_discard_import_checkpoint_button",
                            )
                        }
                    }
                }
            }
        }
        HorizontalDivider(color = ext.divider)

        val displayedState = searchResults
        val listToRender = remember(displayedState, recentProducts, searchQuery) {
            if (searchQuery.isBlank()) {
                val searched = (displayedState as? UiState.Success)?.data.orEmpty()
                if (searched.isNotEmpty()) searched else recentProducts
            } else {
                (displayedState as? UiState.Success)?.data.orEmpty()
            }
        }

        when {
            displayedState is UiState.Loading -> {
                MatherramSkeletonList(
                    count = 5,
                    modifier = Modifier.fillMaxSize(),
                    testTag = "catalog_skeleton_list",
                )
            }
            displayedState is UiState.Error -> {
                ErrorStateBlock(
                    message = displayedState.message,
                    onRetry = { catalogViewModel.searchCatalog(searchQuery) },
                )
            }
            listToRender.isEmpty() -> {
                EmptyStateBlock(
                    title = if (searchQuery.isBlank()) "Sin productos aún" else "Sin resultados",
                    description = if (canManage) {
                        "Agrega un producto manualmente o importa tu archivo Excel, ODS o CSV."
                    } else {
                        "No encontramos productos para \"$searchQuery\"."
                    },
                    icon = MatherramIcons.Inventory2,
                )
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = MatherramSpacing.xs, bottom = MatherramSpacing.xl),
                    verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                ) {
                    item {
                        val headerCountText = when {
                            searchQuery.isBlank() && totalCatalogCount > listToRender.size ->
                                "${listToRender.size} de $totalCatalogCount"
                            searchQuery.isBlank() && totalCatalogCount > 0 ->
                                "$totalCatalogCount"
                            else -> "${listToRender.size}"
                        }
                        SectionHeader(
                            title = if (searchQuery.isBlank()) "Productos" else "Resultados",
                            trailingText = headerCountText,
                        )
                    }
                    items(listToRender, key = { it.internalProductId.ifBlank { it.id } }) { product ->
                        MasterProductRow(
                            product = product,
                            canManage = canManage && isOnline,
                            onEdit = { editingProduct = product },
                            onViewHistory = { historyProduct = product },
                            onToggleActive = { togglingActiveProduct = product },
                        )
                    }
                    if (searchQuery.isBlank() && hasMoreCatalogPages) {
                        item(key = "catalog_load_more_footer") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(MatherramSpacing.md),
                                contentAlignment = Alignment.Center,
                            ) {
                                MatherramSecondaryButton(
                                    text = if (isLoadingMore) {
                                        "Cargando…"
                                    } else {
                                        "Ver más (${listToRender.size} de $totalCatalogCount)"
                                    },
                                    enabled = !isLoadingMore,
                                    onClick = { catalogViewModel.loadMoreCatalogProducts() },
                                    modifier = Modifier.fillMaxWidth(),
                                    testTag = "catalog_load_more_button",
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    BulkImportWizardDialog(
        state = bulkImportState,
        isOnline = isOnline,
        onEvaluateMapping = { catalogViewModel.evaluateImportMapping(it) },
        onConfirmImport = { catalogViewModel.confirmBulkImport() },
        onResumeImport = { catalogViewModel.resumeBulkImportInMemory() },
        onDismiss = { catalogViewModel.resetBulkImport() },
    )

    if (showCreateProduct || editingProduct != null) {
        MasterProductEditorDialog(
            existing = editingProduct,
            onDismiss = {
                showCreateProduct = false
                editingProduct = null
            },
            onSave = { name, code1, code2, eqList, uom, pres, sup ->
                catalogViewModel.saveMasterProduct(
                    existingProduct = editingProduct,
                    productName = name,
                    code1 = code1,
                    code2 = code2,
                    additionalEquivalences = eqList,
                    unitOfMeasure = uom,
                    presentation = pres,
                    supplierName = sup,
                    onSaved = {
                        showCreateProduct = false
                        editingProduct = null
                    },
                )
            },
        )
    }

    historyProduct?.let { prod ->
        val logs by remember(prod.internalProductId) {
            catalogViewModel.observeModifications(prod.internalProductId)
        }.collectAsStateWithLifecycle(initialValue = emptyList())
        val fmt = remember { SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.forLanguageTag("es-MX")) }

        AlertDialog(
            onDismissRequest = { historyProduct = null },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Historial · ${prod.productName}", style = MaterialTheme.typography.titleMedium) },
            text = {
                if (logs.isEmpty()) {
                    Text(
                        text = "Sin cambios registrados aún.",
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.textSecondary,
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(logs, key = { it.id }) { log ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.small)
                                    .background(ext.surfaceSubtle)
                                    .padding(10.dp),
                            ) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(log.action, style = MaterialTheme.typography.labelMedium, color = ext.brandRed)
                                    Text(
                                        log.createdAt?.toDate()?.let { fmt.format(it) } ?: "—",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = ext.textSecondary,
                                    )
                                }
                                Text(log.summary, style = MaterialTheme.typography.bodySmall)
                                Text(
                                    text = "Por: ${log.actorName}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ext.textTertiary,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { historyProduct = null }) {
                    Text("Cerrar", color = ext.brandRed)
                }
            },
        )
    }

    togglingActiveProduct?.let { prod ->
        var reason by remember(prod.internalProductId) { mutableStateOf("") }
        val nextActive = !prod.active
        AlertDialog(
            onDismissRequest = { togglingActiveProduct = null },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = {
                Text(if (nextActive) "Reactivar producto" else "Desactivar producto")
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    Text(
                        text = "${prod.productName} · Su historial se conservará.",
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.textSecondary,
                    )
                    MatherramTextField(
                        value = reason,
                        onValueChange = { reason = it },
                        label = "Motivo *",
                        placeholder = "Ej. Código reemplazado",
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = reason.trim().length >= 4 && isOnline,
                    onClick = {
                        catalogViewModel.toggleProductActive(prod, nextActive, reason.trim())
                        togglingActiveProduct = null
                    },
                ) {
                    Text(
                        text = if (nextActive) "Reactivar" else "Desactivar",
                        color = if (nextActive) ext.brandRed else ext.statusIncident,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { togglingActiveProduct = null }) { Text("Cancelar") }
            },
        )
    }

    if (showSupplierRulesDialog) {
        SupplierRulesDialog(
            rules = supplierRules,
            isOnline = isOnline,
            onSaveRule = { rfc, name, placement, sep, regex, templateId, version, folioMarker, ignored ->
                catalogViewModel.saveSupplierRuleTemplate(
                    supplierRfc = rfc,
                    supplierName = name,
                    codePlacement = placement,
                    separator = sep,
                    codeRegex = regex,
                    templateId = templateId,
                    formatVersion = version,
                    folioMarker = folioMarker,
                    ignoredLineKeywords = ignored,
                )
            },
            onDismiss = { showSupplierRulesDialog = false },
        )
    }

    if (showSynonymsDialog) {
        CustomSynonymsDialog(
            customSynonyms = customSynonyms,
            onAddSynonym = onAddCustomSynonym,
            onRemoveSynonym = onRemoveCustomSynonym,
            onDismiss = { showSynonymsDialog = false },
        )
    }

    if (showClassificationDialog) {
        ClassificationReviewDialog(
            candidates = classificationCandidates,
            totalCount = classificationTotal,
            hasMore = classificationHasMore,
            isLoading = isLoadingClassification,
            query = classificationQuery,
            onlyPending = classificationOnlyPending,
            isOnline = isOnline,
            onQueryChange = { q -> catalogViewModel.loadClassificationCandidates(query = q, onlyPending = classificationOnlyPending, reset = true) },
            onToggleOnlyPending = { only -> catalogViewModel.loadClassificationCandidates(query = classificationQuery, onlyPending = only, reset = true) },
            onLoadMore = { catalogViewModel.loadClassificationCandidates(reset = false) },
            onConfirmProduct = { prod, provCode, barcode, format, note, onDone ->
                catalogViewModel.confirmProductClassification(
                    product = prod,
                    providerCode = provCode,
                    barcode = barcode,
                    barcodeFormat = format,
                    note = note,
                    onConfirmed = onDone,
                )
            },
            onDismiss = { showClassificationDialog = false },
        )
    }
}

@Composable
internal fun MasterProductRow(
    product: MasterProduct,
    canManage: Boolean,
    onEdit: () -> Unit,
    onViewHistory: () -> Unit,
    onToggleActive: () -> Unit,
) {
    val ext = MatherramTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MatherramSpacing.md)
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, ext.divider, MaterialTheme.shapes.medium)
            .padding(MatherramSpacing.md)
            .testTag("catalog_product_${product.internalProductId}"),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = product.productName,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            StatusTag(
                label = if (product.active) product.unitOfMeasure else "Inactivo",
                tone = if (product.active) StatusTone.NEUTRAL else StatusTone.INCIDENT,
            )
        }

        val codesSummary = listOfNotNull(
            product.originalCode1.takeIf { it.isNotBlank() }?.let { "Cód 1: $it" },
            product.originalCode2.takeIf { it.isNotBlank() && it != product.originalCode1 }?.let { "Cód 2: $it" },
            product.identifiedBarcode?.let { "Barras (${product.identifiedBarcodeFormat ?: "EAN/UPC"}): $it" },
        ).joinToString(" · ")
        Text(
            text = codesSummary.ifBlank { "Código pendiente de registro" },
            style = MatherramTheme.opTypography.productCode,
            color = ext.textSecondary,
        )

        if (product.hasCorruptedCode && !product.corruptionNote.isNullOrBlank()) {
            StatusTag(label = "Revisar código Excel", tone = StatusTone.REVIEW)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = listOfNotNull(product.supplierName, product.presentation).joinToString(" · ")
                    .ifBlank { "Sin proveedor registrado" },
                style = MaterialTheme.typography.labelSmall,
                color = ext.textTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onViewHistory, modifier = Modifier.minimumInteractiveComponentSize()) {
                    Icon(MatherramIcons.History, contentDescription = "Ver historial de ${product.productName}", tint = ext.textSecondary)
                }
                if (canManage) {
                    IconButton(onClick = onEdit, modifier = Modifier.minimumInteractiveComponentSize()) {
                        Icon(Icons.Default.Edit, contentDescription = "Editar ${product.productName}", tint = ext.brandRed)
                    }
                    TextButton(onClick = onToggleActive) {
                        Text(
                            text = if (product.active) "Desactivar" else "Reactivar",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (product.active) ext.statusIncident else ext.statusCorrect,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MasterProductEditorDialog(
    existing: MasterProduct?,
    onDismiss: () -> Unit,
    onSave: (name: String, code1: String, code2: String, eqs: List<String>, uom: String, pres: String?, sup: String?) -> Unit,
) {
    val ext = MatherramTheme.colors
    var name by remember(existing) { mutableStateOf(existing?.productName.orEmpty()) }
    var code1 by remember(existing) { mutableStateOf(existing?.originalCode1.orEmpty()) }
    var code2 by remember(existing) { mutableStateOf(existing?.originalCode2.orEmpty()) }
    var extraEq by remember(existing) { mutableStateOf(existing?.additionalEquivalences?.joinToString(", ").orEmpty()) }
    var uom by remember(existing) { mutableStateOf(existing?.unitOfMeasure ?: "PZA") }
    var pres by remember(existing) { mutableStateOf(existing?.presentation.orEmpty()) }
    var sup by remember(existing) { mutableStateOf(existing?.supplierName.orEmpty()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        title = { Text(if (existing == null) "Nuevo producto" else "Editar producto") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
            ) {
                MatherramTextField(value = name, onValueChange = { name = it }, label = "Nombre / Descripción *")
                MatherramTextField(value = code1, onValueChange = { code1 = it }, label = "Código 1 (SKU o barras) *")
                MatherramTextField(value = code2, onValueChange = { code2 = it }, label = "Código 2 (equivalente)")
                MatherramTextField(
                    value = extraEq,
                    onValueChange = { extraEq = it },
                    label = "Otros códigos (separados por coma)",
                    placeholder = "Ej. ALT-01, 7501206600999",
                )
                Row(horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    MatherramTextField(value = uom, onValueChange = { uom = it }, label = "Unidad", modifier = Modifier.weight(1f))
                    MatherramTextField(value = pres, onValueChange = { pres = it }, label = "Presentación", modifier = Modifier.weight(1f))
                }
                MatherramTextField(value = sup, onValueChange = { sup = it }, label = "Proveedor (opcional)")
            }
        },
        confirmButton = {
            val valid = name.trim().length >= 2 && (code1.isNotBlank() || code2.isNotBlank())
            TextButton(
                enabled = valid,
                onClick = {
                    val eqList = extraEq.split(",").map { it.trim() }.filter { it.isNotBlank() }
                    onSave(
                        name.trim(),
                        code1.trim(),
                        code2.trim(),
                        eqList,
                        uom.trim().ifBlank { "PZA" },
                        pres.trim().ifBlank { null },
                        sup.trim().ifBlank { null },
                    )
                },
                modifier = Modifier.testTag("save_master_product_button"),
            ) { Text("Guardar", color = ext.brandRed) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}

@Composable
private fun SupplierRulesDialog(
    rules: List<com.example.domain.model.SupplierParsingRule>,
    isOnline: Boolean,
    onSaveRule: (
        rfc: String,
        name: String,
        placement: String,
        sep: String?,
        regex: String?,
        templateId: String,
        formatVersion: Long,
        folioMarker: String?,
        ignoredKeywords: List<String>,
    ) -> Unit,
    onDismiss: () -> Unit,
) {
    val ext = MatherramTheme.colors
    var rfc by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var templateId by remember { mutableStateOf("v1") }
    var formatVersion by remember { mutableStateOf("1") }
    var placement by remember { mutableStateOf("COLUMN") }
    var separator by remember { mutableStateOf("") }
    var regex by remember { mutableStateOf("") }
    var folioMarker by remember { mutableStateOf("") }
    var ignoredText by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        title = { Text("Plantillas por proveedor (RFC)") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
            ) {
                if (rules.isNotEmpty()) {
                    Text("Guardadas (${rules.size}):", style = MaterialTheme.typography.labelMedium, color = ext.textSecondary)
                    rules.take(8).forEach { r ->
                        Text(
                            text = "• ${r.supplierRfc} [${r.templateId} v${r.formatVersion}] (${r.supplierName}): ${r.codePlacement}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    HorizontalDivider(color = ext.divider)
                }
                MatherramTextField(value = rfc, onValueChange = { rfc = it.uppercase() }, label = "RFC del proveedor *")
                MatherramTextField(value = name, onValueChange = { name = it }, label = "Proveedor *")
                Row(horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    MatherramTextField(
                        value = templateId,
                        onValueChange = { templateId = it },
                        label = "Plantilla",
                        modifier = Modifier.weight(1f),
                    )
                    MatherramTextField(
                        value = formatVersion,
                        onValueChange = { formatVersion = it.filter(Char::isDigit) },
                        label = "Versión",
                        modifier = Modifier.weight(0.7f),
                    )
                }
                MatherramSegmentedControl(
                    options = listOf(
                        "COLUMN" to "Columna",
                        "DESCRIPTION_PREFIX" to "Prefijo",
                        "AFTER_SEPARATOR" to "Separador",
                    ),
                    selectedKey = placement,
                    onSelect = { placement = it },
                )
                if (placement == "AFTER_SEPARATOR") {
                    MatherramTextField(value = separator, onValueChange = { separator = it }, label = "Separador (ej. - o |)")
                }
                MatherramTextField(value = regex, onValueChange = { regex = it }, label = "Expresión regular (opcional)")
                MatherramTextField(value = folioMarker, onValueChange = { folioMarker = it }, label = "Marcador de folio (opcional)")
                MatherramTextField(
                    value = ignoredText,
                    onValueChange = { ignoredText = it },
                    label = "Palabras ignoradas (coma)",
                    placeholder = "Ej. SUBTOTAL, IVA, DESCUENTO",
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = rfc.trim().length >= 9 && name.trim().length >= 2 && isOnline,
                onClick = {
                    val ignored = ignoredText.split(",").map { it.trim() }.filter { it.isNotBlank() }
                    onSaveRule(
                        rfc.trim(),
                        name.trim(),
                        placement,
                        separator.ifBlank { null },
                        regex.ifBlank { null },
                        templateId.trim().ifBlank { "v1" },
                        formatVersion.toLongOrNull()?.coerceAtLeast(1L) ?: 1L,
                        folioMarker.trim().ifBlank { null },
                        ignored,
                    )
                    rfc = ""
                    name = ""
                    separator = ""
                    regex = ""
                    folioMarker = ""
                    ignoredText = ""
                },
            ) { Text("Guardar", color = ext.brandRed) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cerrar") } },
    )
}

@Composable
private fun ClassificationReviewDialog(
    candidates: List<MasterProduct>,
    totalCount: Int,
    hasMore: Boolean,
    isLoading: Boolean,
    query: String,
    onlyPending: Boolean,
    isOnline: Boolean,
    onQueryChange: (String) -> Unit,
    onToggleOnlyPending: (Boolean) -> Unit,
    onLoadMore: () -> Unit,
    onConfirmProduct: (
        product: MasterProduct,
        providerCode: String?,
        barcode: String?,
        barcodeFormat: String?,
        note: String,
        onDone: () -> Unit,
    ) -> Unit,
    onDismiss: () -> Unit,
) {
    val ext = MatherramTheme.colors
    var reviewingItem by remember { mutableStateOf<MasterProduct?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .widthIn(max = 520.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Revisar clasificación", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = "$totalCount producto(s) en vista",
                    style = MaterialTheme.typography.labelSmall,
                    color = ext.textSecondary,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp),
                verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
            ) {
                MatherramTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    label = "Buscar producto o código",
                    leadingIcon = Icons.Default.Search,
                    testTag = "classification_search_input",
                )
                MatherramSegmentedControl(
                    options = listOf(
                        "PENDING" to "Por revisar",
                        "ALL" to "Todos",
                    ),
                    selectedKey = if (onlyPending) "PENDING" else "ALL",
                    onSelect = { onToggleOnlyPending(it == "PENDING") },
                )
                if (isLoading && candidates.isEmpty()) {
                    MatherramIndeterminateProgressBar()
                } else if (candidates.isEmpty()) {
                    EmptyStateBlock(
                        title = "Sin pendientes",
                        description = "No hay productos pendientes de clasificar con este filtro.",
                        icon = MatherramIcons.TaskAlt,
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 300.dp),
                        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                    ) {
                        items(candidates, key = { it.internalProductId }) { prod ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.small)
                                    .background(ext.surfaceSubtle)
                                    .border(1.dp, ext.divider, MaterialTheme.shapes.small)
                                    .padding(MatherramSpacing.sm),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = prod.productName,
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = listOfNotNull(
                                        prod.originalCode1.takeIf { it.isNotBlank() }?.let { "Cód.1: $it" },
                                        prod.originalCode2.takeIf { it.isNotBlank() }?.let { "Cód.2: $it" },
                                        prod.supplierName?.takeIf { it.isNotBlank() },
                                    ).joinToString(" · ").ifBlank { "Sin códigos capturados" },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ext.textSecondary,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    val isPendingClass = prod.hasCorruptedCode ||
                                        prod.identifiedProviderCode.isNullOrBlank() ||
                                        prod.identifiedBarcode.isNullOrBlank() ||
                                        prod.codeClassificationNote.isNullOrBlank()
                                    StatusTag(
                                        label = if (prod.hasCorruptedCode) {
                                            "Código dañado"
                                        } else if (isPendingClass) {
                                            "Pendiente"
                                        } else {
                                            "Clasificado"
                                        },
                                        tone = if (isPendingClass) StatusTone.REVIEW else StatusTone.CORRECT,
                                    )
                                    TextButton(
                                        enabled = isOnline,
                                        onClick = { reviewingItem = prod },
                                        modifier = Modifier.testTag("classification_confirm_${prod.internalProductId}"),
                                    ) {
                                        Text("Confirmar", color = ext.brandRedText)
                                    }
                                }
                            }
                        }
                        if (hasMore) {
                            item(key = "classification_more") {
                                MatherramSecondaryButton(
                                    text = if (isLoading) "Cargando…" else "Ver más",
                                    enabled = !isLoading && isOnline,
                                    onClick = onLoadMore,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Cerrar", color = ext.brandRedText) }
        },
    )

    reviewingItem?.let { target ->
        var provCode by remember(target.internalProductId) { mutableStateOf(target.originalCode1) }
        var barcode by remember(target.internalProductId) { mutableStateOf(target.originalCode2) }
        var format by remember(target.internalProductId) { mutableStateOf("EAN_13") }
        var note by remember(target.internalProductId) { mutableStateOf("") }

        AlertDialog(
            onDismissRequest = { reviewingItem = null },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Confirmar clasificación", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    Text(target.productName, style = MaterialTheme.typography.titleSmall)
                    MatherramTextField(
                        value = provCode,
                        onValueChange = { provCode = it },
                        label = "Código de proveedor",
                    )
                    MatherramTextField(
                        value = barcode,
                        onValueChange = { barcode = it },
                        label = "Código de barras (opcional)",
                    )
                    MatherramTextField(
                        value = note,
                        onValueChange = { note = it },
                        label = "Nota de revisión (opcional)",
                        singleLine = false,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = isOnline && (provCode.isNotBlank() || barcode.isNotBlank()),
                    onClick = {
                        onConfirmProduct(
                            target,
                            provCode.trim().ifBlank { null },
                            barcode.trim().ifBlank { null },
                            if (barcode.isNotBlank()) format else null,
                            note.trim().ifBlank { "Clasificación validada desde catálogo." },
                        ) {
                            reviewingItem = null
                        }
                    },
                    modifier = Modifier.testTag("classification_save_confirm_button"),
                ) {
                    Text("Guardar", color = ext.brandRedText)
                }
            },
            dismissButton = {
                TextButton(onClick = { reviewingItem = null }) { Text("Cancelar") }
            },
        )
    }
}

