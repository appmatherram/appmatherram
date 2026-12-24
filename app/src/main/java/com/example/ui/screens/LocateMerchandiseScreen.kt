package com.example.ui.screens

import com.example.ui.theme.MatherramIcons
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Surface
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.repository.MerchandiseLocationResult
import com.example.domain.catalog.WarehouseCatalog
import com.example.ui.components.ConnectivityBanner
import com.example.ui.components.EmptyStateBlock
import com.example.ui.components.ErrorStateBlock
import com.example.ui.components.HairlineSection
import com.example.ui.components.MatherramTextField
import com.example.ui.components.MatherramTopBar
import com.example.ui.components.SectionHeader
import com.example.ui.components.StatusTag
import com.example.ui.components.StatusTone
import com.example.ui.theme.MatherramSpacing
import com.example.ui.theme.MatherramTheme
import com.example.ui.viewmodel.CatalogAndSearchViewModel
import com.example.ui.viewmodel.UiState
import java.text.SimpleDateFormat
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LocateMerchandiseScreen(
    catalogViewModel: CatalogAndSearchViewModel,
    isOnline: Boolean,
    onNavigateBack: () -> Unit,
    onOpenInvoice: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ext = MatherramTheme.colors
    val keyboardController = LocalSoftwareKeyboardController.current
    val query by catalogViewModel.locateQuery.collectAsStateWithLifecycle()
    val warehouseFilter by catalogViewModel.locateWarehouseFilter.collectAsStateWithLifecycle()
    val resultsState by catalogViewModel.locationResults.collectAsStateWithLifecycle()
    val hasMoreLocations by catalogViewModel.hasMoreLocations.collectAsStateWithLifecycle()
    val isLoadingMoreLocations by catalogViewModel.isLoadingMoreLocations.collectAsStateWithLifecycle()
    val photoCache by catalogViewModel.evidencePreviewCache.collectAsStateWithLifecycle()
    val loadingPhotoPath by catalogViewModel.loadingEvidencePath.collectAsStateWithLifecycle()

    var previewStoragePath by remember { mutableStateOf<String?>(null) }
    var showWarehouseFilterDialog by remember { mutableStateOf(false) }
    val fmt = remember { SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.forLanguageTag("es-MX")) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        MatherramTopBar(
            title = "Localizar",
            subtitle = "Bodegas M1–M1000",
            onNavigateBack = onNavigateBack,
        )
        ConnectivityBanner(isOnline = isOnline)

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(ext.statusReviewSurface)
                .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
        ) {
            Icon(
                imageVector = Icons.Default.Info,
                contentDescription = null,
                tint = ext.statusReview,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = "Muestra dónde se acomodó cada recepción (no es inventario en vivo).",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                color = ext.statusReview,
            )
        }
        HorizontalDivider(color = ext.statusReview.copy(alpha = 0.25f))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(MatherramSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
        ) {
            MatherramTextField(
                value = query,
                onValueChange = { catalogViewModel.locateMerchandise(it, warehouseFilter) },
                label = "Código, producto o bodega (ej. M24)",
                leadingIcon = Icons.Default.Search,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(
                    onSearch = {
                        keyboardController?.hide()
                        catalogViewModel.locateMerchandise(query, warehouseFilter)
                    },
                ),
                trailingContent = if (query.isNotBlank()) {
                    {
                        IconButton(onClick = { catalogViewModel.locateMerchandise("", warehouseFilter) }) {
                            Icon(Icons.Default.Clear, contentDescription = "Limpiar")
                        }
                    }
                } else null,
                testTag = "locate_search_input",
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
            ) {
                Surface(
                    onClick = { showWarehouseFilterDialog = true },
                    shape = RoundedCornerShape(999.dp),
                    color = if (warehouseFilter != null) ext.brandRedTint else ext.surfaceSubtle,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("locate_warehouse_filter_button"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Place,
                            contentDescription = null,
                            tint = if (warehouseFilter != null) ext.brandRedText else ext.textSecondary,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = warehouseFilter?.let { "Bodega: $it" } ?: "Filtrar bodega (M1–M1000)",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = if (warehouseFilter != null) ext.brandRedText else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
                if (warehouseFilter != null) {
                    TextButton(
                        onClick = { catalogViewModel.locateMerchandise(query, null) },
                        modifier = Modifier.testTag("locate_clear_warehouse_button"),
                    ) {
                        Icon(Icons.Default.Clear, contentDescription = null, tint = ext.textSecondary, modifier = Modifier.size(16.dp))
                        Text(" Quitar bodega", color = ext.textSecondary)
                    }
                }
            }
        }
        HorizontalDivider(color = ext.divider)

        when (val state = resultsState) {
            UiState.Loading -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = ext.brandRed)
                }
            }
            is UiState.Error -> {
                ErrorStateBlock(
                    message = state.message,
                    onRetry = { catalogViewModel.locateMerchandise(query, warehouseFilter) },
                )
            }
            is UiState.Success -> {
                val results = state.data
                if (query.isBlank() && warehouseFilter == null) {
                    EmptyStateBlock(
                        title = "Busca por producto o bodega",
                        description = "Escribe un código o nombre, o selecciona una bodega (M1–M1000) para ver dónde se guardó.",
                        icon = Icons.Default.Place,
                    )
                } else if (results.isEmpty()) {
                    val targetDesc = listOfNotNull(
                        query.trim().takeIf { it.isNotBlank() }?.let { "\"$it\"" },
                        warehouseFilter?.let { "bodega $it" },
                    ).joinToString(" en ")
                    EmptyStateBlock(
                        title = "Sin registros",
                        description = "No hay ingresos guardados en bodega para $targetDesc.",
                        icon = Icons.Default.Place,
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(top = MatherramSpacing.xs, bottom = MatherramSpacing.xl),
                        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                    ) {
                        items(results, key = { it.internalProductId ?: it.productName }) { res ->
                            LocationResultSection(
                                result = res,
                                dateFmt = fmt,
                                onOpenInvoice = onOpenInvoice,
                                onRequestPhoto = { path ->
                                    catalogViewModel.loadEvidenceBytes(path)
                                    previewStoragePath = path
                                },
                            )
                        }
                        if (hasMoreLocations || isLoadingMoreLocations) {
                            item(key = "locate_load_more_footer") {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(MatherramSpacing.md),
                                    horizontalArrangement = Arrangement.Center,
                                ) {
                                    if (isLoadingMoreLocations) {
                                        CircularProgressIndicator(color = ext.brandRed)
                                    } else {
                                        com.example.ui.components.MatherramSecondaryButton(
                                            text = "Cargar más ubicaciones",
                                            enabled = isOnline,
                                            onClick = { catalogViewModel.loadMoreLocations() },
                                            modifier = Modifier.fillMaxWidth(),
                                            testTag = "locate_load_more_button",
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val activePhotoPath = previewStoragePath
    if (activePhotoPath != null) {
        val bytes = photoCache[activePhotoPath]
        val isLoading = loadingPhotoPath == activePhotoPath
        val bitmap = remember(bytes) {
            bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
        }
        AlertDialog(
            onDismissRequest = { previewStoragePath = null },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Foto en bodega") },
            text = {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 180.dp, max = 360.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    when {
                        isLoading && bitmap == null -> CircularProgressIndicator(color = ext.brandRed)
                        bitmap != null -> Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "Foto en bodega",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.small),
                        )
                        else -> Text(
                            text = "No se pudo cargar la foto.",
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.statusIncident,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { previewStoragePath = null }) {
                    Text("Cerrar", color = ext.brandRedText)
                }
            },
        )
    }

    if (showWarehouseFilterDialog) {
        var whSearch by remember { mutableStateOf(warehouseFilter.orEmpty()) }
        val whList = remember(whSearch) { WarehouseCatalog.search(query = whSearch, limit = 80) }
        AlertDialog(
            onDismissRequest = { showWarehouseFilterDialog = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Filtrar por bodega (M1–M1000)", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                ) {
                    MatherramTextField(
                        value = whSearch,
                        onValueChange = { whSearch = it },
                        label = "Número o clave",
                        placeholder = "Ej. 14 o M14",
                        leadingIcon = Icons.Default.Search,
                        testTag = "locate_warehouse_dialog_search",
                    )
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 260.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(whList, key = { it.id }) { loc ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .minimumInteractiveComponentSize()
                                    .clip(MaterialTheme.shapes.small)
                                    .background(ext.surfaceSubtle)
                                    .clickable {
                                        showWarehouseFilterDialog = false
                                        catalogViewModel.locateMerchandise(query, loc.id)
                                    }
                                    .padding(horizontal = 12.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(loc.displayName, style = MaterialTheme.typography.titleSmall)
                                Text(loc.id, style = MatherramTheme.opTypography.productCode, color = ext.brandRedText)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                if (warehouseFilter != null) {
                    TextButton(onClick = {
                        showWarehouseFilterDialog = false
                        catalogViewModel.locateMerchandise(query, null)
                    }) { Text("Todas", color = ext.brandRedText) }
                }
            },
            dismissButton = {
                TextButton(onClick = { showWarehouseFilterDialog = false }) { Text("Cerrar") }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LocationResultSection(
    result: MerchandiseLocationResult,
    dateFmt: SimpleDateFormat,
    onOpenInvoice: (String) -> Unit,
    onRequestPhoto: (String) -> Unit,
) {
    val ext = MatherramTheme.colors
    Column {
        SectionHeader(
            title = result.productName,
            trailingText = "${result.totalStoredInWarehousesDuringReception} pzas",
        )
        HairlineSection {
            Column(
                modifier = Modifier.padding(MatherramSpacing.md),
                verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
            ) {
                if (result.codes.isNotEmpty()) {
                    Text(
                        text = result.codes.joinToString(" · "),
                        style = MatherramTheme.opTypography.productCode,
                        color = ext.textSecondary,
                    )
                }
                if (result.warehouseSummary.isNotEmpty()) {
                    val sortedWarehouses = result.warehouseSummary.entries.sortedBy {
                        WarehouseCatalog.findById(it.key)?.number ?: Int.MAX_VALUE
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        sortedWarehouses.forEach { (whId, qty) ->
                            StatusTag(label = "$whId: $qty pzas", tone = StatusTone.NEUTRAL)
                        }
                    }
                }
                HorizontalDivider(color = ext.divider)
                result.movements.forEachIndexed { idx, mv ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Folio ${mv.invoiceFolio} · ${mv.employeeName}",
                                style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { onOpenInvoice(mv.invoiceId) }) {
                                Text("Abrir", color = ext.brandRedText)
                            }
                        }
                        Text(
                            text = "Rec: ${mv.receivedQuantity} · Anaq: ${mv.shelfQuantity} · Bod: ${mv.warehouseQuantity} · " +
                                (mv.createdAt?.toDate()?.let { dateFmt.format(it) } ?: "Reciente"),
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.textSecondary,
                        )
                        mv.allocations.forEach { alloc ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(ext.surfaceSubtle)
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "${alloc.warehouseName}: ${alloc.quantity} pzas" +
                                            (alloc.boxOrLotId?.let { " · Lote $it" } ?: ""),
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                                val path = alloc.evidenceStoragePath ?: alloc.evidenceThumbnailUri
                                if (!path.isNullOrBlank()) {
                                    TextButton(
                                        onClick = { onRequestPhoto(path) },
                                        modifier = Modifier.testTag("locate_view_photo_${mv.id}_${alloc.warehouseId}"),
                                    ) {
                                        Icon(
                                            imageVector = MatherramIcons.Image,
                                            contentDescription = "Ver foto",
                                            tint = ext.brandRedText,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Text(" Foto", color = ext.brandRedText)
                                    }
                                }
                            }
                        }
                    }
                    if (idx < result.movements.lastIndex) {
                        HorizontalDivider(color = ext.divider)
                    }
                }
            }
        }
    }
}
