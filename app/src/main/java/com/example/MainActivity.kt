package com.example

import com.example.ui.theme.MatherramIcons
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.data.auth.observeUnifiedAuthSession
import com.example.data.auth.signOutUser
import com.example.data.export.ReportExporter
import com.example.data.import.LocalInvoiceExtractor
import com.example.data.local.CatalogLocalCache
import com.example.data.local.LocalPreferencesStore
import com.example.data.local.NetworkMonitor
import com.example.data.local.ThemePreference
import com.example.data.remote.SupabaseConfig
import com.example.data.remote.SupabaseHttpClient
import com.example.data.remote.SupabaseRealtimeClient
import com.example.data.repository.ProductCatalogRepository
import com.example.data.repository.ReceptionOperationsRepository
import com.example.data.repository.ReceptionRepository
import com.example.data.repository.StaffAccessResult
import com.example.data.repository.TasksAnnouncementsRepository
import com.example.data.repository.UserRepository
import com.example.domain.model.UserRole
import com.example.data.sync.OfflineSyncWorker
import com.example.domain.model.UserAccount
import com.example.domain.model.normalizeUsername
import com.example.security.configureAppCheck
import com.example.ui.components.MatherramBottomNavBar
import com.example.ui.components.MatherramEmblem
import com.example.ui.components.MatherramNavDestination
import com.example.ui.screens.AccessRestrictedScreen
import com.example.ui.screens.AccountTeamScreen
import com.example.ui.screens.AnnouncementsScreen
import com.example.ui.screens.AuthScreen
import com.example.ui.screens.BarcodeScannerScreen
import com.example.ui.screens.CatalogScreen
import com.example.ui.screens.CountCaptureScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.InvoiceDetailScreen
import com.example.ui.screens.LocateMerchandiseScreen
import com.example.ui.screens.PdfImportScreen
import com.example.ui.screens.ReceptionClosureScreen
import com.example.ui.screens.ReceptionsScreen
import com.example.ui.screens.ReportsHistoryScreen
import com.example.ui.screens.TasksScreen
import com.example.ui.theme.LocalReducedMotion
import com.example.ui.theme.MatherramAppTheme
import com.example.ui.theme.MatherramMotion
import com.example.ui.theme.MatherramSpacing
import com.example.ui.theme.MatherramTheme
import com.example.ui.viewmodel.CatalogAndSearchViewModel
import com.example.ui.viewmodel.MainViewModel
import com.example.ui.viewmodel.TasksAnnouncementsViewModel
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore

private object Routes {
    const val HOME = "home"
    const val RECEPTIONS = "receptions"
    const val SCANNER = "scanner"
    const val REPORTS = "reports"
    const val ACCOUNT = "account"
    const val PDF_IMPORT = "pdf_import"
    const val CATALOG = "catalog"
    const val LOCATE_MERCHANDISE = "locate_merchandise"
    const val TASKS = "tasks"
    const val ANNOUNCEMENTS = "announcements"
    const val INVOICE_DETAIL = "invoice_detail/{invoiceId}"
    const val COUNT_CAPTURE = "count_capture/{invoiceId}/{itemId}"
    const val RECEPTION_CLOSURE = "reception_closure/{invoiceId}"

    fun invoiceDetail(invoiceId: String) = "invoice_detail/$invoiceId"
    fun countCapture(invoiceId: String, itemId: String) = "count_capture/$invoiceId/$itemId"
    fun receptionClosure(invoiceId: String) = "reception_closure/$invoiceId"

    val topLevelOrder = listOf(HOME, RECEPTIONS, SCANNER, REPORTS, ACCOUNT)

    fun isTopLevel(route: String?): Boolean = route != null && route in topLevelOrder

    fun topLevelIndex(route: String?): Int = topLevelOrder.indexOf(route)

    fun hierarchyDepth(route: String?): Int = when {
        route == null -> 0
        isTopLevel(route) -> 0
        route == PDF_IMPORT ||
            route == CATALOG ||
            route == LOCATE_MERCHANDISE ||
            route == TASKS ||
            route == ANNOUNCEMENTS -> 1
        route.startsWith("invoice_detail") -> 2
        route.startsWith("count_capture") || route.startsWith("reception_closure") -> 3
        else -> 1
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // App Check MUST be configured before any Firestore / Storage / Auth calls
        configureAppCheck(this, intent)
        enableEdgeToEdge()

        val appContext = applicationContext
        val databaseId = appContext.getString(R.string.firestore_database_id)
        val firestore = FirebaseFirestore.getInstance(databaseId)
        val preferencesStore = LocalPreferencesStore(appContext)
        val catalogLocalCache = CatalogLocalCache.getInstance(appContext)
        val networkMonitor = NetworkMonitor(appContext)
        val pdfExtractor = LocalInvoiceExtractor(appContext)
        val reportExporter = ReportExporter(appContext)

        setContent {
            val prefs by preferencesStore.preferences.collectAsStateWithLifecycle(
                initialValue = com.example.data.local.UserLocalPreferences(),
            )
            val systemDark = isSystemInDarkTheme()
            val darkTheme = when (prefs.themePreference) {
                ThemePreference.SYSTEM -> systemDark
                ThemePreference.LIGHT -> false
                ThemePreference.DARK -> true
            }

            MatherramAppTheme(darkTheme = darkTheme) {
                MatherramAppRoot(
                    firestore = firestore,
                    preferencesStore = preferencesStore,
                    catalogLocalCache = catalogLocalCache,
                    networkMonitor = networkMonitor,
                    pdfExtractor = pdfExtractor,
                    reportExporter = reportExporter,
                )
            }
        }
    }
}

