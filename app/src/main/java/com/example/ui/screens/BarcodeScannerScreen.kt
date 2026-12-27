package com.example.ui.screens

import com.example.ui.theme.MatherramIcons
import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.domain.model.Invoice
import com.example.domain.model.InvoiceItem
import com.example.domain.model.ItemCountStatus
import com.example.domain.model.UserAccount
import com.example.ui.components.ConnectivityBanner
import com.example.ui.components.EmptyStateBlock
import com.example.ui.components.MatherramDialogEntrance
import com.example.ui.components.MatherramPrimaryButton
import com.example.ui.components.MatherramSecondaryButton
import com.example.ui.components.MatherramSegmentedControl
import com.example.ui.components.MatherramTextField
import com.example.ui.components.MatherramTopBar
import com.example.ui.components.StatusTag
import com.example.ui.components.StatusTone
import com.example.ui.components.StructuredPanel
import com.example.ui.theme.LocalReducedMotion
import com.example.ui.theme.MatherramMotion
import com.example.ui.theme.MatherramSpacing
import com.example.ui.theme.MatherramTheme
import com.example.ui.viewmodel.MainViewModel
import com.example.ui.viewmodel.UiState
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

private const val SCANNER_TAG = "BarcodeScannerScreen"
private const val SCAN_COOLDOWN_MS = 1800L

