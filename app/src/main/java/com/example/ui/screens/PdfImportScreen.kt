package com.example.ui.screens

import com.example.ui.theme.MatherramIcons
import android.app.Activity
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.example.data.import.DocumentScanPdfBuilder
import com.example.domain.catalog.LocalProductComparator
import com.example.domain.model.CompatibilityStatus
import com.example.domain.model.ExtractedLineItemDraft
import com.example.domain.model.MasterProduct
import com.example.domain.model.OperationalSettings
import com.example.domain.model.ProductAssociationStatus
import com.example.domain.model.UserAccount
import com.example.ui.components.ConnectivityBanner
import com.example.ui.components.ErrorStateBlock
import com.example.ui.components.HairlineSection
import com.example.ui.components.MatherramIndeterminateProgressBar
import com.example.ui.components.MatherramPrimaryButton
import com.example.ui.components.MatherramSecondaryButton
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
import com.example.ui.viewmodel.PdfImportState
import com.example.ui.viewmodel.UiState
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult

@Composable
fun PdfImportScreen(
    account: UserAccount,
    settings: OperationalSettings,
    importState: PdfImportState,
    catalogViewModel: CatalogAndSearchViewModel,
    isOnline: Boolean,
    customSynonyms: Map<String, String> = emptyMap(),
    onNavigateBack: () -> Unit,
    onPickPdfUri: (Uri) -> Unit,
    onPickXmlUri: (Uri) -> Unit,
    onBuildScannedPdf: (pages: List<Uri>, rotations: Map<Uri, Int>) -> Unit,
    onStartManualDraft: () -> Unit = {},
    onChangePreviewPage: (Int) -> Unit,
    onUpdateHeader: (folio: String, supplier: String, date: String, uuid: String) -> Unit,
    onUpdateItem: (ExtractedLineItemDraft) -> Unit,
    onRemoveItem: (String) -> Unit,
    onAddManualItem: (code: String, description: String, quantity: Int, unit: String) -> Unit,
    onConsolidateDuplicates: () -> Unit,
    onAssociateCatalogProduct: (tempId: String, product: MasterProduct, overrideReason: String?, rememberSupplierEquivalence: Boolean) -> Unit,
    onToggleNonInventory: (tempId: String, excluded: Boolean, reason: String) -> Unit,
    onUpdateConversion: (tempId: String, factor: Int) -> Unit,
    onReEvaluateCompatibility: (tempId: String, candidate: MasterProduct) -> Unit,
    onReparseWithVisualMapping: (
        codeColumnIndex: Int?,
        quantityColumnIndex: Int?,
        unitColumnIndex: Int?,
        descriptionColumnIndex: Int?,
        codePlacement: String,
        separator: String?,
        codeRegex: String?,
        templateId: String,
        formatVersion: Long,
        headerMarkers: List<String>,
        ignoredKeywords: List<String>,
        saveAsSupplierTemplate: Boolean,
    ) -> Unit = { _, _, _, _, _, _, _, _, _, _, _, _ -> },
    onAddCustomSynonym: (alias: String, canonical: String) -> Unit = { _, _ -> },
    onRemoveCustomSynonym: (alias: String) -> Unit = {},
    onConfirmRegister: (savePendingValidation: Boolean, overrideReason: String?) -> Unit,
    onOpenExistingInvoice: (String) -> Unit,
    onReset: () -> Unit,
    onIncompleteOcrConfirmedChange: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val ext = MatherramTheme.colors

    var scannedPageUris by remember { mutableStateOf<List<Uri>>(emptyList()) }
    val scannedRotations = remember { mutableStateMapOf<Uri, Int>() }
    var scannerError by remember { mutableStateOf<String?>(null) }

    val pdfPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) onPickPdfUri(uri) }

    val xmlPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) onPickXmlUri(uri) }

    val multiPhotoScanLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(20),
    ) { uris ->
        if (uris.isNotEmpty()) {
            scannedPageUris = scannedPageUris + uris
        }
    }

    val mlKitScanLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult(),
    ) { activityResult ->
        if (activityResult.resultCode == Activity.RESULT_OK) {
            val scanResult = GmsDocumentScanningResult.fromActivityResultIntent(activityResult.data)
            val pageUris = scanResult?.let { DocumentScanPdfBuilder.extractScannedPageUris(it) }.orEmpty()
            val directPdfUri = scanResult?.pdf?.uri
            when {
                pageUris.isNotEmpty() -> scannedPageUris = pageUris
                directPdfUri != null -> onPickPdfUri(directPdfUri)
            }
        }
    }

    var editingItem by remember { mutableStateOf<ExtractedLineItemDraft?>(null) }
    var associatingItem by remember { mutableStateOf<ExtractedLineItemDraft?>(null) }
    var conversionItem by remember { mutableStateOf<ExtractedLineItemDraft?>(null) }
    var excludeItem by remember { mutableStateOf<ExtractedLineItemDraft?>(null) }
    var showAddItemDialog by remember { mutableStateOf(false) }
    var showVisualMapperDialog by remember { mutableStateOf(false) }
    var showSynonymsDialog by remember { mutableStateOf(false) }
    var showPdfPreview by remember { mutableStateOf(true) }
    var duplicateOverrideReason by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        MatherramTopBar(
            title = "Cargar factura",
            subtitle = "PDF, XML o escaneo",
            onNavigateBack = onNavigateBack,
            actions = {
                if (importState is PdfImportState.Review) {
                    TextButton(onClick = onReset) {
                        Text("Otro archivo", color = ext.brandRed)
                    }
                }
            },
        )
        ConnectivityBanner(isOnline = isOnline)

        if (!account.roleEnum.canImportInvoices()) {
            ErrorStateBlock(
                message = "Tu rol (${account.roleEnum.labelEs}) no tiene permiso para cargar facturas.",
            )
            return
        }

        val reducedMotion = LocalReducedMotion.current
        val stageKey = when (importState) {
            PdfImportState.Idle -> 0
            is PdfImportState.Extracting -> 1
            is PdfImportState.Error -> 2
            is PdfImportState.Review -> 3
        }
        AnimatedContent(
            targetState = stageKey,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            transitionSpec = {
                fadeIn(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion, MatherramMotion.EaseEnter)) togetherWith
                    fadeOut(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion, MatherramMotion.EaseExit))
            },
            label = "pdf_import_stage",
        ) { currentStage ->
            when (currentStage) {
                0 -> {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .navigationBarsPadding(),
                    contentPadding = PaddingValues(top = MatherramSpacing.md, bottom = MatherramSpacing.xl),
                    verticalArrangement = Arrangement.spacedBy(MatherramSpacing.md),
                ) {
                    item {
                        HairlineSection {
                            Column(
                                modifier = Modifier.padding(MatherramSpacing.lg),
                                verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(ext.brandRedTint),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = MatherramIcons.PictureAsPdf,
                                        contentDescription = null,
                                        tint = ext.brandRed,
                                        modifier = Modifier.size(26.dp),
                                    )
                                }
                                Text(
                                    text = "Importar documento",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = "Sube el PDF o XML de tu proveedor, escanea las hojas o captura las partidas manualmente.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = ext.textSecondary,
                                )
                                if (!scannerError.isNullOrBlank()) {
                                    Text(
                                        text = scannerError.orEmpty(),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = ext.statusIncident,
                                    )
                                }
                                Spacer(Modifier.height(MatherramSpacing.xs))
                                MatherramPrimaryButton(
                                    text = "Subir PDF",
                                    onClick = { pdfPickerLauncher.launch(arrayOf("application/pdf")) },
                                    enabled = isOnline,
                                    icon = MatherramIcons.UploadFile,
                                    accentStyle = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    testTag = "pdf_select_file_button",
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                                ) {
                                    MatherramSecondaryButton(
                                        text = "Subir XML",
                                        onClick = {
                                            xmlPickerLauncher.launch(
                                                arrayOf("text/xml", "application/xml", "application/xhtml+xml"),
                                            )
                                        },
                                        enabled = isOnline,
                                        icon = MatherramIcons.Code,
                                        modifier = Modifier.weight(1f),
                                        testTag = "xml_select_file_button",
                                    )
                                    MatherramSecondaryButton(
                                        text = "Escanear",
                                        onClick = {
                                            scannerError = null
                                            val activity = context as? Activity
                                            if (activity != null) {
                                                DocumentScanPdfBuilder.getScannerClient()
                                                    .getStartScanIntent(activity)
                                                    .addOnSuccessListener { intentSender ->
                                                        mlKitScanLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
                                                    }
                                                    .addOnFailureListener {
                                                        multiPhotoScanLauncher.launch(
                                                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                                        )
                                                    }
                                            } else {
                                                multiPhotoScanLauncher.launch(
                                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                                )
                                            }
                                        },
                                        enabled = isOnline,
                                        icon = MatherramIcons.DocumentScanner,
                                        modifier = Modifier.weight(1f),
                                        testTag = "scan_document_button",
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                                ) {
                                    MatherramSecondaryButton(
                                        text = "Desde fotos",
                                        onClick = {
                                            multiPhotoScanLauncher.launch(
                                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                            )
                                        },
                                        enabled = isOnline,
                                        icon = MatherramIcons.PhotoLibrary,
                                        modifier = Modifier.weight(1f),
                                        testTag = "scan_gallery_pages_button",
                                    )
                                    MatherramSecondaryButton(
                                        text = "Manual",
                                        onClick = onStartManualDraft,
                                        enabled = isOnline,
                                        icon = MatherramIcons.NoteAdd,
                                        modifier = Modifier.weight(1f),
                                        testTag = "manual_invoice_draft_button",
                                    )
                                }
                            }
                        }
                    }

                    if (scannedPageUris.isNotEmpty()) {
                        item {
                            SectionHeader(
                                title = "Hojas capturadas (${scannedPageUris.size})",
                                actionLabel = "Limpiar",
                                onActionClick = {
                                    scannedPageUris = emptyList()
                                    scannedRotations.clear()
                                },
                            )
                            HairlineSection {
                                Column(
                                    modifier = Modifier.padding(MatherramSpacing.md),
                                    verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                                ) {
                                    scannedPageUris.forEachIndexed { idx, uri ->
                                        val rot = scannedRotations[uri] ?: 0
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(MaterialTheme.shapes.small)
                                                .background(ext.surfaceSubtle)
                                                .padding(8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                                        ) {
                                            AsyncImage(
                                                model = uri,
                                                contentDescription = "Hoja ${idx + 1}",
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier
                                                    .size(54.dp)
                                                    .clip(MaterialTheme.shapes.small),
                                            )
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text("Hoja ${idx + 1}", style = MaterialTheme.typography.titleSmall)
                                                Text("${rot}°", style = MaterialTheme.typography.labelSmall, color = ext.textSecondary)
                                            }
                                            IconButton(onClick = {
                                                scannedRotations[uri] = (rot + 90) % 360
                                            }) {
                                                Icon(MatherramIcons.RotateRight, contentDescription = "Rotar hoja ${idx + 1}")
                                            }
                                            if (idx > 0) {
                                                IconButton(onClick = {
                                                    val mut = scannedPageUris.toMutableList()
                                                    val tmp = mut[idx - 1]
                                                    mut[idx - 1] = mut[idx]
                                                    mut[idx] = tmp
                                                    scannedPageUris = mut
                                                }) {
                                                    Icon(MatherramIcons.ChevronLeft, contentDescription = "Subir hoja")
                                                }
                                            }
                                            IconButton(onClick = {
                                                scannedPageUris = scannedPageUris.filterNot { it == uri }
                                                scannedRotations.remove(uri)
                                            }) {
                                                Icon(MatherramIcons.DeleteOutline, contentDescription = "Quitar hoja", tint = ext.statusIncident)
                                            }
                                        }
                                    }
                                    Spacer(Modifier.height(4.dp))
                                    MatherramPrimaryButton(
                                        text = "Crear PDF y leer partidas",
                                        icon = Icons.Default.Check,
                                        accentStyle = true,
                                        enabled = isOnline,
                                        onClick = { onBuildScannedPdf(scannedPageUris, scannedRotations.toMap()) },
                                        modifier = Modifier.fillMaxWidth(),
                                        testTag = "build_scanned_pdf_button",
                                    )
                                }
                            }
                        }
                    }
                }
                }
                1 -> {
                    val extractingState = importState as? PdfImportState.Extracting ?: return@AnimatedContent
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            modifier = Modifier.padding(MatherramSpacing.xl),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(MatherramSpacing.md),
                        ) {
                            CircularProgressIndicator(strokeWidth = 3.dp, color = ext.brandRed)
                            MatherramIndeterminateProgressBar(
                                modifier = Modifier.widthIn(max = 260.dp),
                            )
                            Text(
                                text = extractingState.statusMessage,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "Leyendo códigos y comparando con tu catálogo…",
                                style = MaterialTheme.typography.bodySmall,
                                color = ext.textSecondary,
                            )
                        }
                    }
                }

                2 -> {
                    val errorState = importState as? PdfImportState.Error ?: return@AnimatedContent
                    Column(
                        modifier = Modifier.padding(MatherramSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                    ) {
                        ErrorStateBlock(
                            message = errorState.message,
                        onRetry = { pdfPickerLauncher.launch(arrayOf("application/pdf")) },
                    )
                    MatherramSecondaryButton(
                        text = "Capturar manualmente",
                        onClick = onStartManualDraft,
                        icon = MatherramIcons.NoteAdd,
                        modifier = Modifier.fillMaxWidth(),
                        testTag = "manual_invoice_draft_error_button",
                    )
                    MatherramSecondaryButton(
                        text = "Volver",
                        onClick = onReset,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    }
                }

                else -> {
                    val reviewState = importState as? PdfImportState.Review ?: return@AnimatedContent
                    val draft = reviewState.draft
                    val duplicate = reviewState.duplicateMatch
                    val consolidation = reviewState.consolidation
                    val doubtfulCount = draft.items.count { it.doubtfulData && !it.excludedNonInventory }
                    val totalExpectedPieces = draft.items.filter { !it.excludedNonInventory }.sumOf { it.expectedQuantity }

                    var folioInput by remember(draft.fileSha256) { mutableStateOf(draft.folio) }
                    var supplierInput by remember(draft.fileSha256) { mutableStateOf(draft.supplierName) }
                    var dateInput by remember(draft.fileSha256) { mutableStateOf(draft.invoiceDate) }
                    var uuidInput by remember(draft.fileSha256) { mutableStateOf(draft.fiscalUuid.orEmpty()) }

                    val activeDraftItems = draft.items.filter { !it.excludedNonInventory }
                    val incompatibleCount = activeDraftItems.count { it.associationStatus == ProductAssociationStatus.INCOMPATIBLE }
                    val unresolvedAssociationCount = activeDraftItems.count {
                        it.associationStatus == ProductAssociationStatus.PENDING ||
                            it.associationStatus == ProductAssociationStatus.DOUBTFUL_MATCH ||
                            it.internalProductId.isNullOrBlank()
                    }
                    val unreviewedFractionalCount = activeDraftItems.count {
                        it.decimalQuantity != null &&
                            kotlin.math.abs(it.decimalQuantity - kotlin.math.floor(it.decimalQuantity)) > 0.0001 &&
                            it.doubtfulData
                    }
                    val ocrGateSatisfied = reviewState.failedOcrPages.isEmpty() || reviewState.incompleteOcrConfirmed
                    val canProceedDuplicate = duplicate == null ||
                        (account.roleEnum.canManageSettings() && settings.allowAdminDuplicateOverride && duplicateOverrideReason.trim().length >= 8)
                    val validHeader = folioInput.isNotBlank() && supplierInput.isNotBlank() && dateInput.isNotBlank() &&
                        activeDraftItems.isNotEmpty() && activeDraftItems.none { it.productCode.isBlank() }
                    val canOpenReceptionNow = isOnline && validHeader && canProceedDuplicate &&
                        !reviewState.isSaving && incompatibleCount == 0 && unresolvedAssociationCount == 0 &&
                        unreviewedFractionalCount == 0 && ocrGateSatisfied

                    Column(modifier = Modifier.fillMaxSize()) {
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(top = MatherramSpacing.xs, bottom = MatherramSpacing.lg),
                    verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                ) {
                    if (duplicate != null) {
                        item {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = MatherramSpacing.md)
                                    .clip(MaterialTheme.shapes.medium)
                                    .background(ext.statusIncidentSurface)
                                    .border(1.dp, ext.statusIncident, MaterialTheme.shapes.medium)
                                    .padding(MatherramSpacing.md),
                                verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                                ) {
                                    Icon(MatherramIcons.WarningAmber, contentDescription = null, tint = ext.statusIncident)
                                    Text(
                                        text = "Factura ya registrada",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = ext.statusIncident,
                                    )
                                }
                                Text(
                                    text = "${duplicate.matchReason} · Folio ${duplicate.existingInvoice.folio} (${duplicate.existingInvoice.statusEnum.labelEs}).",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                MatherramSecondaryButton(
                                    text = "Abrir recepción existente",
                                    onClick = { onOpenExistingInvoice(duplicate.existingInvoice.id) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                if (account.roleEnum.canManageSettings() && settings.allowAdminDuplicateOverride) {
                                    MatherramTextField(
                                        value = duplicateOverrideReason,
                                        onValueChange = { duplicateOverrideReason = it },
                                        label = "Motivo para registrar de nuevo",
                                        placeholder = "Ej. Refacturación autorizada",
                                    )
                                }
                            }
                        }
                    }

                    if (draft.localPdfPath.isNotBlank()) {
                        item {
                            SectionHeader(
                                title = "Vista previa (${draft.pageCount} pág.)",
                                actionLabel = if (showPdfPreview) "Ocultar" else "Mostrar",
                                onActionClick = { showPdfPreview = !showPdfPreview },
                            )
                            AnimatedVisibility(
                                visible = showPdfPreview,
                                enter = expandVertically(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion)) +
                                    fadeIn(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
                                exit = shrinkVertically(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)) +
                                    fadeOut(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
                            ) {
                                HairlineSection {
                                    val bmp = reviewState.previewBitmap
                                    if (bmp != null) {
                                        Image(
                                            bitmap = bmp.asImageBitmap(),
                                            contentDescription = "Página ${reviewState.previewPageIndex + 1}",
                                            contentScale = ContentScale.FillWidth,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .heightIn(min = 180.dp, max = 320.dp),
                                        )
                                    } else {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(160.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            CircularProgressIndicator(strokeWidth = 2.dp, color = ext.brandRed)
                                        }
                                    }
                                    HorizontalDivider(color = ext.divider)
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = MatherramSpacing.sm, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        IconButton(
                                            onClick = { onChangePreviewPage(reviewState.previewPageIndex - 1) },
                                            enabled = reviewState.previewPageIndex > 0,
                                        ) {
                                            Icon(MatherramIcons.ChevronLeft, contentDescription = "Anterior")
                                        }
                                        Text(
                                            text = "Pág. ${reviewState.previewPageIndex + 1} de ${draft.pageCount}",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = ext.textSecondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        IconButton(
                                            onClick = { onChangePreviewPage(reviewState.previewPageIndex + 1) },
                                            enabled = reviewState.previewPageIndex < draft.pageCount - 1,
                                        ) {
                                            Icon(MatherramIcons.ChevronRight, contentDescription = "Siguiente")
                                        }
                                    }
                                }
                            }
                        }
                    }

                    item {
                        SectionHeader(title = "Datos de factura")
                        HairlineSection {
                            Column(
                                modifier = Modifier.padding(MatherramSpacing.md),
                                verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                            ) {
                                MatherramTextField(
                                    value = folioInput,
                                    onValueChange = {
                                        folioInput = it
                                        onUpdateHeader(it, supplierInput, dateInput, uuidInput)
                                    },
                                    label = "Folio *",
                                    isError = folioInput.isBlank(),
                                    testTag = "pdf_header_folio",
                                )
                                MatherramTextField(
                                    value = supplierInput,
                                    onValueChange = {
                                        supplierInput = it
                                        onUpdateHeader(folioInput, it, dateInput, uuidInput)
                                    },
                                    label = "Proveedor *" + (draft.supplierRfc?.let { " ($it)" } ?: ""),
                                    isError = supplierInput.isBlank(),
                                    testTag = "pdf_header_supplier",
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                                ) {
                                    MatherramTextField(
                                        value = dateInput,
                                        onValueChange = {
                                            dateInput = it
                                            onUpdateHeader(folioInput, supplierInput, it, uuidInput)
                                        },
                                        label = "Fecha *",
                                        isError = dateInput.isBlank(),
                                        modifier = Modifier.weight(1f),
                                    )
                                    MatherramTextField(
                                        value = uuidInput,
                                        onValueChange = {
                                            uuidInput = it
                                            onUpdateHeader(folioInput, supplierInput, dateInput, it)
                                        },
                                        label = "UUID fiscal",
                                        modifier = Modifier.weight(1.3f),
                                    )
                                }
                                Text(
                                    text = "${draft.items.count { !it.excludedNonInventory }} partidas · $totalExpectedPieces piezas",
                                    style = MatherramTheme.opTypography.tableNumber,
                                    color = ext.textSecondary,
                                )
                                reviewState.appliedRule?.let { rule ->
                                    Text(
                                        text = "Plantilla aplicada: ${rule.supplierRfc} (${rule.templateId})",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = ext.statusCorrect,
                                    )
                                }
                                if (!reviewState.ruleRejectedReason.isNullOrBlank()) {
                                    Text(
                                        text = reviewState.ruleRejectedReason,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = ext.statusReview,
                                    )
                                }
                                reviewState.extractionWarnings.forEach { warn ->
                                    Text(
                                        text = "• $warn",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = ext.statusReview,
                                    )
                                }
                                if (reviewState.failedOcrPages.isNotEmpty()) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(MaterialTheme.shapes.small)
                                            .background(ext.statusIncidentSurface)
                                            .border(1.dp, ext.statusIncident.copy(alpha = 0.5f), MaterialTheme.shapes.small)
                                            .clickable { onIncompleteOcrConfirmedChange(!reviewState.incompleteOcrConfirmed) }
                                            .padding(horizontal = MatherramSpacing.sm, vertical = MatherramSpacing.xs)
                                            .testTag("pdf_incomplete_ocr_confirm_row"),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                                    ) {
                                        Checkbox(
                                            checked = reviewState.incompleteOcrConfirmed,
                                            onCheckedChange = onIncompleteOcrConfirmedChange,
                                            modifier = Modifier.minimumInteractiveComponentSize(),
                                        )
                                        Text(
                                            text = "Páginas sin lectura automática (${reviewState.failedOcrPages.joinToString(", ")}). Confirmo que las revisé manualmente.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = ext.statusIncident,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                                ) {
                                    if (reviewState.tokensByPage.isNotEmpty()) {
                                        MatherramSecondaryButton(
                                            text = "Columnas",
                                            icon = MatherramIcons.ViewColumn,
                                            onClick = { showVisualMapperDialog = true },
                                            modifier = Modifier.weight(1f),
                                            testTag = "open_visual_mapper_button",
                                        )
                                    }
                                    MatherramSecondaryButton(
                                        text = "Sinónimos (${customSynonyms.size})",
                                        icon = MatherramIcons.Tune,
                                        onClick = { showSynonymsDialog = true },
                                        modifier = Modifier.weight(1f),
                                        testTag = "open_synonyms_button",
                                    )
                                }
                                if (reviewState.deletedLinesAudit.isNotEmpty()) {
                                    Text(
                                        text = "Quitadas: ${reviewState.deletedLinesAudit.size}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = ext.textSecondary,
                                    )
                                }
                            }
                        }
                    }

                    if (consolidation.consolidatableCodeGroups.isNotEmpty() || consolidation.unitConflictCodes.isNotEmpty()) {
                        item {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = MatherramSpacing.md)
                                    .clip(MaterialTheme.shapes.medium)
                                    .background(ext.statusReviewSurface)
                                    .border(1.dp, ext.statusReview.copy(alpha = 0.5f), MaterialTheme.shapes.medium)
                                    .padding(MatherramSpacing.md),
                                verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                            ) {
                                Text(
                                    text = "Códigos repetidos",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = ext.statusReview,
                                )
                                if (consolidation.consolidatableCodeGroups.isNotEmpty()) {
                                    Text(
                                        text = "Repetidos: ${consolidation.consolidatableCodeGroups.joinToString(", ")}.",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    MatherramSecondaryButton(
                                        text = "Unir repetidos",
                                        onClick = onConsolidateDuplicates,
                                        icon = MatherramIcons.Merge,
                                    )
                                }
                                if (consolidation.unitConflictCodes.isNotEmpty()) {
                                    Text(
                                        text = "Unidades distintas: ${consolidation.unitConflictCodes.joinToString(", ")}.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = ext.statusIncident,
                                    )
                                }
                            }
                        }
                    }

                    item {
                        SectionHeader(
                            title = "Partidas (${draft.items.size})${if (doubtfulCount > 0) " · $doubtfulCount por revisar" else ""}",
                            actionLabel = "+ Agregar",
                            onActionClick = { showAddItemDialog = true },
                        )
                    }

                    items(draft.items, key = { it.tempId }) { item ->
                        val assocTone = when (item.associationStatus) {
                            ProductAssociationStatus.AUTO_MATCHED,
                            ProductAssociationStatus.MANUAL_MATCHED,
                            -> StatusTone.CORRECT
                            ProductAssociationStatus.DOUBTFUL_MATCH -> StatusTone.REVIEW
                            ProductAssociationStatus.INCOMPATIBLE -> StatusTone.INCIDENT
                            ProductAssociationStatus.NON_INVENTORY,
                            ProductAssociationStatus.PENDING,
                            -> StatusTone.NEUTRAL
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = MatherramSpacing.md)
                                .clip(MaterialTheme.shapes.medium)
                                .background(
                                    when {
                                        item.excludedNonInventory -> ext.surfaceSubtle.copy(alpha = 0.7f)
                                        item.doubtfulData -> ext.statusReviewSurface.copy(alpha = 0.35f)
                                        else -> MaterialTheme.colorScheme.surface
                                    },
                                )
                                .border(1.dp, ext.divider, MaterialTheme.shapes.medium)
                                .padding(MatherramSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("#${item.lineNumber}", style = MaterialTheme.typography.labelSmall, color = ext.textSecondary)
                                    Text(
                                        text = item.productCode.ifBlank { "SIN CÓDIGO" },
                                        style = MatherramTheme.opTypography.productCode,
                                        color = if (item.productCode.isBlank()) ext.statusIncident else MaterialTheme.colorScheme.onSurface,
                                    )
                                    StatusTag(label = item.associationStatus.labelEs, tone = assocTone)
                                }
                                Row {
                                    IconButton(onClick = { editingItem = item }) {
                                        Icon(Icons.Default.Edit, contentDescription = "Editar partida", tint = ext.textSecondary)
                                    }
                                    IconButton(onClick = { onRemoveItem(item.tempId) }) {
                                        Icon(MatherramIcons.DeleteOutline, contentDescription = "Quitar partida", tint = ext.statusIncident)
                                    }
                                }
                            }
                            Text(
                                text = item.description,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (item.excludedNonInventory) ext.textSecondary else MaterialTheme.colorScheme.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (item.excludedNonInventory) {
                                    "Excluida (${item.exclusionReason ?: "No inventariable"})"
                                } else {
                                    val origQtyTxt = item.originalQuantityText?.takeIf { it.isNotBlank() }
                                    val baseLabel = if (origQtyTxt != null && item.conversionFactor == 1) {
                                        "Facturado: $origQtyTxt ${item.originalUnitOfMeasure} (entero sugerido: ${item.expectedQuantity} ${item.unitOfMeasure})"
                                    } else {
                                        "Facturado: ${item.expectedQuantity} ${item.unitOfMeasure}" +
                                            if (item.conversionFactor > 1) " (orig. ${origQtyTxt ?: item.originalQuantity.toString()} ${item.originalUnitOfMeasure} × ${item.conversionFactor})" else ""
                                    }
                                    val priceSuffix = listOfNotNull(
                                        item.unitPrice?.let { "P.U. ${String.format(java.util.Locale.US, "%.2f", it)}" },
                                        item.lineSubtotal?.let { "Imp. ${String.format(java.util.Locale.US, "%.2f", it)}" },
                                        item.lineDiscount?.takeIf { it > 0.0 }?.let { "Desc. ${String.format(java.util.Locale.US, "%.2f", it)}" },
                                        item.lineTax?.takeIf { it > 0.0 }?.let { "IVA ${String.format(java.util.Locale.US, "%.2f", it)}" },
                                    ).joinToString(" · ")
                                    if (priceSuffix.isNotBlank()) "$baseLabel\n$priceSuffix" else baseLabel
                                },
                                style = MatherramTheme.opTypography.tableNumber,
                                color = if (item.excludedNonInventory) ext.textTertiary else MaterialTheme.colorScheme.onSurface,
                            )
                            if (!item.matchedProductName.isNullOrBlank()) {
                                Text(
                                    text = "Catálogo: ${item.matchedProductName} (${item.matchedCode1 ?: ""})",
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                    color = ext.statusCorrect,
                                )
                            }
                            if (!item.compatibility?.justification.isNullOrBlank()) {
                                Text(
                                    text = item.compatibility?.justification.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (item.compatibility?.status == CompatibilityStatus.INCOMPATIBLE) ext.statusIncident else ext.textSecondary,
                                )
                            }
                            if (!item.doubtfulReason.isNullOrBlank() && item.compatibility == null) {
                                Text(
                                    text = item.doubtfulReason,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = ext.statusReview,
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TextButton(onClick = { associatingItem = item }) {
                                    Icon(MatherramIcons.Link, contentDescription = null, modifier = Modifier.size(16.dp), tint = ext.brandRed)
                                    Text(" Catálogo", color = ext.brandRed)
                                }
                                TextButton(onClick = { conversionItem = item }) {
                                    Icon(MatherramIcons.SwapHoriz, contentDescription = null, modifier = Modifier.size(16.dp), tint = ext.textSecondary)
                                    Text(" ×${item.conversionFactor}", color = ext.textSecondary)
                                }
                                TextButton(onClick = { excludeItem = item }) {
                                    Text(if (item.excludedNonInventory) "Incluir" else "No inv.", color = ext.textSecondary)
                                }
                            }
                            if (item.compatibility?.status == CompatibilityStatus.AMBIGUOUS && item.internalProductId != null) {
                                TextButton(
                                    onClick = {
                                        onReEvaluateCompatibility(
                                            item.tempId,
                                            MasterProduct(
                                                internalProductId = item.internalProductId,
                                                productName = item.matchedProductName.orEmpty(),
                                                originalCode1 = item.matchedCode1.orEmpty(),
                                                originalCode2 = item.matchedCode2.orEmpty(),
                                            ),
                                        )
                                    },
                                ) {
                                    Icon(MatherramIcons.CompareArrows, contentDescription = null, modifier = Modifier.size(16.dp), tint = ext.brandRed)
                                    Text(" Comparar", color = ext.brandRed)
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
                        AnimatedVisibility(
                            visible = reviewState.isSaving,
                            enter = expandVertically(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
                            exit = shrinkVertically(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)),
                        ) {
                            MatherramIndeterminateProgressBar()
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(MatherramSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                        ) {
                            if (incompatibleCount > 0 || unresolvedAssociationCount > 0 || unreviewedFractionalCount > 0 || !ocrGateSatisfied) {
                                Text(
                                    text = buildString {
                                        if (!ocrGateSatisfied) {
                                            append("Faltan páginas por revisar manualmente (${reviewState.failedOcrPages.joinToString(", ")}). ")
                                        }
                                        if (unreviewedFractionalCount > 0) {
                                            append("$unreviewedFractionalCount partida(s) con cantidad decimal sin convertir o confirmar. ")
                                        }
                                        if (incompatibleCount > 0) {
                                            append("$incompatibleCount partida(s) incompatibles bloquean el paso directo a recepción. ")
                                        }
                                        if (unresolvedAssociationCount > 0) {
                                            append("$unresolvedAssociationCount partida(s) sin asociación confirmada en catálogo. ")
                                        }
                                        append("Resuelve las advertencias, asocia un producto compatible o guarda en espera de autorización.")
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (incompatibleCount > 0 || !ocrGateSatisfied || unreviewedFractionalCount > 0) ext.statusIncident else ext.statusReview,
                                    modifier = Modifier.testTag("pdf_association_gate_banner"),
                                )
                            }
                            MatherramPrimaryButton(
                                text = "Confirmar y abrir recepción",
                                onClick = {
                                    onConfirmRegister(
                                        false,
                                        if (duplicate != null) duplicateOverrideReason.trim() else null,
                                    )
                                },
                                enabled = canOpenReceptionNow,
                                loading = reviewState.isSaving,
                                icon = Icons.Default.Check,
                                accentStyle = true,
                                modifier = Modifier.fillMaxWidth(),
                                testTag = "pdf_confirm_register_button",
                            )
                            MatherramSecondaryButton(
                                text = "Guardar en espera de autorización",
                                onClick = {
                                    onConfirmRegister(
                                        true,
                                        if (duplicate != null) duplicateOverrideReason.trim() else null,
                                    )
                                },
                                enabled = isOnline && validHeader && canProceedDuplicate && !reviewState.isSaving &&
                                    unreviewedFractionalCount == 0 && ocrGateSatisfied,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
                }
            }
        }
        }
    }

    associatingItem?.let { target ->
        CatalogPickerDialog(
            title = "Vincular catálogo · ${target.productCode}",
            invoiceDescription = target.description,
            invoiceProviderCode = target.productCode,
            canOverrideIncompatible = false,
            catalogViewModel = catalogViewModel,
            showRememberToggle = true,
            onDismiss = { associatingItem = null },
            onSelectProductWithPreference = { product, overrideReason, rememberEquiv ->
                onAssociateCatalogProduct(target.tempId, product, overrideReason, rememberEquiv)
                associatingItem = null
            },
        )
    }

    if (showVisualMapperDialog && importState is PdfImportState.Review) {
        VisualColumnMapperDialog(
            supplierRfc = importState.draft.supplierRfc,
            supplierName = importState.draft.supplierName,
            previewRows = importState.previewRows,
            appliedRule = importState.appliedRule,
            isOnline = isOnline,
            onDismiss = { showVisualMapperDialog = false },
            onApply = { codeCol, qtyCol, unitCol, descCol, placement, sep, regex, tplId, version, markers, ignored, saveTemplate ->
                onReparseWithVisualMapping(
                    codeCol,
                    qtyCol,
                    unitCol,
                    descCol,
                    placement,
                    sep,
                    regex,
                    tplId,
                    version,
                    markers,
                    ignored,
                    saveTemplate,
                )
                showVisualMapperDialog = false
            },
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

    conversionItem?.let { current ->
        var factorText by remember(current.tempId) { mutableStateOf(current.conversionFactor.toString()) }
        AlertDialog(
            onDismissRequest = { conversionItem = null },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Piezas por empaque") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    Text(
                        text = "${current.originalQuantity} ${current.originalUnitOfMeasure} en factura. ¿Cuántas piezas trae cada uno?",
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.textSecondary,
                    )
                    MatherramTextField(
                        value = factorText,
                        onValueChange = { factorText = it.filter(Char::isDigit) },
                        label = "Piezas por unidad (ej. 12)",
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                    val parsed = (factorText.toIntOrNull() ?: 1).coerceAtLeast(1)
                    Text(
                        text = "Total: ${current.originalQuantity * parsed} piezas",
                        style = MatherramTheme.opTypography.tableNumber,
                        color = ext.brandRed,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val factor = (factorText.toIntOrNull() ?: 1).coerceAtLeast(1)
                    onUpdateConversion(current.tempId, factor)
                    conversionItem = null
                }) { Text("Aplicar", color = ext.brandRed) }
            },
            dismissButton = {
                TextButton(onClick = { conversionItem = null }) { Text("Cancelar") }
            },
        )
    }

    excludeItem?.let { current ->
        val nextExcluded = !current.excludedNonInventory
        var reason by remember(current.tempId) { mutableStateOf(current.exclusionReason ?: "Servicio / flete") }
        AlertDialog(
            onDismissRequest = { excludeItem = null },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text(if (nextExcluded) "Excluir partida" else "Incluir partida") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    Text(current.description, style = MaterialTheme.typography.bodySmall)
                    if (nextExcluded) {
                        MatherramTextField(
                            value = reason,
                            onValueChange = { reason = it },
                            label = "Motivo",
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onToggleNonInventory(current.tempId, nextExcluded, reason.trim())
                    excludeItem = null
                }) { Text(if (nextExcluded) "Excluir" else "Incluir", color = ext.brandRed) }
            },
            dismissButton = {
                TextButton(onClick = { excludeItem = null }) { Text("Cancelar") }
            },
        )
    }

    editingItem?.let { current ->
        var code by remember(current.tempId) { mutableStateOf(current.productCode) }
        var desc by remember(current.tempId) { mutableStateOf(current.description) }
        var qty by remember(current.tempId) { mutableStateOf(current.expectedQuantity.toString()) }
        var uom by remember(current.tempId) { mutableStateOf(current.unitOfMeasure) }

        AlertDialog(
            onDismissRequest = { editingItem = null },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Editar partida #${current.lineNumber}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    MatherramTextField(value = code, onValueChange = { code = it }, label = "Código")
                    MatherramTextField(value = desc, onValueChange = { desc = it }, label = "Descripción", singleLine = false)
                    Row(horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                        MatherramTextField(
                            value = qty,
                            onValueChange = { qty = it.filter(Char::isDigit) },
                            label = "Cantidad",
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                        MatherramTextField(
                            value = uom,
                            onValueChange = { uom = it },
                            label = "Unidad",
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val parsedQty = qty.toIntOrNull()?.coerceAtLeast(1) ?: current.expectedQuantity
                        onUpdateItem(
                            current.copy(
                                productCode = code.trim(),
                                description = desc.trim().ifBlank { current.description },
                                expectedQuantity = parsedQty,
                                originalQuantity = parsedQty,
                                unitOfMeasure = uom.trim().ifBlank { "PZA" },
                                doubtfulData = false,
                                doubtfulReason = null,
                            ),
                        )
                        editingItem = null
                    },
                ) { Text("Guardar", color = ext.brandRed) }
            },
            dismissButton = {
                TextButton(onClick = { editingItem = null }) { Text("Cancelar") }
            },
        )
    }

    if (showAddItemDialog) {
        var code by remember { mutableStateOf("") }
        var desc by remember { mutableStateOf("") }
        var qty by remember { mutableStateOf("1") }
        var uom by remember { mutableStateOf("PZA") }

        AlertDialog(
            onDismissRequest = { showAddItemDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text("Agregar partida") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                    MatherramTextField(value = code, onValueChange = { code = it }, label = "Código *")
                    MatherramTextField(value = desc, onValueChange = { desc = it }, label = "Descripción *")
                    Row(horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs)) {
                        MatherramTextField(
                            value = qty,
                            onValueChange = { qty = it.filter(Char::isDigit) },
                            label = "Cantidad *",
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                        MatherramTextField(
                            value = uom,
                            onValueChange = { uom = it },
                            label = "Unidad",
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = code.isNotBlank() && desc.isNotBlank() && (qty.toIntOrNull() ?: 0) >= 1,
                    onClick = {
                        onAddManualItem(code, desc, qty.toIntOrNull() ?: 1, uom)
                        showAddItemDialog = false
                    },
                ) { Text("Agregar", color = ext.brandRed) }
            },
            dismissButton = {
                TextButton(onClick = { showAddItemDialog = false }) { Text("Cancelar") }
            },
        )
    }
}

@Composable
fun CatalogPickerDialog(
    title: String,
    invoiceDescription: String,
    canOverrideIncompatible: Boolean,
    catalogViewModel: CatalogAndSearchViewModel,
    onDismiss: () -> Unit,
    invoiceProviderCode: String = "",
    showRememberToggle: Boolean = false,
    onSelectProductWithPreference: ((MasterProduct, String?, Boolean) -> Unit)? = null,
    onSelectProduct: (MasterProduct, String?) -> Unit = { _, _ -> },
) {
    val ext = MatherramTheme.colors
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<MasterProduct?>(null) }
    var overrideReason by remember { mutableStateOf("") }
    var rememberEquivalence by remember { mutableStateOf(true) }
    val searchResults by catalogViewModel.searchResults.collectAsStateWithLifecycle()
    val recent by catalogViewModel.recentProducts.collectAsStateWithLifecycle()

    val candidates = remember(searchResults, recent, query) {
        if (query.isBlank()) recent.take(30)
        else (searchResults as? UiState.Success)?.data.orEmpty().take(30)
    }
    val selectedCompatibility = remember(selected, invoiceDescription, invoiceProviderCode) {
        selected?.let { prod ->
            LocalProductComparator.evaluateCompatibility(
                invoiceDescription = invoiceDescription,
                invoiceProviderCode = invoiceProviderCode,
                masterProduct = prod,
            )
        }
    }
    val isSelectedIncompatible = selectedCompatibility?.status == CompatibilityStatus.INCOMPATIBLE

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        title = { Text(title, style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 440.dp),
                verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
            ) {
                Text(
                    text = "Factura: $invoiceDescription",
                    style = MaterialTheme.typography.bodySmall,
                    color = ext.textSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                MatherramTextField(
                    value = query,
                    onValueChange = {
                        query = it
                        catalogViewModel.searchCatalog(it)
                    },
                    label = "Buscar en catálogo",
                    leadingIcon = Icons.Default.Search,
                )
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 200.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(candidates, key = { it.internalProductId.ifBlank { it.id } }) { prod ->
                        val isSel = selected?.internalProductId == prod.internalProductId
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.small)
                                .background(if (isSel) ext.brandRedTint else ext.surfaceSubtle)
                                .border(1.dp, if (isSel) ext.brandRed else ext.divider, MaterialTheme.shapes.small)
                                .clickable { selected = prod }
                                .padding(10.dp),
                        ) {
                            Text(prod.productName, style = MaterialTheme.typography.labelLarge)
                            Text(
                                text = listOfNotNull(
                                    prod.originalCode1.takeIf { it.isNotBlank() },
                                    prod.originalCode2.takeIf { it.isNotBlank() },
                                ).joinToString(" · "),
                                style = MatherramTheme.opTypography.productCode,
                                color = ext.textSecondary,
                            )
                        }
                    }
                }
                if (isSelectedIncompatible && selectedCompatibility != null) {
                    StatusTag(
                        label = "Producto incompatible — no se puede asociar",
                        tone = StatusTone.INCIDENT,
                    )
                    Text(
                        text = selectedCompatibility.justification.ifBlank {
                            "El producto seleccionado no coincide con la descripción de la factura. Elige otro compatible o márcalo como no inventariable."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.statusIncident,
                    )
                }
                if (canOverrideIncompatible && selected != null && !isSelectedIncompatible) {
                    MatherramTextField(
                        value = overrideReason,
                        onValueChange = { overrideReason = it },
                        label = "Nota (opcional)",
                    )
                }
                if (showRememberToggle && selected != null && !isSelectedIncompatible) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable { rememberEquivalence = !rememberEquivalence },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = rememberEquivalence,
                            onCheckedChange = { rememberEquivalence = it },
                            modifier = Modifier.minimumInteractiveComponentSize(),
                        )
                        Text(
                            text = "Recordar para este proveedor",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = selected != null && !isSelectedIncompatible,
                onClick = {
                    selected?.let { prod ->
                        val reason = overrideReason.trim().ifBlank { null }
                        if (onSelectProductWithPreference != null) {
                            onSelectProductWithPreference(prod, reason, rememberEquivalence)
                        } else {
                            onSelectProduct(prod, reason)
                        }
                    }
                },
            ) { Text("Vincular", color = ext.brandRed) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        },
    )
}
