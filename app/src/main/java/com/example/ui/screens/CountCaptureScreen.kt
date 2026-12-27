package com.example.ui.screens

import com.example.ui.theme.MatherramIcons
import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.example.data.media.EvidencePhotoManager
import com.example.domain.catalog.WarehouseCatalog
import com.example.domain.model.EvidencePhotoRecord
import com.example.domain.model.LocalCountDraft
import com.example.domain.model.LocalStorageAllocationDraft
import com.example.domain.model.ReceptionCalculator
import com.example.security.toUserFacingErrorMessage
import com.example.ui.components.ConnectivityBanner
import com.example.ui.components.EmptyStateBlock
import com.example.ui.components.HairlineSection
import com.example.ui.components.MatherramConfirmDialog
import com.example.ui.components.MatherramDialogEntrance
import com.example.ui.components.MatherramIndeterminateProgressBar
import com.example.ui.components.MatherramPrimaryButton
import com.example.ui.components.MatherramSecondaryButton
import com.example.ui.components.MatherramSegmentedControl
import com.example.ui.components.MatherramTextField
import com.example.ui.components.MatherramTopBar
import com.example.ui.components.SectionHeader
import com.example.ui.components.StatusTag
import com.example.ui.components.StatusTone
import com.example.ui.theme.LocalReducedMotion
import com.example.ui.theme.MatherramMotion
import com.example.ui.theme.MatherramSpacing
import com.example.ui.theme.MatherramTheme
import com.example.ui.viewmodel.MainViewModel
import com.example.ui.viewmodel.UiState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import kotlin.math.abs

