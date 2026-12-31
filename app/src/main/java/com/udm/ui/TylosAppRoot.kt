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
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.hilt.navigation.compose.hiltViewModel
import com.udm.R
import com.udm.archive.ArchivePreviewSheet
import com.udm.archive.ArchiveViewModel
import com.udm.capture.ShareIntentParser
import com.udm.common.BidiText
import com.udm.common.ContextLocale
import com.udm.common.LocaleNumbers
import com.udm.designsystem.ThemeTokens
import com.udm.designsystem.TylosTheme
import com.udm.torrent.MagnetUriParser
import com.udm.torrent.TorrentPreviewSheet
import com.udm.torrent.TorrentUiEvent
import com.udm.torrent.TorrentViewModel
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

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
    val updateBannerVersion by viewModel.updateBannerVersion.collectAsState()
    var selectedRoute by rememberSaveable { mutableIntStateOf(0) }
    var focusUpdateToken by rememberSaveable { mutableIntStateOf(0) }
    var dialogInitialUrl by rememberSaveable { mutableStateOf<String?>(null) }
    var dialogSuggestedName by rememberSaveable { mutableStateOf("") }
    var bulkInitialText by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        viewModel.checkForAppUpdateSilently()
    }

    val safeRoute = selectedRoute.coerceIn(0, 2)
    LaunchedEffect(selectedRoute) {
        if (selectedRoute != safeRoute) {
            selectedRoute = safeRoute
        }
    }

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

        LaunchedEffect(safeRoute) {
            if (safeRoute != 1) {
                hideBrowserBottomBar = false
            }
        }
        val isNavHidden = safeRoute == 1 && hideBrowserBottomBar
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
                    if (clipboardSuggestion != null && safeRoute == 0) {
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
                    } else if (updateBannerVersion != null && safeRoute == 0) {
                        val latestVersion = updateBannerVersion!!
                        Surface(
                            color = primaryAccent.copy(alpha = 0.09f),
                            border = BorderStroke(1.dp, primaryAccent.copy(alpha = 0.24f)),
                            shape = RoundedCornerShape(bottomStart = 14.dp, bottomEnd = 14.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .statusBarsPadding()
                                    .padding(horizontal = 14.dp, vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable {
                                            viewModel.onUpdateBannerOpened(latestVersion)
                                            focusUpdateToken++
                                            selectedRoute = 2
                                        }
                                        .padding(horizontal = 4.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(7.dp)
                                            .clip(CircleShape)
                                            .background(primaryAccent)
                                    )
                                    Text(
                                        text = stringResource(
                                            R.string.update_banner_available,
                                            BidiText.ltr(latestVersion)
                                        ),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    Text(
                                        text = stringResource(R.string.update_banner_action),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = primaryAccent,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                                IconButton(
                                    onClick = { viewModel.dismissUpdateBanner(latestVersion) },
                                    modifier = Modifier.size(30.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = stringResource(R.string.action_dismiss),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp)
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
                    when (safeRoute) {
                        0 -> DownloadsScreen(
                            viewModel = viewModel,
                            onOpenAddDialog = { url ->
                                if (MagnetUriParser.isMagnetUri(url)) {
                                    torrentViewModel.openFromMagnet(url)
                                } else {
                                    dialogInitialUrl = url
                                    dialogSuggestedName = ""
                                }
                            },
                            onNavigateToBrowser = { selectedRoute = 1 },
                            onPreviewArchive = { archiveViewModel.openForDownload(it) },
                            onPickTorrentFile = { torrentViewModel.openFromTorrentUri(it) },
                            onEditTorrent = { torrentViewModel.openEditorForDownload(it) }
                        )
                        1 -> BrowserScreen(
                            viewModel = viewModel,
                            onNavigateToDownloads = { selectedRoute = 0 },
                            onOpenMagnet = { torrentViewModel.openFromMagnet(it) },
                            bottomNavClearance = 0.dp,
                            onImmersiveModeChange = { hideBrowserBottomBar = it }
                        )
                        else -> ToolsAndFilesScreen(
                            viewModel = viewModel,
                            onPreviewArchive = { archiveViewModel.openForDownload(it) },
                            focusUpdateToken = focusUpdateToken,
                            onConsumedFocusUpdate = { focusUpdateToken = 0 }
                        )
                    }
                }
            }
            val pendingBadgeCount = queueStats.activeCount + queueStats.queuedCount + queueStats.pausedCount
            val isActivelyRunning = queueStats.activeCount > 0
            val badgeText = remember(pendingBadgeCount, locale) {
                when {
                    pendingBadgeCount <= 0 -> null
                    pendingBadgeCount > 99 -> "${LocaleNumbers.integer(locale).format(99L)}+"
                    else -> LocaleNumbers.integer(locale).format(pendingBadgeCount.toLong())
                }
            }
            val dockShape = RoundedCornerShape(24.dp)
            val dockShadowColor = Color(0xFF0F172A).copy(alpha = 0.10f)

            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .onGloballyPositioned { coords ->
                        if (coords.size.height > 0) {
                            navBarHeightPx = coords.size.height.toFloat()
                        }
                    }
                    .graphicsLayer { translationY = navBarTranslationY }
                    .navigationBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Surface(
                    shape = dockShape,
                    color = navBarContainerColor,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                    border = BorderStroke(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(
                            alpha = if (isLightAppBackground) 0.58f else 0.36f
                        )
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (isLightAppBackground) {
                                Modifier.shadow(
                                    elevation = 4.dp,
                                    shape = dockShape,
                                    clip = false,
                                    ambientColor = dockShadowColor,
                                    spotColor = dockShadowColor
                                )
                            } else {
                                Modifier
                            }
                        )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(5.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FloatingDockItem(
                            label = stringResource(R.string.nav_downloads),
                            selected = safeRoute == 0,
                            primaryAccent = primaryAccent,
                            isLightTheme = isLightAppBackground,
                            badgeText = badgeText,
                            badgeContainerColor = if (isActivelyRunning) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.secondary
                            },
                            badgeContentColor = if (isActivelyRunning) {
                                MaterialTheme.colorScheme.onPrimary
                            } else {
                                MaterialTheme.colorScheme.onSecondary
                            },
                            onClick = { selectedRoute = 0 },
                            modifier = Modifier.weight(if (badgeText != null) 1.18f else 1f)
                        ) { tint, sel ->
                            NavDownloadsGlyph(color = tint, selected = sel, size = 18.dp)
                        }

                        FloatingDockItem(
                            label = stringResource(R.string.nav_browser),
                            selected = safeRoute == 1,
                            primaryAccent = primaryAccent,
                            isLightTheme = isLightAppBackground,
                            onClick = { selectedRoute = 1 },
                            modifier = Modifier.weight(if (badgeText != null) 0.91f else 1f)
                        ) { tint, sel ->
                            NavBrowserGlyph(color = tint, selected = sel, size = 18.dp)
                        }

                        FloatingDockItem(
                            label = stringResource(R.string.nav_settings),
                            selected = safeRoute == 2,
                            primaryAccent = primaryAccent,
                            isLightTheme = isLightAppBackground,
                            onClick = { selectedRoute = 2 },
                            modifier = Modifier.weight(if (badgeText != null) 0.91f else 1f)
                        ) { tint, sel ->
                            NavSettingsGearGlyph(color = tint, selected = sel, size = 18.dp)
                        }
                    }
                }
            }
        }

        dialogInitialUrl?.let { url ->
            AddDownloadDialog(
                initialUrl = url,
                initialFileName = dialogSuggestedName,
                showModeTabs = url.isBlank(),
                onPickTorrentFile = { torrentViewModel.openFromTorrentUri(it) },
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

@Composable
private fun NavDownloadsGlyph(
    color: Color,
    selected: Boolean,
    size: Dp = 22.dp
) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = (if (selected) 2.1.dp else 1.8.dp).toPx()
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)

        drawLine(
            color = color,
            start = Offset(w * 0.50f, h * 0.15f),
            end = Offset(w * 0.50f, h * 0.63f),
            strokeWidth = sw,
            cap = StrokeCap.Round
        )
        val arrowHead = Path().apply {
            moveTo(w * 0.29f, h * 0.44f)
            lineTo(w * 0.50f, h * 0.65f)
            lineTo(w * 0.71f, h * 0.44f)
        }
        drawPath(arrowHead, color = color, style = stroke)

        val tray = Path().apply {
            moveTo(w * 0.16f, h * 0.64f)
            lineTo(w * 0.16f, h * 0.78f)
            quadraticTo(w * 0.16f, h * 0.85f, w * 0.24f, h * 0.85f)
            lineTo(w * 0.76f, h * 0.85f)
            quadraticTo(w * 0.84f, h * 0.85f, w * 0.84f, h * 0.78f)
            lineTo(w * 0.84f, h * 0.64f)
        }
        drawPath(tray, color = color, style = stroke)
    }
}
@Composable
private fun NavBrowserGlyph(
    color: Color,
    selected: Boolean,
    size: Dp = 22.dp
) {
    Canvas(modifier = Modifier.size(size)) {
        val s = minOf(this.size.width, this.size.height) / 24f
        val ox = (this.size.width - 24f * s) / 2f
        val oy = (this.size.height - 24f * s) / 2f
        fun x(v: Float) = ox + v * s
        fun y(v: Float) = oy + v * s

        val outerSw = (if (selected) 2.05f else 1.75f) * s
        val landSw = 1.65f * s
        val landStroke = Stroke(width = landSw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val center = Offset(x(12f), y(12f))
        val radius = 9.2f * s

        val globeClip = Path().apply {
            addOval(Rect(center = center, radius = radius))
        }

        clipPath(globeClip) {
            if (selected) {
                drawCircle(
                    color = color.copy(alpha = 0.14f),
                    radius = radius,
                    center = center
                )
            }

            val landFillAlpha = if (selected) 0.28f else 0.14f

            val westCoast = Path().apply {
                moveTo(x(5.2f), y(9.2f))
                cubicTo(x(6.8f), y(8.8f), x(8.3f), y(9.7f), x(9.2f), y(10.9f))
                cubicTo(x(10.0f), y(11.9f), x(9.5f), y(13.4f), x(8.6f), y(14.4f))
                cubicTo(x(7.9f), y(15.1f), x(8.4f), y(16.6f), x(9.4f), y(17.4f))
                lineTo(x(8.6f), y(19.9f))
            }
            val westFill = Path().apply {
                addPath(westCoast)
                lineTo(x(2.0f), y(20.0f))
                lineTo(x(2.0f), y(9.2f))
                close()
            }
            drawPath(westFill, color = color.copy(alpha = landFillAlpha))
            drawPath(westCoast, color = color, style = landStroke)

            val eastCoast = Path().apply {
                moveTo(x(13.6f), y(3.2f))
                lineTo(x(13.1f), y(6.0f))
                cubicTo(x(12.9f), y(7.1f), x(13.8f), y(8.0f), x(14.9f), y(8.0f))
                lineTo(x(16.2f), y(8.0f))
                cubicTo(x(17.2f), y(8.0f), x(17.9f), y(8.9f), x(17.6f), y(9.9f))
                lineTo(x(17.0f), y(11.8f))
                cubicTo(x(16.7f), y(12.7f), x(15.8f), y(13.3f), x(14.9f), y(13.3f))
                cubicTo(x(14.1f), y(13.3f), x(13.5f), y(13.9f), x(13.5f), y(14.7f))
                lineTo(x(13.5f), y(15.6f))
                cubicTo(x(13.5f), y(16.4f), x(14.1f), y(17.1f), x(14.9f), y(17.3f))
                lineTo(x(16.8f), y(17.8f))
            }
            val eastFill = Path().apply {
                addPath(eastCoast)
                lineTo(x(22.0f), y(17.8f))
                lineTo(x(22.0f), y(2.5f))
                lineTo(x(13.6f), y(2.5f))
                close()
            }
            drawPath(eastFill, color = color.copy(alpha = landFillAlpha))
            drawPath(eastCoast, color = color, style = landStroke)
        }

        drawCircle(
            color = color,
            radius = radius,
            center = center,
            style = Stroke(width = outerSw)
        )
    }
}
@Composable
private fun NavSettingsGearGlyph(
    color: Color,
    selected: Boolean,
    size: Dp = 22.dp
) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val cx = w * 0.5f
        val cy = h * 0.5f
        val rOuter = minOf(w, h) * 0.43f
        val rInner = rOuter * 0.75f
        val rHole = rOuter * 0.34f
        val sw = (if (selected) 1.95.dp else 1.7.dp).toPx()
        val teeth = 8
        val step = (2.0 * PI) / teeth

        val gearPath = Path()
        for (i in 0 until teeth) {
            val base = i * step - PI / 2.0
            val a0 = base - 0.17 * step
            val a1 = base - 0.10 * step
            val a2 = base + 0.10 * step
            val a3 = base + 0.17 * step

            val x0 = cx + (rInner * cos(a0)).toFloat()
            val y0 = cy + (rInner * sin(a0)).toFloat()
            val x1 = cx + (rOuter * cos(a1)).toFloat()
            val y1 = cy + (rOuter * sin(a1)).toFloat()
            val x2 = cx + (rOuter * cos(a2)).toFloat()
            val y2 = cy + (rOuter * sin(a2)).toFloat()
            val x3 = cx + (rInner * cos(a3)).toFloat()
            val y3 = cy + (rInner * sin(a3)).toFloat()

            if (i == 0) {
                gearPath.moveTo(x0, y0)
            } else {
                gearPath.lineTo(x0, y0)
            }
            gearPath.lineTo(x1, y1)
            gearPath.lineTo(x2, y2)
            gearPath.lineTo(x3, y3)
        }
        gearPath.close()

        drawPath(
            path = gearPath,
            color = color,
            style = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
        drawCircle(
            color = color,
            radius = rHole,
            center = Offset(cx, cy),
            style = Stroke(width = sw)
        )
    }
}
@Composable
private fun FloatingDockItem(
    label: String,
    selected: Boolean,
    primaryAccent: Color,
    isLightTheme: Boolean,
    badgeText: String? = null,
    badgeContainerColor: Color = primaryAccent,
    badgeContentColor: Color = MaterialTheme.colorScheme.onPrimary,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: @Composable (tint: Color, selected: Boolean) -> Unit
) {
    val itemShape = RoundedCornerShape(18.dp)
    val bgColor = if (selected) {
        primaryAccent.copy(alpha = if (isLightTheme) 0.14f else 0.18f)
    } else {
        Color.Transparent
    }
    val fgColor = if (selected) {
        primaryAccent
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Row(
        modifier = modifier
            .height(42.dp)
            .clip(itemShape)
            .background(bgColor)
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        icon(fgColor, selected)
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = fgColor,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
        if (!badgeText.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .height(16.dp)
                    .defaultMinSize(minWidth = 16.dp)
                    .clip(CircleShape)
                    .background(badgeContainerColor)
                    .padding(horizontal = 4.5.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = badgeText,
                    fontSize = 10.sp,
                    lineHeight = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = badgeContentColor,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

private tailrec fun Context.findRootActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findRootActivity()
    else -> null
}