@Composable
private fun MatherramAppRoot(
    firestore: FirebaseFirestore,
    preferencesStore: LocalPreferencesStore,
    catalogLocalCache: CatalogLocalCache,
    networkMonitor: NetworkMonitor,
    pdfExtractor: LocalInvoiceExtractor,
    reportExporter: ReportExporter,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val auth = remember { Firebase.auth }
    val supabaseHttp = remember(appContext) { SupabaseHttpClient.getInstance(appContext) }
    val realtimeClient = remember(supabaseHttp) { SupabaseRealtimeClient(supabaseHttp) }
    val currentUser by remember(appContext, auth) { observeUnifiedAuthSession(appContext, auth) }
        .collectAsStateWithLifecycle(initialValue = null)
    var isBootstrappingAdmin by remember { mutableStateOf(false) }

    val receptionRepo = remember(firestore, appContext, realtimeClient) {
        ReceptionRepository(
            db = firestore,
            auth = auth,
            appContext = appContext,
            realtimeClient = realtimeClient,
        )
    }
    val operationsRepo = remember(receptionRepo, catalogLocalCache) {
        ReceptionOperationsRepository(receptionRepo, catalogLocalCache)
    }
    val catalogRepo = remember(firestore, catalogLocalCache, appContext) {
        ProductCatalogRepository(db = firestore, localCache = catalogLocalCache, appContext = appContext)
    }
    val tasksRepo = remember(appContext, catalogLocalCache) {
        TasksAnnouncementsRepository(appContext = appContext, localCache = catalogLocalCache)
    }

    val user = currentUser
    val reducedMotion = LocalReducedMotion.current
    val showAuth = user == null || isBootstrappingAdmin

    AnimatedContent(
        targetState = showAuth to (user?.uid ?: ""),
        transitionSpec = {
            fadeIn(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion, MatherramMotion.EaseEnter)) togetherWith
                fadeOut(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion, MatherramMotion.EaseExit))
        },
        label = "auth_root_transition",
    ) { (needsAuth, activeUid) ->
        val stableUser = user
        if (needsAuth || stableUser == null || stableUser.uid != activeUid) {
            AuthScreen(
                firestore = firestore,
                auth = auth,
                preferencesStore = preferencesStore,
                onAuthSuccess = { /* observeUnifiedAuthSession actualiza automáticamente el usuario activo */ },
                onBootstrappingChanged = { isBootstrappingAdmin = it },
            )
        } else {
            val derivedUsername = remember(stableUser.uid, stableUser.username, stableUser.email) {
                stableUser.username.ifBlank {
                    stableUser.email.substringBefore("@").let(::normalizeUsername)
                }
            }

            // Reinstancia completamente la jerarquía autenticada y los ViewModels al cambiar de cuenta
            key(stableUser.uid) {
                val mainFactory = remember(stableUser.uid) {
                    viewModelFactory {
                        initializer {
                            MainViewModel(
                                currentUserId = stableUser.uid,
                                userRepository = UserRepository(firestore, auth, appContext),
                                receptionRepository = receptionRepo,
                                operationsRepository = operationsRepo,
                                catalogRepository = catalogRepo,
                                pdfExtractor = pdfExtractor,
                                reportExporter = reportExporter,
                                preferencesStore = preferencesStore,
                                networkMonitor = networkMonitor,
                                appContext = appContext,
                                realtimeClient = realtimeClient,
                            )
                        }
                    }
                }
                val mainViewModel: MainViewModel = viewModel(
                    key = "main_${stableUser.uid}",
                    factory = mainFactory,
                )

                val catalogFactory = remember(stableUser.uid, mainViewModel) {
                    viewModelFactory {
                        initializer {
                            CatalogAndSearchViewModel(
                                currentUser = { mainViewModel.currentAccount.value },
                                isOnline = mainViewModel.isOnline,
                                catalogRepository = catalogRepo,
                                operationsRepository = operationsRepo,
                                preferencesStore = preferencesStore,
                                appContext = appContext,
                            )
                        }
                    }
                }
                val catalogViewModel: CatalogAndSearchViewModel = viewModel(
                    key = "catalog_${stableUser.uid}",
                    factory = catalogFactory,
                )

                val tasksFactory = remember(stableUser.uid, mainViewModel, tasksRepo) {
                    viewModelFactory {
                        initializer {
                            TasksAnnouncementsViewModel(
                                appContext = appContext,
                                currentAccountProvider = { mainViewModel.currentAccount.value },
                                repository = tasksRepo,
                            )
                        }
                    }
                }
                val tasksViewModel: TasksAnnouncementsViewModel = viewModel(
                    key = "tasks_${stableUser.uid}",
                    factory = tasksFactory,
                )

                AuthenticatedMatherramShell(
                    derivedUsername = derivedUsername,
                    userUid = stableUser.uid,
                    viewModel = mainViewModel,
                    catalogViewModel = catalogViewModel,
                    tasksViewModel = tasksViewModel,
                )
            }
        }
    }
}

