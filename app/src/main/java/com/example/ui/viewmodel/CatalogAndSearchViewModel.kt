package com.example.ui.viewmodel

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.import.SpreadsheetParser
import com.example.data.local.LocalPreferencesStore
import com.example.data.media.EvidencePhotoManager
import com.example.data.repository.ClassificationReviewPage
import com.example.data.repository.MerchandiseLocationResult
import com.example.data.repository.MigrationInspectionResult
import com.example.data.repository.MigrationProgress
import com.example.data.repository.ProductCatalogRepository
import com.example.data.repository.ReceptionOperationsRepository
import com.example.domain.catalog.CodeInterpreter
import com.example.domain.model.BulkImportResumeCheckpoint
import com.example.domain.model.CatalogSyncPhase
import com.example.domain.model.CatalogSyncStatus
import com.example.domain.model.InventoryImportBatch
import com.example.domain.model.MasterProduct
import com.example.domain.model.ProductModificationLog
import com.example.domain.model.SupplierParsingRule
import com.example.domain.model.SupplierProductMapping
import com.example.domain.model.UserAccount
import com.example.domain.model.UserRole
import com.example.security.toUserFacingErrorMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

sealed interface BulkImportWizardState {
    data object Idle : BulkImportWizardState
    data object Parsing : BulkImportWizardState
    data class Mapping(
        val workbook: SpreadsheetParser.ParsedWorkbook,
        val mapping: SpreadsheetParser.ColumnMapping,
    ) : BulkImportWizardState
    data class Preview(
        val workbook: SpreadsheetParser.ParsedWorkbook,
        val mapping: SpreadsheetParser.ColumnMapping,
        val summary: SpreadsheetParser.ImportPreviewSummary,
        val existingProductsById: Map<String, MasterProduct>,
    ) : BulkImportWizardState
    data class Importing(
        val fileName: String,
        val processed: Int,
        val total: Int,
    ) : BulkImportWizardState
    data class Completed(val batch: InventoryImportBatch) : BulkImportWizardState
    data class Error(val message: String, val canResume: Boolean = false) : BulkImportWizardState
}

/**
 * ViewModel especializado en:
 * - Catálogo maestro MATHERRAM con búsqueda indexada sin descargas masivas innecesarias
 * - Asistente de importación Excel/XLSX/XLS/CSV con validación previa de conflictos y notación científica
 * - Reglas por RFC de proveedor y equivalencias verificadas
 * - Localización histórica de mercancía en bodegas M1..M1000 con descarga de fotos bajo demanda
 */
