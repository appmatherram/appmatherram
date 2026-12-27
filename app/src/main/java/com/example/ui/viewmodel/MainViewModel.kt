package com.example.ui.viewmodel

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.auth.changeOwnPassword
import com.example.data.export.ReportExporter
import com.example.data.import.CfdiXmlParser
import com.example.data.import.DocumentScanPdfBuilder
import com.example.data.import.LocalInvoiceExtractor
import com.example.data.import.LocalPdfExtractionResult
import com.example.data.import.StructuredDocumentParser
import com.example.data.local.CatalogLocalCache
import com.example.data.local.LocalPreferencesStore
import com.example.data.local.NetworkMonitor
import com.example.data.local.PreviewSeedData
import com.example.data.local.UserLocalPreferences
import com.example.data.media.EvidencePhotoManager
import com.example.data.remote.BackupExportResult
import com.example.data.remote.EmptyFolderCleanupResult
import com.example.data.remote.FolderCleanupItem
import com.example.data.remote.OrphanRecoveryResult
import com.example.data.remote.ServerDriveDeletionItem
import com.example.data.remote.SupabaseConfig
import com.example.data.remote.SupabaseHttpClient
import com.example.data.remote.SupabaseRealtimeClient
import com.example.data.repository.DuplicateInvoiceMatch
import com.example.data.repository.DuplicateLotException
import com.example.data.repository.ItemAlreadyCountedException
import com.example.data.repository.ItemLockedByOtherException
import com.example.data.repository.ItemLockedByOtherSessionException
import com.example.data.repository.PendingSyncQueuedException
import com.example.data.repository.ProductCatalogRepository
import com.example.data.repository.ReceptionOperationsRepository
import com.example.data.repository.ReceptionRepository
import com.example.data.repository.ReportAnalyticsSummary
import com.example.data.repository.StaffAccessResult
import com.example.data.repository.UserRepository
import com.example.data.sync.OfflineSyncWorker
import com.example.data.sync.PendingSyncOp
import com.example.data.sync.SyncOpType
import com.example.data.sync.SystemHealthUiState
import com.example.domain.catalog.CodeInterpreter
import com.example.domain.catalog.LocalProductComparator
import com.example.domain.catalog.ProductMatcher
import com.example.domain.catalog.WarehouseCatalog
import com.example.domain.model.AccessRequest
import com.example.domain.model.AuditLog
import com.example.domain.model.BackendCapabilities
import com.example.domain.model.BarcodeMapping
import com.example.domain.model.BlockingDeviceHeartbeat
import com.example.domain.model.CompatibilityStatus
import com.example.domain.model.CountLock
import com.example.domain.model.CountRecord
import com.example.domain.model.EvidencePhotoRecord
import com.example.domain.model.ExtractedInvoiceDraft
import com.example.domain.model.ExtractedLineItemDraft
import com.example.domain.model.Incident
import com.example.domain.model.IncidentStatus
import com.example.domain.model.IncidentType
import com.example.domain.model.Invoice
import com.example.domain.model.InvoiceItem
import com.example.domain.model.InvoiceSourceType
import com.example.domain.model.InvoiceStatus
import com.example.domain.model.ItemCountStatus
import com.example.domain.model.LocalCountDraft
import com.example.domain.model.LocalStorageAllocationDraft
import com.example.domain.model.MATHERRAM_ORG_ID
import com.example.domain.model.MasterProduct
import com.example.domain.model.NotificationItem
import com.example.domain.model.OperationalSettings
import com.example.domain.model.ProductAssociationStatus
import com.example.domain.model.PhysicalLotReservation
import com.example.domain.model.ReceptionCalculator
import com.example.domain.model.ReceptionMovement
import com.example.domain.model.ReceptionParticipant
import com.example.domain.model.SupplierParsingRule
import com.example.domain.model.UserAccount
import com.example.domain.model.UserRole
import com.example.domain.model.UserStatus
import com.example.domain.model.WarehouseStorageAllocation
import com.example.security.FirestoreDiagnostics
import com.example.security.FirestoreQuotaGuard
import com.example.security.FirestoreUsageSnapshot
import com.example.security.toUserFacingErrorMessage
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

private const val TAG = "MainViewModel"
private const val STOP_TIMEOUT_MS = 5000L

sealed interface UiState<out T> {
    data object Loading : UiState<Nothing>
    data class Success<T>(val data: T) : UiState<T>
    data class Error(val message: String) : UiState<Nothing>
}

sealed interface PdfImportState {
    data object Idle : PdfImportState
    data class Extracting(val statusMessage: String) : PdfImportState
    data class Review(
        val draft: ExtractedInvoiceDraft,
        val duplicateMatch: DuplicateInvoiceMatch?,
        val consolidation: ReceptionCalculator.ConsolidationAnalysis,
        val previewPageIndex: Int = 0,
        val previewBitmap: Bitmap? = null,
        val isSaving: Boolean = false,
        val previewRows: List<StructuredDocumentParser.VisualColumnPreviewRow> = emptyList(),
        val tokensByPage: Map<Int, List<StructuredDocumentParser.PositionedToken>> = emptyMap(),
        val layoutSignature: String = "",
        val appliedRule: SupplierParsingRule? = null,
        val ruleRejectedReason: String? = null,
        val extractionWarnings: List<String> = emptyList(),
        val deletedLinesAudit: List<String> = emptyList(),
        val failedOcrPages: List<Int> = emptyList(),
        val incompleteOcrConfirmed: Boolean = false,
    ) : PdfImportState
    data class Error(val message: String) : PdfImportState
}

data class ActiveCountLockState(
    val invoiceId: String = "",
    val itemId: String = "",
    val sessionId: String = "",
    val expiresAtEpochMs: Long = 0L,
    val operationId: String = "",
    val isAcquiring: Boolean = false,
    val isSubmitting: Boolean = false,
    val isLocalFallback: Boolean = false,
    val lockErrorMessage: String? = null,
)