@Composable
private fun AuthenticatedMatherramShell(
    derivedUsername: String,
    userUid: String,
    viewModel: MainViewModel,
    catalogViewModel: CatalogAndSearchViewModel,
    tasksViewModel: TasksAnnouncementsViewModel,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ext = MatherramTheme.colors
    val staffAccess by viewModel.staffAccess.collectAsStateWithLifecycle()

    fun performSafeSignOut() {
        signOutUser(
            scope = scope,
            onBeforeSignOut = {
                viewModel.prepareSafeSignOutCleanup()
                tasksViewModel.clearSessionState()
            },
            context = context,
        )
    }

    when (val access = staffAccess) {
        null -> {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.background,
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = ext.brandRed)
                        Text(
                            text = "Verificando acceso de personal MATHERRAM…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = ext.textSecondary,
                            modifier = Modifier.padding(top = MatherramSpacing.md),
                        )
                    }
                }
            }
        }

        is StaffAccessResult.PendingAuthorization -> {
            AccessRestrictedScreen(
                title = "Solicitud en espera de autorización",
                body = "Tu cuenta fue registrada correctamente pero aún no tiene permiso operativo. Un Administrador de MATHERRAM debe autorizar tu solicitud desde Cuenta y equipo.",
                username = access.account.username.ifBlank { derivedUsername },
                accountUid = userUid,
                onRetryCheck = { viewModel.refreshStaffAccess() },
                onSignOut = { performSafeSignOut() },
            )
        }

        is StaffAccessResult.Rejected -> {
            AccessRestrictedScreen(
                title = "Solicitud rechazada",
                body = access.account.statusReason?.takeIf { it.isNotBlank() }
                    ?: "Tu solicitud de acceso a MATHERRAM fue rechazada por administración.",
                username = access.account.username.ifBlank { derivedUsername },
                accountUid = userUid,
                onRetryCheck = { viewModel.refreshStaffAccess() },
                onSignOut = { performSafeSignOut() },
            )
        }

        is StaffAccessResult.Suspended -> {
            AccessRestrictedScreen(
                title = "Cuenta suspendida",
                body = access.account.statusReason?.takeIf { it.isNotBlank() }
                    ?: "Tu acceso a MATHERRAM fue suspendido temporalmente por un administrador.",
                username = access.account.username.ifBlank { derivedUsername },
                accountUid = userUid,
                onRetryCheck = { viewModel.refreshStaffAccess() },
                onSignOut = { performSafeSignOut() },
            )
        }

        is StaffAccessResult.NotAuthorized -> {
            val resolvedUser = access.username.ifBlank { derivedUsername }
            AccessRestrictedScreen(
                title = "Cuenta sin perfil operativo",
                body = "Tu usuario aún no tiene un perfil autorizado en el almacén MATHERRAM. Solicita al Administrador verificar el alta de tu cuenta.",
                username = resolvedUser,
                accountUid = userUid,
                onRetryCheck = { viewModel.refreshStaffAccess() },
                onSignOut = { performSafeSignOut() },
                canClaimInitialBootstrap = false,
                onClaimInitialBootstrap = null,
            )
        }

        is StaffAccessResult.Deactivated -> {
            AccessRestrictedScreen(
                title = "Cuenta desactivada",
                body = "Tu acceso operativo a MATHERRAM fue desactivado por un administrador. Contacta al encargado del almacén para reactivar tu cuenta.",
                username = access.account.username.ifBlank { derivedUsername },
                accountUid = userUid,
                onRetryCheck = { viewModel.refreshStaffAccess() },
                onSignOut = { performSafeSignOut() },
            )
        }

        is StaffAccessResult.Error -> {
            AccessRestrictedScreen(
                title = "Error al validar permisos",
                body = access.message,
                username = derivedUsername,
                accountUid = userUid,
                onRetryCheck = { viewModel.refreshStaffAccess() },
                onSignOut = { performSafeSignOut() },
            )
        }

        is StaffAccessResult.Authorized -> {
            LaunchedEffect(userUid) {
                OfflineSyncWorker.schedule(context)
            }
            OperationalWorkspaceScaffold(
                account = access.account,
                viewModel = viewModel,
                catalogViewModel = catalogViewModel,
                tasksViewModel = tasksViewModel,
                onSignOut = { performSafeSignOut() },
            )
        }
    }
}