class CatalogAndSearchViewModel(
    private val currentUser: () -> UserAccount?,
    private val isOnline: StateFlow<Boolean>,
    private val catalogRepository: ProductCatalogRepository,
    private val operationsRepository: ReceptionOperationsRepository,
    private val preferencesStore: LocalPreferencesStore? = null,
    private val isPreviewMode: Boolean = false,
    private val appContext: Context? = null,
) : ViewModel() {

    private var searchJob: Job? = null

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _searchResults = MutableStateFlow<UiState<List<MasterProduct>>>(UiState.Success(emptyList()))
    val searchResults: StateFlow<UiState<List<MasterProduct>>> = _searchResults.asStateFlow()

    private val _bulkImportState = MutableStateFlow<BulkImportWizardState>(BulkImportWizardState.Idle)
    val bulkImportState: StateFlow<BulkImportWizardState> = _bulkImportState.asStateFlow()

    val pendingImportCheckpoint: StateFlow<BulkImportResumeCheckpoint?> = if (isPreviewMode) {
        MutableStateFlow(null)
    } else {
        catalogRepository.pendingImportCheckpoint
    }

    private var lastPreviewForResume: BulkImportWizardState.Preview? = null

    private val _locateQuery = MutableStateFlow("")
    val locateQuery: StateFlow<String> = _locateQuery.asStateFlow()

    private val _locateWarehouseFilter = MutableStateFlow<String?>(null)
    val locateWarehouseFilter: StateFlow<String?> = _locateWarehouseFilter.asStateFlow()

    private val _locationResults = MutableStateFlow<UiState<List<MerchandiseLocationResult>>>(UiState.Success(emptyList()))
    val locationResults: StateFlow<UiState<List<MerchandiseLocationResult>>> = _locationResults.asStateFlow()

    private val _hasMoreLocations = MutableStateFlow(false)
    val hasMoreLocations: StateFlow<Boolean> = _hasMoreLocations.asStateFlow()

    private val _isLoadingMoreLocations = MutableStateFlow(false)
    val isLoadingMoreLocations: StateFlow<Boolean> = _isLoadingMoreLocations.asStateFlow()

    private var locateNextOffset = 0
    private val locatePageSize = 30

    private val _classificationCandidates = MutableStateFlow<List<MasterProduct>>(emptyList())
    val classificationCandidates: StateFlow<List<MasterProduct>> = _classificationCandidates.asStateFlow()

    private val _classificationTotal = MutableStateFlow(0)
    val classificationTotal: StateFlow<Int> = _classificationTotal.asStateFlow()

    private val _classificationHasMore = MutableStateFlow(false)
    val classificationHasMore: StateFlow<Boolean> = _classificationHasMore.asStateFlow()

    private val _isLoadingClassification = MutableStateFlow(false)
    val isLoadingClassification: StateFlow<Boolean> = _isLoadingClassification.asStateFlow()

    private val _classificationQuery = MutableStateFlow("")
    val classificationQuery: StateFlow<String> = _classificationQuery.asStateFlow()

    private val _classificationOnlyPending = MutableStateFlow(true)
    val classificationOnlyPending: StateFlow<Boolean> = _classificationOnlyPending.asStateFlow()

    private val _evidencePreviewCache = MutableStateFlow<Map<String, ByteArray>>(emptyMap())
    val evidencePreviewCache: StateFlow<Map<String, ByteArray>> = _evidencePreviewCache.asStateFlow()

    private val _loadingEvidencePath = MutableStateFlow<String?>(null)
    val loadingEvidencePath: StateFlow<String?> = _loadingEvidencePath.asStateFlow()

    private val _totalCatalogCount = MutableStateFlow(0)
    val totalCatalogCount: StateFlow<Int> = _totalCatalogCount.asStateFlow()

    private val _hasMoreCatalogPages = MutableStateFlow(false)
    val hasMoreCatalogPages: StateFlow<Boolean> = _hasMoreCatalogPages.asStateFlow()

    private val _isLoadingMore = MutableStateFlow(false)
    val isLoadingMore: StateFlow<Boolean> = _isLoadingMore.asStateFlow()

    private val catalogPageSize = 100

    private val previewProducts = MutableStateFlow(
        if (isPreviewMode) {
            listOf(
                MasterProduct(
                    id = "prod_prev_1",
                    internalProductId = "prod_prev_1",
                    productName = "Martillo uña recta mango nogal 16 oz",
                    originalCode1 = "MOR-16",
                    originalCode2 = "7501206620164",
                    unitOfMeasure = "PZA",
                    supplierName = "Truper",
                ),
            )
        } else emptyList(),
    )

    private val _recentProducts = MutableStateFlow<List<MasterProduct>>(
        if (isPreviewMode) previewProducts.value else emptyList(),
    )
    val recentProducts: StateFlow<List<MasterProduct>> = _recentProducts.asStateFlow()

    private val _importBatches = MutableStateFlow<List<InventoryImportBatch>>(emptyList())
    val importBatches: StateFlow<List<InventoryImportBatch>> = _importBatches.asStateFlow()

    private val _supplierMappings = MutableStateFlow<List<SupplierProductMapping>>(
        if (isPreviewMode) emptyList() else emptyList(),
    )
    val supplierMappings: StateFlow<List<SupplierProductMapping>> = _supplierMappings.asStateFlow()

    private val _supplierParsingRules = MutableStateFlow<List<SupplierParsingRule>>(emptyList())
    val supplierParsingRules: StateFlow<List<SupplierParsingRule>> = _supplierParsingRules.asStateFlow()

    val catalogSyncStatus: StateFlow<CatalogSyncStatus> = if (isPreviewMode) {
        MutableStateFlow(
            CatalogSyncStatus(
                phase = CatalogSyncPhase.UP_TO_DATE,
                localProductCount = 1,
                manifestVersion = 1L,
            ),
        )
    } else {
        catalogRepository.syncStatus
    }

    private val _migrationInspection = MutableStateFlow<MigrationInspectionResult?>(null)
    val migrationInspection: StateFlow<MigrationInspectionResult?> = _migrationInspection.asStateFlow()

    private val _migrationProgress = MutableStateFlow<MigrationProgress?>(null)
    val migrationProgress: StateFlow<MigrationProgress?> = _migrationProgress.asStateFlow()

    private val _isMigratingCatalog = MutableStateFlow(false)
    val isMigratingCatalog: StateFlow<Boolean> = _isMigratingCatalog.asStateFlow()

    val customSynonyms: StateFlow<Map<String, String>> = preferencesStore?.customSynonyms
        ?.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyMap())
        ?: MutableStateFlow(emptyMap())

    init {
        if (!isPreviewMode) {
            viewModelScope.launch(Dispatchers.IO) {
                catalogRepository.refreshLocalSyncStatusFromCache()
                _supplierParsingRules.value = catalogRepository.getCachedSupplierRules()
            }
        }
    }

    fun clearStatusMessage() {
        _statusMessage.value = null
    }

    private suspend fun refreshCatalogTotalCount() {
        if (isPreviewMode) {
            _totalCatalogCount.value = previewProducts.value.size
        } else {
            _totalCatalogCount.value = catalogRepository.getCachedProductCount()
        }
    }

    fun loadAuxiliaryCatalogData(forceRefresh: Boolean = false) {
        if (isPreviewMode) return
        viewModelScope.launch {
            _supplierParsingRules.value = catalogRepository.fetchSupplierParsingRulesCachedOrRemote(forceRefresh)
            _supplierMappings.value = catalogRepository.fetchSupplierMappingsCachedOrRemote(forceRefresh)
            if (forceRefresh || _importBatches.value.isEmpty()) {
                catalogRepository.fetchRecentImportBatches().onSuccess { _importBatches.value = it }
            }
        }
    }

    fun syncCatalogIncrementalNow(forceFull: Boolean = true) {
        if (isPreviewMode) return
        if (!isOnline.value) {
            _statusMessage.value = "Catálogo disponible sin conexión."
            return
        }
        viewModelScope.launch {
            catalogRepository.syncCatalogIncremental(forceFull = forceFull).fold(
                onSuccess = { summary ->
                    refreshCatalogTotalCount()
                    _supplierParsingRules.value = catalogRepository.getCachedSupplierRules()
                    if (summary.productsUpdated > 0) {
                        _statusMessage.value = "Catálogo actualizado (${summary.productsUpdated} productos sincronizados)."
                    } else if (summary.isPendingMigration) {
                        val actor = currentUser()
                        if (actor?.roleEnum == UserRole.ADMIN) {
                            _statusMessage.value = "Pendiente preparar sincronización en bloques en Cuenta y Equipo."
                        }
                    } else {
                        _statusMessage.value = "Catálogo actualizado."
                    }
                    if (_searchQuery.value.isBlank()) {
                        searchCatalog("")
                    }
                },
                onFailure = { err ->
                    _statusMessage.value = toUserFacingErrorMessage(err, "No se pudo actualizar el catálogo.")
                },
            )
        }
    }

    fun inspectCatalogMigration() {
        if (isPreviewMode || !isOnline.value) return
        viewModelScope.launch {
            catalogRepository.inspectMigrationReadiness().fold(
                onSuccess = { _migrationInspection.value = it },
                onFailure = { err ->
                    _statusMessage.value = toUserFacingErrorMessage(err, "No se pudo consultar el estado de migración.")
                },
            )
        }
    }

    fun startOrResumeCatalogMigration() {
        val actor = currentUser() ?: return
        if (isPreviewMode || _isMigratingCatalog.value) return
        if (!isOnline.value) {
            _statusMessage.value = "Se requiere conexión a internet para preparar los bloques del catálogo."
            return
        }
        if (actor.roleEnum != UserRole.ADMIN) {
            _statusMessage.value = "Solo el Administrador puede ejecutar la migración a bloques."
            return
        }
        viewModelScope.launch {
            _isMigratingCatalog.value = true
            catalogRepository.migrateLegacyCatalogToChunks(
                actor = actor,
                onProgress = { progress -> _migrationProgress.value = progress },
            ).fold(
                onSuccess = { summary ->
                    refreshCatalogTotalCount()
                    _statusMessage.value = "Catálogo optimizado en bloques v${summary.manifestVersion} (${summary.productsUpdated} productos)."
                    inspectCatalogMigration()
                },
                onFailure = { err ->
                    _statusMessage.value = toUserFacingErrorMessage(err, "No se pudo completar la preparación en bloques.")
                    inspectCatalogMigration()
                },
            )
            _isMigratingCatalog.value = false
        }
    }

    fun searchCatalog(query: String) {
        _searchQuery.value = query
        searchJob?.cancel()
        if (isPreviewMode) {
            val clean = query.trim().lowercase()
            val filtered = if (clean.isBlank()) previewProducts.value
            else previewProducts.value.filter {
                it.productName.lowercase().contains(clean) ||
                    it.originalCode1.lowercase().contains(clean) ||
                    it.originalCode2.lowercase().contains(clean)
            }
            _totalCatalogCount.value = previewProducts.value.size
            _hasMoreCatalogPages.value = false
            _searchResults.value = UiState.Success(filtered)
            return
        }
        searchJob = viewModelScope.launch {
            if (query.isNotBlank()) delay(250L)
            _searchResults.value = UiState.Loading
            refreshCatalogTotalCount()
            val limit = if (query.isBlank()) catalogPageSize else 200
            catalogRepository.searchProductsIndexed(
                query = query,
                limit = limit,
                offset = 0,
                customSynonyms = customSynonyms.value,
            ).fold(
                onSuccess = { list ->
                    val total = _totalCatalogCount.value
                    _hasMoreCatalogPages.value = query.isBlank() && list.size >= catalogPageSize && (total == 0 || list.size < total)
                    _searchResults.value = UiState.Success(list)
                },
                onFailure = { _searchResults.value = UiState.Error(toUserFacingErrorMessage(it, "No se pudo consultar el catálogo.")) },
            )
        }
    }

    fun loadMoreCatalogProducts() {
        if (isPreviewMode || _searchQuery.value.isNotBlank() || _isLoadingMore.value || !_hasMoreCatalogPages.value) return
        val currentList = (_searchResults.value as? UiState.Success)?.data ?: return
        viewModelScope.launch {
            _isLoadingMore.value = true
            catalogRepository.searchProductsIndexed(
                query = "",
                limit = catalogPageSize,
                offset = currentList.size,
                customSynonyms = customSynonyms.value,
            ).fold(
                onSuccess = { nextPage ->
                    val merged = (currentList + nextPage).distinctBy { it.internalProductId }
                    val total = _totalCatalogCount.value
                    _hasMoreCatalogPages.value = nextPage.size >= catalogPageSize && (total == 0 || merged.size < total)
                    _searchResults.value = UiState.Success(merged)
                },
                onFailure = { /* conserva lista actual si falla */ },
            )
            _isLoadingMore.value = false
        }
    }

    fun observeModifications(productId: String): Flow<List<ProductModificationLog>> =
        if (isPreviewMode || productId.isBlank()) flowOf(emptyList())
        else catalogRepository.observeProductModifications(productId)

    fun saveMasterProduct(
        existingProduct: MasterProduct?,
        productName: String,
        code1: String,
        code2: String,
        additionalEquivalences: List<String>,
        unitOfMeasure: String,
        presentation: String?,
        supplierName: String?,
        onSaved: () -> Unit = {},
    ) {
        val actor = currentUser() ?: return
        if (isPreviewMode) {
            val id = existingProduct?.internalProductId ?: "prod_prev_${UUID.randomUUID().toString().take(8)}"
            val next = MasterProduct(
                id = id,
                internalProductId = id,
                productName = productName.trim(),
                originalCode1 = code1.trim(),
                originalCode2 = code2.trim(),
                additionalEquivalences = additionalEquivalences,
                unitOfMeasure = unitOfMeasure.ifBlank { "PZA" },
                presentation = presentation,
                supplierName = supplierName,
            )
            previewProducts.value = listOf(next) + previewProducts.value.filterNot { it.internalProductId == id }
            _statusMessage.value = "Producto guardado."
            onSaved()
            return
        }
        if (!isOnline.value) {
            _statusMessage.value = "Se requiere conexión con el servidor para modificar el catálogo maestro."
            return
        }
        viewModelScope.launch {
            catalogRepository.createOrUpdateMasterProduct(
                actor = actor,
                existingProduct = existingProduct,
                productName = productName,
                code1 = code1,
                code2 = code2,
                additionalEquivalences = additionalEquivalences,
                unitOfMeasure = unitOfMeasure,
                presentation = presentation,
                supplierName = supplierName,
            ).fold(
                onSuccess = {
                    _statusMessage.value = if (existingProduct == null) {
                        "Producto registrado en el catálogo maestro."
                    } else {
                        "Producto actualizado y auditado."
                    }
                    searchCatalog(_searchQuery.value)
                    onSaved()
                },
                onFailure = { _statusMessage.value = toUserFacingErrorMessage(it, "No se pudo guardar el producto.") },
            )
        }
    }

    fun toggleProductActive(product: MasterProduct, active: Boolean, reason: String) {
        val actor = currentUser() ?: return
        if (isPreviewMode) {
            previewProducts.value = previewProducts.value.map {
                if (it.internalProductId == product.internalProductId) it.copy(active = active) else it
            }
            return
        }
        if (!isOnline.value) {
            _statusMessage.value = "Se requiere conexión para cambiar el estado del producto."
            return
        }
        viewModelScope.launch {
            catalogRepository.setProductActiveStatus(actor, product, active, reason).fold(
                onSuccess = {
                    _statusMessage.value = if (active) "Producto reactivado." else "Producto desactivado conservando su historial."
                    searchCatalog(_searchQuery.value)
                },
                onFailure = { _statusMessage.value = toUserFacingErrorMessage(it, "No se pudo actualizar el estado.") },
            )
        }
    }

    fun saveSupplierRule(
        supplierRfc: String,
        supplierName: String,
        codePlacement: String,
        separator: String?,
        codeRegex: String?,
        onSaved: () -> Unit = {},
    ) {
        saveSupplierRuleTemplate(
            supplierRfc = supplierRfc,
            supplierName = supplierName,
            codePlacement = codePlacement,
            separator = separator,
            codeRegex = codeRegex,
            onSaved = onSaved,
        )
    }

    fun saveSupplierRuleTemplate(
        supplierRfc: String,
        supplierName: String,
        codePlacement: String,
        separator: String?,
        codeRegex: String?,
        templateId: String = "v1",
        formatVersion: Long = 1L,
        codeColumnIndex: Long? = null,
        quantityColumnIndex: Long? = null,
        unitColumnIndex: Long? = null,
        descriptionColumnIndex: Long? = null,
        headerMarkers: List<String> = emptyList(),
        dateFormatHint: String? = null,
        folioMarker: String? = null,
        ignoredLineKeywords: List<String> = emptyList(),
        layoutSignature: String? = null,
        active: Boolean = true,
        onSaved: () -> Unit = {},
    ) {
        val actor = currentUser() ?: return
        if (!isOnline.value && !isPreviewMode) {
            _statusMessage.value = "Se requiere conexión para guardar reglas de proveedor."
            return
        }
        viewModelScope.launch {
            catalogRepository.saveSupplierParsingRule(
                actor = actor,
                supplierRfc = supplierRfc,
                supplierName = supplierName,
                codePlacement = codePlacement,
                separator = separator,
                codeRegex = codeRegex,
                templateId = templateId,
                formatVersion = formatVersion,
                codeColumnIndex = codeColumnIndex,
                quantityColumnIndex = quantityColumnIndex,
                unitColumnIndex = unitColumnIndex,
                descriptionColumnIndex = descriptionColumnIndex,
                headerMarkers = headerMarkers,
                dateFormatHint = dateFormatHint,
                folioMarker = folioMarker,
                ignoredLineKeywords = ignoredLineKeywords,
                layoutSignature = layoutSignature,
                active = active,
            ).fold(
                onSuccess = {
                    _statusMessage.value = "Plantilla de proveedor guardada para futuras facturas."
                    onSaved()
                },
                onFailure = { _statusMessage.value = toUserFacingErrorMessage(it, "No se pudo guardar la plantilla.") },
            )
        }
    }

    fun saveSupplierEquivalence(
        supplierRfc: String?,
        supplierName: String,
        providerCode: String,
        product: MasterProduct,
    ) {
        val actor = currentUser() ?: return
        if (!isOnline.value || isPreviewMode) return
        viewModelScope.launch {
            catalogRepository.saveSupplierMapping(
                actor = actor,
                supplierRfc = supplierRfc,
                supplierName = supplierName,
                providerCode = providerCode,
                product = product,
            )
        }
    }

    // --- BULK SPREADSHEET IMPORT WIZARD (XLSX / XLS / CSV) ---

    fun startSpreadsheetImport(context: Context, uri: Uri) {
        val actor = currentUser() ?: return
        if (!actor.roleEnum.canManageCatalog()) {
            _statusMessage.value = "Solo supervisores o administradores pueden importar el catálogo."
            return
        }
        viewModelScope.launch {
            _bulkImportState.value = BulkImportWizardState.Parsing
            try {
                val (fileName, bytes) = withContext(Dispatchers.IO) {
                    val name = resolveFileName(context, uri) ?: "inventario.xlsx"
                    val raw = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalArgumentException("No se pudo leer el archivo seleccionado.")
                    name to raw
                }
                SpreadsheetParser.parseBytes(fileName, bytes).fold(
                    onSuccess = { workbook ->
                        val firstSheet = workbook.sheets.first()
                        val suggested = SpreadsheetParser.suggestColumnMapping(firstSheet, sheetIndex = 0)
                        _bulkImportState.value = BulkImportWizardState.Mapping(workbook, suggested)
                    },
                    onFailure = { err ->
                        _bulkImportState.value = BulkImportWizardState.Error(
                            com.example.security.sanitizeTechnicalErrorText(err.message, "Formato de archivo no compatible."),
                        )
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _bulkImportState.value = BulkImportWizardState.Error(
                    com.example.security.sanitizeTechnicalErrorText(e.message, "No se pudo abrir el archivo seleccionado."),
                )
            }
        }
    }

    fun evaluateImportMapping(mapping: SpreadsheetParser.ColumnMapping) {
        val current = _bulkImportState.value
        val workbook = when (current) {
            is BulkImportWizardState.Mapping -> current.workbook
            is BulkImportWizardState.Preview -> current.workbook
            else -> return
        }
        val sheet = workbook.sheets.getOrElse(mapping.sheetIndex) { workbook.sheets.first() }
        viewModelScope.launch {
            _bulkImportState.value = BulkImportWizardState.Parsing
            try {
                val codesToLookup = sheet.rows.flatMap { row ->
                    listOfNotNull(
                        row.getOrNull(mapping.code1Col)?.trim()?.ifBlank { null },
                        if (mapping.code2Col != mapping.code1Col) row.getOrNull(mapping.code2Col)?.trim()?.ifBlank { null } else null,
                    )
                }.distinct()

                val lookupMap = if (isPreviewMode) {
                    emptyMap()
                } else {
                    catalogRepository.lookupProductsByCodes(codesToLookup, allowRemoteFallback = false).getOrElse { emptyMap() }
                }
                val productsById = lookupMap.values.flatten().associateBy { it.internalProductId }
                val normalizedIndex = mutableMapOf<String, List<MasterProduct>>()
                lookupMap.forEach { (k, v) ->
                    normalizedIndex[CodeInterpreter.normalize(k)] = v
                    normalizedIndex[k] = v
                }

                val totalIds = if (isPreviewMode) {
                    previewProducts.value.map { it.internalProductId }.toSet()
                } else {
                    catalogRepository.getAllCachedProductIds()
                }
                val summary = withContext(Dispatchers.Default) {
                    SpreadsheetParser.evaluateImportPreview(
                        workbook = workbook,
                        mapping = mapping,
                        existingByNormalizedCode = normalizedIndex,
                        totalCatalogProductIds = totalIds,
                    )
                }
                _bulkImportState.value = BulkImportWizardState.Preview(
                    workbook = workbook,
                    mapping = mapping,
                    summary = summary,
                    existingProductsById = productsById,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _bulkImportState.value = BulkImportWizardState.Error(
                    toUserFacingErrorMessage(e, "No se pudo evaluar la vista previa de importación."),
                )
            }
        }
    }

    fun confirmBulkImport() {
        val actor = currentUser() ?: return
        val preview = _bulkImportState.value as? BulkImportWizardState.Preview ?: return
        if (!isOnline.value && !isPreviewMode) {
            _statusMessage.value = "Se requiere conexión con el servidor para ejecutar la importación."
            return
        }
        if (isPreviewMode) {
            _bulkImportState.value = BulkImportWizardState.Completed(
                InventoryImportBatch(
                    id = "imp_prev",
                    fileName = preview.workbook.fileName,
                    totalRowsRead = preview.summary.rowsProcessed.toLong(),
                    validRows = preview.summary.validProducts.toLong(),
                    insertedCount = preview.summary.newProducts.toLong(),
                    updatedCount = preview.summary.existingProducts.toLong(),
                    conflictCount = preview.summary.conflictRows.toLong(),
                ),
            )
            return
        }
        lastPreviewForResume = preview
        viewModelScope.launch {
            val total = (preview.summary.newProducts + preview.summary.existingProducts).coerceAtLeast(1)
            val ckpt = pendingImportCheckpoint.value
            val initialProcessed = if (ckpt != null && ckpt.fileName == preview.workbook.fileName) {
                (ckpt.committedChunks * 400).coerceAtMost(total)
            } else {
                0
            }
            _bulkImportState.value = BulkImportWizardState.Importing(preview.workbook.fileName, initialProcessed, total)
            catalogRepository.executeBulkImport(
                actor = actor,
                workbook = preview.workbook,
                mapping = preview.mapping,
                summary = preview.summary,
                existingProductsById = preview.existingProductsById,
                onProgress = { processed, tot ->
                    _bulkImportState.value = BulkImportWizardState.Importing(preview.workbook.fileName, processed, tot)
                },
            ).fold(
                onSuccess = { batch ->
                    lastPreviewForResume = null
                    _bulkImportState.value = BulkImportWizardState.Completed(batch)
                    refreshCatalogTotalCount()
                    searchCatalog("")
                    catalogRepository.fetchRecentImportBatches().onSuccess { _importBatches.value = it }
                },
                onFailure = { err ->
                    _bulkImportState.value = BulkImportWizardState.Error(
                        message = toUserFacingErrorMessage(
                            err,
                            "La importación se pausó antes de completarse. Puedes continuar desde el último bloque guardado.",
                        ),
                        canResume = true,
                    )
                },
            )
        }
    }

    fun canResumeInMemory(): Boolean = lastPreviewForResume != null

    fun resumeBulkImportInMemory() {
        val preview = lastPreviewForResume ?: return
        _bulkImportState.value = preview
        confirmBulkImport()
    }

    fun dismissPendingImportCheckpoint() {
        lastPreviewForResume = null
        if (isPreviewMode) return
        viewModelScope.launch {
            catalogRepository.dismissPendingImportCheckpoint()
        }
    }

    fun resetBulkImport() {
        _bulkImportState.value = BulkImportWizardState.Idle
    }

    fun loadClassificationCandidates(
        query: String = _classificationQuery.value,
        onlyPending: Boolean = _classificationOnlyPending.value,
        reset: Boolean = true,
    ) {
        _classificationQuery.value = query
        _classificationOnlyPending.value = onlyPending
        if (isPreviewMode) {
            _classificationCandidates.value = emptyList()
            _classificationTotal.value = 0
            _classificationHasMore.value = false
            return
        }
        val currentOffset = if (reset) 0 else _classificationCandidates.value.size
        if (!reset && (_isLoadingClassification.value || !_classificationHasMore.value)) return
        viewModelScope.launch {
            _isLoadingClassification.value = true
            catalogRepository.listClassificationCandidates(
                query = query,
                onlyPending = onlyPending,
                limit = 40,
                offset = currentOffset,
            ).fold(
                onSuccess = { page: ClassificationReviewPage ->
                    _classificationCandidates.value = if (reset) {
                        page.items
                    } else {
                        (_classificationCandidates.value + page.items).distinctBy { it.internalProductId }
                    }
                    _classificationTotal.value = page.total
                    _classificationHasMore.value = page.hasMore
                },
                onFailure = { err ->
                    _statusMessage.value = toUserFacingErrorMessage(err, "No se pudieron cargar los productos por revisar.")
                },
            )
            _isLoadingClassification.value = false
        }
    }

    fun confirmProductClassification(
        product: MasterProduct,
        providerCode: String?,
        barcode: String?,
        barcodeFormat: String?,
        note: String,
        onConfirmed: () -> Unit = {},
    ) {
        val actor = currentUser() ?: return
        if (isPreviewMode) {
            _statusMessage.value = "Clasificación confirmada."
            onConfirmed()
            return
        }
        if (!isOnline.value) {
            _statusMessage.value = "Se requiere conexión para confirmar la clasificación."
            return
        }
        viewModelScope.launch {
            catalogRepository.confirmProductClassification(
                actor = actor,
                product = product,
                providerCode = providerCode,
                barcode = barcode,
                barcodeFormat = barcodeFormat,
                note = note,
            ).fold(
                onSuccess = { updated ->
                    _classificationCandidates.value = if (_classificationOnlyPending.value) {
                        _classificationCandidates.value.filterNot { it.internalProductId == updated.internalProductId }
                    } else {
                        _classificationCandidates.value.map {
                            if (it.internalProductId == updated.internalProductId) updated else it
                        }
                    }
                    _statusMessage.value = "Clasificación de ${updated.productName} confirmada."
                    searchCatalog(_searchQuery.value)
                    onConfirmed()
                },
                onFailure = { err ->
                    _statusMessage.value = toUserFacingErrorMessage(err, "No se pudo confirmar la clasificación.")
                },
            )
        }
    }

    // --- MERCHANDISE LOCATION IN M1..M1000 & ON-DEMAND EVIDENCE DOWNLOAD ---

    fun locateMerchandise(
        query: String = _locateQuery.value,
        warehouseFilter: String? = _locateWarehouseFilter.value,
    ) {
        _locateQuery.value = query
        val normalizedWarehouse = warehouseFilter?.trim()?.uppercase(java.util.Locale.ROOT)?.ifBlank { null }
        _locateWarehouseFilter.value = normalizedWarehouse
        if (query.isBlank() && normalizedWarehouse == null) {
            locateNextOffset = 0
            _hasMoreLocations.value = false
            _locationResults.value = UiState.Success(emptyList())
            return
        }
        if (isPreviewMode) {
            _hasMoreLocations.value = false
            _locationResults.value = UiState.Success(emptyList())
            return
        }
        if (!isOnline.value) {
            _locationResults.value = UiState.Error("Se requiere conexión con el servidor para consultar el histórico de bodegas.")
            return
        }
        viewModelScope.launch {
            _locationResults.value = UiState.Loading
            locateNextOffset = 0
            operationsRepository.locateMerchandisePaged(
                rawQuery = query,
                warehouseFilter = normalizedWarehouse,
                limit = locatePageSize,
                offset = 0,
            ).fold(
                onSuccess = { page ->
                    locateNextOffset = page.offset + page.items.size
                    _hasMoreLocations.value = page.hasMore
                    _locationResults.value = UiState.Success(page.items)
                },
                onFailure = { _locationResults.value = UiState.Error(toUserFacingErrorMessage(it, "No se pudo consultar ubicaciones.")) },
            )
        }
    }

    fun loadMoreLocations() {
        val current = (_locationResults.value as? UiState.Success)?.data ?: return
        if (isPreviewMode || !isOnline.value || _isLoadingMoreLocations.value || !_hasMoreLocations.value) return
        viewModelScope.launch {
            _isLoadingMoreLocations.value = true
            operationsRepository.locateMerchandisePaged(
                rawQuery = _locateQuery.value,
                warehouseFilter = _locateWarehouseFilter.value,
                limit = locatePageSize,
                offset = locateNextOffset,
            ).fold(
                onSuccess = { page ->
                    val merged = (current + page.items).distinctBy {
                        "${it.internalProductId ?: ""}|${it.productName}|${it.codes.joinToString(",")}"
                    }
                    locateNextOffset = page.offset + page.items.size
                    _hasMoreLocations.value = page.hasMore
                    _locationResults.value = UiState.Success(merged)
                },
                onFailure = { err ->
                    _statusMessage.value = toUserFacingErrorMessage(err, "No se pudieron cargar más ubicaciones.")
                },
            )
            _isLoadingMoreLocations.value = false
        }
    }

    fun loadEvidenceBytes(storagePath: String) {
        if (storagePath.isBlank()) return
        if (_evidencePreviewCache.value.containsKey(storagePath)) return
        viewModelScope.launch {
            _loadingEvidencePath.value = storagePath
            EvidencePhotoManager.fetchEvidenceBytes(storagePath, context = appContext).fold(
                onSuccess = { bytes ->
                    _evidencePreviewCache.value = _evidencePreviewCache.value + (storagePath to bytes)
                },
                onFailure = { err ->
                    _statusMessage.value = toUserFacingErrorMessage(err, "No se pudo descargar la fotografía solicitada.")
                },
            )
            _loadingEvidencePath.value = null
        }
    }

    private fun resolveFileName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment
    }
}