@Composable
fun CountCaptureScreen(
    invoiceId: String,
    itemId: String,
    viewModel: MainViewModel,
    onNavigateBack: () -> Unit,
    onScanNext: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ext = MatherramTheme.colors

    val isOnline by viewModel.isOnline.collectAsStateWithLifecycle()
    val isQuotaExhausted by viewModel.isQuotaExhausted.collectAsStateWithLifecycle()
    val itemsState by viewModel.activeInvoiceItems.collectAsStateWithLifecycle()
    val activeInvoice by viewModel.activeInvoice.collectAsStateWithLifecycle()
    val activeMovements by viewModel.activeInvoiceMovements.collectAsStateWithLifecycle()
    val invoiceEvidencePhotos by viewModel.activeInvoiceEvidencePhotos.collectAsStateWithLifecycle()
    val recentWarehouseIds by viewModel.recentWarehouseIds.collectAsStateWithLifecycle()
    val lockState by viewModel.activeLockState.collectAsStateWithLifecycle()
    val savedDraft by remember(invoiceId, itemId, viewModel) {
        viewModel.observeCountDraft(invoiceId, itemId)
    }.collectAsStateWithLifecycle(initialValue = null)

    val item = remember(itemsState, itemId) {
        (itemsState as? UiState.Success)?.data?.firstOrNull { it.id == itemId }
    }

    val itemAggregation = remember(item, activeMovements, activeInvoice?.status) {
        item?.let {
            ReceptionCalculator.aggregateItemMovements(
                item = it,
                movements = activeMovements,
                invoiceIsClosed = activeInvoice?.statusEnum?.isTerminal() == true,
            )
        }
    }

    var receivedText by rememberSaveable(itemId) { mutableStateOf("") }
    var shelfText by rememberSaveable(itemId) { mutableStateOf("0") }
    var splitMode by rememberSaveable(itemId) { mutableStateOf("WAREHOUSE") } // SHELF | WAREHOUSE | BOTH
    var boxOrLotId by rememberSaveable(itemId) { mutableStateOf("") }
    var observations by rememberSaveable(itemId) { mutableStateOf("") }
    var draftLoaded by rememberSaveable(itemId) { mutableStateOf(false) }

    val allocations = remember(itemId) { mutableStateListOf<LocalStorageAllocationDraft>() }
    var warehousePickerTargetAllocId by remember { mutableStateOf<String?>(null) }
    var addingNewWarehouse by remember { mutableStateOf(false) }
    var reusePhotoTargetAllocId by remember { mutableStateOf<String?>(null) }
    var compressingAllocId by remember { mutableStateOf<String?>(null) }

    var pendingCameraAllocId by remember { mutableStateOf<String?>(null) }
    var pendingCameraRawPath by remember { mutableStateOf<String?>(null) }

    var showZeroConfirmDialog by remember { mutableStateOf(false) }
    var markDefinitiveShortageOnSave by rememberSaveable(itemId) { mutableStateOf(false) }
    var showDefinitiveShortageDialog by remember { mutableStateOf(false) }
    var shortageReasonInput by rememberSaveable(itemId) { mutableStateOf("") }
    var postSaveSuccess by rememberSaveable(itemId) { mutableStateOf(false) }

    LaunchedEffect(savedDraft) {
        if (!draftLoaded && savedDraft != null) {
            val d = savedDraft!!
            receivedText = d.receivedQuantity.toString()
            shelfText = d.shelfQuantity.toString()
            splitMode = when {
                d.receivedQuantity > 0 && d.shelfQuantity >= d.receivedQuantity -> "SHELF"
                d.shelfQuantity == 0 -> "WAREHOUSE"
                else -> "BOTH"
            }
            boxOrLotId = d.boxOrLotId
            observations = d.observations
            markDefinitiveShortageOnSave = d.markComplete
            allocations.clear()
            allocations.addAll(d.allocations)
            draftLoaded = true
        }
    }

    var remainingSeconds by remember { mutableLongStateOf(0L) }
    LaunchedEffect(lockState.expiresAtEpochMs) {
        while (lockState.expiresAtEpochMs > 0L) {
            val diff = ((lockState.expiresAtEpochMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
            remainingSeconds = diff
            if (diff == 0L) break
            delay(1000L)
        }
    }

    fun cancelAndExit() {
        viewModel.releaseActiveLock()
        onNavigateBack()
    }

    BackHandler(enabled = !postSaveSuccess) {
        cancelAndExit()
    }

    fun processSelectedUri(allocId: String, uri: Uri, rawPathToRecord: String? = null) {
        val target = allocations.firstOrNull { it.id == allocId } ?: return
        scope.launch {
            compressingAllocId = allocId
            viewModel.compressEvidencePhoto(context, uri, target.legibilityExceptionUsed).fold(
                onSuccess = { res ->
                    val idx = allocations.indexOfFirst { it.id == allocId }
                    if (idx >= 0) {
                        allocations[idx] = allocations[idx].copy(
                            localRawPhotoPath = rawPathToRecord,
                            compressedPhotoPath = res.compressedFile.absolutePath,
                            compressedBytes = res.compressedBytes,
                            reusedFromPhotoId = null,
                            reusedFromLabel = null,
                            uploadedPhotoId = null,
                            uploadedStoragePath = null,
                        )
                    }
                },
                onFailure = { err ->
                    viewModel.showMessage(toUserFacingErrorMessage(err, "No se pudo comprimir la foto."))
                },
            )
            compressingAllocId = null
        }
    }

    val takePictureLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture(),
    ) { success: Boolean ->
        val allocId = pendingCameraAllocId
        val rawPath = pendingCameraRawPath
        pendingCameraAllocId = null
        pendingCameraRawPath = null
        if (success && allocId != null && !rawPath.isNullOrBlank()) {
            processSelectedUri(allocId, Uri.fromFile(File(rawPath)), rawPath)
        } else {
            EvidencePhotoManager.cleanupLocalPath(rawPath)
        }
    }

    var queuedCameraUri by remember { mutableStateOf<Uri?>(null) }
    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted: Boolean ->
        val targetUri = queuedCameraUri
        queuedCameraUri = null
        if (granted && targetUri != null) {
            takePictureLauncher.launch(targetUri)
        } else {
            EvidencePhotoManager.cleanupLocalPath(pendingCameraRawPath)
            pendingCameraAllocId = null
            pendingCameraRawPath = null
            viewModel.showMessage("Necesitamos permiso de cámara para tomar la foto.")
        }
    }

    val expectedQty = item?.expectedQuantity?.toInt() ?: 0
    val alreadyReceived = itemAggregation?.totalReceived?.toInt() ?: 0
    val remainingExpected = (expectedQty - alreadyReceived).coerceAtLeast(0)

    val receivedQty = receivedText.toIntOrNull()
    val shelfQty = shelfText.toIntOrNull()
    val requiredForWarehouse = if (receivedQty != null && shelfQty != null && shelfQty <= receivedQty) {
        receivedQty - shelfQty
    } else {
        0
    }
    val allocatedToWarehouses = allocations.sumOf { it.quantity.coerceAtLeast(0) }
    val pendingToDistribute = requiredForWarehouse - allocatedToWarehouses

    val validation = remember(receivedQty, shelfQty, allocations.toList(), boxOrLotId) {
        ReceptionCalculator.validateMovementCapture(
            receivedQuantity = receivedQty,
            shelfQuantity = shelfQty,
            allocations = allocations.map { alloc ->
                val localExists = alloc.compressedPhotoPath?.takeIf { it.isNotBlank() }?.let { File(it).exists() } == true
                ReceptionCalculator.MovementAllocationInput(
                    warehouseId = alloc.warehouseId,
                    quantity = alloc.quantity,
                    boxOrLotId = alloc.boxOrLotId.ifBlank { boxOrLotId },
                    hasEvidencePhoto = localExists ||
                        !alloc.uploadedStoragePath.isNullOrBlank() ||
                        !alloc.reusedFromPhotoId.isNullOrBlank(),
                )
            },
            zeroExplicitlyConfirmed = false,
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .imePadding(),
    ) {
        MatherramTopBar(
            title = "Contar producto",
            subtitle = activeInvoice?.folio?.let { "Factura $it" },
            onNavigateBack = { if (postSaveSuccess) onNavigateBack() else cancelAndExit() },
            actions = {
                if (!postSaveSuccess && lockState.expiresAtEpochMs > 0L) {
                    if (remainingSeconds > 0L) {
                        val mins = remainingSeconds / 60
                        val secs = remainingSeconds % 60
                        StatusTag(
                            label = "%02d:%02d".format(mins, secs),
                            tone = if (remainingSeconds <= 45L) StatusTone.INCIDENT else StatusTone.REVIEW,
                            icon = MatherramIcons.Timer,
                        )
                    } else {
                        StatusTag(
                            label = "Expirada",
                            tone = StatusTone.INCIDENT,
                            icon = MatherramIcons.Timer,
                        )
                    }
                }
            },
        )
        ConnectivityBanner(isOnline = isOnline)
        val lockError = lockState.lockErrorMessage
        if (!lockError.isNullOrBlank() && !postSaveSuccess) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ext.statusIncidentSurface)
                    .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.xs)
                    .testTag("count_lock_error_banner"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
            ) {
                Icon(
                    imageVector = MatherramIcons.ErrorOutline,
                    contentDescription = null,
                    tint = ext.statusIncident,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = lockError,
                    style = MaterialTheme.typography.bodySmall,
                    color = ext.statusIncident,
                    modifier = Modifier.weight(1f),
                )
                if (isOnline) {
                    TextButton(
                        onClick = {
                            viewModel.acquireLockAndOpenCount(
                                invoiceId = invoiceId,
                                itemId = itemId,
                                onAcquired = { viewModel.showMessage("Reserva renovada.") },
                                onBlocked = { reason -> viewModel.showMessage(reason) },
                            )
                        },
                        modifier = Modifier.testTag("count_reacquire_lock_button"),
                    ) {
                        Text("Reintentar", color = ext.brandRedText)
                    }
                }
            }
            HorizontalDivider(color = ext.statusIncident.copy(alpha = 0.25f))
        }
        val useLocalDraftMode = !isOnline || isQuotaExhausted || lockState.isLocalFallback
        if (isOnline && (isQuotaExhausted || lockState.isLocalFallback)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ext.statusReviewSurface)
                    .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
            ) {
                Icon(
                    imageVector = MatherramIcons.Save,
                    contentDescription = null,
                    tint = ext.statusReview,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = "Límite diario alcanzado: guarda como borrador para sincronizar luego.",
                    style = MaterialTheme.typography.labelSmall,
                    color = ext.statusReview,
                )
            }
            HorizontalDivider(color = ext.statusReview.copy(alpha = 0.25f))
        }

        if (item == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                EmptyStateBlock(
                    title = "Partida no encontrada",
                    description = "Regresa a la factura para elegir otro producto.",
                    actionLabel = "Regresar",
                    onAction = onNavigateBack,
                )
            }
            return
        }

        if (postSaveSuccess) {
            val reducedMotion = LocalReducedMotion.current
            val postSaveVisible = remember {
                MutableTransitionState(reducedMotion).apply { targetState = true }
            }
            AnimatedVisibility(
                visibleState = postSaveVisible,
                enter = fadeIn(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion, MatherramMotion.EaseEnter)) +
                    scaleIn(
                        initialScale = if (reducedMotion) 1f else 0.96f,
                        animationSpec = MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion, MatherramMotion.EaseEnter),
                    ),
                modifier = Modifier.fillMaxSize(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(MatherramSpacing.lg)
                        .testTag("count_post_save_panel"),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        modifier = Modifier
                            .size(64.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(ext.statusCorrectSurface),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = "Movimiento registrado",
                            tint = ext.statusCorrect,
                            modifier = Modifier.size(34.dp),
                        )
                    }
                    Spacer(Modifier.height(MatherramSpacing.md))
                    Text(
                        text = if (isOnline) "Conteo guardado" else "Guardado en este teléfono",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(MatherramSpacing.xs))
                    Text(
                        text = "${item.productCode} · ${item.description}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = ext.textSecondary,
                    )
                    Spacer(Modifier.height(MatherramSpacing.lg))
                    MatherramPrimaryButton(
                        text = "Escanear siguiente",
                        icon = MatherramIcons.QrCodeScanner,
                        onClick = onScanNext,
                        accentStyle = true,
                        modifier = Modifier.fillMaxWidth(),
                        testTag = "count_scan_next_button",
                    )
                    Spacer(Modifier.height(MatherramSpacing.xs))
                    MatherramSecondaryButton(
                        text = "Volver a la factura",
                        onClick = onNavigateBack,
                        modifier = Modifier.fillMaxWidth(),
                        testTag = "count_back_to_invoice_button",
                    )
                }
            }
            return
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(vertical = MatherramSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
        ) {
            HairlineSection {
                Column(
                    modifier = Modifier.padding(MatherramSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = item.productCode,
                            style = MatherramTheme.opTypography.folio,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        StatusTag(
                            label = "Facturado: $expectedQty ${item.unitOfMeasure ?: "PZA"}",
                            tone = StatusTone.NEUTRAL,
                        )
                    }
                    Text(
                        text = item.description,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (!item.matchedProductName.isNullOrBlank()) {
                        Text(
                            text = "Catálogo: ${item.matchedProductName}",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                            color = ext.statusCorrect,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                    ) {
                        val isAlreadyDefinitiveShortage = itemAggregation?.isDefinitiveShortage == true
                        val isOpenPartial = alreadyReceived in 1 until expectedQty && !isAlreadyDefinitiveShortage
                        StatusTag(
                            label = when {
                                isAlreadyDefinitiveShortage -> "Faltante definitivo ($alreadyReceived / $expectedQty)"
                                isOpenPartial -> "Recepción parcial ($alreadyReceived / $expectedQty)"
                                else -> "Contado previo: $alreadyReceived / $expectedQty"
                            },
                            tone = when {
                                isAlreadyDefinitiveShortage -> StatusTone.INCIDENT
                                isOpenPartial -> StatusTone.REVIEW
                                else -> StatusTone.NEUTRAL
                            },
                        )
                        if (itemAggregation != null && itemAggregation.movementCount > 0) {
                            StatusTag(
                                label = "${itemAggregation.movementCount} mov.",
                                tone = StatusTone.NEUTRAL,
                            )
                        }
                    }
                    if (alreadyReceived in 1 until expectedQty &&
                        itemAggregation?.isDefinitiveShortage != true &&
                        activeInvoice?.statusEnum?.isTerminal() != true
                    ) {
                        MatherramSecondaryButton(
                            text = "Confirmar faltante definitivo ($remainingExpected pzas)",
                            icon = MatherramIcons.WarningAmber,
                            destructive = true,
                            onClick = { showDefinitiveShortageDialog = true },
                            modifier = Modifier.fillMaxWidth(),
                            testTag = "count_finalize_shortage_button",
                        )
                    }
                    if (savedDraft != null) {
                        StatusTag(
                            label = if (savedDraft?.pendingUpload == true) "Pendiente de subir" else "Borrador recuperado",
                            tone = StatusTone.REVIEW,
                            icon = MatherramIcons.CloudOff,
                        )
                    }
                }
            }

            SectionHeader(title = "Piezas contadas")
            HairlineSection {
                Column(
                    modifier = Modifier.padding(MatherramSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                ) {
                    NumericStepperField(
                        valueText = receivedText,
                        onValueChange = { next ->
                            val clean = next.filter { it.isDigit() }
                            receivedText = clean
                            val parsed = clean.toIntOrNull()
                            when {
                                parsed == null -> Unit
                                splitMode == "SHELF" -> shelfText = parsed.toString()
                                splitMode == "WAREHOUSE" -> {
                                    shelfText = "0"
                                    if (allocations.size == 1) {
                                        allocations[0] = allocations[0].copy(quantity = parsed)
                                    }
                                }
                                else -> {
                                    val currentShelf = shelfText.toIntOrNull() ?: 0
                                    if (currentShelf > parsed) {
                                        shelfText = parsed.toString()
                                    }
                                }
                            }
                        },
                        placeholder = "0",
                        onDelta = { delta ->
                            val base = receivedText.toIntOrNull() ?: 0
                            val updated = (base + delta).coerceAtLeast(0)
                            receivedText = updated.toString()
                            when (splitMode) {
                                "SHELF" -> shelfText = updated.toString()
                                "WAREHOUSE" -> {
                                    shelfText = "0"
                                    if (allocations.size == 1) {
                                        allocations[0] = allocations[0].copy(quantity = updated)
                                    }
                                }
                                else -> {
                                    val currentShelf = shelfText.toIntOrNull() ?: 0
                                    if (currentShelf > updated) {
                                        shelfText = updated.toString()
                                    }
                                }
                            }
                        },
                        quickSetLabel = if (remainingExpected > 0) "Completar ($remainingExpected)" else "Igualar ($expectedQty)",
                        onQuickSet = {
                            val targetVal = if (remainingExpected > 0) remainingExpected else expectedQty
                            receivedText = targetVal.toString()
                            when (splitMode) {
                                "SHELF" -> shelfText = targetVal.toString()
                                "WAREHOUSE" -> {
                                    shelfText = "0"
                                    if (allocations.size == 1) {
                                        allocations[0] = allocations[0].copy(quantity = targetVal)
                                    }
                                }
                            }
                        },
                        inputTestTag = "count_received_input",
                    )

                    if (receivedQty != null) {
                        val cumulativeAfter = alreadyReceived + receivedQty
                        val diff = cumulativeAfter - expectedQty
                        val effectiveMarkComplete = markDefinitiveShortageOnSave && receivedQty > 0 && diff < 0
                        val (tone, verdictText, icon) = when {
                            diff == 0 -> Triple(
                                StatusTone.CORRECT,
                                "Cuadra exacto ($cumulativeAfter / $expectedQty pzas)",
                                Icons.Default.CheckCircle,
                            )
                            diff < 0 && effectiveMarkComplete -> Triple(
                                StatusTone.INCIDENT,
                                "Faltante definitivo ($cumulativeAfter / $expectedQty · faltan ${abs(diff)})",
                                MatherramIcons.ErrorOutline,
                            )
                            diff < 0 -> Triple(
                                StatusTone.REVIEW,
                                "Recepción parcial ($cumulativeAfter / $expectedQty · faltan ${abs(diff)})",
                                MatherramIcons.WarningAmber,
                            )
                            else -> Triple(
                                StatusTone.INCIDENT,
                                "Sobrante (+$diff sobre $expectedQty)",
                                MatherramIcons.WarningAmber,
                            )
                        }
                        StatusTag(label = verdictText, tone = tone, icon = icon)

                        if (receivedQty > 0 && diff < 0 && activeInvoice?.statusEnum?.isTerminal() != true) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clip(MaterialTheme.shapes.small)
                                    .background(if (markDefinitiveShortageOnSave) ext.statusIncidentSurface else ext.surfaceSubtle)
                                    .border(
                                        1.dp,
                                        if (markDefinitiveShortageOnSave) ext.statusIncident else ext.divider,
                                        MaterialTheme.shapes.small,
                                    )
                                    .clickable { markDefinitiveShortageOnSave = !markDefinitiveShortageOnSave }
                                    .padding(end = MatherramSpacing.sm)
                                    .testTag("count_mark_complete_shortage_row"),
                            ) {
                                Checkbox(
                                    checked = markDefinitiveShortageOnSave,
                                    onCheckedChange = { markDefinitiveShortageOnSave = it },
                                    colors = CheckboxDefaults.colors(checkedColor = ext.brandRed),
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("count_mark_complete_shortage_checkbox"),
                                )
                                Text(
                                    text = "Confirmar faltante definitivo al guardar (las ${abs(diff)} restantes no llegaron)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (markDefinitiveShortageOnSave) ext.statusIncident else ext.textSecondary,
                                )
                            }
                        }
                    }
                }
            }

            SectionHeader(title = "¿Dónde se guardará?")
            val reducedMotion = LocalReducedMotion.current
            HairlineSection {
                Column(
                    modifier = Modifier
                        .padding(MatherramSpacing.md)
                        .animateContentSize(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion)),
                    verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                ) {
                    if (receivedQty == null || receivedQty <= 0) {
                        Text(
                            text = if (receivedQty == 0) {
                                "Con 0 piezas no hace falta elegir anaquel ni bodega."
                            } else {
                                "Primero indica cuántas piezas llegaron arriba."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.textSecondary,
                        )
                    } else {
                        MatherramSegmentedControl(
                            options = listOf(
                                "SHELF" to "Solo anaquel",
                                "WAREHOUSE" to "Solo bodega",
                                "BOTH" to "Ambos",
                            ),
                            selectedKey = splitMode,
                            onSelect = { nextMode ->
                                splitMode = nextMode
                                when (nextMode) {
                                    "SHELF" -> {
                                        shelfText = receivedQty.toString()
                                        allocations.clear()
                                    }
                                    "WAREHOUSE" -> {
                                        shelfText = "0"
                                        if (allocations.size == 1) {
                                            allocations[0] = allocations[0].copy(quantity = receivedQty)
                                        }
                                    }
                                    "BOTH" -> {
                                        val cur = shelfText.toIntOrNull() ?: 0
                                        if (cur >= receivedQty) {
                                            shelfText = "0"
                                        }
                                    }
                                }
                            },
                        )

                        if (splitMode == "SHELF") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.small)
                                    .background(ext.statusCorrectSurface)
                                    .border(1.dp, ext.statusCorrect.copy(alpha = 0.35f), MaterialTheme.shapes.small)
                                    .padding(MatherramSpacing.sm),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.CheckCircle,
                                    contentDescription = null,
                                    tint = ext.statusCorrect,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = "Las $receivedQty pzas van directo a anaquel. No necesita foto.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = ext.statusCorrect,
                                )
                            }
                        }

                        if (splitMode == "BOTH") {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.small)
                                    .background(ext.surfaceSubtle)
                                    .border(1.dp, ext.divider, MaterialTheme.shapes.small)
                                    .padding(MatherramSpacing.sm),
                                verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                            ) {
                                Text(
                                    text = "¿Cuántas van a anaquel (exhibición)?",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                NumericStepperField(
                                    valueText = shelfText,
                                    onValueChange = { next ->
                                        val digits = next.filter { it.isDigit() }
                                        val clamped = digits.toIntOrNull()?.coerceIn(0, receivedQty)
                                        shelfText = clamped?.toString() ?: ""
                                    },
                                    placeholder = "0",
                                    onDelta = { delta ->
                                        val base = shelfText.toIntOrNull() ?: 0
                                        shelfText = (base + delta).coerceIn(0, receivedQty).toString()
                                    },
                                    quickSetLabel = null,
                                    onQuickSet = null,
                                    inputTestTag = "count_shelf_input",
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(MaterialTheme.shapes.small)
                                        .background(ext.surfaceSubtle)
                                        .border(1.dp, ext.divider, MaterialTheme.shapes.small)
                                        .padding(MatherramSpacing.sm),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    Text("En anaquel", style = MaterialTheme.typography.labelSmall, color = ext.textSecondary)
                                    Text(
                                        text = "${shelfQty ?: 0}",
                                        style = MatherramTheme.opTypography.metricValue,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(MaterialTheme.shapes.small)
                                        .background(if (requiredForWarehouse > 0) ext.brandRedTint else ext.surfaceSubtle)
                                        .border(
                                            1.dp,
                                            if (requiredForWarehouse > 0) ext.brandRed.copy(alpha = 0.45f) else ext.divider,
                                            MaterialTheme.shapes.small,
                                        )
                                        .padding(MatherramSpacing.sm),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    Text("Para bodega", style = MaterialTheme.typography.labelSmall, color = ext.textSecondary)
                                    Text(
                                        text = "$requiredForWarehouse",
                                        style = MatherramTheme.opTypography.metricValue,
                                        color = if (requiredForWarehouse > 0) ext.brandRed else MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.testTag("count_warehouse_value"),
                                    )
                                }
                            }
                        }

                        if (requiredForWarehouse > 0) {
                            if (splitMode == "WAREHOUSE") {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(MaterialTheme.shapes.small)
                                        .background(ext.surfaceSubtle)
                                        .border(1.dp, ext.divider, MaterialTheme.shapes.small)
                                        .padding(horizontal = MatherramSpacing.sm, vertical = MatherramSpacing.xs),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "Piezas para bodega",
                                            style = MaterialTheme.typography.titleSmall,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        Text(
                                            text = when {
                                                pendingToDistribute == 0 -> "Listo en ${allocations.count { it.quantity > 0 }} bodega(s)"
                                                pendingToDistribute > 0 -> "Faltan $pendingToDistribute pzas por ubicar"
                                                else -> "Sobran ${abs(pendingToDistribute)} pzas asignadas"
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (pendingToDistribute == 0) ext.statusCorrect else ext.statusIncident,
                                        )
                                    }
                                    Text(
                                        text = "$requiredForWarehouse",
                                        style = MatherramTheme.opTypography.quantityHero,
                                        color = ext.brandRed,
                                        modifier = Modifier.testTag("count_warehouse_value"),
                                    )
                                }
                            }

                            if (allocations.isEmpty()) {
                                if (recentWarehouseIds.isNotEmpty()) {
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(
                                            text = "Bodegas usadas recientemente:",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = ext.textSecondary,
                                        )
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .horizontalScroll(rememberScrollState()),
                                            horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                                        ) {
                                            recentWarehouseIds.forEach { wid ->
                                                WarehouseCatalog.findById(wid)?.let { loc ->
                                                    QuickIncrementChip(
                                                        text = loc.id,
                                                        emphasized = false,
                                                        onClick = {
                                                            allocations.add(
                                                                LocalStorageAllocationDraft(
                                                                    id = UUID.randomUUID().toString(),
                                                                    warehouseId = loc.id,
                                                                    quantity = requiredForWarehouse,
                                                                    boxOrLotId = boxOrLotId.trim(),
                                                                ),
                                                            )
                                                        },
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                                MatherramPrimaryButton(
                                    text = "Elegir bodega (M1–M1000)",
                                    icon = Icons.Default.Place,
                                    accentStyle = false,
                                    onClick = { addingNewWarehouse = true },
                                    modifier = Modifier.fillMaxWidth(),
                                    testTag = "count_select_first_warehouse_button",
                                )
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "Bodegas (foto con cámara)",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    TextButton(
                                        onClick = { addingNewWarehouse = true },
                                        modifier = Modifier.testTag("count_add_warehouse_button"),
                                    ) {
                                        Icon(Icons.Default.Add, contentDescription = null, tint = ext.brandRed, modifier = Modifier.size(18.dp))
                                        Text(" Otra bodega", color = ext.brandRed)
                                    }
                                }

                                allocations.forEachIndexed { idx, alloc ->
                                    WarehouseAllocationCard(
                                        index = idx,
                                        allocation = alloc,
                                        isCompressing = compressingAllocId == alloc.id,
                                        canReusePhotos = invoiceEvidencePhotos.isNotEmpty(),
                                        onSelectWarehouse = { warehousePickerTargetAllocId = alloc.id },
                                        onQuantityChange = { newQty ->
                                            allocations[idx] = alloc.copy(quantity = newQty.coerceAtLeast(0))
                                        },
                                        onFillRemaining = {
                                            val otherSum = allocations.filterIndexed { i, _ -> i != idx }.sumOf { it.quantity }
                                            val fill = (requiredForWarehouse - otherSum).coerceAtLeast(0)
                                            allocations[idx] = alloc.copy(quantity = fill)
                                        },
                                        onBoxLotChange = { nextLot ->
                                            allocations[idx] = alloc.copy(boxOrLotId = nextLot)
                                        },
                                        onTakePhoto = {
                                            val (uri, file) = EvidencePhotoManager.createTempCameraCaptureUri(context)
                                            pendingCameraAllocId = alloc.id
                                            pendingCameraRawPath = file.absolutePath
                                            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                                                PackageManager.PERMISSION_GRANTED
                                            ) {
                                                takePictureLauncher.launch(uri)
                                            } else {
                                                queuedCameraUri = uri
                                                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                                            }
                                        },
                                        onReuseExistingPhoto = {
                                            reusePhotoTargetAllocId = alloc.id
                                        },
                                        onToggleLegibilityException = { checked ->
                                            allocations[idx] = alloc.copy(legibilityExceptionUsed = checked)
                                        },
                                        onRemovePhoto = {
                                            EvidencePhotoManager.cleanupLocalPath(alloc.compressedPhotoPath)
                                            EvidencePhotoManager.cleanupLocalPath(alloc.localRawPhotoPath)
                                            allocations[idx] = alloc.copy(
                                                compressedPhotoPath = null,
                                                localRawPhotoPath = null,
                                                compressedBytes = 0L,
                                                reusedFromPhotoId = null,
                                                reusedFromLabel = null,
                                                uploadedPhotoId = null,
                                                uploadedStoragePath = null,
                                            )
                                        },
                                        onRemoveAllocation = {
                                            EvidencePhotoManager.cleanupLocalPath(alloc.compressedPhotoPath)
                                            EvidencePhotoManager.cleanupLocalPath(alloc.localRawPhotoPath)
                                            allocations.removeAt(idx)
                                        },
                                    )
                                }
                            }
                        }
                    }

                    if (!validation.isValid && !validation.requiresZeroConfirmation && receivedQty != null) {
                        Text(
                            text = validation.errorMessage.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.statusIncident,
                        )
                    }
                }
            }

            SectionHeader(title = "Notas (opcional)")
            HairlineSection {
                Column(modifier = Modifier.padding(MatherramSpacing.md)) {
                    MatherramTextField(
                        value = observations,
                        onValueChange = { observations = it },
                        label = "Observaciones",
                        placeholder = "Ej. Caja abierta en M14",
                        singleLine = false,
                        testTag = "count_observations_input",
                    )
                }
            }
            Spacer(Modifier.height(MatherramSpacing.xs))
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
                        .padding(MatherramSpacing.md),
                    horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                ) {
                    val effectiveMarkCompleteOnSubmit = markDefinitiveShortageOnSave &&
                        (receivedQty ?: 0) > 0 &&
                        (alreadyReceived + (receivedQty ?: 0)) < expectedQty &&
                        activeInvoice?.statusEnum?.isTerminal() != true
                    if (useLocalDraftMode) {
                        MatherramSecondaryButton(
                            text = "Guardar borrador",
                            icon = MatherramIcons.Save,
                            enabled = receivedQty != null && shelfQty != null && shelfQty <= receivedQty &&
                                (validation.isValid || validation.requiresZeroConfirmation),
                            onClick = {
                                val opId = lockState.operationId.ifBlank {
                                    "op_${UUID.randomUUID().toString().replace("-", "").take(18)}"
                                }
                                viewModel.saveOfflineCountDraft(
                                    LocalCountDraft(
                                        invoiceId = invoiceId,
                                        itemId = itemId,
                                        operationId = opId,
                                        productCode = item.productCode,
                                        receivedQuantity = receivedQty ?: 0,
                                        shelfQuantity = shelfQty ?: 0,
                                        boxOrLotId = boxOrLotId.trim(),
                                        observations = observations.trim(),
                                        allocations = allocations.toList(),
                                        pendingUpload = true,
                                        markComplete = effectiveMarkCompleteOnSubmit,
                                        savedAtEpochMs = System.currentTimeMillis(),
                                    ),
                                )
                                postSaveSuccess = true
                            },
                            modifier = Modifier.fillMaxWidth(),
                            testTag = "count_save_offline_draft_button",
                        )
                    } else {
                        val canSubmit = (validation.isValid || validation.requiresZeroConfirmation) &&
                            compressingAllocId == null &&
                            !lockState.isSubmitting
                        MatherramPrimaryButton(
                            text = if (effectiveMarkCompleteOnSubmit) "Confirmar faltante definitivo" else "Confirmar conteo",
                            icon = Icons.Default.CheckCircle,
                            enabled = canSubmit,
                            loading = lockState.isSubmitting,
                            accentStyle = true,
                            onClick = {
                                val rec = receivedQty ?: return@MatherramPrimaryButton
                                val sh = shelfQty ?: return@MatherramPrimaryButton
                                if (validation.requiresZeroConfirmation) {
                                    showZeroConfirmDialog = true
                                } else {
                                    viewModel.submitMovementWithEvidence(
                                        context = context,
                                        invoiceId = invoiceId,
                                        itemId = itemId,
                                        productCode = item.productCode,
                                        receivedQuantity = rec,
                                        shelfQuantity = sh,
                                        allocations = allocations.toList(),
                                        zeroConfirmed = false,
                                        observations = observations.trim(),
                                        boxOrLotId = boxOrLotId.trim(),
                                        markComplete = effectiveMarkCompleteOnSubmit,
                                        onConfirmed = { postSaveSuccess = true },
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            testTag = "count_confirm_button",
                        )
                    }
                }
            }
        }
    }

    if (showDefinitiveShortageDialog && item != null) {
        val cleanReason = shortageReasonInput.trim()
        AlertDialog(
            onDismissRequest = { showDefinitiveShortageDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Confirmar faltante definitivo", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    Text(
                        text = "Facturadas: $expectedQty · Contadas hasta ahora: $alreadyReceived · Faltante definitivo: $remainingExpected pzas.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = "No se duplicarán conteos anteriores ni se inventarán piezas en cero; la partida quedará cerrada como faltante definitivo.",
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.textSecondary,
                    )
                    MatherramTextField(
                        value = shortageReasonInput,
                        onValueChange = { shortageReasonInput = it },
                        label = "Motivo del faltante definitivo *",
                        placeholder = "Ej. Proveedor envió caja incompleta",
                        singleLine = false,
                        testTag = "count_shortage_reason_input",
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = cleanReason.length >= 4,
                    onClick = {
                        showDefinitiveShortageDialog = false
                        viewModel.confirmDefinitiveShortage(
                            invoiceId = invoiceId,
                            itemId = itemId,
                            reason = cleanReason,
                            onCompleted = { postSaveSuccess = true },
                        )
                    },
                    modifier = Modifier.testTag("count_shortage_confirm_dialog_button"),
                ) { Text("Confirmar faltante", color = ext.brandRedText) }
            },
            dismissButton = {
                TextButton(onClick = { showDefinitiveShortageDialog = false }) { Text("Cancelar") }
            },
        )
    }

    if (showZeroConfirmDialog && item != null) {
        MatherramConfirmDialog(
            title = "Confirmar 0 piezas",
            body = "Se registrará que no llegó ninguna pieza de ${item.productCode} (esperadas: $expectedQty).",
            confirmLabel = "Confirmar 0 piezas",
            destructive = true,
            onDismiss = { showZeroConfirmDialog = false },
            onConfirm = {
                showZeroConfirmDialog = false
                viewModel.submitMovementWithEvidence(
                    context = context,
                    invoiceId = invoiceId,
                    itemId = itemId,
                    productCode = item.productCode,
                    receivedQuantity = 0,
                    shelfQuantity = 0,
                    allocations = emptyList(),
                    zeroConfirmed = true,
                    observations = observations.trim(),
                    boxOrLotId = boxOrLotId.trim(),
                    onConfirmed = { postSaveSuccess = true },
                )
            },
        )
    }

    if (addingNewWarehouse || warehousePickerTargetAllocId != null) {
        WarehousePickerDialog(
            recentWarehouseIds = recentWarehouseIds,
            onDismiss = {
                addingNewWarehouse = false
                warehousePickerTargetAllocId = null
            },
            onSelectWarehouse = { loc ->
                val targetId = warehousePickerTargetAllocId
                if (targetId != null) {
                    val idx = allocations.indexOfFirst { it.id == targetId }
                    if (idx >= 0) {
                        allocations[idx] = allocations[idx].copy(warehouseId = loc.id)
                    }
                } else {
                    val remaining = (requiredForWarehouse - allocations.sumOf { it.quantity }).coerceAtLeast(0)
                    allocations.add(
                        LocalStorageAllocationDraft(
                            id = UUID.randomUUID().toString(),
                            warehouseId = loc.id,
                            quantity = remaining,
                            boxOrLotId = boxOrLotId.trim(),
                        ),
                    )
                }
                addingNewWarehouse = false
                warehousePickerTargetAllocId = null
            },
        )
    }

    reusePhotoTargetAllocId?.let { targetAllocId ->
        ReuseInvoicePhotoDialog(
            photos = invoiceEvidencePhotos,
            onDismiss = { reusePhotoTargetAllocId = null },
            onSelectPhoto = { rec ->
                val idx = allocations.indexOfFirst { it.id == targetAllocId }
                if (idx >= 0) {
                    allocations[idx] = allocations[idx].copy(
                        reusedFromPhotoId = rec.photoId,
                        reusedFromLabel = "${rec.warehouseId} · ${rec.productCode}",
                        uploadedStoragePath = rec.storagePath,
                        compressedPhotoPath = null,
                        localRawPhotoPath = null,
                    )
                }
                reusePhotoTargetAllocId = null
            },
        )
    }
}

