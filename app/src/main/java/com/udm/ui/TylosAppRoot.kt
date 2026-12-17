package com.udm.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.hilt.navigation.compose.hiltViewModel
import com.udm.R
import com.udm.capture.ShareIntentParser
import com.udm.common.ContextLocale
import com.udm.common.LocaleNumbers
import com.udm.designsystem.ThemeTokens
import com.udm.archive.ArchivePreviewSheet
import com.udm.archive.ArchiveViewModel
import com.udm.designsystem.TylosTheme
import com.udm.torrent.MagnetUriParser
import com.udm.torrent.TorrentPreviewSheet
import com.udm.torrent.TorrentUiEvent
import com.udm.torrent.TorrentViewModel
import androidx.compose.runtime.saveable.rememberSaveable
@Composable
fun TylosAppRoot(
    sharedPayload: ShareIntentParser.Payload?,
    onConsumeSharedPayload: () -> Unit,
    viewModel: TylosViewModel = hiltViewModel(),
    archiveViewModel: ArchiveViewModel = hiltViewModel(),
    torrentViewModel: TorrentViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val locale = ContextLocale.of(context)

    val settings by viewModel.settings.collectAsState()
    val themeTokens by viewModel.activeThemeTokens.collectAsState()
    val statusBanner by viewModel.statusBanner.collectAsState()
    val queueStats by viewModel.downloadsQueueStats.collectAsState()
    val clipboardSuggestion by viewModel.clipboardSuggestion.collectAsState()
    var selectedRoute by rememberSaveable { mutableIntStateOf(0) }
    var dialogInitialUrl by rememberSaveable { mutableStateOf<String?>(null) }
    var dialogSuggestedName by rememberSaveable { mutableStateOf("") }
    var bulkInitialText by rememberSaveable { mutableStateOf<String?>(null) }


    val snackbarHostState = remember { SnackbarHostState() }

    val notifPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    LaunchedEffect(sharedPayload) {
        val payload = sharedPayload ?: return@LaunchedEffect
        when {
            payload.torrentFileUris.isNotEmpty() -> {
                torrentViewModel.openFromTorrentUri(payload.torrentFileUris.first())
            }
            payload.urls.size == 1 && MagnetUriParser.isMagnetUri(payload.urls.first()) -> {
                torrentViewModel.openFromMagnet(payload.urls.first())
            }
            payload.urls.size == 1 -> {
                dialogInitialUrl = payload.urls.first()
                dialogSuggestedName = payload.suggestedName.orEmpty()
            }
            payload.urls.size > 1 -> {
                val httpUrls = payload.urls.filterNot { MagnetUriParser.isMagnetUri(it) }
                val firstMagnet = payload.urls.firstOrNull { MagnetUriParser.isMagnetUri(it) }
                if (httpUrls.isNotEmpty()) {
                    bulkInitialText = httpUrls.joinToString("\n")
                } else if (firstMagnet != null) {
                    torrentViewModel.openFromMagnet(firstMagnet)
                }
            }
        }
        onConsumeSharedPayload()
    }
    LaunchedEffect(statusBanner) {
        val msg = statusBanner ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.clearBanner()
    }
    val torrentAddedMsg = stringResource(R.string.torrent_added_banner)
    val torrentUpdatedMsg = stringResource(R.string.torrent_updated_banner)
    LaunchedEffect(torrentViewModel) {
        torrentViewModel.events.collect { event ->
            val message = when (event) {
                is TorrentUiEvent.Added -> torrentAddedMsg
                is TorrentUiEvent.Updated -> torrentUpdatedMsg
            }
            viewModel.showBanner(message)
        }
    }
    TylosTheme(
        tokens = themeTokens,
        themeMode = settings.themeMode
    ) {
        val density = LocalDensity.current
        val rootView = LocalView.current
        val isLightAppBackground = MaterialTheme.colorScheme.background.luminance() > 0.5f
        SideEffect {
            if (!rootView.isInEditMode) {
                val window = rootView.context.findRootActivity()?.window
                if (window != null) {
                    val controller = WindowCompat.getInsetsController(window, rootView)
                    controller.isAppearanceLightStatusBars = isLightAppBackground
                    controller.isAppearanceLightNavigationBars = isLightAppBackground
                }
            }
        }
        val navBarContainerColor = ThemeTokens.parseColor(
            hex = themeTokens.navigationBarHex,
            fallback = MaterialTheme.colorScheme.surface
        )
        val primaryAccent = MaterialTheme.colorScheme.primary
        var hideBrowserBottomBar by remember { mutableStateOf(false) }
        var navBarHeightPx by remember { mutableFloatStateOf(with(density) { 80.dp.toPx() }) }
        val navBarHeightDp = with(density) { navBarHeightPx.toDp() }

        LaunchedEffect(selectedRoute) {
            if (selectedRoute != 2) {
                hideBrowserBottomBar = false
            }
        }
        val isNavHidden = selectedRoute == 2 && hideBrowserBottomBar
        val navBarTranslationY by animateFloatAsState(
            targetValue = if (isNavHidden) navBarHeightPx else 0f,
            animationSpec = tween(durationMillis = 200),
            label = "app_nav_bar_hide"
        )
        val contentBottomPadding by animateDpAsState(
            targetValue = if (isNavHidden) 0.dp else navBarHeightDp,
            animationSpec = tween(durationMillis = 200),
            label = "app_content_bottom_pad"
        )


        Box(modifier = Modifier.fillMaxSize()) {
            Scaffold(
                contentWindowInsets = WindowInsets.statusBars,
                snackbarHost = {
                    SnackbarHost(
                        hostState = snackbarHostState,
                        modifier = Modifier.padding(bottom = if (isNavHidden) 12.dp else navBarHeightDp)
                    )
                },
                topBar = {
                    if (clipboardSuggestion != null && (selectedRoute == 0 || selectedRoute == 1)) {
                        val clipboardEmptyMsg = stringResource(R.string.browser_clipboard_empty)
                        Surface(
                            color = primaryAccent.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, primaryAccent.copy(alpha = 0.35f)),
                            shape = RoundedCornerShape(bottomStart = 16.dp, bottomEnd = 16.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .statusBarsPadding()
                                    .padding(horizontal = 16.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                AssistChip(
                                    onClick = {
                                        val url = viewModel.readClipboardUrlOnUserTap()
                                        when {
                                            url != null && MagnetUriParser.isMagnetUri(url) -> {
                                                torrentViewModel.openFromMagnet(url)
                                            }
                                            url != null -> {
                                                dialogInitialUrl = url
                                                dialogSuggestedName = ""
                                            }
                                            else -> {
                                                viewModel.showBanner(clipboardEmptyMsg)
                                            }
                                        }
                                    },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Default.Add,
                                            contentDescription = null,
                                            tint = primaryAccent,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    },
                                    label = {
                                        Text(
                                            text = stringResource(R.string.clipboard_link_detected),
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                )
                                IconButton(
                                    onClick = { viewModel.dismissClipboardSuggestion() },
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = stringResource(R.string.action_dismiss),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(
                            top = innerPadding.calculateTopPadding(),
                            bottom = contentBottomPadding
                        )
                ) {
                    when (selectedRoute) {
                        0 -> HomeScreen(
                            viewModel = viewModel,
                            onOpenAddDialog = { url ->
                                if (MagnetUriParser.isMagnetUri(url)) {
                                    torrentViewModel.openFromMagnet(url)
                                } else {
                                    dialogInitialUrl = url
                                    dialogSuggestedName = ""
                                }
                            },
                            onNavigateToDownloads = { selectedRoute = 1 },
                            onNavigateToBrowser = { selectedRoute = 2 },
                            onPreviewArchive = { archiveViewModel.openForDownload(it) },
                            onPickTorrentFile = { torrentViewModel.openFromTorrentUri(it) },
                            onEditTorrent = { torrentViewModel.openEditorForDownload(it) }
                        )
                        1 -> DownloadsScreen(
                            viewModel = viewModel,
                            onOpenAddDialog = { url ->
                                if (MagnetUriParser.isMagnetUri(url)) {
                                    torrentViewModel.openFromMagnet(url)
                                } else {
                                    dialogInitialUrl = url
                                    dialogSuggestedName = ""
                                }
                            },
                            onNavigateToBrowser = { selectedRoute = 2 },
                            onPreviewArchive = { archiveViewModel.openForDownload(it) },
                            onPickTorrentFile = { torrentViewModel.openFromTorrentUri(it) },
                            onEditTorrent = { torrentViewModel.openEditorForDownload(it) }
                        )
                        2 -> BrowserScreen(
                            viewModel = viewModel,
                            onNavigateToDownloads = { selectedRoute = 1 },
                            onOpenMagnet = { torrentViewModel.openFromMagnet(it) },
                            bottomNavClearance = 0.dp,
                            onImmersiveModeChange = { hideBrowserBottomBar = it }
                        )
                        3 -> ToolsAndFilesScreen(
                            viewModel = viewModel,
                            onPreviewArchive = { archiveViewModel.openForDownload(it) }
                        )
                    }
                }
            }

            NavigationBar(
                containerColor = navBarContainerColor,
                tonalElevation = 3.dp,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .onGloballyPositioned { coords ->
                        if (coords.size.height > 0) {
                            navBarHeightPx = coords.size.height.toFloat()
                        }
                    }
                    .graphicsLayer { translationY = navBarTranslationY }
            ) {
                val itemColors = NavigationBarItemDefaults.colors(
                    selectedIconColor = primaryAccent,
                    selectedTextColor = primaryAccent,
                    indicatorColor = primaryAccent.copy(alpha = 0.16f)
                )

                NavigationBarItem(
                    selected = selectedRoute == 0,
                    onClick = { selectedRoute = 0 },
                    colors = itemColors,
                    icon = { Icon(Icons.Default.Home, contentDescription = null) },
                    label = { Text(stringResource(R.string.nav_home)) }
                )
                val pendingBadgeCount = queueStats.activeCount + queueStats.queuedCount + queueStats.pausedCount
                NavigationBarItem(
                    selected = selectedRoute == 1,
                    onClick = { selectedRoute = 1 },
                    colors = itemColors,
                    icon = {
                        BadgedBox(
                            badge = {
                                if (pendingBadgeCount > 0) {
                                    val isActivelyRunning = queueStats.activeCount > 0
                                    val badgeText = if (pendingBadgeCount > 99) {
                                        "${LocaleNumbers.integer(locale).format(99L)}+"
                                    } else {
                                        LocaleNumbers.integer(locale).format(pendingBadgeCount.toLong())
                                    }
                                    Badge(
                                        containerColor = if (isActivelyRunning) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.secondaryContainer
                                        },
                                        contentColor = if (isActivelyRunning) {
                                            MaterialTheme.colorScheme.onPrimary
                                        } else {
                                            MaterialTheme.colorScheme.onSecondaryContainer
                                        }
                                    ) {
                                        Text(badgeText)
                                    }
                                }
                            }
                        ) {
                            Icon(Icons.AutoMirrored.Filled.List, contentDescription = null)
                        }
                    },
                    label = { Text(stringResource(R.string.nav_downloads)) }
                )
                NavigationBarItem(
                    selected = selectedRoute == 2,
                    onClick = { selectedRoute = 2 },
                    colors = itemColors,
                    icon = { Icon(Icons.Default.Search, contentDescription = null) },
                    label = { Text(stringResource(R.string.nav_browser)) }
                )
                NavigationBarItem(
                    selected = selectedRoute == 3,
                    onClick = { selectedRoute = 3 },
                    colors = itemColors,
                    icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                    label = { Text(stringResource(R.string.nav_settings)) }
                )
            }
        }

        dialogInitialUrl?.let { url ->
            AddDownloadDialog(
                initialUrl = url,
                initialFileName = dialogSuggestedName,
                viewModel = viewModel,
                onOpenMagnet = { torrentViewModel.openFromMagnet(it) },
                onDismiss = {
                    dialogInitialUrl = null
                    dialogSuggestedName = ""
                }
            )
        }

        bulkInitialText?.let { sharedBulk ->
            BulkAddDialog(
                initialText = sharedBulk,
                viewModel = viewModel,
                onDismiss = { bulkInitialText = null }
            )
        }
        ArchivePreviewSheet(viewModel = archiveViewModel)
        TorrentPreviewSheet(viewModel = torrentViewModel)
    }
}

private tailrec fun Context.findRootActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findRootActivity()
    else -> null
}