@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BarcodeScannerScreen(
    account: UserAccount,
    viewModel: MainViewModel,
    onOpenCountCapture: (invoiceId: String, itemId: String) -> Unit,
    onOpenReceptions: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val ext = MatherramTheme.colors
    val scope = rememberCoroutineScope()

    val isOnline by viewModel.isOnline.collectAsStateWithLifecycle()
    val prefs by viewModel.localPreferences.collectAsStateWithLifecycle()
    val invoicesState by viewModel.invoicesState.collectAsStateWithLifecycle()
    val activeInvoice by viewModel.activeInvoice.collectAsStateWithLifecycle()
    val itemsState by viewModel.activeInvoiceItems.collectAsStateWithLifecycle()

    val openInvoices = remember(invoicesState) {
        (invoicesState as? UiState.Success)?.data
            ?.filter { it.statusEnum.isOpenForCounting() }
            .orEmpty()
    }
    val activeItems = remember(itemsState) {
        (itemsState as? UiState.Success)?.data.orEmpty()
    }

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasCameraPermission = granted
    }

    val reducedMotion = LocalReducedMotion.current
    var torchEnabled by remember { mutableStateOf(false) }
    var scannerPaused by remember { mutableStateOf(false) }
    var lastScanEpochMs by remember { mutableLongStateOf(0L) }
    var scanConfirmedCode by remember { mutableStateOf<String?>(null) }
    var showInvoicePicker by remember { mutableStateOf(false) }
    var showManualInput by remember { mutableStateOf(false) }
    var showDescriptionSearch by remember { mutableStateOf(false) }
    var unknownScannedCode by remember { mutableStateOf<Pair<String, String?>?>(null) }
    var blockedAlertMessage by remember { mutableStateOf<String?>(null) }
    var alreadyCountedItem by remember { mutableStateOf<InvoiceItem?>(null) }

    LaunchedEffect(scanConfirmedCode) {
        if (scanConfirmedCode != null) {
            delay(MatherramMotion.ScanConfirmMs.toLong() + 140L)
            scanConfirmedCode = null
        }
    }

    var toneGenerator by remember { mutableStateOf<ToneGenerator?>(null) }
    LaunchedEffect(prefs.scannerBeepEnabled) {
        if (prefs.scannerBeepEnabled && toneGenerator == null) {
            toneGenerator = withContext(Dispatchers.IO) {
                try {
                    ToneGenerator(AudioManager.STREAM_MUSIC, 100)
                } catch (_: Exception) {
                    try {
                        ToneGenerator(AudioManager.STREAM_NOTIFICATION, 100)
                    } catch (_: Exception) {
                        null
                    }
                }
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            toneGenerator?.release()
            toneGenerator = null
        }
    }

    LaunchedEffect(openInvoices, activeInvoice) {
        val current = activeInvoice
        if ((current == null || !current.statusEnum.isOpenForCounting()) && openInvoices.size == 1) {
            viewModel.selectActiveInvoice(openInvoices.first().id)
        }
    }

    fun triggerFeedback() {
        if (prefs.scannerBeepEnabled) {
            try {
                toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP2, 150)
            } catch (_: Exception) {
                try {
                    toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
                } catch (_: Exception) {
                }
            }
        }
        if (prefs.scannerHapticsEnabled) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        }
    }

    fun processScannedCode(rawCode: String, formatLabel: String?) {
        val invoice = activeInvoice
        if (invoice == null || !invoice.statusEnum.isOpenForCounting()) {
            showInvoicePicker = true
            return
        }
        val clean = rawCode.trim()
        if (clean.isBlank()) return

        triggerFeedback()
        scanConfirmedCode = clean
        scannerPaused = true

        scope.launch {
            val matched = viewModel.resolveBarcodeForActiveInvoice(clean)
            if (matched == null) {
                unknownScannedCode = clean to formatLabel
                return@launch
            }
            if (matched.excludedNonInventory) {
                blockedAlertMessage = "Este producto no es inventariable y está excluido del conteo."
                return@launch
            }
            if (matched.statusEnum.isCounted() && matched.statusEnum != ItemCountStatus.PARTIAL) {
                alreadyCountedItem = matched
                return@launch
            }
            viewModel.acquireLockAndOpenCount(
                invoiceId = invoice.id,
                itemId = matched.id,
                onAcquired = {
                    onOpenCountCapture(invoice.id, matched.id)
                },
                onBlocked = { reason ->
                    blockedAlertMessage = reason
                },
            )
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        val currentOpenInvoice = activeInvoice?.takeIf { it.statusEnum.isOpenForCounting() }

        MatherramTopBar(
            title = "Escáner",
            subtitle = currentOpenInvoice?.let {
                "Folio ${it.folio} · ${it.pendingCodes} pendientes"
            } ?: "Elige una factura abierta para comenzar",
            actions = {
                MatherramSecondaryButton(
                    text = currentOpenInvoice?.folio ?: "Elegir factura",
                    icon = MatherramIcons.ReceiptLong,
                    onClick = { showInvoicePicker = true },
                    testTag = "scanner_select_invoice_button",
                )
            },
        )

        ConnectivityBanner(isOnline = isOnline)

        if (currentOpenInvoice == null) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                EmptyStateBlock(
                    title = "Elige una factura para escanear",
                    description = if (openInvoices.isEmpty()) {
                        "No hay recepciones abiertas en este momento."
                    } else {
                        "Selecciona la factura que vas a revisar."
                    },
                    icon = MatherramIcons.QrCodeScanner,
                    actionLabel = if (openInvoices.isNotEmpty()) "Elegir factura" else "Ver recepciones",
                    onAction = {
                        if (openInvoices.isNotEmpty()) showInvoicePicker = true else onOpenReceptions()
                    },
                )
            }
        } else if (!hasCameraPermission) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(MatherramSpacing.lg),
                contentAlignment = Alignment.Center,
            ) {
                StructuredPanel {
                    Column(
                        modifier = Modifier.padding(MatherramSpacing.lg),
                        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.md),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(ext.brandRedTint),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = MatherramIcons.CameraAlt,
                                contentDescription = "Permiso de cámara",
                                tint = ext.brandRed,
                                modifier = Modifier.size(28.dp),
                            )
                        }
                        Text(
                            text = "Necesitamos acceso a la cámara",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = "Activa la cámara para leer códigos de barras o QR, o busca los productos manualmente.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = ext.textSecondary,
                            textAlign = TextAlign.Center,
                        )
                        MatherramPrimaryButton(
                            text = "Permitir cámara",
                            icon = MatherramIcons.CameraAlt,
                            onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                            accentStyle = true,
                            modifier = Modifier.fillMaxWidth(),
                            testTag = "grant_camera_permission_button",
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                        ) {
                            MatherramSecondaryButton(
                                text = "Código manual",
                                icon = MatherramIcons.Keyboard,
                                onClick = { showManualInput = true },
                                modifier = Modifier.weight(1f),
                                testTag = "scanner_manual_no_cam_button",
                            )
                            MatherramSecondaryButton(
                                text = "Buscar nombre",
                                icon = Icons.Default.Search,
                                onClick = { showDescriptionSearch = true },
                                modifier = Modifier.weight(1f),
                                testTag = "scanner_search_no_cam_button",
                            )
                        }
                    }
                }
            }
        } else {
            var cameraMounted by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                delay(120L)
                cameraMounted = true
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(Color.Black),
            ) {
                if (cameraMounted) {
                    CameraBarcodePreview(
                        torchEnabled = torchEnabled,
                        paused = scannerPaused || unknownScannedCode != null || blockedAlertMessage != null || alreadyCountedItem != null,
                        onBarcodeDetected = { value, format ->
                            val now = System.currentTimeMillis()
                            if (now - lastScanEpochMs >= SCAN_COOLDOWN_MS) {
                                lastScanEpochMs = now
                                processScannedCode(value, format)
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                val reticleColor by animateColorAsState(
                    targetValue = if (scanConfirmedCode != null) ext.statusCorrect else ext.brandRed,
                    animationSpec = MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion),
                    label = "scanner_reticle_color",
                )
                ScannerReticleOverlay(
                    accentColor = reticleColor,
                    paused = scannerPaused && scanConfirmedCode == null,
                    modifier = Modifier.fillMaxSize(),
                )

                androidx.compose.animation.AnimatedVisibility(
                    visible = scanConfirmedCode != null,
                    enter = fadeIn(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)) +
                        scaleIn(
                            initialScale = if (reducedMotion) 1f else 0.92f,
                            animationSpec = MatherramMotion.tweenSpec(MatherramMotion.ScanConfirmMs, reducedMotion, MatherramMotion.EaseEnter),
                        ),
                    exit = fadeOut(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = MatherramSpacing.lg),
                ) {
                    Surface(
                        color = ext.statusCorrectSurface.copy(alpha = 0.96f),
                        shape = CircleShape,
                        border = BorderStroke(1.dp, ext.statusCorrect),
                        modifier = Modifier.testTag("scanner_scan_confirm_pill"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = "Código detectado",
                                tint = ext.statusCorrect,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = "Detectado · ${scanConfirmedCode.orEmpty()}",
                                style = MaterialTheme.typography.labelLarge,
                                color = ext.statusCorrect,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                // Indicador superior translúcido de folio + linterna
                Row(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .padding(MatherramSpacing.md),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                        shape = CircleShape,
                        border = BorderStroke(1.dp, ext.divider),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                        ) {
                            Text(
                                text = currentOpenInvoice.folio,
                                style = MatherramTheme.opTypography.folio,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "${currentOpenInvoice.reviewedCodes}/${currentOpenInvoice.totalCodes}",
                                style = MatherramTheme.opTypography.tableNumber,
                                color = ext.brandRed,
                            )
                        }
                    }

                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                        shape = CircleShape,
                        border = BorderStroke(1.dp, ext.divider),
                    ) {
                        IconButton(
                            onClick = { torchEnabled = !torchEnabled },
                            modifier = Modifier.testTag("scanner_torch_button"),
                        ) {
                            Icon(
                                imageVector = if (torchEnabled) MatherramIcons.FlashOn else MatherramIcons.FlashOff,
                                contentDescription = if (torchEnabled) "Apagar linterna" else "Encender linterna",
                                tint = if (torchEnabled) ext.brandRed else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }

                // Dock inferior ergonómico
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.97f),
                    shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(MatherramSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                    ) {
                        AnimatedVisibility(
                            visible = scannerPaused,
                            enter = expandVertically(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion)) +
                                fadeIn(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
                            exit = shrinkVertically(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)) +
                                fadeOut(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
                        ) {
                            MatherramPrimaryButton(
                                text = "Reanudar escáner",
                                icon = MatherramIcons.QrCodeScanner,
                                onClick = { scannerPaused = false },
                                accentStyle = true,
                                modifier = Modifier.fillMaxWidth(),
                                testTag = "scanner_resume_button",
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                        ) {
                            MatherramSecondaryButton(
                                text = "Código manual",
                                icon = MatherramIcons.Keyboard,
                                onClick = {
                                    scannerPaused = true
                                    showManualInput = true
                                },
                                modifier = Modifier.weight(1f),
                                testTag = "scanner_manual_code_button",
                            )
                            MatherramSecondaryButton(
                                text = "Buscar partida",
                                icon = Icons.Default.Search,
                                onClick = {
                                    scannerPaused = true
                                    showDescriptionSearch = true
                                },
                                modifier = Modifier.weight(1f),
                                testTag = "scanner_search_item_button",
                            )
                        }
                    }
                }
            }
        }
    }

    if (showInvoicePicker) {
        ModalBottomSheet(
            onDismissRequest = { showInvoicePicker = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
            ) {
                Text(
                    text = "Elegir factura",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "Las lecturas se asociarán a esta recepción.",
                    style = MaterialTheme.typography.bodySmall,
                    color = ext.textSecondary,
                )
                HorizontalDivider(color = ext.divider)
                if (openInvoices.isEmpty()) {
                    EmptyStateBlock(
                        title = "Sin facturas abiertas",
                        description = "No hay recepciones disponibles para escanear.",
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 360.dp),
                        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                        contentPadding = PaddingValues(vertical = MatherramSpacing.xs),
                    ) {
                        items(openInvoices, key = { it.id }) { inv ->
                            val selected = inv.id == activeInvoice?.id
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.medium)
                                    .background(if (selected) ext.brandRedTint else MaterialTheme.colorScheme.surface)
                                    .border(
                                        1.dp,
                                        if (selected) ext.brandRed else ext.divider,
                                        MaterialTheme.shapes.medium,
                                    )
                                    .clickable {
                                        viewModel.selectActiveInvoice(inv.id)
                                        showInvoicePicker = false
                                        scannerPaused = false
                                    }
                                    .padding(MatherramSpacing.md),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = inv.folio,
                                        style = MatherramTheme.opTypography.folio,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = "${inv.supplierName} · ${inv.invoiceDate}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = ext.textSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    text = "${inv.reviewedCodes}/${inv.totalCodes}",
                                    style = MatherramTheme.opTypography.tableNumber,
                                    color = if (selected) ext.brandRed else MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.size(MatherramSpacing.md))
            }
        }
    }

    if (showManualInput) {
        var codeInput by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = {
                showManualInput = false
                scannerPaused = false
            },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Código manual", style = MaterialTheme.typography.titleLarge) },
            text = {
                MatherramDialogEntrance {
                    Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                        Text(
                            text = "Escribe el código respetando ceros iniciales y guiones.",
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.textSecondary,
                        )
                        MatherramTextField(
                            value = codeInput,
                            onValueChange = { codeInput = it },
                            label = "Código de barras o clave",
                            placeholder = "Ej. 7501206600123",
                            testTag = "manual_code_input",
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val trimmed = codeInput.trim()
                        showManualInput = false
                        if (trimmed.isNotEmpty()) {
                            processScannedCode(trimmed, "MANUAL")
                        } else {
                            scannerPaused = false
                        }
                    },
                    modifier = Modifier.testTag("manual_code_confirm_button"),
                ) {
                    Text("Buscar", color = ext.brandRed)
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showManualInput = false
                    scannerPaused = false
                }) {
                    Text("Cancelar")
                }
            },
        )
    }

    if (showDescriptionSearch && activeInvoice != null) {
        var query by remember { mutableStateOf("") }
        val filtered = remember(activeItems, query) {
            val q = query.trim().lowercase()
            if (q.isBlank()) activeItems.filter { !it.statusEnum.isCounted() }.take(40)
            else activeItems.filter {
                it.productCode.lowercase().contains(q) || it.description.lowercase().contains(q)
            }.take(40)
        }
        ModalBottomSheet(
            onDismissRequest = {
                showDescriptionSearch = false
                scannerPaused = false
            },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MatherramSpacing.md),
                verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
            ) {
                Text(
                    text = "Buscar en ${activeInvoice!!.folio}",
                    style = MaterialTheme.typography.titleLarge,
                )
                MatherramTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = "Código o descripción",
                    leadingIcon = Icons.Default.Search,
                    testTag = "scanner_description_search_input",
                )
                LazyColumn(
                    modifier = Modifier.heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                    contentPadding = PaddingValues(bottom = MatherramSpacing.lg),
                ) {
                    items(filtered, key = { it.id }) { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.medium)
                                .border(1.dp, ext.divider, MaterialTheme.shapes.medium)
                                .clickable {
                                    showDescriptionSearch = false
                                    if (item.statusEnum.isCounted() && item.statusEnum != ItemCountStatus.PARTIAL) {
                                        alreadyCountedItem = item
                                    } else {
                                        viewModel.acquireLockAndOpenCount(
                                            invoiceId = activeInvoice!!.id,
                                            itemId = item.id,
                                            onAcquired = { onOpenCountCapture(activeInvoice!!.id, item.id) },
                                            onBlocked = { blockedAlertMessage = it },
                                        )
                                    }
                                }
                                .padding(MatherramSpacing.md),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.productCode,
                                    style = MatherramTheme.opTypography.productCode,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = item.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = ext.textSecondary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.width(MatherramSpacing.xs))
                            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = "${item.receivedQuantity ?: 0}/${item.expectedQuantity} pzas",
                                    style = MatherramTheme.opTypography.tableNumber,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                if (item.statusEnum.isCounted() || item.statusEnum == ItemCountStatus.PARTIAL) {
                                    StatusTag(
                                        label = item.statusEnum.labelEs,
                                        tone = when (item.statusEnum) {
                                            ItemCountStatus.EXACT -> StatusTone.CORRECT
                                            ItemCountStatus.PARTIAL -> StatusTone.REVIEW
                                            else -> StatusTone.INCIDENT
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val unknown = unknownScannedCode
    if (unknown != null && activeInvoice != null) {
        UnknownBarcodeDialog(
            scannedCode = unknown.first,
            barcodeFormat = unknown.second,
            invoice = activeInvoice!!,
            invoiceItems = activeItems,
            canManageBarcodes = account.roleEnum.canManageBarcodes(),
            onDismiss = {
                unknownScannedCode = null
                scannerPaused = false
            },
            onLinkEquivalence = { selectedItem, presentation ->
                viewModel.saveBarcodeEquivalence(
                    barcode = unknown.first,
                    barcodeFormat = unknown.second,
                    internalCode = selectedItem.productCode,
                    productDescription = selectedItem.description,
                    supplierName = activeInvoice!!.supplierName,
                    unitOfMeasure = selectedItem.unitOfMeasure,
                    presentation = presentation.ifBlank { null },
                    onSaved = {
                        unknownScannedCode = null
                        if (!selectedItem.statusEnum.isCounted()) {
                            viewModel.acquireLockAndOpenCount(
                                invoiceId = activeInvoice!!.id,
                                itemId = selectedItem.id,
                                onAcquired = { onOpenCountCapture(activeInvoice!!.id, selectedItem.id) },
                                onBlocked = { blockedAlertMessage = it },
                            )
                        } else {
                            scannerPaused = false
                        }
                    },
                )
            },
            onReportUnbilled = { desc, qty, obs ->
                viewModel.reportUnbilledMerchandise(
                    invoice = activeInvoice!!,
                    code = unknown.first,
                    description = desc,
                    quantity = qty,
                    observations = obs,
                    onReported = {
                        unknownScannedCode = null
                        scannerPaused = false
                    },
                )
            },
        )
    }

    if (blockedAlertMessage != null) {
        AlertDialog(
            onDismissRequest = {
                blockedAlertMessage = null
                scannerPaused = false
            },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            icon = {
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = "Producto bloqueado",
                    tint = ext.statusReview,
                )
            },
            title = { Text("Producto no disponible", style = MaterialTheme.typography.titleLarge) },
            text = {
                MatherramDialogEntrance {
                    Text(blockedAlertMessage.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    blockedAlertMessage = null
                    scannerPaused = false
                }) {
                    Text("Entendido", color = ext.brandRed)
                }
            },
        )
    }

    if (alreadyCountedItem != null) {
        val item = alreadyCountedItem!!
        AlertDialog(
            onDismissRequest = {
                alreadyCountedItem = null
                scannerPaused = false
            },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Producto ya contado", style = MaterialTheme.typography.titleLarge) },
            text = {
                MatherramDialogEntrance {
                    Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                        Text(
                            text = "${item.productCode} · ${item.description}",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            text = "Ya fue contado por ${item.countedByName ?: "otro compañero"} " +
                                "(${item.receivedQuantity ?: 0} de ${item.expectedQuantity} pzas). " +
                                "Si necesitas ajustar la cantidad, solicita una corrección desde la factura.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = ext.textSecondary,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    alreadyCountedItem = null
                    scannerPaused = false
                }) {
                    Text("Seguir escaneando", color = ext.brandRed)
                }
            },
        )
    }
}

@Composable
private fun UnknownBarcodeDialog(
    scannedCode: String,
    barcodeFormat: String?,
    invoice: Invoice,
    invoiceItems: List<InvoiceItem>,
    canManageBarcodes: Boolean,
    onDismiss: () -> Unit,
    onLinkEquivalence: (InvoiceItem, String) -> Unit,
    onReportUnbilled: (description: String, quantity: Int, observations: String) -> Unit,
) {
    val ext = MatherramTheme.colors
    var mode by remember { mutableStateOf(if (canManageBarcodes) "LINK" else "UNBILLED") }
    var searchItem by remember { mutableStateOf("") }
    var selectedItem by remember { mutableStateOf<InvoiceItem?>(null) }
    var presentation by remember { mutableStateOf("") }

    var unbilledDesc by remember { mutableStateOf("") }
    var unbilledQty by remember { mutableStateOf("1") }
    var unbilledObs by remember { mutableStateOf("") }

    val matchingItems = remember(invoiceItems, searchItem) {
        val q = searchItem.trim().lowercase()
        if (q.isBlank()) invoiceItems.take(8)
        else invoiceItems.filter {
            it.productCode.lowercase().contains(q) || it.description.lowercase().contains(q)
        }.take(8)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
            ) {
                Icon(
                    imageVector = MatherramIcons.ReportProblem,
                    contentDescription = "Código no encontrado",
                    tint = ext.statusReview,
                )
                Column {
                    Text("Código no encontrado", style = MaterialTheme.typography.titleLarge)
                    Text(
                        text = scannedCode + (barcodeFormat?.let { " · $it" } ?: ""),
                        style = MatherramTheme.opTypography.productCode,
                        color = ext.textSecondary,
                    )
                }
            }
        },
        text = {
            MatherramDialogEntrance {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm)) {
                Text(
                    text = "Este código no está en las partidas de ${invoice.folio}.",
                    style = MaterialTheme.typography.bodySmall,
                    color = ext.textSecondary,
                )

                if (canManageBarcodes) {
                    MatherramSegmentedControl(
                        options = listOf(
                            "LINK" to "Vincular",
                            "UNBILLED" to "No facturada",
                        ),
                        selectedKey = mode,
                        onSelect = { mode = it },
                    )
                }

                if (mode == "LINK" && canManageBarcodes) {
                    MatherramTextField(
                        value = searchItem,
                        onValueChange = { searchItem = it },
                        label = "Buscar partida en la factura",
                        leadingIcon = Icons.Default.Search,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        matchingItems.forEach { item ->
                            val isSelected = selectedItem?.id == item.id
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.small)
                                    .background(if (isSelected) ext.brandRedTint else Color.Transparent)
                                    .border(
                                        1.dp,
                                        if (isSelected) ext.brandRed else ext.divider,
                                        MaterialTheme.shapes.small,
                                    )
                                    .clickable { selectedItem = item }
                                    .padding(MatherramSpacing.xs),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(item.productCode, style = MatherramTheme.opTypography.productCode)
                                    Text(
                                        item.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = ext.textSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                    MatherramTextField(
                        value = presentation,
                        onValueChange = { presentation = it },
                        label = "Presentación (opcional)",
                        placeholder = "Ej. Blíster, Caja c/12",
                    )
                } else {
                    MatherramTextField(
                        value = unbilledDesc,
                        onValueChange = { unbilledDesc = it },
                        label = "Descripción del producto",
                        placeholder = "Ej. Pinza de presión 10 pulgadas",
                    )
                    MatherramTextField(
                        value = unbilledQty,
                        onValueChange = { s -> unbilledQty = s.filter { it.isDigit() } },
                        label = "Cantidad física encontrada",
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                    MatherramTextField(
                        value = unbilledObs,
                        onValueChange = { unbilledObs = it },
                        label = "Notas (opcional)",
                        singleLine = false,
                    )
                }
            }
            }
        },
        confirmButton = {
            if (mode == "LINK" && canManageBarcodes) {
                TextButton(
                    enabled = selectedItem != null,
                    onClick = { selectedItem?.let { onLinkEquivalence(it, presentation) } },
                ) {
                    Text("Vincular", color = ext.brandRed)
                }
            } else {
                TextButton(
                    enabled = unbilledDesc.isNotBlank() && (unbilledQty.toIntOrNull() ?: 0) > 0,
                    onClick = {
                        onReportUnbilled(
                            unbilledDesc.trim(),
                            (unbilledQty.toIntOrNull() ?: 1).coerceAtLeast(1),
                            unbilledObs.trim(),
                        )
                    },
                ) {
                    Text("Reportar incidencia", color = ext.statusIncident)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancelar")
            }
        },
    )
}

@OptIn(ExperimentalGetImage::class)
@Composable
private fun CameraBarcodePreview(
    torchEnabled: Boolean,
    paused: Boolean,
    onBarcodeDetected: (value: String, formatLabel: String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val lifecycleOwner = LocalLifecycleOwner.current

    var boundCamera by remember { mutableStateOf<Camera?>(null) }
    var cameraProviderRef by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    val barcodeScanner = remember {
        val options = BarcodeScannerOptions.Builder()
            .setBarcodeFormats(
                Barcode.FORMAT_EAN_13,
                Barcode.FORMAT_EAN_8,
                Barcode.FORMAT_UPC_A,
                Barcode.FORMAT_UPC_E,
                Barcode.FORMAT_CODE_128,
                Barcode.FORMAT_CODE_39,
                Barcode.FORMAT_ITF,
                Barcode.FORMAT_QR_CODE,
            )
            .build()
        BarcodeScanning.getClient(options)
    }

    val pausedState = remember { mutableStateOf(paused) }
    LaunchedEffect(paused) { pausedState.value = paused }

    LaunchedEffect(torchEnabled, boundCamera) {
        try {
            boundCamera?.cameraControl?.enableTorch(torchEnabled)
        } catch (_: Exception) {
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            try {
                cameraProviderRef?.unbindAll()
                cameraProviderRef = null
                boundCamera = null
            } catch (e: Exception) {
                Log.e(SCANNER_TAG, "Error unbinding CameraX", e)
            }
            try {
                barcodeScanner.close()
            } catch (_: Exception) {
            }
            try {
                analysisExecutor.shutdown()
            } catch (_: Exception) {
            }
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            val previewView = PreviewView(ctx).apply {
                scaleType = PreviewView.ScaleType.FILL_CENTER
            }
            val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
            cameraProviderFuture.addListener(
                {
                    try {
                        val cameraProvider = cameraProviderFuture.get()
                        cameraProviderRef = cameraProvider
                        cameraProvider.unbindAll()
                        val preview = Preview.Builder().build().also {
                            it.surfaceProvider = previewView.surfaceProvider
                        }
                        val imageAnalysis = ImageAnalysis.Builder()
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .build()

                        imageAnalysis.setAnalyzer(analysisExecutor) { imageProxy ->
                            val mediaImage = imageProxy.image
                            if (mediaImage != null && !pausedState.value) {
                                val inputImage = InputImage.fromMediaImage(
                                    mediaImage,
                                    imageProxy.imageInfo.rotationDegrees,
                                )
                                barcodeScanner.process(inputImage)
                                    .addOnSuccessListener { barcodes ->
                                        val first = barcodes.firstOrNull { !it.rawValue.isNullOrBlank() }
                                        if (first != null && !pausedState.value) {
                                            val raw = first.rawValue!!
                                            val fmt = barcodeFormatName(first.format)
                                            ContextCompat.getMainExecutor(ctx).execute {
                                                onBarcodeDetected(raw, fmt)
                                            }
                                        }
                                    }
                                    .addOnCompleteListener {
                                        imageProxy.close()
                                    }
                            } else {
                                imageProxy.close()
                            }
                        }

                        val camera = cameraProvider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            imageAnalysis,
                        )
                        boundCamera = camera
                    } catch (e: Exception) {
                        Log.e(SCANNER_TAG, "Error binding CameraX", e)
                    }
                },
                ContextCompat.getMainExecutor(ctx),
            )
            previewView
        },
        onRelease = { _ ->
            try {
                cameraProviderRef?.unbindAll()
                cameraProviderRef = null
                boundCamera = null
            } catch (e: Exception) {
                Log.e(SCANNER_TAG, "Error releasing CameraX", e)
            }
        },
    )
}

@Composable
private fun ScannerReticleOverlay(
    accentColor: Color,
    paused: Boolean,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val boxWidth = size.width * 0.80f
        val boxHeight = (boxWidth * 0.46f).coerceAtMost(size.height * 0.34f)
        val left = (size.width - boxWidth) / 2f
        val top = (size.height - boxHeight) / 2.2f
        val right = left + boxWidth
        val bottom = top + boxHeight
        val cornerLen = 36f
        val strokeColor = if (paused) Color.White.copy(alpha = 0.45f) else accentColor
        val strokeW = 6f

        drawRect(
            color = Color.Black.copy(alpha = 0.32f),
            topLeft = Offset.Zero,
            size = size,
        )

        drawLine(strokeColor, Offset(left, top), Offset(left + cornerLen, top), strokeW, StrokeCap.Round)
        drawLine(strokeColor, Offset(left, top), Offset(left, top + cornerLen), strokeW, StrokeCap.Round)

        drawLine(strokeColor, Offset(right, top), Offset(right - cornerLen, top), strokeW, StrokeCap.Round)
        drawLine(strokeColor, Offset(right, top), Offset(right, top + cornerLen), strokeW, StrokeCap.Round)

        drawLine(strokeColor, Offset(left, bottom), Offset(left + cornerLen, bottom), strokeW, StrokeCap.Round)
        drawLine(strokeColor, Offset(left, bottom), Offset(left, bottom - cornerLen), strokeW, StrokeCap.Round)

        drawLine(strokeColor, Offset(right, bottom), Offset(right - cornerLen, bottom), strokeW, StrokeCap.Round)
        drawLine(strokeColor, Offset(right, bottom), Offset(right, bottom - cornerLen), strokeW, StrokeCap.Round)

        if (!paused) {
            drawLine(
                color = accentColor.copy(alpha = 0.85f),
                start = Offset(left + 18f, top + boxHeight / 2f),
                end = Offset(right - 18f, top + boxHeight / 2f),
                strokeWidth = 3f,
                cap = StrokeCap.Round,
            )
        }
    }
}

private fun barcodeFormatName(format: Int): String = when (format) {
    Barcode.FORMAT_EAN_13 -> "EAN-13"
    Barcode.FORMAT_EAN_8 -> "EAN-8"
    Barcode.FORMAT_UPC_A -> "UPC-A"
    Barcode.FORMAT_UPC_E -> "UPC-E"
    Barcode.FORMAT_CODE_128 -> "CODE-128"
    Barcode.FORMAT_CODE_39 -> "CODE-39"
    Barcode.FORMAT_ITF -> "ITF"
    Barcode.FORMAT_QR_CODE -> "QR"
    else -> "BARCODE"
}