@Composable
private fun WarehouseAllocationCard(
    index: Int,
    allocation: LocalStorageAllocationDraft,
    isCompressing: Boolean,
    canReusePhotos: Boolean,
    onSelectWarehouse: () -> Unit,
    onQuantityChange: (Int) -> Unit,
    onFillRemaining: () -> Unit,
    @Suppress("UNUSED_PARAMETER") onBoxLotChange: (String) -> Unit,
    onTakePhoto: () -> Unit,
    onReuseExistingPhoto: () -> Unit,
    onToggleLegibilityException: (Boolean) -> Unit,
    onRemovePhoto: () -> Unit,
    onRemoveAllocation: () -> Unit,
) {
    val ext = MatherramTheme.colors
    val loc = WarehouseCatalog.findById(allocation.warehouseId)
    val localPhotoAvailable = remember(allocation.compressedPhotoPath) {
        allocation.compressedPhotoPath?.takeIf { it.isNotBlank() }?.let { File(it).exists() } == true
    }
    val hasPhoto = localPhotoAvailable ||
        !allocation.reusedFromPhotoId.isNullOrBlank() ||
        !allocation.uploadedStoragePath.isNullOrBlank()

    val reducedMotion = LocalReducedMotion.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion))
            .clip(MaterialTheme.shapes.small)
            .background(ext.surfaceSubtle)
            .border(1.dp, if (hasPhoto || allocation.quantity == 0) ext.borderStrong else ext.statusIncident, MaterialTheme.shapes.small)
            .padding(MatherramSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                onClick = onSelectWarehouse,
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, ext.brandRed),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(Icons.Default.Place, contentDescription = null, tint = ext.brandRed, modifier = Modifier.size(16.dp))
                    Text(
                        text = loc?.displayName ?: "Elegir bodega #${index + 1}",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = ext.brandRed,
                    )
                }
            }
            IconButton(
                onClick = onRemoveAllocation,
                modifier = Modifier.minimumInteractiveComponentSize(),
            ) {
                Icon(MatherramIcons.DeleteOutline, contentDescription = "Eliminar bodega", tint = ext.statusIncident)
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
        ) {
            MatherramTextField(
                value = if (allocation.quantity == 0) "" else allocation.quantity.toString(),
                onValueChange = { raw ->
                    val parsed = raw.filter(Char::isDigit).toIntOrNull() ?: 0
                    onQuantityChange(parsed)
                },
                label = "Piezas en ${loc?.id ?: "bodega"}",
                placeholder = "0",
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
                testTag = "warehouse_qty_input_${allocation.id}",
            )
            QuickIncrementChip(
                text = "Resto",
                onClick = onFillRemaining,
                emphasized = true,
            )
        }

        if (allocation.quantity > 0) {
            HorizontalDivider(color = ext.divider)
            Text(
                text = if (hasPhoto) {
                    "Evidencia lista (${loc?.displayName ?: "Bodega"})"
                } else {
                    "Falta foto — tómala para confirmar (${loc?.displayName ?: "Bodega"})"
                },
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = if (hasPhoto) ext.statusCorrect else ext.statusIncident,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
            ) {
                MatherramPrimaryButton(
                    text = "Tomar foto",
                    icon = MatherramIcons.CameraAlt,
                    accentStyle = !hasPhoto,
                    onClick = onTakePhoto,
                    modifier = Modifier.weight(1f),
                    testTag = "alloc_camera_btn_${allocation.id}",
                )
                if (canReusePhotos) {
                    MatherramSecondaryButton(
                        text = "Otra de factura",
                        icon = MatherramIcons.ContentCopy,
                        onClick = onReuseExistingPhoto,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable { onToggleLegibilityException(!allocation.legibilityExceptionUsed) },
            ) {
                Checkbox(
                    checked = allocation.legibilityExceptionUsed,
                    onCheckedChange = onToggleLegibilityException,
                    colors = CheckboxDefaults.colors(checkedColor = ext.brandRed),
                    modifier = Modifier.minimumInteractiveComponentSize(),
                )
                Text(
                    text = "Etiqueta pequeña (permitir foto hasta 600 KB)",
                    style = MaterialTheme.typography.labelSmall,
                    color = ext.textSecondary,
                )
            }

            if (isCompressing) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    MatherramIndeterminateProgressBar()
                    Text("Optimizando foto…", style = MaterialTheme.typography.labelSmall, color = ext.textSecondary)
                }
            } else if (!allocation.compressedPhotoPath.isNullOrBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                ) {
                    AsyncImage(
                        model = File(allocation.compressedPhotoPath),
                        contentDescription = "Foto ${loc?.displayName.orEmpty()}",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(64.dp)
                            .clip(MaterialTheme.shapes.small)
                            .border(1.dp, ext.divider, MaterialTheme.shapes.small),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        val kb = (allocation.compressedBytes / 1024L).coerceAtLeast(1L)
                        StatusTag(label = "Lista · $kb KB", tone = StatusTone.CORRECT)
                        Text(
                            text = "Comprimida y lista para subir",
                            style = MaterialTheme.typography.labelSmall,
                            color = ext.textSecondary,
                        )
                    }
                    IconButton(onClick = onRemovePhoto) {
                        Icon(Icons.Default.Close, contentDescription = "Quitar foto", tint = ext.textSecondary)
                    }
                }
            } else if (!allocation.reusedFromPhotoId.isNullOrBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusTag(
                        label = "Foto compartida: ${allocation.reusedFromLabel ?: allocation.reusedFromPhotoId}",
                        tone = StatusTone.CORRECT,
                    )
                    IconButton(onClick = onRemovePhoto) {
                        Icon(Icons.Default.Close, contentDescription = "Quitar foto", tint = ext.textSecondary)
                    }
                }
            }
        }
    }
}