data class DeletionFeedbackSummary(
    val folio: String,
    val driveFilesDeleted: Int,
    val pendingQueueCount: Int,
    val expectedDocumentsCount: Int = 0,
    val linkedDriveFilesFound: Int = 0,
    val unlinkedDocuments: List<String> = emptyList(),
    val physicalDeletionComplete: Boolean = true,
    val queuedOffline: Boolean = false,
    val warningMessage: String? = null,
    val foldersDeleted: Int = 0,
    val pendingFolderQueueCount: Int = 0,
    val foldersPendingReview: Int = 0,
    val deletedFolderNames: List<String> = emptyList(),
    val manualReviewFolders: List<FolderCleanupItem> = emptyList(),
)

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModel(
    private val currentUserId: String,
    private val userRepository: UserRepository,
    private val receptionRepository: ReceptionRepository,
    private val operationsRepository: ReceptionOperationsRepository,
    private val catalogRepository: ProductCatalogRepository,
    private val pdfExtractor: LocalInvoiceExtractor,
    private val reportExporter: ReportExporter,
    private val preferencesStore: LocalPreferencesStore,
    private val networkMonitor: NetworkMonitor,
    val isPreviewMode: Boolean = false,
    private val appContext: Context? = null,
    private val realtimeClient: SupabaseRealtimeClient? = null,
) : ViewModel() {

    private val localCache: CatalogLocalCache? = appContext?.let { CatalogLocalCache.getInstance(it) }
    private val supabaseHttp: SupabaseHttpClient? = appContext?.let { SupabaseHttpClient.getInstance(it) }
    @Volatile
    private var sessionId: String = "ses_${UUID.randomUUID().toString().replace("-", "").take(14)}"
    @Volatile
    private var sessionIdLoaded: Boolean = false

    private suspend fun ensureSessionId(): String {
        if (!sessionIdLoaded) {
            val activeUid = currentAccount.value?.userId?.takeIf { it.isNotBlank() } ?: currentUserId
            sessionId = withContext(Dispatchers.IO) {
                preferencesStore.getOrCreateDeviceSessionId(activeUid)
            }
            sessionIdLoaded = true
        }
        return sessionId
    }

    private val previewInvoices = MutableStateFlow(if (isPreviewMode) PreviewSeedData.initialInvoices() else emptyList())
    private val previewItemsByInvoice = MutableStateFlow(if (isPreviewMode) PreviewSeedData.initialInvoiceItems() else emptyMap())
    private val previewLocksByInvoice = MutableStateFlow(if (isPreviewMode) PreviewSeedData.initialLocks() else emptyMap())
    private val previewMappings = MutableStateFlow(if (isPreviewMode) PreviewSeedData.initialBarcodeMappings() else emptyList())
    private val previewIncidents = MutableStateFlow(if (isPreviewMode) PreviewSeedData.initialIncidents() else emptyList())
    private val previewRecords = MutableStateFlow(if (isPreviewMode) PreviewSeedData.initialCountRecords() else emptyList())
    private val previewAuditLogs = MutableStateFlow(if (isPreviewMode) PreviewSeedData.initialAuditLogs() else emptyList())
    private val previewUsers = MutableStateFlow(if (isPreviewMode) PreviewSeedData.initialTeamUsers() else emptyList())
    private val previewMovementsByInvoice = MutableStateFlow<Map<String, List<ReceptionMovement>>>(emptyMap())
    private val previewParticipantsByInvoice = MutableStateFlow<Map<String, List<ReceptionParticipant>>>(emptyMap())
    private val previewSettings = MutableStateFlow(OperationalSettings())

    private val _staffAccess = MutableStateFlow<StaffAccessResult?>(null)
    val staffAccess: StateFlow<StaffAccessResult?> = _staffAccess.asStateFlow()

    val isOnline: StateFlow<Boolean> = networkMonitor.isOnlineFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), networkMonitor.isCurrentlyOnline())

    val isQuotaExhausted: StateFlow<Boolean> = FirestoreQuotaGuard.isQuotaExhausted

    val localPreferences: StateFlow<UserLocalPreferences> = preferencesStore.preferences
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), UserLocalPreferences())

    val customSynonyms: StateFlow<Map<String, String>> = preferencesStore.customSynonyms
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyMap())

    val recentWarehouseIds: StateFlow<List<String>> = preferencesStore.recentWarehouseIds
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())

    val currentAccount: StateFlow<UserAccount?> = _staffAccess
        .map { (it as? StaffAccessResult.Authorized)?.account }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), null)

    val pendingDrafts: StateFlow<List<LocalCountDraft>> = currentAccount
        .flatMapLatest { acc ->
            val uid = acc?.userId?.takeIf { it.isNotBlank() } ?: currentUserId
            val org = acc?.organizationId?.takeIf { it.isNotBlank() } ?: MATHERRAM_ORG_ID
            preferencesStore.observeAllPendingDrafts(ownerUid = uid, organizationId = org)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())

    private val _activeInvoiceId = MutableStateFlow<String?>(null)
    val activeInvoiceId: StateFlow<String?> = _activeInvoiceId.asStateFlow()

    private val _invoiceDetailListeningActive = MutableStateFlow(false)

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    private val _pdfImportState = MutableStateFlow<PdfImportState>(PdfImportState.Idle)
    val pdfImportState: StateFlow<PdfImportState> = _pdfImportState.asStateFlow()

    private val _activeLockState = MutableStateFlow(ActiveCountLockState())
    val activeLockState: StateFlow<ActiveCountLockState> = _activeLockState.asStateFlow()

    private var lockRenewalJob: Job? = null
    private var duplicateLookupJob: Job? = null

    val firestoreUsageSnapshot: StateFlow<FirestoreUsageSnapshot> = FirestoreDiagnostics.snapshot

    private val _systemHealthState = MutableStateFlow(
        SystemHealthUiState(
            isSupabaseConfigured = SupabaseConfig.isConfigured,
            backendModeLabel = if (SupabaseConfig.isConfigured) {
                "Nube + Google Drive"
            } else {
                "Modo local (nube pendiente)"
            },
        ),
    )
    val systemHealthState: StateFlow<SystemHealthUiState> = _systemHealthState.asStateFlow()

    private val _isBackingUpToDrive = MutableStateFlow(false)
    val isBackingUpToDrive: StateFlow<Boolean> = _isBackingUpToDrive.asStateFlow()

    private val _lastBackupResult = MutableStateFlow<BackupExportResult?>(null)
    val lastBackupResult: StateFlow<BackupExportResult?> = _lastBackupResult.asStateFlow()

    private val _isPruningStorage = MutableStateFlow(false)
    val isPruningStorage: StateFlow<Boolean> = _isPruningStorage.asStateFlow()

    val pendingSyncOpsCount: StateFlow<Int> = localCache?.totalPendingSyncOps
        ?: MutableStateFlow(0).asStateFlow()

    val conflictSyncOps: StateFlow<List<PendingSyncOp>> = localCache?.conflictSyncOps
        ?: MutableStateFlow<List<PendingSyncOp>>(emptyList()).asStateFlow()

    val legacyUnownedSyncOps: StateFlow<List<PendingSyncOp>> = localCache?.legacyUnownedSyncOps
        ?: MutableStateFlow<List<PendingSyncOp>>(emptyList()).asStateFlow()

    val backendCapabilities: StateFlow<BackendCapabilities?> = supabaseHttp?.backendCapabilities
        ?: MutableStateFlow<BackendCapabilities?>(null).asStateFlow()

    val pendingDeletionOps: StateFlow<List<PendingSyncOp>> = localCache?.pendingDeletionOps
        ?: MutableStateFlow<List<PendingSyncOp>>(emptyList()).asStateFlow()

    private val _serverPendingDriveDeletions = MutableStateFlow<List<ServerDriveDeletionItem>>(emptyList())
    val serverPendingDriveDeletions: StateFlow<List<ServerDriveDeletionItem>> = _serverPendingDriveDeletions.asStateFlow()

    private val _deletingInvoiceIds = MutableStateFlow<Set<String>>(emptySet())
    val deletingInvoiceIds: StateFlow<Set<String>> = _deletingInvoiceIds.asStateFlow()

    private val _isRetryingDeletions = MutableStateFlow(false)
    val isRetryingDeletions: StateFlow<Boolean> = _isRetryingDeletions.asStateFlow()

    private val _lastDeletionError = MutableStateFlow<String?>(null)
    val lastDeletionError: StateFlow<String?> = _lastDeletionError.asStateFlow()

    private val _lastDeletionSummary = MutableStateFlow<DeletionFeedbackSummary?>(null)
    val lastDeletionSummary: StateFlow<DeletionFeedbackSummary?> = _lastDeletionSummary.asStateFlow()

    private val _isRecoveringOrphans = MutableStateFlow(false)
    val isRecoveringOrphans: StateFlow<Boolean> = _isRecoveringOrphans.asStateFlow()

    private val _orphanScanPreview = MutableStateFlow<OrphanRecoveryResult?>(null)
    val orphanScanPreview: StateFlow<OrphanRecoveryResult?> = _orphanScanPreview.asStateFlow()

    private val _lastOrphanRecoveryResult = MutableStateFlow<OrphanRecoveryResult?>(null)
    val lastOrphanRecoveryResult: StateFlow<OrphanRecoveryResult?> = _lastOrphanRecoveryResult.asStateFlow()

    private val _isCleaningEmptyFolders = MutableStateFlow(false)
    val isCleaningEmptyFolders: StateFlow<Boolean> = _isCleaningEmptyFolders.asStateFlow()

    private val _emptyFolderScanPreview = MutableStateFlow<EmptyFolderCleanupResult?>(null)
    val emptyFolderScanPreview: StateFlow<EmptyFolderCleanupResult?> = _emptyFolderScanPreview.asStateFlow()

    private val _lastEmptyFolderCleanupResult = MutableStateFlow<EmptyFolderCleanupResult?>(null)
    val lastEmptyFolderCleanupResult: StateFlow<EmptyFolderCleanupResult?> = _lastEmptyFolderCleanupResult.asStateFlow()

    private val _blockingDeviceHeartbeats = MutableStateFlow<List<BlockingDeviceHeartbeat>>(emptyList())
    val blockingDeviceHeartbeats: StateFlow<List<BlockingDeviceHeartbeat>> = _blockingDeviceHeartbeats.asStateFlow()

    val pendingSyncOpsForActiveInvoice: StateFlow<Int> = combine(
        _activeInvoiceId,
        pendingSyncOpsCount,
    ) { invId, _ ->
        if (invId.isNullOrBlank() || localCache == null) {
            0
        } else {
            withContext(Dispatchers.IO) { localCache.getPendingSyncCountForInvoice(invId) }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), 0)

    val conflictSyncOpsForActiveInvoice: StateFlow<Int> = combine(
        _activeInvoiceId,
        conflictSyncOps,
    ) { invId, ops ->
        if (invId.isNullOrBlank()) 0 else ops.count { it.invoiceId == invId }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), 0)

    private val _operationalSettings = MutableStateFlow(OperationalSettings())
    val operationalSettings: StateFlow<OperationalSettings> = if (isPreviewMode) {
        previewSettings.asStateFlow()
    } else {
        _operationalSettings.asStateFlow()
    }

    private val _extraInvoices = MutableStateFlow<List<Invoice>>(emptyList())
    private val _invoicesPaginationChecked = MutableStateFlow(false)
    private val _invoicesHasMoreExplicit = MutableStateFlow(false)
    private val _isLoadingMoreInvoices = MutableStateFlow(false)
    val isLoadingMoreInvoices: StateFlow<Boolean> = _isLoadingMoreInvoices.asStateFlow()

    val invoicesState: StateFlow<UiState<List<Invoice>>> = if (isPreviewMode) {
        previewInvoices
            .map<List<Invoice>, UiState<List<Invoice>>> { UiState.Success(it) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), UiState.Success(previewInvoices.value))
    } else {
        currentAccount
            .flatMapLatest { account ->
                if (account == null) flowOf(UiState.Loading)
                else combine(
                    receptionRepository.observeInvoices(),
                    _extraInvoices,
                ) { topPage, extraPages ->
                    val merged = (topPage + extraPages).distinctBy { it.id }
                    UiState.Success(merged) as UiState<List<Invoice>>
                }.catch { error -> emit(unwrapToUiError(error, "No se pudieron cargar las facturas.")) }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), UiState.Loading)
    }

    val hasMoreInvoices: StateFlow<Boolean> = combine(
        invoicesState,
        _invoicesPaginationChecked,
        _invoicesHasMoreExplicit,
    ) { state, checked, explicitHasMore ->
        when {
            isPreviewMode -> false
            checked -> explicitHasMore
            else -> ((state as? UiState.Success)?.data?.size ?: 0) >= 60
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), false)

    fun loadMoreInvoices() {
        if (isPreviewMode || !isOnline.value || _isLoadingMoreInvoices.value) return
        val currentList = (invoicesState.value as? UiState.Success)?.data.orEmpty()
        if (_invoicesPaginationChecked.value && !_invoicesHasMoreExplicit.value) return
        viewModelScope.launch {
            _isLoadingMoreInvoices.value = true
            try {
                val offset = currentList.size
                receptionRepository.fetchInvoicesPage(limit = 60, offset = offset).fold(
                    onSuccess = { (nextPage, hasMore) ->
                        _invoicesPaginationChecked.value = true
                        _invoicesHasMoreExplicit.value = hasMore
                        if (nextPage.isNotEmpty()) {
                            _extraInvoices.value = (_extraInvoices.value + nextPage).distinctBy { it.id }
                        }
                    },
                    onFailure = { err ->
                        showMessage(toUserFacingErrorMessage(err, "No se pudieron cargar más facturas."))
                    },
                )
            } finally {
                _isLoadingMoreInvoices.value = false
            }
        }
    }

    private val gatedDetailInvoiceId = combine(_activeInvoiceId, _invoiceDetailListeningActive) { invId, active ->
        if (active && !invId.isNullOrBlank()) invId else null
    }

    val activeInvoice: StateFlow<Invoice?> = if (isPreviewMode) {
        combine(_activeInvoiceId, previewInvoices) { invId, list ->
            if (invId.isNullOrBlank()) null else list.firstOrNull { it.id == invId }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), null)
    } else {
        combine(
            gatedDetailInvoiceId.flatMapLatest { invId ->
                if (invId.isNullOrBlank()) flowOf(null)
                else receptionRepository.observeInvoice(invId)
                    .catch { error ->
                        unwrapOrRethrowCancellation(error)
                        emit(null)
                    }
            },
            _activeInvoiceId,
            invoicesState,
        ) { observed, invId, listState ->
            if (invId.isNullOrBlank()) null
            else observed ?: (listState as? UiState.Success)?.data?.firstOrNull { it.id == invId }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), null)
    }

    val activeInvoiceItems: StateFlow<UiState<List<InvoiceItem>>> = if (isPreviewMode) {
        combine(_activeInvoiceId, previewItemsByInvoice) { invId, map ->
            UiState.Success(if (invId.isNullOrBlank()) emptyList() else map[invId].orEmpty())
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), UiState.Success(emptyList()))
    } else {
        gatedDetailInvoiceId
            .flatMapLatest { invId ->
                if (invId.isNullOrBlank()) flowOf(UiState.Success(emptyList()))
                else receptionRepository.observeInvoiceItems(invId)
                    .map<List<InvoiceItem>, UiState<List<InvoiceItem>>> { UiState.Success(it) }
                    .catch { error -> emit(unwrapToUiError(error, "No se pudieron cargar las partidas.")) }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), UiState.Loading)
    }

    val activeInvoiceLocks: StateFlow<List<CountLock>> = if (isPreviewMode) {
        combine(_activeInvoiceId, previewLocksByInvoice) { invId, map ->
            if (invId.isNullOrBlank()) emptyList() else map[invId].orEmpty()
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())
    } else {
        gatedDetailInvoiceId
            .flatMapLatest { invId ->
                if (invId.isNullOrBlank()) flowOf(emptyList())
                else receptionRepository.observeCountLocks(invId)
                    .catch { error ->
                        unwrapOrRethrowCancellation(error)
                        emit(emptyList())
                    }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())
    }

    val activeInvoiceMovements: StateFlow<List<ReceptionMovement>> = if (isPreviewMode) {
        combine(_activeInvoiceId, previewMovementsByInvoice) { invId, map ->
            if (invId.isNullOrBlank()) emptyList() else map[invId].orEmpty()
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())
    } else {
        gatedDetailInvoiceId
            .flatMapLatest { invId ->
                if (invId.isNullOrBlank()) flowOf(emptyList())
                else receptionRepository.observeInvoiceMovements(invId)
                    .catch { error ->
                        unwrapOrRethrowCancellation(error)
                        emit(emptyList())
                    }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())
    }

    val activeInvoiceParticipants: StateFlow<List<ReceptionParticipant>> = if (isPreviewMode) {
        combine(_activeInvoiceId, previewParticipantsByInvoice) { invId, map ->
            if (invId.isNullOrBlank()) emptyList() else map[invId].orEmpty()
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())
    } else {
        gatedDetailInvoiceId
            .flatMapLatest { invId ->
                if (invId.isNullOrBlank()) flowOf(emptyList())
                else receptionRepository.observeInvoiceParticipants(invId)
                    .catch { error ->
                        unwrapOrRethrowCancellation(error)
                        emit(emptyList())
                    }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())
    }

    val activeInvoiceLots: StateFlow<List<PhysicalLotReservation>> = if (isPreviewMode) {
        MutableStateFlow(emptyList())
    } else {
        gatedDetailInvoiceId
            .flatMapLatest { invId ->
                if (invId.isNullOrBlank()) flowOf(emptyList())
                else receptionRepository.observePhysicalLots(invId)
                    .catch { error ->
                        unwrapOrRethrowCancellation(error)
                        emit(emptyList())
                    }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())
    }

    val activeInvoiceEvidencePhotos: StateFlow<List<EvidencePhotoRecord>> = if (isPreviewMode) {
        MutableStateFlow(emptyList())
    } else {
        gatedDetailInvoiceId
            .flatMapLatest { invId ->
                if (invId.isNullOrBlank()) flowOf(emptyList())
                else receptionRepository.observeEvidencePhotosForInvoice(invId)
                    .catch { error ->
                        unwrapOrRethrowCancellation(error)
                        emit(emptyList())
                    }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())
    }

    // --- Listados bajo demanda con paginación por cursor/offset (sin listeners permanentes) ---
    private val _barcodeMappings = MutableStateFlow<List<BarcodeMapping>>(emptyList())
    private var barcodeMappingsCursor: DocumentSnapshot? = null
    private var barcodeMappingsOffset: Int = 0
    private var barcodeMappingsLoadedOnce = false
    private val _barcodeMappingsHasMore = MutableStateFlow(false)
    val barcodeMappingsHasMore: StateFlow<Boolean> = _barcodeMappingsHasMore.asStateFlow()
    private val _isLoadingBarcodeMappings = MutableStateFlow(false)
    val isLoadingBarcodeMappings: StateFlow<Boolean> = _isLoadingBarcodeMappings.asStateFlow()
    val barcodeMappings: StateFlow<List<BarcodeMapping>> = if (isPreviewMode) {
        previewMappings.asStateFlow()
    } else {
        _barcodeMappings.asStateFlow()
    }

    private val _incidents = MutableStateFlow<List<Incident>>(emptyList())
    private var incidentsCursor: DocumentSnapshot? = null
    private var incidentsOffset: Int = 0
    private var incidentsSummaryLoadedOnce = false
    private var incidentsPageLoadedOnce = false
    private val _incidentsHasMore = MutableStateFlow(false)
    val incidentsHasMore: StateFlow<Boolean> = _incidentsHasMore.asStateFlow()
    private val _isLoadingIncidents = MutableStateFlow(false)
    val isLoadingIncidents: StateFlow<Boolean> = _isLoadingIncidents.asStateFlow()
    val incidents: StateFlow<List<Incident>> = if (isPreviewMode) {
        previewIncidents.asStateFlow()
    } else {
        _incidents.asStateFlow()
    }

    private val _countRecords = MutableStateFlow<List<CountRecord>>(emptyList())
    private var countRecordsCursor: DocumentSnapshot? = null
    private var countRecordsOffset: Int = 0
    private var countRecordsLoadedOnce = false
    private val _countRecordsHasMore = MutableStateFlow(false)
    val countRecordsHasMore: StateFlow<Boolean> = _countRecordsHasMore.asStateFlow()
    private val _isLoadingCountRecords = MutableStateFlow(false)
    val isLoadingCountRecords: StateFlow<Boolean> = _isLoadingCountRecords.asStateFlow()
    val countRecords: StateFlow<List<CountRecord>> = if (isPreviewMode) {
        previewRecords.asStateFlow()
    } else {
        _countRecords.asStateFlow()
    }

    private val _employeeMovementsHistory = MutableStateFlow<List<ReceptionMovement>>(emptyList())
    private var employeeMovementsCursor: DocumentSnapshot? = null
    private var employeeMovementsOffset: Int = 0
    private var employeeMovementsLoadedOnce = false
    private val _employeeMovementsHasMore = MutableStateFlow(false)
    val employeeMovementsHasMore: StateFlow<Boolean> = _employeeMovementsHasMore.asStateFlow()
    private val _isLoadingEmployeeMovements = MutableStateFlow(false)
    val isLoadingEmployeeMovements: StateFlow<Boolean> = _isLoadingEmployeeMovements.asStateFlow()
    val employeeMovementsHistory: StateFlow<List<ReceptionMovement>> = _employeeMovementsHistory.asStateFlow()

    private val _auditLogs = MutableStateFlow<List<AuditLog>>(emptyList())
    private var auditLogsCursor: DocumentSnapshot? = null
    private var auditLogsOffset: Int = 0
    private var auditLogsLoadedOnce = false
    private val _auditLogsHasMore = MutableStateFlow(false)
    val auditLogsHasMore: StateFlow<Boolean> = _auditLogsHasMore.asStateFlow()
    private val _isLoadingAuditLogs = MutableStateFlow(false)
    val isLoadingAuditLogs: StateFlow<Boolean> = _isLoadingAuditLogs.asStateFlow()
    val auditLogs: StateFlow<List<AuditLog>> = if (isPreviewMode) {
        previewAuditLogs.asStateFlow()
    } else {
        _auditLogs.asStateFlow()
    }

    private val _reportAnalytics = MutableStateFlow(ReportAnalyticsSummary())
    val reportAnalytics: StateFlow<ReportAnalyticsSummary> = _reportAnalytics.asStateFlow()

    private val _isLoadingReportAnalytics = MutableStateFlow(false)
    val isLoadingReportAnalytics: StateFlow<Boolean> = _isLoadingReportAnalytics.asStateFlow()

    private val _reportDateFrom = MutableStateFlow("")
    val reportDateFrom: StateFlow<String> = _reportDateFrom.asStateFlow()

    private val _reportDateTo = MutableStateFlow("")
    val reportDateTo: StateFlow<String> = _reportDateTo.asStateFlow()

    private val _reportSupplierFilter = MutableStateFlow("")
    val reportSupplierFilter: StateFlow<String> = _reportSupplierFilter.asStateFlow()

    private val _reportEmployeeFilter = MutableStateFlow<String?>(null)
    val reportEmployeeFilter: StateFlow<String?> = _reportEmployeeFilter.asStateFlow()

    private val _reportStatusFilter = MutableStateFlow<String?>(null)
    val reportStatusFilter: StateFlow<String?> = _reportStatusFilter.asStateFlow()

    private val _allMovementsReport = MutableStateFlow<List<ReceptionMovement>>(emptyList())
    val allMovementsReport: StateFlow<List<ReceptionMovement>> = _allMovementsReport.asStateFlow()

    private val _allMovementsHasMore = MutableStateFlow(false)
    val allMovementsHasMore: StateFlow<Boolean> = _allMovementsHasMore.asStateFlow()

    private val _isLoadingAllMovements = MutableStateFlow(false)
    val isLoadingAllMovements: StateFlow<Boolean> = _isLoadingAllMovements.asStateFlow()

    private var allMovementsOffset: Int = 0
    private var reportAnalyticsLoadedOnce: Boolean = false
    private var allMovementsLoadedOnce: Boolean = false

    private val _allUsers = MutableStateFlow<List<UserAccount>>(emptyList())
    val allUsers: StateFlow<List<UserAccount>> = if (isPreviewMode) {
        previewUsers.asStateFlow()
    } else {
        _allUsers.asStateFlow()
    }

    private val _accessRequests = MutableStateFlow<List<AccessRequest>>(emptyList())
    val accessRequests: StateFlow<List<AccessRequest>> = _accessRequests.asStateFlow()

    private val _isLoadingTeamData = MutableStateFlow(false)
    val isLoadingTeamData: StateFlow<Boolean> = _isLoadingTeamData.asStateFlow()
    private var teamLoadedOnce = false

    val notifications: StateFlow<List<NotificationItem>> = if (isPreviewMode) {
        MutableStateFlow(emptyList())
    } else {
        currentAccount
            .flatMapLatest { account ->
                if (account == null) flowOf(emptyList())
                else userRepository.observeNotifications()
                    .map { list ->
                        val myRole = account.roleEnum
                        list.filter { n ->
                            when (n.targetRole) {
                                "ALL" -> true
                                "USER" -> n.targetUid == account.userId
                                UserRole.ADMIN.name -> myRole == UserRole.ADMIN
                                UserRole.SUPERVISOR.name -> myRole == UserRole.ADMIN || myRole == UserRole.SUPERVISOR
                                else -> n.targetUid == account.userId
                            }
                        }
                    }
                    .catch { error ->
                        unwrapOrRethrowCancellation(error)
                        emit(emptyList())
                    }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())
    }

    val unreadNotificationCount: StateFlow<Int> = combine(notifications, currentAccount) { list, account ->
        val uid = account?.userId ?: return@combine 0
        list.count { uid !in it.readByUids }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), 0)

    init {
        if (isPreviewMode) {
            _staffAccess.value = StaffAccessResult.Authorized(PreviewSeedData.previewUser(UserRole.ADMIN))
            _activeInvoiceId.value = "inv_prev_001"
        } else {
            localCache?.setActiveUserScope(currentUserId, MATHERRAM_ORG_ID)
            refreshStaffAccess()
            observeLiveProfileUpdates()
            viewModelScope.launch(Dispatchers.IO) {
                ensureSessionId()
                localCache?.setActiveUserScope(currentUserId, MATHERRAM_ORG_ID)
                localCache?.getTotalPendingSyncCount(currentUserId, MATHERRAM_ORG_ID)
            }
            viewModelScope.launch {
                var wasOnline = networkMonitor.isCurrentlyOnline()
                isOnline
                    .drop(1)
                    .collect { nowOnline ->
                        if (!wasOnline && nowOnline) {
                            val active = currentAccount.value
                            if (active != null) {
                                appContext?.let { OfflineSyncWorker.schedule(it, immediate = true) }
                                launch { revalidateActiveProfileSilently() }
                                launch { refreshBackendCapabilities(force = false) }
                                launch { loadOperationalSettingsOnce() }
                                val activeInv = _activeInvoiceId.value
                                if (_invoiceDetailListeningActive.value && !activeInv.isNullOrBlank()) {
                                    realtimeClient?.connectForInvoice(activeInv)
                                }
                            }
                        }
                        wasOnline = nowOnline
                    }
            }
            viewModelScope.launch {
                var previousQueuedInvoiceDeletions = emptySet<String>()
                pendingDeletionOps.collect { ops ->
                    val currentQueuedInvoiceDeletions = ops
                        .filter {
                            (it.opType == SyncOpType.DELETE_UNSTARTED_INVOICE || it.opType == SyncOpType.DELETE_RECEPTION) &&
                                it.invoiceId.isNotBlank()
                        }
                        .map { it.invoiceId }
                        .toSet()
                    val firstErr = ops.firstNotNullOfOrNull { it.lastError?.takeIf { err -> err.isNotBlank() } }
                    if (firstErr != null) {
                        _lastDeletionError.value = firstErr
                    } else if (ops.isEmpty() && _serverPendingDriveDeletions.value.isEmpty()) {
                        _lastDeletionError.value = null
                    }
                    if ((previousQueuedInvoiceDeletions - currentQueuedInvoiceDeletions).isNotEmpty()) {
                        receptionRepository.notifyLocalMutation("invoices")
                        receptionRepository.notifyLocalMutation("incidents")
                        loadSystemHealthMetrics(force = true)
                        refreshPendingServerDriveDeletions()
                    }
                    previousQueuedInvoiceDeletions = currentQueuedInvoiceDeletions
                }
            }
            viewModelScope.launch {
                preferencesStore.preferences.collect { prefs ->
                    if (_activeInvoiceId.value == null && !prefs.lastSelectedInvoiceId.isNullOrBlank()) {
                        _activeInvoiceId.value = prefs.lastSelectedInvoiceId
                    }
                }
            }
            viewModelScope.launch {
                gatedDetailInvoiceId.collect { invId ->
                    if (invId.isNullOrBlank()) {
                        realtimeClient?.disconnect()
                    } else {
                        realtimeClient?.connectForInvoice(invId)
                    }
                }
            }
        }
    }

    fun refreshStaffAccess() {
        if (isPreviewMode) return
        viewModelScope.launch {
            _staffAccess.value = null
            val access = userRepository.resolveCurrentStaffAccess()
            _staffAccess.value = access
            if (access is StaffAccessResult.Authorized) {
                localCache?.setActiveUserScope(
                    ownerUid = access.account.userId.ifBlank { currentUserId },
                    organizationId = access.account.organizationId.ifBlank { MATHERRAM_ORG_ID },
                )
            }
            if (access is StaffAccessResult.Authorized && isOnline.value && !FirestoreQuotaGuard.isQuotaCooldownActive()) {
                launch { refreshBackendCapabilities(force = true) }
                launch { catalogRepository.syncCatalogIncremental(forceFull = false) }
                launch { loadOperationalSettingsOnce() }
                launch { loadOpenIncidentsSummaryIfNeeded() }
                if (access.account.roleEnum.canDeleteUnstartedInvoices()) {
                    launch { refreshPendingServerDriveDeletions() }
                }
                appContext?.let { ctx -> launch { OfflineSyncWorker.schedule(ctx) } }
            }
        }
    }

    private suspend fun revalidateActiveProfileSilently() {
        if (isPreviewMode || !isOnline.value || currentUserId.isBlank()) return
        val access = runCatching { userRepository.resolveCurrentStaffAccess() }.getOrNull() ?: return
        _staffAccess.value = access
        if (access is StaffAccessResult.Authorized) {
            localCache?.setActiveUserScope(
                ownerUid = access.account.userId.ifBlank { currentUserId },
                organizationId = access.account.organizationId.ifBlank { MATHERRAM_ORG_ID },
            )
        }
    }

    fun onAppForegrounded() {
        if (isPreviewMode) return
        realtimeClient?.setAppInForeground(true)
        viewModelScope.launch {
            if (isOnline.value && !FirestoreQuotaGuard.isQuotaCooldownActive()) {
                launch { revalidateActiveProfileSilently() }
                launch { loadOperationalSettingsOnce() }
                launch {
                    val activeInv = _activeInvoiceId.value
                    if (_invoiceDetailListeningActive.value && !activeInv.isNullOrBlank()) {
                        realtimeClient?.connectForInvoice(activeInv)
                    }
                }
                val activeUid = currentAccount.value?.userId?.takeIf { it.isNotBlank() } ?: currentUserId
                val pending = withContext(Dispatchers.IO) {
                    localCache?.getTotalPendingSyncCount(activeUid, MATHERRAM_ORG_ID) ?: 0
                }
                if (pending > 0) {
                    appContext?.let { OfflineSyncWorker.schedule(it, immediate = false) }
                }
            }
        }
    }

    fun onAppBackgrounded() {
        if (isPreviewMode) return
        realtimeClient?.setAppInForeground(false)
    }

    fun setInvoiceDetailListeningActive(active: Boolean) {
        if (_invoiceDetailListeningActive.value != active) {
            _invoiceDetailListeningActive.value = active
        }
    }

    fun resetFirestoreSessionDiagnostics() {
        FirestoreDiagnostics.reset()
    }

    fun refreshBackendCapabilities(force: Boolean = true) {
        if (isPreviewMode || !isOnline.value || !SupabaseConfig.isConfigured) return
        viewModelScope.launch {
            supabaseHttp?.fetchBackendCapabilities(forceRefresh = force)
        }
    }

    fun loadSystemHealthMetrics(force: Boolean = false) {
        if (isPreviewMode) return
        val current = _systemHealthState.value
        if (current.isLoading) return
        if (!force && current.lastCheckedAtMs > 0L && (System.currentTimeMillis() - current.lastCheckedAtMs) < 20_000L) {
            return
        }
        viewModelScope.launch {
            _systemHealthState.value = _systemHealthState.value.copy(isLoading = true, errorMessage = null)
            refreshBackendCapabilities(force = force)
            val activeConns = realtimeClient?.activeConnectionCount?.value ?: 0
            val state = userRepository.fetchSystemHealthMetrics(activeRealtimeConnections = activeConns)
            _systemHealthState.value = state
            refreshPendingServerDriveDeletions()
        }
    }

    fun refreshPendingServerDriveDeletions() {
        if (isPreviewMode || !isOnline.value) return
        val actor = currentAccount.value ?: return
        if (!actor.roleEnum.canDeleteUnstartedInvoices()) return
        viewModelScope.launch {
            operationsRepository.fetchPendingServerDriveDeletions(actor).onSuccess { items ->
                _serverPendingDriveDeletions.value = items
                val srvErr = items.firstNotNullOfOrNull { it.lastError?.takeIf { e -> e.isNotBlank() } }
                if (srvErr != null && _lastDeletionError.value.isNullOrBlank()) {
                    _lastDeletionError.value = srvErr
                } else if (items.isEmpty() && pendingDeletionOps.value.isEmpty()) {
                    _lastDeletionError.value = null
                }
            }
        }
    }

    fun retryPendingDeletionsNow(context: Context? = appContext) {
        if (isPreviewMode || _isRetryingDeletions.value) return
        val actor = currentAccount.value ?: return
        if (!actor.roleEnum.canDeleteUnstartedInvoices()) {
            showMessage("Solo Supervisor o Administrador pueden reintentar eliminaciones pendientes.")
            return
        }
        viewModelScope.launch {
            _isRetryingDeletions.value = true
            try {
                val activeUid = actor.userId.ifBlank { currentUserId }
                val activeOrg = actor.organizationId.ifBlank { MATHERRAM_ORG_ID }
                val localOps = withContext(Dispatchers.IO) {
                    localCache?.resetRetryTimestampsForImmediateRetry(activeUid, activeOrg)
                    localCache?.getPendingDeletionOps(activeUid, activeOrg).orEmpty()
                }
                if (localOps.isNotEmpty()) {
                    context?.let { OfflineSyncWorker.schedule(it, immediate = true) }
                }
                if (!isOnline.value) {
                    showMessage("Sin conexión. Los reintentos se ejecutarán automáticamente al volver la red.")
                    return@launch
                }
                operationsRepository.retryPendingDriveDeletions(actor, force = true).fold(
                    onSuccess = { res ->
                        val firstErr = (res.driveErrors + res.folderErrors).firstOrNull()
                        val totalFoldersPending = maxOf(res.pendingFolderDeletions, res.pendingFolderCount)
                        val deletedNames = res.deletedFolderItems.map { it.name }.filter { it.isNotBlank() }
                        _lastDeletionError.value = firstErr
                        _lastDeletionSummary.value = DeletionFeedbackSummary(
                            folio = "Reintento Drive",
                            driveFilesDeleted = res.driveFilesDeleted,
                            pendingQueueCount = res.pendingCount,
                            physicalDeletionComplete = res.pendingCount == 0 &&
                                res.driveErrors.isEmpty() &&
                                totalFoldersPending == 0 &&
                                res.folderErrors.isEmpty() &&
                                res.foldersPendingReview == 0,
                            warningMessage = firstErr,
                            foldersDeleted = res.foldersDeleted,
                            pendingFolderQueueCount = totalFoldersPending,
                            foldersPendingReview = res.foldersPendingReview,
                            deletedFolderNames = deletedNames,
                            manualReviewFolders = res.manualReviewFolderItems,
                        )
                        val folderSuffix = buildString {
                            if (res.foldersDeleted > 0) append(" · ${res.foldersDeleted} carpeta(s) eliminada(s)")
                            if (totalFoldersPending > 0) append(" · $totalFoldersPending carpeta(s) pendiente(s)")
                            if (res.foldersPendingReview > 0) append(" · ${res.foldersPendingReview} por revisar")
                        }
                        val msg = when {
                            res.foldersPendingReview > 0 && res.pendingCount == 0 && res.driveFilesDeleted == 0 ->
                                "Hay ${res.foldersPendingReview} carpeta(s) en revisión administrativa."
                            (res.driveFilesDeleted > 0 || res.foldersDeleted > 0) && res.pendingCount == 0 && res.foldersPendingReview == 0 ->
                                "Eliminación completada · ${res.driveFilesDeleted} archivo(s)$folderSuffix."
                            res.pendingCount > 0 || res.foldersPendingReview > 0 ->
                                "Eliminados: ${res.driveFilesDeleted} archivo(s)$folderSuffix · Pendientes: ${res.pendingCount}."
                            localOps.isNotEmpty() ->
                                "Se inició el reintento de eliminaciones pendientes."
                            else -> "No hay archivos ni carpetas pendientes por eliminar."
                        }
                        showMessage(msg)
                        refreshPendingServerDriveDeletions()
                        loadSystemHealthMetrics(force = true)
                    },
                    onFailure = { err ->
                        val msg = toUserFacingErrorMessage(err, "No se pudieron reintentar las eliminaciones.")
                        _lastDeletionError.value = msg
                        showMessage(msg)
                    },
                )
            } finally {
                _isRetryingDeletions.value = false
            }
        }
    }

    fun dismissDeletionSummary() {
        _lastDeletionSummary.value = null
    }

    fun dismissOrphanScanPreview() {
        _orphanScanPreview.value = null
    }

    fun clearOrphanRecoveryResult() {
        _lastOrphanRecoveryResult.value = null
    }

    fun scanDriveOrphans() {
        if (isPreviewMode || _isRecoveringOrphans.value) return
        val actor = currentAccount.value ?: return
        if (!actor.roleEnum.canDeleteStartedOrClosedReceptions()) {
            showMessage("Solo el Administrador puede revisar archivos sin factura asociada.")
            return
        }
        if (!isOnline.value) {
            showMessage("Conéctate a internet para revisar los archivos en Google Drive.")
            return
        }
        viewModelScope.launch {
            _isRecoveringOrphans.value = true
            try {
                operationsRepository.recoverOrphanDriveFiles(
                    actor = actor,
                    dryRun = true,
                    confirmDelete = false,
                    reason = "Revisión administrativa de archivos sin factura en Drive",
                ).fold(
                    onSuccess = { preview ->
                        _orphanScanPreview.value = preview
                        if (!preview.driveConfigured) {
                            showMessage("Google Drive no está configurado en el sistema.")
                        } else if (preview.orphansFound == 0 && preview.manualReviewCount == 0) {
                            _lastOrphanRecoveryResult.value = preview
                            _orphanScanPreview.value = null
                            showMessage("Todo en orden · No se encontraron archivos sin factura asociada.")
                        }
                    },
                    onFailure = { err ->
                        showMessage(toUserFacingErrorMessage(err, "No se pudieron revisar los archivos en Google Drive."))
                    },
                )
            } finally {
                _isRecoveringOrphans.value = false
            }
        }
    }

    fun executeOrphanRecovery(
        confirmedByAdmin: Boolean = true,
        reason: String = "Limpieza de archivos sin factura asociada",
    ) {
        if (isPreviewMode || _isRecoveringOrphans.value) return
        val actor = currentAccount.value ?: return
        if (!actor.roleEnum.canDeleteStartedOrClosedReceptions()) {
            showMessage("Solo el Administrador puede eliminar archivos en Google Drive.")
            return
        }
        val preview = _orphanScanPreview.value
        if (!confirmedByAdmin || preview == null || preview.orphansFound <= 0) {
            showMessage("Primero revisa la vista previa y confirma los archivos a eliminar.")
            return
        }
        if (!isOnline.value) {
            showMessage("Conéctate a internet para limpiar estos archivos.")
            return
        }
        viewModelScope.launch {
            _isRecoveringOrphans.value = true
            try {
                operationsRepository.recoverOrphanDriveFiles(
                    actor = actor,
                    dryRun = false,
                    confirmDelete = true,
                    reason = reason.trim().ifBlank { "Limpieza de archivos sin factura asociada" },
                ).fold(
                    onSuccess = { res ->
                        _orphanScanPreview.value = null
                        _lastOrphanRecoveryResult.value = res
                        val manualPart = if (res.manualReviewCount > 0) {
                            " · ${res.manualReviewCount} requieren revisión"
                        } else ""
                        val msg = when {
                            res.pendingQueueCount > 0 || res.driveErrors.isNotEmpty() ->
                                "Eliminados: ${res.driveFilesDeleted} archivo(s) · Pendientes: ${res.pendingQueueCount}$manualPart."
                            res.driveFilesDeleted == 0 && res.manualReviewCount > 0 ->
                                "No se eliminaron archivos · ${res.manualReviewCount} requieren revisión administrativa."
                            res.driveFilesDeleted == 0 ->
                                "No se encontraron archivos sin factura para eliminar."
                            else ->
                                "Limpieza completada · ${res.driveFilesDeleted} archivo(s) eliminado(s)$manualPart."
                        }
                        showMessage(msg)
                        refreshPendingServerDriveDeletions()
                        loadSystemHealthMetrics(force = true)
                    },
                    onFailure = { err ->
                        showMessage(toUserFacingErrorMessage(err, "No se pudo completar la limpieza de archivos."))
                    },
                )
            } finally {
                _isRecoveringOrphans.value = false
            }
        }
    }

    fun dismissEmptyFolderScanPreview() {
        _emptyFolderScanPreview.value = null
    }

    fun scanEmptyDriveFolders() {
        if (isPreviewMode || _isCleaningEmptyFolders.value) return
        val actor = currentAccount.value ?: return
        if (!actor.roleEnum.canDeleteStartedOrClosedReceptions()) {
            showMessage("Solo el Administrador puede revisar carpetas vacías en Google Drive.")
            return
        }
        if (!isOnline.value) {
            showMessage("Conéctate a internet para revisar las carpetas en Google Drive.")
            return
        }
        viewModelScope.launch {
            _isCleaningEmptyFolders.value = true
            try {
                operationsRepository.recoverEmptyDriveFolders(
                    actor = actor,
                    dryRun = true,
                    confirmDelete = false,
                    reason = "Revisión de carpetas vacías de MATHERRAM",
                ).fold(
                    onSuccess = { preview ->
                        _emptyFolderScanPreview.value = preview
                        if (!preview.driveConfigured) {
                            showMessage("Google Drive no está configurado en el sistema.")
                        } else if (preview.emptyFoldersFound == 0 && preview.manualReviewCount == 0) {
                            _lastEmptyFolderCleanupResult.value = preview
                            _emptyFolderScanPreview.value = null
                            showMessage("No hay carpetas vacías pendientes por eliminar.")
                        }
                    },
                    onFailure = { err ->
                        showMessage(toUserFacingErrorMessage(err, "No se pudieron revisar las carpetas en Google Drive."))
                    },
                )
            } finally {
                _isCleaningEmptyFolders.value = false
            }
        }
    }

    fun executeEmptyFolderCleanup(
        confirmedByAdmin: Boolean = true,
        reason: String = "Limpieza de carpetas vacías de MATHERRAM",
    ) {
        if (isPreviewMode || _isCleaningEmptyFolders.value) return
        val actor = currentAccount.value ?: return
        if (!actor.roleEnum.canDeleteStartedOrClosedReceptions()) {
            showMessage("Solo el Administrador puede eliminar carpetas en Google Drive.")
            return
        }
        val preview = _emptyFolderScanPreview.value
        if (!confirmedByAdmin || preview == null || preview.emptyFoldersFound <= 0) {
            showMessage("Primero revisa la vista previa y confirma las carpetas a eliminar.")
            return
        }
        if (!isOnline.value) {
            showMessage("Conéctate a internet para eliminar carpetas vacías.")
            return
        }
        viewModelScope.launch {
            _isCleaningEmptyFolders.value = true
            try {
                operationsRepository.recoverEmptyDriveFolders(
                    actor = actor,
                    dryRun = false,
                    confirmDelete = true,
                    reason = reason.trim().ifBlank { "Limpieza de carpetas vacías de MATHERRAM" },
                ).fold(
                    onSuccess = { res ->
                        _emptyFolderScanPreview.value = null
                        _lastEmptyFolderCleanupResult.value = res
                        val manualPart = if (res.manualReviewCount > 0) {
                            " · ${res.manualReviewCount} requieren revisión"
                        } else ""
                        val msg = when {
                            res.pendingFolderCount > 0 || res.folderErrors.isNotEmpty() ->
                                "Eliminadas: ${res.foldersDeleted} carpeta(s) · Pendientes: ${res.pendingFolderCount}$manualPart."
                            res.foldersDeleted == 0 && res.manualReviewCount > 0 ->
                                "No se eliminaron carpetas · ${res.manualReviewCount} requieren revisión administrativa."
                            res.foldersDeleted == 0 ->
                                "No se encontraron carpetas vacías para eliminar."
                            else ->
                                "Limpieza completada · ${res.foldersDeleted} carpeta(s) eliminada(s)$manualPart."
                        }
                        showMessage(msg)
                        refreshPendingServerDriveDeletions()
                        loadSystemHealthMetrics(force = true)
                    },
                    onFailure = { err ->
                        showMessage(toUserFacingErrorMessage(err, "No se pudo completar la limpieza de carpetas vacías."))
                    },
                )
            } finally {
                _isCleaningEmptyFolders.value = false
            }
        }
    }

    fun triggerManualSyncNow() {
        val ctx = appContext ?: return
        val activeUid = currentAccount.value?.userId?.takeIf { it.isNotBlank() } ?: currentUserId
        val activeOrg = currentAccount.value?.organizationId?.takeIf { it.isNotBlank() } ?: MATHERRAM_ORG_ID
        viewModelScope.launch {
            val pending = withContext(Dispatchers.IO) {
                localCache?.resetRetryTimestampsForImmediateRetry(activeUid, activeOrg)
                localCache?.getTotalPendingSyncCount(activeUid, activeOrg) ?: 0
            }
            val serverDrivePending = _serverPendingDriveDeletions.value.size
            if (pending == 0 && serverDrivePending == 0) {
                showMessage("No hay operaciones pendientes en cola offline.")
                return@launch
            }
            if (pending > 0) {
                OfflineSyncWorker.schedule(ctx, immediate = true)
            }
            if (serverDrivePending > 0 && isOnline.value) {
                retryPendingDeletionsNow(ctx)
            } else {
                showMessage("Sincronización en segundo plano programada ($pending pendientes).")
            }
        }
    }

    fun requeueConflictOp(operationId: String) {
        val ctx = appContext ?: return
        val cache = localCache ?: return
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                cache.requeueConflictSyncOp(operationId)
            }
            OfflineSyncWorker.schedule(ctx, immediate = true)
            showMessage("Operación en conflicto reencolada para reintento.")
        }
    }

    fun discardConflictOp(operationId: String) {
        val cache = localCache ?: return
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                cache.discardConflictSyncOp(operationId)
            }
            showMessage("Operación en conflicto descartada manualmente.")
        }
    }

    fun claimLegacySyncOpToSelf(operationId: String) {
        val ctx = appContext ?: return
        val cache = localCache ?: return
        val actor = currentAccount.value ?: return
        viewModelScope.launch {
            val claimed = withContext(Dispatchers.IO) {
                cache.claimLegacySyncOpToUser(operationId, actor.userId.ifBlank { currentUserId })
            }
            if (claimed) {
                OfflineSyncWorker.schedule(ctx, immediate = true)
                showMessage("Registro asignado a tu cuenta y programado para sincronización.")
            } else {
                showMessage("No se pudo reclamar el registro local.")
            }
        }
    }

    fun discardLegacySyncOp(operationId: String) {
        val cache = localCache ?: return
        viewModelScope.launch {
            val removed = withContext(Dispatchers.IO) {
                cache.discardLegacySyncOp(operationId)
            }
            if (removed) {
                showMessage("Registro local legado descartado.")
            }
        }
    }

    fun createBackupInDrive(scope: String = "OPERATIONAL") {
        if (isPreviewMode || _isBackingUpToDrive.value) return
        if (!isOnline.value) {
            showMessage("Se requiere conexión con el servidor para generar un respaldo en Drive.")
            return
        }
        val cleanScope = if (scope.equals("FULL", ignoreCase = true)) "FULL" else "OPERATIONAL"
        viewModelScope.launch {
            _isBackingUpToDrive.value = true
            userRepository.triggerBackupToDrive(scope = cleanScope, verifyRoundtrip = true).fold(
                onSuccess = { bkp ->
                    _lastBackupResult.value = bkp
                    val scopeLabel = if (bkp.backupScope == "FULL") "completo" else "operativo"
                    val verifyLabel = if (bkp.verifiedRestoreReady) "verificado" else "guardado"
                    showMessage("Respaldo $scopeLabel $verifyLabel en Google Drive: ${bkp.fileName}")
                    loadSystemHealthMetrics(force = true)
                },
                onFailure = { err ->
                    showMessage(toUserFacingErrorMessage(err, "No se pudo crear el respaldo en Google Drive."))
                },
            )
            _isBackingUpToDrive.value = false
        }
    }

    fun pruneDatabaseStorage() {
        if (isPreviewMode || _isPruningStorage.value) return
        if (!isOnline.value) {
            showMessage("Se requiere conexión con el servidor para depurar la base de datos.")
            return
        }
        viewModelScope.launch {
            _isPruningStorage.value = true
            userRepository.pruneDatabaseStorage().fold(
                onSuccess = { summary ->
                    showMessage(summary)
                    loadSystemHealthMetrics(force = true)
                },
                onFailure = { err ->
                    showMessage(toUserFacingErrorMessage(err, "No se pudo depurar la base de datos."))
                },
            )
            _isPruningStorage.value = false
        }
    }

    fun loadOperationalSettingsOnce() {
        if (isPreviewMode) return
        viewModelScope.launch {
            _operationalSettings.value = userRepository.fetchOperationalSettingsOnce()
        }
    }

    fun loadOpenIncidentsSummaryIfNeeded(force: Boolean = false) {
        if (isPreviewMode) return
        if (!force && incidentsSummaryLoadedOnce) return
        viewModelScope.launch {
            receptionRepository.fetchOpenIncidentsSummary(limitCount = 25L).onSuccess { list ->
                if (!incidentsPageLoadedOnce) {
                    _incidents.value = list
                }
                incidentsSummaryLoadedOnce = true
            }
        }
    }

    fun loadIncidentsPage(reset: Boolean = false) {
        if (isPreviewMode) return
        if (!reset && _isLoadingIncidents.value) return
        if (!reset && incidentsPageLoadedOnce && !_incidentsHasMore.value) return
        viewModelScope.launch {
            _isLoadingIncidents.value = true
            val cursor = if (reset) null else incidentsCursor
            val offset = if (reset) 0 else incidentsOffset
            receptionRepository.fetchIncidentsPage(lastDoc = cursor, pageSize = 30L, offset = offset).fold(
                onSuccess = { page ->
                    _incidents.value = if (reset) page.items else (_incidents.value + page.items).distinctBy { it.id }
                    incidentsCursor = page.lastSnapshot
                    incidentsOffset = page.nextOffset ?: (offset + page.items.size)
                    _incidentsHasMore.value = page.hasMore
                    incidentsPageLoadedOnce = true
                },
                onFailure = { err ->
                    showMessage(toUserFacingErrorMessage(err, "No se pudieron cargar las incidencias."))
                },
            )
            _isLoadingIncidents.value = false
        }
    }

    fun loadCountRecordsPage(reset: Boolean = false) {
        if (isPreviewMode) return
        val account = currentAccount.value ?: return
        if (!reset && _isLoadingCountRecords.value) return
        if (!reset && countRecordsLoadedOnce && !_countRecordsHasMore.value) return
        val employeeFilter = if (account.roleEnum.canViewReports()) null else account.userId
        viewModelScope.launch {
            _isLoadingCountRecords.value = true
            val cursor = if (reset) null else countRecordsCursor
            val offset = if (reset) 0 else countRecordsOffset
            receptionRepository.fetchCountRecordsPage(
                lastDoc = cursor,
                pageSize = 30L,
                employeeUidFilter = employeeFilter,
                offset = offset,
            ).fold(
                onSuccess = { page ->
                    _countRecords.value = if (reset) page.items else (_countRecords.value + page.items).distinctBy { it.id }
                    countRecordsCursor = page.lastSnapshot
                    countRecordsOffset = page.nextOffset ?: (offset + page.items.size)
                    _countRecordsHasMore.value = page.hasMore
                    countRecordsLoadedOnce = true
                },
                onFailure = { err ->
                    showMessage(toUserFacingErrorMessage(err, "No se pudieron cargar los conteos."))
                },
            )
            _isLoadingCountRecords.value = false
        }
    }

    fun loadEmployeeMovementsPage(reset: Boolean = false) {
        if (isPreviewMode) return
        val account = currentAccount.value ?: return
        if (!reset && _isLoadingEmployeeMovements.value) return
        if (!reset && employeeMovementsLoadedOnce && !_employeeMovementsHasMore.value) return
        viewModelScope.launch {
            _isLoadingEmployeeMovements.value = true
            val cursor = if (reset) null else employeeMovementsCursor
            val offset = if (reset) 0 else employeeMovementsOffset
            operationsRepository.fetchMovementsByEmployeePage(
                employeeUid = account.userId,
                lastDoc = cursor,
                pageSize = 30L,
                offset = offset,
            ).fold(
                onSuccess = { page ->
                    _employeeMovementsHistory.value = if (reset) {
                        page.items
                    } else {
                        (_employeeMovementsHistory.value + page.items).distinctBy { it.id.ifBlank { it.operationId } }
                    }
                    employeeMovementsCursor = page.lastSnapshot
                    employeeMovementsOffset = page.nextOffset ?: (offset + page.items.size)
                    _employeeMovementsHasMore.value = page.hasMore
                    employeeMovementsLoadedOnce = true
                },
                onFailure = { err ->
                    showMessage(toUserFacingErrorMessage(err, "No se pudo cargar el historial de movimientos."))
                },
            )
            _isLoadingEmployeeMovements.value = false
        }
    }

    fun loadBarcodeMappingsPage(reset: Boolean = false) {
        if (isPreviewMode) return
        if (!reset && _isLoadingBarcodeMappings.value) return
        if (!reset && barcodeMappingsLoadedOnce && !_barcodeMappingsHasMore.value) return
        viewModelScope.launch {
            _isLoadingBarcodeMappings.value = true
            val cursor = if (reset) null else barcodeMappingsCursor
            val offset = if (reset) 0 else barcodeMappingsOffset
            receptionRepository.fetchBarcodeMappingsPage(lastDoc = cursor, pageSize = 50L, offset = offset).fold(
                onSuccess = { page ->
                    _barcodeMappings.value = if (reset) page.items else (_barcodeMappings.value + page.items).distinctBy { it.id }
                    barcodeMappingsCursor = page.lastSnapshot
                    barcodeMappingsOffset = page.nextOffset ?: (offset + page.items.size)
                    _barcodeMappingsHasMore.value = page.hasMore
                    barcodeMappingsLoadedOnce = true
                },
                onFailure = { err ->
                    showMessage(toUserFacingErrorMessage(err, "No se pudieron cargar las equivalencias de códigos."))
                },
            )
            _isLoadingBarcodeMappings.value = false
        }
    }

    fun loadAuditLogsPage(reset: Boolean = false) {
        if (isPreviewMode) return
        if (currentAccount.value?.roleEnum?.canViewAudit() != true) return
        if (!reset && _isLoadingAuditLogs.value) return
        if (!reset && auditLogsLoadedOnce && !_auditLogsHasMore.value) return
        viewModelScope.launch {
            _isLoadingAuditLogs.value = true
            val cursor = if (reset) null else auditLogsCursor
            val offset = if (reset) 0 else auditLogsOffset
            receptionRepository.fetchAuditLogsPage(lastDoc = cursor, pageSize = 30L, offset = offset).fold(
                onSuccess = { page ->
                    _auditLogs.value = if (reset) page.items else (_auditLogs.value + page.items).distinctBy { it.id }
                    auditLogsCursor = page.lastSnapshot
                    auditLogsOffset = page.nextOffset ?: (offset + page.items.size)
                    _auditLogsHasMore.value = page.hasMore
                    auditLogsLoadedOnce = true
                },
                onFailure = { err ->
                    showMessage(toUserFacingErrorMessage(err, "No se pudo cargar la bitácora de auditoría."))
                },
            )
            _isLoadingAuditLogs.value = false
        }
    }

    fun loadReportAnalytics(force: Boolean = false) {
        if (isPreviewMode) return
        if (currentAccount.value?.roleEnum?.canViewReports() != true) return
        if (!force && reportAnalyticsLoadedOnce) return
        if (_isLoadingReportAnalytics.value) return
        viewModelScope.launch {
            _isLoadingReportAnalytics.value = true
            operationsRepository.fetchReportAnalyticsSummary(
                dateFromIso = _reportDateFrom.value.ifBlank { null },
                dateToIso = _reportDateTo.value.ifBlank { null },
                supplier = _reportSupplierFilter.value.ifBlank { null },
                employeeUid = _reportEmployeeFilter.value,
                status = _reportStatusFilter.value,
            ).fold(
                onSuccess = {
                    _reportAnalytics.value = it
                    reportAnalyticsLoadedOnce = true
                },
                onFailure = { err ->
                    showMessage(toUserFacingErrorMessage(err, "No se pudieron cargar los indicadores de reportes."))
                },
            )
            _isLoadingReportAnalytics.value = false
        }
    }

    fun loadAllMovementsReportPage(reset: Boolean = false) {
        if (isPreviewMode) return
        if (currentAccount.value?.roleEnum?.canViewReports() != true) return
        if (!reset && _isLoadingAllMovements.value) return
        if (!reset && allMovementsLoadedOnce && !_allMovementsHasMore.value) return
        viewModelScope.launch {
            _isLoadingAllMovements.value = true
            val offset = if (reset) 0 else allMovementsOffset
            operationsRepository.fetchMovementsPage(
                dateFromIso = _reportDateFrom.value.ifBlank { null },
                dateToIso = _reportDateTo.value.ifBlank { null },
                supplier = _reportSupplierFilter.value.ifBlank { null },
                employeeUid = _reportEmployeeFilter.value,
                limit = 40,
                offset = offset,
            ).fold(
                onSuccess = { page ->
                    _allMovementsReport.value = if (reset) {
                        page.items
                    } else {
                        (_allMovementsReport.value + page.items).distinctBy { it.id.ifBlank { it.operationId } }
                    }
                    allMovementsOffset = page.nextOffset ?: (offset + page.items.size)
                    _allMovementsHasMore.value = page.hasMore
                    allMovementsLoadedOnce = true
                },
                onFailure = { err ->
                    showMessage(toUserFacingErrorMessage(err, "No se pudo cargar el detalle de movimientos."))
                },
            )
            _isLoadingAllMovements.value = false
        }
    }

    fun updateReportFilters(
        dateFrom: String = _reportDateFrom.value,
        dateTo: String = _reportDateTo.value,
        supplier: String = _reportSupplierFilter.value,
        employeeUid: String? = _reportEmployeeFilter.value,
        status: String? = _reportStatusFilter.value,
    ) {
        _reportDateFrom.value = dateFrom.trim()
        _reportDateTo.value = dateTo.trim()
        _reportSupplierFilter.value = supplier.trim()
        _reportEmployeeFilter.value = employeeUid?.ifBlank { null }
        _reportStatusFilter.value = status?.ifBlank { null }
        loadReportAnalytics(force = true)
        loadAllMovementsReportPage(reset = true)
    }

    fun loadReportsTabIfNeeded(tabKey: String) {
        if (isPreviewMode) return
        when (tabKey) {
            "REPORTS" -> {
                if (!reportAnalyticsLoadedOnce) loadReportAnalytics(force = true)
                if (!allMovementsLoadedOnce) loadAllMovementsReportPage(reset = true)
                if (!incidentsSummaryLoadedOnce && !incidentsPageLoadedOnce) loadOpenIncidentsSummaryIfNeeded()
                if (!countRecordsLoadedOnce) loadCountRecordsPage(reset = true)
            }
            "MY_MOVEMENTS" -> if (!employeeMovementsLoadedOnce) loadEmployeeMovementsPage(reset = true)
            "MY_COUNTS" -> if (!countRecordsLoadedOnce) loadCountRecordsPage(reset = true)
            "INCIDENTS" -> if (!incidentsPageLoadedOnce) loadIncidentsPage(reset = true)
            "BARCODES" -> if (!barcodeMappingsLoadedOnce) loadBarcodeMappingsPage(reset = true)
            "AUDIT" -> if (!auditLogsLoadedOnce) loadAuditLogsPage(reset = true)
        }
    }

    fun refreshReportsTab(tabKey: String) {
        if (isPreviewMode) return
        when (tabKey) {
            "REPORTS" -> {
                loadReportAnalytics(force = true)
                loadAllMovementsReportPage(reset = true)
                loadOpenIncidentsSummaryIfNeeded(force = true)
                loadCountRecordsPage(reset = true)
            }
            "MY_MOVEMENTS" -> loadEmployeeMovementsPage(reset = true)
            "MY_COUNTS" -> loadCountRecordsPage(reset = true)
            "INCIDENTS" -> loadIncidentsPage(reset = true)
            "BARCODES" -> loadBarcodeMappingsPage(reset = true)
            "AUDIT" -> loadAuditLogsPage(reset = true)
        }
    }

    fun loadMoreReportsTab(tabKey: String) {
        if (isPreviewMode) return
        when (tabKey) {
            "REPORTS" -> {
                loadAllMovementsReportPage(reset = false)
                loadCountRecordsPage(reset = false)
            }
            "MY_COUNTS" -> loadCountRecordsPage(reset = false)
            "MY_MOVEMENTS" -> loadEmployeeMovementsPage(reset = false)
            "INCIDENTS" -> loadIncidentsPage(reset = false)
            "BARCODES" -> loadBarcodeMappingsPage(reset = false)
            "AUDIT" -> loadAuditLogsPage(reset = false)
        }
    }

    fun loadTeamManagementData(forceRefresh: Boolean = false) {
        if (isPreviewMode) return
        if (currentAccount.value?.roleEnum?.canManageEmployees() != true) return
        if (!forceRefresh && teamLoadedOnce) return
        viewModelScope.launch {
            _isLoadingTeamData.value = true
            userRepository.fetchAllUsersOnce(limitCount = 100L).onSuccess { users ->
                _allUsers.value = users
            }
            userRepository.fetchAccessRequestsOnce(limitCount = 60L).onSuccess { reqs ->
                _accessRequests.value = reqs
            }
            teamLoadedOnce = true
            _isLoadingTeamData.value = false
        }
    }

    private fun observeLiveProfileUpdates() {
        viewModelScope.launch {
            userRepository.observeCurrentUser(currentUserId)
                .catch { error -> unwrapOrRethrowCancellation(error) }
                .collect { liveAccount ->
                    if (liveAccount != null) {
                        _staffAccess.value = userRepository.mapAccountToAccessResult(liveAccount)
                    }
                }
        }
    }

    fun selectActiveInvoice(invoiceId: String) {
        _activeInvoiceId.value = invoiceId
        _blockingDeviceHeartbeats.value = emptyList()
        viewModelScope.launch {
            preferencesStore.setLastSelectedInvoiceId(invoiceId)
        }
        refreshBlockingDeviceHeartbeats(invoiceId)
    }

    fun refreshBlockingDeviceHeartbeats(invoiceId: String? = _activeInvoiceId.value) {
        val invId = invoiceId?.takeIf { it.isNotBlank() } ?: return
        val actor = currentAccount.value
        if (isPreviewMode || !isOnline.value || actor?.roleEnum?.canCloseReceptions() != true) return
        viewModelScope.launch {
            operationsRepository.listBlockingDeviceHeartbeats(invId).onSuccess { list ->
                if (_activeInvoiceId.value == invId) {
                    _blockingDeviceHeartbeats.value = list
                }
            }
        }
    }

    fun adminResolveUnrecoverableDevice(
        sessionId: String,
        invoiceId: String,
        reason: String,
        onResolved: () -> Unit = {},
    ) {
        val actor = currentAccount.value ?: return
        if (isPreviewMode || !isOnline.value) {
            showMessage("Se requiere conexión con el servidor para liberar dispositivos.")
            return
        }
        viewModelScope.launch {
            operationsRepository.adminResolveUnrecoverableDevice(
                actor = actor,
                sessionId = sessionId,
                invoiceId = invoiceId,
                reason = reason,
            ).fold(
                onSuccess = {
                    showMessage("Dispositivo liberado bajo registro de auditoría.")
                    refreshBlockingDeviceHeartbeats(invoiceId)
                    onResolved()
                },
                onFailure = { err ->
                    showMessage(toUserFacingErrorMessage(err, "No se pudo liberar el dispositivo."))
                },
            )
        }
    }

    fun clearSnackbar() {
        _snackbarMessage.value = null
    }

    fun showMessage(message: String) {
        _snackbarMessage.value = message
    }

    fun markNotificationRead(notificationId: String) {
        if (isPreviewMode) return
        viewModelScope.launch {
            userRepository.markNotificationRead(notificationId)
        }
    }

    // --- PDF, CFDI XML & SCANNED DOCUMENT EXTRACTION + CATALOG AUTO-MATCH ---

    fun addCustomSynonym(alias: String, canonical: String) {
        viewModelScope.launch {
            preferencesStore.addCustomSynonym(alias, canonical)
            showMessage("Sinónimo agregado: $alias -> $canonical")
        }
    }

    fun removeCustomSynonym(alias: String) {
        viewModelScope.launch {
            preferencesStore.removeCustomSynonym(alias)
        }
    }

    fun startPdfExtraction(
        uri: Uri,
        sourceType: InvoiceSourceType = InvoiceSourceType.PDF,
        supplierRules: List<SupplierParsingRule> = emptyList(),
    ) {
        val actor = currentAccount.value ?: return
        if (!actor.roleEnum.canImportInvoices()) {
            showMessage("Solo supervisores o administradores pueden cargar facturas.")
            return
        }
        if (!isOnline.value && !isPreviewMode) {
            showMessage("Se requiere conexión con el servidor para validar duplicados y relacionar el catálogo.")
            return
        }
        viewModelScope.launch {
            _pdfImportState.value = PdfImportState.Extracting("Leyendo documento PDF localmente…")
            val mergedRules = (supplierRules + catalogRepository.getCachedSupplierRules())
                .distinctBy { "${it.supplierRfc}_${it.templateId}" }
            val result = pdfExtractor.extractFromPdfUri(
                uri = uri,
                sourceType = sourceType,
                knownSupplierRules = mergedRules,
            ) { progress ->
                _pdfImportState.value = PdfImportState.Extracting(progress)
            }
            result.fold(
                onSuccess = { extracted ->
                    populateDraftReview(
                        rawDraft = extracted.draft,
                        renderFirstPdfPage = true,
                        localResult = extracted,
                    )
                },
                onFailure = { error ->
                    _pdfImportState.value = PdfImportState.Error(
                        toUserFacingErrorMessage(error, "No se pudo interpretar el archivo PDF localmente."),
                    )
                },
            )
        }
    }

    fun startXmlExtraction(context: Context, uri: Uri) {
        val actor = currentAccount.value ?: return
        if (!actor.roleEnum.canImportInvoices()) {
            showMessage("Solo supervisores o administradores pueden importar facturas XML.")
            return
        }
        if (!isOnline.value && !isPreviewMode) {
            showMessage("Se requiere conexión con el servidor para validar el comprobante XML.")
            return
        }
        viewModelScope.launch {
            _pdfImportState.value = PdfImportState.Extracting("Leyendo CFDI XML…")
            try {
                val (fileName, rawBytes) = withContext(Dispatchers.IO) {
                    val name = uri.lastPathSegment ?: "factura.xml"
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalArgumentException("No se pudo leer el archivo XML.")
                    name to bytes
                }
                CfdiXmlParser.parseBytes(fileName, rawBytes).fold(
                    onSuccess = { draft ->
                        val xmlPath = withContext(Dispatchers.IO) {
                            val dir = File(context.filesDir, "invoices").apply { mkdirs() }
                            val file = File(dir, "${draft.fileSha256}.xml")
                            FileOutputStream(file).use { it.write(rawBytes) }
                            file.absolutePath
                        }
                        populateDraftReview(
                            rawDraft = draft.copy(
                                localXmlPath = xmlPath,
                                extractionNote = "CFDI XML (${draft.items.size} conceptos)",
                            ),
                            renderFirstPdfPage = false,
                        )
                    },
                    onFailure = { err ->
                        _pdfImportState.value = PdfImportState.Error(
                            toUserFacingErrorMessage(err, "El archivo XML no pudo interpretarse."),
                        )
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _pdfImportState.value = PdfImportState.Error(
                    toUserFacingErrorMessage(e, "No se pudo procesar el archivo XML."),
                )
            }
        }
    }

    fun startScannedImagesToPdf(
        context: Context,
        pageUris: List<Uri>,
        rotationsByUri: Map<Uri, Int> = emptyMap(),
        supplierRules: List<SupplierParsingRule> = emptyList(),
    ) {
        val actor = currentAccount.value ?: return
        if (!actor.roleEnum.canImportInvoices()) {
            showMessage("Solo supervisores o administradores pueden escanear facturas.")
            return
        }
        viewModelScope.launch {
            _pdfImportState.value = PdfImportState.Extracting("Generando documento PDF multipágina (${pageUris.size} pág.)…")
            DocumentScanPdfBuilder.buildMultiPagePdfFromImages(
                context = context,
                imageUris = pageUris,
                rotationDegreesByUri = rotationsByUri,
            ).fold(
                onSuccess = { generatedPdfUri ->
                    startPdfExtraction(
                        uri = generatedPdfUri,
                        sourceType = InvoiceSourceType.CAMERA_SCAN,
                        supplierRules = supplierRules,
                    )
                },
                onFailure = { err ->
                    _pdfImportState.value = PdfImportState.Error(
                        toUserFacingErrorMessage(err, "No se pudo generar el PDF escaneado."),
                    )
                },
            )
        }
    }

    fun createBlankManualDraft() {
        val actor = currentAccount.value ?: return
        if (!actor.roleEnum.canImportInvoices()) {
            showMessage("Solo supervisores o administradores pueden capturar facturas.")
            return
        }
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date())
        val seedBytes = "${actor.userId}:${System.currentTimeMillis()}:${UUID.randomUUID()}".toByteArray()
        val syntheticSha = MessageDigest.getInstance("SHA-256")
            .digest(seedBytes)
            .joinToString("") { "%02x".format(it) }
        val blankDraft = ExtractedInvoiceDraft(
            folio = "",
            supplierName = "",
            invoiceDate = today,
            fiscalUuid = null,
            sourceType = InvoiceSourceType.PDF,
            fileSha256 = syntheticSha,
            pdfFileName = "captura_manual_$today.pdf",
            localPdfPath = "",
            pageCount = 1,
            items = emptyList(),
            extractionNote = "Captura manual en blanco",
        )
        _pdfImportState.value = PdfImportState.Review(
            draft = blankDraft,
            duplicateMatch = null,
            consolidation = ReceptionCalculator.ConsolidationAnalysis(emptyList(), emptyList()),
            extractionWarnings = listOf("Factura en blanco lista. Captura folio, proveedor y agrega las partidas manualmente."),
        )
    }

    fun reparseDraftWithVisualMapping(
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
    ) {
        val current = _pdfImportState.value as? PdfImportState.Review ?: return
        val actor = currentAccount.value ?: return
        if (current.tokensByPage.isEmpty()) {
            showMessage("No hay tokens tabulares disponibles para remapear en este documento.")
            return
        }
        val cleanRfc = current.draft.supplierRfc?.trim()?.uppercase(Locale.ROOT).orEmpty()
        val rule = SupplierParsingRule(
            id = if (cleanRfc.isNotBlank()) "rule_${cleanRfc}_${templateId.ifBlank { "v1" }}" else "custom_preview",
            supplierRfc = cleanRfc,
            supplierName = current.draft.supplierName,
            templateId = templateId.trim().ifBlank { "v1" },
            formatVersion = formatVersion.coerceAtLeast(1L),
            codePlacement = codePlacement,
            separator = separator?.trim()?.ifBlank { null },
            codeRegex = codeRegex?.trim()?.ifBlank { null },
            codeColumnIndex = codeColumnIndex?.toLong(),
            quantityColumnIndex = quantityColumnIndex?.toLong(),
            unitColumnIndex = unitColumnIndex?.toLong(),
            descriptionColumnIndex = descriptionColumnIndex?.toLong(),
            headerMarkers = headerMarkers,
            ignoredLineKeywords = ignoredKeywords,
            layoutSignature = current.layoutSignature.ifBlank { null },
            active = true,
            updatedByUid = actor.userId,
            updatedByName = actor.displayName,
        )

        viewModelScope.launch {
            val parsed = withContext(Dispatchers.Default) {
                StructuredDocumentParser.parseDocument(
                    tokensByPage = current.tokensByPage,
                    fileName = current.draft.pdfFileName,
                    overrideRule = rule,
                )
            }
            val matchedItems = enrichDraftItemsWithCatalog(
                items = parsed.items,
                supplierRfc = current.draft.supplierRfc ?: parsed.header.supplierRfc,
                supplierName = current.draft.supplierName.ifBlank { parsed.header.supplierName },
            )
            val nextDraft = current.draft.copy(
                folio = current.draft.folio.ifBlank { parsed.header.folio },
                supplierName = current.draft.supplierName.ifBlank { parsed.header.supplierName },
                supplierRfc = current.draft.supplierRfc ?: parsed.header.supplierRfc,
                invoiceDate = current.draft.invoiceDate.ifBlank { parsed.header.invoiceDate },
                fiscalUuid = current.draft.fiscalUuid ?: parsed.header.fiscalUuid,
                items = matchedItems,
                appliedTemplateId = rule.templateId,
                extractionNote = "Mapeo visual (${rule.templateId} · ${matchedItems.size} partidas)",
            )
            _pdfImportState.value = current.copy(
                draft = nextDraft,
                consolidation = ReceptionCalculator.analyzeDuplicateLines(matchedItems),
                previewRows = parsed.previewRows,
                layoutSignature = parsed.layoutSignature,
                appliedRule = rule,
                ruleRejectedReason = parsed.ruleRejectedReason,
                extractionWarnings = parsed.warnings,
            )

            if (saveAsSupplierTemplate && cleanRfc.length in 10..15 && isOnline.value && !isPreviewMode) {
                catalogRepository.saveSupplierParsingRule(
                    actor = actor,
                    supplierRfc = cleanRfc,
                    supplierName = nextDraft.supplierName.ifBlank { cleanRfc },
                    codePlacement = rule.codePlacement,
                    separator = rule.separator,
                    codeRegex = rule.codeRegex,
                    templateId = rule.templateId,
                    formatVersion = rule.formatVersion,
                    codeColumnIndex = rule.codeColumnIndex,
                    quantityColumnIndex = rule.quantityColumnIndex,
                    unitColumnIndex = rule.unitColumnIndex,
                    descriptionColumnIndex = rule.descriptionColumnIndex,
                    headerMarkers = rule.headerMarkers,
                    ignoredLineKeywords = rule.ignoredLineKeywords,
                    layoutSignature = rule.layoutSignature,
                    active = true,
                ).fold(
                    onSuccess = {
                        showMessage("Columnas aplicadas (${matchedItems.size} partidas) y plantilla guardada para RFC $cleanRfc.")
                    },
                    onFailure = {
                        showMessage("Columnas aplicadas (${matchedItems.size} partidas). Error al guardar plantilla RFC.")
                    },
                )
            } else {
                showMessage("Columnas aplicadas localmente: ${matchedItems.size} partidas detectadas.")
            }
        }
    }

    private suspend fun populateDraftReview(
        rawDraft: ExtractedInvoiceDraft,
        renderFirstPdfPage: Boolean,
        localResult: LocalPdfExtractionResult? = null,
    ) {
        val matchedItems = enrichDraftItemsWithCatalog(
            items = rawDraft.items,
            supplierRfc = rawDraft.supplierRfc,
            supplierName = rawDraft.supplierName,
        )
        val enrichedDraft = rawDraft.copy(items = matchedItems)

        val warnings = localResult?.warnings.orEmpty().toMutableList()
        val duplicate = if (isPreviewMode) {
            findLocalDuplicateInvoice(
                fileSha256 = enrichedDraft.fileSha256,
                folio = enrichedDraft.folio,
                supplierName = enrichedDraft.supplierName,
                invoiceDate = enrichedDraft.invoiceDate,
                fiscalUuid = enrichedDraft.fiscalUuid,
            )
        } else {
            val dupRes = receptionRepository.findDuplicateInvoice(
                fileSha256 = enrichedDraft.fileSha256,
                folio = enrichedDraft.folio,
                supplierName = enrichedDraft.supplierName,
                invoiceDate = enrichedDraft.invoiceDate,
                fiscalUuid = enrichedDraft.fiscalUuid,
                supplierRfc = enrichedDraft.supplierRfc,
                serie = enrichedDraft.serie,
                xmlSha256 = if (!enrichedDraft.localXmlPath.isNullOrBlank()) enrichedDraft.fileSha256 else null,
            )
            dupRes.onFailure { err ->
                warnings += "No se pudo verificar duplicados en el servidor (${toUserFacingErrorMessage(err, "sin respuesta")})."
            }
            dupRes.getOrNull()
        }
        if (duplicate?.isCancelledHistory == true) {
            warnings += "Nota: existe una factura cancelada previa con estos datos (${duplicate.matchReason})."
        }
        val consolidation = ReceptionCalculator.analyzeDuplicateLines(enrichedDraft.items)
        val firstBitmap = if (renderFirstPdfPage && enrichedDraft.localPdfPath.isNotBlank()) {
            pdfExtractor.renderPreviewPage(enrichedDraft.localPdfPath, 0)
        } else null

        _pdfImportState.value = PdfImportState.Review(
            draft = enrichedDraft,
            duplicateMatch = duplicate,
            consolidation = consolidation,
            previewPageIndex = 0,
            previewBitmap = firstBitmap,
            previewRows = localResult?.previewRows.orEmpty(),
            tokensByPage = localResult?.tokensByPage.orEmpty(),
            layoutSignature = localResult?.layoutSignature.orEmpty(),
            appliedRule = localResult?.appliedRule,
            extractionWarnings = warnings,
            failedOcrPages = localResult?.failedOcrPages.orEmpty(),
            incompleteOcrConfirmed = false,
        )
    }

    fun setIncompleteOcrReviewedConfirmed(confirmed: Boolean) {
        val current = _pdfImportState.value as? PdfImportState.Review ?: return
        _pdfImportState.value = current.copy(incompleteOcrConfirmed = confirmed)
    }

    private suspend fun enrichDraftItemsWithCatalog(
        items: List<ExtractedLineItemDraft>,
        supplierRfc: String? = null,
        supplierName: String = "",
    ): List<ExtractedLineItemDraft> {
        if (isPreviewMode || items.isEmpty()) return items
        val allCodes = items.flatMap {
            listOf(it.productCode) + it.alternativeCodes + listOfNotNull(it.scannedBarcode)
        }.filter { it.isNotBlank() }.distinct()

        val catalogByCode = catalogRepository.lookupProductsByCodes(allCodes, allowRemoteFallback = false).getOrElse { emptyMap() }
        val activeSynonyms = customSynonyms.value
        val mappingsPerLine = items.map { line ->
            val candidateCodes = (listOf(line.productCode) + line.alternativeCodes + listOfNotNull(line.scannedBarcode))
                .filter { it.isNotBlank() }
                .distinct()
            if (candidateCodes.isNotEmpty()) {
                catalogRepository.findCachedSupplierMapping(supplierRfc, supplierName, candidateCodes)
            } else null
        }
        val cachedById = catalogRepository.getCachedProductsByIds(
            mappingsPerLine.mapNotNull { it?.internalProductId }.distinct(),
        )

        return items.mapIndexed { index, line ->
            val candidateCodes = (listOf(line.productCode) + line.alternativeCodes + listOfNotNull(line.scannedBarcode))
                .filter { it.isNotBlank() }
                .distinct()
            val supplierMapping = mappingsPerLine[index]

            val mappedProduct = supplierMapping?.internalProductId?.let { cachedById[it] }
            val candidateProducts = (
                listOfNotNull(mappedProduct) +
                    candidateCodes.flatMap { code ->
                        val norm = CodeInterpreter.normalize(code)
                        catalogByCode[norm].orEmpty() + catalogByCode[code].orEmpty()
                    }
                ).distinctBy { it.internalProductId }

            val decision = ProductMatcher.evaluateAutomaticAssociation(
                invoiceDescription = line.description,
                candidateCodes = candidateCodes,
                supplierMapping = supplierMapping,
                catalogMatchesByCode = candidateProducts,
                customSynonyms = activeSynonyms,
            )
            val excludedAuto = decision.status == ProductAssociationStatus.NON_INVENTORY &&
                ProductMatcher.looksNonInventoryConcept(line.description)
            line.copy(
                internalProductId = decision.matchedProduct?.internalProductId,
                matchedProductName = decision.matchedProduct?.productName,
                matchedCode1 = decision.matchedProduct?.originalCode1,
                matchedCode2 = decision.matchedProduct?.originalCode2,
                associationStatus = decision.status,
                compatibility = decision.evaluation,
                doubtfulData = line.doubtfulData ||
                    decision.status == ProductAssociationStatus.INCOMPATIBLE ||
                    decision.status == ProductAssociationStatus.DOUBTFUL_MATCH,
                doubtfulReason = line.doubtfulReason ?: decision.note.takeIf {
                    decision.status != ProductAssociationStatus.AUTO_MATCHED
                },
                excludedNonInventory = excludedAuto,
                exclusionReason = if (excludedAuto) "Concepto administrativo/flete sugerido automáticamente" else null,
            )
        }
    }

    fun attachComplementaryPdf(invoiceId: String, pdfUri: Uri) {
        val actor = currentAccount.value ?: return
        if (!actor.roleEnum.canImportInvoices()) {
            showMessage("Solo supervisores o administradores pueden adjuntar el PDF.")
            return
        }
        if (!isOnline.value && !isPreviewMode) {
            showMessage("Se requiere conexión con el servidor para adjuntar el PDF.")
            return
        }
        viewModelScope.launch {
            pdfExtractor.extractFromPdfUri(pdfUri, sourceType = InvoiceSourceType.PDF_AND_XML) {}.fold(
                onSuccess = { extracted ->
                    receptionRepository.attachPdfToExistingXmlInvoice(
                        actor = actor,
                        invoiceId = invoiceId,
                        pdfFileName = extracted.draft.pdfFileName,
                        localPdfPath = extracted.draft.localPdfPath,
                        pageCount = extracted.draft.pageCount,
                        extractedSupplierRfc = extracted.draft.supplierRfc,
                        extractedFolio = extracted.draft.folio,
                        extractedFiscalUuid = extracted.draft.fiscalUuid,
                    ).fold(
                        onSuccess = { showMessage("PDF visual adjuntado a la factura XML sin duplicar partidas.") },
                        onFailure = { showMessage(toUserFacingErrorMessage(it, "No se pudo adjuntar el PDF.")) },
                    )
                },
                onFailure = { err ->
                    showMessage(toUserFacingErrorMessage(err, "El archivo seleccionado no es un PDF válido."))
                },
            )
        }
    }

    fun associateDraftItemWithCatalog(
        tempId: String,
        product: MasterProduct,
        overrideReason: String? = null,
        rememberSupplierEquivalence: Boolean = true,
    ) {
        val current = _pdfImportState.value as? PdfImportState.Review ?: return
        val actor = currentAccount.value
        val activeSynonyms = customSynonyms.value
        var associatedProviderCode = ""

        var blockedIncompatible = false
        val nextItems = current.draft.items.map { item ->
            if (item.tempId == tempId) {
                associatedProviderCode = item.productCode
                val eval = ProductMatcher.evaluateCompatibility(
                    invoiceDescription = item.description,
                    invoiceProviderCode = item.productCode,
                    masterProduct = product,
                    customSynonyms = activeSynonyms,
                )
                val finalStatus = when (eval.status) {
                    CompatibilityStatus.COMPATIBLE -> ProductAssociationStatus.MANUAL_MATCHED
                    CompatibilityStatus.INCOMPATIBLE -> {
                        blockedIncompatible = true
                        ProductAssociationStatus.INCOMPATIBLE
                    }
                    CompatibilityStatus.AMBIGUOUS -> {
                        if (!overrideReason.isNullOrBlank()) ProductAssociationStatus.MANUAL_MATCHED
                        else ProductAssociationStatus.DOUBTFUL_MATCH
                    }
                }
                val cleanOverride = if (finalStatus == ProductAssociationStatus.MANUAL_MATCHED) {
                    overrideReason?.trim()?.ifBlank { null }
                } else null
                item.copy(
                    internalProductId = product.internalProductId,
                    matchedProductName = product.productName,
                    matchedCode1 = product.originalCode1,
                    matchedCode2 = product.originalCode2,
                    associationStatus = finalStatus,
                    compatibility = eval,
                    overrideReason = cleanOverride,
                    overrideByUid = if (cleanOverride != null) actor?.userId else null,
                    overrideByName = if (cleanOverride != null) actor?.displayName else null,
                )
            } else item
        }
        _pdfImportState.value = current.copy(
            draft = current.draft.copy(items = nextItems),
            consolidation = ReceptionCalculator.analyzeDuplicateLines(nextItems),
        )
        if (blockedIncompatible) {
            showMessage("Producto incompatible con la factura: selecciona un producto compatible o márcalo como no inventariable.")
            return
        }
        if (rememberSupplierEquivalence && actor != null && isOnline.value && !isPreviewMode &&
            associatedProviderCode.isNotBlank() && current.draft.supplierName.isNotBlank()
        ) {
            viewModelScope.launch {
                catalogRepository.saveSupplierMapping(
                    actor = actor,
                    supplierRfc = current.draft.supplierRfc,
                    supplierName = current.draft.supplierName,
                    providerCode = associatedProviderCode,
                    product = product,
                )
            }
        }
    }

    fun toggleDraftItemNonInventory(tempId: String, excluded: Boolean, reason: String) {
        val current = _pdfImportState.value as? PdfImportState.Review ?: return
        val nextItems = current.draft.items.map { item ->
            if (item.tempId == tempId) {
                item.copy(
                    excludedNonInventory = excluded,
                    exclusionReason = if (excluded) reason.ifBlank { "Concepto no inventariable" } else null,
                    associationStatus = if (excluded) ProductAssociationStatus.NON_INVENTORY else ProductAssociationStatus.PENDING,
                )
            } else item
        }
        _pdfImportState.value = current.copy(
            draft = current.draft.copy(items = nextItems),
            consolidation = ReceptionCalculator.analyzeDuplicateLines(nextItems),
        )
    }

    fun updateDraftItemConversion(tempId: String, factor: Int) {
        val current = _pdfImportState.value as? PdfImportState.Review ?: return
        val safeFactor = factor.coerceAtLeast(1)
        val nextItems = current.draft.items.map { item ->
            if (item.tempId == tempId) {
                val baseQty = item.decimalQuantity?.takeIf { it > 0.0 } ?: item.originalQuantity.coerceAtLeast(1).toDouble()
                val scaled = baseQty * safeFactor
                val isConvertedExact = abs(scaled - floor(scaled + 1e-6)) < 0.001
                val converted = scaled.roundToInt().coerceAtLeast(1)
                val updatedDoubtful = if (item.decimalQuantity != null && item.doubtfulReason?.contains("Cantidad fraccionaria", ignoreCase = true) == true) {
                    !isConvertedExact || item.productCode.isBlank()
                } else item.doubtfulData
                item.copy(
                    conversionFactor = safeFactor,
                    expectedQuantity = converted,
                    originalQuantity = converted,
                    unitOfMeasure = if (safeFactor > 1) "PZA (conv. x$safeFactor)" else item.originalUnitOfMeasure,
                    doubtfulData = updatedDoubtful,
                    doubtfulReason = if (!updatedDoubtful) null else item.doubtfulReason,
                )
            } else item
        }
        _pdfImportState.value = current.copy(
            draft = current.draft.copy(items = nextItems),
            consolidation = ReceptionCalculator.analyzeDuplicateLines(nextItems),
        )
    }

    fun reEvaluateCompatibility(tempId: String, candidate: MasterProduct) {
        val current = _pdfImportState.value as? PdfImportState.Review ?: return
        val targetItem = current.draft.items.firstOrNull { it.tempId == tempId } ?: return
        val eval = LocalProductComparator.evaluateCompatibility(
            invoiceDescription = targetItem.description,
            invoiceProviderCode = targetItem.productCode,
            masterProduct = candidate,
            customSynonyms = customSynonyms.value,
        )
        val nextStatus = when (eval.status) {
            CompatibilityStatus.COMPATIBLE -> ProductAssociationStatus.MANUAL_MATCHED
            CompatibilityStatus.INCOMPATIBLE -> ProductAssociationStatus.INCOMPATIBLE
            CompatibilityStatus.AMBIGUOUS -> ProductAssociationStatus.DOUBTFUL_MATCH
        }
        val updatedItems = current.draft.items.map {
            if (it.tempId == tempId) it.copy(compatibility = eval, associationStatus = nextStatus) else it
        }
        _pdfImportState.value = current.copy(
            draft = current.draft.copy(items = updatedItems),
        )
    }

    fun updateRegisteredItemCatalogAssociation(
        invoiceId: String,
        item: InvoiceItem,
        product: MasterProduct,
        overrideReason: String? = null,
    ) {
        val actor = currentAccount.value ?: return
        if (isPreviewMode || !isOnline.value) return
        val eval = ProductMatcher.evaluateCompatibility(
            invoiceDescription = item.description,
            invoiceProviderCode = item.productCode,
            masterProduct = product,
            customSynonyms = customSynonyms.value,
        )
        if (eval.status == CompatibilityStatus.INCOMPATIBLE) {
            showMessage("Producto incompatible con la factura: elige un producto compatible o márcalo como no inventariable.")
            return
        }
        val targetStatus = if (eval.status == CompatibilityStatus.COMPATIBLE || !overrideReason.isNullOrBlank()) {
            ProductAssociationStatus.MANUAL_MATCHED
        } else {
            ProductAssociationStatus.DOUBTFUL_MATCH
        }
        viewModelScope.launch {
            receptionRepository.updateInvoiceItemCatalogAssociation(
                actor = actor,
                invoiceId = invoiceId,
                item = item,
                internalProductId = product.internalProductId,
                matchedProductName = product.productName,
                catalogCode1 = product.originalCode1,
                catalogCode2 = product.originalCode2,
                associationStatus = targetStatus,
                justification = "Asociado manualmente en factura por ${actor.displayName}",
                overrideReason = overrideReason,
            ).fold(
                onSuccess = { showMessage("Producto asociado en la partida.") },
                onFailure = { showMessage(toUserFacingErrorMessage(it, "No se pudo actualizar la asociación.")) },
            )
        }
    }

    fun toggleRegisteredItemNonInventory(invoiceId: String, itemId: String, excluded: Boolean, reason: String) {
        val actor = currentAccount.value ?: return
        if (isPreviewMode || !isOnline.value) return
        viewModelScope.launch {
            receptionRepository.toggleNonInventoryItem(actor, invoiceId, itemId, excluded, reason).fold(
                onSuccess = {
                    showMessage(if (excluded) "Concepto excluido del conteo físico." else "Partida reactivada para conteo.")
                },
                onFailure = { showMessage(toUserFacingErrorMessage(it, "No se pudo actualizar la partida.")) },
            )
        }
    }

    private fun findLocalDuplicateInvoice(
        fileSha256: String,
        folio: String,
        supplierName: String,
        invoiceDate: String,
        fiscalUuid: String?,
    ): DuplicateInvoiceMatch? {
        val activeInvoices = previewInvoices.value.filter { it.statusEnum != InvoiceStatus.CANCELLED }
        activeInvoices.firstOrNull { it.fileSha256 == fileSha256 }?.let {
            return DuplicateInvoiceMatch(it, "Archivo PDF idéntico (SHA-256)")
        }
        val cleanUuid = fiscalUuid?.trim()?.uppercase().orEmpty()
        if (cleanUuid.isNotBlank()) {
            activeInvoices.firstOrNull { it.fiscalUuid?.trim()?.uppercase() == cleanUuid }?.let {
                return DuplicateInvoiceMatch(it, "Mismo UUID fiscal")
            }
        }
        val normFolio = folio.trim().uppercase()
        val normSupplier = supplierName.trim().uppercase()
        val normDate = invoiceDate.trim()
        return activeInvoices.firstOrNull {
            it.folio.trim().uppercase() == normFolio &&
                it.supplierName.trim().uppercase() == normSupplier &&
                it.invoiceDate.trim() == normDate
        }?.let { DuplicateInvoiceMatch(it, "Mismo folio, proveedor y fecha") }
    }

    fun changePdfPreviewPage(pageIndex: Int) {
        val current = _pdfImportState.value as? PdfImportState.Review ?: return
        if (current.draft.localPdfPath.isBlank()) return
        val clamped = pageIndex.coerceIn(0, (current.draft.pageCount - 1).coerceAtLeast(0))
        viewModelScope.launch {
            val bmp = pdfExtractor.renderPreviewPage(current.draft.localPdfPath, clamped)
            val latest = _pdfImportState.value as? PdfImportState.Review ?: return@launch
            _pdfImportState.value = latest.copy(previewPageIndex = clamped, previewBitmap = bmp)
        }
    }

    fun updateDraftHeader(folio: String, supplier: String, date: String, fiscalUuid: String) {
        val current = _pdfImportState.value as? PdfImportState.Review ?: return
        val updated = current.draft.copy(
            folio = folio,
            supplierName = supplier,
            invoiceDate = date,
            fiscalUuid = fiscalUuid.ifBlank { null },
        )
        _pdfImportState.value = current.copy(draft = updated)
        duplicateLookupJob?.cancel()
        duplicateLookupJob = viewModelScope.launch {
            delay(450L)
            val dup = if (isPreviewMode) {
                findLocalDuplicateInvoice(
                    fileSha256 = updated.fileSha256,
                    folio = updated.folio,
                    supplierName = updated.supplierName,
                    invoiceDate = updated.invoiceDate,
                    fiscalUuid = updated.fiscalUuid,
                )
            } else {
                val liveInvoices = (invoicesState.value as? UiState.Success)?.data
                if (liveInvoices != null) {
                    findDuplicateInList(
                        invoices = liveInvoices,
                        fileSha256 = updated.fileSha256,
                        folio = updated.folio,
                        supplierName = updated.supplierName,
                        invoiceDate = updated.invoiceDate,
                        fiscalUuid = updated.fiscalUuid,
                    )
                } else {
                    val res = receptionRepository.findDuplicateInvoice(
                        fileSha256 = updated.fileSha256,
                        folio = updated.folio,
                        supplierName = updated.supplierName,
                        invoiceDate = updated.invoiceDate,
                        fiscalUuid = updated.fiscalUuid,
                        supplierRfc = updated.supplierRfc,
                        serie = updated.serie,
                    )
                    res.onFailure { err ->
                        showMessage(toUserFacingErrorMessage(err, "No se pudo verificar duplicados en el servidor."))
                    }
                    res.getOrNull()
                }
            }
            val latest = _pdfImportState.value as? PdfImportState.Review ?: return@launch
            _pdfImportState.value = latest.copy(duplicateMatch = dup)
        }
    }

    private fun findDuplicateInList(
        invoices: List<Invoice>,
        fileSha256: String,
        folio: String,
        supplierName: String,
        invoiceDate: String,
        fiscalUuid: String?,
    ): DuplicateInvoiceMatch? {
        val activeInvoices = invoices.filter { it.statusEnum != InvoiceStatus.CANCELLED }
        activeInvoices.firstOrNull {
            it.fileSha256 == fileSha256 || (it.xmlSha256 != null && it.xmlSha256 == fileSha256)
        }?.let {
            return DuplicateInvoiceMatch(it, "Archivo idéntico (SHA-256)")
        }
        val cleanUuid = fiscalUuid?.trim()?.uppercase().orEmpty()
        if (cleanUuid.isNotBlank()) {
            activeInvoices.firstOrNull { it.fiscalUuid?.trim()?.uppercase() == cleanUuid }?.let {
                return DuplicateInvoiceMatch(it, "Mismo UUID fiscal")
            }
        }
        val normFolio = folio.trim().uppercase()
        val normSupplier = supplierName.trim().uppercase()
        val normDate = invoiceDate.trim()
        if (normFolio.isBlank() || normSupplier.isBlank() || normDate.isBlank()) return null
        return activeInvoices.firstOrNull {
            it.folio.trim().uppercase() == normFolio &&
                it.supplierName.trim().uppercase() == normSupplier &&
                it.invoiceDate.trim() == normDate
        }?.let { DuplicateInvoiceMatch(it, "Mismo folio, proveedor y fecha") }
    }

    fun updateDraftItem(updatedItem: ExtractedLineItemDraft) {
        val current = _pdfImportState.value as? PdfImportState.Review ?: return
        val nextItems = current.draft.items.map { if (it.tempId == updatedItem.tempId) updatedItem else it }
        _pdfImportState.value = current.copy(
            draft = current.draft.copy(items = nextItems),
            consolidation = ReceptionCalculator.analyzeDuplicateLines(nextItems),
        )
    }

    fun removeDraftItem(tempId: String) {
        val current = _pdfImportState.value as? PdfImportState.Review ?: return
        val removed = current.draft.items.firstOrNull { it.tempId == tempId }
        val auditEntry = removed?.let {
            "#${it.lineNumber} ${it.productCode.ifBlank { "SIN_COD" }}: ${it.description.take(60)}"
        }
        val nextDeletedAudit = if (auditEntry != null) {
            current.deletedLinesAudit + auditEntry
        } else current.deletedLinesAudit
        val nextItems = current.draft.items
            .filterNot { it.tempId == tempId }
            .mapIndexed { idx, item -> item.copy(lineNumber = idx + 1) }
        _pdfImportState.value = current.copy(
            draft = current.draft.copy(items = nextItems, deletedLinesAudit = nextDeletedAudit),
            consolidation = ReceptionCalculator.analyzeDuplicateLines(nextItems),
            deletedLinesAudit = nextDeletedAudit,
        )
    }

    fun addManualDraftItem(code: String, description: String, quantity: Int, unit: String) {
        val current = _pdfImportState.value as? PdfImportState.Review ?: return
        val cleanUnit = unit.trim().ifBlank { "PZA" }
        val nextItems = current.draft.items + ExtractedLineItemDraft(
            tempId = UUID.randomUUID().toString(),
            lineNumber = current.draft.items.size + 1,
            sourcePage = current.previewPageIndex + 1,
            productCode = code.trim(),
            description = description.trim(),
            expectedQuantity = quantity.coerceAtLeast(1),
            originalQuantity = quantity.coerceAtLeast(1),
            unitOfMeasure = cleanUnit,
            originalUnitOfMeasure = cleanUnit,
            doubtfulData = false,
            doubtfulReason = null,
        )
        _pdfImportState.value = current.copy(
            draft = current.draft.copy(items = nextItems),
            consolidation = ReceptionCalculator.analyzeDuplicateLines(nextItems),
        )
    }

    fun consolidateDuplicateDraftLines() {
        val current = _pdfImportState.value as? PdfImportState.Review ?: return
        val consolidated = ReceptionCalculator.consolidateSameUnitLines(current.draft.items)
        _pdfImportState.value = current.copy(
            draft = current.draft.copy(items = consolidated),
            consolidation = ReceptionCalculator.analyzeDuplicateLines(consolidated),
        )
        showMessage("Partidas repetidas con la misma unidad consolidadas (${consolidated.size} códigos).")
    }

    fun confirmRegisterInvoice(
        saveAsPendingValidation: Boolean = false,
        duplicateOverrideReason: String? = null,
        onRegistered: (String) -> Unit,
    ) {
        val actor = currentAccount.value ?: return
        val current = _pdfImportState.value as? PdfImportState.Review ?: return
        if (isPreviewMode) {
            val invoiceId = "inv_prev_${UUID.randomUUID().toString().replace("-", "").take(8)}"
            val nowTs = Timestamp(Date())
            val items = current.draft.items.mapIndexed { idx, d ->
                InvoiceItem(
                    id = "itm_${idx + 1}_${UUID.randomUUID().toString().replace("-", "").take(6)}",
                    invoiceId = invoiceId,
                    lineNumber = (idx + 1).toLong(),
                    sourcePage = d.sourcePage.toLong(),
                    productCode = d.productCode,
                    alternativeCodes = d.alternativeCodes,
                    description = d.description,
                    unitOfMeasure = d.unitOfMeasure,
                    expectedQuantity = d.expectedQuantity.toLong(),
                    internalProductId = d.internalProductId,
                    matchedProductName = d.matchedProductName,
                    associationStatus = d.associationStatus.name,
                    excludedNonInventory = d.excludedNonInventory,
                    doubtfulData = d.doubtfulData,
                    doubtfulReason = d.doubtfulReason,
                    consolidatedCount = d.consolidatedCount.toLong(),
                    status = ItemCountStatus.PENDING.name,
                )
            }
            val totals = ReceptionCalculator.computeInvoiceTotals(items)
            val inv = Invoice(
                id = invoiceId,
                folio = current.draft.folio,
                supplierName = current.draft.supplierName,
                supplierRfc = current.draft.supplierRfc,
                invoiceDate = current.draft.invoiceDate,
                fiscalUuid = current.draft.fiscalUuid,
                sourceType = current.draft.sourceType.name,
                fileSha256 = current.draft.fileSha256,
                pdfFileName = current.draft.pdfFileName,
                xmlFileName = current.draft.xmlFileName,
                localPdfPath = current.draft.localPdfPath,
                pageCount = current.draft.pageCount.toLong(),
                status = if (saveAsPendingValidation) InvoiceStatus.PENDING_VALIDATION.name else InvoiceStatus.PENDING_RECEPTION.name,
                totalCodes = totals.totalCodes,
                totalExpectedPieces = totals.totalExpectedPieces,
                pendingCodes = totals.pendingCodes,
                createdByUid = actor.userId,
                createdByName = actor.displayName,
                createdAt = nowTs,
                updatedAt = nowTs,
            )
            previewItemsByInvoice.value = previewItemsByInvoice.value + (invoiceId to items)
            previewInvoices.value = listOf(inv) + previewInvoices.value
            _pdfImportState.value = PdfImportState.Idle
            selectActiveInvoice(invoiceId)
            showMessage("Factura ${current.draft.folio} registrada.")
            onRegistered(invoiceId)
            return
        }
        if (!isOnline.value) {
            showMessage("Se requiere conexión con el servidor para registrar la factura.")
            return
        }
        val activeDraftItems = current.draft.items.filter { !it.excludedNonInventory }
        if (current.failedOcrPages.isNotEmpty() && !current.incompleteOcrConfirmed) {
            showMessage("Faltaron páginas por leer (${current.failedOcrPages.joinToString(", ")}). Marca la confirmación de revisión manual antes de registrar.")
            return
        }
        val unreviewedFractionalCount = activeDraftItems.count {
            it.decimalQuantity != null &&
                abs(it.decimalQuantity - floor(it.decimalQuantity)) > 0.0001 &&
                it.doubtfulData
        }
        if (unreviewedFractionalCount > 0) {
            showMessage("Hay $unreviewedFractionalCount partida(s) con cantidad fraccionaria en CFDI. Conviértela o edítala antes de confirmar.")
            return
        }
        if (!saveAsPendingValidation) {
            val incompatibleCount = activeDraftItems.count { it.associationStatus == ProductAssociationStatus.INCOMPATIBLE }
            if (incompatibleCount > 0) {
                showMessage("Hay $incompatibleCount partida(s) incompatibles; resuélvelas o exclúyelas antes de abrir recepción.")
                return
            }
            val unresolvedCount = activeDraftItems.count {
                it.associationStatus == ProductAssociationStatus.PENDING ||
                    it.associationStatus == ProductAssociationStatus.DOUBTFUL_MATCH ||
                    it.internalProductId.isNullOrBlank()
            }
            if (unresolvedCount > 0) {
                showMessage("Aún hay $unresolvedCount partida(s) sin asociación confirmada; resuélvelas o guarda en espera de autorización.")
                return
            }
        }
        if (current.duplicateMatch != null &&
            !current.duplicateMatch.isCancelledHistory &&
            duplicateOverrideReason.isNullOrBlank()
        ) {
            showMessage("Factura duplicada detectada. No se puede sobrescribir automáticamente.")
            return
        }
        viewModelScope.launch {
            _pdfImportState.value = current.copy(isSaving = true)
            val status = if (saveAsPendingValidation) InvoiceStatus.PENDING_VALIDATION else InvoiceStatus.PENDING_RECEPTION
            val result = receptionRepository.registerValidatedInvoice(
                actor = actor,
                draft = current.draft,
                initialStatus = status,
                duplicateOverrideReason = duplicateOverrideReason,
            )
            result.fold(
                onSuccess = { invoiceId ->
                    _pdfImportState.value = PdfImportState.Idle
                    selectActiveInvoice(invoiceId)
                    showMessage("Factura ${current.draft.folio} registrada correctamente.")
                    onRegistered(invoiceId)
                },
                onFailure = { error ->
                    _pdfImportState.value = current.copy(isSaving = false)
                    showMessage(toUserFacingErrorMessage(error, "No se pudo registrar la factura."))
                },
            )
        }
    }

    fun resetPdfImport() {
        duplicateLookupJob?.cancel()
        val previous = _pdfImportState.value as? PdfImportState.Review
        _pdfImportState.value = PdfImportState.Idle
        if (previous != null) {
            val draftPath = previous.draft.localPdfPath
            val isLinkedToSavedInvoice = (invoicesState.value as? UiState.Success)?.data
                ?.any { it.localPdfPath == draftPath } == true
            if (!isLinkedToSavedInvoice && draftPath.isNotBlank()) {
                runCatching { File(draftPath).delete() }
            }
        }
    }

    fun approvePendingInvoice(invoiceId: String) {
        val actor = currentAccount.value ?: return
        if (isPreviewMode) {
            previewInvoices.value = previewInvoices.value.map {
                if (it.id == invoiceId) it.copy(status = InvoiceStatus.PENDING_RECEPTION.name) else it
            }
            showMessage("Factura validada.")
            return
        }
        if (!isOnline.value) {
            showMessage("Se requiere conexión con el servidor para validar la factura.")
            return
        }
        viewModelScope.launch {
            receptionRepository.approvePendingInvoice(actor, invoiceId).fold(
                onSuccess = { showMessage("Factura validada y liberada para recepción.") },
                onFailure = { showMessage(toUserFacingErrorMessage(it, "No se pudo validar la factura.")) },
            )
        }
    }

    // --- CONCURRENT RECEPTION LOCKS, PHOTO COMPRESSION & MOVEMENTS ---

    fun acquireLockAndOpenCount(
        invoiceId: String,
        itemId: String,
        boxOrLotId: String = "",
        onAcquired: () -> Unit,
        onBlocked: (String) -> Unit,
    ) {
        val actor = currentAccount.value ?: return
        if (isPreviewMode) {
            val ttl = operationalSettings.value.lockDurationSeconds
            val expiresAt = System.currentTimeMillis() + ttl * 1000L
            val items = previewItemsByInvoice.value[invoiceId].orEmpty()
            val target = items.firstOrNull { it.id == itemId }
            if (target == null) {
                onBlocked("La partida solicitada no existe.")
                return
            }
            if (target.excludedNonInventory) {
                onBlocked("Este concepto fue excluido como no inventariable.")
                return
            }
            _activeLockState.value = ActiveCountLockState(
                invoiceId = invoiceId,
                itemId = itemId,
                sessionId = sessionId,
                expiresAtEpochMs = expiresAt,
                operationId = "op_prev_${UUID.randomUUID().toString().replace("-", "").take(10)}",
            )
            onAcquired()
            return
        }
        if (!isOnline.value || FirestoreQuotaGuard.isQuotaCooldownActive()) {
            // Permitir abrir en modo borrador offline o durante enfriamiento de cuota Firestore
            _activeLockState.value = ActiveCountLockState(
                invoiceId = invoiceId,
                itemId = itemId,
                sessionId = sessionId,
                operationId = "op_${UUID.randomUUID().toString().replace("-", "").take(18)}",
                isLocalFallback = true,
            )
            onAcquired()
            return
        }
        viewModelScope.launch {
            val activeSessionId = ensureSessionId()
            _activeLockState.value = ActiveCountLockState(
                invoiceId = invoiceId,
                itemId = itemId,
                sessionId = activeSessionId,
                isAcquiring = true,
            )
            val ttl = operationalSettings.value.lockDurationSeconds
            val result = receptionRepository.acquireOrRenewCountLock(
                actor = actor,
                invoiceId = invoiceId,
                itemId = itemId,
                sessionId = activeSessionId,
                lockDurationSeconds = ttl,
                boxOrLotId = boxOrLotId,
            )
            result.fold(
                onSuccess = { expiresAt ->
                    val opId = "op_${UUID.randomUUID().toString().replace("-", "").take(18)}"
                    _activeLockState.value = ActiveCountLockState(
                        invoiceId = invoiceId,
                        itemId = itemId,
                        sessionId = activeSessionId,
                        expiresAtEpochMs = expiresAt,
                        operationId = opId,
                        isAcquiring = false,
                    )
                    startLockRenewalHeartbeat(invoiceId, itemId, ttl, activeSessionId)
                    onAcquired()
                },
                onFailure = { error ->
                    if (FirestoreQuotaGuard.isTransientFirestoreError(error)) {
                        // Respaldo operativo: si el backend no responde, permitir captura en borrador local
                        _activeLockState.value = ActiveCountLockState(
                            invoiceId = invoiceId,
                            itemId = itemId,
                            sessionId = activeSessionId,
                            operationId = "op_${UUID.randomUUID().toString().replace("-", "").take(18)}",
                            isLocalFallback = true,
                        )
                        if (FirestoreQuotaGuard.isQuotaExhaustedError(error)) {
                            showMessage("Cuota diaria del servidor alcanzada. Captura habilitada en borrador local.")
                        } else {
                            showMessage("Sin respuesta del servidor. Captura habilitada en borrador local.")
                        }
                        onAcquired()
                    } else {
                        _activeLockState.value = ActiveCountLockState(lockErrorMessage = error.message)
                        val msg = when (error) {
                            is DuplicateLotException -> error.message ?: "Esa caja o lote ya fue registrada."
                            is ItemLockedByOtherSessionException ->
                                error.message ?: "Esta partida está abierta en otro dispositivo de tu misma cuenta."
                            is ItemLockedByOtherException -> error.message ?: "Esta partida está siendo revisada por otro compañero."
                            is ItemAlreadyCountedException -> error.message ?: "Este producto ya fue marcado como completo."
                            else -> toUserFacingErrorMessage(error, "No se pudo reservar la captura del producto.")
                        }
                        onBlocked(msg)
                    }
                },
            )
        }
    }

    private fun startLockRenewalHeartbeat(
        invoiceId: String,
        itemId: String,
        ttlSeconds: Long,
        activeSessionId: String,
    ) {
        lockRenewalJob?.cancel()
        if (isPreviewMode) return
        val renewIntervalMs = (((ttlSeconds * 2L) / 3L).coerceIn(90L, 300L)) * 1000L
        lockRenewalJob = viewModelScope.launch {
            while (isActive) {
                delay(renewIntervalMs)
                if (!isOnline.value) continue
                if (FirestoreQuotaGuard.isQuotaCooldownActive()) {
                    val cur = _activeLockState.value
                    if (cur.invoiceId == invoiceId && cur.itemId == itemId) {
                        _activeLockState.value = cur.copy(isLocalFallback = true)
                    }
                    break
                }
                val res = receptionRepository.renewCountLock(
                    invoiceId = invoiceId,
                    itemId = itemId,
                    lockDurationSeconds = ttlSeconds,
                    sessionId = activeSessionId,
                )
                val err = res.exceptionOrNull()
                if (err != null) {
                    if (FirestoreQuotaGuard.isQuotaExhaustedError(err)) {
                        val cur = _activeLockState.value
                        if (cur.invoiceId == invoiceId && cur.itemId == itemId) {
                            _activeLockState.value = cur.copy(isLocalFallback = true)
                        }
                        break
                    }
                    val fsCode = (err as? FirebaseFirestoreException)?.code
                    if (fsCode == FirebaseFirestoreException.Code.NOT_FOUND) {
                        break
                    }
                    val lowerMsg = err.message.orEmpty().lowercase(Locale.ROOT)
                    if (lowerMsg.contains("expir") ||
                        lowerMsg.contains("tomada") ||
                        lowerMsg.contains("otro") ||
                        lowerMsg.contains("liberad")
                    ) {
                        val userMsg = toUserFacingErrorMessage(err, "Tu reserva sobre esta partida expiró o fue liberada.")
                        val cur = _activeLockState.value
                        if (cur.invoiceId == invoiceId && cur.itemId == itemId) {
                            _activeLockState.value = cur.copy(lockErrorMessage = userMsg)
                        }
                        showMessage(userMsg)
                        break
                    }
                } else {
                    res.onSuccess { newExpires ->
                        val cur = _activeLockState.value
                        if (cur.invoiceId == invoiceId && cur.itemId == itemId) {
                            _activeLockState.value = cur.copy(expiresAtEpochMs = newExpires)
                        }
                    }
                }
            }
        }
    }

    fun releaseActiveLock() {
        val actor = currentAccount.value ?: return
        val lock = _activeLockState.value
        lockRenewalJob?.cancel()
        lockRenewalJob = null
        _activeLockState.value = ActiveCountLockState()
        if (isPreviewMode || lock.isLocalFallback || FirestoreQuotaGuard.isQuotaCooldownActive()) return
        val hasLiveLock = SupabaseConfig.isConfigured || activeInvoiceLocks.value.any {
            it.invoiceId == lock.invoiceId && it.lockedByUid == actor.userId && it.isEffectivelyActive()
        }
        if (lock.invoiceId.isNotBlank() && lock.itemId.isNotBlank() && isOnline.value && hasLiveLock) {
            viewModelScope.launch {
                val activeSession = lock.sessionId.ifBlank { ensureSessionId() }
                receptionRepository.releaseCountLock(
                    actor = actor,
                    invoiceId = lock.invoiceId,
                    lockOrItemId = lock.itemId,
                    forceBySupervisor = false,
                    sessionId = activeSession,
                )
            }
        }
    }

    fun forceReleaseLockBySupervisor(
        invoiceId: String,
        lockOrItemId: String,
        reason: String = "Liberación solicitada por supervisión",
    ) {
        val actor = currentAccount.value ?: return
        if (isPreviewMode) {
            showMessage("Reserva liberada.")
            return
        }
        if (!isOnline.value) {
            showMessage("Se requiere conexión con el servidor para liberar una reserva.")
            return
        }
        viewModelScope.launch {
            receptionRepository.releaseCountLock(
                actor = actor,
                invoiceId = invoiceId,
                lockOrItemId = lockOrItemId,
                forceBySupervisor = true,
                reason = reason,
            ).fold(
                onSuccess = { showMessage("Reserva liberada y auditada.") },
                onFailure = { showMessage(toUserFacingErrorMessage(it, "No se pudo liberar la reserva.")) },
            )
        }
    }

    fun observeCountDraft(invoiceId: String, itemId: String) = currentAccount.flatMapLatest { acc ->
        val uid = acc?.userId?.takeIf { it.isNotBlank() } ?: currentUserId
        val org = acc?.organizationId?.takeIf { it.isNotBlank() } ?: MATHERRAM_ORG_ID
        preferencesStore.observeCountDraft(invoiceId, itemId, ownerUid = uid, organizationId = org)
    }

    fun saveOfflineCountDraft(draft: LocalCountDraft) {
        val actor = currentAccount.value
        val activeUid = actor?.userId?.takeIf { it.isNotBlank() } ?: currentUserId
        val activeOrg = actor?.organizationId?.takeIf { it.isNotBlank() } ?: MATHERRAM_ORG_ID
        val stampedDraft = draft.copy(
            ownerUid = activeUid,
            organizationId = activeOrg,
        )
        viewModelScope.launch {
            if (!isPreviewMode && stampedDraft.pendingUpload && actor != null && localCache != null) {
                val activeSessionId = ensureSessionId()
                val label = activeInvoice.value?.folio?.takeIf { it.isNotBlank() }
                    ?.let { "${it}_${stampedDraft.invoiceId}" }
                    ?: stampedDraft.invoiceId
                val queued = receptionRepository.enqueueDurableMovementWithPhotos(
                    actor = actor,
                    invoiceId = stampedDraft.invoiceId,
                    itemId = stampedDraft.itemId,
                    operationId = stampedDraft.operationId,
                    receivedQuantity = stampedDraft.receivedQuantity,
                    shelfQuantity = stampedDraft.shelfQuantity,
                    allocations = stampedDraft.allocations,
                    existingInvoicePhotos = activeInvoiceEvidencePhotos.value,
                    receptionLabel = label,
                    zeroConfirmed = stampedDraft.receivedQuantity == 0,
                    observations = stampedDraft.observations,
                    boxOrLotId = stampedDraft.boxOrLotId,
                    sessionId = activeSessionId,
                    markComplete = stampedDraft.markComplete,
                    scheduleWorker = true,
                )
                if (queued.isSuccess) {
                    preferencesStore.clearCountDraft(
                        invoiceId = stampedDraft.invoiceId,
                        itemId = stampedDraft.itemId,
                        ownerUid = activeUid,
                        organizationId = activeOrg,
                    )
                    showMessage("Conteo y fotografías guardados en cola offline para sincronización automática.")
                    return@launch
                }
            }
            preferencesStore.saveCountDraft(stampedDraft)
            showMessage("Borrador guardado localmente. Sincroniza en cuanto tengas conexión.")
        }
    }

    suspend fun compressEvidencePhoto(
        context: Context,
        sourceUri: Uri,
        allowLegibilityException: Boolean = false,
    ): Result<EvidencePhotoManager.CompressedEvidenceResult> =
        EvidencePhotoManager.compressEvidencePhoto(context, sourceUri, allowLegibilityException)

    fun submitMovementWithEvidence(
        context: Context,
        invoiceId: String,
        itemId: String,
        productCode: String,
        receivedQuantity: Int,
        shelfQuantity: Int,
        allocations: List<LocalStorageAllocationDraft>,
        zeroConfirmed: Boolean,
        observations: String,
        boxOrLotId: String,
        operationIdOverride: String? = null,
        markComplete: Boolean = false,
        onConfirmed: () -> Unit,
    ) {
        val actor = currentAccount.value ?: return
        val lock = _activeLockState.value
        if (lock.isSubmitting) return

        val validation = ReceptionCalculator.validateMovementCapture(
            receivedQuantity = receivedQuantity,
            shelfQuantity = shelfQuantity,
            allocations = allocations.map { alloc ->
                ReceptionCalculator.MovementAllocationInput(
                    warehouseId = alloc.warehouseId,
                    quantity = alloc.quantity,
                    boxOrLotId = alloc.boxOrLotId.ifBlank { boxOrLotId },
                    hasEvidencePhoto = !alloc.compressedPhotoPath.isNullOrBlank() ||
                        !alloc.uploadedStoragePath.isNullOrBlank() ||
                        !alloc.reusedFromPhotoId.isNullOrBlank(),
                )
            },
            zeroExplicitlyConfirmed = zeroConfirmed,
        )
        if (!validation.isValid) {
            showMessage(validation.errorMessage ?: "Captura inválida.")
            return
        }

        val stableOperationId = operationIdOverride?.takeIf { it.isNotBlank() }
            ?: lock.operationId.ifBlank {
                "op_${UUID.randomUUID().toString().replace("-", "").take(18)}"
            }

        if (isPreviewMode) {
            val items = previewItemsByInvoice.value[invoiceId].orEmpty()
            val item = items.firstOrNull { it.id == itemId } ?: return
            val existingMoves = previewMovementsByInvoice.value[invoiceId].orEmpty()
            val moveObj = ReceptionMovement(
                id = stableOperationId,
                operationId = stableOperationId,
                invoiceId = invoiceId,
                itemId = itemId,
                providerCode = item.productCode,
                invoiceDescription = item.description,
                expectedInvoiceQuantity = item.expectedQuantity,
                receivedQuantity = receivedQuantity.toLong(),
                shelfQuantity = shelfQuantity.toLong(),
                warehouseQuantity = validation.totalAllocatedToWarehouses.toLong(),
                allocations = validation.normalizedAllocations,
                warehouseIds = validation.normalizedAllocations.map { it.warehouseId }.distinct(),
                boxOrLotId = boxOrLotId.ifBlank { null },
                employeeUid = actor.userId,
                employeeName = actor.displayName,
                observations = observations.ifBlank { null },
                recordType = if (zeroConfirmed) "NO_ARRIVAL_CONFIRMATION" else if (markComplete) "DEFINITIVE_SHORTAGE_CONFIRMATION" else "MOVEMENT",
            )
            val combinedMoves = existingMoves + moveObj
            previewMovementsByInvoice.value = previewMovementsByInvoice.value + (invoiceId to combinedMoves)
            val agg = ReceptionCalculator.aggregateItemMovements(item, combinedMoves)
            val updatedItems = items.map {
                if (it.id == itemId) {
                    it.copy(
                        status = agg.status.name,
                        receivedQuantity = agg.totalReceived,
                        shelfQuantity = agg.totalShelf,
                        warehouseQuantity = agg.totalWarehouse,
                        difference = agg.difference,
                        movementCount = agg.movementCount.toLong(),
                        warehouseSummary = agg.warehouseBreakdown.entries.joinToString(", ") { e -> "${e.key}: ${e.value}" },
                        countedByUid = actor.userId,
                        countedByName = actor.displayName,
                    )
                } else it
            }
            previewItemsByInvoice.value = previewItemsByInvoice.value + (invoiceId to updatedItems)
            recalculatePreviewInvoice(invoiceId, updatedItems, combinedMoves)
            _activeLockState.value = ActiveCountLockState()
            showMessage(if (markComplete && agg.difference < 0L) "Faltante definitivo registrado." else "Movimiento registrado.")
            onConfirmed()
            return
        }

        viewModelScope.launch {
            val activeUid = actor.userId.ifBlank { currentUserId }
            val activeOrg = actor.organizationId.ifBlank { MATHERRAM_ORG_ID }
            val activeSessionId = ensureSessionId()
            val receptionLabel = activeInvoice.value?.folio
                ?.takeIf { it.isNotBlank() }
                ?.let { "${it}_$invoiceId" }
                ?: invoiceId

            if (!isOnline.value || FirestoreQuotaGuard.isQuotaCooldownActive()) {
                val queued = receptionRepository.enqueueDurableMovementWithPhotos(
                    actor = actor,
                    invoiceId = invoiceId,
                    itemId = itemId,
                    operationId = stableOperationId,
                    receivedQuantity = receivedQuantity,
                    shelfQuantity = shelfQuantity,
                    allocations = allocations,
                    existingInvoicePhotos = activeInvoiceEvidencePhotos.value,
                    receptionLabel = receptionLabel,
                    zeroConfirmed = zeroConfirmed,
                    observations = observations,
                    boxOrLotId = boxOrLotId,
                    sessionId = activeSessionId,
                    markComplete = markComplete,
                    scheduleWorker = true,
                )
                if (queued.isSuccess) {
                    preferencesStore.clearCountDraft(invoiceId, itemId, activeUid, activeOrg)
                    lockRenewalJob?.cancel()
                    lockRenewalJob = null
                    _activeLockState.value = ActiveCountLockState()
                    val reasonPrefix = if (!isOnline.value) "Sin conexión" else "Cuota del servidor limitada"
                    showMessage("$reasonPrefix: conteo y fotografías guardados en cola offline para sincronización automática.")
                    onConfirmed()
                } else {
                    preferencesStore.saveCountDraft(
                        LocalCountDraft(
                            invoiceId = invoiceId,
                            itemId = itemId,
                            operationId = stableOperationId,
                            productCode = productCode,
                            receivedQuantity = receivedQuantity,
                            shelfQuantity = shelfQuantity,
                            boxOrLotId = boxOrLotId,
                            observations = observations,
                            allocations = allocations,
                            pendingUpload = true,
                            markComplete = markComplete,
                            savedAtEpochMs = System.currentTimeMillis(),
                            ownerUid = activeUid,
                            organizationId = activeOrg,
                        ),
                    )
                    showMessage(queued.exceptionOrNull()?.message ?: "Guardado en borrador local; verifica las fotos antes de sincronizar.")
                }
                return@launch
            }

            _activeLockState.value = lock.copy(isSubmitting = true, operationId = stableOperationId)

            // Persiste antes de red para proteger contra cierres abruptos o caídas durante subida de fotos
            val durablePreQueueOk = receptionRepository.enqueueDurableMovementWithPhotos(
                actor = actor,
                invoiceId = invoiceId,
                itemId = itemId,
                operationId = stableOperationId,
                receivedQuantity = receivedQuantity,
                shelfQuantity = shelfQuantity,
                allocations = allocations,
                existingInvoicePhotos = activeInvoiceEvidencePhotos.value,
                receptionLabel = receptionLabel,
                zeroConfirmed = zeroConfirmed,
                observations = observations,
                boxOrLotId = boxOrLotId,
                sessionId = activeSessionId,
                markComplete = markComplete,
                scheduleWorker = false,
            ).isSuccess

            val resolvedAllocations = mutableListOf<WarehouseStorageAllocation>()
            val evidenceRecords = mutableListOf<EvidencePhotoRecord>()
            val uploadedTempFilesToCleanup = mutableListOf<String?>()
            val preQueuedPhotoOpIds = mutableListOf<String>()
            var anyUploadFailed = false
            var missingLocalFileWarehouse: String? = null
            val updatedDraftAllocs = allocations.toMutableList()
            val cleanOpPrefix = stableOperationId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(120)

            val activeWarehouseAllocs = allocations.filter { it.quantity > 0 && it.warehouseId.isNotBlank() }
            for ((idx, alloc) in activeWarehouseAllocs.withIndex()) {
                val loc = WarehouseCatalog.findById(alloc.warehouseId) ?: continue
                var photoId = alloc.uploadedPhotoId
                var storagePath = alloc.uploadedStoragePath
                var thumbPath: String? = null
                var driveFileId: String? = null
                var sha256Hex: String? = null

                if (storagePath.isNullOrBlank() && !alloc.compressedPhotoPath.isNullOrBlank()) {
                    val compFile = File(alloc.compressedPhotoPath)
                    val derivedPhotoId = compFile.nameWithoutExtension
                    val photoOpId = "evop_${cleanOpPrefix.take(24)}_${idx}_$derivedPhotoId"
                        .replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
                        .take(120)
                    preQueuedPhotoOpIds.add(photoOpId)
                    if (compFile.exists()) {
                        val compRes = EvidencePhotoManager.CompressedEvidenceResult(
                            photoId = derivedPhotoId,
                            compressedFile = compFile,
                            thumbnailFile = null,
                            compressedBytes = compFile.length(),
                            widthPx = 1024,
                            heightPx = 768,
                            legibilityExceptionUsed = alloc.legibilityExceptionUsed,
                        )
                        val upRes = EvidencePhotoManager.uploadCompressedEvidence(
                            invoiceId = invoiceId,
                            result = compRes,
                            employeeUid = actor.userId,
                            context = appContext,
                            receptionLabel = receptionLabel,
                        )
                        upRes.fold(
                            onSuccess = { uploaded ->
                                photoId = derivedPhotoId
                                storagePath = uploaded.storagePath
                                thumbPath = null
                                driveFileId = uploaded.driveFileId
                                sha256Hex = uploaded.sha256Hex
                                localCache?.attachUploadedEvidenceToPendingMovement(
                                    movementOperationId = stableOperationId,
                                    photoId = derivedPhotoId,
                                    storagePath = uploaded.storagePath,
                                    driveFileRowId = uploaded.driveFileId.orEmpty(),
                                    sha256 = uploaded.sha256Hex.orEmpty(),
                                    byteSize = compFile.length(),
                                    warehouseId = loc.id,
                                    storedQuantity = alloc.quantity.toLong(),
                                )
                                localCache?.markPendingSyncSuccess(photoOpId)
                                uploadedTempFilesToCleanup.add(compFile.absolutePath)
                                uploadedTempFilesToCleanup.add(alloc.localRawPhotoPath)
                                val draftIdx = updatedDraftAllocs.indexOfFirst { it.id == alloc.id }
                                if (draftIdx >= 0) {
                                    updatedDraftAllocs[draftIdx] = updatedDraftAllocs[draftIdx].copy(
                                        uploadedPhotoId = photoId,
                                        uploadedStoragePath = storagePath,
                                    )
                                }
                            },
                            onFailure = { err ->
                                Log.w(TAG, "Evidence upload failed; keeping durable pending upload queue", err)
                                anyUploadFailed = true
                            },
                        )
                    } else {
                        Log.w(TAG, "Missing compressed local photo file before upload: ${compFile.absolutePath}")
                        val draftIdx = updatedDraftAllocs.indexOfFirst { it.id == alloc.id }
                        if (draftIdx >= 0) {
                            updatedDraftAllocs[draftIdx] = updatedDraftAllocs[draftIdx].copy(
                                compressedPhotoPath = null,
                                localRawPhotoPath = null,
                            )
                        }
                        missingLocalFileWarehouse = loc.displayName
                        anyUploadFailed = true
                    }
                } else if (!alloc.reusedFromPhotoId.isNullOrBlank()) {
                    val reusedSource = activeInvoiceEvidencePhotos.value.firstOrNull {
                        it.photoId == alloc.reusedFromPhotoId && it.invoiceId == invoiceId
                    }
                    val resolvedPath = alloc.uploadedStoragePath ?: reusedSource?.storagePath
                    if (resolvedPath.isNullOrBlank()) {
                        Log.w(TAG, "Reused photoId=${alloc.reusedFromPhotoId} could not be resolved to a valid Storage path")
                        anyUploadFailed = true
                    } else {
                        photoId = "ev_${UUID.randomUUID().toString().replace("-", "").take(16)}"
                        storagePath = resolvedPath
                        thumbPath = reusedSource?.thumbnailStoragePath
                        driveFileId = reusedSource?.driveFileId
                        sha256Hex = reusedSource?.sha256Hash
                    }
                } else if (storagePath.isNullOrBlank()) {
                    Log.w(TAG, "Warehouse allocation ${loc.id} is missing evidence photo path")
                    anyUploadFailed = true
                }

                if (anyUploadFailed) break

                val finalPhotoId = photoId
                val finalStoragePath = storagePath
                val finalThumbPath = thumbPath
                val finalDriveFileId = driveFileId ?: finalStoragePath
                    ?.removePrefix("drive://")
                    ?.substringBefore("/")
                    ?.takeIf { it.startsWith("drv_") }
                resolvedAllocations.add(
                    WarehouseStorageAllocation(
                        warehouseId = loc.id,
                        warehouseName = loc.displayName,
                        quantity = alloc.quantity.toLong(),
                        boxOrLotId = alloc.boxOrLotId.ifBlank { boxOrLotId }.trim().ifBlank { null },
                        evidencePhotoId = finalPhotoId,
                        evidenceStoragePath = finalStoragePath,
                        evidenceThumbnailUri = finalThumbPath,
                    ),
                )
                if (finalPhotoId != null && finalStoragePath != null) {
                    evidenceRecords.add(
                        EvidencePhotoRecord(
                            photoId = finalPhotoId,
                            invoiceId = invoiceId,
                            itemId = itemId,
                            movementId = stableOperationId,
                            productCode = productCode,
                            warehouseId = loc.id,
                            boxOrLotId = alloc.boxOrLotId.ifBlank { boxOrLotId }.trim().ifBlank { null },
                            storedQuantity = alloc.quantity.toLong(),
                            employeeUid = actor.userId,
                            employeeName = actor.displayName,
                            storagePath = finalStoragePath,
                            thumbnailStoragePath = finalThumbPath,
                            compressedBytes = alloc.compressedBytes,
                            legibilityExceptionUsed = alloc.legibilityExceptionUsed,
                            reusedFromPhotoId = alloc.reusedFromPhotoId,
                            driveFileId = finalDriveFileId,
                            sha256Hash = sha256Hex,
                            status = "CONFIRMED",
                        ),
                    )
                }
            }

            if (anyUploadFailed) {
                if (missingLocalFileWarehouse == null && durablePreQueueOk) {
                    preferencesStore.clearCountDraft(invoiceId, itemId, activeUid, activeOrg)
                    OfflineSyncWorker.schedule(context, immediate = false)
                    lockRenewalJob?.cancel()
                    lockRenewalJob = null
                    _activeLockState.value = ActiveCountLockState()
                    showMessage("Conexión limitada al subir foto: guardado en cola offline para enviarse automáticamente.")
                    onConfirmed()
                    return@launch
                }
                if (missingLocalFileWarehouse != null) {
                    withContext(Dispatchers.IO) {
                        localCache?.markPendingSyncSuccess(cleanOpPrefix)
                        preQueuedPhotoOpIds.forEach { localCache?.markPendingSyncSuccess(it) }
                    }
                }
                preferencesStore.saveCountDraft(
                    LocalCountDraft(
                        invoiceId = invoiceId,
                        itemId = itemId,
                        operationId = stableOperationId,
                        productCode = productCode,
                        receivedQuantity = receivedQuantity,
                        shelfQuantity = shelfQuantity,
                        boxOrLotId = boxOrLotId,
                        observations = observations,
                        allocations = updatedDraftAllocs,
                        pendingUpload = true,
                        markComplete = markComplete,
                        savedAtEpochMs = System.currentTimeMillis(),
                        ownerUid = activeUid,
                        organizationId = activeOrg,
                    ),
                )
                _activeLockState.value = _activeLockState.value.copy(isSubmitting = false)
                showMessage(
                    if (missingLocalFileWarehouse != null) {
                        "Falta la fotografía local de $missingLocalFileWarehouse; vuelve a capturarla antes de sincronizar."
                    } else {
                        "Error al subir evidencia; borrador guardado en espera de reintento."
                    },
                )
                return@launch
            }

            receptionRepository.submitReceptionMovement(
                actor = actor,
                invoiceId = invoiceId,
                itemId = itemId,
                operationId = stableOperationId,
                receivedQuantity = receivedQuantity,
                shelfQuantity = shelfQuantity,
                allocations = resolvedAllocations,
                zeroConfirmed = zeroConfirmed,
                observations = observations,
                boxOrLotId = boxOrLotId,
                evidencePhotos = evidenceRecords,
                sessionId = activeSessionId,
                markComplete = markComplete,
            ).fold(
                onSuccess = {
                    withContext(Dispatchers.IO) {
                        localCache?.markPendingSyncSuccess(cleanOpPrefix)
                        preQueuedPhotoOpIds.forEach { localCache?.markPendingSyncSuccess(it) }
                    }
                    lockRenewalJob?.cancel()
                    lockRenewalJob = null
                    preferencesStore.recordRecentWarehouses(resolvedAllocations.map { it.warehouseId })
                    preferencesStore.clearCountDraft(invoiceId, itemId, activeUid, activeOrg)
                    uploadedTempFilesToCleanup.forEach { EvidencePhotoManager.cleanupLocalPath(it) }
                    _activeLockState.value = ActiveCountLockState()
                    showMessage(
                        if (markComplete && !zeroConfirmed) {
                            "Conteo guardado con faltante definitivo."
                        } else {
                            "Movimiento confirmado y sincronizado."
                        },
                    )
                    onConfirmed()
                },
                onFailure = { error ->
                    if (error is PendingSyncQueuedException || FirestoreQuotaGuard.isTransientFirestoreError(error)) {
                        OfflineSyncWorker.schedule(context, immediate = false)
                        lockRenewalJob?.cancel()
                        lockRenewalJob = null
                        preferencesStore.recordRecentWarehouses(resolvedAllocations.map { it.warehouseId })
                        preferencesStore.clearCountDraft(invoiceId, itemId, activeUid, activeOrg)
                        uploadedTempFilesToCleanup.forEach { EvidencePhotoManager.cleanupLocalPath(it) }
                        _activeLockState.value = ActiveCountLockState()
                        showMessage("Guardado en este equipo; se enviará automáticamente al volver la conexión.")
                        onConfirmed()
                    } else {
                        withContext(Dispatchers.IO) {
                            localCache?.markPendingSyncSuccess(cleanOpPrefix)
                            preQueuedPhotoOpIds.forEach { localCache?.markPendingSyncSuccess(it) }
                        }
                        _activeLockState.value = _activeLockState.value.copy(isSubmitting = false)
                        showMessage(toUserFacingErrorMessage(error, "No se pudo confirmar el movimiento."))
                    }
                },
            )
        }
    }

    fun confirmDefinitiveShortage(
        invoiceId: String,
        itemId: String,
        reason: String,
        onCompleted: () -> Unit = {},
    ) {
        val actor = currentAccount.value ?: return
        val cleanReason = reason.trim()
        if (cleanReason.length < 4) {
            showMessage("Indica un motivo de faltante definitivo (mínimo 4 caracteres).")
            return
        }
        if (isPreviewMode) {
            val items = previewItemsByInvoice.value[invoiceId].orEmpty()
            val item = items.firstOrNull { it.id == itemId } ?: return
            val opId = "short_${itemId}_${UUID.randomUUID().toString().replace("-", "").take(10)}"
            val existingMoves = previewMovementsByInvoice.value[invoiceId].orEmpty()
            val moveObj = ReceptionMovement(
                id = opId,
                operationId = opId,
                invoiceId = invoiceId,
                itemId = itemId,
                providerCode = item.productCode,
                invoiceDescription = item.description,
                expectedInvoiceQuantity = item.expectedQuantity,
                receivedQuantity = 0L,
                shelfQuantity = 0L,
                warehouseQuantity = 0L,
                employeeUid = actor.userId,
                employeeName = actor.displayName,
                observations = cleanReason,
                recordType = "DEFINITIVE_SHORTAGE_CONFIRMATION",
            )
            val combinedMoves = existingMoves + moveObj
            previewMovementsByInvoice.value = previewMovementsByInvoice.value + (invoiceId to combinedMoves)
            val agg = ReceptionCalculator.aggregateItemMovements(item, combinedMoves, invoiceIsClosed = false)
            val updatedItems = items.map {
                if (it.id == itemId) {
                    it.copy(
                        status = agg.status.name,
                        receivedQuantity = agg.totalReceived,
                        shelfQuantity = agg.totalShelf,
                        warehouseQuantity = agg.totalWarehouse,
                        difference = agg.difference,
                        movementCount = agg.movementCount.toLong(),
                        observations = cleanReason,
                    )
                } else it
            }
            previewItemsByInvoice.value = previewItemsByInvoice.value + (invoiceId to updatedItems)
            recalculatePreviewInvoice(invoiceId, updatedItems, combinedMoves)
            _activeLockState.value = ActiveCountLockState()
            showMessage("Faltante definitivo registrado.")
            onCompleted()
            return
        }
        viewModelScope.launch {
            val activeSession = ensureSessionId()
            receptionRepository.finalizeItemShortage(
                actor = actor,
                invoiceId = invoiceId,
                itemId = itemId,
                reason = cleanReason,
                sessionId = activeSession,
            ).fold(
                onSuccess = {
                    lockRenewalJob?.cancel()
                    lockRenewalJob = null
                    _activeLockState.value = ActiveCountLockState()
                    showMessage("Faltante definitivo confirmado sin duplicar conteos.")
                    onCompleted()
                },
                onFailure = { error ->
                    if (error is PendingSyncQueuedException) {
                        lockRenewalJob?.cancel()
                        lockRenewalJob = null
                        _activeLockState.value = ActiveCountLockState()
                        showMessage("Faltante definitivo en cola offline; se sincronizará al volver la conexión.")
                        onCompleted()
                    } else {
                        showMessage(toUserFacingErrorMessage(error, "No se pudo confirmar el faltante definitivo."))
                    }
                },
            )
        }
    }

    fun retryPendingDraftUpload(context: Context, draft: LocalCountDraft) {
        submitMovementWithEvidence(
            context = context,
            invoiceId = draft.invoiceId,
            itemId = draft.itemId,
            productCode = draft.productCode,
            receivedQuantity = draft.receivedQuantity,
            shelfQuantity = draft.shelfQuantity,
            allocations = draft.allocations,
            zeroConfirmed = draft.receivedQuantity == 0,
            observations = draft.observations,
            boxOrLotId = draft.boxOrLotId,
            operationIdOverride = draft.operationId,
            markComplete = draft.markComplete,
            onConfirmed = {},
        )
    }

    fun discardLocalDraft(invoiceId: String, itemId: String, draft: LocalCountDraft?) {
        val actor = currentAccount.value
        val activeUid = draft?.ownerUid?.takeIf { it.isNotBlank() } ?: actor?.userId ?: currentUserId
        val activeOrg = draft?.organizationId?.takeIf { it.isNotBlank() } ?: actor?.organizationId ?: MATHERRAM_ORG_ID
        viewModelScope.launch {
            draft?.allocations?.forEach { alloc ->
                EvidencePhotoManager.cleanupLocalPath(alloc.compressedPhotoPath)
                EvidencePhotoManager.cleanupLocalPath(alloc.localRawPhotoPath)
            }
            preferencesStore.clearCountDraft(invoiceId, itemId, activeUid, activeOrg)
        }
    }

    // --- PARTICIPANT LIFECYCLE (§33) ---

    fun finishMyParticipation(invoiceId: String) {
        val actor = currentAccount.value ?: return
        if (isPreviewMode) {
            showMessage("Tu participación en esta recepción quedó finalizada.")
            return
        }
        if (!isOnline.value) {
            showMessage("Se requiere conexión con el servidor para finalizar tu participación.")
            return
        }
        val activeUid = actor.userId.ifBlank { currentUserId }
        val activeOrg = actor.organizationId.ifBlank { MATHERRAM_ORG_ID }
        val invoiceDrafts = pendingDrafts.value.filter { it.invoiceId == invoiceId }
        val pendingUploads = invoiceDrafts.count { it.pendingUpload }
        viewModelScope.launch {
            val pendingQueueCount = withContext(Dispatchers.IO) {
                localCache?.getPendingSyncCountForInvoice(invoiceId, activeUid, activeOrg) ?: 0
            }
            operationsRepository.finishMyParticipation(
                actor = actor,
                invoiceId = invoiceId,
                pendingLocalDraftCountForInvoice = invoiceDrafts.size,
                pendingUploadCountForInvoice = pendingUploads,
                pendingOfflineSyncCountForInvoice = pendingQueueCount,
            ).fold(
                onSuccess = { showMessage("Participación finalizada y registrada.") },
                onFailure = { showMessage(toUserFacingErrorMessage(it, "No se pudo finalizar tu participación.")) },
            )
        }
    }

    fun reactivateMyParticipation(invoiceId: String) {
        val actor = currentAccount.value ?: return
        if (isPreviewMode || !isOnline.value) return
        viewModelScope.launch {
            operationsRepository.reactivateMyParticipation(actor, invoiceId).fold(
                onSuccess = { showMessage("Te reincorporaste a la recepción.") },
                onFailure = { showMessage(toUserFacingErrorMessage(it, "No se pudo reactivar tu participación.")) },
            )
        }
    }

    fun resolveParticipantBySupervisor(invoiceId: String, targetUid: String, note: String) {
        val actor = currentAccount.value ?: return
        if (isPreviewMode || !isOnline.value) return
        viewModelScope.launch {
            operationsRepository.resolveParticipantBySupervisor(actor, invoiceId, targetUid, note).fold(
                onSuccess = { showMessage("Participación cerrada administrativamente.") },
                onFailure = { showMessage(toUserFacingErrorMessage(it, "No se pudo cerrar la participación.")) },
            )
        }
    }

    // --- BARCODE RESOLUTION & CATALOG EQUIVALENCES ---

    suspend fun resolveBarcodeForActiveInvoice(scannedCode: String): InvoiceItem? {
        val clean = scannedCode.trim()
        val norm = CodeInterpreter.normalize(clean)
        val items = (activeInvoiceItems.value as? UiState.Success)?.data.orEmpty()
        items.firstOrNull { item ->
            CodeInterpreter.normalize(item.productCode) == norm ||
                item.alternativeCodes.any { CodeInterpreter.normalize(it) == norm } ||
                CodeInterpreter.normalize(item.catalogCode1.orEmpty()) == norm ||
                CodeInterpreter.normalize(item.catalogCode2.orEmpty()) == norm
        }?.let { return it }

        // Búsqueda 100% local en SQLite (0 lecturas en Firestore durante el escaneo en bodega)
        val localMapping = if (!isPreviewMode) {
            withContext(Dispatchers.IO) { catalogRepository.findCachedBarcodeMapping(clean) }
                .also { FirestoreDiagnostics.recordLocalBarcodeScan() }
        } else {
            null
        }
        val mapping = localMapping ?: barcodeMappings.value.firstOrNull { CodeInterpreter.normalize(it.barcode) == norm }
        if (mapping != null) {
            val mapNorm = CodeInterpreter.normalize(mapping.internalCode)
            items.firstOrNull {
                CodeInterpreter.normalize(it.productCode) == mapNorm ||
                    it.internalProductId == mapping.internalProductId
            }?.let { return it }
        }
        return null
    }

    fun saveBarcodeEquivalence(
        barcode: String,
        barcodeFormat: String?,
        internalCode: String,
        productDescription: String,
        supplierName: String?,
        unitOfMeasure: String?,
        presentation: String?,
        onSaved: () -> Unit = {},
    ) {
        val actor = currentAccount.value ?: return
        if (isPreviewMode) {
            val nowTs = Timestamp(Date())
            val newMap = BarcodeMapping(
                id = "bc_prev_${barcode.trim()}",
                barcode = barcode.trim(),
                barcodeFormat = barcodeFormat,
                internalCode = internalCode.trim(),
                productDescription = productDescription.trim(),
                supplierName = supplierName,
                unitOfMeasure = unitOfMeasure,
                presentation = presentation,
                verifiedByUid = actor.userId,
                verifiedByName = actor.displayName,
                createdAt = nowTs,
                updatedAt = nowTs,
            )
            previewMappings.value = listOf(newMap) + previewMappings.value.filterNot { it.barcode == barcode.trim() }
            showMessage("Equivalencia guardada.")
            onSaved()
            return
        }
        if (!isOnline.value) {
            showMessage("Se requiere conexión con el servidor para registrar equivalencias.")
            return
        }
        viewModelScope.launch {
            operationsRepository.saveBarcodeMapping(
                actor = actor,
                barcode = barcode,
                barcodeFormat = barcodeFormat,
                internalCode = internalCode,
                productDescription = productDescription,
                supplierName = supplierName,
                unitOfMeasure = unitOfMeasure,
                presentation = presentation,
            ).fold(
                onSuccess = {
                    if (barcodeMappingsLoadedOnce) {
                        loadBarcodeMappingsPage(reset = true)
                    }
                    showMessage("Equivalencia verificada y guardada en catálogo.")
                    onSaved()
                },
                onFailure = { showMessage(toUserFacingErrorMessage(it, "No se pudo guardar la equivalencia.")) },
            )
        }
    }

    fun reportUnbilledMerchandise(
        invoice: Invoice,
        code: String,
        description: String,
        quantity: Int,
        observations: String,
        onReported: () -> Unit = {},
    ) {
        val actor = currentAccount.value ?: return
        if (isPreviewMode) {
            val nowTs = Timestamp(Date())
            previewIncidents.value = listOf(
                Incident(
                    id = "inc_prev_${UUID.randomUUID().toString().replace("-", "").take(6)}",
                    invoiceId = invoice.id,
                    invoiceFolio = invoice.folio,
                    productCode = code.trim(),
                    productDescription = description.trim(),
                    incidentType = IncidentType.UNBILLED_MERCHANDISE.name,
                    category = "SUPPLIER_VARIANCE",
                    status = IncidentStatus.OPEN.name,
                    expectedQuantity = 0L,
                    reportedQuantity = quantity.toLong(),
                    reason = observations.ifBlank { "Mercancía física no facturada." },
                    reportedByUid = actor.userId,
                    reportedByName = actor.displayName,
                    createdAt = nowTs,
                    updatedAt = nowTs,
                ),
            ) + previewIncidents.value
            showMessage("Incidencia registrada.")
            onReported()
            return
        }
        if (!isOnline.value) {
            showMessage("Se requiere conexión con el servidor para reportar mercancía no facturada.")
            return
        }
        viewModelScope.launch {
            operationsRepository.reportUnbilledMerchandise(
                actor = actor,
                invoiceId = invoice.id,
                invoiceFolio = invoice.folio,
                barcodeOrCode = code,
                description = description,
                foundQuantity = quantity,
                observations = observations,
            ).fold(
                onSuccess = {
                    if (incidentsPageLoadedOnce) loadIncidentsPage(reset = true) else loadOpenIncidentsSummaryIfNeeded(force = true)
                    showMessage("Incidencia de mercancía no facturada registrada.")
                    onReported()
                },
                onFailure = { showMessage(toUserFacingErrorMessage(it, "No se pudo registrar la incidencia.")) },
            )
        }
    }

    // --- CORRECTIONS, CLOSURE, REOPEN & EXPORTS ---

    fun requestCorrection(
        invoice: Invoice,
        item: InvoiceItem,
        proposedReceived: Int,
        proposedShelf: Int,
        reason: String,
        movementId: String? = null,
        onSubmitted: () -> Unit = {},
    ) {
        val actor = currentAccount.value ?: return
        if (isPreviewMode) {
            val nowTs = Timestamp(Date())
            previewIncidents.value = listOf(
                Incident(
                    id = "cor_prev_${UUID.randomUUID().toString().replace("-", "").take(6)}",
                    invoiceId = invoice.id,
                    invoiceFolio = invoice.folio,
                    itemId = item.id,
                    movementId = movementId,
                    productCode = item.productCode,
                    productDescription = item.description,
                    incidentType = IncidentType.CORRECTION_REQUEST.name,
                    category = "CAPTURE_ERROR",
                    status = IncidentStatus.OPEN.name,
                    expectedQuantity = item.expectedQuantity,
                    reportedQuantity = item.receivedQuantity,
                    proposedReceivedQuantity = proposedReceived.toLong(),
                    proposedShelfQuantity = proposedShelf.toLong(),
                    proposedWarehouseQuantity = (proposedReceived - proposedShelf).toLong(),
                    reason = reason.trim(),
                    reportedByUid = actor.userId,
                    reportedByName = actor.displayName,
                    createdAt = nowTs,
                    updatedAt = nowTs,
                ),
            ) + previewIncidents.value
            showMessage("Solicitud de corrección enviada.")
            onSubmitted()
            return
        }
        if (!isOnline.value) {
            showMessage("Se requiere conexión con el servidor para solicitar una corrección.")
            return
        }
        viewModelScope.launch {
            operationsRepository.requestCountCorrection(
                actor = actor,
                invoice = invoice,
                item = item,
                proposedReceived = proposedReceived,
                proposedShelf = proposedShelf,
                reason = reason,
                movementId = movementId,
            ).fold(
                onSuccess = {
                    if (incidentsPageLoadedOnce) loadIncidentsPage(reset = true) else loadOpenIncidentsSummaryIfNeeded(force = true)
                    showMessage("Solicitud de corrección enviada a supervisión.")
                    onSubmitted()
                },
                onFailure = { showMessage(toUserFacingErrorMessage(it, "No se pudo enviar la solicitud.")) },
            )
        }
    }

    fun approveCorrection(
        incident: Incident,
        note: String,
        proposedAllocations: List<WarehouseStorageAllocation> = emptyList(),
        evidencePhotos: List<EvidencePhotoRecord> = emptyList(),
    ) {
        val actor = currentAccount.value ?: return
        if (isPreviewMode) {
            val itemId = incident.itemId ?: return
            val newRec = (incident.proposedReceivedQuantity ?: 0L).toInt()
            val newShelf = (incident.proposedShelfQuantity ?: 0L).toInt()
            val newWarehouse = (newRec - newShelf).coerceAtLeast(0)
            val items = previewItemsByInvoice.value[incident.invoiceId].orEmpty().map {
                if (it.id == itemId) {
                    val diff = newRec - it.expectedQuantity.toInt()
                    it.copy(
                        status = if (diff == 0) ItemCountStatus.EXACT.name else ItemCountStatus.DISCREPANCY.name,
                        receivedQuantity = newRec.toLong(),
                        shelfQuantity = newShelf.toLong(),
                        warehouseQuantity = newWarehouse.toLong(),
                        difference = diff.toLong(),
                        observations = "Corrección autorizada: ${incident.reason}",
                    )
                } else it
            }
            previewItemsByInvoice.value = previewItemsByInvoice.value + (incident.invoiceId to items)
            recalculatePreviewInvoice(incident.invoiceId, items, previewMovementsByInvoice.value[incident.invoiceId].orEmpty())
            previewIncidents.value = previewIncidents.value.map {
                if (it.id == incident.id) {
                    it.copy(
                        status = IncidentStatus.APPROVED.name,
                        resolvedByUid = actor.userId,
                        resolvedByName = actor.displayName,
                        resolutionNote = note.ifBlank { "Autorizada." },
                    )
                } else it
            }
            showMessage("Corrección autorizada.")
            return
        }
        if (!isOnline.value) {
            showMessage("Se requiere conexión con el servidor para autorizar correcciones.")
            return
        }
        viewModelScope.launch {
            operationsRepository.approveCorrectionRequest(
                actor = actor,
                incident = incident,
                resolutionNote = note,
                proposedAllocations = proposedAllocations,
                evidencePhotos = evidencePhotos,
            ).fold(
                onSuccess = {
                    _incidents.value = _incidents.value.map {
                        if (it.id == incident.id) {
                            it.copy(
                                status = IncidentStatus.APPROVED.name,
                                resolvedByUid = actor.userId,
                                resolvedByName = actor.displayName,
                                resolutionNote = note.ifBlank { "Autorizada." },
                            )
                        } else it
                    }
                    showMessage("Corrección autorizada; historial conservado e indicadores actualizados.")
                },
                onFailure = { showMessage(toUserFacingErrorMessage(it, "No se pudo autorizar la corrección.")) },
            )
        }
    }

    fun resolveIncident(incidentId: String, status: IncidentStatus, note: String) {
        val actor = currentAccount.value ?: return
        if (isPreviewMode) {
            previewIncidents.value = previewIncidents.value.map {
                if (it.id == incidentId) {
                    it.copy(
                        status = status.name,
                        resolvedByUid = actor.userId,
                        resolvedByName = actor.displayName,
                        resolutionNote = note,
                    )
                } else it
            }
            showMessage("Incidencia actualizada.")
            return
        }
        if (!isOnline.value) {
            showMessage("Se requiere conexión con el servidor para actualizar incidencias.")
            return
        }
        viewModelScope.launch {
            operationsRepository.resolveOrRejectIncident(actor, incidentId, status, note).fold(
                onSuccess = {
                    _incidents.value = _incidents.value.map {
                        if (it.id == incidentId) {
                            it.copy(
                                status = status.name,
                                resolvedByUid = actor.userId,
                                resolvedByName = actor.displayName,
                                resolutionNote = note,
                            )
                        } else it
                    }
                    showMessage("Incidencia marcada como ${status.labelEs.lowercase()}.")
                },
                onFailure = { showMessage(toUserFacingErrorMessage(it, "No se pudo actualizar la incidencia.")) },
            )
        }
    }

    fun closeReception(invoiceId: String, notes: String, onClosed: () -> Unit = {}) {
        val actor = currentAccount.value ?: return
        if (isPreviewMode) {
            val inv = previewInvoices.value.firstOrNull { it.id == invoiceId } ?: return
            val target = if (inv.discrepancyCodes == 0L) InvoiceStatus.CLOSED_CLEAN else InvoiceStatus.CLOSED_WITH_INCIDENTS
            previewInvoices.value = previewInvoices.value.map {
                if (it.id == invoiceId) {
                    it.copy(
                        status = target.name,
                        closedAt = Timestamp(Date()),
                        closedByUid = actor.userId,
                        closedByName = actor.displayName,
                        closureNotes = notes.ifBlank { "Cierre completado." },
                    )
                } else it
            }
            showMessage("Recepción finalizada: ${target.labelEs}.")
            onClosed()
            return
        }
        if (!isOnline.value) {
            showMessage("Se requiere conexión con el servidor para cerrar la recepción.")
            return
        }
        val invoiceDrafts = pendingDrafts.value.filter { it.invoiceId == invoiceId }
        val pendingUploads = invoiceDrafts.count { it.pendingUpload }
        viewModelScope.launch {
            val pendingQueueCount = withContext(Dispatchers.IO) {
                localCache?.getPendingSyncCountForInvoice(invoiceId) ?: 0
            }
            operationsRepository.closeReception(
                actor = actor,
                invoiceId = invoiceId,
                closureNotes = notes,
                pendingUploadCountForInvoice = pendingUploads,
                localDraftCountForInvoice = invoiceDrafts.size,
                pendingOfflineSyncCountForInvoice = pendingQueueCount,
            ).fold(
                onSuccess = { finalStatus ->
                    _blockingDeviceHeartbeats.value = emptyList()
                    showMessage("Recepción finalizada: ${finalStatus.labelEs}.")
                    onClosed()
                },
                onFailure = { err ->
                    refreshBlockingDeviceHeartbeats(invoiceId)
                    showMessage(toUserFacingErrorMessage(err, "No se pudo cerrar la recepción."))
                },
            )
        }
    }

    fun reopenReception(invoice: Invoice, reason: String) {
        val actor = currentAccount.value ?: return
        if (isPreviewMode) {
            previewInvoices.value = previewInvoices.value.map {
                if (it.id == invoice.id) {
                    it.copy(
                        status = InvoiceStatus.IN_PROGRESS.name,
                        reopenCount = it.reopenCount + 1L,
                        closureNotes = "Reabierta: $reason",
                    )
                } else it
            }
            showMessage("Recepción reabierta.")
            return
        }
        if (!isOnline.value) {
            showMessage("Se requiere conexión con el servidor para reabrir la recepción.")
            return
        }
        viewModelScope.launch {
            operationsRepository.reopenClosedReception(actor, invoice, reason).fold(
                onSuccess = { showMessage("Recepción reabierta bajo registro de auditoría.") },
                onFailure = { showMessage(toUserFacingErrorMessage(it, "No se pudo reabrir la recepción.")) },
            )
        }
    }

    fun cancelInvoice(invoiceId: String, reason: String) {
        val actor = currentAccount.value ?: return
        if (isPreviewMode) {
            previewInvoices.value = previewInvoices.value.map {
                if (it.id == invoiceId) {
                    it.copy(
                        status = InvoiceStatus.CANCELLED.name,
                        closedAt = Timestamp(Date()),
                        closedByUid = actor.userId,
                        closedByName = actor.displayName,
                        closureNotes = reason,
                    )
                } else it
            }
            showMessage("Factura cancelada.")
            return
        }
        if (!isOnline.value) {
            showMessage("Se requiere conexión con el servidor para cancelar la factura.")
            return
        }
        viewModelScope.launch {
            operationsRepository.cancelInvoice(actor, invoiceId, reason).fold(
                onSuccess = { showMessage("Factura marcada como cancelada.") },
                onFailure = { showMessage(toUserFacingErrorMessage(it, "No se pudo cancelar la factura.")) },
            )
        }
    }

    fun deleteUnstartedInvoice(
        invoiceId: String,
        reason: String,
        folioHint: String = "",
        onResult: (Boolean) -> Unit = {},
    ) {
        val actor = currentAccount.value ?: run {
            onResult(false)
            return
        }
        if (!actor.roleEnum.canDeleteUnstartedInvoices()) {
            showMessage("Solo Supervisor o Administrador pueden eliminar facturas sin recepción iniciada.")
            onResult(false)
            return
        }
        if (isPreviewMode) {
            previewInvoices.value = previewInvoices.value.filter { it.id != invoiceId }
            showMessage("Factura eliminada.")
            if (_activeInvoiceId.value == invoiceId) _activeInvoiceId.value = null
            onResult(true)
            return
        }
        if (invoiceId in _deletingInvoiceIds.value) {
            showMessage("Ya hay una eliminación en curso para esta factura.")
            onResult(false)
            return
        }
        viewModelScope.launch {
            val alreadyQueued = withContext(Dispatchers.IO) { localCache?.isDeletionQueuedForInvoice(invoiceId) == true }
            if (alreadyQueued) {
                showMessage("Esta factura ya está en cola para eliminarse automáticamente.")
                onResult(false)
                return@launch
            }
            _deletingInvoiceIds.value = _deletingInvoiceIds.value + invoiceId
            try {
                operationsRepository.deleteUnstartedInvoice(
                    actor = actor,
                    invoiceId = invoiceId,
                    reason = reason,
                    folioHint = folioHint,
                ).fold(
                    onSuccess = { res ->
                        val folioLabel = res.folio.ifBlank { folioHint.ifBlank { "seleccionada" } }
                        if (res.queuedOffline) {
                            _lastDeletionError.value = res.driveErrors.firstOrNull()
                            _lastDeletionSummary.value = DeletionFeedbackSummary(
                                folio = folioLabel,
                                driveFilesDeleted = 0,
                                pendingQueueCount = 1,
                                physicalDeletionComplete = false,
                                queuedOffline = true,
                                warningMessage = res.driveErrors.firstOrNull()
                                    ?: "En cola local para eliminarse al recuperar red.",
                            )
                            showMessage("Factura $folioLabel en cola para eliminarse al recuperar conexión.")
                            onResult(true)
                        } else {
                            if (_activeInvoiceId.value == invoiceId) _activeInvoiceId.value = null
                            val firstErr = (res.driveErrors + res.folderErrors).firstOrNull()
                            val hasUnlinked = res.unlinkedDocuments.isNotEmpty()
                            val pendingFolders = maxOf(res.pendingFolderDeletions, res.pendingFolderQueueCount)
                            val complete = res.physicalDeletionComplete && !hasUnlinked && res.pendingQueueCount == 0 && res.driveErrors.isEmpty()
                            val warnMsg = when {
                                hasUnlinked -> "Sin vínculo real en Drive: ${res.unlinkedDocuments.joinToString("; ")}"
                                firstErr != null -> firstErr
                                else -> null
                            }
                            _lastDeletionError.value = warnMsg
                            _lastDeletionSummary.value = DeletionFeedbackSummary(
                                folio = folioLabel,
                                driveFilesDeleted = res.driveFilesDeleted,
                                pendingQueueCount = res.pendingQueueCount,
                                expectedDocumentsCount = res.expectedDocumentsCount,
                                linkedDriveFilesFound = res.linkedDriveFilesFound,
                                unlinkedDocuments = res.unlinkedDocuments,
                                physicalDeletionComplete = complete,
                                warningMessage = warnMsg,
                                foldersDeleted = res.foldersDeleted,
                                pendingFolderQueueCount = pendingFolders,
                                foldersPendingReview = res.foldersPendingReview,
                                deletedFolderNames = res.deletedFolderItems.map { it.name }.filter { it.isNotBlank() },
                                manualReviewFolders = res.manualReviewFolderItems,
                            )
                            val msg = buildString {
                                append("Factura $folioLabel eliminada · ${res.driveFilesDeleted} archivo(s) borrado(s)")
                                if (res.pendingQueueCount > 0) append(" · ${res.pendingQueueCount} pendiente(s)")
                                if (res.foldersDeleted > 0) append(" · ${res.foldersDeleted} carpeta(s) eliminada(s)")
                                if (pendingFolders > 0) append(" · $pendingFolders carpeta(s) pendiente(s)")
                                if (res.foldersPendingReview > 0) append(" · ${res.foldersPendingReview} en revisión")
                                if (hasUnlinked) {
                                    append(" · ${res.unlinkedDocuments.size} documento(s) sin enlace")
                                }
                            }
                            showMessage(msg)
                            refreshPendingServerDriveDeletions()
                            loadSystemHealthMetrics(force = true)
                            onResult(true)
                        }
                    },
                    onFailure = { err ->
                        val msg = toUserFacingErrorMessage(err, "No se pudo eliminar la factura.")
                        _lastDeletionError.value = msg
                        showMessage(msg)
                        onResult(false)
                    },
                )
            } finally {
                _deletingInvoiceIds.value = _deletingInvoiceIds.value - invoiceId
            }
        }
    }

    fun deleteReceptionWithFiles(
        invoice: Invoice,
        reason: String,
        onResult: (Boolean) -> Unit = {},
    ) {
        val actor = currentAccount.value ?: run {
            onResult(false)
            return
        }
        if (!actor.roleEnum.canDeleteStartedOrClosedReceptions()) {
            showMessage("Solo el Administrador puede eliminar recepciones iniciadas o cerradas.")
            onResult(false)
            return
        }
        if (isPreviewMode) {
            previewInvoices.value = previewInvoices.value.filter { it.id != invoice.id }
            if (_activeInvoiceId.value == invoice.id) _activeInvoiceId.value = null
            showMessage("Recepción ${invoice.folio} eliminada.")
            onResult(true)
            return
        }
        if (invoice.id in _deletingInvoiceIds.value) {
            showMessage("Ya hay una eliminación en curso para ${invoice.folio}.")
            onResult(false)
            return
        }
        viewModelScope.launch {
            val alreadyQueued = withContext(Dispatchers.IO) { localCache?.isDeletionQueuedForInvoice(invoice.id) == true }
            if (alreadyQueued) {
                showMessage("La recepción ${invoice.folio} ya está programada para eliminarse.")
                onResult(false)
                return@launch
            }
            _deletingInvoiceIds.value = _deletingInvoiceIds.value + invoice.id
            try {
                operationsRepository.deleteReceptionWithFiles(
                    actor = actor,
                    invoiceId = invoice.id,
                    reason = reason,
                    folioHint = invoice.folio,
                ).fold(
                    onSuccess = { res ->
                        val folioLabel = res.folio.ifBlank { invoice.folio }
                        if (res.queuedOffline) {
                            _lastDeletionError.value = res.driveErrors.firstOrNull()
                            _lastDeletionSummary.value = DeletionFeedbackSummary(
                                folio = folioLabel,
                                driveFilesDeleted = 0,
                                pendingQueueCount = 1,
                                physicalDeletionComplete = false,
                                queuedOffline = true,
                                warningMessage = res.driveErrors.firstOrNull()
                                    ?: "Se guardó en este equipo para eliminarse al recuperar conexión.",
                            )
                            showMessage("La eliminación de $folioLabel se guardó en este equipo y se completará al volver la conexión.")
                            onResult(true)
                        } else {
                            if (_activeInvoiceId.value == invoice.id) {
                                _activeInvoiceId.value = null
                            }
                            val firstErr = (res.driveErrors + res.folderErrors).firstOrNull()
                            val hasUnlinked = res.unlinkedDocuments.isNotEmpty()
                            val pendingFolders = maxOf(res.pendingFolderDeletions, res.pendingFolderQueueCount)
                            val complete = res.physicalDeletionComplete && !hasUnlinked && res.pendingQueueCount == 0 && res.driveErrors.isEmpty()
                            val warnMsg = when {
                                hasUnlinked -> "Documentos sin enlace encontrado: ${res.unlinkedDocuments.joinToString("; ")}"
                                firstErr != null -> firstErr
                                else -> null
                            }
                            _lastDeletionError.value = warnMsg
                            _lastDeletionSummary.value = DeletionFeedbackSummary(
                                folio = folioLabel,
                                driveFilesDeleted = res.driveFilesDeleted,
                                pendingQueueCount = res.pendingQueueCount,
                                expectedDocumentsCount = res.expectedDocumentsCount,
                                linkedDriveFilesFound = res.linkedDriveFilesFound,
                                unlinkedDocuments = res.unlinkedDocuments,
                                physicalDeletionComplete = complete,
                                warningMessage = warnMsg,
                                foldersDeleted = res.foldersDeleted,
                                pendingFolderQueueCount = pendingFolders,
                                foldersPendingReview = res.foldersPendingReview,
                                deletedFolderNames = res.deletedFolderItems.map { it.name }.filter { it.isNotBlank() },
                                manualReviewFolders = res.manualReviewFolderItems,
                            )
                            val msg = buildString {
                                append("Recepción $folioLabel eliminada · ${res.driveFilesDeleted} archivo(s) borrado(s)")
                                if (res.pendingQueueCount > 0) append(" · ${res.pendingQueueCount} pendiente(s)")
                                if (res.foldersDeleted > 0) append(" · ${res.foldersDeleted} carpeta(s) eliminada(s)")
                                if (pendingFolders > 0) append(" · $pendingFolders carpeta(s) pendiente(s)")
                                if (res.foldersPendingReview > 0) append(" · ${res.foldersPendingReview} en revisión")
                                if (hasUnlinked) {
                                    append(" · ${res.unlinkedDocuments.size} documento(s) sin enlace")
                                }
                            }
                            showMessage(msg)
                            refreshPendingServerDriveDeletions()
                            loadSystemHealthMetrics(force = true)
                            onResult(true)
                        }
                    },
                    onFailure = { err ->
                        val msg = toUserFacingErrorMessage(err, "No se pudo eliminar la recepción.")
                        _lastDeletionError.value = msg
                        showMessage(msg)
                        onResult(false)
                    },
                )
            } finally {
                _deletingInvoiceIds.value = _deletingInvoiceIds.value - invoice.id
            }
        }
    }

    fun exportReceptionPdf(invoice: Invoice, items: List<InvoiceItem>, includeThumbnails: Boolean = false) {
        viewModelScope.launch {
            try {
                val relatedIncidents = incidents.value.filter { it.invoiceId == invoice.id }
                val moves = activeInvoiceMovements.value.filter { it.invoiceId == invoice.id }
                val photos = activeInvoiceEvidencePhotos.value.filter { it.invoiceId == invoice.id }
                val thumbs = if (includeThumbnails && photos.isNotEmpty() && isOnline.value && !isPreviewMode) {
                    val map = mutableMapOf<String, ByteArray>()
                    photos.take(24).forEach { p ->
                        val path = p.thumbnailStoragePath ?: p.storagePath
                        EvidencePhotoManager.fetchEvidenceBytes(
                            storagePath = path,
                            maxBytes = 256L * 1024L,
                            context = appContext,
                        ).onSuccess {
                            map[p.photoId] = it
                        }
                    }
                    map
                } else emptyMap()

                val file = withContext(Dispatchers.IO) {
                    reportExporter.generateReceptionPdf(
                        invoice = invoice,
                        items = items,
                        incidents = relatedIncidents,
                        movements = moves,
                        includeThumbnails = includeThumbnails,
                        evidencePhotos = photos,
                        evidenceThumbnails = thumbs,
                    )
                }
                reportExporter.shareFile(file, "application/pdf", "Exportar reporte PDF · ${invoice.folio}")
                showMessage(if (includeThumbnails) "Reporte PDF con miniaturas generado." else "Reporte PDF generado.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "PDF export failed", e)
                showMessage("No se pudo generar el reporte PDF.")
            }
        }
    }

    fun exportReceptionCsv(invoice: Invoice, items: List<InvoiceItem>) {
        viewModelScope.launch {
            try {
                val moves = activeInvoiceMovements.value.filter { it.invoiceId == invoice.id }
                val file = withContext(Dispatchers.IO) {
                    reportExporter.generateReceptionCsv(invoice, items, moves)
                }
                reportExporter.shareFile(file, "text/csv", "Exportar CSV Excel · ${invoice.folio}")
                showMessage("Archivo CSV generado.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "CSV export failed", e)
                showMessage("No se pudo generar el archivo CSV.")
            }
        }
    }

    fun exportConsolidatedCsv(filteredInvoices: List<Invoice>) {
        viewModelScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    reportExporter.generateConsolidatedCsv(filteredInvoices)
                }
                reportExporter.shareFile(file, "text/csv", "Exportar consolidado MATHERRAM")
                showMessage("Consolidado CSV generado (${filteredInvoices.size} recepciones).")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Consolidated CSV export failed", e)
                showMessage("No se pudo generar el archivo consolidado.")
            }
        }
    }

    // --- ADMIN TEAM, ACCESS REQUESTS & ACCOUNT SECURITY ---

    fun claimBootstrapForCurrentSession(
        username: String,
        displayName: String,
        onError: (String) -> Unit = {},
    ) {
        if (!isOnline.value && !isPreviewMode) {
            onError("Se requiere conexión con el servidor para inicializar el administrador.")
            return
        }
        viewModelScope.launch {
            userRepository.claimBootstrapForExistingUser(username, displayName).fold(
                onSuccess = { created ->
                    _staffAccess.value = StaffAccessResult.Authorized(created)
                    showMessage("Administrador @${created.username} inicializado correctamente.")
                },
                onFailure = { error ->
                    onError(toUserFacingErrorMessage(error, "No se pudo completar el alta de administrador."))
                },
            )
        }
    }

    fun approveAccessRequest(
        request: AccessRequest,
        assignedRole: UserRole = UserRole.EMPLOYEE,
        note: String = "",
        onResult: (Boolean, String?) -> Unit = { _, _ -> },
    ) {
        val actor = currentAccount.value ?: run {
            onResult(false, "No hay sesión activa.")
            return
        }
        if (!isOnline.value && !isPreviewMode) {
            val msg = "Se requiere conexión con el servidor para autorizar cuentas."
            showMessage(msg)
            onResult(false, msg)
            return
        }
        viewModelScope.launch {
            userRepository.approveAccessRequest(
                actor = actor,
                targetUserId = request.userId,
                targetUsername = request.username,
                targetDisplayName = request.displayName,
                assignedRole = assignedRole,
                note = note,
            ).fold(
                onSuccess = {
                    loadTeamManagementData(forceRefresh = true)
                    showMessage("Acceso autorizado para @${request.username} (${assignedRole.labelEs}).")
                    onResult(true, null)
                },
                onFailure = { err ->
                    val msg = toUserFacingErrorMessage(err, "No se pudo autorizar la solicitud.")
                    showMessage(msg)
                    onResult(false, msg)
                },
            )
        }
    }

    fun rejectAccessRequest(
        request: AccessRequest,
        reason: String,
        onResult: (Boolean, String?) -> Unit = { _, _ -> },
    ) {
        val actor = currentAccount.value ?: run {
            onResult(false, "No hay sesión activa.")
            return
        }
        if (!isOnline.value && !isPreviewMode) {
            val msg = "Se requiere conexión con el servidor para rechazar solicitudes."
            showMessage(msg)
            onResult(false, msg)
            return
        }
        viewModelScope.launch {
            userRepository.rejectAccessRequest(
                actor = actor,
                targetUserId = request.userId,
                targetUsername = request.username,
                targetDisplayName = request.displayName,
                reason = reason,
            ).fold(
                onSuccess = {
                    loadTeamManagementData(forceRefresh = true)
                    showMessage("Solicitud de @${request.username} rechazada.")
                    onResult(true, null)
                },
                onFailure = { err ->
                    val msg = toUserFacingErrorMessage(err, "No se pudo rechazar la solicitud.")
                    showMessage(msg)
                    onResult(false, msg)
                },
            )
        }
    }

    fun createEmployee(
        context: Context,
        username: String,
        displayName: String,
        role: UserRole,
        temporaryPassword: String,
        onResult: (Boolean, String?) -> Unit = { _, _ -> },
    ) {
        val actor = currentAccount.value ?: run {
            onResult(false, "No hay sesión activa.")
            return
        }
        if (!isOnline.value && !isPreviewMode) {
            val msg = "Se requiere conexión con el servidor para registrar empleados."
            showMessage(msg)
            onResult(false, msg)
            return
        }
        viewModelScope.launch {
            userRepository.createEmployeeAccount(
                context = context,
                actor = actor,
                username = username,
                displayName = displayName,
                role = role,
                temporaryPassword = temporaryPassword,
            ).fold(
                onSuccess = { created ->
                    _allUsers.value = listOf(created) + _allUsers.value.filterNot { it.userId == created.userId }
                    showMessage("Empleado @${created.username} creado con rol ${created.roleEnum.labelEs}.")
                    onResult(true, null)
                },
                onFailure = { error ->
                    val msg = toUserFacingErrorMessage(error, "No se pudo crear la cuenta del empleado.")
                    showMessage(msg)
                    onResult(false, msg)
                },
            )
        }
    }

    fun updateEmployee(
        targetUid: String,
        displayName: String,
        role: UserRole,
        active: Boolean,
        statusReason: String? = null,
        onResult: (Boolean, String?) -> Unit = { _, _ -> },
    ) {
        val actor = currentAccount.value ?: run {
            onResult(false, "No hay sesión activa.")
            return
        }
        if (!isOnline.value && !isPreviewMode) {
            val msg = "Se requiere conexión con el servidor para modificar permisos."
            showMessage(msg)
            onResult(false, msg)
            return
        }
        viewModelScope.launch {
            userRepository.updateEmployeeAccount(actor, targetUid, displayName, role, active, statusReason).fold(
                onSuccess = {
                    loadTeamManagementData(forceRefresh = true)
                    showMessage("Cuenta de empleado actualizada.")
                    onResult(true, null)
                },
                onFailure = { err ->
                    val msg = toUserFacingErrorMessage(err, "No se pudo actualizar la cuenta.")
                    showMessage(msg)
                    onResult(false, msg)
                },
            )
        }
    }

    fun deleteEmployee(
        targetUid: String,
        reason: String,
        onResult: (Boolean, String?) -> Unit = { _, _ -> },
    ) {
        val actor = currentAccount.value ?: run {
            onResult(false, "No hay sesión activa.")
            return
        }
        if (!isOnline.value && !isPreviewMode) {
            val msg = "Se requiere conexión con el servidor para eliminar usuarios."
            showMessage(msg)
            onResult(false, msg)
            return
        }
        if (isPreviewMode) {
            previewUsers.value = previewUsers.value.filterNot { it.userId == targetUid }
            showMessage("Usuario eliminado (vista previa).")
            onResult(true, null)
            return
        }
        viewModelScope.launch {
            userRepository.deleteEmployeeAccount(actor, targetUid, reason).fold(
                onSuccess = {
                    _allUsers.value = _allUsers.value.filterNot { it.uid == targetUid }
                    loadTeamManagementData(forceRefresh = true)
                    showMessage("Usuario eliminado definitivamente.")
                    onResult(true, null)
                },
                onFailure = { err ->
                    val msg = toUserFacingErrorMessage(err, "No se pudo eliminar el usuario.")
                    showMessage(msg)
                    onResult(false, msg)
                },
            )
        }
    }

    fun adminResetEmployeePassword(
        targetUid: String,
        newTemporaryPassword: String,
        onDone: (Boolean, String?) -> Unit = { _, _ -> },
    ) {
        val actor = currentAccount.value ?: run {
            onDone(false, "No hay sesión activa.")
            return
        }
        if (!isOnline.value) {
            val msg = "Se requiere conexión con el servidor para restablecer contraseñas."
            showMessage(msg)
            onDone(false, msg)
            return
        }
        viewModelScope.launch {
            userRepository.adminResetEmployeePassword(actor, targetUid, newTemporaryPassword).fold(
                onSuccess = {
                    showMessage("Contraseña restablecida. El empleado deberá usar la nueva clave al iniciar sesión.")
                    onDone(true, null)
                },
                onFailure = { error ->
                    val msg = toUserFacingErrorMessage(error, "No se pudo restablecer la contraseña.")
                    showMessage(msg)
                    onDone(false, msg)
                },
            )
        }
    }

    fun changeOwnPassword(
        currentPassword: String,
        newPassword: String,
        onSuccess: () -> Unit = {},
    ) {
        if (!isOnline.value) {
            showMessage("Se requiere conexión con el servidor para cambiar tu contraseña.")
            return
        }
        viewModelScope.launch {
            com.example.data.auth.changeOwnPassword(
                currentPassword = currentPassword,
                newPassword = newPassword,
                context = appContext,
            ).fold(
                onSuccess = {
                    userRepository.clearOwnMustChangePassword()
                    showMessage("Contraseña actualizada correctamente.")
                    onSuccess()
                },
                onFailure = { error ->
                    showMessage(toUserFacingErrorMessage(error, "No se pudo cambiar la contraseña."))
                },
            )
        }
    }

    fun updateOwnName(displayName: String) {
        viewModelScope.launch {
            userRepository.updateOwnDisplayName(displayName).fold(
                onSuccess = { showMessage("Nombre actualizado.") },
                onFailure = { showMessage(toUserFacingErrorMessage(it, "No se pudo actualizar tu nombre.")) },
            )
        }
    }

    fun updateWarehouseSettings(lockDurationSeconds: Long, requirePhoto: Boolean, allowDuplicateOverride: Boolean) {
        val actor = currentAccount.value ?: return
        if (!isOnline.value && !isPreviewMode) {
            showMessage("Se requiere conexión con el servidor para actualizar la configuración.")
            return
        }
        viewModelScope.launch {
            userRepository.updateOperationalSettings(actor, lockDurationSeconds, requirePhoto, allowDuplicateOverride).fold(
                onSuccess = {
                    _operationalSettings.value = _operationalSettings.value.copy(
                        lockDurationSeconds = lockDurationSeconds.coerceIn(60L, 1800L),
                        requirePhotoOnIncident = requirePhoto,
                        allowAdminDuplicateOverride = allowDuplicateOverride,
                        updatedByUid = actor.userId,
                    )
                    showMessage("Configuración operativa guardada.")
                },
                onFailure = { showMessage(toUserFacingErrorMessage(it, "No se pudo guardar la configuración.")) },
            )
        }
    }

    private fun recalculatePreviewInvoice(
        invoiceId: String,
        items: List<InvoiceItem>,
        movements: List<ReceptionMovement>,
    ) {
        val totals = ReceptionCalculator.computeInvoiceTotals(items, movements)
        val nextStatus = if (totals.pendingCodes == 0L && totals.partialCodes == 0L) {
            InvoiceStatus.PENDING_CLOSURE.name
        } else {
            InvoiceStatus.IN_PROGRESS.name
        }
        previewInvoices.value = previewInvoices.value.map { inv ->
            if (inv.id == invoiceId) {
                inv.copy(
                    status = nextStatus,
                    totalCodes = totals.totalCodes,
                    totalExpectedPieces = totals.totalExpectedPieces,
                    reviewedCodes = totals.reviewedCodes,
                    partialCodes = totals.partialCodes,
                    correctCodes = totals.correctCodes,
                    shortageCodes = totals.shortageCodes,
                    overageCodes = totals.overageCodes,
                    discrepancyCodes = totals.discrepancyCodes,
                    pendingCodes = totals.pendingCodes,
                    totalReceivedPieces = totals.totalReceivedPieces,
                    totalShortagePieces = totals.totalShortagePieces,
                    totalOveragePieces = totals.totalOveragePieces,
                    totalShelfPieces = totals.totalShelfPieces,
                    totalWarehousePieces = totals.totalWarehousePieces,
                    participantUids = totals.participantUids,
                    participantNames = totals.participantNames,
                )
            } else inv
        }
    }

    // --- PREFERENCES & CLEANUP ---

    fun setThemePreference(pref: com.example.data.local.ThemePreference) {
        viewModelScope.launch { preferencesStore.setThemePreference(pref) }
    }

    fun setScannerBeep(enabled: Boolean) {
        viewModelScope.launch { preferencesStore.setScannerBeep(enabled) }
    }

    fun setScannerHaptics(enabled: Boolean) {
        viewModelScope.launch { preferencesStore.setScannerHaptics(enabled) }
    }

    suspend fun prepareSafeSignOutCleanup() {
        val lock = _activeLockState.value
        val actor = currentAccount.value
        lockRenewalJob?.cancel()
        lockRenewalJob = null
        _activeLockState.value = ActiveCountLockState()
        if (actor != null &&
            !lock.isLocalFallback &&
            !FirestoreQuotaGuard.isQuotaCooldownActive() &&
            lock.invoiceId.isNotBlank() &&
            lock.itemId.isNotBlank() &&
            isOnline.value &&
            !isPreviewMode
        ) {
            runCatching {
                receptionRepository.releaseCountLock(
                    actor = actor,
                    invoiceId = lock.invoiceId,
                    lockOrItemId = lock.itemId,
                    forceBySupervisor = false,
                    sessionId = lock.sessionId.ifBlank { ensureSessionId() },
                )
            }
        }
        _allUsers.value = emptyList()
        _accessRequests.value = emptyList()
        _auditLogs.value = emptyList()
        _incidents.value = emptyList()
        _countRecords.value = emptyList()
        _employeeMovementsHistory.value = emptyList()
        _allMovementsReport.value = emptyList()
        _serverPendingDriveDeletions.value = emptyList()
        _blockingDeviceHeartbeats.value = emptyList()
        _lastBackupResult.value = null
        _activeInvoiceId.value = null
        sessionIdLoaded = false
        realtimeClient?.disconnect()
        withContext(Dispatchers.IO) {
            runCatching { preferencesStore.setLastSelectedInvoiceId(null) }
            runCatching {
                localCache?.clearUserScopedOperationalStateOnSignOut(
                    signedOutUid = actor?.userId?.takeIf { it.isNotBlank() } ?: currentUserId,
                )
            }
        }
    }

    fun releaseActiveLockBeforeSignOut() {
        val lock = _activeLockState.value
        val actor = currentAccount.value
        lockRenewalJob?.cancel()
        lockRenewalJob = null
        _activeLockState.value = ActiveCountLockState()
        if (actor != null &&
            !lock.isLocalFallback &&
            !FirestoreQuotaGuard.isQuotaCooldownActive() &&
            lock.invoiceId.isNotBlank() &&
            lock.itemId.isNotBlank() &&
            isOnline.value &&
            !isPreviewMode
        ) {
            viewModelScope.launch {
                receptionRepository.releaseCountLock(
                    actor = actor,
                    invoiceId = lock.invoiceId,
                    lockOrItemId = lock.itemId,
                    forceBySupervisor = false,
                    sessionId = lock.sessionId.ifBlank { ensureSessionId() },
                )
            }
        }
    }

    override fun onCleared() {
        lockRenewalJob?.cancel()
        duplicateLookupJob?.cancel()
        realtimeClient?.disconnect()
        super.onCleared()
    }

    private fun unwrapOrRethrowCancellation(error: Throwable) {
        val fsErr = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        if (fsErr == null && error is CancellationException) throw error
    }

    private fun unwrapToUiError(error: Throwable, fallback: String): UiState.Error {
        unwrapOrRethrowCancellation(error)
        return UiState.Error(toUserFacingErrorMessage(error, fallback))
    }
}