@Composable
internal fun OperationalWorkspaceScaffold(
    account: UserAccount,
    viewModel: MainViewModel,
    catalogViewModel: CatalogAndSearchViewModel,
    onSignOut: () -> Unit,
    tasksViewModel: TasksAnnouncementsViewModel? = null,
) {
    val context = LocalContext.current
    val resolvedTasksViewModel = tasksViewModel ?: remember(account.uid) {
        TasksAnnouncementsViewModel(
            appContext = context.applicationContext,
            currentAccountProvider = { account },
        )
    }
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }
    val ext = MatherramTheme.colors

    val snackbarMessage by viewModel.snackbarMessage.collectAsStateWithLifecycle()
    val catalogStatusMessage by catalogViewModel.statusMessage.collectAsStateWithLifecycle()
    val isOnline by viewModel.isOnline.collectAsStateWithLifecycle()
    val isQuotaExhausted by viewModel.isQuotaExhausted.collectAsStateWithLifecycle()
    val invoicesState by viewModel.invoicesState.collectAsStateWithLifecycle()
    val activeInvoiceId by viewModel.activeInvoiceId.collectAsStateWithLifecycle()
    val activeInvoice by viewModel.activeInvoice.collectAsStateWithLifecycle()
    val activeItemsState by viewModel.activeInvoiceItems.collectAsStateWithLifecycle()
    val activeMovements by viewModel.activeInvoiceMovements.collectAsStateWithLifecycle()
    val activeParticipants by viewModel.activeInvoiceParticipants.collectAsStateWithLifecycle()
    val activeLocks by viewModel.activeInvoiceLocks.collectAsStateWithLifecycle()
    val incidents by viewModel.incidents.collectAsStateWithLifecycle()
    val notifications by viewModel.notifications.collectAsStateWithLifecycle()
    val unreadNotificationCount by viewModel.unreadNotificationCount.collectAsStateWithLifecycle()
    val pendingDrafts by viewModel.pendingDrafts.collectAsStateWithLifecycle()
    val pendingSyncOpsCount by viewModel.pendingSyncOpsCount.collectAsStateWithLifecycle()
    val pdfImportState by viewModel.pdfImportState.collectAsStateWithLifecycle()
    val settings by viewModel.operationalSettings.collectAsStateWithLifecycle()
    val supplierRules by catalogViewModel.supplierParsingRules.collectAsStateWithLifecycle()
    val customSynonyms by viewModel.customSynonyms.collectAsStateWithLifecycle()
    val pendingDeletionOps by viewModel.pendingDeletionOps.collectAsStateWithLifecycle()
    val serverPendingDriveDeletions by viewModel.serverPendingDriveDeletions.collectAsStateWithLifecycle()
    val deletingInvoiceIds by viewModel.deletingInvoiceIds.collectAsStateWithLifecycle()
    val isRetryingDeletions by viewModel.isRetryingDeletions.collectAsStateWithLifecycle()
    val lastDeletionSummary by viewModel.lastDeletionSummary.collectAsStateWithLifecycle()
    val hasMoreInvoices by viewModel.hasMoreInvoices.collectAsStateWithLifecycle()
    val isLoadingMoreInvoices by viewModel.isLoadingMoreInvoices.collectAsStateWithLifecycle()
    val staffMembers by viewModel.allUsers.collectAsStateWithLifecycle()
    val inboxBadges by resolvedTasksViewModel.badges.collectAsStateWithLifecycle()
    val tasksFeedback by resolvedTasksViewModel.feedbackMessage.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(account.uid) {
        resolvedTasksViewModel.syncOnLoginOrManualRefresh(account)
    }

    DisposableEffect(lifecycleOwner, account.uid) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.onAppForegrounded()
                Lifecycle.Event.ON_RESUME -> {
                    viewModel.onAppForegrounded()
                    resolvedTasksViewModel.syncOnLoginOrManualRefresh(account)
                }
                Lifecycle.Event.ON_STOP -> viewModel.onAppBackgrounded()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(snackbarMessage) {
        val msg = snackbarMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearSnackbar()
        }
    }

    LaunchedEffect(catalogStatusMessage) {
        val msg = catalogStatusMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            catalogViewModel.clearStatusMessage()
        }
    }

    LaunchedEffect(tasksFeedback) {
        val msg = tasksFeedback
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            resolvedTasksViewModel.clearFeedbackMessage()
        }
    }

    val destinations = remember(account.role) {
        val canViewReports = account.roleEnum.canViewReports()
        listOf(
            MatherramNavDestination(Routes.HOME, "Inicio", Icons.Default.Home, "nav_home"),
            MatherramNavDestination(Routes.RECEPTIONS, "Recepciones", MatherramIcons.ReceiptLong, "nav_receptions"),
            MatherramNavDestination(Routes.SCANNER, "Escanear", MatherramIcons.QrCodeScanner, "nav_scanner"),
            MatherramNavDestination(
                Routes.REPORTS,
                if (canViewReports) "Reportes" else "Historial",
                if (canViewReports) MatherramIcons.Assessment else MatherramIcons.History,
                "nav_reports",
            ),
            MatherramNavDestination(Routes.ACCOUNT, "Cuenta", MatherramIcons.ManageAccounts, "nav_account"),
        )
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route
    val topLevelRoutes = remember { setOf(Routes.HOME, Routes.RECEPTIONS, Routes.SCANNER, Routes.REPORTS, Routes.ACCOUNT) }
    val showChrome = currentRoute in topLevelRoutes

    LaunchedEffect(currentRoute) {
        val shouldListen = currentRoute == Routes.INVOICE_DETAIL ||
            currentRoute == Routes.COUNT_CAPTURE ||
            currentRoute == Routes.RECEPTION_CLOSURE ||
            currentRoute == Routes.SCANNER
        viewModel.setInvoiceDetailListeningActive(shouldListen)
    }
    DisposableEffect(Unit) {
        onDispose { viewModel.setInvoiceDetailListeningActive(false) }
    }

    val navigateTopLevel: (String) -> Unit = remember(navController) {
        { route ->
            val liveRoute = navController.currentDestination?.route
            if (liveRoute != route) {
                if (route == Routes.HOME) {
                    val popped = navController.popBackStack(Routes.HOME, inclusive = false)
                    if (!popped) {
                        navController.navigate(Routes.HOME) {
                            popUpTo(navController.graph.findStartDestination().id) {
                                inclusive = true
                            }
                            launchSingleTop = true
                        }
                    }
                } else {
                    navController.navigate(route) {
                        popUpTo(navController.graph.findStartDestination().id) {
                            saveState = true
                        }
                        launchSingleTop = true
                        restoreState = true
                    }
                }
            }
        }
    }

    val reducedMotion = LocalReducedMotion.current
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavRail = maxWidth >= 600.dp

        Scaffold(
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            containerColor = MaterialTheme.colorScheme.background,
            bottomBar = {
                AnimatedVisibility(
                    visible = showChrome && !useNavRail,
                    enter = expandVertically(
                        animationSpec = MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion, MatherramMotion.EaseEnter),
                    ) + fadeIn(
                        animationSpec = MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion),
                    ),
                    exit = shrinkVertically(
                        animationSpec = MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion, MatherramMotion.EaseExit),
                    ) + fadeOut(
                        animationSpec = MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion),
                    ),
                ) {
                    MatherramBottomNavBar(
                        destinations = destinations,
                        currentRoute = currentRoute,
                        onSelect = navigateTopLevel,
                    )
                }
            },
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                if (showChrome && useNavRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surface,
                        header = {
                            Spacer(Modifier.height(MatherramSpacing.xs))
                            MatherramEmblem(size = 38.dp)
                            Spacer(Modifier.height(MatherramSpacing.xs))
                        },
                    ) {
                        destinations.forEach { dest ->
                            val selected = currentRoute == dest.route
                            NavigationRailItem(
                                selected = selected,
                                onClick = { navigateTopLevel(dest.route) },
                                icon = { Icon(dest.icon, contentDescription = dest.label) },
                                label = { Text(dest.label, maxLines = 1) },
                                colors = NavigationRailItemDefaults.colors(
                                    selectedIconColor = ext.brandRedText,
                                    selectedTextColor = ext.brandRedText,
                                    indicatorColor = ext.brandRedTint,
                                    unselectedIconColor = ext.textSecondary,
                                    unselectedTextColor = ext.textSecondary,
                                ),
                                modifier = Modifier.testTag(dest.testTag),
                            )
                        }
                    }
                    VerticalDivider(thickness = 1.dp, color = ext.divider)
                }

                NavHost(
                    navController = navController,
                    startDestination = Routes.HOME,
                    modifier = Modifier.weight(1f),
                    enterTransition = {
                        val fromRoute = initialState.destination.route
                        val toRoute = targetState.destination.route
                        when {
                            reducedMotion -> fadeIn(tween(0))
                            Routes.isTopLevel(fromRoute) && Routes.isTopLevel(toRoute) -> {
                                val forward = Routes.topLevelIndex(toRoute) >= Routes.topLevelIndex(fromRoute)
                                fadeIn(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, false, MatherramMotion.EaseEnter)) +
                                    slideInHorizontally(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, false, MatherramMotion.EaseEnter)) {
                                        if (forward) it / 24 else -it / 24
                                    }
                            }
                            else -> {
                                val forward = Routes.hierarchyDepth(toRoute) >= Routes.hierarchyDepth(fromRoute)
                                slideInHorizontally(MatherramMotion.tweenSpec(MatherramMotion.EmphasizedMs, false, MatherramMotion.EaseEnter)) {
                                    if (forward) it / 5 else -it / 10
                                } + fadeIn(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, false, MatherramMotion.EaseEnter))
                            }
                        }
                    },
                    exitTransition = {
                        val fromRoute = initialState.destination.route
                        val toRoute = targetState.destination.route
                        when {
                            reducedMotion -> fadeOut(tween(0))
                            Routes.isTopLevel(fromRoute) && Routes.isTopLevel(toRoute) -> {
                                val forward = Routes.topLevelIndex(toRoute) >= Routes.topLevelIndex(fromRoute)
                                fadeOut(MatherramMotion.tweenSpec(MatherramMotion.FastMs, false, MatherramMotion.EaseExit)) +
                                    slideOutHorizontally(MatherramMotion.tweenSpec(MatherramMotion.FastMs, false, MatherramMotion.EaseExit)) {
                                        if (forward) -it / 24 else it / 24
                                    }
                            }
                            else -> {
                                slideOutHorizontally(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, false, MatherramMotion.EaseExit)) {
                                    -it / 12
                                } + fadeOut(MatherramMotion.tweenSpec(MatherramMotion.FastMs, false, MatherramMotion.EaseExit))
                            }
                        }
                    },
                    popEnterTransition = {
                        val fromRoute = initialState.destination.route
                        val toRoute = targetState.destination.route
                        when {
                            reducedMotion -> fadeIn(tween(0))
                            Routes.isTopLevel(fromRoute) && Routes.isTopLevel(toRoute) ->
                                fadeIn(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, false, MatherramMotion.EaseEnter))
                            else ->
                                slideInHorizontally(MatherramMotion.tweenSpec(MatherramMotion.EmphasizedMs, false, MatherramMotion.EaseEnter)) {
                                    -it / 10
                                } + fadeIn(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, false, MatherramMotion.EaseEnter))
                        }
                    },
                    popExitTransition = {
                        val fromRoute = initialState.destination.route
                        val toRoute = targetState.destination.route
                        when {
                            reducedMotion -> fadeOut(tween(0))
                            Routes.isTopLevel(fromRoute) && Routes.isTopLevel(toRoute) ->
                                fadeOut(MatherramMotion.tweenSpec(MatherramMotion.FastMs, false, MatherramMotion.EaseExit))
                            else ->
                                slideOutHorizontally(MatherramMotion.tweenSpec(MatherramMotion.StandardMs, false, MatherramMotion.EaseExit)) {
                                    it / 4
                                } + fadeOut(MatherramMotion.tweenSpec(MatherramMotion.FastMs, false, MatherramMotion.EaseExit))
                        }
                    },
                ) {
                    composable(Routes.HOME) {
                        HomeScreen(
                            account = account,
                            invoicesState = invoicesState,
                            incidents = incidents,
                            notifications = notifications,
                            unreadNotificationCount = unreadNotificationCount,
                            pendingDrafts = pendingDrafts,
                            activeInvoiceId = activeInvoiceId,
                            isOnline = isOnline,
                            isQuotaExhausted = isQuotaExhausted,
                            onOpenInvoice = { invoiceId ->
                                viewModel.selectActiveInvoice(invoiceId)
                                navController.navigate(Routes.invoiceDetail(invoiceId))
                            },
                            onOpenScanner = { navigateTopLevel(Routes.SCANNER) },
                            onOpenPdfImport = { navController.navigate(Routes.PDF_IMPORT) },
                            onOpenCatalog = { navController.navigate(Routes.CATALOG) },
                            onOpenLocateMerchandise = { navController.navigate(Routes.LOCATE_MERCHANDISE) },
                            onOpenReports = { navigateTopLevel(Routes.REPORTS) },
                            onOpenReceptions = { navigateTopLevel(Routes.RECEPTIONS) },
                            onOpenTeam = { navigateTopLevel(Routes.ACCOUNT) },
                            onMarkNotificationRead = { notifId -> viewModel.markNotificationRead(notifId) },
                            onSyncPendingDraft = { draft -> viewModel.retryPendingDraftUpload(context, draft) },
                            onRetryInvoices = {
                                viewModel.refreshStaffAccess()
                                resolvedTasksViewModel.syncOnLoginOrManualRefresh(account)
                            },
                            inboxBadges = inboxBadges,
                            onOpenTasks = { navController.navigate(Routes.TASKS) },
                            onOpenAnnouncements = { navController.navigate(Routes.ANNOUNCEMENTS) },
                            onRefreshInbox = { resolvedTasksViewModel.syncOnLoginOrManualRefresh(account, userInitiated = true) },
                            pendingSyncOpsCount = pendingSyncOpsCount,
                            onTriggerSyncNow = { viewModel.triggerManualSyncNow() },
                        )
                    }

                    composable(Routes.RECEPTIONS) {
                        ReceptionsScreen(
                            account = account,
                            invoicesState = invoicesState,
                            isOnline = isOnline,
                            onOpenInvoice = { invoiceId ->
                                viewModel.selectActiveInvoice(invoiceId)
                                navController.navigate(Routes.invoiceDetail(invoiceId))
                            },
                            onOpenPdfImport = { navController.navigate(Routes.PDF_IMPORT) },
                            onRetry = { viewModel.refreshStaffAccess() },
                            onDeleteInvoice = if (account.roleEnum.canDeleteUnstartedInvoices()) {
                                { invoice, reason ->
                                    if (invoice.isUnstarted) {
                                        viewModel.deleteUnstartedInvoice(invoice.id, reason, invoice.folio)
                                    } else {
                                        viewModel.deleteReceptionWithFiles(invoice, reason)
                                    }
                                }
                            } else {
                                null
                            },
                            pendingDeletionOps = pendingDeletionOps,
                            serverPendingDriveDeletions = serverPendingDriveDeletions,
                            deletingInvoiceIds = deletingInvoiceIds,
                            isRetryingDeletions = isRetryingDeletions,
                            onRetryPendingDeletions = { viewModel.retryPendingDeletionsNow(context) },
                            lastDeletionSummary = lastDeletionSummary,
                            onDismissDeletionSummary = { viewModel.dismissDeletionSummary() },
                            hasMoreInvoices = hasMoreInvoices,
                            isLoadingMoreInvoices = isLoadingMoreInvoices,
                            onLoadMoreInvoices = { viewModel.loadMoreInvoices() },
                        )
                    }

                    composable(Routes.SCANNER) {
                        BarcodeScannerScreen(
                            account = account,
                            viewModel = viewModel,
                            onOpenCountCapture = { invoiceId, itemId ->
                                navController.navigate(Routes.countCapture(invoiceId, itemId))
                            },
                            onOpenReceptions = { navigateTopLevel(Routes.RECEPTIONS) },
                        )
                    }

                    composable(Routes.REPORTS) {
                        ReportsHistoryScreen(
                            account = account,
                            viewModel = viewModel,
                            onOpenInvoice = { invoiceId ->
                                viewModel.selectActiveInvoice(invoiceId)
                                navController.navigate(Routes.invoiceDetail(invoiceId))
                            },
                            hasMoreInvoices = hasMoreInvoices,
                            isLoadingMoreInvoices = isLoadingMoreInvoices,
                            onLoadMoreInvoices = { viewModel.loadMoreInvoices() },
                        )
                    }

                    composable(Routes.ACCOUNT) {
                        AccountTeamScreen(
                            account = account,
                            viewModel = viewModel,
                            catalogViewModel = catalogViewModel,
                            onSignOutRequested = onSignOut,
                        )
                    }

                    composable(Routes.CATALOG) {
                        CatalogScreen(
                            account = account,
                            catalogViewModel = catalogViewModel,
                            isOnline = isOnline,
                            onNavigateBack = { navController.popBackStack() },
                            onAddCustomSynonym = { alias, canonical -> viewModel.addCustomSynonym(alias, canonical) },
                            onRemoveCustomSynonym = { alias -> viewModel.removeCustomSynonym(alias) },
                        )
                    }

                    composable(Routes.LOCATE_MERCHANDISE) {
                        LocateMerchandiseScreen(
                            catalogViewModel = catalogViewModel,
                            isOnline = isOnline,
                            onNavigateBack = { navController.popBackStack() },
                            onOpenInvoice = { invoiceId ->
                                viewModel.selectActiveInvoice(invoiceId)
                                navController.navigate(Routes.invoiceDetail(invoiceId))
                            },
                        )
                    }

                    composable(Routes.TASKS) {
                        TasksScreen(
                            account = account,
                            staffMembers = staffMembers,
                            tasksViewModel = resolvedTasksViewModel,
                            isOnline = isOnline,
                            onNavigateBack = { navController.popBackStack() },
                        )
                    }

                    composable(Routes.ANNOUNCEMENTS) {
                        AnnouncementsScreen(
                            account = account,
                            staffMembers = staffMembers,
                            tasksViewModel = resolvedTasksViewModel,
                            isOnline = isOnline,
                            onNavigateBack = { navController.popBackStack() },
                        )
                    }

                    composable(Routes.PDF_IMPORT) {
                        PdfImportScreen(
                            account = account,
                            settings = settings,
                            importState = pdfImportState,
                            catalogViewModel = catalogViewModel,
                            isOnline = isOnline,
                            customSynonyms = customSynonyms,
                            onNavigateBack = { navController.popBackStack() },
                            onPickPdfUri = { uri -> viewModel.startPdfExtraction(uri, supplierRules = supplierRules) },
                            onPickXmlUri = { uri -> viewModel.startXmlExtraction(context, uri) },
                            onBuildScannedPdf = { pages, rotations ->
                                viewModel.startScannedImagesToPdf(context, pages, rotations, supplierRules = supplierRules)
                            },
                            onStartManualDraft = { viewModel.createBlankManualDraft() },
                            onChangePreviewPage = { page -> viewModel.changePdfPreviewPage(page) },
                            onUpdateHeader = { folio, supplier, date, uuid ->
                                viewModel.updateDraftHeader(folio, supplier, date, uuid)
                            },
                            onUpdateItem = { updated -> viewModel.updateDraftItem(updated) },
                            onRemoveItem = { tempId -> viewModel.removeDraftItem(tempId) },
                            onAddManualItem = { code, desc, qty, unit ->
                                viewModel.addManualDraftItem(code, desc, qty, unit)
                            },
                            onConsolidateDuplicates = { viewModel.consolidateDuplicateDraftLines() },
                            onAssociateCatalogProduct = { tempId, product, overrideReason, rememberEquiv ->
                                viewModel.associateDraftItemWithCatalog(tempId, product, overrideReason, rememberEquiv)
                            },
                            onToggleNonInventory = { tempId, excluded, reason ->
                                viewModel.toggleDraftItemNonInventory(tempId, excluded, reason)
                            },
                            onUpdateConversion = { tempId, factor ->
                                viewModel.updateDraftItemConversion(tempId, factor)
                            },
                            onReEvaluateCompatibility = { tempId, candidate ->
                                viewModel.reEvaluateCompatibility(tempId, candidate)
                            },
                            onReparseWithVisualMapping = { codeCol, qtyCol, unitCol, descCol, placement, sep, regex, tplId, version, markers, ignored, saveTemplate ->
                                viewModel.reparseDraftWithVisualMapping(
                                    codeColumnIndex = codeCol,
                                    quantityColumnIndex = qtyCol,
                                    unitColumnIndex = unitCol,
                                    descriptionColumnIndex = descCol,
                                    codePlacement = placement,
                                    separator = sep,
                                    codeRegex = regex,
                                    templateId = tplId,
                                    formatVersion = version,
                                    headerMarkers = markers,
                                    ignoredKeywords = ignored,
                                    saveAsSupplierTemplate = saveTemplate,
                                )
                            },
                            onAddCustomSynonym = { alias, canonical -> viewModel.addCustomSynonym(alias, canonical) },
                            onRemoveCustomSynonym = { alias -> viewModel.removeCustomSynonym(alias) },
                            onConfirmRegister = { savePending, overrideReason ->
                                viewModel.confirmRegisterInvoice(
                                    saveAsPendingValidation = savePending,
                                    duplicateOverrideReason = overrideReason,
                                    onRegistered = { newInvoiceId ->
                                        navController.navigate(Routes.invoiceDetail(newInvoiceId)) {
                                            popUpTo(Routes.PDF_IMPORT) { inclusive = true }
                                        }
                                    },
                                )
                            },
                            onOpenExistingInvoice = { existingId ->
                                viewModel.selectActiveInvoice(existingId)
                                navController.navigate(Routes.invoiceDetail(existingId)) {
                                    popUpTo(Routes.PDF_IMPORT) { inclusive = true }
                                }
                            },
                            onReset = { viewModel.resetPdfImport() },
                            onIncompleteOcrConfirmedChange = { confirmed ->
                                viewModel.setIncompleteOcrReviewedConfirmed(confirmed)
                            },
                        )
                    }

                    composable(
                        route = Routes.INVOICE_DETAIL,
                        arguments = listOf(navArgument("invoiceId") { type = NavType.StringType }),
                    ) { entry ->
                        val invoiceId = entry.arguments?.getString("invoiceId").orEmpty()
                        LaunchedEffect(invoiceId) {
                            if (invoiceId.isNotBlank()) viewModel.selectActiveInvoice(invoiceId)
                        }
                        InvoiceDetailScreen(
                            account = account,
                            invoice = activeInvoice,
                            itemsState = activeItemsState,
                            movements = activeMovements,
                            participants = activeParticipants,
                            locks = activeLocks,
                            catalogViewModel = catalogViewModel,
                            isOnline = isOnline,
                            onNavigateBack = { navController.popBackStack() },
                            onOpenScanner = {
                                viewModel.selectActiveInvoice(invoiceId)
                                navigateTopLevel(Routes.SCANNER)
                            },
                            onOpenClosureReport = {
                                navController.navigate(Routes.receptionClosure(invoiceId))
                            },
                            onApprovePendingValidation = {
                                viewModel.approvePendingInvoice(invoiceId)
                            },
                            onSelectPendingItem = { item ->
                                viewModel.acquireLockAndOpenCount(
                                    invoiceId = invoiceId,
                                    itemId = item.id,
                                    onAcquired = {
                                        navController.navigate(Routes.countCapture(invoiceId, item.id))
                                    },
                                    onBlocked = { reason -> viewModel.showMessage(reason) },
                                )
                            },
                            onForceReleaseLock = { item ->
                                viewModel.forceReleaseLockBySupervisor(invoiceId, item.id)
                            },
                            onAttachComplementaryPdf = { pdfUri ->
                                viewModel.attachComplementaryPdf(invoiceId, pdfUri)
                            },
                            onFinishMyParticipation = {
                                viewModel.finishMyParticipation(invoiceId)
                            },
                            onReactivateMyParticipation = {
                                viewModel.reactivateMyParticipation(invoiceId)
                            },
                            onCloseParticipantBySupervisor = { targetUid, note ->
                                viewModel.resolveParticipantBySupervisor(invoiceId, targetUid, note)
                            },
                            onAssociateItemCatalog = { item, product, overrideReason ->
                                viewModel.updateRegisteredItemCatalogAssociation(invoiceId, item, product, overrideReason)
                            },
                            onToggleItemNonInventory = { targetItemId, excluded, reason ->
                                viewModel.toggleRegisteredItemNonInventory(invoiceId, targetItemId, excluded, reason)
                            },
                            onRequestCorrection = { item, proposedReceived, proposedShelf, reason ->
                                val inv = activeInvoice ?: return@InvoiceDetailScreen
                                viewModel.requestCorrection(
                                    invoice = inv,
                                    item = item,
                                    proposedReceived = proposedReceived,
                                    proposedShelf = proposedShelf,
                                    reason = reason,
                                )
                            },
                            onConfirmDefinitiveShortage = { item, reason ->
                                viewModel.confirmDefinitiveShortage(
                                    invoiceId = invoiceId,
                                    itemId = item.id,
                                    reason = reason,
                                )
                            },
                        )
                    }

                    composable(
                        route = Routes.COUNT_CAPTURE,
                        arguments = listOf(
                            navArgument("invoiceId") { type = NavType.StringType },
                            navArgument("itemId") { type = NavType.StringType },
                        ),
                    ) { entry ->
                        val invoiceId = entry.arguments?.getString("invoiceId").orEmpty()
                        val itemId = entry.arguments?.getString("itemId").orEmpty()
                        LaunchedEffect(invoiceId) {
                            if (invoiceId.isNotBlank()) viewModel.selectActiveInvoice(invoiceId)
                        }
                        CountCaptureScreen(
                            invoiceId = invoiceId,
                            itemId = itemId,
                            viewModel = viewModel,
                            onNavigateBack = { navController.popBackStack() },
                            onScanNext = {
                                navController.popBackStack()
                                navigateTopLevel(Routes.SCANNER)
                            },
                        )
                    }

                    composable(
                        route = Routes.RECEPTION_CLOSURE,
                        arguments = listOf(navArgument("invoiceId") { type = NavType.StringType }),
                    ) { entry ->
                        val invoiceId = entry.arguments?.getString("invoiceId").orEmpty()
                        ReceptionClosureScreen(
                            invoiceId = invoiceId,
                            account = account,
                            viewModel = viewModel,
                            onNavigateBack = { navController.popBackStack() },
                        )
                    }
                }
            }
        }
    }
}