@Composable
private fun WarehousePickerDialog(
    recentWarehouseIds: List<String>,
    onDismiss: () -> Unit,
    onSelectWarehouse: (com.example.domain.catalog.WarehouseLocation) -> Unit,
) {
    val ext = MatherramTheme.colors
    var query by remember { mutableStateOf("") }
    val results = remember(query, recentWarehouseIds) {
        WarehouseCatalog.search(query = query, recentIds = recentWarehouseIds, limit = 80)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        title = { Text("Elegir bodega (M1–M1000)", style = MaterialTheme.typography.titleMedium) },
        text = {
            MatherramDialogEntrance {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                ) {
                MatherramTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = "Buscar número o clave",
                    placeholder = "Ej. 14, M14",
                    leadingIcon = Icons.Default.Search,
                    testTag = "warehouse_search_input",
                )
                if (recentWarehouseIds.isNotEmpty() && query.isBlank()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        recentWarehouseIds.forEach { wid ->
                            WarehouseCatalog.findById(wid)?.let { loc ->
                                QuickIncrementChip(
                                    text = loc.id,
                                    onClick = { onSelectWarehouse(loc) },
                                )
                            }
                        }
                    }
                }
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(results, key = { it.id }) { loc ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.small)
                                .background(ext.surfaceSubtle)
                                .border(1.dp, ext.borderStrong, MaterialTheme.shapes.small)
                                .clickable { onSelectWarehouse(loc) }
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(loc.displayName, style = MaterialTheme.typography.titleSmall)
                            Text(loc.id, style = MatherramTheme.opTypography.productCode, color = ext.brandRed)
                        }
                    }
                }
            }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cerrar", color = ext.brandRed) }
        },
    )
}

@Composable
private fun ReuseInvoicePhotoDialog(
    photos: List<EvidencePhotoRecord>,
    onDismiss: () -> Unit,
    onSelectPhoto: (EvidencePhotoRecord) -> Unit,
) {
    val ext = MatherramTheme.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        title = { Text("Usar foto de esta factura", style = MaterialTheme.typography.titleMedium) },
        text = {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(photos, key = { it.id.ifBlank { it.photoId } }) { rec ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.small)
                            .background(ext.surfaceSubtle)
                            .border(1.dp, ext.borderStrong, MaterialTheme.shapes.small)
                            .clickable { onSelectPhoto(rec) }
                            .padding(12.dp),
                    ) {
                        Text(
                            text = "${rec.warehouseId} · ${rec.productCode}",
                            style = MatherramTheme.opTypography.productCode,
                        )
                        Text(
                            text = "${rec.employeeName} · ${rec.storedQuantity} pzas" +
                                (rec.boxOrLotId?.let { " · Lote $it" } ?: ""),
                            style = MaterialTheme.typography.labelSmall,
                            color = ext.textSecondary,
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar", color = ext.brandRed) }
        },
    )
}

@Composable
private fun NumericStepperField(
    valueText: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    onDelta: (Int) -> Unit,
    quickSetLabel: String?,
    onQuickSet: (() -> Unit)?,
    inputTestTag: String,
) {
    Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
        ) {
            StepperButton(
                label = "−1",
                icon = MatherramIcons.Remove,
                onClick = { onDelta(-1) },
                testTag = "${inputTestTag}_minus_1",
            )
            MatherramTextField(
                value = valueText,
                onValueChange = onValueChange,
                label = "Cantidad",
                placeholder = placeholder,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
                testTag = inputTestTag,
            )
            StepperButton(
                label = "+1",
                icon = Icons.Default.Add,
                onClick = { onDelta(1) },
                testTag = "${inputTestTag}_plus_1",
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
        ) {
            QuickIncrementChip(text = "+5", onClick = { onDelta(5) }, modifier = Modifier.weight(1f))
            QuickIncrementChip(text = "+10", onClick = { onDelta(10) }, modifier = Modifier.weight(1f))
            if (quickSetLabel != null && onQuickSet != null) {
                QuickIncrementChip(
                    text = quickSetLabel,
                    onClick = onQuickSet,
                    modifier = Modifier.weight(2f),
                    emphasized = true,
                )
            }
        }
    }
}

@Composable
private fun StepperButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
    testTag: String,
) {
    val ext = MatherramTheme.colors
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.small,
        color = ext.surfaceSubtle,
        border = BorderStroke(1.dp, ext.borderStrong),
        modifier = Modifier
            .size(52.dp)
            .testTag(testTag),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun QuickIncrementChip(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    emphasized: Boolean = false,
) {
    val ext = MatherramTheme.colors
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.small,
        color = if (emphasized) ext.brandRedTint else ext.surfaceSubtle,
        border = BorderStroke(
            1.dp,
            if (emphasized) ext.brandRed else ext.borderStrong,
        ),
        modifier = modifier.heightIn(min = 48.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = MatherramSpacing.xs),
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = if (emphasized) ext.brandRed else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
        }
    }
}
